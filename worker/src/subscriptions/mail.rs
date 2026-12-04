//! The scripts' `mail.search`: the owner's mail accounts as the phone keeps
//! them (the `mail.accounts` setting, Phone tab › Mail), searched read-only
//! over IMAP (EXAMINE, BODY.PEEK: nothing is marked read) or JMAP.
//!
//! Accounts with `auth: "quickme"` sign in to IMAP with XOAUTH2 and the
//! Gmail or Microsoft token QuickMe keeps for them, asked for right before
//! connecting (docs/quickme.md).

use super::runtime::{MailItem, MailQuery};
use crate::quickme::{AUTH_QUICKME, MailTokens};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;

/// The `settings` key of the owner's mail accounts (a JSON array).
pub const MAIL_SETTING: &str = "mail.accounts";
const DEFAULT_LOOKBACK_SECS: i64 = 3 * 24 * 60 * 60;
const DEFAULT_LIMIT: usize = 20;
const MAX_LIMIT: usize = 50;
/// How many of the newest matches IMAP fetches headers for when a filter
/// can only be checked here (non-ASCII text).
const MAX_CANDIDATES: usize = 200;
const IO_TIMEOUT: Duration = Duration::from_secs(15);

/// One account, as shared/'s `MailAccount` serializes it: kotlinx leaves
/// out what has its default, so the defaults are the Kotlin ones.
#[derive(Clone, Debug, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct MailAccount {
    pub id: String,
    pub label: String,
    pub email: String,
    pub protocol: String,
    pub imap_host: String,
    pub imap_port: u16,
    pub imap_tls: String,
    pub smtp_host: String,
    pub smtp_port: u16,
    pub smtp_tls: String,
    pub jmap_url: String,
    pub username: String,
    pub password: String,
    pub enabled: bool,
    /// `password`, or `quickme`: XOAUTH2 with a token from QuickMe.
    pub auth: String,
    /// For `quickme`: the linked account, `gmail` or `microsoft`.
    pub quickme_target: String,
}

impl Default for MailAccount {
    fn default() -> Self {
        Self {
            id: String::new(),
            label: String::new(),
            email: String::new(),
            protocol: "imap_smtp".into(),
            imap_host: String::new(),
            imap_port: 993,
            imap_tls: "implicit".into(),
            smtp_host: String::new(),
            smtp_port: 465,
            smtp_tls: "implicit".into(),
            jmap_url: String::new(),
            username: String::new(),
            password: String::new(),
            enabled: true,
            auth: crate::quickme::AUTH_PASSWORD.into(),
            quickme_target: String::new(),
        }
    }
}

impl MailAccount {
    fn name(&self) -> &str {
        if self.label.trim().is_empty() {
            &self.email
        } else {
            &self.label
        }
    }

    fn uses_quickme(&self) -> bool {
        self.auth == AUTH_QUICKME
    }

    /// Who signs in: the username, else the address.
    fn user(&self) -> &str {
        if self.username.trim().is_empty() {
            &self.email
        } else {
            &self.username
        }
    }
}

/// How an IMAP session signs in.
enum Login {
    Password,
    /// XOAUTH2 with this bearer token.
    OAuth(String),
}

pub fn parse_accounts(json: &str) -> Vec<MailAccount> {
    #[derive(Deserialize)]
    struct Settings {
        #[serde(default)]
        accounts: Vec<MailAccount>,
    }
    // Stored as the settings object, or (older) the bare array.
    let accounts = serde_json::from_str::<Settings>(json)
        .map(|s| s.accounts)
        .or_else(|_| serde_json::from_str::<Vec<MailAccount>>(json))
        .unwrap_or_default();
    accounts.into_iter().filter(|a| a.enabled).collect()
}

/// What one search asks for, checked.
#[derive(Clone, Debug, Default)]
struct Search {
    from: Option<String>,
    to: Option<String>,
    subject: Option<String>,
    text: Option<String>,
    since: i64,
    unseen: bool,
    limit: usize,
}

impl Search {
    fn new(q: &MailQuery, now: i64) -> Self {
        let clean = |s: &Option<String>| {
            s.as_ref()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
        };
        Self {
            from: clean(&q.from),
            to: clean(&q.to),
            subject: clean(&q.subject),
            text: clean(&q.text),
            since: q
                .since
                .map(|s| s as i64)
                .unwrap_or(now - DEFAULT_LOOKBACK_SECS),
            unseen: q.unseen.unwrap_or(false),
            limit: q
                .limit
                .map(|l| l.max(1.0) as usize)
                .unwrap_or(DEFAULT_LIMIT)
                .min(MAX_LIMIT),
        }
    }

    /// Whether a message's decoded headers match the filters this side checks.
    fn matches(&self, item: &MailItem, at: Option<i64>) -> bool {
        let has = |field: &str, want: &Option<String>| {
            want.as_ref()
                .is_none_or(|w| field.to_lowercase().contains(&w.to_lowercase()))
        };
        has(&item.from, &self.from)
            && has(&item.to, &self.to)
            && has(&item.subject, &self.subject)
            && at.is_none_or(|t| t >= self.since)
            && (!self.unseen || item.unseen)
    }
}

/// Searches every account `q.account` names (all when it names none), newest first.
pub async fn search(
    accounts: &[MailAccount],
    q: &MailQuery,
    now: i64,
    deadline: Instant,
    tokens: &MailTokens,
) -> Result<Vec<MailItem>, String> {
    let wanted = q
        .account
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());
    let chosen: Vec<&MailAccount> = accounts
        .iter()
        .filter(|a| {
            wanted.is_none_or(|w| {
                a.email.eq_ignore_ascii_case(w) || a.label.eq_ignore_ascii_case(w) || a.id == w
            })
        })
        .collect();
    if chosen.is_empty() {
        return Err(match wanted {
            Some(w) => format!(
                "no mail account {w:?}; the accounts are {}",
                accounts
                    .iter()
                    .map(|a| format!("{} <{}>", a.name(), a.email))
                    .collect::<Vec<_>>()
                    .join(", ")
            ),
            None => "no mail accounts are set up (Prism › Phone › Mail)".into(),
        });
    }
    let search = Search::new(q, now);
    let mut all: Vec<(i64, MailItem)> = Vec::new();
    let mut errors = Vec::new();
    for account in chosen {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            errors.push("the run's time is up".to_string());
            break;
        }
        let found = tokio::time::timeout(left, async {
            if account.uses_quickme() {
                if account.protocol == "jmap" {
                    return Err("QuickMe signs in over IMAP, not JMAP".into());
                }
                // Asked for right before connecting: QuickMe refreshes it.
                let token = tokens.provider_token(&account.quickme_target).await?;
                imap(account, &search, Login::OAuth(token)).await
            } else if account.protocol == "jmap" {
                jmap(account, &search).await
            } else {
                imap(account, &search, Login::Password).await
            }
        })
        .await
        .unwrap_or_else(|_| Err("timed out".into()));
        match found {
            Ok(items) => all.extend(items),
            Err(e) => errors.push(format!("{}: {e}", account.name())),
        }
    }
    if all.is_empty() && !errors.is_empty() {
        return Err(errors.join("; "));
    }
    all.sort_by_key(|item| std::cmp::Reverse(item.0));
    Ok(all
        .into_iter()
        .take(search.limit)
        .map(|(_, item)| item)
        .collect())
}

// --- Full message inspection & sending --------------------------------------

/// Metadata of one attachment on an inspected message.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MailAttachmentMeta {
    pub filename: String,
    pub content_type: String,
    pub size: usize,
}

/// Full inspected email: headers/metadata, plain/HTML body, and attachments.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MailMessage {
    pub id: String,
    pub account: String,
    pub from: String,
    pub to: String,
    pub cc: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reply_to: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub in_reply_to: Option<String>,
    pub references: Vec<String>,
    pub subject: String,
    pub date: String,
    pub unseen: bool,
    pub headers: BTreeMap<String, String>,
    pub text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub html: Option<String>,
    pub attachments: Vec<MailAttachmentMeta>,
}

/// One attachment to include in an outgoing email.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MailAttachmentInput {
    pub filename: String,
    #[serde(default)]
    pub content_type: Option<String>,
    /// Base64-encoded attachment bytes.
    pub content_base64: String,
}

/// Request body for `POST /v1/mail/send`.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SendMailRequest {
    pub to: Vec<String>,
    #[serde(default)]
    pub cc: Vec<String>,
    #[serde(default)]
    pub bcc: Vec<String>,
    pub subject: String,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub html: Option<String>,
    #[serde(default)]
    pub account: Option<String>,
    #[serde(default)]
    pub in_reply_to: Option<String>,
    #[serde(default)]
    pub references: Vec<String>,
    #[serde(default)]
    pub attachments: Vec<MailAttachmentInput>,
    #[serde(default)]
    pub request_id: Option<String>,
}

/// Result of `POST /v1/mail/send`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SentMail {
    pub message_id: String,
    pub account: String,
    pub to: Vec<String>,
    pub cc: Vec<String>,
    pub subject: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub in_reply_to: Option<String>,
}

const MAX_BODY_CHARS: usize = 64 * 1024;
const MAX_TOTAL_ATTACHMENT_BYTES: usize = 10 * 1024 * 1024;
const MAX_MIME_DEPTH: usize = 16;
const MAX_IMAP_LITERAL_BYTES: usize = 16 * 1024 * 1024;
const MAX_IMAP_FETCH_BYTES: usize = 4 * 1024 * 1024;

/// Validates a message `id` passed to `get_message`: must be printable ASCII
/// with no control characters, shaped as either `<message-id>` or `<account>:<digits>`.
pub fn validate_message_id(id: &str) -> Result<&str, String> {
    let trimmed = id.trim();
    if trimmed.is_empty() {
        return Err("invalid message id: must not be empty".into());
    }
    if !trimmed.is_ascii() || trimmed.bytes().any(|b| b < 0x20 || b == 0x7f) {
        return Err("invalid message id: must contain only printable ASCII characters".into());
    }
    if trimmed.starts_with('<') && trimmed.ends_with('>') && trimmed.len() >= 3 {
        let inner = &trimmed[1..trimmed.len() - 1];
        if inner.chars().any(|c| c.is_ascii_whitespace() || c == '<' || c == '>') {
            return Err("invalid message id: malformed angle-bracket Message-ID".into());
        }
        return Ok(trimmed);
    }
    if let Some((acct, uid)) = trimmed.rsplit_once(':')
        && !acct.is_empty()
        && !uid.is_empty()
        && uid.chars().all(|c| c.is_ascii_digit())
        && !acct.chars().any(|c| c.is_ascii_whitespace())
    {
        return Ok(trimmed);
    }
    Err("invalid message id: expected <message-id> or <account>:<uid>".into())
}

/// Safe metadata header names surfaced by `get_message`.
const SAFE_HEADERS: &[&str] = &[
    "from",
    "to",
    "cc",
    "reply-to",
    "subject",
    "date",
    "message-id",
    "in-reply-to",
    "references",
    "content-type",
    "list-id",
    "list-unsubscribe",
    "auto-submitted",
];

