//! The Prism client a machine reports with (Go's `client.go`): its settings,
//! and requests with Go's retries and error texts.

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::io::Read;
use std::time::Duration;

/// Where fleet installs the client settings.
pub const DEFAULT_CLIENT_CONFIG: &str = "/etc/prism/client.json";
const LOCAL_HOST_API: &str = "http://127.0.0.1:7412";

/// Reads a variable; tests pass their own.
pub type Env<'a> = &'a dyn Fn(&str) -> Option<String>;

pub fn process_env(name: &str) -> Option<String> {
    std::env::var(name).ok()
}

/// Go's text for an OS error: "no such file or directory", not
/// "No such file or directory (os error 2)".
pub fn errno_text(err: &std::io::Error) -> String {
    let Some(code) = err.raw_os_error() else {
        return err.to_string();
    };
    // SAFETY: strerror returns a valid C string for any errno.
    let text = unsafe { std::ffi::CStr::from_ptr(libc::strerror(code)) }
        .to_string_lossy()
        .into_owned();
    let mut chars = text.chars();
    match chars.next() {
        Some(first) => first.to_lowercase().chain(chars).collect(),
        None => text,
    }
}

/// Go's `*PathError` text for reading a file: `open <path>: <errno>`.
pub fn path_error(path: &str, err: &std::io::Error) -> String {
    let op = if err.raw_os_error() == Some(libc::EISDIR) {
        "read"
    } else {
        "open"
    };
    format!("{op} {path}: {}", errno_text(err))
}

/// Reads a whole file as Go's `os.ReadFile` does, with its error text.
pub fn read_file(path: &str) -> Result<Vec<u8>, String> {
    std::fs::read(path).map_err(|err| path_error(path, &err))
}

#[derive(Debug, Default, Deserialize)]
struct ClientConfig {
    #[serde(default)]
    url: String,
    #[serde(default)]
    urls: Vec<String>,
    #[serde(default)]
    token_file: String,
}

/// The client settings file: PRISM_CLIENT_CONFIG, or /etc/prism/client.json,
/// which may be missing. Returns the path and what it holds.
fn client_config(env: Env) -> Result<(String, ClientConfig), String> {
    let explicit = env("PRISM_CLIENT_CONFIG").filter(|p| !p.is_empty());
    let path = explicit
        .clone()
        .unwrap_or_else(|| DEFAULT_CLIENT_CONFIG.into());
    match std::fs::read(&path) {
        Ok(raw) => {
            let cfg = serde_json::from_slice(&raw).map_err(|err| format!("{path}: {err}"))?;
            Ok((path, cfg))
        }
        Err(err) if explicit.is_some() => Err(path_error(&path, &err)),
        Err(_) => Ok((path, ClientConfig::default())),
    }
}

impl ClientConfig {
    fn loopback_url(&self) -> &str {
        self.urls
            .iter()
            .find(|url| reqwest::Url::parse(url).is_ok_and(|url| is_loopback_url(&url)))
            .map_or(LOCAL_HOST_API, String::as_str)
    }
}

/// Reports check results of this machine to Prism's event API.
#[derive(Clone)]
pub struct Client {
    urls: Vec<String>,
    pub token: String,
    pub timeout: Duration,
    /// Waits between attempts: a laptop that just woke up may need a moment
    /// before its network is back.
    pub retry: Vec<Duration>,
    /// Answer a refusal with its `error` text alone (the admin API's
    /// refusals are meant for the owner as they are).
    pub plain_refusals: bool,
}

/// Whether a failed request may have reached a server.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Delivery {
    /// Failed before any byte was sent (pre-send connect failure) or rejected
    /// before writing (429): safe to retry a non-idempotent POST.
    NotSent,
    /// Rejected by the server with a 4xx refusal (other than 429).
    Refused,
    /// Bytes may have been delivered (5xx, timeout after send, broken
    /// connection, or unreadable 2xx body): do not resend a POST.
    Uncertain,
}

/// A failed HTTP request together with whether it may have been delivered.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct RequestError {
    pub message: String,
    pub delivery: Delivery,
}

