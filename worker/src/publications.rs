//! Publications: a machine publishes a local service for as long as `prism
//! publish` runs there (docs/worker.md, "Publications").
//!
//! - The machine creates one (`POST /v1/publications`), renews its lease
//!   (`PUT /v1/publications/{id}`) and ends it when the process stops
//!   (`DELETE /v1/publications/{id}`), all with its machine token. Only the
//!   machines in `publish.machines` may publish, and only from their own
//!   NetBird address, on a port in `publish.port_min..=port_max`.
//! - Edge Traefik polls [`traefik`] on the workers' internal port (never
//!   routed publicly) and routes `https://<name>.<domain>/` to the machine and
//!   `https://<short_host>/<code>` to a redirect, while the lease holds.
//! - The leader marks lapsed publications ended and pushes
//!   `publication.live` (once the process saw the edge reach it) and
//!   `publication.ended`.

use crate::config::{Config, PublishConfig};
use crate::http::{AppState, require_machine_token};
use axum::{
    Json, Router,
    body::Bytes,
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::get,
};
use rocky_prism::{
    END_CLOSED, NewPublication, Notification, PUBLICATION_KEEP_SECS, PrismClient, PrismError,
    PublicationRow, is_valid_publication_name, retry_unavailable,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::BTreeSet;

/// The lease a renewal grants, unless the process asks for less.
pub const LEASE_SECS: i64 = 120;
const MIN_LEASE_SECS: i64 = 30;

/// Names a publication never takes, besides `publish.reserved`: the
/// cluster's own hosts win at the edge anyway (an Ingress outranks a
/// publication), but these are never worth trying.
const RESERVED: &[&str] = &[
    "www",
    "edge",
    "mail",
    "prism",
    "prism-events",
    "ai",
    "ai-admin",
    "gitea",
    "ntfy",
    "mdm",
    "mdm-admin",
    "telemetry",
    "rocky",
    "rocky-relay",
    "argocd",
    "auth",
    "login",
    "admin",
    "api",
];

/// Whether `address` is an IPv4 address in NetBird's 100.64.0.0/10.
pub fn netbird_address(address: &str) -> bool {
    address
        .parse::<std::net::Ipv4Addr>()
        .is_ok_and(|ip| ip.octets()[0] == 100 && (ip.octets()[1] & 0xc0) == 0x40)
}

fn reserved(cfg: &PublishConfig, name: &str) -> bool {
    RESERVED.contains(&name) || cfg.reserved.iter().any(|r| r == name)
}

/// The object `prism publish` and the apps get.
pub fn view(cfg: &PublishConfig, p: &PublicationRow, now: i64) -> Value {
    json!({
        "publicationId": p.publication_id,
        "machine": p.machine,
        "name": p.name,
        "code": p.code,
        "url": cfg.url(&p.name),
        "shortUrl": cfg.short_url(&p.code),
        "address": p.address,
        "port": p.port,
        "target": p.target,
        "title": p.title,
        "keepHost": p.keep_host,
        "state": p.state_at(now),
        "endReason": p.end_reason_at(now),
        "createdAt": p.created_at,
        "expiresAt": p.expires_at,
        "deadline": p.deadline,
        "verifiedAt": p.verified_at,
        "endedAt": p.ended_at,
    })
}

fn storage_response(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => (StatusCode::BAD_REQUEST, Json(json!({"error": m}))),
        PrismError::Conflict(m) => (StatusCode::CONFLICT, Json(json!({"error": m}))),
        PrismError::NotFound => (
            StatusCode::NOT_FOUND,
            Json(json!({"error": "no such publication"})),
        ),
        other => {
            eprintln!("prism-worker: publication write failed: {other}");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({"error": "try again"})),
            )
        }
    }
    .into_response()
}

