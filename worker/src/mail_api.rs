//! Mail HTTP surface for the Prism SDK (`docs/prism-sdk.md`):
//!
//! - `GET /v1/mail/search`: read-only search across the owner's configured mail
//!   accounts (`mail.accounts`, IMAP EXAMINE/BODY.PEEK or JMAP, QuickMe XOAUTH2).
//! - `GET /v1/mail/messages/{id}[?account=…]`: read-only inspection of one
//!   message's metadata headers, body, and attachment metadata.
//! - `POST /v1/mail/send`: owner-approved email sending / replying (with To, CC,
//!   BCC, In-Reply-To, References, HTML/text, and attachments) over SMTP or JMAP.
//!   Without `approvalId`, opens a signed approval in Rocky (`mail:<id>`) and
//!   returns `202 Accepted`. With `approvalId`, verifies that the owner signed
//!   an approval matching the exact payload hash (and that it is not denied,
//!   expired, or already consumed) before sending.
//! - `GET /v1/mail/approvals/{id}`: polls the approval's state.
//!
//! Every route passes through `authorize()` (`MailRead` for search/get,
//! `MailWrite` for send/approvals), is rate-limited per caller identity, and
//! never includes passwords or tokens in responses, logs, or errors.

use crate::admin::error;
use crate::approvals::{ApprovalDetail, ApprovalOption, ApprovalView};
use crate::authorize::MachineIdentity;
use crate::http::AppState;
use crate::push::Pusher;
use axum::{
    Extension, Json,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::{ApprovalRow, Notification, PrismClient, sha256_hex, truncate};
use serde::Deserialize;
use serde_json::json;
use std::collections::{HashMap, VecDeque};
use std::sync::{LazyLock, Mutex};
use std::time::{Duration, Instant};

/// Prefix of Rocky `approvals` rows opened for SDK mail sends.
pub const MAIL_APPROVAL_PREFIX: &str = "mail:";
const MAIL_APPROVAL_MACHINE_PREFIX: &str = "mail:";
/// How long an email send approval stays valid (15 minutes).
pub const MAIL_APPROVAL_SECS: i64 = 15 * 60;

/// Maximum JSON body for `POST /v1/mail/send` (16 MiB, allowing base64 attachments).
pub(crate) const MAX_SEND_BODY_BYTES: usize = 16 << 20;

/// Maximum mail searches/reads per caller per window, matching the script
/// runtime's `MAX_MAIL_SEARCHES`.
pub const MAX_MAIL_SEARCHES: usize = 10;
/// Maximum mail sends per caller per window.
pub const MAX_MAIL_SENDS: usize = 10;
#[cfg(feature = "scripts")]
const RATE_WINDOW: Duration = Duration::from_secs(60);
#[cfg(feature = "scripts")]
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);

#[cfg(feature = "scripts")]
struct RateLimiter {
    window: Duration,
    limit: usize,
    buckets: Mutex<HashMap<String, VecDeque<Instant>>>,
}

#[cfg(feature = "scripts")]
impl RateLimiter {
    fn new(limit: usize, window: Duration) -> Self {
        Self {
            window,
            limit,
            buckets: Mutex::new(HashMap::new()),
        }
    }

    fn check(&self, caller: &str) -> Result<(), Response> {
        let now = Instant::now();
        let mut buckets = self.buckets.lock().unwrap_or_else(|e| e.into_inner());
        let entries = buckets.entry(caller.to_string()).or_default();
        while entries
            .front()
            .is_some_and(|t| now.duration_since(*t) >= self.window)
        {
            entries.pop_front();
        }
        if entries.len() >= self.limit {
            return Err(error(
                StatusCode::TOO_MANY_REQUESTS,
                format!(
                    "mail rate limit exceeded (at most {} requests per {} s)",
                    self.limit,
                    self.window.as_secs()
                ),
                "rate_limited",
            ));
        }
        entries.push_back(now);
        Ok(())
    }
}

#[cfg(feature = "scripts")]
static READ_LIMITER: LazyLock<RateLimiter> =
    LazyLock::new(|| RateLimiter::new(MAX_MAIL_SEARCHES, RATE_WINDOW));
#[cfg(feature = "scripts")]
static SEND_LIMITER: LazyLock<RateLimiter> =
    LazyLock::new(|| RateLimiter::new(MAX_MAIL_SENDS, RATE_WINDOW));

// --- Mail send approval state machine ---------------------------------------

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MailApprovalState {
    AwaitingApproval,
    Approved { device: String },
    Declined { device: String },
    Consumed,
}