impl RequestError {
    fn new(delivery: Delivery, message: impl Into<String>) -> Self {
        Self {
            message: message.into(),
            delivery,
        }
    }
}

/// One check result (Go's `EventReport`).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct EventReport {
    pub check: String,
    pub status: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub summary: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub output: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub command: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub exit_code: Option<i32>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub severity: String,
}

impl Client {
    pub fn new(url: &str, token: &str) -> Self {
        Self::with_urls(vec![url.to_string()], token.to_string())
    }

    fn with_urls(urls: Vec<String>, token: String) -> Self {
        Self {
            urls: urls
                .into_iter()
                .map(|u| u.trim_end_matches('/').to_string())
                .collect(),
            token,
            timeout: Duration::from_secs(20),
            retry: vec![Duration::from_secs(2), Duration::from_secs(10)],
            plain_refusals: false,
        }
    }

    pub fn from_env(env: Env) -> Result<Self, String> {
        Self::configured(env, false)
    }

    pub fn publish_from_env(env: Env) -> Result<Self, String> {
        Self::configured(env, true)
    }

    fn configured(env: Env, publish: bool) -> Result<Self, String> {
        let (path, cfg) = client_config(env)?;
        let var = |name: &str| env(name).filter(|v| !v.is_empty());
        let urls = if let Some(url) = var("PRISM_URL") {
            vec![url]
        } else if publish {
            let mut urls = vec![cfg.loopback_url().to_string()];
            // Keep publishing through the workers on machines with the
            // legacy config until their own API is available.
            if cfg.urls.is_empty() && !cfg.url.is_empty() && cfg.url != urls[0] {
                urls.push(cfg.url);
            }
            urls
        } else if cfg.urls.is_empty() {
            vec![cfg.url]
        } else {
            cfg.urls
        };
        let mut token = var("PRISM_TOKEN").unwrap_or_default();
        let token_file = var("PRISM_TOKEN_FILE").unwrap_or(cfg.token_file);
        if token.is_empty() && !token_file.is_empty() {
            let raw = read_file(&token_file)
                .map_err(|err| format!("cannot read the Prism token: {err}"))?;
            token = String::from_utf8_lossy(&raw).trim().to_string();
        }
        let urls: Vec<String> = urls
            .into_iter()
            .map(|url| url.trim().to_string())
            .filter(|url| !url.is_empty())
            .collect();
        if urls.is_empty() || token.is_empty() {
            return Err(format!(
                "Prism is not configured: set urls (or url) and token_file in {path}, or PRISM_URL and PRISM_TOKEN_FILE"
            ));
        }
        Ok(Self::with_urls(urls, token))
    }

    /// The local admin API, with the token derived from the event key.
    pub fn admin_from_env(env: Env) -> Result<Self, String> {
        let key = crate::token::secret("PRISM_EVENT_KEY", env);
        let token = crate::token::admin_token(key.as_bytes())?;
        let url = env("PRISM_URL")
            .filter(|v| !v.is_empty())
            .or_else(|| {
                let bind = env("PRISM_WORKER_HTTP_BIND").filter(|v| !v.is_empty())?;
                let port = bind.rsplit_once(':').map_or("8080", |(_, p)| p);
                Some(format!("http://127.0.0.1:{port}"))
            })
            .or_else(|| {
                let (_, cfg) = client_config(env).ok()?;
                if !cfg.urls.is_empty() {
                    Some(cfg.loopback_url().to_string())
                } else {
                    (!cfg.url.is_empty()).then_some(cfg.url)
                }
            })
            .unwrap_or_else(|| "http://127.0.0.1:8080".into());
        let mut client = Self::new(&url, &token);
        client.plain_refusals = true;
        Ok(client)
    }

    /// The ports of the loopback URLs this client calls: the local Prism
    /// API, which `prism publish` must never publish.
    pub fn local_ports(&self) -> Vec<u16> {
        self.urls
            .iter()
            .filter_map(|url| reqwest::Url::parse(url).ok())
            .filter(is_loopback_url)
            .filter_map(|url| url.port_or_known_default())
            .collect()
    }