fn split_addresses(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut in_quotes = false;
    let mut escaped = false;
    for ch in raw.chars() {
        if escaped {
            cur.push(ch);
            escaped = false;
            continue;
        }
        if ch == '\\' && in_quotes {
            cur.push(ch);
            escaped = true;
            continue;
        }
        if ch == '"' {
            in_quotes = !in_quotes;
            cur.push(ch);
            continue;
        }
        if ch == ',' && !in_quotes {
            let trimmed = cur.trim();
            if !trimmed.is_empty() {
                out.push(trimmed.to_string());
            }
            cur.clear();
            continue;
        }
        cur.push(ch);
    }
    let trimmed = cur.trim();
    if !trimmed.is_empty() {
        out.push(trimmed.to_string());
    }
    out
}

fn split_references(raw: &str) -> Vec<String> {
    raw.split_whitespace()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
        .collect()
}

fn truncate_chars(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        s.chars().take(max).collect()
    }
}

/// Parses a raw RFC 5322 message into metadata, plain/HTML body, and attachment metadata.
pub fn parse_raw_message(
    raw: &[u8],
    fallback_id: &str,
    account_email: &str,
    unseen: bool,
) -> MailMessage {
    let split_pos = raw
        .windows(4)
        .position(|w| w == b"\r\n\r\n")
        .map(|p| (p, p + 4))
        .or_else(|| {
            raw.windows(2)
                .position(|w| w == b"\n\n")
                .map(|p| (p, p + 2))
        });
    let (hdr_bytes, body_bytes) = match split_pos {
        Some((h, b)) => (&raw[..h], &raw[b..]),
        None => (raw, &[][..]),
    };
    let hdrs = headers(hdr_bytes);
    let header = |name: &str| {
        hdrs.iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.clone())
            .unwrap_or_default()
    };
    let mut safe_headers = BTreeMap::new();
    for (k, v) in &hdrs {
        if SAFE_HEADERS.iter().any(|allowed| k.eq_ignore_ascii_case(allowed)) {
            safe_headers.insert(k.clone(), v.clone());
        }
    }
    let at = DateTime::parse_from_rfc2822(header("Date").trim())
        .ok()
        .map(|d| d.timestamp());
    let message_id = header("Message-ID").trim().to_string();
    let content_type = header("Content-Type");
    let mut text = String::new();
    let mut html: Option<String> = None;
    let mut attachments = Vec::new();
    extract_mime_parts(
        &content_type,
        &header("Content-Transfer-Encoding"),
        body_bytes,
        0,
        &mut text,
        &mut html,
        &mut attachments,
    );
    MailMessage {
        id: if message_id.is_empty() {
            fallback_id.to_string()
        } else {
            message_id
        },
        account: account_email.to_string(),
        from: header("From"),
        to: header("To"),
        cc: split_addresses(&header("Cc")),
        reply_to: {
            let v = header("Reply-To");
            (!v.is_empty()).then_some(v)
        },
        in_reply_to: {
            let v = header("In-Reply-To");
            (!v.is_empty()).then_some(v)
        },
        references: split_references(&header("References")),
        subject: header("Subject"),
        date: at
            .and_then(|t| DateTime::<Utc>::from_timestamp(t, 0))
            .map(|d| d.to_rfc3339())
            .unwrap_or_default(),
        unseen,
        headers: safe_headers,
        text: truncate_chars(&text, MAX_BODY_CHARS),
        html: html.map(|h| truncate_chars(&h, MAX_BODY_CHARS)),
        attachments,
    }
}

fn param_value(header_val: &str, name: &str) -> Option<String> {
    let lower = header_val.to_ascii_lowercase();
    let needle = format!("{}=", name.to_ascii_lowercase());
    let idx = lower.find(&needle)?;
    let rest = header_val[idx + needle.len()..].trim_start();
    if let Some(quoted) = rest.strip_prefix('"') {
        let end = quoted.find('"')?;
        Some(quoted[..end].to_string())
    } else {
        Some(
            rest.split([';', ' ', '\t', '\r', '\n'])
                .next()
                .unwrap_or_default()
                .to_string(),
        )
    }
}

fn decode_transfer_encoding(encoding: &str, raw: &[u8]) -> Vec<u8> {
    if encoding.eq_ignore_ascii_case("base64") {
        let clean: Vec<u8> = raw
            .iter()
            .copied()
            .filter(|b| !b.is_ascii_whitespace())
            .collect();
        data_encoding::BASE64
            .decode(&clean)
            .unwrap_or_else(|_| raw.to_vec())
    } else if encoding.eq_ignore_ascii_case("quoted-printable") {
        let mut out = Vec::with_capacity(raw.len());
        let mut i = 0;
        while i < raw.len() {
            if raw[i] == b'=' && i + 2 < raw.len() {
                if raw[i + 1] == b'\r' && raw[i + 2] == b'\n' {
                    i += 3;
                    continue;
                }
                if let Ok(s) = std::str::from_utf8(&raw[i + 1..i + 3])
                    && let Ok(byte) = u8::from_str_radix(s, 16)
                {
                    out.push(byte);
                    i += 3;
                    continue;
                }
            } else if raw[i] == b'=' && i + 1 < raw.len() && raw[i + 1] == b'\n' {
                i += 2;
                continue;
            }
            out.push(raw[i]);
            i += 1;
        }
        out
    } else {
        raw.to_vec()
    }
}

fn extract_mime_parts(
    content_type: &str,
    transfer_encoding: &str,
    body: &[u8],
    depth: usize,
    text_out: &mut String,
    html_out: &mut Option<String>,
    attachments: &mut Vec<MailAttachmentMeta>,
) {
    if depth >= MAX_MIME_DEPTH {
        return;
    }
    let ct_lower = content_type.to_ascii_lowercase();
    if ct_lower.starts_with("multipart/")
        && let Some(boundary) = param_value(content_type, "boundary")
    {
        let delim = format!("--{boundary}");
        let body_str = String::from_utf8_lossy(body);
        for part in body_str.split(&delim).skip(1) {
            let trimmed = part.trim_start_matches(['\r', '\n']);
            if trimmed.starts_with("--") || trimmed.is_empty() {
                continue;
            }
            let raw_part = trimmed.as_bytes();
            let split_pos = raw_part
                .windows(4)
                .position(|w| w == b"\r\n\r\n")
                .map(|p| (p, p + 4))
                .or_else(|| {
                    raw_part
                        .windows(2)
                        .position(|w| w == b"\n\n")
                        .map(|p| (p, p + 2))
                });
            let (ph, pb) = match split_pos {
                Some((h, b)) => (&raw_part[..h], &raw_part[b..]),
                None => continue,
            };
            let phdrs = headers(ph);
            let pget = |name: &str| {
                phdrs
                    .iter()
                    .find(|(k, _)| k.eq_ignore_ascii_case(name))
                    .map(|(_, v)| v.clone())
                    .unwrap_or_default()
            };
            let pct = pget("Content-Type");
            let pdisp = pget("Content-Disposition");
            let penc = pget("Content-Transfer-Encoding");
            if pdisp.to_ascii_lowercase().contains("attachment")
                || param_value(&pdisp, "filename").is_some()
            {
                let filename = param_value(&pdisp, "filename")
                    .or_else(|| param_value(&pct, "name"))
                    .unwrap_or_else(|| "attachment".into());
                let decoded = decode_transfer_encoding(&penc, pb);
                let mime = pct
                    .split(';')
                    .next()
                    .unwrap_or("application/octet-stream")
                    .trim()
                    .to_string();
                attachments.push(MailAttachmentMeta {
                    filename,
                    content_type: mime,
                    size: decoded.len(),
                });
            } else {
                extract_mime_parts(&pct, &penc, pb, depth + 1, text_out, html_out, attachments);
            }
        }
        return;
    }
    let decoded = decode_transfer_encoding(transfer_encoding, body);
    let content = String::from_utf8_lossy(&decoded).to_string();
    if ct_lower.starts_with("text/html") {
        if html_out.is_none() {
            *html_out = Some(content);
        }
    } else if text_out.is_empty() {
        *text_out = content;
    }
}

/// Fetches one message's full metadata, body, and attachment list (read-only).
pub async fn get_message(
    accounts: &[MailAccount],
    id: &str,
    account_filter: Option<&str>,
    deadline: Instant,
    tokens: &MailTokens,
) -> Result<MailMessage, String> {
    let id = validate_message_id(id)?;
    let wanted = account_filter.map(str::trim).filter(|s| !s.is_empty());
    let chosen: Vec<&MailAccount> = accounts
        .iter()
        .filter(|a| {
            wanted.is_none_or(|w| {
                a.email.eq_ignore_ascii_case(w) || a.label.eq_ignore_ascii_case(w) || a.id == w
            })
        })
        .collect();
    if chosen.is_empty() {
        return Err(match wanted {
            Some(w) => format!("no mail account {w:?}"),
            None => "no mail accounts are set up (Prism › Phone › Mail)".into(),
        });
    }
    let mut errors = Vec::new();
    for account in chosen {
        let left = deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err("the request timed out".into());
        }
        let res = tokio::time::timeout(left, async {
            if account.uses_quickme() {
                if account.protocol == "jmap" {
                    return Err("QuickMe signs in over IMAP, not JMAP".into());
                }
                let token = tokens.provider_token(&account.quickme_target).await?;
                imap_get_message(account, id, Login::OAuth(token)).await
            } else if account.protocol == "jmap" {
                jmap_get_message(account, id).await
            } else {
                imap_get_message(account, id, Login::Password).await
            }
        })
        .await
        .unwrap_or_else(|_| Err("timed out".into()));
        match res {
            Ok(Some(msg)) => return Ok(msg),
            Ok(None) => {}
            Err(e) => errors.push(format!("{}: {e}", account.name())),
        }
    }
    if !errors.is_empty() {
        return Err(errors.join("; "));
    }
    Err(format!("no message found with id {id:?}"))
}

async fn imap_get_message(
    account: &MailAccount,
    id: &str,
    login: Login,
) -> Result<Option<MailMessage>, String> {
    if account.imap_host.trim().is_empty() {
        return Err("no IMAP host set".into());
    }
    let stream = tokio::time::timeout(
        IO_TIMEOUT,
        TcpStream::connect((account.imap_host.as_str(), account.imap_port)),
    )
    .await
    .map_err(|_| "IMAP connection timed out".to_string())?
    .map_err(|e| format!("could not connect to IMAP: {e}"))?;
    let mut conn: Imap<Box<dyn Stream>> = if account.imap_tls == "starttls" {
        let mut plain = Imap {
            io: BufReader::new(stream),
            tag: 0,
        };
        let _ = plain.unit().await?;
        plain.cmd("STARTTLS").await?;
        let tag = plain.tag;
        Imap {
            io: BufReader::new(tls(plain.io.into_inner(), &account.imap_host).await?),
            tag,
        }
    } else {
        let boxed: Box<dyn Stream> = if account.imap_tls == "none" {
            Box::new(stream)
        } else {
            tls(stream, &account.imap_host).await?
        };
        let mut c = Imap {
            io: BufReader::new(boxed),
            tag: 0,
        };
        let _ = c.unit().await?;
        c
    };
    match login {
        Login::Password => {
            conn.cmd(&format!(
                "LOGIN {} {}",
                quote(account.user())?,
                quote(&account.password)?
            ))
            .await?;
        }
        Login::OAuth(token) => {
            conn.authenticate_xoauth2(account.user(), &token).await?;
        }
    }
    // EXAMINE opens the mailbox read-only: nothing is ever marked \Seen.
    conn.cmd("EXAMINE INBOX").await?;
    let uid: Option<String> = if let Some(rest) = id.strip_prefix(&format!("{}:", account.email))
        && rest.chars().all(|c| c.is_ascii_digit())
    {
        Some(rest.to_string())
    } else {
        let units = conn
            .cmd(&format!("UID SEARCH HEADER Message-ID {}", quote(id)?))
            .await?;
        units
            .iter()
            .filter_map(|u| u.text.strip_prefix("* SEARCH"))
            .flat_map(|s| s.split_whitespace())
            .next()
            .map(ToOwned::to_owned)
    };
    let Some(uid) = uid else {
        let _ = conn.cmd("LOGOUT").await;
        return Ok(None);
    };
    let units = conn
        .cmd(&format!(
            "UID FETCH {uid} (FLAGS BODY.PEEK[]<0.{MAX_IMAP_FETCH_BYTES}>)"
        ))
        .await?;
    let _ = conn.cmd("LOGOUT").await;
    for unit in units {
        if unit.text.starts_with("* ") && unit.text.contains("FETCH") {
            let flags = unit
                .text
                .find("FLAGS (")
                .and_then(|i| unit.text[i + 7..].split(')').next())
                .unwrap_or_default();
            let raw = unit.literals.first().map(Vec::as_slice).unwrap_or_default();
            let msg = parse_raw_message(
                raw,
                &format!("{}:{uid}", account.email),
                &account.email,
                !flags.contains("\\Seen"),
            );
            return Ok(Some(msg));
        }
    }
    Ok(None)
}

