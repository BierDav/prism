//! The owner's QuickMe session (docs/quickme.md): the settings it lives in,
//! the configured refresher's job that keeps its access token fresh and connects the mail
//! accounts it links, and the calls to QuickMe (Logto at auth.quickme.at).
//!
//! The apps' library uses the settings' shapes and the pure helpers here too
//! (`rocky-prism-ffi`'s `/v1/quickme`), so this module needs no `scripts`.
//!
//! Only the configured node refreshes: every refresh rotates the refresh token, so
//! two holders would sign each other out. Tokens never go to the logs.

use crate::leader::Clock;
use rocky_prism::PrismClient;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::sync::Arc;
use std::time::Duration;

/// The `settings` key of the session the app hands over (and the leader
/// rotates): [`Session`].
pub const SESSION_SETTING: &str = "quickme.session";
/// The `settings` key of the leader's current access token: [`Access`].
pub const ACCESS_SETTING: &str = "quickme.access";
/// The `settings` key of the owner's mail accounts (a JSON array).
pub const MAIL_SETTING: &str = "mail.accounts";
/// QuickMe's issuer; `PRISM_QUICKME_URL` replaces it (tests, staging).
pub const DEFAULT_URL: &str = "https://auth.quickme.at";
/// Prism's Logto application: native, public (PKCE, no secret).
pub const CLIENT_ID: &str = "quickmeprism";
/// The leader refreshes when less than this is left of the access token.
pub const REFRESH_BEFORE_SECS: i64 = 20 * 60;
/// How often the leader looks at the session.
pub const CHECK_EVERY: Duration = Duration::from_secs(60);

pub const AUTH_PASSWORD: &str = "password";
pub const AUTH_QUICKME: &str = "quickme";
pub const TARGET_GMAIL: &str = "gmail";
pub const TARGET_MICROSOFT: &str = "microsoft";

/// What the error says when QuickMe refused the refresh token.
const REFUSED: &str = "QuickMe ended the session (signed out, or it expired); sign in again.";

/// `quickme.session`: the refresh token and who signed in.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Session {
    pub refresh_token: String,
    pub subject: String,
    pub username: String,
    pub email: String,
    pub name: String,
    pub signed_in_at: i64,
    pub device: String,
}

/// `quickme.access`: the leader's current access token and what the account
/// links. `error` is set, and the token empty, once the session is gone.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Access {
    pub access_token: String,
    pub expires_at: i64,
    pub subject: String,
    pub username: String,
    pub email: String,
    pub name: String,
    pub identities: Vec<Identity>,
    pub updated_at: i64,
    pub error: String,
}

/// An account linked to QuickMe: `gmail`, `microsoft`, `google`, `github`, …
#[derive(Clone, Debug, Default, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Identity {
    pub target: String,
    pub email: String,
    pub name: String,
}

/// A setting's JSON as `T`, or `None` when missing or unreadable.
pub fn parse_setting<T: for<'de> Deserialize<'de>>(raw: Option<String>) -> Option<T> {
    raw.and_then(|s| serde_json::from_str(&s).ok())
}

pub async fn read_session(client: &PrismClient) -> Result<Option<Session>, String> {
    let raw = client
        .get_setting(SESSION_SETTING)
        .await
        .map_err(|e| e.to_string())?;
    Ok(parse_setting::<Session>(raw).filter(|s| !s.refresh_token.is_empty()))
}

pub async fn read_access(client: &PrismClient) -> Result<Option<Access>, String> {
    let raw = client
        .get_setting(ACCESS_SETTING)
        .await
        .map_err(|e| e.to_string())?;
    Ok(parse_setting(raw))
}

// --- The ID token ------------------------------------------------------------

/// Who signed in, from an ID token's claims.
#[derive(Clone, Debug, Default, PartialEq, Deserialize)]
#[serde(default)]
pub struct Claims {
    pub sub: String,
    pub username: String,
    pub email: String,
    pub name: String,
}

/// The claims in `id_token`'s payload. The signature is not checked: the
/// token came straight from QuickMe's token endpoint over TLS.
pub fn id_token_claims(id_token: &str) -> Result<Claims, String> {
    let payload = id_token
        .split('.')
        .nth(1)
        .filter(|p| !p.is_empty())
        .ok_or("The ID token is not a JWT.")?;
    let bytes = data_encoding::BASE64URL_NOPAD
        .decode(payload.trim_end_matches('=').as_bytes())
        .map_err(|_| "The ID token's payload is not base64url.")?;
    let value: Value =
        serde_json::from_slice(&bytes).map_err(|_| "The ID token's payload is not JSON.")?;
    // Claims may be null; those count as absent.
    let text = |key: &str| value[key].as_str().unwrap_or_default().to_string();
    let claims = Claims {
        sub: text("sub"),
        username: text("username"),
        email: text("email"),
        name: text("name"),
    };
    if claims.sub.is_empty() {
        return Err("The ID token names no subject.".into());
    }
    Ok(claims)
}

// --- What the apps see -------------------------------------------------------

/// `GET /v1/quickme`: who is signed in and what the account links, no tokens.
pub fn status_json(session: Option<&Session>, access: Option<&Access>) -> Value {
    let pick = |a: Option<&String>, s: Option<&String>| {
        a.filter(|v| !v.is_empty())
            .or(s)
            .cloned()
            .unwrap_or_default()
    };
    let signed_in = session.is_some();
    // A token from an earlier session says nothing about this one.
    let access = access.filter(|_| signed_in);
    json!({
        "signedIn": signed_in,
        "username": pick(access.map(|a| &a.username), session.map(|s| &s.username)),
        "email": pick(access.map(|a| &a.email), session.map(|s| &s.email)),
        "name": pick(access.map(|a| &a.name), session.map(|s| &s.name)),
        "identities": access.map(|a| a.identities.clone()).unwrap_or_default(),
        "expiresAt": access.map_or(0, |a| a.expires_at),
        "error": access.map(|a| a.error.clone()).unwrap_or_default(),
    })
}