fn refuse(status: StatusCode, msg: impl Into<String>) -> Response {
    (status, Json(json!({"error": msg.into()}))).into_response()
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct CreateBody {
    publication_id: String,
    name: String,
    port: i64,
    /// The address the process listens on; must be the configured one.
    address: String,
    target: String,
    title: String,
    keep_host: bool,
    lease_seconds: i64,
    /// End after this long (0: at the workers' maximum).
    for_seconds: i64,
}

fn new_id() -> String {
    let mut raw = [0u8; 12];
    getrandom::getrandom(&mut raw).expect("system randomness");
    hex::encode(raw)
}

/// A random four-digit code no kept publication used.
fn pick_code(used: &BTreeSet<String>) -> Option<String> {
    for _ in 0..200 {
        let mut raw = [0u8; 2];
        getrandom::getrandom(&mut raw).expect("system randomness");
        let n = u16::from_le_bytes(raw) % 9000 + 1000;
        let code = n.to_string();
        if !used.contains(&code) {
            return Some(code);
        }
    }
    (1000..10000)
        .map(|n: u32| n.to_string())
        .find(|c| !used.contains(c))
}

fn lease(asked: i64) -> i64 {
    if asked <= 0 {
        LEASE_SECS
    } else {
        asked.clamp(MIN_LEASE_SECS, LEASE_SECS)
    }
}

/// `POST /v1/publications` (machine token).
pub async fn post_publication(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let machine = match require_machine_token(&state, &headers) {
        Ok(m) => m,
        Err(resp) => return resp,
    };
    let cfg = &state.cfg.publish;
    let Some(address) = cfg.machines.get(&machine) else {
        return refuse(
            StatusCode::FORBIDDEN,
            format!("{machine} may not publish: it is not in Prism's publish.machines"),
        );
    };
    let req: CreateBody = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(_) => return refuse(StatusCode::BAD_REQUEST, "invalid JSON"),
    };
    if !req.address.is_empty() && req.address != *address {
        return refuse(
            StatusCode::BAD_REQUEST,
            format!(
                "{machine} publishes from {address}, its NetBird address, not {}",
                req.address
            ),
        );
    }
    if req.port < i64::from(cfg.port_min) || req.port > i64::from(cfg.port_max) {
        return refuse(
            StatusCode::BAD_REQUEST,
            format!(
                "the port must be between {} and {}",
                cfg.port_min, cfg.port_max
            ),
        );
    }
    let name = req.name.trim().to_ascii_lowercase();
    if !is_valid_publication_name(&name) {
        return refuse(
            StatusCode::BAD_REQUEST,
            format!(
                "{name:?} is not a valid name: lowercase letters, digits and inner hyphens, at most 40"
            ),
        );
    }
    if reserved(cfg, &name) {
        return refuse(
            StatusCode::CONFLICT,
            format!("{name}.{} belongs to the cluster", cfg.domain),
        );
    }
    let now = (state.now_fn)();
    let for_secs = if req.for_seconds > 0 {
        req.for_seconds.min(cfg.max_seconds)
    } else {
        cfg.max_seconds
    };
    let publication_id = if req.publication_id.is_empty() {
        new_id()
    } else {
        req.publication_id.clone()
    };
    if publication_id.len() > 64 || !publication_id.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return refuse(StatusCode::BAD_REQUEST, "invalid publication id");
    }
    let client = &state.client;
    let created = retry_unavailable(|| async {
        let used = client.used_publication_codes().await?;
        let Some(code) = pick_code(&used) else {
            return Err(PrismError::Conflict("no short code is free".into()));
        };
        client
            .create_publication(
                &NewPublication {
                    publication_id: publication_id.clone(),
                    machine: machine.clone(),
                    name: name.clone(),
                    code,
                    address: address.clone(),
                    port: req.port,
                    target: req.target.chars().take(200).collect(),
                    title: req.title.chars().take(200).collect(),
                    keep_host: req.keep_host,
                    lease_secs: lease(req.lease_seconds),
                    deadline: now + for_secs,
                },
                now,
            )
            .await
    })
    .await;
    match created {
        Ok(row) => {
            eprintln!(
                "prism-worker: {machine} publishes {} as {} ({}:{})",
                row.target, row.name, row.address, row.port
            );
            (StatusCode::CREATED, Json(view(cfg, &row, now))).into_response()
        }
        Err(err) => storage_response(err),
    }
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct RenewBody {
    verified: bool,
    lease_seconds: i64,
}

/// `PUT /v1/publications/{id}`: renews the lease (machine token). A
/// publication that ended answers 200 with `state: ended`: the process stops.
pub async fn put_publication(
    State(state): State<AppState>,
    Path(id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let machine = match require_machine_token(&state, &headers) {
        Ok(m) => m,
        Err(resp) => return resp,
    };
    let req: RenewBody = if body.is_empty() {
        RenewBody::default()
    } else {
        match serde_json::from_slice(&body) {
            Ok(r) => r,
            Err(_) => return refuse(StatusCode::BAD_REQUEST, "invalid JSON"),
        }
    };
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| {
        client.renew_publication(&id, &machine, lease(req.lease_seconds), req.verified, now)
    })
    .await
    {
        Ok(row) => (StatusCode::OK, Json(view(&state.cfg.publish, &row, now))).into_response(),
        Err(err) => storage_response(err),
    }
}

