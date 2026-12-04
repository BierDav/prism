//! Mail HTTP surface for the Prism SDK (`docs/prism-sdk.md`):
//!
//! - `GET /v1/mail/search`: read-only search across the owner's configured mail
//!   accounts (`mail.accounts`, IMAP EXAMINE/BODY.PEEK or JMAP, QuickMe XOAUTH2).
//! - `GET /v1/mail/messages/{id}[?account=…]`: read-only inspection of one
//!   message's metadata headers, body, and attachment metadata.
//! - `POST /v1/mail/send`: direct email sending / replying (with To, CC, BCC,
//!   In-Reply-To, References, HTML/text, and attachments) over SMTP or JMAP.
//!
//! Every route passes through `authorize()` (`MailRead` for search/get,
//! `MailWrite` for send), is rate-limited per caller identity, and never
//! includes passwords or tokens in responses, logs, or errors.

use crate::admin::error;
#[cfg(feature = "scripts")]
use crate::authorize::MachineIdentity;
#[cfg(feature = "scripts")]
use crate::http::AppState;
#[cfg(feature = "scripts")]
use axum::{
    Extension, Json,
    extract::{Path, Query, State},
};
#[cfg(feature = "scripts")]
use axum::response::IntoResponse;
use axum::{http::StatusCode, response::Response};
use serde::Deserialize;
#[cfg(feature = "scripts")]
use serde_json::json;
#[cfg(feature = "scripts")]
use std::collections::{HashMap, VecDeque};
#[cfg(feature = "scripts")]
use std::sync::{LazyLock, Mutex};
#[cfg(feature = "scripts")]
use std::time::{Duration, Instant};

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
pub(crate) async fn send_mail(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    Json(req): Json<crate::subscriptions::mail::SendMailRequest>,
) -> Response {
    if let Err(resp) = SEND_LIMITER.check(&caller) {
        return resp;
    }
    let now = (state.now_fn)();
    let (accounts, tokens) = load_accounts_and_tokens(&state, now).await;
    let account_email = match crate::subscriptions::mail::resolve_send_account_email(
        &accounts,
        req.account.as_deref(),
    ) {
        Ok(email) => email,
        Err(err) => return map_mail_error(err),
    };
    // Dry-run MIME build and address validation before opening an SMTP/JMAP
    // connection so invalid recipients, non-ASCII addresses, or bad attachments
    // fail up front with 400 invalid.
    if let Err(err) = crate::subscriptions::mail::build_mime_message(
        &account_email,
        &req,
        "<dry-run@prism.local>",
        "Thu, 01 Jan 1970 00:00:00 +0000",
    ) {
        return map_mail_error(err);
    }
    // Dedupe retries by (caller, requestId) in the replica so a retry on
    // another pod returns the first outcome without sending twice, and an
    // in-flight or uncertain attempt is never blindly submitted a second time.
    let dedupe_key = req
        .request_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|rid| format!("mail.sent:{caller}:{}", rocky_prism::sha256_hex(rid)));
    let _in_flight_guard = if let Some(ref key) = dedupe_key {
        let guard = match InFlightMailGuard::acquire(key) {
            Some(g) => g,
            None => {
                return error(
                    StatusCode::CONFLICT,
                    "A mail send with this requestId is already in progress.",
                    "in_progress",
                );
            }
        };
        if let Ok(Some(cached)) = state.client.get_setting(key).await
            && let Ok(v) = serde_json::from_str::<serde_json::Value>(&cached)
        {
            match v.get("status").and_then(serde_json::Value::as_str) {
                Some("sent") => {
                    if let Some(sent) = v.get("sent") {
                        return (StatusCode::OK, Json(json!({ "sent": sent }))).into_response();
                    }
                }
                Some("pending") => {
                    return error(
                        StatusCode::CONFLICT,
                        "A mail send with this requestId is already in progress.",
                        "in_progress",
                    );
                }
                Some("uncertain") => {
                    return error(
                        StatusCode::GATEWAY_TIMEOUT,
                        "A previous attempt with this requestId had an uncertain delivery outcome; check Sent before retrying with a new requestId.",
                        "outcome_uncertain",
                    );
                }
                _ => {
                    // Legacy cached SentMail JSON shape.
                    if let Ok(sent) =
                        serde_json::from_value::<crate::subscriptions::mail::SentMail>(v)
                    {
                        return (StatusCode::OK, Json(json!({ "sent": sent }))).into_response();
                    }
                }
            }
        }
        let pending = json!({ "status": "pending", "startedAt": now }).to_string();
        if let Err(err) = state.client.set_setting(key, &pending, now).await {
            eprintln!("prism-worker: failed to record pending mail send {key}: {err}");
            return error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Prism's storage is unavailable; try again.",
                "unavailable",
            );
        }
        Some(guard)
    } else {
        None
    };
    let deadline = Instant::now() + REQUEST_TIMEOUT;
    match crate::subscriptions::mail::send_mail(&accounts, &req, deadline, &tokens).await {
        Ok(sent) => {
            if let Some(ref key) = dedupe_key {
                let record = json!({ "status": "sent", "sent": &sent }).to_string();
                let _ = state.client.set_setting(key, &record, now).await;
            }
            (StatusCode::OK, Json(json!({ "sent": sent }))).into_response()
        }
        Err(err) => {
            if let Some(ref key) = dedupe_key {
                if is_uncertain_send_error(&err) {
                    let record = json!({ "status": "uncertain", "error": &err }).to_string();
                    let _ = state.client.set_setting(key, &record, now).await;
                } else {
                    // Pre-DATA failure: clear the pending marker so the caller
                    // can safely retry with the same requestId.
                    let _ = state.client.set_setting(key, "", now).await;
                }
            }
            map_send_error(err)
        }
    }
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