/// Whether there is a QuickMe access token to use.
#[derive(Debug, PartialEq)]
pub enum TokenState<'a> {
    /// No session: nobody signed in, or the owner signed out.
    SignedOut,
    /// QuickMe refused the session; the app has to sign in again.
    Refused(&'a str),
    /// The token has expired (or the leader hasn't written one yet).
    Expired,
    Valid(&'a Access),
}

pub fn token_state<'a>(
    session: Option<&Session>,
    access: Option<&'a Access>,
    now: i64,
) -> TokenState<'a> {
    match (session, access) {
        (None, _) => TokenState::SignedOut,
        (Some(_), Some(a)) if !a.error.is_empty() => TokenState::Refused(&a.error),
        (Some(_), Some(a)) if !a.access_token.is_empty() && a.expires_at > now => {
            TokenState::Valid(a)
        }
        (Some(_), _) => TokenState::Expired,
    }
}

// --- Mail accounts -----------------------------------------------------------

/// `mail.accounts` as JSON objects, whichever way it was stored (the bare
/// array, or an older `{"accounts": [...]}`).
pub fn mail_accounts(raw: Option<&str>) -> Vec<Value> {
    let v: Value = raw
        .and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or(Value::Null);
    let list = if v.is_array() { &v } else { &v["accounts"] };
    list.as_array()
        .into_iter()
        .flatten()
        .filter(|a| a.is_object())
        .cloned()
        .collect()
}

pub fn is_quickme_account(account: &Value) -> bool {
    account["auth"].as_str() == Some(AUTH_QUICKME)
}

/// The mail account the leader adds for a linked `gmail` or `microsoft`
/// identity, with id `id`; `None` for other targets and identities without
/// an address. Every field is written out, as shared/'s `MailAccount` has it.
pub fn mail_account_for(identity: &Identity, id: &str) -> Option<Value> {
    let (label, imap, smtp, smtp_port, smtp_tls) = match identity.target.as_str() {
        TARGET_GMAIL => ("Gmail", "imap.gmail.com", "smtp.gmail.com", 465, "implicit"),
        TARGET_MICROSOFT => (
            "Outlook",
            "outlook.office365.com",
            "smtp-mail.outlook.com",
            587,
            "starttls",
        ),
        _ => return None,
    };
    let email = identity.email.trim();
    if !email.contains('@') {
        return None;
    }
    Some(json!({
        "id": id,
        "label": label,
        "email": email,
        "protocol": "imap_smtp",
        "imapHost": imap,
        "imapPort": 993,
        "imapTls": "implicit",
        "smtpHost": smtp,
        "smtpPort": smtp_port,
        "smtpTls": smtp_tls,
        "jmapUrl": "",
        "username": "",
        "password": "",
        "enabled": true,
        "auth": AUTH_QUICKME,
        "quickmeTarget": identity.target,
    }))
}

/// The accounts to add for `identities` that `accounts` doesn't have yet
/// (matched by address, ignoring case), each with an id from `new_id`.
pub fn accounts_to_add(
    accounts: &[Value],
    identities: &[Identity],
    mut new_id: impl FnMut() -> String,
) -> Vec<Value> {
    let mut known: Vec<String> = accounts
        .iter()
        .filter_map(|a| a["email"].as_str())
        .map(|e| e.trim().to_lowercase())
        .collect();
    let mut out = Vec::new();
    for identity in identities {
        let email = identity.email.trim().to_lowercase();
        if known.contains(&email) {
            continue;
        }
        if let Some(account) = mail_account_for(identity, &new_id()) {
            known.push(email);
            out.push(account);
        }
    }
    out
}

/// A random UUID (version 4), like the apps' `MailAccount` ids.
pub fn new_uuid() -> String {
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("system randomness");
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h = hex::encode(b);
    format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    )
}

/// Whether two identity lists name the same accounts (order and case aside).
fn same_identities(a: &[Identity], b: &[Identity]) -> bool {
    let key = |l: &[Identity]| {
        let mut k: Vec<(String, String)> = l
            .iter()
            .map(|i| (i.target.clone(), i.email.to_lowercase()))
            .collect();
        k.sort();
        k
    };
    key(a) == key(b)
}

// --- QuickMe's endpoints -----------------------------------------------------

/// QuickMe at `base` (no trailing slash).
#[derive(Clone)]
pub struct QuickMe {
    http: reqwest::Client,
    base: String,
}

/// A refresh's new tokens.
#[derive(Debug, Deserialize)]
pub struct Tokens {
    pub access_token: String,
    #[serde(default)]
    pub refresh_token: String,
    #[serde(default)]
    pub expires_in: i64,
    #[serde(default)]
    pub id_token: String,
}

#[derive(Debug, PartialEq)]
pub enum RefreshError {
    /// `invalid_grant`: the session is gone; trying again won't help.
    Refused(String),
    /// Anything else (network, QuickMe failing); the next check tries again.
    Failed(String),
}

