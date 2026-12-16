//! The loopback HTTP API: each allowed request (`routes.rs`) goes to the
//! replica as the apps' `Replica.call` (rocky-prism-ffi), and its status and
//! JSON come back as they are.
//!
//! Loopback alone doesn't keep the Kindle's own web browser out: a page it
//! opens could post to 127.0.0.1 (cross-site, or by DNS rebinding to a name
//! of its own). So every request must carry [`CLIENT_HEADER`], which a page
//! can't send to another origin without a CORS preflight this server never
//! answers, and a `Host` that names loopback.

use crate::config::Config;
use crate::routes;
use axum::Router;
use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, State};
use axum::http::{HeaderMap, Method, StatusCode, Uri, header};
use axum::response::{IntoResponse, Response};
use rocky_prism_ffi::{ApiRequest, Replica};
use serde_json::json;
use std::sync::{Arc, RwLock};

/// The header the KOReader plugin sends with every request.
pub const CLIENT_HEADER: &str = "x-prism-client";
/// The largest request body: a question's answers or a follow-up (at most
/// 10,000 characters) with room to spare.
const BODY_LIMIT: usize = 64 * 1024;

pub struct App {
    device: String,
    cluster_machine: String,
    prism_url: String,
    replica: RwLock<Option<Arc<Replica>>>,
    starting_error: RwLock<String>,
}

impl App {
    pub fn new(config: &Config) -> App {
        App {
            device: config.device.clone(),
            cluster_machine: config.cluster_machine.clone(),
            prism_url: config.prism_url.clone(),
            replica: RwLock::new(None),
            starting_error: RwLock::new(String::new()),
        }
    }

    pub fn replica(&self) -> Option<Arc<Replica>> {
        self.replica
            .read()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone()
    }

    pub fn set_replica(&self, replica: Arc<Replica>) {
        *self
            .replica
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = Some(replica);
    }

    pub fn set_starting_error(&self, err: String) {
        *self
            .starting_error
            .write()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = err;
    }

    fn starting_error(&self) -> String {
        self.starting_error
            .read()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone()
    }
}

pub fn router(app: Arc<App>) -> Router {
    Router::new()
        .fallback(handle)
        .layer(DefaultBodyLimit::max(BODY_LIMIT))
        .with_state(app)
}

async fn handle(
    State(app): State<Arc<App>>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !headers.contains_key(CLIENT_HEADER) || !loopback_host(&headers) {
        return error(
            StatusCode::FORBIDDEN,
            "unauthorized",
            "not from the e-reader's Prism client",
        );
    }
    let path = uri
        .path_and_query()
        .map(|p| p.as_str().to_owned())
        .unwrap_or_else(|| uri.path().to_owned());
    if !routes::allowed(method.as_str(), &path) {
        return error(
            StatusCode::NOT_FOUND,
            "not_found",
            "the e-reader doesn't serve this",
        );
    }
    let body = match std::str::from_utf8(&body) {
        Ok("") => None,
        Ok(text) => Some(text.to_owned()),
        Err(_) => return error(StatusCode::BAD_REQUEST, "invalid", "the body is not UTF-8"),
    };
    let Some(replica) = app.replica() else {
        let detail = app.starting_error();
        let text = if detail.is_empty() {
            "Prism is starting".to_owned()
        } else {
            format!("Prism is starting: {detail}")
        };
        return error(StatusCode::SERVICE_UNAVAILABLE, "unavailable", &text);
    };
    let response = replica
        .call(ApiRequest {
            method: method.as_str().to_owned(),
            path,
            body,
            device: app.device.clone(),
            cluster_machine: app.cluster_machine.clone(),
            wait_seconds: 20,
            prism_url: app.prism_url.clone(),
        })
        .await;
    let status = u16::try_from(response.status)
        .ok()
        .and_then(|status| StatusCode::from_u16(status).ok())
        .unwrap_or(StatusCode::BAD_GATEWAY);
    json_response(status, response.body)
}