async fn jmap_get_message(account: &MailAccount, id: &str) -> Result<Option<MailMessage>, String> {
    if account.jmap_url.trim().is_empty() {
        return Err("no JMAP URL set".into());
    }
    let client = reqwest::Client::builder()
        .timeout(IO_TIMEOUT)
        .build()
        .map_err(|e| e.to_string())?;
    let session: Value = client
        .get(&account.jmap_url)
        .bearer_auth(&account.password)
        .send()
        .await
        .map_err(|e| format!("JMAP session failed: {}", e.without_url()))?
        .error_for_status()
        .map_err(|e| format!("JMAP session refused: {}", e.status().unwrap_or_default()))?
        .json()
        .await
        .map_err(|e| format!("JMAP session invalid JSON: {}", e.without_url()))?;
    let api_url = session["apiUrl"]
        .as_str()
        .ok_or("JMAP session has no apiUrl")?;
    let account_id = session["primaryAccounts"]["urn:ietf:params:jmap:mail"]
        .as_str()
        .ok_or("JMAP session has no mail account")?;
    let body = json!({
        "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
        "methodCalls": [
            ["Email/query", {
                "accountId": account_id,
                "filter": { "header": ["Message-ID", id] },
                "limit": 1
            }, "q"],
            ["Email/get", {
                "accountId": account_id,
                "#ids": { "resultOf": "q", "name": "Email/query", "path": "/ids" },
                "properties": [
                    "id", "messageId", "inReplyTo", "references", "from", "to", "cc",
                    "replyTo", "subject", "receivedAt", "keywords", "textBody", "htmlBody",
                    "bodyValues", "attachments"
                ],
                "fetchTextBodyValues": true,
                "fetchHTMLBodyValues": true
            }, "g"]
        ]
    });
    let resp: Value = client
        .post(api_url)
        .bearer_auth(&account.password)
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("JMAP request failed: {}", e.without_url()))?
        .error_for_status()
        .map_err(|e| format!("JMAP request refused: {}", e.status().unwrap_or_default()))?
        .json()
        .await
        .map_err(|e| format!("JMAP response invalid JSON: {}", e.without_url()))?;
    let list = resp["methodResponses"]
        .as_array()
        .and_then(|arr| arr.iter().find(|r| r[0] == "Email/get"))
        .and_then(|r| r[1]["list"].as_array());
    let Some(email) = list.and_then(|l| l.first()) else {
        return Ok(None);
    };
    let fmt_addrs = |v: &Value| -> Vec<String> {
        v.as_array()
            .map(|arr| {
                arr.iter()
                    .filter_map(|a| {
                        let email = a["email"].as_str()?;
                        let name = a["name"].as_str().unwrap_or("").trim();
                        if name.is_empty() {
                            Some(email.to_string())
                        } else {
                            Some(format!("{name} <{email}>"))
                        }
                    })
                    .collect()
            })
            .unwrap_or_default()
    };
    let body_part = |parts: &Value| -> String {
        parts
            .as_array()
            .and_then(|arr| arr.first())
            .and_then(|p| p["partId"].as_str())
            .and_then(|pid| email["bodyValues"][pid]["value"].as_str())
            .unwrap_or_default()
            .to_string()
    };
    let msg_id = email["messageId"]
        .as_array()
        .and_then(|a| a.first())
        .and_then(|v| v.as_str())
        .map(|s| format!("<{}>", s.trim_matches(['<', '>'])))
        .unwrap_or_else(|| id.to_string());
    let from = fmt_addrs(&email["from"]).join(", ");
    let to = fmt_addrs(&email["to"]).join(", ");
    let cc = fmt_addrs(&email["cc"]);
    let reply_to = {
        let r = fmt_addrs(&email["replyTo"]).join(", ");
        (!r.is_empty()).then_some(r)
    };
    let in_reply_to = email["inReplyTo"]
        .as_array()
        .and_then(|a| a.first())
        .and_then(|v| v.as_str())
        .map(|s| format!("<{}>", s.trim_matches(['<', '>'])));
    let references: Vec<String> = email["references"]
        .as_array()
        .map(|a| {
            a.iter()
                .filter_map(|v| v.as_str())
                .map(|s| format!("<{}>", s.trim_matches(['<', '>'])))
                .collect()
        })
        .unwrap_or_default();
    let subject = email["subject"].as_str().unwrap_or_default().to_string();
    let date = email["receivedAt"].as_str().unwrap_or_default().to_string();
    let unseen = email["keywords"]["$seen"].as_bool() != Some(true);
    let text = truncate_chars(&body_part(&email["textBody"]), MAX_BODY_CHARS);
    let html_raw = body_part(&email["htmlBody"]);
    let html = (!html_raw.is_empty()).then(|| truncate_chars(&html_raw, MAX_BODY_CHARS));
    let attachments = email["attachments"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .map(|a| MailAttachmentMeta {
                    filename: a["name"].as_str().unwrap_or("attachment").to_string(),
                    content_type: a["type"]
                        .as_str()
                        .unwrap_or("application/octet-stream")
                        .to_string(),
                    size: a["size"].as_u64().unwrap_or(0) as usize,
                })
                .collect()
        })
        .unwrap_or_default();
    let mut safe_headers = BTreeMap::new();
    safe_headers.insert("From".into(), from.clone());
    safe_headers.insert("To".into(), to.clone());
    if !cc.is_empty() {
        safe_headers.insert("Cc".into(), cc.join(", "));
    }
    safe_headers.insert("Subject".into(), subject.clone());
    safe_headers.insert("Date".into(), date.clone());
    safe_headers.insert("Message-ID".into(), msg_id.clone());
    if let Some(irt) = &in_reply_to {
        safe_headers.insert("In-Reply-To".into(), irt.clone());
    }
    Ok(Some(MailMessage {
        id: msg_id,
        account: account.email.clone(),
        from,
        to,
        cc,
        reply_to,
        in_reply_to,
        references,
        subject,
        date,
        unseen,
        headers: safe_headers,
        text,
        html,
        attachments,
    }))
}

/// Validates a header value against CRLF injection.
fn sanitize_header(val: &str, field: &str) -> Result<String, String> {
    let trimmed = val.trim();
    if trimmed.contains(['\r', '\n']) {
        return Err(format!("{field} must not contain line breaks"));
    }
    Ok(trimmed.to_string())
}

/// Extracts the bare ASCII email address from `"Name <a@b.com>"` or `"a@b.com"`.
fn bare_email(addr: &str) -> Result<String, String> {
    let s = sanitize_header(addr, "address")?;
    let email = if let Some(open) = s.rfind('<')
        && let Some(close) = s[open + 1..].find('>')
    {
        if !s[open + 1 + close + 1..].trim().is_empty() {
            return Err(format!("invalid email address: {addr:?}"));
        }
        s[open + 1..open + 1 + close].trim()
    } else {
        s.as_str()
    };
    if !email.is_ascii()
        || !email.contains('@')
        || email.contains([' ', '\t', '<', '>', ',', ';', '"', '(', ')'])
        || email.bytes().any(|b| b < 0x20 || b == 0x7f)
    {
        return Err(format!("invalid email address: {addr:?}"));
    }
    Ok(email.to_string())
}

/// Base64-encodes `bytes` and wraps lines at 76 characters with CRLF (RFC 2045).
fn base64_wrap_76(bytes: &[u8]) -> String {
    let encoded = data_encoding::BASE64.encode(bytes);
    let mut out = String::with_capacity(encoded.len() + encoded.len() / 38 + 2);
    for (i, chunk) in encoded.as_bytes().chunks(76).enumerate() {
        if i > 0 {
            out.push_str("\r\n");
        }
        out.push_str(std::str::from_utf8(chunk).unwrap_or_default());
    }
    out
}

/// RFC 2047 UTF-8 Base64 encodes a header value when it contains non-ASCII
/// characters, folding encoded words to at most 75 characters each.
fn encode_rfc2047(val: &str) -> String {
    if val.is_ascii() {
        return val.to_string();
    }
    // `=?UTF-8?B?` (10) + `?=` (2) = 12 chars overhead -> <= 63 base64 chars -> <= 45 raw bytes per chunk.
    let mut words = Vec::new();
    let mut chunk = String::new();
    for ch in val.chars() {
        if chunk.len() + ch.len_utf8() > 45 && !chunk.is_empty() {
            words.push(format!(
                "=?UTF-8?B?{}?=",
                data_encoding::BASE64.encode(chunk.as_bytes())
            ));
            chunk.clear();
        }
        chunk.push(ch);
    }
    if !chunk.is_empty() {
        words.push(format!(
            "=?UTF-8?B?{}?=",
            data_encoding::BASE64.encode(chunk.as_bytes())
        ));
    }
    words.join("\r\n ")
}

/// RFC 2047 encodes non-ASCII display names and quotes ASCII display names
/// containing RFC 5322 specials (commas, quotes, etc.).
fn encode_address_header(addr: &str) -> String {
    if let Some(open) = addr.rfind('<') {
        let raw_name = addr[..open].trim();
        let rest = addr[open..].trim();
        let already_quoted = raw_name.len() >= 2 && raw_name.starts_with('"') && raw_name.ends_with('"');
        let name = if already_quoted {
            let inner = &raw_name[1..raw_name.len() - 1];
            // Unescape quoted-pairs so re-escaping never doubles backslashes/quotes.
            let mut unescaped = String::with_capacity(inner.len());
            let mut chars = inner.chars();
            while let Some(c) = chars.next() {
                if c == '\\'
                    && let Some(next) = chars.next()
                {
                    unescaped.push(next);
                } else {
                    unescaped.push(c);
                }
            }
            unescaped
        } else {
            raw_name.to_string()
        };
        if !name.is_empty() {
            if !name.is_ascii() {
                return format!("{} {rest}", encode_rfc2047(&name));
            }
            if already_quoted
                || name
                    .chars()
                    .any(|c| matches!(c, '(' | ')' | '<' | '>' | '[' | ']' | ':' | ';' | '@' | '\\' | ',' | '.' | '"'))
            {
                let escaped = name.replace('\\', "\\\\").replace('"', "\\\"");
                return format!("\"{escaped}\" {rest}");
            }
        }
    }
    if addr.is_ascii() {
        addr.to_string()
    } else {
        encode_rfc2047(addr)
    }
}

