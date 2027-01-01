//! Single-owner job routing and `/v1/device/api` dispatch.
//!
//! Each host keeps its own local SQLite database (`prism-state`). One host is
//! the configured owner (`PRISM_JOB_OWNER`, defaulting to `cfg.cluster_machine`
//! or this host itself) for single-owner workflows (alerts, subscriptions,
//! presence, calls, device API state). A non-owner host forwards
//! `POST /v1/device/api` to the owner's `prism_url` with loop protection and
//! preserves the caller's `Authorization` header.

use crate::admin::error;
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::client_api::DeviceApiRequest;
use crate::config::Config;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::State,
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use prism_state::{PrismClient, PrismError};
use serde_json::json;
use std::time::Duration;

const FORWARDED_HEADER: &str = "x-prism-forwarded";
const FORWARD_TIMEOUT: Duration = Duration::from_secs(35);

fn forward_http_client() -> reqwest::Client {
    reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(5))
        .timeout(FORWARD_TIMEOUT)
        .build()
        .expect("building owner forwarding HTTP client")
}

#[derive(Clone)]
pub(crate) struct Owner {
    local: bool,
    remote_url: Option<String>,
    http: reqwest::Client,
    require_import: bool,
}

impl Default for Owner {
    fn default() -> Self {
        Self {
            local: true,
            remote_url: None,
            http: forward_http_client(),
            require_import: false,
        }
    }
}

impl Owner {
    /// Determines whether this host (`node`) is the job owner and, if not, the
    /// owner's HTTP base URL for forwarding `/v1/device/api`.
    pub(crate) fn from_config(
        node: &str,
        cfg: &Config,
        env: impl Fn(&str) -> Option<String>,
    ) -> Self {
        let owner_machine = env("PRISM_JOB_OWNER")
            .map(|v| v.trim().to_string())
            .filter(|v| !v.is_empty())
            .unwrap_or_else(|| {
                if !cfg.cluster_machine.trim().is_empty() {
                    cfg.cluster_machine.trim().to_string()
                } else {
                    node.to_string()
                }
            });
        let local = owner_machine.eq_ignore_ascii_case(node);
        let remote_url = if local {
            None
        } else {
            env("PRISM_OWNER_URL")
                .map(|v| v.trim().trim_end_matches('/').to_string())
                .filter(|v| !v.is_empty())
                .or_else(|| {
                    cfg.machines
                        .get(&owner_machine)
                        .map(|m| m.prism_url.trim().trim_end_matches('/').to_string())
                        .filter(|v| !v.is_empty())
                })
        };
        let require_import = env("PRISM_REQUIRE_IMPORT").is_some_and(|v| {
            matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes")
        });
        Self {
            local,
            remote_url,
            http: forward_http_client(),
            require_import,
        }
    }

    pub(crate) fn is_local(&self) -> bool {
        self.local
    }

    pub(crate) fn remote_url(&self) -> Option<&str> {
        self.remote_url.as_deref()
    }

    /// Empty-DB migration guard: when `PRISM_REQUIRE_IMPORT` is enabled, refuse
    /// to start background jobs until the local SQLite database carries the
    /// `imported` marker in `local_metadata`.
    pub(crate) async fn ready_for_jobs(&self, client: &PrismClient) -> Result<bool, PrismError> {
        if !self.require_import {
            return Ok(true);
        }
        client.import_complete().await
    }
}

/// `POST /v1/device/api`: authenticated device/host Prism API gateway.
///
/// Always derives the caller's identity from the verified `DeviceIdentity` or
/// `MachineIdentity` extension set by `authorize.rs` (`Permission::Mcp`), never
/// from the request body.
pub(crate) async fn device_api(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let caller = match (device, machine) {
        (Some(Extension(DeviceIdentity(name))), _) => name,
        (_, Some(Extension(MachineIdentity(name)))) => name,
        (None, None) => {
            return error(
                StatusCode::UNAUTHORIZED,
                "A verified device or dev-host token is required.",
                "unauthorized",
            );
        }
    };

    if !state.owner.is_local() {
        return forward_to_owner(&state, &headers, body).await;
    }

    if !matches!(state.owner.ready_for_jobs(&state.client).await, Ok(true)) {
        return error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Owner state import is incomplete.",
            "unavailable",
        );
    }

    let req: DeviceApiRequest = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(err) => {
            return error(
                StatusCode::BAD_REQUEST,
                format!("Invalid device API request JSON: {err}"),
                "invalid",
            );
        }
    };

    let answer = crate::client_api::call(&state, &caller, req).await;
    (StatusCode::OK, Json(answer)).into_response()
}

