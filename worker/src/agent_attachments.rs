//! `POST /v1/agents/{id}/attachments`: an image the phone (or the agent's own
//! machine) sends with a follow-up to an agent (the screen as the owner sent
//! it, a picture they attached). The body is the image itself (`Content-Type`
//! one of [`TYPES`] verified against magic bytes, at most [`MAX_BYTES`],
//! `?name=` its file name); the worker uploads it to the T3 the agent's thread
//! runs on (`t3_attachment_prepare_upload`, then the bytes to its signed upload
//! path) using the same `thread_route` as `send_one_message` (picking
//! `local_machine` on `prism host`), and answers
//! `201 {"attachment": {id, name, mimeType, sizeBytes}}` where `id` is a
//! worker-signed reference binding the T3 attachment ID to `agent_id`.
//!
//! The image never goes into Rocky: the follow-up (`agent_messages`, through
//! the replica) carries only that signed reference
//! (`rocky_prism::MessageAttachment` in `settings`), and `send_one_message`
//! (`agents.rs`) verifies the HMAC against `agent_id` before unwrapping and
//! forwarding the raw ID to `t3_thread_send_attachments`.
//!
//! Authorization ([`SurfacePermission::DeviceUpload`]) accepts a per-device
//! upload token (`device:<name>.<sig>`) or a machine token scoped to the
//! agent's own machine. Uploads are rate-limited per caller.
//!
//! A resend with the same `Idempotency-Key` gets the first answer again on
//! the same worker (`http::dedupe_replays`); one that reaches another pod
//! stages the image twice, which only the reference the phone keeps uses.
//!
//! [`SurfacePermission::DeviceUpload`]: crate::authorize::SurfacePermission::DeviceUpload

use crate::admin::error;
use crate::auth::sign_attachment_ref;
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::http::AppState;
use crate::t3::{Secrets, T3Error, T3Hub};
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, Query, State},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use serde_json::json;
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// The images T3 takes as attachments.
pub(crate) const TYPES: [&str; 4] = ["image/jpeg", "image/png", "image/webp", "image/gif"];
/// The largest image accepted.
pub(crate) const MAX_BYTES: usize = 1024 * 1024;
/// Default per-caller upload limit: 20 staged pictures per 60 seconds.
const DEFAULT_RATE_LIMIT_MAX: usize = 20;
const DEFAULT_RATE_LIMIT_WINDOW: Duration = Duration::from_secs(60);
const MAX_TRACKED_CALLERS: usize = 1024;
const LOCAL_MCP_SECRET: &str = "PRISM_HOST_T3_MCP";

/// Sliding-window per-caller rate limiter for attachment uploads.
#[derive(Clone)]
pub struct AttachmentRateLimiter {
    inner: Arc<Mutex<HashMap<String, VecDeque<Instant>>>>,
    max_requests: usize,
    window: Duration,
}

impl Default for AttachmentRateLimiter {
    fn default() -> Self {
        Self::with_limits(DEFAULT_RATE_LIMIT_MAX, DEFAULT_RATE_LIMIT_WINDOW)
    }
}

impl AttachmentRateLimiter {
    pub fn with_limits(max_requests: usize, window: Duration) -> Self {
        Self {
            inner: Arc::new(Mutex::new(HashMap::new())),
            max_requests,
            window,
        }
    }

    /// Records one upload for `caller` or returns the wait duration when over limit.
    pub(crate) fn check(&self, caller: &str) -> Result<(), Duration> {
        let now = Instant::now();
        let mut map = self
            .inner
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if map.len() >= MAX_TRACKED_CALLERS && !map.contains_key(caller) {
            map.retain(|_, q| {
                while q
                    .front()
                    .is_some_and(|&t| now.duration_since(t) >= self.window)
                {
                    q.pop_front();
                }
                !q.is_empty()
            });
            if map.len() >= MAX_TRACKED_CALLERS {
                return Err(self.window);
            }
        }
        let q = map.entry(caller.to_string()).or_default();
        while q
            .front()
            .is_some_and(|&t| now.duration_since(t) >= self.window)
        {
            q.pop_front();
        }
        if q.len() >= self.max_requests {
            let retry = q
                .front()
                .map(|&oldest| self.window.saturating_sub(now.duration_since(oldest)))
                .unwrap_or(self.window);
            return Err(retry.max(Duration::from_secs(1)));
        }
        q.push_back(now);
        Ok(())
    }
}