/// Formats `filename` for Content-Disposition / Content-Type, adding RFC 2231
/// `filename*=UTF-8''...` when non-ASCII.
fn format_attachment_filename(filename: &str) -> (String, String) {
    if filename.is_ascii() {
        return (
            format!("name=\"{filename}\""),
            format!("filename=\"{filename}\""),
        );
    }
    let fallback: String = filename
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') { c } else { '_' })
        .collect();
    let mut pct = String::with_capacity(filename.len() * 3);
    for b in filename.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_') {
            pct.push(*b as char);
        } else {
            pct.push_str(&format!("%{:02X}", b));
        }
    }
    (
        format!("name=\"{fallback}\"; name*=UTF-8''{pct}"),
        format!("filename=\"{fallback}\"; filename*=UTF-8''{pct}"),
    )
}

/// Builds an RFC 5322 / MIME message. `bcc` is intentionally excluded from headers.
pub fn build_mime_message(
    from: &str,
    req: &SendMailRequest,
    message_id: &str,
    date_rfc2822: &str,
) -> Result<(Vec<u8>, Vec<String>), String> {
    if req.to.is_empty() {
        return Err("to must contain at least one recipient".into());
    }
    let has_text = req.text.as_deref().is_some_and(|s| !s.is_empty());
    let has_html = req.html.as_deref().is_some_and(|s| !s.is_empty());
    if !has_text && !has_html {
        return Err("at least one of text or html is required".into());
    }
    let subject = encode_rfc2047(&sanitize_header(&req.subject, "subject")?);
    let mut rcpt_to = Vec::new();
    let mut to_hdr = Vec::new();
    for a in &req.to {
        let clean = sanitize_header(a, "to")?;
        rcpt_to.push(bare_email(&clean)?);
        to_hdr.push(encode_address_header(&clean));
    }
    let mut cc_hdr = Vec::new();
    for a in &req.cc {
        let clean = sanitize_header(a, "cc")?;
        rcpt_to.push(bare_email(&clean)?);
        cc_hdr.push(encode_address_header(&clean));
    }
    for a in &req.bcc {
        let clean = sanitize_header(a, "bcc")?;
        rcpt_to.push(bare_email(&clean)?);
    }
    let mut decoded_attachments = Vec::with_capacity(req.attachments.len());
    let mut total_attach_bytes = 0usize;
    for att in &req.attachments {
        let filename = sanitize_header(&att.filename, "attachment filename")?
            .replace('"', "'");
        if filename.is_empty() {
            return Err("attachment filename must not be empty".into());
        }
        let clean_b64: Vec<u8> = att
            .content_base64
            .bytes()
            .filter(|b| !b.is_ascii_whitespace())
            .collect();
        let bytes = data_encoding::BASE64
            .decode(&clean_b64)
            .map_err(|_| format!("invalid base64 in attachment {filename:?}"))?;
        total_attach_bytes = total_attach_bytes.saturating_add(bytes.len());
        if total_attach_bytes > MAX_TOTAL_ATTACHMENT_BYTES {
            return Err("attachments are too large (max 10 MiB total)".into());
        }
        let ct = sanitize_header(
            att.content_type
                .as_deref()
                .unwrap_or("application/octet-stream"),
            "attachment contentType",
        )?;
        decoded_attachments.push((filename, ct, bytes));
    }

    let mut msg = String::new();
    msg.push_str(&format!(
        "From: {}\r\n",
        encode_address_header(&sanitize_header(from, "from")?)
    ));
    msg.push_str(&format!("To: {}\r\n", to_hdr.join(", ")));
    if !cc_hdr.is_empty() {
        msg.push_str(&format!("Cc: {}\r\n", cc_hdr.join(", ")));
    }
    msg.push_str(&format!("Subject: {subject}\r\n"));
    msg.push_str(&format!("Date: {date_rfc2822}\r\n"));
    msg.push_str(&format!("Message-ID: {message_id}\r\n"));
    if let Some(irt) = req.in_reply_to.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        msg.push_str(&format!("In-Reply-To: {}\r\n", sanitize_header(irt, "inReplyTo")?));
    }
    if !req.references.is_empty() {
        let mut refs = Vec::new();
        for r in &req.references {
            let clean = sanitize_header(r, "references")?;
            if !clean.is_empty() {
                refs.push(clean);
            }
        }
        if !refs.is_empty() {
            msg.push_str(&format!("References: {}\r\n", refs.join(" ")));
        }
    }
    msg.push_str("MIME-Version: 1.0\r\n");

    let build_body = |out: &mut String| {
        if has_text && has_html {
            let alt = "prism-alt-boundary-9f3a2c";
            out.push_str(&format!("Content-Type: multipart/alternative; boundary=\"{alt}\"\r\n\r\n"));
            out.push_str(&format!("--{alt}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\n"));
            out.push_str(&base64_wrap_76(req.text.as_deref().unwrap_or_default().as_bytes()));
            out.push_str(&format!("\r\n--{alt}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\n"));
            out.push_str(&base64_wrap_76(req.html.as_deref().unwrap_or_default().as_bytes()));
            out.push_str(&format!("\r\n--{alt}--\r\n"));
        } else if has_html {
            out.push_str("Content-Type: text/html; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\n");
            out.push_str(&base64_wrap_76(req.html.as_deref().unwrap_or_default().as_bytes()));
            out.push_str("\r\n");
        } else {
            out.push_str("Content-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: base64\r\n\r\n");
            out.push_str(&base64_wrap_76(req.text.as_deref().unwrap_or_default().as_bytes()));
            out.push_str("\r\n");
        }
    };

    if decoded_attachments.is_empty() {
        build_body(&mut msg);
    } else {
        let mixed = "prism-mixed-boundary-7e4b1d";
        msg.push_str(&format!("Content-Type: multipart/mixed; boundary=\"{mixed}\"\r\n\r\n"));
        msg.push_str(&format!("--{mixed}\r\n"));
        build_body(&mut msg);
        for (filename, ct, bytes) in decoded_attachments {
            let (name_param, file_param) = format_attachment_filename(&filename);
            msg.push_str(&format!(
                "--{mixed}\r\nContent-Type: {ct}; {name_param}\r\nContent-Disposition: attachment; {file_param}\r\nContent-Transfer-Encoding: base64\r\n\r\n"
            ));
            msg.push_str(&base64_wrap_76(&bytes));
            msg.push_str("\r\n");
        }
        msg.push_str(&format!("--{mixed}--\r\n"));
    }

    Ok((msg.into_bytes(), rcpt_to))
}

/// Resolves the sending account's email address for `wanted` (or the sole account).
pub fn resolve_send_account_email(
    accounts: &[MailAccount],
    wanted: Option<&str>,
) -> Result<String, String> {
    pick_send_account(accounts, wanted).map(|a| a.email.clone())
}

fn pick_send_account<'a>(
    accounts: &'a [MailAccount],
    wanted: Option<&str>,
) -> Result<&'a MailAccount, String> {
    if accounts.is_empty() {
        return Err("no mail accounts are set up (Prism › Phone › Mail)".into());
    }
    let Some(w) = wanted.map(str::trim).filter(|s| !s.is_empty()) else {
        if accounts.len() == 1 {
            return Ok(&accounts[0]);
        }
        return Err(format!(
            "multiple mail accounts are configured ({}); specify account",
            accounts
                .iter()
                .map(|a| format!("{} <{}>", a.name(), a.email))
                .collect::<Vec<_>>()
                .join(", ")
        ));
    };
    accounts
        .iter()
        .find(|a| a.email.eq_ignore_ascii_case(w) || a.label.eq_ignore_ascii_case(w) || a.id == w)
        .ok_or_else(|| format!("no mail account {w:?}"))
}

/// Sends an email over SMTP (implicit TLS / STARTTLS / plain, PLAIN or XOAUTH2) or JMAP.
pub async fn send_mail(
    accounts: &[MailAccount],
    req: &SendMailRequest,
    deadline: Instant,
    tokens: &MailTokens,
) -> Result<SentMail, String> {
    let account = pick_send_account(accounts, req.account.as_deref())?;
    let domain = account
        .email
        .split_once('@')
        .map(|(_, d)| d)
        .unwrap_or("prism.local");
    let message_id = if let Some(req_id) = req
        .request_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        format!(
            "<prism-req-{}@{}>",
            &rocky_prism::sha256_hex(req_id)[..24],
            domain
        )
    } else {
        let mut rand = [0u8; 8];
        getrandom::getrandom(&mut rand)
            .map_err(|e| format!("could not generate Message-ID: {e}"))?;
        format!(
            "<prism-{}.{}@{}>",
            Utc::now().timestamp(),
            hex::encode(rand),
            domain
        )
    };
    let date_rfc2822 = Utc::now().to_rfc2822();
    let (raw_mime, rcpt_to) = build_mime_message(&account.email, req, &message_id, &date_rfc2822)?;

    let left = deadline.saturating_duration_since(Instant::now());
    if left.is_zero() {
        return Err("the request timed out".into());
    }
    tokio::time::timeout(left, async {
        if account.protocol == "jmap" && !account.uses_quickme() {
            jmap_send(account, req, &message_id).await
        } else {
            let login = if account.uses_quickme() {
                let token = tokens.provider_token(&account.quickme_target).await?;
                Login::OAuth(token)
            } else {
                Login::Password
            };
            smtp_send(account, login, &rcpt_to, &raw_mime).await
        }
    })
    .await
    .map_err(|_| "sending mail timed out".to_string())??;

    Ok(SentMail {
        message_id,
        account: account.email.clone(),
        to: req.to.clone(),
        cc: req.cc.clone(),
        subject: req.subject.clone(),
        in_reply_to: req.in_reply_to.clone(),
    })
}

async fn smtp_read_reply<S: Stream>(io: &mut BufReader<S>) -> Result<(u16, String), String> {
    let mut last_line;
    let mut code;
    loop {
        let mut buf = Vec::new();
        let n = tokio::time::timeout(IO_TIMEOUT, io.read_until(b'\n', &mut buf))
            .await
            .map_err(|_| "the SMTP server stopped answering".to_string())?
            .map_err(|e| e.to_string())?;
        if n == 0 {
            return Err("the SMTP server closed the connection".into());
        }
        let line = String::from_utf8_lossy(&buf)
            .trim_end_matches(['\r', '\n'])
            .to_string();
        if line.len() >= 3
            && let Ok(c) = line[..3].parse::<u16>()
        {
            code = c;
        } else {
            return Err(format!("malformed SMTP reply: {line}"));
        }
        last_line = line.clone();
        if line.len() < 4 || line.as_bytes()[3] != b'-' {
            break;
        }
    }
    Ok((code, last_line))
}

async fn smtp_cmd<S: Stream>(
    io: &mut BufReader<S>,
    cmd: &str,
    expect_prefix: u16,
    label: &str,
) -> Result<String, String> {
    io.get_mut()
        .write_all(format!("{cmd}\r\n").as_bytes())
        .await
        .map_err(|e| e.to_string())?;
    io.get_mut().flush().await.map_err(|e| e.to_string())?;
    let (code, line) = smtp_read_reply(io).await?;
    if code / 100 != expect_prefix {
        return Err(format!("SMTP {label} refused: {line}"));
    }
    Ok(line)
}