/// `DELETE /v1/publications/{id}`: the process ends it (machine token).
pub async fn delete_publication(
    State(state): State<AppState>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Response {
    let machine = match require_machine_token(&state, &headers) {
        Ok(m) => m,
        Err(resp) => return resp,
    };
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| {
        client.end_publication(&id, Some(&machine), END_CLOSED, &machine, now)
    })
    .await
    {
        Ok(row) => (StatusCode::OK, Json(view(&state.cfg.publish, &row, now))).into_response(),
        Err(err) => storage_response(err),
    }
}

/// Traefik's dynamic configuration for the live publications (its HTTP
/// provider). Never empty: Traefik keeps the last configuration a provider
/// gave when the next one is empty, which would keep the last publication
/// routed after it ended.
pub fn traefik_config(cfg: &PublishConfig, live: &[PublicationRow]) -> Value {
    let mut routers = Map::new();
    let mut services = Map::new();
    let mut middlewares = Map::new();
    middlewares.insert(
        "publication-headers".into(),
        json!({"headers": {"customResponseHeaders": {"X-Robots-Tag": "noindex, nofollow"}}}),
    );
    routers.insert(
        "publications-none".into(),
        json!({
            "rule": "Host(`none.publications.invalid`)",
            "entryPoints": ["websecure"],
            "service": "noop@internal",
            "tls": {},
        }),
    );
    for p in live {
        let id = format!("publication-{}", p.name);
        let host = format!("{}.{}", p.name, cfg.domain);
        // Just above the unclaimed-hosts route (priority 1): every Ingress
        // and IngressRoute of the cluster outranks a publication.
        routers.insert(
            id.clone(),
            json!({
                "rule": format!("Host(`{host}`)"),
                "priority": 2,
                "entryPoints": ["websecure"],
                "middlewares": ["publication-headers"],
                "service": id,
                "tls": {},
            }),
        );
        services.insert(
            id,
            json!({"loadBalancer": {
                "servers": [{"url": format!("http://{}:{}", p.address, p.port)}],
                "passHostHeader": p.keep_host,
            }}),
        );
        // The short link outranks the homepage's own route on the same host.
        let short = format!("publication-short-{}", p.code);
        routers.insert(
            short.clone(),
            json!({
                "rule": format!(
                    "Host(`{}`) && (Path(`/{code}`) || Path(`/{code}/`))",
                    cfg.short_host,
                    code = p.code
                ),
                "priority": 1000,
                "entryPoints": ["websecure"],
                "middlewares": [short.clone()],
                "service": "noop@internal",
                "tls": {},
            }),
        );
        middlewares.insert(
            short,
            json!({"redirectRegex": {"regex": "^.*$", "replacement": cfg.url(&p.name), "permanent": false}}),
        );
    }
    json!({"http": {"routers": routers, "services": services, "middlewares": middlewares}})
}

async fn get_traefik(State(state): State<AppState>) -> Response {
    let now = (state.now_fn)();
    match state.client.live_publications(now).await {
        Ok(live) => Json(traefik_config(&state.cfg.publish, &live)).into_response(),
        // An error keeps Traefik's last configuration: leases lapse there
        // only once the replica answers again.
        Err(err) => {
            eprintln!("prism-worker: publications for Traefik: {err}");
            (StatusCode::SERVICE_UNAVAILABLE, "try again").into_response()
        }
    }
}

/// The workers' internal port (`PRISM_WORKER_EDGE_BIND`), which only the
/// cluster reaches: what edge Traefik polls.
pub fn edge_router(state: AppState) -> Router {
    Router::new()
        .route("/traefik", get(get_traefik))
        .with_state(state)
}

