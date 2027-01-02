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
use crate::client_api::{CallerKind, DeviceApiRequest};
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
#[cfg(test)]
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
    let (caller, kind) = match (device, machine) {
        (Some(Extension(DeviceIdentity(name))), _) => (name, CallerKind::Device),
        (_, Some(Extension(MachineIdentity(name)))) => (name, CallerKind::Machine),
        (None, None) => {
            return error(
                StatusCode::UNAUTHORIZED,
                "A verified device or dev-host token is required.",
                "unauthorized",
            );
        }
    };

    if !state.owner.is_local() {
        return forward(
            &state,
            axum::http::Method::POST,
            "/v1/device/api",
            &headers,
            body,
        )
        .await;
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

    let answer = crate::client_api::call(&state, &caller, kind, req).await;
    (StatusCode::OK, Json(answer)).into_response()
}

/// Internal synchronization goes only to the configured owner, without
/// proxies or redirects. Callers supply a fixed route and a bounded timeout.
pub(crate) fn host_request(
    state: &AppState,
    method: reqwest::Method,
    path: &str,
) -> Option<reqwest::RequestBuilder> {
    let base = state.owner.remote_url()?;
    let token = crate::auth::host_sync_token(state.event_key.as_deref()?, &state.node)?;
    Some(
        state
            .owner
            .http
            .request(method, format!("{base}{path}"))
            .bearer_auth(token),
    )
}

/// Only explicitly shared routes use the owner. Direct T3 operations,
/// encrypted settings, telemetry and attachment uploads stay on this host.
pub(crate) fn shared_route(route: &str) -> bool {
    matches!(
        route,
        "/v1/events"
            | "/v1/notify"
            | "/v1/memories"
            | "/v1/memories/{key}"
            | "/v1/threads/{id}/status"
            | "/v1/threads/{id}/reports"
            | "/v1/spaces"
            | "/v1/spaces/{id}"
            | "/v1/spaces/{id}/suspend"
            | "/v1/spaces/{id}/wake"
            | "/v1/spaces/{id}/threads"
            | "/v1/spaces/{id}/threads/{thread}"
            | "/v1/live/watches"
            | "/v1/live/watches/{id}"
            | "/v1/live/inbox"
            | "/v1/live/inbox/ack"
    )
}

pub(crate) async fn forward_shared(state: &AppState, request: axum::extract::Request) -> Response {
    let (parts, body) = request.into_parts();
    let path = parts.uri.path_and_query().map_or("/", |p| p.as_str());
    let Ok(body) = axum::body::to_bytes(body, 2 << 20).await else {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "Could not read the shared request body.",
            "invalid",
        );
    };
    forward(state, parts.method, path, &parts.headers, body).await
}