#[derive(Deserialize)]
pub(crate) struct UploadQuery {
    #[serde(default)]
    name: String,
}

enum Caller {
    Device(String),
    Machine(String),
}

impl Caller {
    fn rate_limit_key(&self) -> String {
        match self {
            Caller::Device(d) => format!("device:{d}"),
            Caller::Machine(m) => format!("machine:{m}"),
        }
    }
}

/// Checks image magic bytes against the declared `Content-Type`.
pub(crate) fn matches_magic(mime: &str, bytes: &[u8]) -> bool {
    match mime {
        "image/jpeg" => bytes.len() >= 3 && bytes[0..3] == [0xFF, 0xD8, 0xFF],
        "image/png" => {
            bytes.len() >= 8 && bytes[0..8] == [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]
        }
        "image/gif" => bytes.len() >= 6 && (&bytes[0..6] == b"GIF87a" || &bytes[0..6] == b"GIF89a"),
        "image/webp" => bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP",
        _ => false,
    }
}

async fn hub_for_state(state: &AppState) -> T3Hub {
    if let Some((machine, local_t3)) = &state.local_t3 {
        let mut cfg = (*state.cfg).clone();
        cfg.t3_url.clear();
        for m in cfg.machines.values_mut() {
            m.t3_url.clear();
            m.t3_token.clear();
        }
        let own = cfg.machines.entry(machine.clone()).or_default();
        own.t3 = None;
        own.via.clear();
        if local_t3.mcp_token.is_some() {
            own.t3_url = local_t3.origin.clone();
            own.t3_token = LOCAL_MCP_SECRET.into();
        }
        let tokens: BTreeMap<String, String> = local_t3
            .mcp_token
            .iter()
            .map(|t| (LOCAL_MCP_SECRET.to_string(), t.clone()))
            .collect();
        let tokens = Arc::new(tokens);
        let secrets: Secrets = Arc::new(move |name: &str| tokens.get(name).cloned());
        return T3Hub::new(Arc::new(cfg), secrets).local_only(machine.clone());
    }
    let hub = T3Hub::new(Arc::clone(&state.cfg), Arc::clone(&state.secrets));
    if let Ok(sessions) = state.client.list_t3_sessions().await {
        hub.load_paired_sessions(&sessions);
    }
    hub
}