    /// Sends a request and returns the answer's body.
    pub fn send(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Vec<u8>, String> {
        self.send_to(method, path, body, None)
            .map(|(_, data)| data)
            .map_err(|err| err.message)
    }

    /// Sends a request to the first URL that takes the connection and
    /// returns which one answered, and its body.
    ///
    /// It moves on to the next URL only when the connection failed before
    /// any byte of the request was sent (refused, unreachable, no DNS, a
    /// connect timeout): then no server can have it. It follows no
    /// redirect: a redirect is answered as a refusal, never followed to
    /// another address. After anything else (a timeout once sent, a broken
    /// connection, an answer of 429 or 5xx) the request may have been taken,
    /// so it is resent only to that same server, and only when a resend is
    /// harmless: GET, HEAD, PUT and DELETE. A POST (a report, a
    /// notification, a publication) is never sent again once any byte of it
    /// may have arrived, `Idempotency-Key` or not: behind the workers'
    /// ingress a resend can reach another pod, whose replay cache never saw
    /// the first, and older servers ignore the key. Only 429, which Prism
    /// answers before it writes anything, sends it again; a 503 or any other
    /// 5xx may come after a write (an `ok` report that ended one duplicate
    /// episode, then failed on the next), so it is the caller's error. The
    /// key (`key`) is still sent: a server that dedupes on it answers a
    /// stray duplicate from the first.
    fn send_to(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
        key: Option<&str>,
    ) -> Result<(&str, Vec<u8>), RequestError> {
        let mut builder = reqwest::blocking::Client::builder()
            .timeout(self.timeout)
            .redirect(reqwest::redirect::Policy::none());
        if self.urls.len() > 1 {
            builder = builder.connect_timeout(Duration::from_secs(3));
        }
        let http = builder
            .build()
            .map_err(|err| RequestError::new(Delivery::NotSent, err.to_string()))?;
        let payload = body.map(Value::to_string).unwrap_or_default();
        let method = reqwest::Method::from_bytes(method.as_bytes())
            .map_err(|e| RequestError::new(Delivery::NotSent, e.to_string()))?;
        let resendable = matches!(
            method,
            reqwest::Method::GET
                | reqwest::Method::HEAD
                | reqwest::Method::PUT
                | reqwest::Method::DELETE
        );
        let mut pinned = None;
        for delay in self.retry.iter().copied().map(Some).chain([None]) {
            let mut last = RequestError::new(Delivery::NotSent, String::new());
            for base in pinned.map_or(&self.urls[..], std::slice::from_ref) {
                let target = format!("{base}{path}");
                let mut request = http
                    .request(method.clone(), &target)
                    .header("Authorization", format!("Bearer {}", self.token))
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "prism-client");
                if let Some(key) = key {
                    request = request.header("Idempotency-Key", key);
                }
                match request.body(payload.clone()).send() {
                    Ok(resp) => {
                        let status = resp.status().as_u16();
                        let mut data = Vec::new();
                        let _ = resp.take(16 << 20).read_to_end(&mut data);
                        if status < 300 {
                            return Ok((base, data));
                        }
                        if status < 500 && status != 429 {
                            return Err(RequestError::new(
                                Delivery::Refused,
                                self.refusal(status, &data),
                            ));
                        }
                        // What the worker said, when it said something (a JSON error).
                        let msg = match serde_json::from_slice::<Value>(&data).ok().and_then(|v| {
                            v.get("error").and_then(Value::as_str).map(str::to_string)
                        }) {
                            Some(said) => format!("Prism answered {status}: {said}"),
                            None => format!("Prism answered {status}"),
                        };
                        if status == 429 {
                            last = RequestError::new(Delivery::NotSent, msg);
                        } else {
                            if !resendable {
                                return Err(RequestError::new(
                                    Delivery::Uncertain,
                                    format!("{msg}; not sent again, it may have been taken"),
                                ));
                            }
                            last = RequestError::new(Delivery::Uncertain, msg);
                        }
                    }
                    // Nothing was sent: the next URL.
                    Err(err) if err.is_connect() => {
                        last = RequestError::new(
                            Delivery::NotSent,
                            go_request_error(&method, &target, &err),
                        );
                        continue;
                    }
                    Err(err) => {
                        let msg = go_request_error(&method, &target, &err);
                        if !resendable {
                            return Err(RequestError::new(
                                Delivery::Uncertain,
                                format!("{msg}; not sent again, it may have been taken"),
                            ));
                        }
                        last = RequestError::new(Delivery::Uncertain, msg);
                    }
                }
                // That server may have taken it: only it gets it again.
                pinned = Some(base);
                break;
            }
            match delay {
                Some(delay) => std::thread::sleep(delay),
                None => return Err(last),
            }
        }
        unreachable!("the last attempt has no delay")
    }