impl QuickMe {
    pub fn new(base: &str) -> Self {
        Self {
            http: reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(10))
                .timeout(Duration::from_secs(20))
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .expect("QuickMe HTTP client"),
            base: base.trim_end_matches('/').to_string(),
        }
    }

    /// QuickMe at `PRISM_QUICKME_URL`, else [`DEFAULT_URL`].
    pub fn from_env() -> Self {
        let url = std::env::var("PRISM_QUICKME_URL").unwrap_or_default();
        Self::new(if url.trim().is_empty() {
            DEFAULT_URL
        } else {
            url.trim()
        })
    }

    pub fn from_config(cfg: &crate::config::Config) -> Self {
        if cfg.quickme_url.trim().is_empty() {
            Self::from_env()
        } else {
            Self::new(cfg.quickme_url.trim())
        }
    }

    /// Trades `refresh_token` for new tokens (and a rotated refresh token).
    pub async fn refresh(&self, refresh_token: &str) -> Result<Tokens, RefreshError> {
        let resp = self
            .http
            .post(format!("{}/oidc/token", self.base))
            .form(&[
                ("grant_type", "refresh_token"),
                ("refresh_token", refresh_token),
                ("client_id", CLIENT_ID),
            ])
            .send()
            .await
            .map_err(|e| {
                RefreshError::Failed(format!("QuickMe does not answer: {}", e.without_url()))
            })?;
        let status = resp.status();
        let body: Value = resp.json().await.unwrap_or(Value::Null);
        if !status.is_success() {
            // Only the error's code and description: never the body as is.
            let code = body["error"].as_str().unwrap_or_default();
            let description = body["error_description"].as_str().unwrap_or_default();
            let why = format!("QuickMe refused the refresh (HTTP {status}, {code}: {description})");
            return Err(if code == "invalid_grant" {
                RefreshError::Refused(why)
            } else {
                RefreshError::Failed(why)
            });
        }
        let tokens: Tokens = serde_json::from_value(body)
            .map_err(|_| RefreshError::Failed("QuickMe's token answer is not readable".into()))?;
        if tokens.access_token.is_empty() {
            return Err(RefreshError::Failed(
                "QuickMe's token answer has no access token".into(),
            ));
        }
        Ok(tokens)
    }

    /// `/oidc/me` (userinfo) with `access_token`: the profile and, with the
    /// `identities` scope, the linked accounts. `Err(None)` for a 401.
    pub async fn userinfo(&self, access_token: &str) -> Result<Value, Option<String>> {
        let resp = self
            .http
            .get(format!("{}/oidc/me", self.base))
            .bearer_auth(access_token)
            .send()
            .await
            .map_err(|e| Some(format!("QuickMe does not answer: {}", e.without_url())))?;
        match resp.status() {
            s if s.is_success() => resp
                .json()
                .await
                .map_err(|_| Some("QuickMe's userinfo is not JSON".into())),
            reqwest::StatusCode::UNAUTHORIZED => Err(None),
            s => Err(Some(format!("QuickMe's userinfo failed (HTTP {s})"))),
        }
    }

    /// The current access token of the account linked as `target`, from
    /// QuickMe's Secret Vault (the Account API); QuickMe refreshes it itself.
    pub async fn provider_token(&self, access_token: &str, target: &str) -> Result<String, String> {
        if target.is_empty()
            || !target
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        {
            return Err(format!("{target:?} is not a QuickMe connector target"));
        }
        let resp = self
            .http
            .get(format!(
                "{}/api/my-account/identities/{target}/access-token",
                self.base
            ))
            .bearer_auth(access_token)
            .send()
            .await
            .map_err(|e| format!("QuickMe does not answer: {}", e.without_url()))?;
        match resp.status() {
            s if s.is_success() => {
                let body: Value = resp
                    .json()
                    .await
                    .map_err(|_| "QuickMe's token answer is not JSON".to_string())?;
                match body["access_token"].as_str() {
                    Some(t) if !t.is_empty() => Ok(t.to_string()),
                    _ => Err(format!("QuickMe has no {target} token")),
                }
            }
            reqwest::StatusCode::NOT_FOUND => Err(format!(
                "QuickMe has no {target} account linked (or no token stored for it); link it at {}/account/security",
                self.base
            )),
            reqwest::StatusCode::UNAUTHORIZED => {
                Err("QuickMe refused Prism's access token; the session may have ended".into())
            }
            s => Err(format!("QuickMe's {target} token failed (HTTP {s})")),
        }
    }
}

/// The linked accounts in a userinfo answer: `identities` is
/// `{target: {userId, details: {email, name, rawData}}}`. Microsoft's address
/// may be only in `rawData` (`email`, else `preferred_username`).
pub fn identities_from_userinfo(info: &Value) -> Vec<Identity> {
    let mut out: Vec<Identity> = info["identities"]
        .as_object()
        .into_iter()
        .flatten()
        .map(|(target, identity)| {
            let details = &identity["details"];
            let raw = &details["rawData"];
            let first = |candidates: &[&Value]| {
                candidates
                    .iter()
                    .filter_map(|v| v.as_str())
                    .map(str::trim)
                    .find(|s| !s.is_empty())
                    .unwrap_or_default()
                    .to_string()
            };
            let email = first(&[&details["email"], &raw["email"], &raw["userinfo"]["email"]]);
            let email = if email.is_empty() {
                Some(first(&[&raw["preferred_username"], &raw["upn"]]))
                    .filter(|u| u.contains('@'))
                    .unwrap_or_default()
            } else {
                email
            };
            Identity {
                target: target.clone(),
                email,
                name: first(&[&details["name"], &raw["name"]]),
            }
        })
        .collect();
    out.sort();
    out
}

// --- The leader's job --------------------------------------------------------

/// What the leader remembers between checks while it leads.
#[derive(Debug, Default)]
pub struct Memory {
    /// The session's refresh token after this leader's last refresh (or the
    /// one QuickMe refused): another one means a new sign-in.
    pub refresh_token: Option<String>,
    /// The access token the linked accounts were last read with.
    pub identities_token: Option<String>,
}

#[derive(Debug, PartialEq, Eq)]
pub enum Step {
    Nothing,
    Refresh,
    /// The token is fresh, but the linked accounts weren't read with it.
    Identities,
}

/// What the leader does about the session this check.
pub fn next_step(session: &Session, access: Option<&Access>, memory: &Memory, now: i64) -> Step {
    if session.refresh_token.is_empty() {
        return Step::Nothing;
    }
    if memory.refresh_token.as_deref() != Some(session.refresh_token.as_str()) {
        // A new sign-in, or a leader that hasn't refreshed this one yet. An
        // error from the session it replaced doesn't hold it back; one
        // QuickMe gave for this very token (`memory` names it) does. A fresh
        // access token is taken over as it is: refreshing at once would
        // spend the refresh token on every change of leader, and with a
        // replica that hasn't synced the last rotation, a spent one. Only
        // one of this sign-in, though: the session and its first access
        // token are written one after the other and may sync apart.
        return match access {
            Some(a) if !a.error.is_empty() && memory.refresh_token.is_none() => Step::Nothing,
            Some(a)
                if a.error.is_empty()
                    && a.subject == session.subject
                    && a.updated_at >= session.signed_in_at
                    && !a.access_token.is_empty()
                    && a.expires_at - now >= REFRESH_BEFORE_SECS =>
            {
                Step::Identities
            }
            _ => Step::Refresh,
        };
    }
    match access {
        // Refused: waits for the app to sign in again (a new token).
        Some(a) if !a.error.is_empty() => Step::Nothing,
        Some(a) if !a.access_token.is_empty() && a.expires_at - now >= REFRESH_BEFORE_SECS => {
            if memory.identities_token.as_deref() == Some(a.access_token.as_str()) {
                Step::Nothing
            } else {
                Step::Identities
            }
        }
        _ => Step::Refresh,
    }
}