async fn forward_to_owner(state: &AppState, headers: &HeaderMap, body: Bytes) -> Response {
    if headers.contains_key(FORWARDED_HEADER) {
        return error(
            StatusCode::BAD_GATEWAY,
            "Device API forwarding loop detected.",
            "loop",
        );
    }
    let Some(base) = state.owner.remote_url() else {
        return error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Owner host URL is not configured.",
            "unavailable",
        );
    };
    let mut out = state
        .owner
        .http
        .post(format!("{base}/v1/device/api"))
        .header(header::CONTENT_TYPE, "application/json")
        .header(FORWARDED_HEADER, "1")
        .body(body);
    if let Some(auth) = headers.get(header::AUTHORIZATION) {
        out = out.header(header::AUTHORIZATION, auth);
    }
    match out.send().await {
        Ok(resp) => {
            let status =
                StatusCode::from_u16(resp.status().as_u16()).unwrap_or(StatusCode::BAD_GATEWAY);
            let bytes = resp.bytes().await.unwrap_or_default();
            (status, [(header::CONTENT_TYPE, "application/json")], bytes).into_response()
        }
        Err(err) => {
            eprintln!("prism-worker: forwarding /v1/device/api to {base} failed: {err}");
            (
                StatusCode::BAD_GATEWAY,
                Json(json!({
                    "error": "Owner host is unreachable.",
                    "code": "unavailable",
                })),
            )
                .into_response()
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::{device_upload_token, machine_token};
    use crate::client_api::DeviceApiResponse;
    use crate::http::api_routes;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use std::sync::Arc;
    use tower::ServiceExt;

    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    fn env<'a>(vars: &'a [(&'a str, &'a str)]) -> impl Fn(&str) -> Option<String> + 'a {
        move |k| vars.iter().find(|(n, _)| *n == k).map(|(_, v)| (*v).into())
    }

    #[tokio::test]
    async fn local_device_api_uses_verified_device_identity_and_rejects_unauthenticated() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let cfg = Arc::new(
            Config::parse(
                &json!({
                    "cluster_machine": "demo-server",
                    "machines": {"demo-server": {}},
                    "devices": {"demo-pixel": {}},
                })
                .to_string(),
            )
            .expect("cfg"),
        );
        let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_node("demo-server")
            .with_config(Arc::clone(&cfg));
        state.owner = Owner::from_config("demo-server", &cfg, env(&[]));
        assert!(state.owner.is_local());

        let app = api_routes(state);
        let phone = device_upload_token(KEY, "demo-pixel").expect("token");
        let stranger = device_upload_token(KEY, "stranger").expect("token");

        // Unauthenticated -> 401; unconfigured device -> 403.
        for (auth, want) in [
            (None, StatusCode::UNAUTHORIZED),
            (Some(stranger.as_str()), StatusCode::FORBIDDEN),
        ] {
            let mut req = Request::builder()
                .method("POST")
                .uri("/v1/device/api")
                .header("content-type", "application/json");
            if let Some(t) = auth {
                req = req.header("authorization", format!("Bearer {t}"));
            }
            let res = app
                .clone()
                .oneshot(
                    req.body(Body::from(
                        json!({"method": "GET", "path": "/v1/health"}).to_string(),
                    ))
                    .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(res.status(), want);
        }

        // Valid device token writes presence under its verified identity even if
        // the request tries to pass another device field.
        let body = json!({
            "method": "PUT",
            "path": "/v1/presence",
            "device": "spoofed-device",
            "body": json!({"present": true, "reason": "active"}).to_string(),
        });
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/device/api")
                    .header("authorization", format!("Bearer {phone}"))
                    .header("content-type", "application/json")
                    .body(Body::from(body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        let answer: DeviceApiResponse = serde_json::from_slice(&bytes).expect("response");
        assert_eq!(answer.status, 200);
        let rows = client.list_presence().await.expect("presence");
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].device, "demo-pixel");
    }

    #[tokio::test]
    async fn non_owner_forwards_to_owner_and_blocks_forwarding_loops() {
        let dir = tempfile::tempdir().expect("tempdir");
        let owner_client = Arc::new(
            PrismClient::open_or_create(dir.path().join("owner").display().to_string(), None)
                .await
                .expect("open owner"),
        );
        let follower_client = Arc::new(
            PrismClient::open_or_create(dir.path().join("follower").display().to_string(), None)
                .await
                .expect("open follower"),
        );

        let base_cfg = Arc::new(
            Config::parse(
                &json!({
                    "cluster_machine": "demo-server",
                    "machines": {"demo-server": {}},
                    "devices": {"demo-pixel": {}},
                    "dev_hosts": {"demo-mb": "100.64.0.2"},
                })
                .to_string(),
            )
            .expect("cfg"),
        );
        let mut owner_state = AppState::new(Arc::clone(&owner_client), Some(KEY.to_vec()))
            .with_node("demo-server")
            .with_config(Arc::clone(&base_cfg));
        owner_state.owner = Owner::from_config("demo-server", &base_cfg, env(&[]));
        let owner_url = crate::testutil::serve(api_routes(owner_state)).await;

        let follower_cfg = Arc::new(
            Config::parse(
                &json!({
                    "cluster_machine": "demo-server",
                    "devices": {"demo-pixel": {}},
                    "dev_hosts": {"demo-mb": "100.64.0.2"},
                    "machines": {"demo-server": {"prism_url": owner_url}},
                })
                .to_string(),
            )
            .expect("follower cfg"),
        );
        let mut follower_state = AppState::new(Arc::clone(&follower_client), Some(KEY.to_vec()))
            .with_node("demo-mb")
            .with_config(Arc::clone(&follower_cfg));
        follower_state.owner = Owner::from_config("demo-mb", &follower_cfg, env(&[]));
        assert!(!follower_state.owner.is_local());
        assert_eq!(follower_state.owner.remote_url(), Some(owner_url.as_str()));

        let follower_app = api_routes(follower_state);
        let phone = device_upload_token(KEY, "demo-pixel").expect("token");
        let dev = machine_token(KEY, "demo-mb").expect("machine token");

        // Forwarded call executes on the owner and writes to the owner's DB.
        let body = json!({
            "method": "PUT",
            "path": "/v1/presence",
            "body": json!({"present": true, "reason": "forwarded"}).to_string(),
        });
        let res = follower_app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/device/api")
                    .header("authorization", format!("Bearer {phone}"))
                    .header("content-type", "application/json")
                    .body(Body::from(body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        let answer: DeviceApiResponse = serde_json::from_slice(&bytes).expect("answer");
        assert_eq!(answer.status, 200);
        assert_eq!(owner_client.list_presence().await.unwrap().len(), 1);
        assert!(follower_client.list_presence().await.unwrap().is_empty());

        // Loop guard: a request that already carries X-Prism-Forwarded is refused.
        let res = follower_app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/device/api")
                    .header("authorization", format!("Bearer {dev}"))
                    .header("content-type", "application/json")
                    .header(FORWARDED_HEADER, "1")
                    .body(Body::from(
                        json!({"method": "GET", "path": "/v1/health"}).to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::BAD_GATEWAY);
    }

    #[tokio::test]
    async fn require_import_blocks_jobs_until_local_db_is_marked_imported() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let cfg = Config::default();

        let default_owner = Owner::from_config("demo-server", &cfg, env(&[]));
        assert!(default_owner.ready_for_jobs(&client).await.unwrap());

        let guarded =
            Owner::from_config("demo-server", &cfg, env(&[("PRISM_REQUIRE_IMPORT", "1")]));
        assert!(!guarded.ready_for_jobs(&client).await.unwrap());

        client.mark_import_complete().await.expect("mark imported");
        assert!(guarded.ready_for_jobs(&client).await.unwrap());
    }
}