#[derive(Clone, Debug)]
struct MailApprovalRecord {
    approval_id: String,
    caller: String,
    payload_hash: String,
    expires_at: i64,
    state: MailApprovalState,
}

static MAIL_APPROVALS: LazyLock<Mutex<HashMap<String, MailApprovalRecord>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Records the owner's signed decision from `approvals::process_approval_answer`.
pub(crate) async fn answer_mail_approval(
    client: &PrismClient,
    pusher: &Pusher,
    stored: &ApprovalRow,
    decision: &str,
    device: &str,
    now: i64,
) -> Result<(), String> {
    let view: ApprovalView = serde_json::from_str(&stored.payload)
        .map_err(|_| "Invalid stored mail approval.".to_string())?;
    if view.expires_at != 0 && view.expires_at <= now {
        let _ = close_mail_approval(client, pusher, &stored.approval_id, "closed", now).await;
        return Err("This email approval expired.".into());
    }
    let approved = decision == "accept";
    {
        let mut map = MAIL_APPROVALS.lock().unwrap_or_else(|e| e.into_inner());
        let entry = map
            .entry(stored.approval_id.clone())
            .or_insert_with(|| MailApprovalRecord {
                approval_id: stored.approval_id.clone(),
                caller: stored
                    .machine
                    .strip_prefix(MAIL_APPROVAL_MACHINE_PREFIX)
                    .unwrap_or(&stored.machine)
                    .to_string(),
                payload_hash: stored.request_id.clone(),
                expires_at: view.expires_at,
                state: MailApprovalState::AwaitingApproval,
            });
        if entry.state != MailApprovalState::AwaitingApproval {
            return Err("This email approval was already decided.".into());
        }
        entry.state = if approved {
            MailApprovalState::Approved {
                device: device.to_string(),
            }
        } else {
            MailApprovalState::Declined {
                device: device.to_string(),
            }
        };
    }
    close_mail_approval(client, pusher, &stored.approval_id, "answered", now).await
}

