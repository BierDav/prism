//! `POST /v1/agents/{id}/attachments`: an image the phone sends with a
//! follow-up to an agent (the screen as the owner sent it, a picture they
//! attached). The body is the image itself (`Content-Type` one of
//! [`TYPES`], at most [`MAX_BYTES`], `?name=` its file name); the worker
//! uploads it to the T3 the agent's thread runs on
//! (`t3_attachment_prepare_upload`, then the bytes to its signed upload
//! path) and answers `201 {"attachment": {id, name, mimeType, sizeBytes}}`.
//!
//! The image never goes into Rocky: the follow-up (`agent_messages`, through
//! the replica) carries only that reference (`rocky_prism::MessageAttachment`
//! in `settings`), and the worker that sends it hands it to
//! `t3_thread_send_attachments` (`agents.rs`). An upload stages bytes on T3
//! and attaches nothing by itself, so the phone's worker credential is
//! enough for it ([`SurfacePermission::DeviceUpload`]); what it is attached
//! to is decided by the follow-up the phone writes to its replica.
//!
//! A resend with the same `Idempotency-Key` gets the first answer again on
//! the same worker (`http::dedupe_replays`); one that reaches another pod
//! stages the image twice, which only the reference the phone keeps uses.
//!
//! [`SurfacePermission::DeviceUpload`]: crate::authorize::SurfacePermission::DeviceUpload

use crate::admin::error;
use crate::http::AppState;
use crate::t3::{T3Error, T3Hub};
use axum::{
    Json,
    body::Bytes,
    extract::{Path, Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

/// The images T3 takes as attachments.
pub(crate) const TYPES: [&str; 4] = ["image/jpeg", "image/png", "image/webp", "image/gif"];
/// The largest image accepted.
pub(crate) const MAX_BYTES: usize = 1024 * 1024;

#[derive(Deserialize)]
pub(crate) struct UploadQuery {
    #[serde(default)]
    name: String,
}

pub(crate) async fn upload(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Query(q): Query<UploadQuery>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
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
    let name: String = q
        .name
        .chars()
        .filter(|c| !c.is_control() && *c != '/' && *c != '\\')
        .take(100)
        .collect();
    let name = if name.trim().is_empty() {
        "image".to_string()
    } else {
        name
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
    // T3 takes an upload on the machine the worker calls: a thread reached
    // through another T3's link can't get it.
    if !agent.environment_id.is_empty() {
        return error(
            StatusCode::CONFLICT,
            "This agent's thread runs behind another T3's link; pictures can't be attached to it.",
            "linked",
        );
    }
    let hub = T3Hub::new(Arc::clone(&state.cfg), Arc::clone(&state.secrets));
    if let Ok(sessions) = state.client.list_t3_sessions().await {
        hub.load_paired_sessions(&sessions);
    }
    let size = body.len();
    match stage(&hub, &agent.client, &name, &mime, body.to_vec()).await {
        Ok(attachment_id) => (
            StatusCode::CREATED,
            Json(json!({"attachment": {
                "id": attachment_id,
                "name": name,
                "mimeType": mime,
                "sizeBytes": size,
            }})),
        )
            .into_response(),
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
    use crate::config::Config;
    use crate::http::router;
    use crate::telemetry::PASSWORD_SECRET;
    use crate::testutil::{FakeT3, serve};
    use axum::{Router, body::Body, http::Request};
    use data_encoding::BASE64;
    use rocky_prism::{AgentRow, PrismClient};
    use serde_json::Value;
    use tower::ServiceExt;

    async fn worker(t3: &FakeT3) -> (Router, Arc<PrismClient>, tempfile::TempDir) {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .unwrap(),
        );
        let url = serve(t3.router()).await;
        let cfg = Config::parse(
            &json!({"cluster_machine": "david-server",
                    "machines": {"david-server": {"t3_url": url}},
                    "telemetry_url": "http://127.0.0.1:1/write"})
            .to_string(),
        )
        .unwrap();
        for (thread, via) in [("t-direct", ""), ("t-linked", "env-other")] {
            client
                .save_agent(&AgentRow {
                    thread_id: thread.into(),
                    client: "david-server".into(),
                    environment_id: via.into(),
                    state: "active".into(),
                    ..AgentRow::default()
                })
                .await
                .unwrap();
        }
        let state = AppState::new(Arc::clone(&client), None)
            .with_secrets(Arc::new(|name: &str| match name {
                PASSWORD_SECRET => Some("phone-secret".into()),
                "T3_ACCESS_TOKEN" => Some("t3-token".into()),
                _ => None,
            }))
            .with_config(Arc::new(cfg));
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
    async fn the_phone_stages_a_picture_on_the_agents_t3() {
        let t3 = FakeT3::default();
        let (app, _client, _dir) = worker(&t3).await;
        let phone = format!("Basic {}", BASE64.encode(b"prism_phone:phone-secret"));
        let path = "/v1/agents/t-direct/attachments?name=Screenshot%201.jpg";

        let stage = || {
            post(
                &app,
                path,
                Some(&phone),
                "image/jpeg",
                b"jpeg bytes",
                Some("m1:picture:0"),
            )
        };
        let ((status, body), replay) = tokio::join!(stage(), stage());
        assert_eq!(status, StatusCode::CREATED, "{body}");
        assert_eq!(
            body["attachment"],
            json!({"id": "pending-1", "name": "Screenshot 1.jpg", "mimeType": "image/jpeg", "sizeBytes": 10})
        );
        assert_eq!(replay, (status, body));
        let uploads = t3.uploads.lock().unwrap().clone();
        assert_eq!(
            uploads,
            vec![(
                "pending-1".to_string(),
                "image/jpeg".to_string(),
                b"jpeg bytes".to_vec()
            )]
        );
        // Nothing is sent to the thread by an upload.
        assert!(t3.sends.lock().unwrap().is_empty());

        // Without the phone's credential, or with a wrong one: refused.
        assert_eq!(
            post(&app, path, None, "image/jpeg", b"x", None).await.0,
            StatusCode::UNAUTHORIZED
        );
        let wrong = format!("Basic {}", BASE64.encode(b"prism_phone:guess"));
        assert_eq!(
            post(&app, path, Some(&wrong), "image/jpeg", b"x", None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
        // Not an image T3 takes, empty, too large.
        assert_eq!(
            post(&app, path, Some(&phone), "application/pdf", b"x", None)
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
        let large = vec![0u8; MAX_BYTES + 1];
        assert_eq!(
            post(&app, path, Some(&phone), "image/png", &large, None)
                .await
                .0,
            StatusCode::BAD_REQUEST
        );
        // An unknown agent, and one behind another T3's link.
        let (status, _) = post(
            &app,
            "/v1/agents/t-gone/attachments",
            Some(&phone),
            "image/jpeg",
            b"x",
            None,
        )
        .await;
        assert_eq!(status, StatusCode::NOT_FOUND);
        let (status, body) = post(
            &app,
            "/v1/agents/t-linked/attachments",
            Some(&phone),
            "image/jpeg",
            b"x",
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
        let (status, _) = post(&app, path, Some(&phone), "image/jpeg", b"jpeg", None).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(t3.uploads.lock().unwrap().len(), 1);
    }
}
