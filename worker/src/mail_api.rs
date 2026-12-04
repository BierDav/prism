//! Mail HTTP surface for the Prism SDK (`docs/prism-sdk.md`):
//!
//! - `GET /v1/mail/search`: read-only search across the owner's configured mail
//!   accounts (`mail.accounts`, IMAP EXAMINE/BODY.PEEK or JMAP, QuickMe XOAUTH2).
//! - `GET /v1/mail/messages/{id}[?account=…]`: read-only inspection of one
//!   message's metadata headers, body, and attachment metadata.
//! - `POST /v1/mail/send`: owner-approved email sending / replying (with To, CC,
//!   BCC, In-Reply-To, References, HTML/text, and attachments) over SMTP or JMAP.
//!   Without `approvalId`, validates the payload via a dry-run MIME build, opens
//!   a signed approval in Rocky (`mail:<id>`), and returns `202 Accepted`. With
//!   `approvalId`, re-verifies the owner's SSH signature against `cfg.devices`,
//!   checks payload hash + expiry, atomically claims the approval (`sending`),
//!   sends, and records `sent` or `failed`.
//! - `GET /v1/mail/approvals/{id}`: polls the approval's state.
//!
//! Every route passes through `authorize()` (`MailRead` for search/get,
//! `MailWrite` for send/approvals), is rate-limited per caller identity, and
//! never includes passwords or tokens in responses, logs, or errors.

use crate::admin::error;
use crate::approvals::{
    APPROVAL_NAMESPACE, ApprovalDetail, ApprovalOption, ApprovalView, verify_sshsig,
};
use crate::authorize::MachineIdentity;
use crate::config::Config;
use crate::http::AppState;
use crate::push::Pusher;
use axum::{
    Extension, Json,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::{ApprovalRow, Notification, PrismClient, sha256_hex, truncate};
use serde::{Deserialize, Serialize};
use serde_json::json;
#[cfg(feature = "scripts")]
use std::collections::{HashMap, VecDeque};
#[cfg(feature = "scripts")]
use std::sync::{LazyLock, Mutex};
#[cfg(feature = "scripts")]
use std::time::{Duration, Instant};

/// Prefix of Rocky `approvals` rows opened for SDK mail sends.
pub const MAIL_APPROVAL_PREFIX: &str = rocky_prism::MAIL_APPROVAL_PREFIX;
#[cfg(feature = "scripts")]
const MAIL_APPROVAL_MACHINE_PREFIX: &str = rocky_prism::MAIL_APPROVAL_PREFIX;
/// How long an email send approval stays valid (15 minutes).
pub const MAIL_APPROVAL_SECS: i64 = 15 * 60;

/// Maximum JSON body for `POST /v1/mail/send` (16 MiB, allowing base64 attachments).
pub(crate) const MAX_SEND_BODY_BYTES: usize = 16 << 20;

/// Maximum body length (in characters) shown in full on the owner's approval card.
/// Larger bodies are refused rather than silently truncated.
#[cfg(feature = "scripts")]
pub const MAX_APPROVAL_BODY_CHARS: usize = 8 * 1024;

/// Maximum mail searches/reads per caller per window, matching the script
/// runtime's `MAX_MAIL_SEARCHES`.
pub const MAX_MAIL_SEARCHES: usize = 10;
/// Maximum mail sends per caller per window.
pub const MAX_MAIL_SENDS: usize = 10;
/// Maximum approval status polls per caller per window.
pub const MAX_MAIL_POLLS: usize = 60;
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
#[cfg(feature = "scripts")]
static POLL_LIMITER: LazyLock<RateLimiter> =
    LazyLock::new(|| RateLimiter::new(MAX_MAIL_POLLS, RATE_WINDOW));

// --- Mail send approval state machine (persisted in Rocky `approvals`) ------

const STATE_OPEN: &str = "open";
const STATE_APPROVED_PREFIX: &str = "approved:";
const STATE_DECLINED_PREFIX: &str = "declined:";
#[cfg(feature = "scripts")]
const STATE_SENDING: &str = "sending";
#[cfg(feature = "scripts")]
const STATE_SENT: &str = "sent";
#[cfg(feature = "scripts")]
const STATE_FAILED: &str = "failed";
const STATE_CLOSED: &str = "closed";

#[derive(Clone, Debug, Serialize, Deserialize)]
struct SignedMailDecision {
    device: String,
    message: String,
    signature: String,
}

#[cfg(feature = "scripts")]
fn approval_caller(row: &ApprovalRow) -> &str {
    row.machine
        .strip_prefix(MAIL_APPROVAL_MACHINE_PREFIX)
        .unwrap_or(&row.machine)
}

#[cfg(feature = "scripts")]
fn mail_machine_key(caller: &str) -> String {
    format!("{MAIL_APPROVAL_MACHINE_PREFIX}{caller}")
}

/// Records the owner's signed decision from `approvals::process_approval_answer`
/// directly in Rocky's `approvals` table along with the signed proof so the
/// sending host can re-verify the signature against `cfg.devices`.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn answer_mail_approval(
    client: &PrismClient,
    pusher: &Pusher,
    stored: &ApprovalRow,
    decision: &str,
    device: &str,
    message: &str,
    signature: &str,
    now: i64,
) -> Result<(), String> {
    let view: ApprovalView = serde_json::from_str(&stored.payload)
        .map_err(|_| "Invalid stored mail approval.".to_string())?;
    if view.expires_at != 0 && view.expires_at <= now {
        let _ = client
            .transition_approval_state(&stored.approval_id, STATE_OPEN, STATE_CLOSED, now)
            .await;
        push_approval_closed(client, pusher, &stored.approval_id, now).await;
        return Err("This email approval expired.".into());
    }
    let next_state = if decision == "accept" {
        let proof = serde_json::to_string(&SignedMailDecision {
            device: device.to_string(),
            message: message.to_string(),
            signature: signature.to_string(),
        })
        .map_err(|e| e.to_string())?;
        format!("{STATE_APPROVED_PREFIX}{proof}")
    } else {
        format!("{STATE_DECLINED_PREFIX}{device}")
    };
    let transitioned = client
        .transition_approval_state(&stored.approval_id, STATE_OPEN, &next_state, now)
        .await
        .map_err(|e| e.to_string())?;
    if !transitioned {
        return Err("This email approval was already decided.".into());
    }
    push_approval_closed(client, pusher, &stored.approval_id, now).await;
    Ok(())
}