async fn close_mail_approval(
    client: &PrismClient,
    pusher: &Pusher,
    approval_id: &str,
    state: &str,
    now: i64,
) -> Result<(), String> {
    client
        .close_approval(approval_id, state, now)
        .await
        .map_err(|e| e.to_string())?;
    let n = Notification {
        kind: "approval.closed".into(),
        key: format!("approval.closed:{approval_id}"),
        time: now,
        title: "Approval closed".into(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
    Ok(())
}

/// Deterministic SHA-256 hash of an outgoing email's exact payload (account,
/// recipients, subject, body, threading headers, and attachment contents).
#[cfg(feature = "scripts")]
pub fn mail_payload_hash(
    account_email: &str,
    req: &crate::subscriptions::mail::SendMailRequest,
) -> String {
    let attachments: Vec<serde_json::Value> = req
        .attachments
        .iter()
        .map(|a| {
            json!({
                "filename": a.filename,
                "contentType": a.content_type.as_deref().unwrap_or("application/octet-stream"),
                "sha256": sha256_hex(&a.content_base64),
            })
        })
        .collect();
    let canonical = json!({
        "account": account_email,
        "to": req.to,
        "cc": req.cc,
        "bcc": req.bcc,
        "subject": req.subject,
        "text": req.text,
        "html": req.html,
        "inReplyTo": req.in_reply_to,
        "references": req.references,
        "attachments": attachments,
    });
    sha256_hex(&canonical.to_string())
}

/// Builds the `ApprovalView` shown on the owner's phone and signed by their
/// device key.
#[cfg(feature = "scripts")]
pub fn mail_approval_view(
    approval_id: &str,
    machine: &str,
    account_email: &str,
    req: &crate::subscriptions::mail::SendMailRequest,
    payload_hash: &str,
    now: i64,
    expires_at: i64,
) -> ApprovalView {
    let detail = |label: &str, value: String, code: bool| ApprovalDetail {
        label: label.into(),
        value,
        code,
    };
    let body_preview = req
        .text
        .as_deref()
        .or(req.html.as_deref())
        .unwrap_or_default();
    let mut details = vec![
        detail("Account", account_email.to_string(), true),
        detail("To", req.to.join(", "), false),
    ];
    if !req.cc.is_empty() {
        details.push(detail("Cc", req.cc.join(", "), false));
    }
    if !req.bcc.is_empty() {
        details.push(detail("Bcc", req.bcc.join(", "), false));
    }
    details.push(detail("Subject", req.subject.clone(), false));
    details.push(detail("Body", truncate(body_preview, 500), false));
    if !req.attachments.is_empty() {
        let names = req
            .attachments
            .iter()
            .map(|a| a.filename.as_str())
            .collect::<Vec<_>>()
            .join(", ");
        details.push(detail("Attachments", names, false));
    }
    details.push(detail("Payload SHA-256", payload_hash.to_string(), true));
    details.push(detail("Asked by", format!("An agent on {machine}"), false));
    ApprovalView {
        id: approval_id.to_string(),
        title: truncate(&format!("Send email: {}", req.subject), 200),
        source: format!("An agent on {machine}"),
        requested_at: now,
        expires_at,
        summary: truncate(body_preview, 300),
        details,
        thread: None,
        options: vec![
            ApprovalOption {
                decision: "accept".into(),
                label: "Send".into(),
                warning: String::new(),
            },
            ApprovalOption {
                decision: "decline".into(),
                label: "Don't send".into(),
                warning: String::new(),
            },
        ],
        decision: "accept".into(),
    }
}

/// Validates and consumes an approved mail send for `caller` and `payload_hash`.
#[cfg(feature = "scripts")]
fn consume_approved_mail(
    approval_id: &str,
    caller: &str,
    payload_hash: &str,
    now: i64,
) -> Result<(), Response> {
    let mut map = MAIL_APPROVALS.lock().unwrap_or_else(|e| e.into_inner());
    let Some(rec) = map.get_mut(approval_id) else {
        return Err(error(
            StatusCode::NOT_FOUND,
            "Email approval not found.",
            "not_found",
        ));
    };
    if rec.caller != caller {
        return Err(error(
            StatusCode::FORBIDDEN,
            "Only the host that requested this email approval may send it.",
            "forbidden",
        ));
    }
    if rec.state == MailApprovalState::Consumed {
        return Err(error(
            StatusCode::CONFLICT,
            "This email approval was already used.",
            "approval_replayed",
        ));
    }
    if rec.expires_at <= now {
        return Err(error(
            StatusCode::GONE,
            "This email approval expired.",
            "approval_expired",
        ));
    }
    match &rec.state {
        MailApprovalState::AwaitingApproval => {
            return Err(error(
                StatusCode::FORBIDDEN,
                "This email is still waiting for the owner's approval.",
                "approval_required",
            ));
        }
        MailApprovalState::Declined { .. } => {
            return Err(error(
                StatusCode::FORBIDDEN,
                "The owner declined sending this email.",
                "approval_denied",
            ));
        }
        MailApprovalState::Approved { .. } => {
            if rec.payload_hash != payload_hash {
                return Err(error(
                    StatusCode::CONFLICT,
                    "The email payload changed after approval; request a new approval.",
                    "payload_mismatch",
                ));
            }
            rec.state = MailApprovalState::Consumed;
            Ok(())
        }
        MailApprovalState::Consumed => unreachable!(),
    }
}

#[derive(Debug, Default, Deserialize)]
pub struct SearchParams {
    pub from: Option<String>,
    pub to: Option<String>,
    pub subject: Option<String>,
    pub text: Option<String>,
    /// Unix seconds or ISO-8601 date string.
    pub since: Option<String>,
    pub unseen: Option<bool>,
    pub account: Option<String>,
    pub limit: Option<usize>,
}

#[derive(Debug, Default, Deserialize)]
pub struct GetParams {
    pub account: Option<String>,
}

#[cfg(feature = "scripts")]
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendMailHttpRequest {
    #[serde(flatten)]
    pub mail: crate::subscriptions::mail::SendMailRequest,
    /// When set, sends using this previously approved `mail:<id>` approval.
    #[serde(default)]
    pub approval_id: Option<String>,
}

#[cfg(feature = "scripts")]
fn parse_since(raw: Option<&str>) -> Result<Option<f64>, Response> {
    let Some(s) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    if let Ok(secs) = s.parse::<f64>()
        && secs.is_finite()
    {
        return Ok(Some(secs));
    }
    if let Ok(dt) = chrono::DateTime::parse_from_rfc3339(s) {
        return Ok(Some(dt.timestamp() as f64));
    }
    if let Ok(date) = chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d")
        && let Some(dt) = date.and_hms_opt(0, 0, 0)
    {
        return Ok(Some(dt.and_utc().timestamp() as f64));
    }
    Err(error(
        StatusCode::BAD_REQUEST,
        format!("since is not a Unix timestamp or ISO date: {s}"),
        "invalid",
    ))
}

#[cfg(feature = "scripts")]
async fn load_accounts_and_tokens(
    state: &AppState,
    now: i64,
) -> (
    Vec<crate::subscriptions::mail::MailAccount>,
    crate::quickme::MailTokens,
) {
    use crate::subscriptions::mail;
    let accounts = match state.client.get_setting(mail::MAIL_SETTING).await {
        Ok(Some(json)) => mail::parse_accounts(&json),
        _ => Vec::new(),
    };
    let tokens = if accounts
        .iter()
        .any(|a| a.auth == crate::quickme::AUTH_QUICKME)
    {
        crate::quickme::MailTokens::load(&state.client, &state.cfg, now).await
    } else {
        crate::quickme::MailTokens::none()
    };
    (accounts, tokens)
}

#[cfg(feature = "scripts")]
pub(crate) async fn search_mail(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    Query(params): Query<SearchParams>,
) -> Response {
    if let Err(resp) = READ_LIMITER.check(&caller) {
        return resp;
    }
    let since = match parse_since(params.since.as_deref()) {
        Ok(s) => s,
        Err(resp) => return resp,
    };
    let now = (state.now_fn)();
    let (accounts, tokens) = load_accounts_and_tokens(&state, now).await;
    let query = crate::subscriptions::runtime::MailQuery {
        from: params.from,
        to: params.to,
        subject: params.subject,
        text: params.text,
        since,
        unseen: params.unseen,
        account: params.account,
        limit: params.limit.map(|l| l as f64),
    };
    let deadline = Instant::now() + REQUEST_TIMEOUT;
    match crate::subscriptions::mail::search(&accounts, &query, now, deadline, &tokens).await {
        Ok(messages) => (StatusCode::OK, Json(json!({ "messages": messages }))).into_response(),
        Err(err) => map_mail_error(err),
    }
}

#[cfg(not(feature = "scripts"))]
pub(crate) async fn search_mail() -> Response {
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Mail API is unavailable in this build.",
        "unavailable",
    )
}

#[cfg(feature = "scripts")]
pub(crate) async fn get_mail_message(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    Query(params): Query<GetParams>,
) -> Response {
    if let Err(resp) = READ_LIMITER.check(&caller) {
        return resp;
    }
    let id = id.trim();
    if id.is_empty() {
        return error(StatusCode::BAD_REQUEST, "id must not be empty", "invalid");
    }
    let now = (state.now_fn)();
    let (accounts, tokens) = load_accounts_and_tokens(&state, now).await;
    let deadline = Instant::now() + REQUEST_TIMEOUT;
    match crate::subscriptions::mail::get_message(
        &accounts,
        id,
        params.account.as_deref(),
        deadline,
        &tokens,
    )
    .await
    {
        Ok(message) => (StatusCode::OK, Json(json!({ "message": message }))).into_response(),
        Err(err) => map_mail_error(err),
    }
}

#[cfg(not(feature = "scripts"))]
pub(crate) async fn get_mail_message() -> Response {
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Mail API is unavailable in this build.",
        "unavailable",
    )
}

