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

use crate::authorize::{HttpRoutes, MachineIdentity, SurfacePermission};
use crate::config::{Config, PublishConfig};
use crate::http::AppState;
use axum::{
    Extension, Json, Router,
    body::Bytes,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::get,
};
use rocky_prism::{
    END_CLOSED, NewPublication, Notification, PUBLICATION_AUTHENTICATED, PUBLICATION_KEEP_HOST,
    PUBLICATION_KEEP_SECS, PrismClient, PrismError, PublicationRow, is_valid_publication_name,
    retry_unavailable,
};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use std::collections::BTreeSet;

/// The `settings` key the apps read the links' domain and short host from:
/// `{"domain": "quickme.at", "shortHost": "quickme.at"}`.
pub const PUBLISH_LINKS_SETTING: &str = "publish.links";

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

pub(crate) fn reserved(cfg: &PublishConfig, name: &str) -> bool {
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
        "keepHost": p.keep_host(),
        "authenticated": p.authenticated(),
        "signInUrl": if p.authenticated() { cfg.sign_in_url.as_str() } else { "" },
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
    /// Only the owner, signed in with QuickMe, gets through (`publish.auth_url`).
    authenticated: bool,
    /// A publication of this machine whose lease lapsed: take its name, code
    /// and deadline again (`prism publish` back on the network).
    resumes: String,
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
pub(crate) async fn post_publication(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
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
    match state.client.micro_app_registry().await {
        Ok(registry) if crate::micro_apps::claims_hostname(&registry, &name) => {
            return refuse(
                StatusCode::CONFLICT,
                format!("{name}.{} belongs to a micro-app", cfg.domain),
            );
        }
        Ok(_) => {}
        Err(err) => return storage_response(err),
    }
    if req.authenticated && cfg.auth_url.is_empty() {
        return refuse(
            StatusCode::BAD_REQUEST,
            "Prism has no QuickMe sign-in for publications (publish.auth_url)",
        );
    }
    let now = (state.now_fn)();
    let for_secs = if req.for_seconds > 0 {
        req.for_seconds.min(cfg.max_seconds)
    } else {
        cfg.max_seconds
    };
    // Resuming keeps the lapsed publication's code and deadline; the rest is
    // checked where it is written (create_publication).
    let resumed = if req.resumes.is_empty() {
        None
    } else {
        match state.client.publication(&req.resumes).await {
            Ok(Some(p)) if p.resumable_by(&machine, now) && p.name == name => Some(p),
            Ok(_) => {
                return refuse(
                    StatusCode::CONFLICT,
                    format!("{name} can't be resumed: it was stopped, closed or ran out of time"),
                );
            }
            Err(err) => return storage_response(err),
        }
    };
    let deadline = match &resumed {
        Some(p) if p.deadline > 0 => p.deadline,
        _ => now + for_secs,
    };
    let flags = if req.keep_host {
        PUBLICATION_KEEP_HOST
    } else {
        0
    } | if req.authenticated {
        PUBLICATION_AUTHENTICATED
    } else {
        0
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
        let code = match &resumed {
            Some(p) => p.code.clone(),
            None => {
                let used = client.used_publication_codes().await?;
                pick_code(&used)
                    .ok_or_else(|| PrismError::Conflict("no short code is free".into()))?
            }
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
                    flags,
                    lease_secs: lease(req.lease_seconds),
                    deadline,
                    resumes: req.resumes.clone(),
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
pub(crate) async fn put_publication(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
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
pub(crate) async fn delete_publication(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
) -> Response {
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
    let auth = !cfg.auth_url.is_empty();
    for p in live {
        let id = format!("publication-{}", p.name);
        let host = format!("{}.{}", p.name, cfg.domain);
        let server = json!([{"url": format!("http://{}:{}", p.address, p.port)}]);
        if p.authenticated() && !auth {
            // Never route a publication meant to be signed in without the
            // sign-in: it simply isn't reachable.
            continue;
        }
        let mut chain = vec!["publication-headers"];
        if p.authenticated() {
            chain.insert(0, "publication-auth");
            // The sign-in's own paths on this host (its callback).
            routers.insert(
                format!("{id}-oauth2"),
                json!({
                    "rule": format!("Host(`{host}`) && (Path(`/oauth2`) || PathPrefix(`/oauth2/`))"),
                    "priority": 3,
                    "entryPoints": ["websecure"],
                    "service": "publication-auth",
                    "tls": {},
                }),
            );
            // prism publish's probe, without sign-in, on a service of its own:
            // its own connections, each of which the forwarder answers
            // itself and closes, so nothing on them reaches the service.
            routers.insert(
                format!("{id}-probe"),
                json!({
                    "rule": format!("Host(`{host}`) && PathPrefix(`/.well-known/prism-publish/`)"),
                    "priority": 3,
                    "entryPoints": ["websecure"],
                    "middlewares": ["publication-headers"],
                    "service": format!("{id}-probe"),
                    "tls": {},
                }),
            );
            services.insert(
                format!("{id}-probe"),
                json!({"loadBalancer": {"servers": server.clone(), "passHostHeader": false}}),
            );
        }
        // Just above the unclaimed-hosts route (priority 1): every Ingress
        // and IngressRoute of the cluster outranks a publication.
        routers.insert(
            id.clone(),
            json!({
                "rule": format!("Host(`{host}`)"),
                "priority": 2,
                "entryPoints": ["websecure"],
                "middlewares": chain,
                "service": id,
                "tls": {},
            }),
        );
        services.insert(
            id,
            json!({"loadBalancer": {
                "servers": server,
                "passHostHeader": p.keep_host(),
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
    let mut config =
        json!({"http": {"routers": routers, "services": services, "middlewares": middlewares}});
    if auth && live.iter().any(PublicationRow::authenticated) {
        add_owner_auth(&mut config["http"], cfg);
    }
    config
}

pub(crate) fn add_owner_auth(http: &mut Value, cfg: &PublishConfig) {
    // oauth2-proxy answers 202 for the signed-in owner and sends anyone else
    // to QuickMe's sign-in. An unreachable proxy fails closed.
    http["middlewares"]["publication-auth"] = json!({"forwardAuth": {
        "address": format!("{}/", cfg.auth_url.trim_end_matches('/')),
        "trustForwardHeader": false,
        "authRequestHeaders": ["Cookie"],
    }});
    http["services"]["publication-auth"] = json!({"loadBalancer": {
        "servers": [{"url": cfg.auth_url}],
        "passHostHeader": true,
    }});
}

pub(crate) async fn get_traefik(State(state): State<AppState>) -> Response {
    let now = (state.now_fn)();
    let cfg = &state.cfg.publish;
    match tokio::try_join!(
        state.client.live_publications(now),
        state.client.micro_app_registry(),
    ) {
        Ok((live, registry)) => {
            // A race across replicas can register both types under one
            // hostname. Neither route should win over the other.
            let unclaimed: Vec<_> = live
                .iter()
                .filter(|row| !crate::micro_apps::claims_hostname(&registry, &row.name))
                .cloned()
                .collect();
            let mut config = traefik_config(cfg, &unclaimed);
            crate::micro_apps::add_traefik_routes(
                &mut config["http"],
                cfg,
                &registry,
                &live,
                state.event_key.as_deref(),
            );
            Json(config).into_response()
        }
        // An error keeps Traefik's last configuration: leases lapse there
        // only once the replica answers again.
        Err(err) => {
            eprintln!("prism-worker: exposure routes for Traefik: {err}");
            (StatusCode::SERVICE_UNAVAILABLE, "try again").into_response()
        }
    }
}

/// The workers' internal port (`PRISM_WORKER_EDGE_BIND`), which only the
/// cluster reaches: what edge Traefik polls, and the root holder's admin
/// promotion ([`crate::admin::internal_router`]).
pub fn edge_router(state: AppState) -> Router {
    HttpRoutes::new(state.clone())
        .route("/traefik", SurfacePermission::None, get(get_traefik))
        .into_router()
        .merge(crate::admin::internal_router(state))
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
        let gate = if p.authenticated() {
            " · QuickMe sign-in"
        } else {
            ""
        };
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
                "{what} on {} · {}/{}{gate} · while its process runs",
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
    // What the apps build a publication's links from (rocky-prism-ffi's
    // GET /v1/publications), written once per change.
    let links =
        json!({"domain": cfg.publish.domain, "shortHost": cfg.publish.short_host}).to_string();
    if client
        .get_setting(PUBLISH_LINKS_SETTING)
        .await
        .map_err(|e| e.to_string())?
        .as_deref()
        != Some(links.as_str())
    {
        client
            .set_setting(PUBLISH_LINKS_SETTING, &links, now)
            .await
            .map_err(|e| e.to_string())?;
    }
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

    #[tokio::test]
    async fn signed_in_only_publications_route_through_quickme_and_fail_closed() {
        let (app, _, client, _dir) = app().await;
        // No sign-in configured: refused.
        let (s, _) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "secret", "port": 47003, "authenticated": true}),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST);
        let row = client
            .create_publication(
                &NewPublication {
                    publication_id: "a1".into(),
                    machine: "david-server".into(),
                    name: "secret".into(),
                    code: "4321".into(),
                    address: "100.123.145.13".into(),
                    port: 47003,
                    flags: PUBLICATION_AUTHENTICATED,
                    lease_secs: 60,
                    ..NewPublication::default()
                },
                NOW,
            )
            .await
            .unwrap();
        // A worker without the sign-in never routes it.
        let none = traefik_config(&Config::default().publish, std::slice::from_ref(&row));
        assert!(none["http"]["routers"].get("publication-secret").is_none());
        assert!(
            none["http"]["routers"]
                .get("publication-short-4321")
                .is_none()
        );

        let mut cfg = Config::default().publish;
        cfg.auth_url = "http://publish-auth.auth-pilot.svc.cluster.local:4180".into();
        let c = traefik_config(&cfg, &[row]);
        let r = &c["http"]["routers"];
        assert_eq!(
            r["publication-secret"]["middlewares"],
            json!(["publication-auth", "publication-headers"])
        );
        assert_eq!(
            r["publication-secret-oauth2"]["service"],
            "publication-auth"
        );
        // The probe bypasses the sign-in on a service (a pool) of its own.
        assert_eq!(
            r["publication-secret-probe"]["service"],
            "publication-secret-probe"
        );
        assert!(
            r["publication-secret-probe"]["middlewares"]
                .as_array()
                .unwrap()
                .iter()
                .all(|m| m != "publication-auth")
        );
        assert_eq!(
            c["http"]["middlewares"]["publication-auth"]["forwardAuth"]["address"],
            "http://publish-auth.auth-pilot.svc.cluster.local:4180/"
        );
    }

    #[tokio::test]
    async fn a_lapsed_publication_is_resumed_with_its_name_and_code() {
        let (app, _, client, _dir) = app().await;
        let (_, p) = call(
            &app,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47001, "forSeconds": 3600}),
        )
        .await;
        let (id, code) = (
            p["publicationId"].as_str().unwrap().to_owned(),
            p["code"].clone(),
        );
        // The network went away for longer than the lease.
        client
            .end_lapsed_publications("prism-worker-0", NOW + LEASE_SECS + 1)
            .await
            .unwrap();
        let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()));
        state.cfg = Arc::new(Config::parse(r#"{"publish": {"machines": {"david-server": "100.123.145.13", "david-tp": "100.123.164.99"}}}"#).unwrap());
        state.now_fn = Arc::new(|| NOW + 600);
        let later = crate::http::router(state);
        // Another machine can't take it over.
        let (s, _) = call(
            &later,
            "POST",
            "/v1/publications",
            "david-tp",
            json!({"name": "demo", "port": 47001, "resumes": id}),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);
        let (s, p) = call(
            &later,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47002, "resumes": id}),
        )
        .await;
        assert_eq!(s, StatusCode::CREATED, "{p}");
        assert_eq!(p["code"], code);
        assert_eq!(p["deadline"], NOW + 3600, "the deadline stays");
        // One that was stopped is not resumed.
        let new_id = p["publicationId"].as_str().unwrap().to_owned();
        client
            .end_publication(
                &new_id,
                None,
                rocky_prism::END_STOPPED,
                "david-pixel",
                NOW + 601,
            )
            .await
            .unwrap();
        let (s, _) = call(
            &later,
            "POST",
            "/v1/publications",
            "david-server",
            json!({"name": "demo", "port": 47002, "resumes": new_id}),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);
    }
}
