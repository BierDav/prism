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
use serde::Deserialize;
use serde_json::{Value, json};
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
        loop {
            let line = self.line().await?;
            let text = String::from_utf8_lossy(&line);
            let trimmed = text.trim_end_matches(['\r', '\n']);
            // A literal: `{123}` at the end of the line, then 123 bytes.
            if let Some(open) = trimmed.rfind('{')
                && trimmed.ends_with('}')
                && let Ok(n) = trimmed[open + 1..trimmed.len() - 1]
                    .trim_end_matches('+')
                    .parse::<usize>()
            {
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

fn quote(s: &str) -> String {
    format!("\"{}\"", s.replace('\\', "\\\\").replace('"', "\\\""))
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
            if v.is_ascii() && !v.contains(['\r', '\n']) {
                c.push(format!("{key} {}", quote(v)));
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
                quote(account.user()),
                quote(&account.password)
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
}