#[cfg(feature = "scripts")]
struct InFlightMailGuard {
    key: String,
}

#[cfg(feature = "scripts")]
impl InFlightMailGuard {
    fn set() -> &'static std::sync::Mutex<std::collections::HashSet<String>> {
        static SET: std::sync::OnceLock<std::sync::Mutex<std::collections::HashSet<String>>> =
            std::sync::OnceLock::new();
        SET.get_or_init(|| std::sync::Mutex::new(std::collections::HashSet::new()))
    }

    fn acquire(key: &str) -> Option<Self> {
        let mut guard = Self::set().lock().unwrap_or_else(|e| e.into_inner());
        if guard.insert(key.to_owned()) {
            Some(Self {
                key: key.to_owned(),
            })
        } else {
            None
        }
    }
}

#[cfg(feature = "scripts")]
impl Drop for InFlightMailGuard {
    fn drop(&mut self) {
        let mut guard = Self::set().lock().unwrap_or_else(|e| e.into_inner());
        guard.remove(&self.key);
    }
}

#[cfg(feature = "scripts")]
fn is_uncertain_send_error(err: &str) -> bool {
    let lower = err.to_lowercase();
    err.starts_with("post-DATA:") || lower.contains("timed out") || lower.contains("timeout")
}

/// Maps post-SMTP/JMAP send errors: any failure after SMTP DATA was sent or
/// any timeout becomes `504 outcome_uncertain` (do not blindly retry without
/// checking Sent); pre-DATA transport/server errors become `502 send_failed`
/// (never turning SMTP "not found" text into 404).
#[cfg(feature = "scripts")]
fn map_send_error(err: String) -> Response {
    if is_uncertain_send_error(&err) {
        error(
            StatusCode::GATEWAY_TIMEOUT,
            format!(
                "{err} (delivery outcome is uncertain; check Sent before retrying)"
            ),
            "outcome_uncertain",
        )
    } else {
        error(StatusCode::BAD_GATEWAY, err, "send_failed")
    }
}

#[cfg(all(test, feature = "scripts"))]
mod tests {
    use super::*;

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
    fn map_send_error_never_returns_404_and_marks_timeouts_uncertain() {
        let smtp_not_found = map_send_error("550 5.1.1 user not found".into());
        assert_eq!(smtp_not_found.status(), StatusCode::BAD_GATEWAY);

        let timeout = map_send_error("SMTP send timed out".into());
        assert_eq!(timeout.status(), StatusCode::GATEWAY_TIMEOUT);
    }
}
