//! T3's client API with a client session (HTTP GET and WebSocket JSON RPC),
//! ported from the Go server's `t3rpc.go`, and storing a machine's session.

use crate::config::Config;
use futures_util::{SinkExt, StreamExt};
use rocky_prism::{PrismClient, T3ClientSessionRow};
use serde::Deserialize;
use serde_json::{Value, json};
use std::time::Duration;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;

/// [`T3Rpc::call`]'s error when T3 answered and refused: nothing was done.
/// After any other error the outcome is unknown.
pub const T3_REFUSED: &str = "T3 refused the client request";

/// T3 client API (HTTP GET + WebSocket JSON RPC).
pub struct T3Rpc {
    origin: String,
    token: String,
    http: reqwest::Client,
}

impl T3Rpc {
    pub fn new(origin: &str, token: &str) -> Self {
        let http = reqwest::Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(30))
            .build()
            .expect("reqwest client");
        Self {
            origin: origin.trim_end_matches('/').to_string(),
            token: token.to_string(),
            http,
        }
    }

    pub async fn get<T: serde::de::DeserializeOwned>(&self, path: &str) -> Result<T, String> {
        let started = std::time::Instant::now();
        let resp = self
            .http
            .get(format!("{}{path}", self.origin))
            .bearer_auth(&self.token)
            .header("x-t3-orchestration-protocol", "2")
            .send()
            .await
            .map_err(|e| format!("T3 client GET {path} failed: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("T3 client GET {path}: HTTP {}", resp.status()));
        }
        // Read and parse separately: reqwest reports a body cut off mid-read
        // (the 30 s timeout) and invalid JSON with the same message.
        let body = resp.bytes().await.map_err(|e| {
            let cause = std::error::Error::source(&e)
                .map(|c| format!(" ({c})"))
                .unwrap_or_default();
            format!(
                "T3 client GET {path} read body after {:.1}s: {e}{cause}",
                started.elapsed().as_secs_f64()
            )
        })?;
        serde_json::from_slice(&body)
            .map_err(|e| format!("T3 client GET {path} decode {} bytes: {e}", body.len()))
    }

    /// A file T3 serves (a signed `/api/assets/…` URL): its media type and its
    /// bytes, or None when it is larger than `max` bytes.
    pub async fn get_bytes(
        &self,
        path: &str,
        max: usize,
    ) -> Result<(String, Option<Vec<u8>>), String> {
        let resp = self
            .http
            .get(format!("{}{path}", self.origin))
            .bearer_auth(&self.token)
            .send()
            .await
            .map_err(|e| format!("T3 client GET {path} failed: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("T3 client GET {path}: HTTP {}", resp.status()));
        }
        let mime = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .map(|v| v.split(';').next().unwrap_or("").trim().to_string())
            .unwrap_or_default();
        if resp.content_length().is_some_and(|n| n > max as u64) {
            return Ok((mime, None));
        }
        let body = resp
            .bytes()
            .await
            .map_err(|e| format!("T3 client GET {path} read body: {e}"))?;
        Ok((mime, (body.len() <= max).then(|| body.to_vec())))
    }

    pub async fn call(&self, method: &str, payload: Value) -> Result<Value, String> {
        let ws_url = if let Some(rest) = self.origin.strip_prefix("https://") {
            format!("wss://{rest}/ws?orchestrationProtocol=2")
        } else if let Some(rest) = self.origin.strip_prefix("http://") {
            format!("ws://{rest}/ws?orchestrationProtocol=2")
        } else {
            return Err("invalid T3 client origin".into());
        };
        let mut req = ws_url
            .into_client_request()
            .map_err(|e| format!("invalid ws url: {e}"))?;
        req.headers_mut().insert(
            "Authorization",
            format!("Bearer {}", self.token)
                .parse()
                .map_err(|_| "invalid token header".to_string())?,
        );
        let (mut ws, _) = tokio::time::timeout(
            Duration::from_secs(30),
            tokio_tungstenite::connect_async(req),
        )
        .await
        .map_err(|_| "T3 client connection timed out".to_string())?
        .map_err(|_| "T3 client connection failed".to_string())?;

        let frame = json!({
            "_tag": "Request",
            "id": "1",
            "tag": method,
            "payload": payload,
            "headers": [],
        });
        ws.send(Message::Text(frame.to_string().into()))
            .await
            .map_err(|_| "T3 client request failed".to_string())?;

        let deadline = tokio::time::Instant::now() + Duration::from_secs(30);
        while let Ok(Some(msg)) = tokio::time::timeout_at(deadline, ws.next()).await {
            let msg = msg.map_err(|_| "T3 client response failed".to_string())?;
            let text = match msg {
                Message::Text(t) => t.to_string(),
                Message::Binary(b) => String::from_utf8_lossy(&b).to_string(),
                Message::Close(_) => break,
                _ => continue,
            };
            let trimmed = text.trim();
            let frames: Vec<Value> = if trimmed.starts_with('[') {
                serde_json::from_str(trimmed).map_err(|e| e.to_string())?
            } else {
                vec![serde_json::from_str(trimmed).map_err(|e| e.to_string())?]
            };
            for f in frames {
                let tag = f.get("_tag").and_then(Value::as_str).unwrap_or("");
                if tag == "Defect" || tag == "ClientProtocolError" {
                    return Err("T3 client protocol error".into());
                }
                let req_id = f.get("requestId");
                let id_matches = req_id.and_then(Value::as_str) == Some("1")
                    || req_id.and_then(Value::as_i64) == Some(1);
                if tag != "Exit" || !id_matches {
                    continue;
                }
                let exit = f.get("exit").cloned().unwrap_or(Value::Null);
                if exit.get("_tag").and_then(Value::as_str) != Some("Success") {
                    return Err(T3_REFUSED.into());
                }
                return Ok(exit.get("value").cloned().unwrap_or(Value::Null));
            }
        }
        Err("T3 client response timed out".into())
    }
}

/// Validates and stores a machine's T3 client session (`PUT /v1/t3/client-session`).
pub async fn register_t3_client_session(
    client: &PrismClient,
    cfg: &Config,
    machine: &str,
    mut session: T3ClientSessionRow,
    now: i64,
) -> Result<(), (axum::http::StatusCode, String)> {
    use axum::http::StatusCode;
    let parsed = url::Url::parse(&session.origin).map_err(|_| {
        (
            StatusCode::BAD_REQUEST,
            "A T3 origin and an unexpired client session are required.".into(),
        )
    })?;
    if !matches!(parsed.scheme(), "http" | "https")
        || parsed.path() != "/"
        || session.token.is_empty()
        || session.expires_at <= now
    {
        return Err((
            StatusCode::BAD_REQUEST,
            "A T3 origin and an unexpired client session are required.".into(),
        ));
    }
    let configured = cfg.machines.get(machine).cloned().unwrap_or_default();
    let expected_nb = format!("{machine}.{}:3773", cfg.netbird_domain);
    let host_port = format!(
        "{}{}",
        parsed.host_str().unwrap_or(""),
        parsed.port().map(|p| format!(":{p}")).unwrap_or_default()
    );
    let mut allowed = host_port == expected_nb && parsed.scheme() == "http" && configured.has_t3();
    if !configured.t3_url.is_empty()
        && let Ok(expected) = url::Url::parse(&configured.t3_url)
    {
        allowed = allowed
            || (expected.host_str() == parsed.host_str()
                && expected.port_or_known_default() == parsed.port_or_known_default()
                && expected.scheme() == parsed.scheme());
    }
    if !allowed {
        return Err((
            StatusCode::BAD_REQUEST,
            "The T3 origin must name this machine.".into(),
        ));
    }
    if !configured.t3_url.is_empty() {
        session.origin = configured.t3_url.clone();
    }
    let rpc = T3Rpc::new(&session.origin, &session.token);
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct EnvDesc {
        #[serde(default)]
        environment_id: String,
        #[serde(default)]
        label: String,
    }
    let desc: EnvDesc = rpc.get("/.well-known/t3/environment").await.map_err(|_| {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            "The T3 client endpoint did not answer.".into(),
        )
    })?;
    if !desc
        .label
        .eq_ignore_ascii_case(configured.link_label(machine))
        || desc.environment_id.is_empty()
    {
        return Err((
            StatusCode::BAD_REQUEST,
            "The T3 environment does not match this machine.".into(),
        ));
    }
    #[derive(Deserialize)]
    struct AuthSession {
        #[serde(default)]
        authenticated: bool,
        #[serde(default)]
        scopes: Vec<String>,
        #[serde(default)]
        permissions: Option<Vec<String>>,
    }
    let auth: AuthSession = rpc.get("/api/auth/session").await.map_err(|_| {
        (
            StatusCode::BAD_REQUEST,
            "T3 refused this client session.".into(),
        )
    })?;
    if !auth.authenticated {
        return Err((
            StatusCode::BAD_REQUEST,
            "T3 refused this client session.".into(),
        ));
    }
    let perms = auth.permissions.unwrap_or(auth.scopes);
    if !perms.iter().any(|p| p == "orchestration:read")
        || !perms.iter().any(|p| p == "orchestration:operate")
    {
        return Err((
            StatusCode::BAD_REQUEST,
            "The client session needs orchestration read and operate permissions.".into(),
        ));
    }
    session.machine = machine.to_string();
    session.environment_id = desc.environment_id;
    client
        .upsert_t3_client_session(&session)
        .await
        .map_err(|e| (StatusCode::SERVICE_UNAVAILABLE, e.to_string()))?;
    Ok(())
}