    fn refusal(&self, status: u16, data: &[u8]) -> String {
        if self.plain_refusals
            && let Ok(v) = serde_json::from_slice::<Value>(data)
            && let Some(message) = v.get("error").and_then(Value::as_str)
            && status == 400
        {
            return message.to_string();
        }
        format!(
            "Prism rejected the request ({status}): {}",
            String::from_utf8_lossy(data).trim()
        )
    }

    /// This client without retries: for a change that must not happen twice.
    pub fn once(mut self) -> Self {
        self.retry.clear();
        self
    }

    /// Sends a request and decodes the JSON answer, preserving whether a
    /// failed request may have been delivered.
    pub fn json_with_outcome(
        &self,
        method: &str,
        path: &str,
        body: Option<&Value>,
    ) -> Result<Value, RequestError> {
        let (_, data) = self.send_to(method, path, body, None)?;
        serde_json::from_slice(&data)
            .map_err(|err| RequestError::new(Delivery::Uncertain, err.to_string()))
    }

    /// Sends a request and decodes the JSON answer.
    pub fn json(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value, String> {
        self.json_with_outcome(method, path, body)
            .map_err(|err| err.message)
    }

    /// The machine the token belongs to (`GET /v1/ping`).
    pub fn ping(&self) -> Result<(&str, String), String> {
        let (base, data) = self
            .send_to("GET", "/v1/ping", None, None)
            .map_err(|err| err.message)?;
        let out = serde_json::from_slice(&data).map_err(|err| err.to_string())?;
        Ok((base, text(&out, "machine")))
    }

    /// Sends one check result and returns the event's state. It is sent
    /// again only to another URL that nothing reached yet, never after it
    /// may have arrived ([`Client::send_to`]): a report that timed out is the
    /// caller's error to show. Its `Idempotency-Key` is a harmless extra.
    pub fn report(&self, report: &EventReport) -> Result<String, String> {
        let body = serde_json::to_value(report).map_err(|e| e.to_string())?;
        let key = idempotency_key();
        let (_, data) = self
            .send_to("POST", "/v1/events", Some(&body), Some(&key))
            .map_err(|err| err.message)?;
        let out: Value = serde_json::from_slice(&data).map_err(|err| err.to_string())?;
        Ok(text(&out, "state"))
    }

    /// Notifies the owner's phone and Macs (`POST /v1/notify`): `{id, title,
    /// body, url, urgency}`; the id makes a duplicate send nothing new, and is
    /// its `Idempotency-Key` too. Like a report, it is never resent once it
    /// may have arrived.
    pub fn notify(&self, notification: &Value) -> Result<Value, String> {
        let id = text(notification, "id");
        let key = (!id.is_empty()).then_some(id.as_str());
        let (_, data) = self
            .send_to("POST", "/v1/notify", Some(notification), key)
            .map_err(|err| err.message)?;
        serde_json::from_slice(&data).map_err(|err| err.to_string())
    }

    /// Registers this machine's T3 client session from `t3 session issue`
    /// JSON on `input`, so the token is never in argv or logs.
    pub fn register_t3(&self, origin: &str, input: impl Read) -> Result<(), String> {
        #[derive(Deserialize)]
        struct Issued {
            #[serde(default)]
            token: String,
            #[serde(default, rename = "expiresAt")]
            expires_at: String,
        }
        let mut stream = serde_json::Deserializer::from_reader(input.take(64 << 10)).into_iter();
        let issued: Issued = match stream.next() {
            Some(Ok(v)) => v,
            _ => return Err("invalid T3 session JSON".into()),
        };
        let expires = chrono::DateTime::parse_from_rfc3339(&issued.expires_at);
        let (Ok(expires), false) = (expires, issued.token.is_empty()) else {
            return Err("T3 session token and expiry are required".into());
        };
        let body = serde_json::json!({
            "origin": origin,
            "token": issued.token,
            "environmentId": "",
            "expiresAt": expires.timestamp(),
        });
        self.send("PUT", "/v1/t3/client-session", Some(&body))
            .map(|_| ())
    }
}

fn is_loopback_url(url: &reqwest::Url) -> bool {
    match url.host_str() {
        Some("localhost") => true,
        Some(host) => host
            .trim_matches(['[', ']'])
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback()),
        None => false,
    }
}