/// Runs independently of leadership. On shutdown a rotation already in
/// progress finishes storing its token before the replica closes.
pub(crate) async fn run(
    client: Arc<PrismClient>,
    quickme: QuickMe,
    now: Clock,
    mut eligible: tokio::sync::watch::Receiver<crate::health::Eligibility>,
    mut stop: tokio::sync::watch::Receiver<bool>,
) {
    use crate::health::Eligibility;
    tokio::select! {
        biased;
        _ = stop.wait_for(|s| *s) => return,
        result = eligible.wait_for(|ready| *ready == Eligibility::Ready) => {
            if result.is_err() { return; }
        }
    }
    let mut memory = Memory::default();
    let mut ticker = tokio::time::interval(CHECK_EVERY);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            biased;
            _ = stop.wait_for(|s| *s) => return,
            _ = ticker.tick() => {}
        }
        if *eligible.borrow() == crate::health::Eligibility::Ready
            && let Err(err) = check(&client, &quickme, &mut memory, now()).await
        {
            eprintln!("prism-worker: QuickMe session: {err}");
        }
    }
}

/// One check of the session: refreshes it when due, reads the linked
/// accounts, and adds mail accounts for new Gmail and Microsoft ones.
pub async fn check(
    client: &Arc<PrismClient>,
    quickme: &QuickMe,
    memory: &mut Memory,
    now: i64,
) -> Result<(), String> {
    let Some(session) = read_session(client).await? else {
        *memory = Memory::default();
        return Ok(());
    };
    let access = read_access(client).await?;
    match next_step(&session, access.as_ref(), memory, now) {
        Step::Nothing => Ok(()),
        Step::Refresh => refresh(client, quickme, memory, session, access, now).await,
        Step::Identities => {
            let access = access.expect("Identities needs a token");
            memory.refresh_token = Some(session.refresh_token.clone());
            match quickme.userinfo(&access.access_token).await {
                Ok(info) => {
                    let token = access.access_token.clone();
                    publish(client, &access, with_userinfo(access.clone(), &info), now).await?;
                    memory.identities_token = Some(token);
                    Ok(())
                }
                // The token stopped working: refresh now.
                Err(None) => refresh(client, quickme, memory, session, Some(access), now).await,
                Err(Some(why)) => Err(why),
            }
        }
    }
}

/// How a refresh ended, once the rotated refresh token is safe.
enum Rotation {
    Refused(String),
    /// The owner signed out or in again meanwhile: the new token is dropped.
    Dropped,
    Stored(Box<(Tokens, Session)>),
}

async fn refresh(
    client: &Arc<PrismClient>,
    quickme: &QuickMe,
    memory: &mut Memory,
    session: Session,
    access: Option<Access>,
    now: i64,
) -> Result<(), String> {
    let before = access.clone().unwrap_or_default();
    // Refreshing spends the refresh token, so this runs on its own until the
    // rotated one is stored: losing the lead mid-way drops `lead()`, and
    // with it a token no one else has.
    let rotation = {
        let (client, quickme, session) = (client.clone(), quickme.clone(), session.clone());
        tokio::spawn(async move { rotate(&client, &quickme, session, now).await })
            .await
            .map_err(|e| format!("the QuickMe refresh stopped: {e}"))??
    };
    let (tokens, rotated) = match rotation {
        Rotation::Stored(stored) => *stored,
        Rotation::Dropped => {
            *memory = Memory::default();
            return Ok(());
        }
        Rotation::Refused(why) => {
            memory.refresh_token = Some(session.refresh_token.clone());
            // Still this session? A new sign-in may have come meanwhile.
            if read_session(client).await?.map(|s| s.refresh_token) != Some(session.refresh_token) {
                return Ok(());
            }
            let refused = Access {
                access_token: String::new(),
                expires_at: 0,
                error: REFUSED.into(),
                updated_at: now,
                ..before
            };
            write_access(client, &refused, now).await?;
            return Err(why);
        }
    };
    memory.refresh_token = Some(rotated.refresh_token.clone());

    let mut fresh = Access {
        access_token: tokens.access_token.clone(),
        expires_at: now + tokens.expires_in.max(0),
        subject: rotated.subject.clone(),
        username: rotated.username.clone(),
        email: rotated.email.clone(),
        name: rotated.name.clone(),
        identities: before.identities.clone(),
        updated_at: now,
        error: String::new(),
    };
    let userinfo = quickme.userinfo(&tokens.access_token).await;
    if let Ok(info) = &userinfo {
        fresh = with_userinfo(fresh, info);
        memory.identities_token = Some(tokens.access_token.clone());
    }
    publish(client, &before, fresh, now).await?;
    eprintln!("prism-worker: refreshed QuickMe session");
    match userinfo {
        Ok(_) => Ok(()),
        Err(why) => Err(format!(
            "refreshed, but reading the linked accounts failed: {}",
            why.unwrap_or_else(|| "QuickMe refused the new token".into())
        )),
    }
}