/// A T3 that takes one client session, for tests here and in other modules.
#[cfg(test)]
pub(crate) mod mock_t3 {
    use axum::{
        Router,
        extract::{
            State,
            ws::{Message as WsMessage, WebSocketUpgrade},
        },
        http::HeaderMap,
        response::{IntoResponse, Response},
        routing::get,
    };
    use std::sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    };

    #[derive(Clone, Default)]
    pub struct T3 {
        /// `orchestration.dispatchCommand` payloads, as sent.
        pub commands: Arc<Mutex<Vec<serde_json::Value>>>,
        pub refuse: Arc<AtomicBool>,
    }

    fn authed(h: &HeaderMap) -> bool {
        h.get("authorization").and_then(|v| v.to_str().ok()) == Some("Bearer client-token")
    }

    pub async fn start(t3: T3) -> String {
        crate::testutil::serve(router(t3)).await
    }

    pub fn router(t3: T3) -> Router {
        Router::new()
            .route("/.well-known/t3/environment", get(|h: HeaderMap| async move {
                if !authed(&h) { return (axum::http::StatusCode::UNAUTHORIZED, "").into_response(); }
                r#"{"environmentId":"env","label":"david-server"}"#.into_response()
            }))
            .route("/api/auth/session", get(|| async {
                r#"{"authenticated":true,"permissions":["orchestration:read","orchestration:operate"]}"#
            }))
            .route("/ws", get(|State(t3): State<T3>, h: HeaderMap, ws: WebSocketUpgrade| async move {
                if !authed(&h) { return (axum::http::StatusCode::UNAUTHORIZED, "").into_response(); }
                ws.on_upgrade(move |mut socket| async move {
                    if let Some(Ok(WsMessage::Text(raw))) = socket.recv().await {
                        let v: serde_json::Value = serde_json::from_str(&raw).unwrap();
                        if v["tag"] == "orchestration.dispatchCommand" {
                            t3.commands.lock().unwrap().push(v["payload"].clone());
                        }
                        let exit = if t3.refuse.load(Ordering::SeqCst) {
                            r#"{"_tag":"Failure","cause":[]}"#
                        } else {
                            r#"{"_tag":"Success","value":{"sequence":1}}"#
                        };
                        let _ = socket.send(WsMessage::Text(
                            format!(r#"{{"_tag":"Exit","requestId":"1","exit":{exit}}}"#).into(),
                        )).await;
                    }
                }) as Response
            }))
            .with_state(t3)
    }
}