pub(crate) async fn upload(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Query(q): Query<UploadQuery>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let caller = match (device, machine) {
        (Some(Extension(DeviceIdentity(d))), _) => Caller::Device(d),
        (_, Some(Extension(MachineIdentity(m)))) => Caller::Machine(m),
        (None, None) => {
            return error(
                StatusCode::UNAUTHORIZED,
                "Uploading a picture needs a device upload token or the agent machine's token.",
                "unauthorized",
            );
        }
    };
    if let Err(retry_after) = state.attachment_limiter.check(&caller.rate_limit_key()) {
        let mut resp = error(
            StatusCode::TOO_MANY_REQUESTS,
            "Too many picture uploads; try again in a moment.",
            "rate_limited",
        );
        if let Ok(val) = HeaderValue::from_str(&retry_after.as_secs().max(1).to_string()) {
            resp.headers_mut().insert(header::RETRY_AFTER, val);
        }
        return resp;
    }

    let invalid = |message: &str| error(StatusCode::BAD_REQUEST, message, "invalid");
    let mime = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .map(|v| {
            v.split(';')
                .next()
                .unwrap_or("")
                .trim()
                .to_ascii_lowercase()
        })
        .unwrap_or_default();
    if !TYPES.contains(&mime.as_str()) {
        return invalid("Only JPEG, PNG, WebP or GIF pictures can be sent to an agent.");
    }
    if body.is_empty() || body.len() > MAX_BYTES {
        return invalid("A picture is empty or larger than 1 MB.");
    }
    if !matches_magic(&mime, &body) {
        return invalid("The picture bytes do not match its Content-Type.");
    }
    let name: String = q
        .name
        .chars()
        .filter(|c| !c.is_control() && *c != '/' && *c != '\\')
        .take(100)
        .collect();
    if matches!(q.name.trim(), "." | "..") || matches!(name.trim(), "." | "..") {
        return invalid("A picture has an invalid file name.");
    }
    let name = if name.trim().is_empty() {
        "image".to_string()
    } else {
        name
    };
    let Some(event_key) = state.event_key.as_deref().filter(|k| k.len() >= 32) else {
        return error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Attachment uploads need PRISM_EVENT_KEY.",
            "unavailable",
        );
    };

    let agent = match state.client.get_agent(&id).await {
        Ok(Some(agent)) => agent,
        Ok(None) => return error(StatusCode::NOT_FOUND, "Agent not found.", "not_found"),
        Err(_) => {
            return error(
                StatusCode::SERVICE_UNAVAILABLE,
                "The worker can't read its replica.",
                "unavailable",
            );
        }
    };
    let hub = hub_for_state(&state).await;
    let (source, via) = hub.thread_route(&agent.host, &agent.client, &agent.environment_id);
    if let Caller::Machine(ref caller_machine) = caller {
        let target = if source.is_empty() {
            state.cfg.cluster_machine.as_str()
        } else {
            source
        };
        let same_machine = !target.is_empty()
            && caller_machine == target
            && (agent.host.is_empty() || agent.host == *caller_machine);
        if !same_machine {
            return error(
                StatusCode::FORBIDDEN,
                "A machine token may only stage pictures for agents on its own machine.",
                "forbidden",
            );
        }
    }
    // T3 takes an upload on the machine the worker calls: a thread reached
    // through another T3's link can't get it.
    if !via.is_empty() {
        return error(
            StatusCode::CONFLICT,
            "This agent's thread runs behind another T3's link; pictures can't be attached to it.",
            "linked",
        );
    }
    let size = body.len();
    match stage(&hub, source, &name, &mime, body.to_vec()).await {
        Ok(attachment_id) => {
            let Some(signed_ref) = sign_attachment_ref(event_key, &id, &attachment_id) else {
                return error(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "T3 returned an invalid attachment reference.",
                    "unavailable",
                );
            };
            (
                StatusCode::CREATED,
                Json(json!({"attachment": {
                    "id": signed_ref,
                    "name": name,
                    "mimeType": mime,
                    "sizeBytes": size,
                }})),
            )
                .into_response()
        }
        Err(err) => {
            eprintln!("prism-worker: staging a picture for agent {id} on T3 failed: {err}");
            error(
                StatusCode::SERVICE_UNAVAILABLE,
                "T3 could not take the picture. Try again later.",
                "unavailable",
            )
        }
    }
}