#[cfg(feature = "scripts")]
pub(crate) async fn get_mail_approval(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    Path(id): Path<String>,
) -> Response {
    let now = (state.now_fn)();
    let map = MAIL_APPROVALS.lock().unwrap_or_else(|e| e.into_inner());
    let Some(rec) = map.get(&id) else {
        return error(StatusCode::NOT_FOUND, "Email approval not found.", "not_found");
    };
    if rec.caller != caller {
        return error(StatusCode::FORBIDDEN, "Not your email approval.", "forbidden");
    }
    let (state_str, decided_by) = match &rec.state {
        MailApprovalState::AwaitingApproval if rec.expires_at <= now => ("expired", None),
        MailApprovalState::AwaitingApproval => ("awaiting_approval", None),
        MailApprovalState::Approved { device } if rec.expires_at <= now => {
            ("expired", Some(device.as_str()))
        }
        MailApprovalState::Approved { device } => ("approved", Some(device.as_str())),
        MailApprovalState::Declined { device } => ("declined", Some(device.as_str())),
        MailApprovalState::Consumed => ("sent", None),
    };
    (
        StatusCode::OK,
        Json(json!({
            "approval": {
                "approvalId": rec.approval_id,
                "payloadHash": rec.payload_hash,
                "state": state_str,
                "expiresAt": rec.expires_at,
                "decidedBy": decided_by,
            }
        })),
    )
        .into_response()
}

