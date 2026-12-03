use crate::admin::error;
use crate::authorize::PROXY_TOKEN_SECRET;
use crate::http::AppState;
use crate::net::{local_networks, on_network, public};
use axum::{
    Json,
    body::Bytes,
    extract::State,
    http::{HeaderName, HeaderValue, Method, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::net::{IpAddr, SocketAddr};
use std::time::Duration;
use url::{Host, Url};

pub(crate) const MAX_REQUEST_BYTES: usize = 256 << 10;
const MAX_RESPONSE_BYTES: usize = 2 << 20;
const TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct IntegrationConfig {
    pub name: String,
    pub allowed_hosts: Vec<String>,
    pub auth_header_name: String,
    /// Name read by the Worker's secret resolver. The value is the complete header value.
    pub secret_ref: String,
}

pub(crate) fn validate_integrations(integrations: &[IntegrationConfig]) -> Result<(), String> {
    let mut names = BTreeSet::new();
    for integration in integrations {
        if integration.name.trim().is_empty() || !names.insert(&integration.name) {
            return Err("proxy_integrations must have unique, nonempty names".into());
        }
        if integration.allowed_hosts.is_empty()
            || integration
                .allowed_hosts
                .iter()
                .any(|host| parse_host(host).is_none())
        {
            return Err(
                "proxy_integrations.allowed_hosts must contain exact hostnames or IP literals"
                    .into(),
            );
        }
        if integration.credential_header().is_none() {
            return Err("proxy_integrations.auth_header_name must be an application header".into());
        }
        if integration.secret_ref.is_empty()
            || !integration
                .secret_ref
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'_')
            || integration.secret_ref == PROXY_TOKEN_SECRET
        {
            return Err("proxy_integrations.secret_ref must name an upstream secret".into());
        }
    }
    Ok(())
}

impl IntegrationConfig {
    fn credential_header(&self) -> Option<HeaderName> {
        let header = HeaderName::from_bytes(self.auth_header_name.as_bytes()).ok()?;
        let name = header.as_str();
        (!matches!(
            name,
            "accept"
                | "accept-encoding"
                | "connection"
                | "content-encoding"
                | "content-length"
                | "content-type"
                | "expect"
                | "forwarded"
                | "host"
                | "keep-alive"
                | "te"
                | "trailer"
                | "transfer-encoding"
                | "upgrade"
                | "via"
        ) && !name.starts_with("proxy-")
            && !name.starts_with("x-forwarded-"))
        .then_some(header)
    }
}

fn parse_host(raw: &str) -> Option<Host<String>> {
    // Config accepts unbracketed IPv6 literals as well.
    if let Ok(ip) = raw.parse::<IpAddr>() {
        return Some(match ip {
            IpAddr::V4(ip) => Host::Ipv4(ip),
            IpAddr::V6(ip) => Host::Ipv6(ip),
        });
    }
    if raw.contains(['%', '@', '/', '\\', '?', '#']) {
        return None;
    }
    let host = Host::parse(raw).ok()?;
    if let Host::Domain(name) = &host {
        for label in name.split('.') {
            if label.is_empty()
                || label.len() > 63
                || label.starts_with('-')
                || label.ends_with('-')
                || !label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
            {
                return None;
            }
        }
    }
    Some(host)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct FetchRequest {
    integration: String,
    url: String,
    method: Option<String>,
    body: Option<String>,
    accept: Option<String>,
    content_type: Option<String>,
}

#[derive(Debug, PartialEq, Eq, Serialize)]
struct FetchResponse {
    status: u16,
    body: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ProxyError {
    InvalidRequest,
    ScopeDenied,
    UnknownIntegration,
    HostDenied,
    CredentialUnavailable,
    ResolutionFailed,
    Redirect,
    Upstream,
    Timeout,
}

impl IntoResponse for ProxyError {
    fn into_response(self) -> Response {
        use ProxyError::*;
        let (status, message, code) = match self {
            InvalidRequest => (
                StatusCode::BAD_REQUEST,
                "Invalid proxy request.",
                "invalid_request",
            ),
            ScopeDenied => (
                StatusCode::FORBIDDEN,
                "The run does not have scope for this integration.",
                "forbidden",
            ),
            UnknownIntegration => (
                StatusCode::NOT_FOUND,
                "Unknown integration.",
                "unknown_integration",
            ),
            HostDenied => (
                StatusCode::FORBIDDEN,
                "The destination is outside the integration's allowlist.",
                "host_denied",
            ),
            CredentialUnavailable => (
                StatusCode::SERVICE_UNAVAILABLE,
                "The integration credential is unavailable.",
                "credential_unavailable",
            ),
            ResolutionFailed => (
                StatusCode::BAD_GATEWAY,
                "The integration host could not be resolved.",
                "resolution_failed",
            ),
            Redirect => (
                StatusCode::BAD_GATEWAY,
                "The integration returned a redirect.",
                "redirect",
            ),
            Upstream => (
                StatusCode::BAD_GATEWAY,
                "The integration request failed.",
                "upstream_failed",
            ),
            Timeout => (
                StatusCode::GATEWAY_TIMEOUT,
                "The integration request timed out.",
                "timed_out",
            ),
        };
        error(status, message, code)
    }
}

pub(crate) async fn post_fetch(State(state): State<AppState>, body: Bytes) -> Response {
    // Decode manually so validation errors cannot echo caller-supplied values.
    let Ok(req) = serde_json::from_slice::<FetchRequest>(&body) else {
        return ProxyError::InvalidRequest.into_response();
    };
    match tokio::time::timeout(TIMEOUT, fetch(&state, req)).await {
        Ok(Ok(response)) => ([(header::CACHE_CONTROL, "no-store")], Json(response)).into_response(),
        Ok(Err(err)) => err.into_response(),
        Err(_) => ProxyError::Timeout.into_response(),
    }
}

fn assert_host_allowed(
    url: &Url,
    integration: &IntegrationConfig,
) -> Result<Host<String>, ProxyError> {
    if url.scheme() != "https"
        || url.port_or_known_default() != Some(443)
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
    {
        return Err(ProxyError::InvalidRequest);
    }
    let host = url.host().ok_or(ProxyError::InvalidRequest)?.to_owned();
    if integration
        .allowed_hosts
        .iter()
        .filter_map(|host| parse_host(host))
        .any(|allowed| host == allowed)
    {
        return Ok(host);
    }
    Err(ProxyError::HostDenied)
}

fn assert_public_addresses(addresses: &[SocketAddr]) -> Result<(), ProxyError> {
    if addresses.is_empty() {
        return Err(ProxyError::ResolutionFailed);
    }
    let local = local_networks().map_err(|_| ProxyError::ResolutionFailed)?;
    if addresses.iter().any(|address| {
        let ip = address.ip().to_canonical();
        let outside_global_unicast =
            matches!(ip, IpAddr::V6(v6) if v6.segments()[0] & 0xe000 != 0x2000);
        outside_global_unicast
            || !public(ip)
            || local
                .iter()
                .any(|&(address, mask)| on_network(ip, address, mask))
    }) {
        return Err(ProxyError::HostDenied);
    }
    Ok(())
}

async fn checked_addresses(host: &Host<String>) -> Result<Vec<SocketAddr>, ProxyError> {
    match host {
        // Literal addresses have already matched an exact allowlist entry.
        Host::Ipv4(ip) => Ok(vec![SocketAddr::new((*ip).into(), 443)]),
        Host::Ipv6(ip) => Ok(vec![SocketAddr::new((*ip).into(), 443)]),
        Host::Domain(name) => {
            // An absolute name avoids resolver search domains.
            let addresses: Vec<_> = tokio::net::lookup_host((format!("{name}."), 443))
                .await
                .map_err(|_| ProxyError::ResolutionFailed)?
                .collect();
            assert_public_addresses(&addresses)?;
            Ok(addresses)
        }
    }
}

fn upstream_client(host: &str, addresses: &[SocketAddr]) -> reqwest::ClientBuilder {
    // Pin DNS answers through connection setup while keeping the URL hostname for TLS.
    reqwest::Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .retry(reqwest::retry::never())
        .resolve_to_addrs(host, addresses)
        .connect_timeout(Duration::from_secs(5))
}

async fn fetch(state: &AppState, req: FetchRequest) -> Result<FetchResponse, ProxyError> {
    let run = state.tool_run.as_deref();
    if run.is_some_and(|run| !run.allows_integration(&req.integration)) {
        return Err(ProxyError::ScopeDenied);
    }
    let integration = state
        .cfg
        .proxy_integrations
        .iter()
        .find(|integration| integration.name == req.integration)
        .ok_or(ProxyError::UnknownIntegration)?;
    let url = Url::parse(&req.url).map_err(|_| ProxyError::InvalidRequest)?;
    let host = assert_host_allowed(&url, integration)?;
    let method = Method::from_bytes(req.method.as_deref().unwrap_or("GET").as_bytes())
        .map_err(|_| ProxyError::InvalidRequest)?;
    if !matches!(
        method,
        Method::GET
            | Method::HEAD
            | Method::POST
            | Method::PUT
            | Method::PATCH
            | Method::DELETE
            | Method::OPTIONS
    ) {
        return Err(ProxyError::InvalidRequest);
    }
    let addresses = checked_addresses(&host).await?;
    let http = upstream_client(
        url.host_str().ok_or(ProxyError::InvalidRequest)?,
        &addresses,
    )
    .https_only(true)
    .build()
    .map_err(|_| ProxyError::Upstream)?;
    let mut request = http.request(method.clone(), url);
    if let Some(accept) = req.accept {
        request = request.header(header::ACCEPT, accept);
    }
    if let Some(content_type) = req.content_type {
        request = request.header(header::CONTENT_TYPE, content_type);
    }
    if let Some(body) = req.body {
        request = request.body(body);
    }

    let mut request = request.build().map_err(|_| ProxyError::InvalidRequest)?;
    let name = integration
        .credential_header()
        .ok_or(ProxyError::CredentialUnavailable)?;
    let secret = (state.secrets)(&integration.secret_ref)
        .filter(|value| !value.trim().is_empty())
        .ok_or(ProxyError::CredentialUnavailable)?;
    let secret = secret.trim_matches([' ', '\t']);
    let mut credential =
        HeaderValue::from_str(&secret).map_err(|_| ProxyError::CredentialUnavailable)?;
    credential.set_sensitive(true);
    request.headers_mut().insert(name, credential);

    // Count before sending because an upstream timeout can leave the outcome unknown.
    if run.is_some_and(|run| !run.begin_proxy_request(&method)) {
        return Err(ProxyError::ScopeDenied);
    }
    let response = http
        .execute(request)
        .await
        .map_err(|_| ProxyError::Upstream)?;
    read_response(response, secret).await
}

async fn read_response(
    mut response: reqwest::Response,
    secret: &str,
) -> Result<FetchResponse, ProxyError> {
    let status = response.status();
    if status.is_redirection() {
        return Err(ProxyError::Redirect);
    }
    if !status.is_success() || response.headers().contains_key(header::CONTENT_ENCODING) {
        return Err(ProxyError::Upstream);
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| ProxyError::Upstream)? {
        if chunk.len() > MAX_RESPONSE_BYTES - body.len() {
            return Err(ProxyError::Upstream);
        }
        body.extend_from_slice(&chunk);
    }
    let body = String::from_utf8(body).map_err(|_| ProxyError::Upstream)?;
    // Refuse verbatim and JSON-escaped credential echoes.
    let echoed = |value: &str| {
        if body.contains(value) {
            return true;
        }
        let escaped = serde_json::Value::String(value.to_owned()).to_string();
        body.contains(&escaped[1..escaped.len() - 1])
    };
    if echoed(secret)
        || secret.split_once(' ').is_some_and(|(_, payload)| {
            let payload = payload.trim();
            !payload.is_empty() && echoed(payload)
        })
    {
        return Err(ProxyError::Upstream);
    }
    Ok(FetchResponse {
        status: status.as_u16(),
        body,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::Config;
    use crate::testutil::serve;
    use axum::{Router, body, http::Request, routing::get};
    use rocky_prism::PrismClient;
    use serde_json::json;
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };
    use tower::ServiceExt;

    fn config() -> Config {
        Config::parse(
            r#"{"proxy_integrations":[
                {"name":"tickets","allowed_hosts":["API.example.test","127.0.0.1","::1"],
                 "auth_header_name":"X-Api-Key","secret_ref":"TICKETS_TOKEN"},
                {"name":"calendar","allowed_hosts":["calendar.example.test"],
                 "auth_header_name":"Authorization","secret_ref":"CALENDAR_TOKEN"}
            ]}"#,
        )
        .unwrap()
    }

    #[test]
    fn exact_hosts_are_scoped_to_the_integration() {
        let cfg = config();
        let tickets = &cfg.proxy_integrations[0];
        let calendar = &cfg.proxy_integrations[1];
        for url in [
            "https://api.example.test/v1",
            "https://API.example.test:443/v1",
            "https://127.0.0.1/",
            "https://[::1]/",
        ] {
            let url = Url::parse(url).unwrap();
            assert!(assert_host_allowed(&url, tickets).is_ok());
            assert_eq!(
                assert_host_allowed(&url, calendar),
                Err(ProxyError::HostDenied)
            );
        }
        for url in [
            "https://api.example.test.evil.test/",
            "https://a.api.example.test/",
            "https://api.example.test./",
            "https://calendar.example.test/",
            "https://169.254.169.254/",
            "https://10.0.0.1/",
            "https://[::ffff:127.0.0.1]/",
        ] {
            assert_eq!(
                assert_host_allowed(&Url::parse(url).unwrap(), tickets),
                Err(ProxyError::HostDenied),
                "{url}"
            );
        }
        for url in [
            "http://api.example.test/",
            "https://api.example.test:8443/",
            "https://api.example.test@elsewhere.test/",
            "https://user:password@api.example.test/",
            "https://api.example.test/#fragment",
        ] {
            assert_eq!(
                assert_host_allowed(&Url::parse(url).unwrap(), tickets),
                Err(ProxyError::InvalidRequest),
                "{url}"
            );
        }
    }

    #[test]
    fn integration_config_rejects_wildcards_duplicates_and_routing_headers() {
        let cfg = config();
        let mut integration = cfg.proxy_integrations[0].clone();
        assert!(validate_integrations(&[integration.clone(), integration.clone()]).is_err());
        for host in [
            "*.example.test",
            "https://example.test",
            "example.test:443",
            "example.test/path",
        ] {
            integration.allowed_hosts = vec![host.into()];
            assert!(
                validate_integrations(&[integration.clone()]).is_err(),
                "{host}"
            );
        }
        integration.allowed_hosts = vec!["api.example.test".into()];
        for header in [
            "Host",
            "X-Forwarded-Host",
            "Proxy-Authorization",
            "Transfer-Encoding",
        ] {
            integration.auth_header_name = header.into();
            assert!(
                validate_integrations(&[integration.clone()]).is_err(),
                "{header}"
            );
        }
        integration.auth_header_name = "Authorization".into();
        integration.secret_ref = PROXY_TOKEN_SECRET.into();
        assert!(validate_integrations(&[integration]).is_err());
        let published = crate::direct::device_config(&cfg);
        assert!(
            serde_json::from_str::<serde_json::Value>(&published)
                .unwrap()
                .get("proxy_integrations")
                .is_none()
        );
    }

    #[test]
    fn any_private_dns_answer_rejects_the_whole_set() {
        for ip in [
            "127.0.0.1",
            "10.0.0.1",
            "169.254.169.254",
            "100.64.0.1",
            "::1",
            "fc00::1",
            "fec0::1",
            "::ffff:192.168.0.1",
            "64:ff9b::a00:1",
        ] {
            let addresses = [
                SocketAddr::new("93.184.216.34".parse().unwrap(), 443),
                SocketAddr::new(ip.parse().unwrap(), 443),
            ];
            assert_eq!(
                assert_public_addresses(&addresses),
                Err(ProxyError::HostDenied),
                "{ip}"
            );
        }
        assert_eq!(
            assert_public_addresses(&[]),
            Err(ProxyError::ResolutionFailed)
        );
    }

    #[tokio::test]
    async fn pinned_client_never_follows_same_or_cross_host_redirects() {
        let hits = Arc::new(AtomicUsize::new(0));
        let sink_hits = hits.clone();
        let other_host = serve(Router::new().route(
            "/sink",
            get(move || async move {
                sink_hits.fetch_add(1, Ordering::SeqCst);
                StatusCode::OK
            }),
        ))
        .await;
        let sink_hits = hits.clone();
        let upstream = serve(
            Router::new()
                .route(
                    "/same",
                    get(|headers: axum::http::HeaderMap| async move {
                        assert_eq!(headers["x-api-key"], "test-api-credential");
                        (
                            StatusCode::TEMPORARY_REDIRECT,
                            [(header::LOCATION, "/sink?echo=test-api-credential")],
                        )
                    }),
                )
                .route(
                    "/other",
                    get(move || async move {
                        (
                            StatusCode::TEMPORARY_REDIRECT,
                            [(header::LOCATION, format!("{other_host}/sink"))],
                        )
                    }),
                )
                .route(
                    "/sink",
                    get(move || async move {
                        sink_hits.fetch_add(1, Ordering::SeqCst);
                        StatusCode::OK
                    }),
                ),
        )
        .await;
        let addr: SocketAddr = upstream.strip_prefix("http://").unwrap().parse().unwrap();
        // This name is reserved and never resolves through public DNS.
        let client = upstream_client("pinned.invalid", &[addr]).build().unwrap();
        for path in ["same", "other"] {
            let response = client
                .get(format!("http://pinned.invalid:{}/{path}", addr.port()))
                .header("x-api-key", "test-api-credential")
                .send()
                .await
                .unwrap();
            let failure = read_response(response, "test-api-credential")
                .await
                .unwrap_err();
            assert_eq!(failure, ProxyError::Redirect);
            let response = failure.into_response();
            assert!(response.headers().get(header::LOCATION).is_none());
            let bytes = body::to_bytes(response.into_body(), 1024).await.unwrap();
            assert!(!String::from_utf8_lossy(&bytes).contains("test-api-credential"));
        }
        assert_eq!(hits.load(Ordering::SeqCst), 0);
    }

    #[tokio::test]
    async fn error_details_and_successful_credential_echoes_are_discarded() {
        let upstream = serve(
            Router::new()
                .route(
                    "/error",
                    get(|| async {
                        (
                            StatusCode::BAD_REQUEST,
                            "bad credential: Bearer test-api-credential",
                        )
                    }),
                )
                .route("/echo", get(|| async { "test-api-credential" }))
                .route(
                    "/escaped",
                    get(|| async { Json(json!({"echo": "test-key\"part"})) }),
                )
                .route("/ok", get(|| async { "ordinary response" })),
        )
        .await;
        let client = upstream_client("127.0.0.1", &[]).build().unwrap();
        for path in ["error", "echo"] {
            let response = client
                .get(format!("{upstream}/{path}"))
                .send()
                .await
                .unwrap();
            let failure = read_response(response, "Bearer test-api-credential")
                .await
                .unwrap_err();
            assert_eq!(failure, ProxyError::Upstream);
            let bytes = body::to_bytes(failure.into_response().into_body(), 1024)
                .await
                .unwrap();
            assert!(!String::from_utf8_lossy(&bytes).contains("test-api-credential"));
        }
        let escaped = client
            .get(format!("{upstream}/escaped"))
            .send()
            .await
            .unwrap();
        assert_eq!(
            read_response(escaped, "test-key\"part").await,
            Err(ProxyError::Upstream)
        );
        let response = client.get(format!("{upstream}/ok")).send().await.unwrap();
        assert_eq!(
            read_response(response, "Bearer test-api-credential").await,
            Ok(FetchResponse {
                status: 200,
                body: "ordinary response".into()
            })
        );
    }

    #[tokio::test]
    async fn route_denies_before_reading_secrets_and_sanitizes_bad_secret() {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let lookups = Arc::new(AtomicUsize::new(0));
        let counted = lookups.clone();
        let app = crate::http::router(
            AppState::new(client, None)
                .with_config(Arc::new(config()))
                .with_secrets(Arc::new(move |name| match name {
                    PROXY_TOKEN_SECRET => Some("test-caller-token".into()),
                    "TICKETS_TOKEN" => {
                        counted.fetch_add(1, Ordering::SeqCst);
                        Some("upstream-secret\ninvalid".into())
                    }
                    _ => None,
                })),
        );
        let send = |token, url| {
            let app = app.clone();
            async move {
                app.oneshot(
                    Request::post("/v1/proxy/fetch")
                        .header(header::AUTHORIZATION, token)
                        .body(body::Body::from(
                            json!({"integration":"tickets","url":url}).to_string(),
                        ))
                        .unwrap(),
                )
                .await
                .unwrap()
            }
        };
        let response = send("Bearer wrong", "https://127.0.0.1/").await;
        assert_eq!(response.status(), StatusCode::UNAUTHORIZED);
        let response = send("Bearer test-caller-token", "https://calendar.example.test/").await;
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
        assert_eq!(lookups.load(Ordering::SeqCst), 0);
        let response = send("Bearer test-caller-token", "https://127.0.0.1/").await;
        assert_eq!(response.status(), StatusCode::SERVICE_UNAVAILABLE);
        let bytes = body::to_bytes(response.into_body(), 1024).await.unwrap();
        assert!(!String::from_utf8_lossy(&bytes).contains("upstream-secret"));
        assert_eq!(lookups.load(Ordering::SeqCst), 1);
    }
}