/// Refreshes the session and stores the rotated refresh token before
/// anything else can fail, unless the owner signed out or signed in again
/// meanwhile (then the new one is dropped).
async fn rotate(
    client: &PrismClient,
    quickme: &QuickMe,
    session: Session,
    now: i64,
) -> Result<Rotation, String> {
    let tokens = match quickme.refresh(&session.refresh_token).await {
        Ok(tokens) => tokens,
        Err(RefreshError::Refused(why)) => return Ok(Rotation::Refused(why)),
        Err(RefreshError::Failed(why)) => return Err(why),
    };
    match read_session(client).await? {
        Some(s) if s.refresh_token == session.refresh_token => {}
        _ => return Ok(Rotation::Dropped),
    }
    let claims = id_token_claims(&tokens.id_token).ok();
    let rotated = Session {
        refresh_token: if tokens.refresh_token.is_empty() {
            session.refresh_token.clone()
        } else {
            tokens.refresh_token.clone()
        },
        username: newer(claims.as_ref().map(|c| &c.username), &session.username),
        email: newer(claims.as_ref().map(|c| &c.email), &session.email),
        name: newer(claims.as_ref().map(|c| &c.name), &session.name),
        ..session
    };
    let value = serde_json::to_string(&rotated).map_err(|e| e.to_string())?;
    let mut attempt = 0;
    loop {
        match client.set_setting(SESSION_SETTING, &value, now).await {
            Ok(()) => break,
            Err(err) if attempt < 5 => {
                attempt += 1;
                eprintln!(
                    "prism-worker: QuickMe: storing the rotated session failed; retrying: {err}"
                );
                tokio::time::sleep(Duration::from_millis(200 * attempt)).await;
            }
            Err(err) => return Err(format!("storing the rotated session failed: {err}")),
        }
    }
    Ok(Rotation::Stored(Box::new((tokens, rotated))))
}

/// A claim from a newer token, unless it has none.
fn newer(claim: Option<&String>, old: &str) -> String {
    match claim {
        Some(c) if !c.is_empty() => c.clone(),
        _ => old.to_string(),
    }
}

/// `access` with the profile and linked accounts from a userinfo answer.
fn with_userinfo(access: Access, info: &Value) -> Access {
    let text = |key: &str, old: String| match info[key].as_str() {
        Some(v) if !v.is_empty() => v.to_string(),
        _ => old,
    };
    Access {
        subject: text("sub", access.subject.clone()),
        username: text("username", access.username.clone()),
        email: text("email", access.email.clone()),
        name: text("name", access.name.clone()),
        identities: identities_from_userinfo(info),
        ..access
    }
}

/// Writes `fresh` and, when the linked accounts changed since `before`,
/// adds mail accounts for the new Gmail and Microsoft ones.
async fn publish(
    client: &PrismClient,
    before: &Access,
    fresh: Access,
    now: i64,
) -> Result<(), String> {
    write_access(client, &fresh, now).await?;
    if same_identities(&before.identities, &fresh.identities) && before.updated_at != 0 {
        return Ok(());
    }
    add_mail_accounts(client, &fresh.identities, now).await
}

async fn write_access(client: &PrismClient, access: &Access, now: i64) -> Result<(), String> {
    let value = serde_json::to_string(access).map_err(|e| e.to_string())?;
    client
        .set_setting(ACCESS_SETTING, &value, now)
        .await
        .map_err(|e| format!("writing {ACCESS_SETTING} failed: {e}"))
}

/// Adds a mail account for each linked Gmail and Microsoft account that
/// `mail.accounts` doesn't have. It never removes one.
pub async fn add_mail_accounts(
    client: &PrismClient,
    identities: &[Identity],
    now: i64,
) -> Result<(), String> {
    let raw = client
        .get_setting(MAIL_SETTING)
        .await
        .map_err(|e| e.to_string())?;
    let mut accounts = mail_accounts(raw.as_deref());
    let added = accounts_to_add(&accounts, identities, new_uuid);
    if added.is_empty() {
        return Ok(());
    }
    for a in &added {
        eprintln!(
            "prism-worker: QuickMe: adding the {} mail account",
            a["quickmeTarget"].as_str().unwrap_or_default()
        );
    }
    accounts.extend(added);
    let value = Value::Array(accounts).to_string();
    client
        .set_setting(MAIL_SETTING, &value, now)
        .await
        .map_err(|e| format!("adding mail accounts failed: {e}"))
}

// --- Tokens for the mail accounts --------------------------------------------

/// How `mail.search` gets the tokens of accounts that sign in with QuickMe:
/// the leader's QuickMe access token, read once per run.
#[derive(Clone)]
pub struct MailTokens {
    quickme: QuickMe,
    access: Result<String, String>,
}

impl MailTokens {
    pub fn new(
        quickme: QuickMe,
        session: Option<&Session>,
        access: Option<&Access>,
        now: i64,
    ) -> Self {
        let access = match token_state(session, access, now) {
            TokenState::Valid(a) => Ok(a.access_token.clone()),
            TokenState::SignedOut => Err("Prism isn't signed in to QuickMe".to_string()),
            TokenState::Refused(why) => Err(why.to_string()),
            TokenState::Expired => Err(
                "Prism's QuickMe token has expired; the configured Prism node refreshes it"
                    .to_string(),
            ),
        };
        Self { quickme, access }
    }

    /// For accounts without QuickMe.
    pub fn none() -> Self {
        Self {
            quickme: QuickMe::new(DEFAULT_URL),
            access: Err("Prism isn't signed in to QuickMe".into()),
        }
    }

    /// Reads the session from `client`.
    pub async fn load(client: &PrismClient, cfg: &crate::config::Config, now: i64) -> Self {
        let session = read_session(client).await.ok().flatten();
        let access = read_access(client).await.ok().flatten();
        Self::new(
            QuickMe::from_config(cfg),
            session.as_ref(),
            access.as_ref(),
            now,
        )
    }