async fn smtp_send(
    account: &MailAccount,
    login: Login,
    rcpt_to: &[String],
    raw_mime: &[u8],
) -> Result<(), String> {
    if account.smtp_host.trim().is_empty() {
        return Err(format!("{} has no SMTP host configured", account.name()));
    }
    let tcp = tokio::time::timeout(
        IO_TIMEOUT,
        TcpStream::connect((account.smtp_host.as_str(), account.smtp_port)),
    )
    .await
    .map_err(|_| "SMTP connection timed out".to_string())?
    .map_err(|e| format!("could not connect to SMTP: {e}"))?;

    let mut io: BufReader<Box<dyn Stream>> = match account.smtp_tls.as_str() {
        "none" => {
            let mut io = BufReader::new(Box::new(tcp) as Box<dyn Stream>);
            let (code, line) = smtp_read_reply(&mut io).await?;
            if code / 100 != 2 {
                return Err(format!("SMTP greeting refused: {line}"));
            }
            smtp_cmd(&mut io, "EHLO prism.local", 2, "EHLO").await?;
            io
        }
        "starttls" => {
            let mut plain = BufReader::new(tcp);
            let (code, line) = smtp_read_reply(&mut plain).await?;
            if code / 100 != 2 {
                return Err(format!("SMTP greeting refused: {line}"));
            }
            smtp_cmd(&mut plain, "EHLO prism.local", 2, "EHLO").await?;
            smtp_cmd(&mut plain, "STARTTLS", 2, "STARTTLS").await?;
            let upgraded = tls(plain.into_inner(), &account.smtp_host).await?;
            let mut io = BufReader::new(upgraded);
            smtp_cmd(&mut io, "EHLO prism.local", 2, "EHLO").await?;
            io
        }
        _ => {
            let mut io = BufReader::new(tls(tcp, &account.smtp_host).await?);
            let (code, line) = smtp_read_reply(&mut io).await?;
            if code / 100 != 2 {
                return Err(format!("SMTP greeting refused: {line}"));
            }
            smtp_cmd(&mut io, "EHLO prism.local", 2, "EHLO").await?;
            io
        }
    };

    match login {
        Login::OAuth(token) => {
            let creds = xoauth2(account.user(), &token);
            smtp_cmd(&mut io, &format!("AUTH XOAUTH2 {creds}"), 2, "AUTH XOAUTH2").await?;
        }
        Login::Password => {
            if !account.password.is_empty() {
                let plain = data_encoding::BASE64
                    .encode(format!("\0{}\0{}", account.user(), account.password).as_bytes());
                smtp_cmd(&mut io, &format!("AUTH PLAIN {plain}"), 2, "AUTH PLAIN").await?;
            }
        }
    }

    let from_addr = bare_email(&account.email)?;
    smtp_cmd(&mut io, &format!("MAIL FROM:<{from_addr}>"), 2, "MAIL FROM").await?;
    for rcpt in rcpt_to {
        smtp_cmd(&mut io, &format!("RCPT TO:<{rcpt}>"), 2, "RCPT TO").await?;
    }
    smtp_cmd(&mut io, "DATA", 3, "DATA").await?;
    // Dot-stuff lines beginning with '.' per RFC 5321 §4.5.2.
    let mut stuffed = Vec::with_capacity(raw_mime.len() + 64);
    for line in raw_mime.split(|&b| b == b'\n') {
        let line = line.strip_suffix(b"\r").unwrap_or(line);
        if line.starts_with(b".") {
            stuffed.push(b'.');
        }
        stuffed.extend_from_slice(line);
        stuffed.extend_from_slice(b"\r\n");
    }
    stuffed.extend_from_slice(b".\r\n");
    io.get_mut()
        .write_all(&stuffed)
        .await
        .map_err(|e| format!("post-DATA: {e}"))?;
    io.get_mut()
        .flush()
        .await
        .map_err(|e| format!("post-DATA: {e}"))?;
    let (code, line) = smtp_read_reply(&mut io)
        .await
        .map_err(|e| format!("post-DATA: {e}"))?;
    if !(100..=599).contains(&code) {
        return Err(format!("post-DATA: unparseable SMTP reply: {line}"));
    }
    if code / 100 != 2 {
        return Err(format!("SMTP DATA refused: {line}"));
    }
    let _ = smtp_cmd(&mut io, "QUIT", 2, "QUIT").await;
    Ok(())
}

fn build_jmap_submission_body(
    account_id: &str,
    identity_id: &str,
    email_obj: Value,
    mail_from: String,
    rcpt_to: Vec<Value>,
    on_success_patch: Value,
) -> Value {
    json!({
        "using": [
            "urn:ietf:params:jmap:core",
            "urn:ietf:params:jmap:mail",
            "urn:ietf:params:jmap:submission"
        ],
        "methodCalls": [
            ["Email/set", {
                "accountId": account_id,
                "create": { "draft": email_obj }
            }, "e"],
            ["EmailSubmission/set", {
                "accountId": account_id,
                "create": {
                    "sub": {
                        "emailId": "#draft",
                        "identityId": identity_id,
                        "envelope": {
                            "mailFrom": { "email": mail_from },
                            "rcptTo": rcpt_to
                        }
                    }
                },
                "onSuccessUpdateEmail": {
                    "#sub": on_success_patch
                }
            }, "s"]
        ]
    })
}

async fn jmap_send(
    account: &MailAccount,
    req: &SendMailRequest,
    message_id: &str,
) -> Result<(), String> {
    if !req.attachments.is_empty() {
        return Err("attachments are not supported over JMAP; use an SMTP account".into());
    }
    if account.jmap_url.trim().is_empty() {
        return Err(format!("{} has no JMAP URL configured", account.name()));
    }
    let client = reqwest::Client::builder()
        .timeout(IO_TIMEOUT)
        .build()
        .map_err(|e| e.to_string())?;
    let session: Value = client
        .get(&account.jmap_url)
        .bearer_auth(&account.password)
        .send()
        .await
        .map_err(|e| format!("JMAP session failed: {}", e.without_url()))?
        .error_for_status()
        .map_err(|e| format!("JMAP session refused: {}", e.status().unwrap_or_default()))?
        .json()
        .await
        .map_err(|e| format!("JMAP session invalid JSON: {}", e.without_url()))?;
    let api_url = session["apiUrl"]
        .as_str()
        .ok_or("JMAP session has no apiUrl")?;
    let account_id = session["primaryAccounts"]["urn:ietf:params:jmap:mail"]
        .as_str()
        .ok_or("JMAP session has no mail account")?;

    // Look up Drafts and Sent mailbox IDs and the sending identity so
    // Email/set has valid mailboxIds and EmailSubmission/set has a plain
    // string identityId (RFC 8620 §3.7 forbids nested result references).
    let mb_body = json!({
        "using": [
            "urn:ietf:params:jmap:core",
            "urn:ietf:params:jmap:mail",
            "urn:ietf:params:jmap:submission"
        ],
        "methodCalls": [
            ["Mailbox/query", { "accountId": account_id, "filter": { "role": "drafts" }, "limit": 1 }, "d"],
            ["Mailbox/query", { "accountId": account_id, "filter": { "role": "sent" }, "limit": 1 }, "s"],
            ["Identity/get", { "accountId": account_id }, "i"]
        ]
    });
    let mb_resp: Value = client
        .post(api_url)
        .bearer_auth(&account.password)
        .json(&mb_body)
        .send()
        .await
        .map_err(|e| format!("JMAP mailbox query failed: {}", e.without_url()))?
        .error_for_status()
        .map_err(|e| format!("JMAP mailbox query refused: {}", e.status().unwrap_or_default()))?
        .json()
        .await
        .map_err(|e| format!("JMAP mailbox response invalid JSON: {}", e.without_url()))?;
    let mailbox_id = |call_id: &str| -> Option<String> {
        mb_resp["methodResponses"]
            .as_array()?
            .iter()
            .find(|r| r[2] == call_id && r[0] == "Mailbox/query")?
            .get(1)?["ids"]
            .as_array()?
            .first()?
            .as_str()
            .map(ToOwned::to_owned)
    };
    let drafts_id = mailbox_id("d").ok_or("JMAP account has no Drafts mailbox")?;
    let sent_id = mailbox_id("s");
    let identity_id = mb_resp["methodResponses"]
        .as_array()
        .and_then(|resps| {
            resps
                .iter()
                .find(|r| r[2] == "i" && r[0] == "Identity/get")
                .and_then(|r| r.get(1))
                .and_then(|v| v["list"].as_array())
        })
        .and_then(|list| {
            list.iter()
                .find(|id| {
                    id["email"]
                        .as_str()
                        .is_some_and(|e| e.eq_ignore_ascii_case(&account.email))
                })
                .or_else(|| list.first())
                .and_then(|id| id["id"].as_str())
                .map(ToOwned::to_owned)
        })
        .ok_or("JMAP account has no sending identity")?;

    let to_jmap_addrs = |list: &[String]| -> Result<Vec<Value>, String> {
        list.iter()
            .map(|a| Ok(json!({ "email": bare_email(a)? })))
            .collect()
    };
    let mut rcpt_to = Vec::new();
    for a in req.to.iter().chain(req.cc.iter()).chain(req.bcc.iter()) {
        rcpt_to.push(json!({ "email": bare_email(a)? }));
    }
    // Intentionally omit `bcc` from the stored Email object; deliver to BCC
    // recipients via the submission envelope only.
    let mut email_obj = json!({
        "mailboxIds": { drafts_id.clone(): true },
        "keywords": { "$draft": true },
        "from": [{ "email": account.email }],
        "to": to_jmap_addrs(&req.to)?,
        "subject": sanitize_header(&req.subject, "subject")?,
        "messageId": [message_id.trim_matches(['<', '>'])],
        "bodyValues": {}
    });
    if !req.cc.is_empty() {
        email_obj["cc"] = Value::Array(to_jmap_addrs(&req.cc)?);
    }
    if let Some(irt) = &req.in_reply_to {
        email_obj["inReplyTo"] = json!([irt.trim_matches(['<', '>'])]);
    }
    if !req.references.is_empty() {
        email_obj["references"] = json!(
            req.references
                .iter()
                .map(|r| r.trim_matches(['<', '>']))
                .collect::<Vec<_>>()
        );
    }
    if let Some(text) = &req.text {
        email_obj["textBody"] = json!([{ "partId": "text", "type": "text/plain" }]);
        email_obj["bodyValues"]["text"] = json!({ "value": text });
    }
    if let Some(html) = &req.html {
        email_obj["htmlBody"] = json!([{ "partId": "html", "type": "text/html" }]);
        email_obj["bodyValues"]["html"] = json!({ "value": html });
    }
    let mut on_success_patch = serde_json::Map::new();
    on_success_patch.insert("keywords/$draft".into(), Value::Null);
    if let Some(sent) = sent_id {
        on_success_patch.insert(format!("mailboxIds/{drafts_id}"), Value::Null);
        on_success_patch.insert(format!("mailboxIds/{sent}"), json!(true));
    }
    let body = build_jmap_submission_body(
        account_id,
        &identity_id,
        email_obj,
        bare_email(&account.email)?,
        rcpt_to,
        Value::Object(on_success_patch),
    );
    let resp: Value = client
        .post(api_url)
        .bearer_auth(&account.password)
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("JMAP send failed: {}", e.without_url()))?
        .error_for_status()
        .map_err(|e| format!("JMAP send refused: {}", e.status().unwrap_or_default()))?
        .json()
        .await
        .map_err(|e| format!("JMAP send invalid JSON: {}", e.without_url()))?;
    let responses = resp["methodResponses"]
        .as_array()
        .ok_or("JMAP send response missing methodResponses")?;
    for r in responses {
        let method = r[0].as_str().unwrap_or("");
        if method == "error" {
            let kind = r[1]["type"].as_str().unwrap_or("error");
            let desc = r[1]["description"].as_str().unwrap_or("");
            return Err(format!("JMAP send error ({kind}): {desc}"));
        }
        if let Some(not_created) = r[1]["notCreated"].as_object()
            && !not_created.is_empty()
        {
            return Err(format!("JMAP {method} notCreated: {not_created:?}"));
        }
        if let Some(not_submitted) = r[1]["notSubmitted"].as_object()
            && !not_submitted.is_empty()
        {
            return Err(format!("JMAP {method} notSubmitted: {not_submitted:?}"));
        }
    }
    Ok(())
}