/// The pushes for `rows`: live once verified, ended once it ended.
pub fn publication_pushes(cfg: &PublishConfig, rows: &[PublicationRow]) -> Vec<Notification> {
    let mut out = Vec::new();
    for p in rows.iter().filter(|p| p.verified_at > 0) {
        let base = Notification {
            host: p.machine.clone(),
            publication_id: p.publication_id.clone(),
            url: cfg.url(&p.name),
            short_url: cfg.short_url(&p.code),
            ..Notification::default()
        };
        let host = format!("{}.{}", p.name, cfg.domain);
        let what = if p.title.is_empty() {
            p.target.clone()
        } else {
            p.title.clone()
        };
        out.push(Notification {
            kind: "publication.live".into(),
            key: format!("publication.live:{}", p.publication_id),
            time: p.verified_at,
            title: format!("{host} is public"),
            body: format!(
                "{what} on {} · {}/{} · while its process runs",
                p.machine, cfg.short_host, p.code
            ),
            ..base.clone()
        });
        if p.ended_at > 0 {
            let why = match p.end_reason.as_str() {
                "closed" => "its process stopped",
                "stopped" => "you stopped it",
                "expired" => "its process stopped renewing it",
                "deadline" => "its time ran out",
                other => other,
            };
            out.push(Notification {
                kind: "publication.ended".into(),
                key: format!("publication.ended:{}", p.publication_id),
                time: p.ended_at,
                title: format!("{host} is offline"),
                body: format!("No longer published: {why}."),
                ..base
            });
        }
    }
    out
}