async fn push_approval_closed(client: &PrismClient, pusher: &Pusher, approval_id: &str, now: i64) {
    let n = Notification {
        kind: "approval.closed".into(),
        key: format!("approval.closed:{approval_id}"),
        time: now,
        title: "Approval closed".into(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
}

#[cfg(feature = "scripts")]
async fn push_approval_pending(
    client: &PrismClient,
    pusher: &Pusher,
    approval_id: &str,
    title: &str,
    summary: &str,
    now: i64,
) {
    let n = Notification {
        kind: "approval.pending".into(),
        key: format!("approval.pending:{approval_id}"),
        time: now,
        title: title.to_string(),
        body: summary.to_string(),
        ..Notification::default()
    };
    let _ = pusher.deliver(client, &[n], now).await;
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
/// device key. Shows the full payload including exact envelope recipients
/// ("Delivers to") and renders text bodies with `lines: true`.
#[cfg(feature = "scripts")]
pub fn mail_approval_view(
    approval_id: &str,
    machine: &str,
    account_email: &str,
    req: &crate::subscriptions::mail::SendMailRequest,
    envelope_rcpts: &[String],
    now: i64,
    expires_at: i64,
) -> Result<ApprovalView, Response> {
    if let Some(t) = req.text.as_deref()
        && t.chars().count() > MAX_APPROVAL_BODY_CHARS
    {
        return Err(error(
            StatusCode::BAD_REQUEST,
            format!(
                "Email text body exceeds the approval display limit ({MAX_APPROVAL_BODY_CHARS} characters)."
            ),
            "invalid",
        ));
    }
    if let Some(h) = req.html.as_deref()
        && h.chars().count() > MAX_APPROVAL_BODY_CHARS
    {
        return Err(error(
            StatusCode::BAD_REQUEST,
            format!(
                "Email HTML body exceeds the approval display limit ({MAX_APPROVAL_BODY_CHARS} characters)."
            ),
            "invalid",
        ));
    }
    let detail = |label: &str, value: String, code: bool, lines: bool| ApprovalDetail {
        label: label.into(),
        value,
        code,
        lines,
    };
    let mut details = vec![
        detail("Account", account_email.to_string(), true, false),
        detail("Delivers to", envelope_rcpts.join(", "), true, false),
        detail("To", req.to.join(", "), false, false),
    ];
    if !req.cc.is_empty() {
        details.push(detail("Cc", req.cc.join(", "), false, false));
    }
    if !req.bcc.is_empty() {
        details.push(detail("Bcc", req.bcc.join(", "), false, false));
    }
    details.push(detail("Subject", req.subject.clone(), false, false));
    if let Some(irt) = req
        .in_reply_to
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        details.push(detail("In-Reply-To", irt.to_string(), true, false));
    }
    if !req.references.is_empty() {
        details.push(detail("References", req.references.join(" "), true, false));
    }
    if let Some(text) = req.text.as_deref().filter(|s| !s.is_empty()) {
        let label = if req.html.as_deref().is_some_and(|s| !s.is_empty()) {
            "Body (text)"
        } else {
            "Body"
        };
        details.push(detail(label, text.to_string(), false, true));
    }
    if let Some(html) = req.html.as_deref().filter(|s| !s.is_empty()) {
        details.push(detail("Body (HTML)", html.to_string(), true, true));
    }
    if !req.attachments.is_empty() {
        let summary = req
            .attachments
            .iter()
            .map(|a| {
                let ct = a
                    .content_type
                    .as_deref()
                    .unwrap_or("application/octet-stream");
                let clean: Vec<u8> = a
                    .content_base64
                    .bytes()
                    .filter(|b| !b.is_ascii_whitespace())
                    .collect();
                let size = data_encoding::BASE64
                    .decode(&clean)
                    .map(|b| b.len())
                    .unwrap_or(0);
                format!("{} ({ct}, {size} bytes)", a.filename)
            })
            .collect::<Vec<_>>()
            .join(", ");
        details.push(detail("Attachments", summary, false, false));
    }
    details.push(detail(
        "Asked by",
        format!("An agent on {machine}"),
        false,
        false,
    ));
    let summary_source = req
        .text
        .as_deref()
        .or(req.html.as_deref())
        .unwrap_or_default();
    Ok(ApprovalView {
        id: approval_id.to_string(),
        title: truncate(&format!("Send email: {}", req.subject), 200),
        source: format!("An agent on {machine}"),
        requested_at: now,
        expires_at,
        summary: truncate(summary_source, 300),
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
    })
}

/// Validates the owner's SSH signature against `cfg.devices`, verifies caller,
/// expiry, and payload hash, and atomically claims the approval (`sending`) in
/// Rocky so concurrent consumers cannot double-send.
#[cfg(feature = "scripts")]
async fn consume_approved_mail(
    client: &PrismClient,
    cfg: &Config,
    approval_id: &str,
    caller: &str,
    payload_hash: &str,
    now: i64,
) -> Result<(), Response> {
    if !approval_id.starts_with(MAIL_APPROVAL_PREFIX) {
        return Err(error(
            StatusCode::BAD_REQUEST,
            "Invalid email approval ID.",
            "invalid",
        ));
    }
    let row = match client.get_approval(approval_id).await {
        Ok(Some(r)) => r,
        Ok(None) => {
            return Err(error(
                StatusCode::NOT_FOUND,
                "Email approval not found.",
                "not_found",
            ));
        }
        Err(e) => {
            return Err(error(
                StatusCode::SERVICE_UNAVAILABLE,
                format!("Could not read email approval: {e}"),
                "unavailable",
            ));
        }
    };
    if approval_caller(&row) != caller {
        return Err(error(
            StatusCode::FORBIDDEN,
            "Only the host that requested this email approval may send it.",
            "forbidden",
        ));
    }
    let expires_at = serde_json::from_str::<ApprovalView>(&row.payload)
        .map(|v| v.expires_at)
        .unwrap_or(0);
    if matches!(row.state.as_str(), STATE_SENDING | STATE_SENT | STATE_FAILED) {
        return Err(error(
            StatusCode::CONFLICT,
            "This email approval was already used.",
            "approval_replayed",
        ));
    }
    if expires_at != 0 && expires_at <= now {
        return Err(error(
            StatusCode::GONE,
            "This email approval expired.",
            "approval_expired",
        ));
    }
    if row.state == STATE_OPEN {
        return Err(error(
            StatusCode::FORBIDDEN,
            "This email is still waiting for the owner's approval.",
            "approval_required",
        ));
    }
    if row.state.starts_with(STATE_DECLINED_PREFIX) {
        return Err(error(
            StatusCode::FORBIDDEN,
            "The owner declined sending this email.",
            "approval_denied",
        ));
    }
    if row.state == STATE_CLOSED {
        return Err(error(
            StatusCode::GONE,
            "This email approval expired.",
            "approval_expired",
        ));
    }
    let Some(proof_json) = row.state.strip_prefix(STATE_APPROVED_PREFIX) else {
        return Err(error(
            StatusCode::CONFLICT,
            "This email approval is in an unexpected state.",
            "conflict",
        ));
    };
    let proof: SignedMailDecision = serde_json::from_str(proof_json).map_err(|_| {
        error(
            StatusCode::FORBIDDEN,
            "Email approval is missing a valid signed decision.",
            "forbidden",
        )
    })?;
    let pubkey = cfg
        .devices
        .get(&proof.device)
        .map(|d| d.key.as_str())
        .filter(|k| !k.trim().is_empty())
        .ok_or_else(|| {
            error(
                StatusCode::FORBIDDEN,
                "Approving device is not trusted in configuration.",
                "forbidden",
            )
        })?;
    verify_sshsig(
        pubkey,
        APPROVAL_NAMESPACE,
        proof.message.as_bytes(),
        &proof.signature,
    )
    .map_err(|_| {
        error(
            StatusCode::FORBIDDEN,
            "Email approval signature verification failed.",
            "forbidden",
        )
    })?;
    let stored_view: ApprovalView = serde_json::from_str(&row.payload).map_err(|_| {
        error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Stored email approval payload is invalid.",
            "unavailable",
        )
    })?;
    let mut signed_view: ApprovalView = serde_json::from_str(&proof.message).map_err(|_| {
        error(
            StatusCode::FORBIDDEN,
            "Signed approval message is not a valid ApprovalView.",
            "forbidden",
        )
    })?;
    let signed_decision = signed_view.decision.clone();
    signed_view.decision = stored_view.decision.clone();
    let expected_suffix = format!(".{payload_hash}");
    if row.request_id != payload_hash || !signed_view.id.ends_with(&expected_suffix) {
        return Err(error(
            StatusCode::CONFLICT,
            "The email payload changed after approval; request a new approval.",
            "payload_mismatch",
        ));
    }
    if signed_view.id != approval_id || signed_decision != "accept" || signed_view != stored_view {
        return Err(error(
            StatusCode::FORBIDDEN,
            "Signed approval message does not match this email approval.",
            "forbidden",
        ));
    }
    let claimed = client
        .transition_approval_state(approval_id, &row.state, STATE_SENDING, now)
        .await
        .map_err(|e| {
            error(
                StatusCode::SERVICE_UNAVAILABLE,
                format!("Could not claim email approval: {e}"),
                "unavailable",
            )
        })?;
    if !claimed {
        return Err(error(
            StatusCode::CONFLICT,
            "This email approval was already used.",
            "approval_replayed",
        ));
    }
    Ok(())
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
#[derive(Debug, Serialize, Deserialize)]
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
    if let Err(resp) = POLL_LIMITER.check(&caller) {
        return resp;
    }
    let now = (state.now_fn)();
    let row = match state.client.get_approval(&id).await {
        Ok(Some(r)) if r.approval_id.starts_with(MAIL_APPROVAL_PREFIX) => r,
        Ok(_) => {
            return error(
                StatusCode::NOT_FOUND,
                "Email approval not found.",
                "not_found",
            );
        }
        Err(e) => {
            return error(
                StatusCode::SERVICE_UNAVAILABLE,
                format!("Could not read email approval: {e}"),
                "unavailable",
            );
        }
    };
    if approval_caller(&row) != caller {
        return error(StatusCode::FORBIDDEN, "Not your email approval.", "forbidden");
    }
    let expires_at = serde_json::from_str::<ApprovalView>(&row.payload)
        .map(|v| v.expires_at)
        .unwrap_or(0);
    let (state_str, decided_by): (&str, Option<String>) = if row.state == STATE_SENT {
        ("sent", None)
    } else if row.state == STATE_FAILED {
        ("failed", None)
    } else if row.state == STATE_SENDING {
        ("sending", None)
    } else if let Some(device) = row.state.strip_prefix(STATE_DECLINED_PREFIX) {
        ("declined", Some(device.to_string()))
    } else if let Some(proof_json) = row.state.strip_prefix(STATE_APPROVED_PREFIX) {
        let device = serde_json::from_str::<SignedMailDecision>(proof_json)
            .ok()
            .map(|p| p.device);
        if expires_at != 0 && expires_at <= now {
            ("expired", device)
        } else {
            ("approved", device)
        }
    } else if row.state == STATE_CLOSED || (expires_at != 0 && expires_at <= now) {
        ("expired", None)
    } else {
        ("awaiting_approval", None)
    };
    (
        StatusCode::OK,
        Json(json!({
            "approval": {
                "approvalId": row.approval_id,
                "payloadHash": row.request_id,
                "state": state_str,
                "expiresAt": expires_at,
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

    if let Some(approval_id) = req
        .approval_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        // Approved sends must run on the cluster leader (with the leader's own
        // `cfg.devices`), never locally on a dev host's `prism host` loopback.
        if state.host_token.is_some() {
            let Some(cluster_url) = state
                .host_cluster_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            else {
                return error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Approved email sends must be executed by the cluster leader, not a dev host.",
                    "unavailable",
                );
            };
            let Some(token) = state.host_token.as_deref() else {
                return error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "Missing host token to forward approved email send to cluster leader.",
                    "unavailable",
                );
            };
            let url = format!("{}/v1/mail/send", cluster_url.trim_end_matches('/'));
            let http = reqwest::Client::builder()
                .timeout(REQUEST_TIMEOUT + Duration::from_secs(15))
                .build()
                .unwrap_or_default();
            return match http
                .post(&url)
                .bearer_auth(token)
                .json(&req)
                .send()
                .await
            {
                Ok(resp) => {
                    let status = StatusCode::from_u16(resp.status().as_u16())
                        .unwrap_or(StatusCode::BAD_GATEWAY);
                    let body = resp.bytes().await.unwrap_or_default();
                    (
                        status,
                        [(axum::http::header::CONTENT_TYPE, "application/json")],
                        body,
                    )
                        .into_response()
                }
                Err(e) if e.is_timeout() => error(
                    StatusCode::GATEWAY_TIMEOUT,
                    "Timed out waiting for cluster leader to send email; delivery outcome is uncertain (do not blindly retry without checking Sent).",
                    "outcome_uncertain",
                ),
                Err(e) => error(
                    StatusCode::BAD_GATEWAY,
                    format!("Could not forward approved email send to cluster leader: {e}"),
                    "unavailable",
                ),
            };
        }
        // Only the cluster leader may claim and send an approved email so two
        // pods behind ingress cannot both pass a local compare-and-set.
        if let Ok(Some(mark)) = state.client.leader_mark().await
            && !mark.worker.is_empty()
            && mark.worker != state.node
        {
            return error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Approved email sends must run on the cluster leader; retry shortly.",
                "not_leader",
            );
        }
        if let Err(resp) = consume_approved_mail(
            &state.client,
            &state.cfg,
            approval_id,
            &caller,
            &payload_hash,
            now,
        )
        .await
        {
            return resp;
        }
        let deadline = Instant::now() + REQUEST_TIMEOUT;
        return match crate::subscriptions::mail::send_mail(&accounts, &req.mail, deadline, &tokens)
            .await
        {
            Ok(sent) => {
                let _ = state
                    .client
                    .transition_approval_state(approval_id, STATE_SENDING, STATE_SENT, now)
                    .await;
                (StatusCode::OK, Json(json!({ "sent": sent }))).into_response()
            }
            Err(err) => {
                let _ = state
                    .client
                    .transition_approval_state(approval_id, STATE_SENDING, STATE_FAILED, now)
                    .await;
                map_mail_error(err)
            }
        };
    }

    // Dry-run MIME build and address validation before opening an approval so
    // invalid recipients, non-ASCII addresses, or bad attachments fail up front.
    let (_dry_mime, envelope_rcpts) = match crate::subscriptions::mail::build_mime_message(
        &account_email,
        &req.mail,
        "<dry-run@prism.local>",
        "Thu, 01 Jan 1970 00:00:00 +0000",
    ) {
        Ok(v) => v,
        Err(err) => return map_mail_error(err),
    };

    // Dedupe or cap open mail approvals per caller using `mail:<caller>` so
    // `scan_one_session` (which queries `session.machine`) never closes them.
    let machine_key = mail_machine_key(&caller);
    if let Ok(open) = state.client.list_open_approvals(Some(&machine_key)).await {
        for row in open {
            if !row.approval_id.starts_with(MAIL_APPROVAL_PREFIX) {
                continue;
            }
            let exp = serde_json::from_str::<ApprovalView>(&row.payload)
                .map(|v| v.expires_at)
                .unwrap_or(0);
            if exp != 0 && exp <= now {
                let _ = state
                    .client
                    .transition_approval_state(&row.approval_id, STATE_OPEN, STATE_CLOSED, now)
                    .await;
                continue;
            }
            if row.request_id == payload_hash {
                return (
                    StatusCode::ACCEPTED,
                    Json(json!({
                        "approval": {
                            "approvalId": row.approval_id,
                            "payloadHash": row.request_id,
                            "state": "awaiting_approval",
                            "expiresAt": exp,
                        }
                    })),
                )
                    .into_response();
            }
            return error(
                StatusCode::TOO_MANY_REQUESTS,
                "Another email approval is already pending for this host.",
                "rate_limited",
            );
        }
    }

    // No approvalId: open a signed owner approval in Rocky and return 202.
    let mut rand = [0u8; 8];
    if let Err(e) = getrandom::getrandom(&mut rand) {
        return error(
            StatusCode::INTERNAL_SERVER_ERROR,
            format!("Could not generate approval ID: {e}"),
            "unavailable",
        );
    }
    let approval_id = format!("{MAIL_APPROVAL_PREFIX}{}.{payload_hash}", hex::encode(rand));
    let expires_at = now + MAIL_APPROVAL_SECS;
    let view = match mail_approval_view(
        &approval_id,
        &caller,
        &account_email,
        &req.mail,
        &envelope_rcpts,
        now,
        expires_at,
    ) {
        Ok(v) => v,
        Err(resp) => return resp,
    };
    let payload = match serde_json::to_string(&view) {
        Ok(p) => p,
        Err(e) => {
            return error(
                StatusCode::INTERNAL_SERVER_ERROR,
                e.to_string(),
                "unavailable",
            );
        }
    };
    if let Err(e) = state
        .client
        .upsert_open_approval(&ApprovalRow {
            approval_id: approval_id.clone(),
            machine: machine_key,
            thread_id: String::new(),
            request_id: payload_hash.clone(),
            payload,
            state: STATE_OPEN.into(),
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
    let pusher = Pusher::new(
        &state.cfg.push.url,
        &state.cfg.push.topic,
        std::sync::Arc::new(|k| std::env::var(k).ok()),
    );
    push_approval_pending(
        &state.client,
        &pusher,
        &approval_id,
        &view.title,
        &view.summary,
        now,
    )
    .await;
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
        || lower.contains("not supported")
    {
        error(StatusCode::BAD_REQUEST, err, "invalid")
    } else {
        error(StatusCode::BAD_GATEWAY, err, "unavailable")
    }
}

#[cfg(all(test, feature = "scripts"))]
mod tests {
    use super::*;
    use crate::subscriptions::mail::{MailAttachmentInput, SendMailRequest};
    use ed25519_dalek::{Signer, SigningKey};

    fn sample_req(subject: &str) -> SendMailRequest {
        SendMailRequest {
            to: vec!["alice@example.com".into()],
            cc: vec!["bob@example.com".into()],
            bcc: vec!["hidden@example.com".into()],
            subject: subject.into(),
            text: Some("Hello\nworld".into()),
            html: Some("<p>Hello world</p>".into()),
            account: Some("me@example.com".into()),
            in_reply_to: Some("<orig@example.com>".into()),
            references: vec!["<root@example.com>".into(), "<orig@example.com>".into()],
            attachments: vec![MailAttachmentInput {
                filename: "report.pdf".into(),
                content_type: Some("application/pdf".into()),
                content_base64: data_encoding::BASE64.encode(b"pdf-bytes"),
            }],
        }
    }

    fn test_ed25519_sshsig(message: &str) -> (String, String) {
        use sha2::{Digest, Sha512};
        let sk = SigningKey::from_bytes(&[7u8; 32]);
        let vk = sk.verifying_key();
        let mut pub_blob = Vec::new();
        let push_str = |buf: &mut Vec<u8>, s: &[u8]| {
            buf.extend_from_slice(&(s.len() as u32).to_be_bytes());
            buf.extend_from_slice(s);
        };
        push_str(&mut pub_blob, b"ssh-ed25519");
        push_str(&mut pub_blob, vk.as_bytes());
        let pubkey_line = format!("ssh-ed25519 {}", data_encoding::BASE64.encode(&pub_blob));

        let hash = Sha512::digest(message.as_bytes());
        let mut signed_data = Vec::new();
        signed_data.extend_from_slice(b"SSHSIG");
        push_str(&mut signed_data, APPROVAL_NAMESPACE.as_bytes());
        push_str(&mut signed_data, b"");
        push_str(&mut signed_data, b"sha512");
        push_str(&mut signed_data, &hash);
        let sig = sk.sign(&signed_data);

        let mut sig_blob = Vec::new();
        push_str(&mut sig_blob, b"ssh-ed25519");
        push_str(&mut sig_blob, &sig.to_bytes());

        let mut blob = Vec::new();
        blob.extend_from_slice(b"SSHSIG");
        blob.extend_from_slice(&1u32.to_be_bytes());
        push_str(&mut blob, &pub_blob);
        push_str(&mut blob, APPROVAL_NAMESPACE.as_bytes());
        push_str(&mut blob, b"");
        push_str(&mut blob, b"sha512");
        push_str(&mut blob, &sig_blob);
        let armored = format!(
            "-----BEGIN SSH SIGNATURE-----\n{}\n-----END SSH SIGNATURE-----",
            data_encoding::BASE64.encode(&blob)
        );
        (pubkey_line, armored)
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
        assert_eq!(
            parse_since(Some("1700000000")).unwrap(),
            Some(1700000000.0)
        );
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
    fn approval_view_shows_envelope_full_payload_and_lines() {
        let now = 1_700_000_000;
        let req = sample_req("Quarterly report");
        let rcpts = vec![
            "alice@example.com".to_string(),
            "bob@example.com".to_string(),
            "hidden@example.com".to_string(),
        ];
        let view = mail_approval_view(
            "mail:1",
            "dev-host",
            "me@example.com",
            &req,
            &rcpts,
            now,
            now + 900,
        )
        .unwrap();
        let delivers = view
            .details
            .iter()
            .find(|d| d.label == "Delivers to")
            .unwrap();
        assert_eq!(
            delivers.value,
            "alice@example.com, bob@example.com, hidden@example.com"
        );
        let body = view
            .details
            .iter()
            .find(|d| d.label == "Body (text)")
            .unwrap();
        assert!(body.lines);
        assert!(view.details.iter().any(|d| d.label == "Body (HTML)"));
        assert!(!view.details.iter().any(|d| d.label == "Payload SHA-256"));
    }

    #[tokio::test]
    async fn mail_approval_real_phone_path_verifies_signature_rejects_forged_and_double_spend() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().display().to_string();
        let client = PrismClient::open_or_create(path, None).await.unwrap();
        let pusher = Pusher::new("", "", std::sync::Arc::new(|_| None));
        let now = 1_700_000_000;

        let req = sample_req("Quarterly report");
        let hash = mail_payload_hash("me@example.com", &req);
        let approval_id = format!("{MAIL_APPROVAL_PREFIX}sig1.{hash}");

        let view = mail_approval_view(
            &approval_id,
            "dev-host",
            "me@example.com",
            &req,
            &["alice@example.com".into()],
            now,
            now + 600,
        )
        .unwrap();
        // Serialize exactly like Kotlin's `Approvals.message(approval)` (including `"lines"`).
        let signed_json = serde_json::to_string(&view).unwrap();
        assert!(signed_json.contains("\"lines\":true"));
        assert!(signed_json.contains("\"lines\":false"));
        let (pubkey, sig) = test_ed25519_sshsig(&signed_json);
        let mut cfg = Config::default();
        cfg.devices
            .insert("pixel".into(), crate::config::DeviceConfig { key: pubkey });

        client
            .upsert_open_approval(&ApprovalRow {
                approval_id: approval_id.clone(),
                machine: mail_machine_key("dev-host"),
                thread_id: String::new(),
                request_id: hash.clone(),
                payload: signed_json.clone(),
                state: STATE_OPEN.into(),
                created_at: now,
                updated_at: now,
            })
            .await
            .unwrap();

        // Drive the real phone path: base64(JSON) -> `process_approval_answer` -> `consume_approved_mail`.
        let answer_req = rocky_prism::ApprovalAnswerRow {
            request_id: "ans-1".into(),
            approval_id: approval_id.clone(),
            requested_by: "pixel".into(),
            requested_at: now + 1,
            message: data_encoding::BASE64.encode(signed_json.as_bytes()),
            signature: sig,
            claimed_by: None,
            claimed_at: None,
            done_at: None,
            error: String::new(),
        };
        crate::approvals::process_approval_answer(
            &client,
            &cfg,
            &pusher,
            &answer_req,
            &[],
            now + 1,
        )
        .await
        .expect("real phone approval answer must succeed");

        // Payload mismatch is rejected with 409 before consuming.
        let wrong_hash = mail_payload_hash("me@example.com", &sample_req("Tampered subject"));
        let err = consume_approved_mail(&client, &cfg, &approval_id, "dev-host", &wrong_hash, now + 2)
            .await
            .unwrap_err();
        assert_eq!(err.status(), StatusCode::CONFLICT);

        // Two concurrent consumers: exactly one succeeds, the other gets 409.
        let (r1, r2) = tokio::join!(
            consume_approved_mail(&client, &cfg, &approval_id, "dev-host", &hash, now + 2),
            consume_approved_mail(&client, &cfg, &approval_id, "dev-host", &hash, now + 2),
        );
        let ok_count = [r1.is_ok(), r2.is_ok()].into_iter().filter(|&b| b).count();
        assert_eq!(ok_count, 1, "exactly one concurrent consumer may succeed");

        // Forged state string without a valid signature is rejected with 403.
        let forged_id = format!("{MAIL_APPROVAL_PREFIX}forged.{hash}");
        client
            .upsert_open_approval(&ApprovalRow {
                approval_id: forged_id.clone(),
                machine: mail_machine_key("dev-host"),
                thread_id: String::new(),
                request_id: hash.clone(),
                payload: signed_json,
                state: STATE_OPEN.into(),
                created_at: now,
                updated_at: now,
            })
            .await
            .unwrap();
        client
            .transition_approval_state(&forged_id, STATE_OPEN, "approved:pixel", now + 1)
            .await
            .unwrap();
        let err = consume_approved_mail(&client, &cfg, &forged_id, "dev-host", &hash, now + 2)
            .await
            .unwrap_err();
        assert_eq!(err.status(), StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn mail_approval_uses_mail_prefix_so_t3_machine_scan_never_lists_or_closes_it() {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let now = 1_700_000_000;
        client
            .upsert_open_approval(&ApprovalRow {
                approval_id: "mail:keep-open".into(),
                machine: mail_machine_key("dev-host"),
                thread_id: String::new(),
                request_id: "hash".into(),
                payload: "{}".into(),
                state: STATE_OPEN.into(),
                created_at: now,
                updated_at: now,
            })
            .await
            .unwrap();
        // T3's `scan_one_session` queries `list_open_approvals(Some(&session.machine))`.
        let t3_rows = client.list_open_approvals(Some("dev-host")).await.unwrap();
        assert!(t3_rows.is_empty());
        assert!(
            client
                .get_open_approval("mail:keep-open")
                .await
                .unwrap()
                .is_some()
        );
        // `approval_answer_host` strips `MAIL_APPROVAL_PREFIX` from `row.machine`
        // and routes to the registered live dev host.
        let contact = format!(
            "rocky://peer/{}",
            data_encoding::BASE64URL_NOPAD.encode(
                br#"{"node":"0000000000000000000000000000000000000000000000000000000000000001"}"#
            )
        );
        let entry = rocky_prism::HostEntry {
            machine: "dev-host".into(),
            node: "0000000000000000000000000000000000000000000000000000000000000001".into(),
            contact,
            aliases: vec![],
            health: "http://127.0.0.1:7412/health".into(),
            dns_name: String::new(),
            registered_at: now,
            runs_requests: true,
        };
        client.register_host(&entry, now).await.unwrap();
        client.note_host_probe("dev-host", rocky_prism::Probe::Answered, now);
        client.note_host_scans("dev-host", &[rocky_prism::SCAN_APPROVALS.into()]);
        let routed = client
            .approval_answer_host("mail:keep-open", now)
            .await
            .unwrap()
            .expect("mail approval should route to live dev-host");
        assert_eq!(routed.machine, "dev-host");
    }
}