// --- IMAP -------------------------------------------------------------------

trait Stream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Stream for T {}

fn tls_config() -> Arc<tokio_rustls::rustls::ClientConfig> {
    static CONFIG: std::sync::LazyLock<Arc<tokio_rustls::rustls::ClientConfig>> =
        std::sync::LazyLock::new(|| {
            let roots = tokio_rustls::rustls::RootCertStore {
                roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
            };
            Arc::new(
                tokio_rustls::rustls::ClientConfig::builder_with_provider(Arc::new(
                    tokio_rustls::rustls::crypto::ring::default_provider(),
                ))
                .with_safe_default_protocol_versions()
                .expect("TLS versions")
                .with_root_certificates(roots)
                .with_no_client_auth(),
            )
        });
    Arc::clone(&CONFIG)
}

async fn tls(stream: TcpStream, host: &str) -> Result<Box<dyn Stream>, String> {
    let name = tokio_rustls::rustls::pki_types::ServerName::try_from(host.to_string())
        .map_err(|_| format!("{host} is not a TLS server name"))?;
    let tls = tokio_rustls::TlsConnector::from(tls_config())
        .connect(name, stream)
        .await
        .map_err(|e| format!("TLS with {host} failed: {e}"))?;
    Ok(Box::new(tls))
}

/// One IMAP response line with the literals it carried: each `{n}` and the
/// n bytes after it become `{}` in `text`, the bytes in `literals`.
#[derive(Debug, Default)]
struct Unit {
    text: String,
    literals: Vec<Vec<u8>>,
}

struct Imap<S> {
    io: BufReader<S>,
    tag: u32,
}

impl<S: Stream> Imap<S> {
    async fn line(&mut self) -> Result<Vec<u8>, String> {
        let mut buf = Vec::new();
        let n = tokio::time::timeout(IO_TIMEOUT, self.io.read_until(b'\n', &mut buf))
            .await
            .map_err(|_| "the IMAP server stopped answering".to_string())?
            .map_err(|e| e.to_string())?;
        if n == 0 {
            return Err("the IMAP server closed the connection".into());
        }
        Ok(buf)
    }

    async fn unit(&mut self) -> Result<Unit, String> {
        let mut unit = Unit::default();
        let mut total_bytes = 0usize;
        loop {
            let line = self.line().await?;
            total_bytes = total_bytes.saturating_add(line.len());
            if total_bytes > MAX_IMAP_LITERAL_BYTES {
                return Err(format!(
                    "IMAP response too large (exceeded {MAX_IMAP_LITERAL_BYTES} bytes)"
                ));
            }
            let text = String::from_utf8_lossy(&line);
            let trimmed = text.trim_end_matches(['\r', '\n']);
            // A literal: `{123}` at the end of the line, then 123 bytes.
            if let Some(open) = trimmed.rfind('{')
                && trimmed.ends_with('}')
                && let Ok(n) = trimmed[open + 1..trimmed.len() - 1]
                    .trim_end_matches('+')
                    .parse::<usize>()
            {
                total_bytes = total_bytes.saturating_add(n);
                if n > MAX_IMAP_LITERAL_BYTES || total_bytes > MAX_IMAP_LITERAL_BYTES {
                    return Err(format!(
                        "IMAP literal too large ({n} bytes; max {MAX_IMAP_LITERAL_BYTES})"
                    ));
                }
                unit.text.push_str(&trimmed[..open]);
                unit.text.push_str("{}");
                let mut bytes = vec![0; n];
                tokio::time::timeout(IO_TIMEOUT, self.io.read_exact(&mut bytes))
                    .await
                    .map_err(|_| "the IMAP server stopped answering".to_string())?
                    .map_err(|e| e.to_string())?;
                unit.literals.push(bytes);
                continue;
            }
            unit.text.push_str(trimmed);
            return Ok(unit);
        }
    }

    async fn send(&mut self, line: &str) -> Result<(), String> {
        let io = self.io.get_mut();
        io.write_all(format!("{line}\r\n").as_bytes())
            .await
            .map_err(|e| e.to_string())?;
        io.flush().await.map_err(|e| e.to_string())
    }

    /// `AUTHENTICATE XOAUTH2`: the credentials go after the server's `+`.
    /// A refusal comes as another `+` with a base64 JSON challenge (Gmail:
    /// `{"status":"400","schemes":"Bearer",...}`), which an empty line
    /// answers before the tagged `NO`.
    async fn authenticate_xoauth2(&mut self, user: &str, token: &str) -> Result<(), String> {
        self.tag += 1;
        let tag = format!("P{}", self.tag);
        self.send(&format!("{tag} AUTHENTICATE XOAUTH2")).await?;
        let mut sent = false;
        let mut challenge = String::new();
        loop {
            let unit = self.unit().await?;
            if let Some(rest) = unit.text.strip_prefix('+') {
                if sent {
                    challenge = xoauth2_challenge(rest.trim());
                    self.send("").await?;
                } else {
                    self.send(&xoauth2(user, token)).await?;
                    sent = true;
                }
                continue;
            }
            if let Some(rest) = unit.text.strip_prefix(&format!("{tag} ")) {
                if rest.len() >= 2 && rest[..2].eq_ignore_ascii_case("OK") {
                    return Ok(());
                }
                let mut why = format!("the IMAP server refused the sign-in: {}", rest.trim());
                if !challenge.is_empty() {
                    why.push_str(&format!(" ({challenge})"));
                }
                return Err(why);
            }
        }
    }

    /// Sends a command and reads up to its tagged answer, which must be OK.
    async fn cmd(&mut self, command: &str) -> Result<Vec<Unit>, String> {
        self.tag += 1;
        let tag = format!("P{}", self.tag);
        self.send(&format!("{tag} {command}")).await?;
        let mut out = Vec::new();
        loop {
            let unit = self.unit().await?;
            if let Some(rest) = unit.text.strip_prefix(&format!("{tag} ")) {
                if rest.len() >= 2 && rest[..2].eq_ignore_ascii_case("OK") {
                    return Ok(out);
                }
                let verb = command.split_whitespace().next().unwrap_or("");
                return Err(format!("the IMAP server refused {verb}: {}", rest.trim()));
            }
            out.push(unit);
        }
    }
}

/// XOAUTH2's initial response: base64 of `user=…^Aauth=Bearer …^A^A`.
pub fn xoauth2(user: &str, token: &str) -> String {
    data_encoding::BASE64.encode(format!("user={user}\x01auth=Bearer {token}\x01\x01").as_bytes())
}

/// What a refused XOAUTH2 challenge says, without anything secret in it:
/// its `status` (and `scope`), or nothing when it isn't Gmail's JSON.
fn xoauth2_challenge(b64: &str) -> String {
    let Some(v) = data_encoding::BASE64
        .decode(b64.as_bytes())
        .ok()
        .and_then(|b| serde_json::from_slice::<Value>(&b).ok())
    else {
        return String::new();
    };
    let mut out = Vec::new();
    if let Some(status) = v["status"].as_str() {
        out.push(format!("status {status}"));
    }
    if let Some(scope) = v["scope"].as_str() {
        out.push(format!("scope {scope}"));
    }
    out.join(", ")
}

fn quote(s: &str) -> Result<String, String> {
    if s.bytes().any(|b| b == b'\r' || b == b'\n' || b == 0) {
        return Err("invalid IMAP string: contains control characters".into());
    }
    Ok(format!(
        "\"{}\"",
        s.replace('\\', "\\\\").replace('"', "\\\"")
    ))
}

const MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

/// IMAP's date for SEARCH SINCE (by day, a day early for time zones).
fn imap_date(t: i64) -> String {
    use chrono::Datelike;
    let d = DateTime::<Utc>::from_timestamp(t - 24 * 60 * 60, 0).unwrap_or_default();
    format!("{}-{}-{}", d.day(), MONTHS[d.month0() as usize], d.year())
}

/// The SEARCH criteria: ASCII filters go to the server, the rest are
/// checked here. True in the second place when some are left for here.
fn imap_criteria(s: &Search) -> Result<(String, bool), String> {
    // The body isn't fetched, so text the server can't search for can't be
    // checked here either.
    if s.text
        .as_ref()
        .is_some_and(|t| !t.is_ascii() || t.contains(['\r', '\n']))
    {
        return Err(
            "text with non-ASCII characters can't be searched over IMAP; search for an ASCII word, or by from/subject"
                .into(),
        );
    }
    let mut c = vec![format!("SINCE {}", imap_date(s.since))];
    let mut local = false;
    for (key, value) in [
        ("FROM", &s.from),
        ("TO", &s.to),
        ("SUBJECT", &s.subject),
        ("TEXT", &s.text),
    ] {
        if let Some(v) = value {
            if v.is_ascii() && !v.contains(['\r', '\n', '\0']) {
                c.push(format!("{key} {}", quote(v)?));
            } else {
                local = true;
            }
        }
    }
    if s.unseen {
        c.push("UNSEEN".into());
    }
    Ok((c.join(" "), local))
}