/// A fresh key for one request and its resends: 128 random bits.
fn idempotency_key() -> String {
    let mut raw = [0u8; 16];
    let random = std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut raw));
    if random.is_err() {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        raw.copy_from_slice(&(nanos ^ (u128::from(std::process::id()) << 96)).to_le_bytes());
    }
    hex::encode(raw)
}

pub fn text(v: &Value, key: &str) -> String {
    v.get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string()
}

/// Go's `*url.Error` text: `Post "https://…/v1/events": <cause>`.
fn go_request_error(method: &reqwest::Method, target: &str, err: &reqwest::Error) -> String {
    let mut cause: &dyn std::error::Error = err;
    while let Some(next) = cause.source() {
        cause = next;
    }
    let m = method.as_str();
    let m = format!("{}{}", &m[..1], m[1..].to_lowercase());
    let cause = if err.is_timeout() {
        "context deadline exceeded (Client.Timeout exceeded while awaiting headers)".to_string()
    } else if let Some(io) = cause.downcast_ref::<std::io::Error>() {
        errno_text(io)
    } else {
        cause.to_string()
    };
    format!("{m} \"{target}\": {cause}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn env(vars: &[(&str, String)]) -> impl Fn(&str) -> Option<String> + use<> {
        let vars: BTreeMap<String, String> = vars
            .iter()
            .map(|(k, v)| ((*k).to_string(), v.clone()))
            .collect();
        move |key| vars.get(key).cloned()
    }

    #[test]
    fn settings_come_from_the_environment_then_the_file() {
        let dir = tempfile::tempdir().unwrap();
        let token_file = dir.path().join("token");
        std::fs::write(&token_file, " file-token\n").unwrap();
        let config = dir.path().join("client.json");
        std::fs::write(
            &config,
            serde_json::json!({"url": "https://prism.example/", "token_file": token_file})
                .to_string(),
        )
        .unwrap();
        let cfg = config.display().to_string();

        let c = Client::from_env(&env(&[("PRISM_CLIENT_CONFIG", cfg.clone())])).unwrap();
        assert_eq!(
            (c.urls[0].as_str(), c.token.as_str()),
            ("https://prism.example", "file-token")
        );
        let c = Client::from_env(&env(&[
            ("PRISM_CLIENT_CONFIG", cfg.clone()),
            ("PRISM_URL", "http://other".into()),
            ("PRISM_TOKEN", "env-token".into()),
        ]))
        .unwrap();
        assert_eq!(
            (c.urls[0].as_str(), c.token.as_str()),
            ("http://other", "env-token")
        );

        let missing = dir.path().join("missing.json").display().to_string();
        assert_eq!(
            Client::from_env(&env(&[("PRISM_CLIENT_CONFIG", missing.clone())])).err(),
            Some(format!("open {missing}: no such file or directory"))
        );
        let e = env(&[
            ("PRISM_CLIENT_CONFIG", cfg.clone()),
            ("PRISM_TOKEN_FILE", missing.clone()),
        ]);
        assert_eq!(
            Client::from_env(&e).err(),
            Some(format!(
                "cannot read the Prism token: open {missing}: no such file or directory"
            ))
        );
        let empty = dir.path().join("empty.json");
        std::fs::write(&empty, "{}").unwrap();
        let empty = empty.display().to_string();
        assert_eq!(
            Client::from_env(&env(&[("PRISM_CLIENT_CONFIG", empty.clone())])).err(),
            Some(format!(
                "Prism is not configured: set urls (or url) and token_file in {empty}, or PRISM_URL and PRISM_TOKEN_FILE"
            ))
        );
        let bad = dir.path().join("bad.json");
        std::fs::write(&bad, "{").unwrap();
        let bad = bad.display().to_string();
        assert!(
            Client::from_env(&env(&[("PRISM_CLIENT_CONFIG", bad.clone())]))
                .err()
                .unwrap()
                .starts_with(&format!("{bad}: "))
        );
    }

    #[test]
    fn publish_and_admin_use_the_local_api() {
        let dir = tempfile::tempdir().unwrap();
        let config = dir.path().join("client.json");
        let vars = [
            ("PRISM_CLIENT_CONFIG", config.display().to_string()),
            ("PRISM_TOKEN", "test-token".into()),
            (
                "PRISM_EVENT_KEY",
                "prism-test-event-key-0123456789abcdef".into(),
            ),
        ];
        let read = env(&vars);
        let remote = "http://100.64.0.10:7412";
        let local = "http://127.0.0.1:17412";
        let legacy = "https://prism.example";
        std::fs::write(
            &config,
            serde_json::json!({"urls": [remote, local], "url": legacy}).to_string(),
        )
        .unwrap();
        assert_eq!(Client::from_env(&read).unwrap().urls, [remote, local]);
        assert_eq!(Client::publish_from_env(&read).unwrap().urls, [local]);
        assert_eq!(Client::admin_from_env(&read).unwrap().urls, [local]);

        std::fs::write(&config, serde_json::json!({"urls": [remote]}).to_string()).unwrap();
        assert_eq!(
            Client::publish_from_env(&read).unwrap().urls,
            [LOCAL_HOST_API]
        );
        assert_eq!(
            Client::admin_from_env(&read).unwrap().urls,
            [LOCAL_HOST_API]
        );

        std::fs::write(&config, serde_json::json!({"url": legacy}).to_string()).unwrap();
        assert_eq!(
            Client::publish_from_env(&read).unwrap().urls,
            [LOCAL_HOST_API, legacy]
        );
        assert_eq!(Client::admin_from_env(&read).unwrap().urls, [legacy]);
    }

    #[test]
    fn the_admin_client_finds_the_worker_next_to_it() {
        let key = (
            "PRISM_EVENT_KEY",
            "prism-test-event-key-0123456789abcdef".to_string(),
        );
        let none = (
            "PRISM_CLIENT_CONFIG",
            "/nonexistent/client.json".to_string(),
        );
        let c = Client::admin_from_env(&env(&[key.clone(), none.clone()])).unwrap();
        assert_eq!(c.urls[0], "http://127.0.0.1:8080");
        assert!(c.token.starts_with("admin:"));
        let c = Client::admin_from_env(&env(&[
            key.clone(),
            none.clone(),
            ("PRISM_WORKER_HTTP_BIND", "0.0.0.0:9090".into()),
        ]))
        .unwrap();
        assert_eq!(c.urls[0], "http://127.0.0.1:9090");
        let c =
            Client::admin_from_env(&env(&[key, ("PRISM_URL", "https://prism.example/".into())]))
                .unwrap();
        assert_eq!(c.urls[0], "https://prism.example");
        assert_eq!(
            Client::admin_from_env(&env(&[none])).err(),
            Some("the event key must be at least 32 bytes".into())
        );
    }

    #[test]
    fn reports_serialize_as_go_does() {
        let r = EventReport {
            check: "brew".into(),
            status: "ok".into(),
            ..EventReport::default()
        };
        assert_eq!(
            serde_json::to_string(&r).unwrap(),
            r#"{"check":"brew","status":"ok"}"#
        );
        let r = EventReport {
            exit_code: Some(0),
            ..r
        };
        assert!(
            serde_json::to_string(&r)
                .unwrap()
                .contains(r#""exit_code":0"#)
        );
    }
}