#[cfg(not(feature = "scripts"))]
pub(crate) async fn get_mail_approval() -> Response {
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Mail API is unavailable in this build.",
        "unavailable",
    )
}

#[cfg(feature = "scripts")]
pub(crate) async fn send_mail(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    Json(req): Json<SendMailHttpRequest>,
) -> Response {
    if let Err(resp) = SEND_LIMITER.check(&caller) {
        return resp;
    }
    let now = (state.now_fn)();
    let (accounts, tokens) = load_accounts_and_tokens(&state, now).await;
    let account_email = match crate::subscriptions::mail::resolve_send_account_email(
        &accounts,
        req.mail.account.as_deref(),
    ) {
        Ok(email) => email,
        Err(err) => return map_mail_error(err),
    };
    let payload_hash = mail_payload_hash(&account_email, &req.mail);

    if let Some(approval_id) = req.approval_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        if let Err(resp) = consume_approved_mail(approval_id, &caller, &payload_hash, now) {
            return resp;
        }
        let deadline = Instant::now() + REQUEST_TIMEOUT;
        return match crate::subscriptions::mail::send_mail(&accounts, &req.mail, deadline, &tokens)
            .await
        {
            Ok(sent) => (StatusCode::OK, Json(json!({ "sent": sent }))).into_response(),
            Err(err) => map_mail_error(err),
        };
    }

    // No approvalId: open a signed owner approval in Rocky and return 202.
    let mut rand = [0u8; 8];
    let _ = getrandom::getrandom(&mut rand);
    let approval_id = format!("{MAIL_APPROVAL_PREFIX}{}", hex::encode(rand));
    let expires_at = now + MAIL_APPROVAL_SECS;
    let view = mail_approval_view(
        &approval_id,
        &caller,
        &account_email,
        &req.mail,
        &payload_hash,
        now,
        expires_at,
    );
    let payload = match serde_json::to_string(&view) {
        Ok(p) => p,
        Err(e) => return error(StatusCode::INTERNAL_SERVER_ERROR, e.to_string(), "unavailable"),
    };
    if let Err(e) = state
        .client
        .upsert_open_approval(&ApprovalRow {
            approval_id: approval_id.clone(),
            machine: format!("{MAIL_APPROVAL_MACHINE_PREFIX}{caller}"),
            thread_id: String::new(),
            request_id: payload_hash.clone(),
            payload,
            state: "open".into(),
            created_at: now,
            updated_at: now,
        })
        .await
    {
        return error(
            StatusCode::SERVICE_UNAVAILABLE,
            format!("Could not open email approval: {e}"),
            "unavailable",
        );
    }
    MAIL_APPROVALS
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .insert(
            approval_id.clone(),
            MailApprovalRecord {
                approval_id: approval_id.clone(),
                caller,
                payload_hash: payload_hash.clone(),
                expires_at,
                state: MailApprovalState::AwaitingApproval,
            },
        );
    (
        StatusCode::ACCEPTED,
        Json(json!({
            "approval": {
                "approvalId": approval_id,
                "payloadHash": payload_hash,
                "state": "awaiting_approval",
                "expiresAt": expires_at,
            }
        })),
    )
        .into_response()
}

#[cfg(not(feature = "scripts"))]
pub(crate) async fn send_mail() -> Response {
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Mail API is unavailable in this build.",
        "unavailable",
    )
}

#[cfg(feature = "scripts")]
fn map_mail_error(err: String) -> Response {
    let lower = err.to_lowercase();
    if lower.contains("not found") || lower.contains("no message") {
        error(StatusCode::NOT_FOUND, err, "not_found")
    } else if lower.contains("no mail account")
        || lower.contains("multiple mail accounts")
        || lower.contains("must ")
        || lower.contains("invalid")
        || lower.contains("non-ascii")
        || lower.contains("required")
        || lower.contains("too large")
    {
        error(StatusCode::BAD_REQUEST, err, "invalid")
    } else {
        error(StatusCode::BAD_GATEWAY, err, "unavailable")
    }
}

#[cfg(all(test, feature = "scripts"))]
mod tests {
    use super::*;
    use crate::subscriptions::mail::SendMailRequest;