/// The leader's pass: ends lapsed publications, pushes what changed and
/// forgets the ones that ended a week ago.
pub async fn tick(
    client: &PrismClient,
    cfg: &Config,
    pusher: &crate::push::Pusher,
    worker: &str,
    now: i64,
) -> Result<(), String> {
    client
        .end_lapsed_publications(worker, now)
        .await
        .map_err(|e| e.to_string())?;
    let rows = client
        .list_publications()
        .await
        .map_err(|e| e.to_string())?;
    let pushes = publication_pushes(&cfg.publish, &rows);
    pusher
        .deliver(client, &pushes, now)
        .await
        .map_err(|e| e.to_string())?;
    client
        .prune_publications(now - PUBLICATION_KEEP_SECS)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use std::sync::Arc;
    use tower::ServiceExt;

    const NOW: i64 = 1_800_000_000;
    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    async fn app() -> (Router, Router, Arc<PrismClient>, tempfile::TempDir) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let cfg = Config::parse(r#"{"publish": {"machines": {"david-server": "100.123.145.13"}}}"#)
            .expect("config");
        let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()));
        state.cfg = Arc::new(cfg);
        state.now_fn = Arc::new(|| NOW);
        (
            crate::http::router(state.clone()),
            edge_router(state),
            client,
            dir,
        )
    }

    async fn call(
        app: &Router,
        method: &str,
        uri: &str,
        machine: &str,
        body: Value,
    ) -> (StatusCode, Value) {
        let token = machine_token(KEY, machine).unwrap();
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(method)
                    .uri(uri)
                    .header("authorization", format!("Bearer {token}"))
                    .header("content-type", "application/json")
                    .body(Body::from(body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = res.status();
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        (
            status,
            serde_json::from_slice(&bytes).unwrap_or(Value::Null),
        )
    }

    #[test]
    fn only_netbird_addresses() {
        assert!(netbird_address("100.123.145.13"));
        assert!(netbird_address("100.64.0.1"));
        assert!(!netbird_address("100.128.0.1"));
        assert!(!netbird_address("10.43.0.10"));
        assert!(!netbird_address("example.com"));
        assert!(Config::parse(r#"{"publish": {"machines": {"x": "10.0.0.1"}}}"#).is_err());
    }

    #[tokio::test]
    async fn a_machine_publishes_renews_and_closes() {
        let (app, edge, client, _dir) = app().await;
        // Only configured machines, from their own address and port range.
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-mb",
            json!({"name": "demo", "port": 47000}),
        )
        .await;
        assert_eq!(s, StatusCode::FORBIDDEN);
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 8080}),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST);
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47000, "address": "100.64.0.9"}),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST);
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "gitea", "port": 47000}),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);

        let (s, p) = call(&app, "POST", "/v1/publications", "david-server",
            json!({"name": "Demo", "port": 47001, "address": "100.123.145.13", "target": "localhost:3000"})).await;
        assert_eq!(s, StatusCode::CREATED, "{p}");
        assert_eq!(p["url"], "https://demo.quickme.at/");
        let code = p["code"].as_str().unwrap().to_owned();
        assert_eq!(p["shortUrl"], format!("https://quickme.at/{code}"));
        assert_eq!(p["expiresAt"], NOW + LEASE_SECS);
        let id = p["publicationId"].as_str().unwrap().to_owned();
        // The name is taken while it is live.
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47002}),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);

        // Edge Traefik routes it.
        let res = edge
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/traefik")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let cfg: Value =
            serde_json::from_slice(&res.into_body().collect().await.unwrap().to_bytes()).unwrap();
        assert_eq!(
            cfg["http"]["routers"]["publication-demo"]["rule"],
            "Host(`demo.quickme.at`)"
        );
        assert_eq!(
            cfg["http"]["services"]["publication-demo"]["loadBalancer"]["servers"][0]["url"],
            "http://100.123.145.13:47001"
        );
        assert_eq!(
            cfg["http"]["middlewares"][format!("publication-short-{code}")]["redirectRegex"]["replacement"],
            "https://demo.quickme.at/"
        );

        // Another machine can't renew or end it.
        let (s, _) = call(
            &app,
            "PUT",
            &format!("/v1/publications/{id}"),
            "david-tp",
            json!({}),
        )
        .await;
        assert_eq!(s, StatusCode::NOT_FOUND);
        let (s, p) = call(
            &app,
            "PUT",
            &format!("/v1/publications/{id}"),
            "david-server",
            json!({"verified": true}),
        )
        .await;
        assert_eq!((s, p["state"].as_str()), (StatusCode::OK, Some("live")));
        assert_eq!(p["verifiedAt"], NOW);

        let pushes = publication_pushes(
            &Config::default().publish,
            &client.list_publications().await.unwrap(),
        );
        assert_eq!(pushes.len(), 1);
        assert_eq!(pushes[0].kind, "publication.live");

        let (s, p) = call(
            &app,
            "DELETE",
            &format!("/v1/publications/{id}"),
            "david-server",
            json!({}),
        )
        .await;
        assert_eq!(
            (s, p["state"].as_str(), p["endReason"].as_str()),
            (StatusCode::OK, Some("ended"), Some("closed"))
        );
        let (_, p) = call(
            &app,
            "PUT",
            &format!("/v1/publications/{id}"),
            "david-server",
            json!({}),
        )
        .await;
        assert_eq!(p["state"], "ended");
        let res = edge
            .oneshot(
                Request::builder()
                    .uri("/traefik")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let cfg: Value =
            serde_json::from_slice(&res.into_body().collect().await.unwrap().to_bytes()).unwrap();
        let routers = cfg["http"]["routers"].as_object().unwrap();
        assert_eq!(
            routers.keys().collect::<Vec<_>>(),
            vec!["publications-none"]
        );
        // The name is free again, the code is not handed out again.
        let (s, p) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47001}),
        )
        .await;
        assert_eq!(s, StatusCode::CREATED);
        assert_ne!(p["code"].as_str().unwrap(), code);
    }

    #[tokio::test]
    async fn an_unrenewed_publication_lapses_and_is_pushed_as_ended() {
        let (_, _, client, _dir) = app().await;
        let row = client
            .create_publication(
                &NewPublication {
                    publication_id: "p1".into(),
                    machine: "david-server".into(),
                    name: "demo".into(),
                    code: "1234".into(),
                    address: "100.123.145.13".into(),
                    port: 47000,
                    lease_secs: 60,
                    ..NewPublication::default()
                },
                NOW,
            )
            .await
            .unwrap();
        client
            .renew_publication("p1", "david-server", 60, true, NOW + 10)
            .await
            .unwrap();
        assert!(client.live_publications(NOW + 69).await.unwrap().len() == 1);
        assert!(client.live_publications(NOW + 70).await.unwrap().is_empty());
        assert_eq!(
            client
                .end_lapsed_publications("prism-worker-0", NOW + 70)
                .await
                .unwrap(),
            1
        );
        let ended = client.publication("p1").await.unwrap().unwrap();
        assert_eq!(
            (ended.end_reason.as_str(), ended.ended_at),
            ("expired", NOW + 70)
        );
        // A renewal that comes late can't bring it back.
        let late = client
            .renew_publication("p1", "david-server", 60, false, NOW + 71)
            .await
            .unwrap();
        assert!(!late.live_at(NOW + 71));
        let pushes = publication_pushes(&Config::default().publish, &[ended]);
        assert_eq!(
            pushes.iter().map(|p| p.kind.as_str()).collect::<Vec<_>>(),
            ["publication.live", "publication.ended"]
        );
        assert_eq!(row.code, "1234");
        client.prune_publications(NOW + 71).await.unwrap();
        assert!(client.list_publications().await.unwrap().is_empty());
    }
}