    /// The current token of the account linked as `target`.
    pub async fn provider_token(&self, target: &str) -> Result<String, String> {
        let access = self.access.as_ref().map_err(Clone::clone)?;
        self.quickme.provider_token(access, target).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testutil::serve;
    use axum::{
        Form, Json, Router,
        extract::State,
        http::{HeaderMap, StatusCode},
        response::{IntoResponse, Response},
        routing::{get, post},
    };
    use std::collections::HashMap;
    use std::sync::{Arc, Mutex};

    fn jwt(payload: Value) -> String {
        let enc = |v: &Value| data_encoding::BASE64URL_NOPAD.encode(v.to_string().as_bytes());
        format!("{}.{}.sig", enc(&json!({"alg": "ES384"})), enc(&payload))
    }

    #[test]
    fn id_tokens_give_their_claims() {
        let token = jwt(json!({
            "sub": "u1", "username": "david", "email": "d@quickme.at",
            "name": "David", "aud": "quickmeprism", "picture": null,
        }));
        assert_eq!(
            id_token_claims(&token).unwrap(),
            Claims {
                sub: "u1".into(),
                username: "david".into(),
                email: "d@quickme.at".into(),
                name: "David".into(),
            }
        );
        // Null claims are absent ones; padding is tolerated.
        let padded = jwt(json!({"sub": "u2", "email": null})).replace(".sig", "==.sig");
        let c = id_token_claims(&padded).unwrap();
        assert_eq!((c.sub.as_str(), c.email.as_str()), ("u2", ""));
        assert!(id_token_claims("nope").is_err());
        assert!(id_token_claims("a.!!!.c").is_err());
        assert!(id_token_claims(&jwt(json!({"email": "x"}))).is_err());
    }

    #[test]
    fn uuids_look_like_the_apps() {
        let id = new_uuid();
        assert_eq!(id.len(), 36);
        assert_eq!(id.as_bytes()[14], b'4');
        assert_ne!(id, new_uuid());
    }

    fn identity(target: &str, email: &str) -> Identity {
        Identity {
            target: target.into(),
            email: email.into(),
            name: String::new(),
        }
    }

    #[test]
    fn linked_accounts_become_mail_accounts_once() {
        let existing = vec![json!({"id": "a", "email": "Me@Gmail.com", "auth": "password"})];
        let identities = [
            identity("gmail", "me@gmail.com"),
            identity("microsoft", "d@outlook.com"),
            identity("github", "d@github.example"),
            identity("microsoft", ""),
        ];
        let mut n = 0;
        let added = accounts_to_add(&existing, &identities, || {
            n += 1;
            format!("id-{n}")
        });
        // Gmail is there already (other case), GitHub has no mail, and an
        // identity without an address can't be one.
        assert_eq!(
            added,
            vec![json!({
                "id": "id-1",
                "label": "Outlook",
                "email": "d@outlook.com",
                "protocol": "imap_smtp",
                "imapHost": "outlook.office365.com",
                "imapPort": 993,
                "imapTls": "implicit",
                "smtpHost": "smtp-mail.outlook.com",
                "smtpPort": 587,
                "smtpTls": "starttls",
                "jmapUrl": "",
                "username": "",
                "password": "",
                "enabled": true,
                "auth": "quickme",
                "quickmeTarget": "microsoft",
            })]
        );
        let gmail = mail_account_for(&identity("gmail", "x@gmail.com"), "g").unwrap();
        assert_eq!(
            (
                &gmail["label"],
                &gmail["imapHost"],
                &gmail["smtpHost"],
                &gmail["smtpPort"],
                &gmail["smtpTls"]
            ),
            (
                &json!("Gmail"),
                &json!("imap.gmail.com"),
                &json!("smtp.gmail.com"),
                &json!(465),
                &json!("implicit")
            )
        );
        // The same address twice is one account.
        let twice = accounts_to_add(
            &[],
            &[
                identity("gmail", "x@gmail.com"),
                identity("microsoft", "X@gmail.com"),
            ],
            new_uuid,
        );
        assert_eq!(twice.len(), 1);
    }

    #[test]
    fn mail_accounts_read_either_way_they_were_stored() {
        assert_eq!(mail_accounts(Some(r#"[{"id":"1"},3]"#)).len(), 1);
        assert_eq!(mail_accounts(Some(r#"{"accounts":[{"id":"1"}]}"#)).len(), 1);
        assert!(mail_accounts(None).is_empty());
        assert!(mail_accounts(Some("x")).is_empty());
    }

    #[test]
    fn userinfo_names_the_linked_accounts() {
        let info = json!({
            "sub": "u1",
            "identities": {
                "gmail": {"userId": "1", "details": {"email": "me@gmail.com", "name": "Me"}},
                "microsoft": {"userId": "2", "details": {"rawData": {"preferred_username": "d@outlook.com", "name": "D"}}},
                "github": {"userId": "3", "details": {"rawData": {"login": "d"}}},
                "google": {"userId": "4", "details": {"rawData": {"email": "g@gmail.com"}}},
            },
        });
        assert_eq!(
            identities_from_userinfo(&info),
            vec![
                identity("github", ""),
                Identity {
                    target: "gmail".into(),
                    email: "me@gmail.com".into(),
                    name: "Me".into()
                },
                identity("google", "g@gmail.com"),
                Identity {
                    target: "microsoft".into(),
                    email: "d@outlook.com".into(),
                    name: "D".into()
                },
            ]
        );
        assert!(identities_from_userinfo(&json!({"sub": "u"})).is_empty());
    }

    fn session(token: &str) -> Session {
        Session {
            refresh_token: token.into(),
            subject: "u1".into(),
            ..Default::default()
        }
    }

    fn access(token: &str, expires_at: i64) -> Access {
        Access {
            access_token: token.into(),
            expires_at,
            subject: "u1".into(),
            updated_at: 1,
            ..Default::default()
        }
    }

    #[test]
    fn the_leader_refreshes_when_due_and_only_then() {
        let now = 1_000_000;
        let s = session("r1");
        let seen = Memory {
            refresh_token: Some("r1".into()),
            identities_token: Some("a1".into()),
        };
        // Fresh, identities read: nothing.
        assert_eq!(
            next_step(&s, Some(&access("a1", now + 3600)), &seen, now),
            Step::Nothing
        );
        // Under 20 minutes left, expired, missing or empty: refresh.
        assert_eq!(
            next_step(&s, Some(&access("a1", now + 1199)), &seen, now),
            Step::Refresh
        );
        assert_eq!(
            next_step(&s, Some(&access("a1", now - 5)), &seen, now),
            Step::Refresh
        );
        assert_eq!(next_step(&s, None, &seen, now), Step::Refresh);
        assert_eq!(
            next_step(&s, Some(&access("", now + 3600)), &seen, now),
            Step::Refresh
        );
        // A token the identities weren't read with (the app's first one).
        assert_eq!(
            next_step(&s, Some(&access("a0", now + 3600)), &seen, now),
            Step::Identities
        );
        // A new sign-in, or a leader that just took over: a fresh token is
        // taken over (the refresh token isn't spent), one that is due isn't.
        assert_eq!(
            next_step(&session("r2"), Some(&access("a1", now + 3600)), &seen, now),
            Step::Identities
        );
        assert_eq!(
            next_step(&s, Some(&access("a1", now + 3600)), &Memory::default(), now),
            Step::Identities
        );
        assert_eq!(
            next_step(&s, Some(&access("a1", now + 1199)), &Memory::default(), now),
            Step::Refresh
        );
        assert_eq!(next_step(&s, None, &Memory::default(), now), Step::Refresh);
        // ... and only a token of this sign-in: not another account's, not
        // one older than the sign-in (the settings may sync apart).
        let other = Access {
            subject: "u2".into(),
            ..access("a1", now + 3600)
        };
        assert_eq!(
            next_step(&s, Some(&other), &Memory::default(), now),
            Step::Refresh
        );
        let later = Session {
            signed_in_at: 2,
            ..session("r2")
        };
        assert_eq!(
            next_step(&later, Some(&access("a1", now + 3600)), &seen, now),
            Step::Refresh
        );
        // Refused: waits for a new sign-in instead of asking again.
        let refused = Access {
            error: REFUSED.into(),
            ..access("", 0)
        };
        assert_eq!(next_step(&s, Some(&refused), &seen, now), Step::Nothing);
        assert_eq!(
            next_step(&s, Some(&refused), &Memory::default(), now),
            Step::Nothing
        );
        // A sign-in after the refusal replaces the session's token.
        assert_eq!(
            next_step(&session("r2"), Some(&refused), &seen, now),
            Step::Refresh
        );
        assert_eq!(next_step(&session(""), None, &seen, now), Step::Nothing);
    }

    #[test]
    fn the_apps_see_the_session_without_tokens() {
        let s = Session {
            username: "david".into(),
            email: "d@quickme.at".into(),
            ..session("secret-refresh")
        };
        let a = Access {
            name: "David".into(),
            identities: vec![identity("gmail", "me@gmail.com")],
            ..access("secret-access", 99)
        };
        let v = status_json(Some(&s), Some(&a));
        assert_eq!(
            v,
            json!({
                "signedIn": true, "username": "david", "email": "d@quickme.at",
                "name": "David", "identities": [{"target": "gmail", "email": "me@gmail.com", "name": ""}],
                "expiresAt": 99, "error": "",
            })
        );
        assert!(!v.to_string().contains("secret"));
        assert_eq!(status_json(None, Some(&a))["signedIn"], false);
        assert_eq!(status_json(None, Some(&a))["identities"], json!([]));
        assert_eq!(token_state(None, Some(&a), 0), TokenState::SignedOut);
        assert_eq!(token_state(Some(&s), Some(&a), 0), TokenState::Valid(&a));
        assert_eq!(token_state(Some(&s), Some(&a), 99), TokenState::Expired);
        assert_eq!(token_state(Some(&s), None, 0), TokenState::Expired);
    }

    /// QuickMe's token endpoint, userinfo and Account API.
    #[derive(Clone, Default)]
    struct Fake {
        /// The refresh token it takes; each use rotates it.
        refresh: Arc<Mutex<String>>,
        refreshes: Arc<Mutex<usize>>,
        identities: Arc<Mutex<Value>>,
    }

    async fn token(State(f): State<Fake>, Form(form): Form<HashMap<String, String>>) -> Response {
        assert_eq!(form["grant_type"], "refresh_token");
        assert_eq!(form["client_id"], "quickmeprism");
        let mut current = f.refresh.lock().unwrap();
        if form["refresh_token"] != *current {
            return (
                StatusCode::BAD_REQUEST,
                Json(json!({"error": "invalid_grant", "error_description": "grant request is invalid"})),
            )
                .into_response();
        }
        let mut n = f.refreshes.lock().unwrap();
        *n += 1;
        *current = format!("r{}", *n + 1);
        Json(json!({
            "access_token": format!("a{}", *n + 1),
            "refresh_token": *current,
            "expires_in": 3600,
            "id_token": jwt(json!({"sub": "u1", "username": "david", "email": "d@quickme.at", "name": "David"})),
            "token_type": "Bearer",
        }))
        .into_response()
    }

    async fn me(State(f): State<Fake>, headers: HeaderMap) -> Response {
        let auth = headers["authorization"].to_str().unwrap();
        if !auth.starts_with("Bearer a") {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        Json(json!({"sub": "u1", "name": "David", "identities": f.identities.lock().unwrap().clone()}))
            .into_response()
    }

    async fn vault(
        headers: HeaderMap,
        axum::extract::Path(target): axum::extract::Path<String>,
    ) -> Response {
        if headers["authorization"] != "Bearer a2" {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        match target.as_str() {
            "gmail" => {
                Json(json!({"access_token": "ya29.gmail", "expires_in": 3599})).into_response()
            }
            _ => (
                StatusCode::NOT_FOUND,
                Json(json!({"code": "entity.not_found"})),
            )
                .into_response(),
        }
    }

    async fn fake() -> (Fake, QuickMe) {
        let f = Fake::default();
        *f.refresh.lock().unwrap() = "r1".into();
        *f.identities.lock().unwrap() = json!({
            "gmail": {"userId": "1", "details": {"email": "me@gmail.com"}},
        });
        let url = serve(
            Router::new()
                .route("/oidc/token", post(token))
                .route("/oidc/me", get(me))
                .route(
                    "/api/my-account/identities/{target}/access-token",
                    get(vault),
                )
                .with_state(f.clone()),
        )
        .await;
        (f, QuickMe::new(&url))
    }

    async fn setting<T: for<'de> Deserialize<'de>>(client: &PrismClient, key: &str) -> Option<T> {
        parse_setting(client.get_setting(key).await.unwrap())
    }

    #[tokio::test]
    async fn the_leader_keeps_the_session_and_adds_its_mail_accounts() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let (fake, quickme) = fake().await;
        let now = 1_800_000_000;
        // What PUT /v1/quickme/session stored, and a mail account of the owner's.
        let handed_over = Session {
            username: "david".into(),
            ..session("r1")
        };
        client
            .set_setting(
                SESSION_SETTING,
                &serde_json::to_string(&handed_over).unwrap(),
                now,
            )
            .await
            .unwrap();
        let first = Access {
            updated_at: now,
            ..access("a1", now + 3600)
        };
        client
            .set_setting(ACCESS_SETTING, &serde_json::to_string(&first).unwrap(), now)
            .await
            .unwrap();
        client
            .set_setting(
                MAIL_SETTING,
                r#"[{"id":"w","email":"me@world4you.at"}]"#,
                now,
            )
            .await
            .unwrap();

        // A leader new to the session takes the app's fresh token over: it
        // reads the linked accounts and adds their mail accounts, but
        // doesn't spend the refresh token.
        let mut memory = Memory::default();
        check(&client, &quickme, &mut memory, now).await.unwrap();
        assert_eq!(*fake.refreshes.lock().unwrap(), 0);
        let s: Session = setting(&client, SESSION_SETTING).await.unwrap();
        assert_eq!(s.refresh_token, "r1");
        let mail = mail_accounts(client.get_setting(MAIL_SETTING).await.unwrap().as_deref());
        assert_eq!(mail.len(), 2);
        // Due: it refreshes.
        check(&client, &quickme, &mut memory, now + 2500)
            .await
            .unwrap();
        assert_eq!(*fake.refreshes.lock().unwrap(), 1);
        let now = now + 2500;
        let s: Session = setting(&client, SESSION_SETTING).await.unwrap();
        assert_eq!(
            (s.refresh_token.as_str(), s.email.as_str()),
            ("r2", "d@quickme.at")
        );
        let a: Access = setting(&client, ACCESS_SETTING).await.unwrap();
        assert_eq!((a.access_token.as_str(), a.expires_at), ("a2", now + 3600));
        assert_eq!(a.identities, vec![identity("gmail", "me@gmail.com")]);
        let mail = mail_accounts(client.get_setting(MAIL_SETTING).await.unwrap().as_deref());
        assert_eq!(mail.len(), 2);
        assert_eq!(
            (
                &mail[0]["id"],
                &mail[1]["email"],
                &mail[1]["auth"],
                &mail[1]["quickmeTarget"]
            ),
            (
                &json!("w"),
                &json!("me@gmail.com"),
                &json!("quickme"),
                &json!("gmail")
            )
        );

        // Fresh: nothing to do, nothing sent.
        check(&client, &quickme, &mut memory, now + 60)
            .await
            .unwrap();
        assert_eq!(*fake.refreshes.lock().unwrap(), 1);
        // The owner removes the Gmail account; with the same identities it
        // isn't added again, also not on a refresh.
        client
            .set_setting(
                MAIL_SETTING,
                r#"[{"id":"w","email":"me@world4you.at"}]"#,
                now,
            )
            .await
            .unwrap();
        check(&client, &quickme, &mut memory, now + 2500)
            .await
            .unwrap();
        assert_eq!(*fake.refreshes.lock().unwrap(), 2);
        assert_eq!(
            mail_accounts(client.get_setting(MAIL_SETTING).await.unwrap().as_deref()).len(),
            1
        );
        // A newly linked account is added.
        *fake.identities.lock().unwrap() = json!({
            "gmail": {"userId": "1", "details": {"email": "me@gmail.com"}},
            "microsoft": {"userId": "2", "details": {"rawData": {"email": "d@outlook.com"}}},
        });
        check(&client, &quickme, &mut memory, now + 5000)
            .await
            .unwrap();
        let mail = mail_accounts(client.get_setting(MAIL_SETTING).await.unwrap().as_deref());
        assert_eq!(
            mail.iter()
                .map(|m| m["email"].as_str().unwrap())
                .collect::<Vec<_>>(),
            ["me@world4you.at", "me@gmail.com", "d@outlook.com"]
        );

        // QuickMe ends the session: the error is published, the token gone,
        // and the leader doesn't ask again.
        *fake.refresh.lock().unwrap() = "revoked".into();
        let err = check(&client, &quickme, &mut memory, now + 9000)
            .await
            .unwrap_err();
        assert!(err.contains("invalid_grant"), "{err}");
        assert!(!err.contains("r4"), "{err}");
        let a: Access = setting(&client, ACCESS_SETTING).await.unwrap();
        assert_eq!((a.access_token.as_str(), a.error.as_str()), ("", REFUSED));
        let refreshes = *fake.refreshes.lock().unwrap();
        check(&client, &quickme, &mut memory, now + 9060)
            .await
            .unwrap();
        check(&client, &quickme, &mut Memory::default(), now + 9120)
            .await
            .unwrap();
        assert_eq!(*fake.refreshes.lock().unwrap(), refreshes);

        // Signed out: nothing to do.
        client.delete_setting(SESSION_SETTING).await.unwrap();
        check(&client, &quickme, &mut memory, now + 9180)
            .await
            .unwrap();
        assert!(memory.refresh_token.is_none());
    }

    #[tokio::test]
    async fn mail_gets_the_linked_accounts_tokens() {
        let (_fake, quickme) = fake().await;
        let now = 1_800_000_000;
        let s = session("r1");
        let tokens = MailTokens::new(
            quickme.clone(),
            Some(&s),
            Some(&access("a2", now + 60)),
            now,
        );
        assert_eq!(tokens.provider_token("gmail").await.unwrap(), "ya29.gmail");
        let missing = tokens.provider_token("microsoft").await.unwrap_err();
        assert!(missing.contains("no microsoft account linked"), "{missing}");
        let expired = MailTokens::new(quickme.clone(), Some(&s), Some(&access("a2", now)), now);
        assert!(
            expired
                .provider_token("gmail")
                .await
                .unwrap_err()
                .contains("expired")
        );
        let out = MailTokens::new(quickme, None, None, now);
        assert!(
            out.provider_token("gmail")
                .await
                .unwrap_err()
                .contains("isn't signed in")
        );
        assert!(
            MailTokens::none()
                .provider_token("../x")
                .await
                .unwrap_err()
                .contains("isn't signed in")
        );
    }
}