/// `Host` is 127.0.0.1, ::1 or localhost, with any port.
fn loopback_host(headers: &HeaderMap) -> bool {
    let Some(host) = headers.get(header::HOST).and_then(|h| h.to_str().ok()) else {
        return false;
    };
    let name = match host.strip_prefix('[') {
        Some(rest) => rest.split(']').next().unwrap_or_default(),
        None => host.rsplit_once(':').map_or(host, |(name, _)| name),
    };
    matches!(name, "127.0.0.1" | "::1" | "localhost")
}

fn error(status: StatusCode, code: &str, text: &str) -> Response {
    json_response(status, json!({"error": text, "code": code}).to_string())
}

fn json_response(status: StatusCode, body: String) -> Response {
    (status, [(header::CONTENT_TYPE, "application/json")], body).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::Body;
    use axum::http::Request;
    use tower::ServiceExt as _;

    fn app() -> Arc<App> {
        let config =
            Config::parse(r#"{"device": "david-eb", "directory": "d", "provisioningFile": "p"}"#)
                .unwrap();
        Arc::new(App::new(&config))
    }

    async fn send(app: Arc<App>, request: Request<Body>) -> (StatusCode, serde_json::Value) {
        let response = router(app).oneshot(request).await.unwrap();
        let status = response.status();
        let body = axum::body::to_bytes(response.into_body(), BODY_LIMIT)
            .await
            .unwrap();
        (status, serde_json::from_slice(&body).unwrap())
    }

    fn get(path: &str) -> axum::http::request::Builder {
        Request::get(path).header(header::HOST, "127.0.0.1:7413")
    }

    #[tokio::test]
    async fn refuses_a_request_without_the_client_header() {
        let (status, body) = send(app(), get("/v1/health").body(Body::empty()).unwrap()).await;
        assert_eq!(status, StatusCode::FORBIDDEN);
        assert_eq!(body["code"], "unauthorized");
    }

    #[tokio::test]
    async fn refuses_a_host_that_is_not_loopback() {
        let request = Request::get("/v1/health")
            .header(header::HOST, "evil.example:7413")
            .header(CLIENT_HEADER, "koreader")
            .body(Body::empty())
            .unwrap();
        let (status, _) = send(app(), request).await;
        assert_eq!(status, StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn refuses_routes_it_doesnt_serve() {
        let request = Request::post("/v1/approvals/x/answer")
            .header(header::HOST, "localhost:7413")
            .header(CLIENT_HEADER, "koreader")
            .body(Body::from("{}"))
            .unwrap();
        let (status, _) = send(app(), request).await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn answers_503_until_the_replica_opens() {
        let app = app();
        app.set_starting_error("no network".into());
        let request = get("/v1/alerts")
            .header(CLIENT_HEADER, "koreader")
            .body(Body::empty())
            .unwrap();
        let (status, body) = send(app, request).await;
        assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(body["error"], "Prism is starting: no network");
    }

    #[tokio::test]
    async fn answers_from_the_replica() {
        let dir = tempfile::tempdir().unwrap();
        let replica =
            rocky_prism_ffi::open_replica(dir.path().join("rocky").display().to_string(), false)
                .await
                .unwrap();
        let app = app();
        app.set_replica(Arc::clone(&replica));
        let request = get("/v1/alerts")
            .header(CLIENT_HEADER, "koreader")
            .body(Body::empty())
            .unwrap();
        let (status, body) = send(Arc::clone(&app), request).await;
        assert_eq!(status, StatusCode::OK, "{body}");
        assert!(body["alerts"].is_array(), "{body}");
        replica.shutdown().await.unwrap();
    }

    #[test]
    fn knows_loopback_hosts() {
        let host = |value: &str| {
            let mut headers = HeaderMap::new();
            headers.insert(header::HOST, value.parse().unwrap());
            loopback_host(&headers)
        };
        assert!(host("127.0.0.1:7413"));
        assert!(host("localhost"));
        assert!(host("[::1]:7413"));
        assert!(!host("127.0.0.1.evil.example:7413"));
        assert!(!host("david-eb.netbird.cloud:7413"));
    }
}