async fn imap(
    account: &MailAccount,
    s: &Search,
    login: Login,
) -> Result<Vec<(i64, MailItem)>, String> {
    let (criteria, local) = imap_criteria(s)?;
    let host = account.imap_host.trim();
    if host.is_empty() {
        return Err("no IMAP server is set up".into());
    }
    let port = if account.imap_port == 0 {
        993
    } else {
        account.imap_port
    };
    let tcp = tokio::time::timeout(IO_TIMEOUT, TcpStream::connect((host, port)))
        .await
        .map_err(|_| format!("{host}:{port} does not answer"))?
        .map_err(|e| format!("could not connect to {host}:{port}: {e}"))?;
    let mut conn = if account.imap_tls == "starttls" {
        let mut plain = Imap {
            io: BufReader::new(tcp),
            tag: 0,
        };
        plain.unit().await?; // the greeting
        plain.cmd("STARTTLS").await?;
        let tag = plain.tag;
        Imap {
            io: BufReader::new(tls(plain.io.into_inner(), host).await?),
            tag,
        }
    } else {
        let stream: Box<dyn Stream> = if account.imap_tls == "none" {
            Box::new(tcp)
        } else {
            tls(tcp, host).await?
        };
        let mut conn = Imap {
            io: BufReader::new(stream),
            tag: 0,
        };
        conn.unit().await?; // the greeting
        conn
    };
    match login {
        Login::Password => conn
            .cmd(&format!(
                "LOGIN {} {}",
                quote(account.user())?,
                quote(&account.password)?
            ))
            .await
            .map(drop)
            .map_err(|e| e.replace("refused LOGIN", "refused the login"))?,
        Login::OAuth(token) => conn.authenticate_xoauth2(account.user(), &token).await?,
    }
    conn.cmd("EXAMINE INBOX").await?;
    let found = conn.cmd(&format!("UID SEARCH {criteria}")).await?;
    let mut uids: Vec<u64> = found
        .iter()
        .filter_map(|u| u.text.strip_prefix("* SEARCH"))
        .flat_map(|rest| {
            rest.split_whitespace()
                .filter_map(|n| n.parse().ok())
                .collect::<Vec<u64>>()
        })
        .collect();
    uids.sort_unstable_by(|a, b| b.cmp(a));
    uids.truncate(if local || s.text.is_some() {
        MAX_CANDIDATES
    } else {
        s.limit
    });
    let mut out = Vec::new();
    if !uids.is_empty() {
        let set = uids
            .iter()
            .map(u64::to_string)
            .collect::<Vec<_>>()
            .join(",");
        let units = conn
            .cmd(&format!(
                "UID FETCH {set} (UID FLAGS BODY.PEEK[HEADER.FIELDS (FROM TO SUBJECT DATE MESSAGE-ID)])"
            ))
            .await?;
        for unit in units {
            if !unit.text.contains(" FETCH ") {
                continue;
            }
            let uid = item_after(&unit.text, "UID ").unwrap_or_default();
            let flags = unit
                .text
                .find("FLAGS (")
                .and_then(|i| unit.text[i + 7..].split(')').next())
                .unwrap_or_default()
                .to_string();
            let headers = headers(unit.literals.first().map(Vec::as_slice).unwrap_or_default());
            let header = |name: &str| {
                headers
                    .iter()
                    .find(|(k, _)| k.eq_ignore_ascii_case(name))
                    .map(|(_, v)| v.clone())
                    .unwrap_or_default()
            };
            let at = DateTime::parse_from_rfc2822(header("Date").trim())
                .ok()
                .map(|d| d.timestamp());
            let message_id = header("Message-ID").trim().to_string();
            let item = MailItem {
                id: if message_id.is_empty() {
                    format!("{}:{uid}", account.email)
                } else {
                    message_id
                },
                account: account.email.clone(),
                from: header("From"),
                to: header("To"),
                subject: header("Subject"),
                date: at
                    .and_then(|t| DateTime::<Utc>::from_timestamp(t, 0))
                    .map(|d| d.to_rfc3339())
                    .unwrap_or_default(),
                unseen: !flags.contains("\\Seen"),
            };
            if s.matches(&item, at) {
                out.push((at.unwrap_or(0), item));
            }
        }
    }
    let _ = conn.cmd("LOGOUT").await;
    Ok(out)
}

fn item_after(text: &str, key: &str) -> Option<String> {
    let i = text.find(key)?;
    Some(
        text[i + key.len()..]
            .split(|c: char| !c.is_ascii_digit())
            .next()?
            .to_string(),
    )
}

/// A header block's fields, unfolded and decoded (RFC 2047).
fn headers(raw: &[u8]) -> Vec<(String, String)> {
    let text = String::from_utf8_lossy(raw);
    let mut out: Vec<(String, String)> = Vec::new();
    for line in text.split("\r\n").flat_map(|l| l.split('\n')) {
        if line.starts_with([' ', '\t']) {
            if let Some(last) = out.last_mut() {
                last.1.push(' ');
                last.1.push_str(line.trim());
            }
        } else if let Some((k, v)) = line.split_once(':') {
            out.push((k.trim().to_string(), v.trim().to_string()));
        }
    }
    for (_, v) in &mut out {
        *v = decode_words(v);
    }
    out
}

/// Decodes RFC 2047 encoded words (`=?UTF-8?B?…?=`, `=?ISO-8859-1?Q?…?=`).
pub fn decode_words(s: &str) -> String {
    let mut out = String::new();
    let mut rest = s;
    let mut last_was_word = false;
    while let Some(start) = rest.find("=?") {
        let before = &rest[..start];
        let Some((word, after)) = encoded_word(&rest[start..]) else {
            out.push_str(&rest[..start + 2]);
            rest = &rest[start + 2..];
            last_was_word = false;
            continue;
        };
        // Whitespace between two encoded words is dropped.
        if !(last_was_word && before.trim().is_empty()) {
            out.push_str(before);
        }
        out.push_str(&word);
        rest = after;
        last_was_word = true;
    }
    out.push_str(rest);
    out
}

fn encoded_word(s: &str) -> Option<(String, &str)> {
    let body = s.strip_prefix("=?")?;
    let (charset, body) = body.split_once('?')?;
    let (encoding, body) = body.split_once('?')?;
    let end = body.find("?=")?;
    let (data, after) = (&body[..end], &body[end + 2..]);
    let bytes = match encoding {
        "B" | "b" => data_encoding::BASE64
            .decode(data.as_bytes())
            .or_else(|_| data_encoding::BASE64_NOPAD.decode(data.trim_end_matches('=').as_bytes()))
            .ok()?,
        "Q" | "q" => {
            let b = data.as_bytes();
            let mut out = Vec::with_capacity(b.len());
            let mut i = 0;
            while i < b.len() {
                match b[i] {
                    b'_' => out.push(b' '),
                    b'=' => {
                        let hex = std::str::from_utf8(b.get(i + 1..i + 3)?).ok()?;
                        out.push(u8::from_str_radix(hex, 16).ok()?);
                        i += 2;
                    }
                    c => out.push(c),
                }
                i += 1;
            }
            out
        }
        _ => return None,
    };
    let charset = charset.split('*').next().unwrap_or("").to_ascii_lowercase();
    let text = match charset.as_str() {
        "iso-8859-1" | "latin1" | "us-ascii" | "windows-1252" => {
            bytes.iter().map(|&b| b as char).collect()
        }
        _ => String::from_utf8_lossy(&bytes).into_owned(),
    };
    Some((text, after))
}

// --- JMAP -------------------------------------------------------------------