pub(crate) async fn forward(
    state: &AppState,
    method: axum::http::Method,
    path: &str,
    headers: &HeaderMap,
    body: Bytes,
) -> Response {
    if headers.contains_key(FORWARDED_HEADER) {
        return error(
            StatusCode::BAD_GATEWAY,
            "Owner forwarding loop detected.",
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
        .request(method, format!("{base}{path}"))
        .header(FORWARDED_HEADER, "1")
        .body(body);
    // Reauthenticate at the owner and keep the original replay scope. Never
    // forward arbitrary hop-by-hop headers or a caller-provided destination.
    for name in [
        "authorization",
        "content-type",
        "accept",
        "idempotency-key",
        "x-prism-agent",
        "mcp-protocol-version",
        "mcp-method",
        "mcp-name",
    ] {
        if let Some(value) = headers.get(name) {
            out = out.header(name, value);
        }
    }
    let Ok(response) = out.send().await else {
        return error(
            StatusCode::BAD_GATEWAY,
            "Owner host is unreachable.",
            "unavailable",
        );
    };
    let mut result = Response::builder().status(response.status());
    for name in [
        header::CONTENT_TYPE,
        header::RETRY_AFTER,
        header::CACHE_CONTROL,
    ] {
        if let Some(value) = response.headers().get(&name) {
            result = result.header(name, value);
        }
    }
    let Ok(bytes) = response.bytes().await else {
        return error(
            StatusCode::BAD_GATEWAY,
            "The owner response was interrupted.",
            "unknown",
        );
    };
    result
        .body(axum::body::Body::from(bytes))
        .expect("valid owner response headers")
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

        // The owner derives approval authority from the verified token, even
        // when a forwarded request claims a device identity in its payload.
        for (method, path) in [
            ("POST", "/v1/subscriptions/actions/decide"),
            ("PUT", "/v1/subscriptions/example/access"),
        ] {
            for (token, expected) in [(&dev, 403), (&phone, 400)] {
                let request = Request::post("/v1/device/api")
                    .header("authorization", format!("Bearer {token}"))
                    .header("content-type", "application/json")
                    .body(Body::from(
                        json!({
                            "method": method, "path": path, "device": "demo-pixel",
                            "kind": "Device", "body": "{}"
                        })
                        .to_string(),
                    ))
                    .unwrap();
                let res = follower_app.clone().oneshot(request).await.unwrap();
                assert_eq!(res.status(), StatusCode::OK);
                let bytes = res.into_body().collect().await.unwrap().to_bytes();
                let answer: DeviceApiResponse = serde_json::from_slice(&bytes).unwrap();
                assert_eq!(answer.status, expected, "{path}");
            }
        }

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

        // The machine API and MCP share the same authoritative memory store.
        let memory_request = |method: &str, path: &str, body: String| {
            Request::builder()
                .method(method)
                .uri(path)
                .header("authorization", format!("Bearer {dev}"))
                .header("content-type", "application/json")
                .body(Body::from(body))
                .unwrap()
        };
        let res = follower_app
            .clone()
            .oneshot(memory_request(
                "PUT",
                "/v1/memories/demo.owner",
                json!({"content":"Owner routing check"}).to_string(),
            ))
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::CREATED);
        assert!(
            owner_client
                .get_memory("demo.owner")
                .await
                .unwrap()
                .is_some()
        );
        assert!(
            follower_client
                .get_memory("demo.owner")
                .await
                .unwrap()
                .is_none()
        );
        let res = follower_app.clone().oneshot(memory_request("POST", "/mcp",
            json!({"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"memory_get","arguments":{"key":"demo.owner"}}}).to_string())).await.unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        assert!(String::from_utf8_lossy(&bytes).contains("Owner routing check"));
        for _ in 0..2 {
            let mut req = memory_request(
                "POST",
                "/v1/notify",
                json!({"title":"Routing test","body":"Only once","id":"owner-test"}).to_string(),
            );
            req.headers_mut()
                .insert("idempotency-key", "owner-test".parse().unwrap());
            let res = follower_app.clone().oneshot(req).await.unwrap();
            assert_eq!(res.status(), StatusCode::ACCEPTED);
        }
        assert_eq!(
            owner_client.subscription_events(0, 10).await.unwrap().len(),
            1
        );
        assert!(
            follower_client
                .subscription_events(0, 10)
                .await
                .unwrap()
                .is_empty()
        );

        // Spaces created through another host appear in the same store the apps read.
        let res = follower_app
            .clone()
            .oneshot(memory_request(
                "POST",
                "/v1/spaces",
                json!({"id":"sp-demo","name":"demo"}).to_string(),
            ))
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::CREATED);
        let space = owner_client.get_space("sp-demo").await.unwrap().unwrap();
        assert_eq!(space.host, "demo-mb");
        assert!(
            follower_client
                .get_space("sp-demo")
                .await
                .unwrap()
                .is_none()
        );
        let res = follower_app
            .clone()
            .oneshot(memory_request("GET", "/v1/spaces/sp-demo", String::new()))
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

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