    fn sample_req(subject: &str) -> SendMailRequest {
        SendMailRequest {
            to: vec!["alice@example.com".into()],
            cc: vec!["bob@example.com".into()],
            bcc: vec!["hidden@example.com".into()],
            subject: subject.into(),
            text: Some("Hello world".into()),
            html: None,
            account: Some("me@example.com".into()),
            in_reply_to: None,
            references: vec![],
            attachments: vec![],
        }
    }

    #[test]
    fn rate_limiter_blocks_after_limit() {
        let limiter = RateLimiter::new(MAX_MAIL_SEARCHES, Duration::from_secs(60));
        for _ in 0..MAX_MAIL_SEARCHES {
            assert!(limiter.check("dev-a").is_ok());
        }
        let blocked = limiter.check("dev-a").unwrap_err();
        assert_eq!(blocked.status(), StatusCode::TOO_MANY_REQUESTS);
        assert!(limiter.check("dev-b").is_ok());
    }

    #[test]
    fn parse_since_accepts_unix_and_iso_and_rejects_garbage() {
        assert_eq!(parse_since(None).unwrap(), None);
        assert_eq!(parse_since(Some("1700000000")).unwrap(), Some(1700000000.0));
        assert_eq!(
            parse_since(Some("2026-12-01")).unwrap(),
            Some(1796083200.0)
        );
        assert!(parse_since(Some("2026-12-01T10:00:00Z")).unwrap().is_some());
        assert_eq!(
            parse_since(Some("not-a-date")).unwrap_err().status(),
            StatusCode::BAD_REQUEST
        );
    }

    #[test]
    fn mail_approval_approve_replay_deny_expire_and_payload_swap() {
        let now = 1_700_000_000;
        let req = sample_req("Quarterly report");
        let hash = mail_payload_hash("me@example.com", &req);
        let swapped_hash = mail_payload_hash("me@example.com", &sample_req("Tampered subject"));
        assert_ne!(hash, swapped_hash);

        let mut map = MAIL_APPROVALS.lock().unwrap_or_else(|e| e.into_inner());
        map.insert(
            "mail:t-approved".into(),
            MailApprovalRecord {
                approval_id: "mail:t-approved".into(),
                caller: "dev-host".into(),
                payload_hash: hash.clone(),
                expires_at: now + 600,
                state: MailApprovalState::Approved {
                    device: "pixel".into(),
                },
            },
        );
        map.insert(
            "mail:t-denied".into(),
            MailApprovalRecord {
                approval_id: "mail:t-denied".into(),
                caller: "dev-host".into(),
                payload_hash: hash.clone(),
                expires_at: now + 600,
                state: MailApprovalState::Declined {
                    device: "pixel".into(),
                },
            },
        );
        map.insert(
            "mail:t-expired".into(),
            MailApprovalRecord {
                approval_id: "mail:t-expired".into(),
                caller: "dev-host".into(),
                payload_hash: hash.clone(),
                expires_at: now - 1,
                state: MailApprovalState::Approved {
                    device: "pixel".into(),
                },
            },
        );
        map.insert(
            "mail:t-pending".into(),
            MailApprovalRecord {
                approval_id: "mail:t-pending".into(),
                caller: "dev-host".into(),
                payload_hash: hash.clone(),
                expires_at: now + 600,
                state: MailApprovalState::AwaitingApproval,
            },
        );
        drop(map);

        // Unapproved fails with 403.
        assert_eq!(
            consume_approved_mail("mail:t-pending", "dev-host", &hash, now)
                .unwrap_err()
                .status(),
            StatusCode::FORBIDDEN
        );
        // Denied fails with 403.
        assert_eq!(
            consume_approved_mail("mail:t-denied", "dev-host", &hash, now)
                .unwrap_err()
                .status(),
            StatusCode::FORBIDDEN
        );
        // Expired fails with 410.
        assert_eq!(
            consume_approved_mail("mail:t-expired", "dev-host", &hash, now)
                .unwrap_err()
                .status(),
            StatusCode::GONE
        );
        // Payload swap after approval fails with 409.
        assert_eq!(
            consume_approved_mail("mail:t-approved", "dev-host", &swapped_hash, now)
                .unwrap_err()
                .status(),
            StatusCode::CONFLICT
        );
        // Exact match succeeds once.
        assert!(consume_approved_mail("mail:t-approved", "dev-host", &hash, now).is_ok());
        // Replay of the same approval fails with 409.
        assert_eq!(
            consume_approved_mail("mail:t-approved", "dev-host", &hash, now)
                .unwrap_err()
                .status(),
            StatusCode::CONFLICT
        );
    }
}