/// Uploads `bytes` to `machine`'s T3; returns T3's attachment ID.
pub(crate) async fn stage(
    hub: &T3Hub,
    machine: &str,
    name: &str,
    mime: &str,
    bytes: Vec<u8>,
) -> Result<String, T3Error> {
    let prepared = hub
        .call(
            machine,
            "",
            "t3_attachment_prepare_upload",
            json!({"upload": {
                "type": "image",
                "name": name,
                "mimeType": mime,
                "sizeBytes": bytes.len(),
            }}),
        )
        .await?;
    let id = prepared["attachmentId"].as_str().unwrap_or_default();
    let path = prepared["relativeUrl"].as_str().unwrap_or_default();
    if id.is_empty() || path.is_empty() {
        return Err(T3Error::Other("T3 handed out no upload".into()));
    }
    hub.upload(machine, path, bytes, mime).await?;
    Ok(id.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::{device_upload_token, machine_token, verify_attachment_ref};
    use crate::config::Config;
    use crate::host::HostT3;
    use crate::http::router;
    use crate::telemetry::PASSWORD_SECRET;
    use crate::testutil::{FakeT3, serve};
    use axum::{Router, body::Body, http::Request};
    use data_encoding::BASE64;
    use rocky_prism::{AgentRow, PrismClient};
    use serde_json::Value;
    use tower::ServiceExt;

    const KEY: &[u8] = b"prism-test-event-key-0123456789abcdef";
    const JPEG: &[u8] = &[0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, b'J', b'F', b'I', b'F'];
    const PNG: &[u8] = &[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00];
    const GIF: &[u8] = b"GIF89a\x01\x00\x01\x00";
    const WEBP: &[u8] = b"RIFF\x12\x00\x00\x00WEBPVP8 ";

    async fn worker_with(
        t3: &FakeT3,
        limiter: AttachmentRateLimiter,
    ) -> (Router, Arc<PrismClient>, tempfile::TempDir) {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let url = serve(t3.router()).await;
        let cfg = Config::parse(
            &json!({
                "cluster_machine": "david-server",
                "devices": {"david-pixel": {"key": "k"}},
                "machines": {
                    "david-server": {"t3_url": url},
                    "other-host": {"t3_url": url},
                },
                "telemetry_url": "http://127.0.0.1:1/write"
            })
            .to_string(),
        )
        .unwrap();
        for (thread, host, cli, via) in [
            ("t-direct", "david-server", "david-server", ""),
            ("t-linked", "other-host", "david-server", "env-other"),
        ] {
            client
                .save_agent(&AgentRow {
                    thread_id: thread.into(),
                    host: host.into(),
                    client: cli.into(),
                    environment_id: via.into(),
                    state: "active".into(),
                    ..AgentRow::default()
                })
                .await
                .unwrap();
        }
        let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_secrets(Arc::new(|name: &str| match name {
                PASSWORD_SECRET => Some("phone-secret".into()),
                "T3_ACCESS_TOKEN" => Some("t3-token".into()),
                _ => None,
            }))
            .with_config(Arc::new(cfg))
            .with_attachment_limiter(limiter);
        (router(state), client, dir)
    }

    async fn post(
        app: &Router,
        path: &str,
        auth: Option<&str>,
        mime: &str,
        body: &[u8],
        key: Option<&str>,
    ) -> (StatusCode, Value) {
        let mut req = Request::post(path).header(header::CONTENT_TYPE, mime);
        if let Some(auth) = auth {
            req = req.header(header::AUTHORIZATION, auth);
        }
        if let Some(key) = key {
            req = req.header(crate::http::IDEMPOTENCY_KEY, key);
        }
        let resp = app
            .clone()
            .oneshot(req.body(Body::from(body.to_vec())).unwrap())
            .await
            .unwrap();
        let status = resp.status();
        let bytes = axum::body::to_bytes(resp.into_body(), 1 << 20)
            .await
            .unwrap();
        (
            status,
            serde_json::from_slice(&bytes).unwrap_or(Value::Null),
        )
    }

    #[tokio::test]
    async fn the_phone_stages_a_picture_and_gets_a_worker_signed_ref() {
        let t3 = FakeT3::default();
        let (app, _client, _dir) = worker_with(
            &t3,
            AttachmentRateLimiter::with_limits(50, Duration::from_secs(60)),
        )
        .await;
        let phone = format!(
            "Bearer {}",
            device_upload_token(KEY, "david-pixel").unwrap()
        );
        let path = "/v1/agents/t-direct/attachments?name=Screenshot%201.jpg";

        let stage = || {
            post(
                &app,
                path,
                Some(&phone),
                "image/jpeg",
                JPEG,
                Some("m1:picture:0"),
            )
        };
        let ((status, body), replay) = tokio::join!(stage(), stage());
        assert_eq!(status, StatusCode::CREATED, "{body}");
        let signed_id = body["attachment"]["id"].as_str().unwrap();
        assert_eq!(
            verify_attachment_ref(KEY, "t-direct", signed_id).as_deref(),
            Some("pending-1")
        );
        assert_eq!(verify_attachment_ref(KEY, "t-other", signed_id), None);
        assert_eq!(body["attachment"]["name"], "Screenshot 1.jpg");
        assert_eq!(body["attachment"]["mimeType"], "image/jpeg");
        assert_eq!(body["attachment"]["sizeBytes"], JPEG.len());
        assert_eq!(replay, (status, body));
        let uploads = t3.uploads.lock().unwrap().clone();
        assert_eq!(
            uploads,
            vec![(
                "pending-1".to_string(),
                "image/jpeg".to_string(),
                JPEG.to_vec()
            )]
        );
        // Nothing is sent to the thread by an upload.
        assert!(t3.sends.lock().unwrap().is_empty());

        // PNG, GIF, and WebP magic bytes are accepted.
        for (mime, bytes) in [("image/png", PNG), ("image/gif", GIF), ("image/webp", WEBP)] {
            let (s, b) = post(&app, path, Some(&phone), mime, bytes, None).await;
            assert_eq!(s, StatusCode::CREATED, "{mime}: {b}");
        }

        // Without a credential, or with the shared telemetry Basic login: refused.
        assert_eq!(
            post(&app, path, None, "image/jpeg", JPEG, None).await.0,
            StatusCode::UNAUTHORIZED
        );
        let telemetry_basic = format!("Basic {}", BASE64.encode(b"prism_phone:phone-secret"));
        assert_eq!(
            post(&app, path, Some(&telemetry_basic), "image/jpeg", JPEG, None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );

        // Wrong Content-Type, magic-byte mismatch, empty, too large, and `.`/`..` names: 400.
        assert_eq!(
            post(&app, path, Some(&phone), "application/pdf", JPEG, None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            post(&app, path, Some(&phone), "image/jpeg", PNG, None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            post(&app, path, Some(&phone), "image/jpeg", b"not a jpeg", None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            post(&app, path, Some(&phone), "image/png", b"", None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        let mut large = PNG.to_vec();
        large.resize(MAX_BYTES + 1, 0);
        assert_eq!(
            post(&app, path, Some(&phone), "image/png", &large, None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        for bad_name in [".", "..", "/.", "/..", "../", "%20.%20"] {
            let bad_path = format!("/v1/agents/t-direct/attachments?name={bad_name}");
            let (s, b) = post(&app, &bad_path, Some(&phone), "image/jpeg", JPEG, None).await;
            assert_eq!(s, StatusCode::BAD_REQUEST, "name={bad_name}: {b}");
        }

        // An unknown agent, and one behind another T3's link.
        let (status, _) = post(
            &app,
            "/v1/agents/t-gone/attachments",
            Some(&phone),
            "image/jpeg",
            JPEG,
            None,
        )
        .await;
        assert_eq!(status, StatusCode::NOT_FOUND);
        let (status, body) = post(
            &app,
            "/v1/agents/t-linked/attachments",
            Some(&phone),
            "image/jpeg",
            JPEG,
            None,
        )
        .await;
        assert_eq!(
            (status, body["code"].as_str()),
            (StatusCode::CONFLICT, Some("linked"))
        );

        // T3 refusing the bytes is the phone's cue to say the picture is missing.
        t3.upload_status
            .store(500, std::sync::atomic::Ordering::SeqCst);
        let (status, _) = post(&app, path, Some(&phone), "image/jpeg", JPEG, None).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    }

    #[tokio::test]
    async fn machine_tokens_are_scoped_to_their_own_machine() {
        let t3 = FakeT3::default();
        let (app, _client, _dir) = worker_with(
            &t3,
            AttachmentRateLimiter::with_limits(50, Duration::from_secs(60)),
        )
        .await;
        let own = format!("Bearer {}", machine_token(KEY, "david-server").unwrap());
        let other = format!("Bearer {}", machine_token(KEY, "other-host").unwrap());

        let (status, _) = post(
            &app,
            "/v1/agents/t-direct/attachments?name=a.jpg",
            Some(&own),
            "image/jpeg",
            JPEG,
            None,
        )
        .await;
        assert_eq!(status, StatusCode::CREATED);

        // Machine token for another host must be refused with 403.
        let (status, body) = post(
            &app,
            "/v1/agents/t-direct/attachments?name=a.jpg",
            Some(&other),
            "image/jpeg",
            JPEG,
            None,
        )
        .await;
        assert_eq!(
            (status, body["code"].as_str()),
            (StatusCode::FORBIDDEN, Some("forbidden"))
        );
    }

    #[tokio::test]
    async fn uploads_are_rate_limited_per_caller() {
        let t3 = FakeT3::default();
        let (app, _client, _dir) = worker_with(
            &t3,
            AttachmentRateLimiter::with_limits(2, Duration::from_secs(60)),
        )
        .await;
        let phone = format!(
            "Bearer {}",
            device_upload_token(KEY, "david-pixel").unwrap()
        );
        let own = format!("Bearer {}", machine_token(KEY, "david-server").unwrap());
        let path = "/v1/agents/t-direct/attachments?name=a.jpg";

        assert_eq!(
            post(&app, path, Some(&phone), "image/jpeg", JPEG, None)
                .await
                .0,
            StatusCode::CREATED
        );
        assert_eq!(
            post(&app, path, Some(&phone), "image/jpeg", JPEG, None)
                .await
                .0,
            StatusCode::CREATED
        );
        let (status, body) = post(&app, path, Some(&phone), "image/jpeg", JPEG, None).await;
        assert_eq!(
            (status, body["code"].as_str()),
            (StatusCode::TOO_MANY_REQUESTS, Some("rate_limited"))
        );
        // Another caller's bucket is independent.
        assert_eq!(
            post(&app, path, Some(&own), "image/jpeg", JPEG, None)
                .await
                .0,
            StatusCode::CREATED
        );
    }

    #[tokio::test]
    async fn prism_host_stages_on_local_machine_via_thread_route() {
        let t3 = FakeT3::default();
        let url = serve(t3.router()).await;
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        // An old row created via another T3's link (`environment_id != ""`),
        // whose thread runs on this prism host (`host = "david-mb"`).
        client
            .save_agent(&AgentRow {
                thread_id: "t-local-linked".into(),
                host: "david-mb".into(),
                client: "david-server".into(),
                environment_id: "env-mb".into(),
                state: "active".into(),
                ..AgentRow::default()
            })
            .await
            .unwrap();
        let cfg =
            Config::parse(&json!({"devices": {"david-pixel": {"key": "k"}}}).to_string()).unwrap();
        let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_node("david-mb")
            .with_config(Arc::new(cfg))
            .with_local_t3(
                "david-mb",
                HostT3 {
                    origin: url,
                    mcp_token: Some("t3-token".into()),
                    ..HostT3::default()
                },
            );
        let app = router(state);
        let phone = format!(
            "Bearer {}",
            device_upload_token(KEY, "david-pixel").unwrap()
        );
        let (status, body) = post(
            &app,
            "/v1/agents/t-local-linked/attachments?name=shot.png",
            Some(&phone),
            "image/png",
            PNG,
            None,
        )
        .await;
        assert_eq!(status, StatusCode::CREATED, "{body}");
        assert_eq!(
            verify_attachment_ref(
                KEY,
                "t-local-linked",
                body["attachment"]["id"].as_str().unwrap()
            )
            .as_deref(),
            Some("pending-1")
        );
    }
}