async fn jmap(account: &MailAccount, s: &Search) -> Result<Vec<(i64, MailItem)>, String> {
    let url = account.jmap_url.trim();
    if url.is_empty() {
        return Err("no JMAP URL is set up".into());
    }
    let http = reqwest::Client::builder()
        .timeout(IO_TIMEOUT)
        .build()
        .map_err(|e| e.to_string())?;
    let session: Value = http
        .get(url)
        .bearer_auth(&account.password)
        .send()
        .await
        .map_err(|e| format!("the JMAP session: {e}"))?
        .error_for_status()
        .map_err(|e| format!("the JMAP session: {e}"))?
        .json()
        .await
        .map_err(|e| format!("the JMAP session: {e}"))?;
    let api = session["apiUrl"]
        .as_str()
        .ok_or("the JMAP session has no apiUrl")?;
    let account_id = session["primaryAccounts"]["urn:ietf:params:jmap:mail"]
        .as_str()
        .ok_or("the JMAP session has no mail account")?;
    let mut filter = serde_json::Map::new();
    for (key, value) in [
        ("from", &s.from),
        ("to", &s.to),
        ("subject", &s.subject),
        ("text", &s.text),
    ] {
        if let Some(v) = value {
            filter.insert(key.into(), json!(v));
        }
    }
    if let Some(after) = DateTime::<Utc>::from_timestamp(s.since, 0) {
        filter.insert(
            "after".into(),
            json!(after.format("%Y-%m-%dT%H:%M:%SZ").to_string()),
        );
    }
    if s.unseen {
        filter.insert("notKeyword".into(), json!("$seen"));
    }
    let request = json!({
        "using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"],
        "methodCalls": [
            ["Email/query", {
                "accountId": account_id,
                "filter": filter,
                "sort": [{"property": "receivedAt", "isAscending": false}],
                "limit": s.limit,
            }, "q"],
            ["Email/get", {
                "accountId": account_id,
                "#ids": {"resultOf": "q", "name": "Email/query", "path": "/ids"},
                "properties": ["id", "messageId", "from", "to", "subject", "receivedAt", "keywords"],
            }, "g"],
        ],
    });
    let answer: Value = http
        .post(api)
        .bearer_auth(&account.password)
        .json(&request)
        .send()
        .await
        .map_err(|e| format!("JMAP: {e}"))?
        .error_for_status()
        .map_err(|e| format!("JMAP: {e}"))?
        .json()
        .await
        .map_err(|e| format!("JMAP: {e}"))?;
    let responses = answer["methodResponses"]
        .as_array()
        .cloned()
        .unwrap_or_default();
    if let Some(err) = responses.iter().find(|r| r[0] == "error") {
        return Err(format!(
            "JMAP: {}",
            err[1]["type"].as_str().unwrap_or("error")
        ));
    }
    let list = responses
        .iter()
        .find(|r| r[0] == "Email/get")
        .and_then(|r| r[1]["list"].as_array().cloned())
        .unwrap_or_default();
    let addresses = |v: &Value| {
        v.as_array()
            .map(|a| {
                a.iter()
                    .map(|p| {
                        match (
                            p["name"].as_str().filter(|n| !n.is_empty()),
                            p["email"].as_str(),
                        ) {
                            (Some(n), Some(e)) => format!("{n} <{e}>"),
                            (None, Some(e)) => e.to_string(),
                            (Some(n), None) => n.to_string(),
                            _ => String::new(),
                        }
                    })
                    .collect::<Vec<_>>()
                    .join(", ")
            })
            .unwrap_or_default()
    };
    Ok(list
        .iter()
        .map(|m| {
            let at = m["receivedAt"]
                .as_str()
                .and_then(|d| DateTime::parse_from_rfc3339(d).ok())
                .map(|d| d.timestamp());
            let message_id = m["messageId"]
                .as_array()
                .and_then(|a| a.first())
                .and_then(Value::as_str)
                .map(|id| format!("<{id}>"));
            (
                at.unwrap_or(0),
                MailItem {
                    id: message_id.unwrap_or_else(|| {
                        format!("{}:{}", account.email, m["id"].as_str().unwrap_or_default())
                    }),
                    account: account.email.clone(),
                    from: addresses(&m["from"]),
                    to: addresses(&m["to"]),
                    subject: m["subject"].as_str().unwrap_or_default().to_string(),
                    date: at
                        .and_then(|t| DateTime::<Utc>::from_timestamp(t, 0))
                        .map(|d| d.to_rfc3339())
                        .unwrap_or_default(),
                    unseen: m["keywords"]["$seen"] != json!(true),
                },
            )
        })
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encoded_words_are_decoded() {
        assert_eq!(
            decode_words("=?UTF-8?B?QWxleGFuZGVyIE3DvGxsZXI=?= <a@x.at>"),
            "Alexander Müller <a@x.at>"
        );
        assert_eq!(
            decode_words("=?iso-8859-1?Q?J=FCrgen_K?= <j@x.at>"),
            "Jürgen K <j@x.at>"
        );
        assert_eq!(decode_words("=?UTF-8?Q?a?= =?UTF-8?Q?b?="), "ab");
        assert_eq!(decode_words("plain =? text"), "plain =? text");
    }

    #[test]
    fn headers_unfold_and_decode() {
        let h = headers(b"From: =?UTF-8?B?QWxleGFuZGVy?= <a@x.at>\r\nSubject: a long\r\n subject\r\nMessage-ID: <1@x>\r\n\r\n");
        assert_eq!(h[0], ("From".into(), "Alexander <a@x.at>".into()));
        assert_eq!(h[1], ("Subject".into(), "a long subject".into()));
        assert_eq!(h[2], ("Message-ID".into(), "<1@x>".into()));
    }

    #[test]
    fn imap_searches_on_the_server_where_it_can() {
        let s = Search {
            from: Some("alexander".into()),
            subject: Some("Grüße".into()),
            since: 1_796_000_000,
            unseen: true,
            limit: 5,
            ..Default::default()
        };
        let (c, local) = imap_criteria(&s).unwrap();
        assert_eq!(c, "SINCE 29-Nov-2026 FROM \"alexander\" UNSEEN");
        assert!(local);
        // Body text only the server could check: refused, not ignored.
        let text = Search {
            text: Some("Rechnung für".into()),
            ..s
        };
        assert!(imap_criteria(&text).unwrap_err().contains("non-ASCII"));
    }

    #[test]
    fn accounts_come_from_the_settings() {
        // As stored: the bare array, without the fields left at their default.
        let a = parse_accounts(
            r#"[{"id":"1","email":"me@x.at","imapHost":"imap.x.at","password":"p"},{"id":"2","enabled":false}]"#,
        );
        assert_eq!(a.len(), 1);
        assert_eq!(
            (
                a[0].imap_host.as_str(),
                a[0].imap_port,
                a[0].imap_tls.as_str()
            ),
            ("imap.x.at", 993, "implicit")
        );
        assert_eq!(parse_accounts(r#"{"accounts":[{"id":"1"}]}"#).len(), 1);
        assert_eq!(a[0].auth, "password");
        let q = parse_accounts(
            r#"[{"id":"3","email":"me@gmail.com","auth":"quickme","quickmeTarget":"gmail"}]"#,
        );
        assert!(q[0].uses_quickme());
        assert_eq!(q[0].quickme_target, "gmail");
    }

    #[test]
    fn xoauth2_says_who_and_the_token() {
        let s = xoauth2("me@gmail.com", "ya29.t");
        assert_eq!(
            data_encoding::BASE64.decode(s.as_bytes()).unwrap(),
            b"user=me@gmail.com\x01auth=Bearer ya29.t\x01\x01"
        );
        // The example in Google's XOAUTH2 documentation.
        assert_eq!(
            xoauth2(
                "someuser@example.com",
                "ya29.vF9dft4qmTc2Nvb3RlckBhdHRhdmlzdGEuY29tCg"
            ),
            "dXNlcj1zb21ldXNlckBleGFtcGxlLmNvbQFhdXRoPUJlYXJlciB5YTI5LnZGOWRmdDRxbVRjMk52YjNSbGNrQmhkSFJoZG1semRHRXVZMjl0Q2cBAQ=="
        );
    }

    /// A scripted IMAP server on the other end of `io`: each step reads one
    /// line (checked by `expect`) and writes the answer.
    async fn server(io: tokio::io::DuplexStream, steps: Vec<(&'static str, &'static str)>) {
        let mut io = BufReader::new(io);
        for (expect, answer) in steps {
            let mut line = String::new();
            io.read_line(&mut line).await.unwrap();
            assert_eq!(line.trim_end_matches(['\r', '\n']), expect);
            io.get_mut().write_all(answer.as_bytes()).await.unwrap();
        }
    }

    #[tokio::test]
    async fn imap_signs_in_with_xoauth2() {
        let creds = xoauth2("me@gmail.com", "tok");
        let creds: &'static str = Box::leak(creds.into_boxed_str());
        let (ours, theirs) = tokio::io::duplex(4096);
        let fake = tokio::spawn(server(
            theirs,
            vec![
                ("P1 AUTHENTICATE XOAUTH2", "+ \r\n"),
                (
                    creds,
                    "* CAPABILITY IMAP4rev1\r\nP1 OK Thats all she wrote!\r\n",
                ),
            ],
        ));
        let mut imap = Imap {
            io: BufReader::new(ours),
            tag: 0,
        };
        imap.authenticate_xoauth2("me@gmail.com", "tok")
            .await
            .unwrap();
        fake.await.unwrap();
    }

    #[tokio::test]
    async fn a_refused_xoauth2_answers_the_challenge_and_says_why() {
        let creds: &'static str = Box::leak(xoauth2("me@gmail.com", "old").into_boxed_str());
        // {"status":"400","schemes":"Bearer","scope":"https://mail.google.com/"}
        let (ours, theirs) = tokio::io::duplex(4096);
        let fake = tokio::spawn(server(
            theirs,
            vec![
                ("P1 AUTHENTICATE XOAUTH2", "+\r\n"),
                (
                    creds,
                    "+ eyJzdGF0dXMiOiI0MDAiLCJzY2hlbWVzIjoiQmVhcmVyIiwic2NvcGUiOiJodHRwczovL21haWwuZ29vZ2xlLmNvbS8ifQ==\r\n",
                ),
                (
                    "",
                    "P1 NO [AUTHENTICATIONFAILED] Invalid credentials (Failure)\r\n",
                ),
            ],
        ));
        let mut imap = Imap {
            io: BufReader::new(ours),
            tag: 0,
        };
        let err = imap
            .authenticate_xoauth2("me@gmail.com", "old")
            .await
            .unwrap_err();
        fake.await.unwrap();
        assert_eq!(
            err,
            "the IMAP server refused the sign-in: NO [AUTHENTICATIONFAILED] Invalid credentials (Failure) (status 400, scope https://mail.google.com/)"
        );
        assert!(!err.contains("old"));
    }

    #[test]
    fn build_mime_message_includes_cc_reply_headers_and_attachments_and_hides_bcc() {
        let req = SendMailRequest {
            to: vec!["Alice <alice@example.com>".into()],
            cc: vec!["bob@example.com".into()],
            bcc: vec!["secret@example.com".into()],
            subject: "Re: Hello".into(),
            text: Some("Plain body".into()),
            html: Some("<p>HTML body</p>".into()),
            account: None,
            in_reply_to: Some("<orig@example.com>".into()),
            references: vec!["<root@example.com>".into(), "<orig@example.com>".into()],
            attachments: vec![MailAttachmentInput {
                filename: "note.txt".into(),
                content_type: Some("text/plain".into()),
                content_base64: data_encoding::BASE64.encode(b"attached bytes"),
            }],
            request_id: None,
        };
        let (raw, rcpts) = build_mime_message(
            "me@example.com",
            &req,
            "<new@example.com>",
            "Fri, 04 Dec 2026 12:00:00 +0000",
        )
        .unwrap();
        assert_eq!(
            rcpts,
            vec!["alice@example.com", "bob@example.com", "secret@example.com"]
        );
        let text = String::from_utf8(raw).unwrap();
        assert!(text.contains("Cc: bob@example.com\r\n"));
        assert!(!text.contains("secret@example.com"));
        assert!(text.contains("In-Reply-To: <orig@example.com>\r\n"));
        assert!(text.contains("References: <root@example.com> <orig@example.com>\r\n"));
        assert!(text.contains("multipart/mixed"));
        assert!(text.contains("multipart/alternative"));
        assert!(text.contains("filename=\"note.txt\""));

        let parsed = parse_raw_message(text.as_bytes(), "fallback", "me@example.com", false);
        assert_eq!(parsed.id, "<new@example.com>");
        assert_eq!(parsed.cc, vec!["bob@example.com"]);
        assert_eq!(parsed.in_reply_to.as_deref(), Some("<orig@example.com>"));
        assert_eq!(parsed.text, "Plain body");
        assert_eq!(parsed.html.as_deref(), Some("<p>HTML body</p>"));
        assert_eq!(parsed.attachments.len(), 1);
        assert_eq!(parsed.attachments[0].filename, "note.txt");
        assert_eq!(parsed.attachments[0].size, 14);
    }

    #[test]
    fn build_mime_message_rejects_header_injection() {
        let req = SendMailRequest {
            to: vec!["alice@example.com".into()],
            cc: vec![],
            bcc: vec![],
            subject: "Hi\r\nBcc: evil@example.com".into(),
            text: Some("hi".into()),
            html: None,
            account: None,
            in_reply_to: None,
            references: vec![],
            attachments: vec![],
            request_id: None,
        };
        let err = build_mime_message("me@example.com", &req, "<id@x>", "date").unwrap_err();
        assert!(err.contains("line breaks"));
    }

    #[test]
    fn imap_injection_and_control_chars_are_rejected() {
        assert!(validate_message_id("<abc@example.com>").is_ok());
        assert!(validate_message_id("me@example.com:42").is_ok());
        assert!(validate_message_id("<a@b>\r\nA2 LOGOUT").is_err());
        assert!(validate_message_id("<a@b>\0").is_err());
        assert!(validate_message_id("not-a-valid-id").is_err());
        assert!(validate_message_id("<ü@example.com>").is_err());
        assert!(quote("safe").is_ok());
        assert!(quote("bad\r\nLOGOUT").is_err());
        assert!(quote("bad\0null").is_err());
    }

    #[test]
    fn mime_formatting_wraps_base64_and_encodes_non_ascii_headers_and_filenames() {
        let req = SendMailRequest {
            to: vec!["Jürgen Müller <j@example.com>".into()],
            cc: vec![],
            bcc: vec![],
            subject: "Grüße aus Wien".into(),
            text: Some("A".repeat(200)),
            html: None,
            account: None,
            in_reply_to: None,
            references: vec![],
            attachments: vec![MailAttachmentInput {
                filename: "übersicht.txt".into(),
                content_type: Some("text/plain".into()),
                content_base64: data_encoding::BASE64.encode(b"hello"),
            }],
            request_id: None,
        };
        let (raw, _) = build_mime_message("me@example.com", &req, "<1@x>", "date").unwrap();
        let text = String::from_utf8(raw).unwrap();
        assert!(text.contains("Subject: =?UTF-8?B?"));
        assert!(text.contains("To: =?UTF-8?B?"));
        assert!(text.contains("filename*=UTF-8''%C3%BCbersicht.txt"));
        for line in text.split("\r\n") {
            if !line.contains(':') && !line.starts_with("--") {
                assert!(line.len() <= 76, "base64 line too long: {}", line.len());
            }
        }
    }

    #[test]
    fn jmap_submission_uses_plain_identity_id_not_nested_result_reference() {
        let body = build_jmap_submission_body(
            "acc-1",
            "id-42",
            json!({ "subject": "Hi" }),
            "me@example.com".into(),
            vec![json!({ "email": "alice@example.com" })],
            json!({ "keywords/$draft": null }),
        );
        let calls = body["methodCalls"].as_array().unwrap();
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0][0], "Email/set");
        assert_eq!(calls[1][0], "EmailSubmission/set");
        let sub = &calls[1][1]["create"]["sub"];
        assert_eq!(sub["identityId"], "id-42");
        assert!(sub.get("#identityId").is_none());
        assert_eq!(sub["emailId"], "#draft");
    }
}
