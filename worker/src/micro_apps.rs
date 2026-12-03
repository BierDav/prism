//! Config-defined services and their edge routes.

use crate::admin::{error, unavailable};
use crate::authorize::MachineIdentity;
use crate::config::PublishConfig;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, State},
    http::{HeaderMap, StatusCode, header},
    response::{Html, IntoResponse, Response},
};
use hmac::{Hmac, Mac};
pub use rocky_prism::micro_apps::MicroAppCard;
use rocky_prism::{HOST_HEALTH_PORT, PrismError, RegisteredMicroApp};
pub use rocky_prism::{
    MicroAppAuth, MicroAppConfig, MicroAppKind, MicroAppRegistry, MicroAppSpaceState,
};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::path::Path as FsPath;

const TOML_FILE: &str = "prism-app.toml";
const JSON_FILE: &str = "prism-app.json";
const HOLD_PATH: &str = "/.well-known/prism-micro-app";
const HOLD_HEADER: &str = "X-Prism-Micro-App-Wake";
pub(crate) const MAX_CONFIG_BYTES: usize = 32 << 10;

pub fn parse_micro_app_config(file: &str, source: &str) -> Result<MicroAppConfig, PrismError> {
    let result = match file {
        TOML_FILE => toml::from_str(source).map_err(|err| err.to_string()),
        JSON_FILE => serde_json::from_str(source).map_err(|err| err.to_string()),
        _ => {
            return Err(PrismError::InvalidInput(format!(
                "expected {TOML_FILE} or {JSON_FILE}"
            )));
        }
    };
    let config: MicroAppConfig =
        result.map_err(|err| PrismError::InvalidInput(format!("{file}: {err}")))?;
    config.validate()?;
    Ok(config)
}

/// Read a project's optional exposure declaration. A pair of config files is
/// ambiguous, so report it before registering either one.
pub fn load_micro_app_config(project: &FsPath) -> Result<Option<MicroAppConfig>, PrismError> {
    let mut found = None;
    for file in [TOML_FILE, JSON_FILE] {
        let path = project.join(file);
        let source = match std::fs::read_to_string(&path) {
            Ok(source) => source,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => continue,
            Err(err) => {
                return Err(PrismError::InvalidInput(format!(
                    "{}: {err}",
                    path.display()
                )));
            }
        };
        if found.is_some() {
            return Err(PrismError::InvalidInput(format!(
                "choose one of {TOML_FILE} and {JSON_FILE}"
            )));
        }
        found = Some(parse_micro_app_config(file, &source)?);
    }
    Ok(found)
}

#[derive(Debug, PartialEq, Eq)]
pub struct PrPreview {
    pub space: PrPreviewSpace,
    pub micro_app: MicroAppConfig,
}

/// The checkout for a preview has no agent session.
#[derive(Debug, PartialEq, Eq)]
pub struct PrPreviewSpace {
    pub id: String,
    pub repo: String,
    pub pr_number: u64,
    pub branch: String,
}

pub fn pr_preview_config(repo: &str, pr_number: u64, branch: &str) -> PrPreview {
    let slug = repo
        .rsplit('/')
        .find(|part| !part.is_empty())
        .unwrap_or("repo");
    let slug: String = slug
        .bytes()
        .filter(u8::is_ascii_alphanumeric)
        .map(|byte| char::from(byte.to_ascii_lowercase()))
        .take(7)
        .collect();
    let slug = if slug.is_empty() { "repo" } else { &slug };
    let hash = hex::encode(&Sha256::digest(repo.as_bytes())[..4]);
    let name = format!("pr-{pr_number}-{slug}-{hash}");
    PrPreview {
        space: PrPreviewSpace {
            id: name.clone(),
            repo: repo.into(),
            pr_number,
            branch: branch.into(),
        },
        micro_app: MicroAppConfig {
            name: name.clone(),
            kind: MicroAppKind::Http,
            port: 47000,
            command: None,
            auth: MicroAppAuth::Owner,
            card: MicroAppCard {
                title: format!("{repo} #{pr_number}"),
                subtitle: branch.into(),
                icon: "git-pull-request".into(),
            },
            space_id: Some(name),
            ephemeral: true,
        },
    }
}

fn storage_error(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(message) => error(StatusCode::BAD_REQUEST, message, "invalid"),
        PrismError::Conflict(message) => error(StatusCode::CONFLICT, message, "conflict"),
        PrismError::NotFound => error(StatusCode::NOT_FOUND, "Micro-app not found.", "not_found"),
        other => unavailable("micro-app registry", other),
    }
}

fn endpoint<'a>(cfg: &'a PublishConfig, app: &RegisteredMicroApp) -> Option<&'a str> {
    let port = app.config.port;
    let address = cfg.machines.get(&app.machine)?;
    (crate::publications::netbird_address(address) && (cfg.port_min..=cfg.port_max).contains(&port))
        .then_some(address)
}

pub(crate) async fn list(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
) -> Response {
    let registry = match state.client.micro_app_registry().await {
        Ok(registry) => registry,
        Err(err) => return storage_error(err),
    };
    let cfg = &state.cfg.publish;
    let apps: Vec<_> = registry
        .apps
        .iter()
        .filter(|app| app.machine == machine)
        .map(|app| {
            let app_state = registry.state(app);
            let address = endpoint(cfg, app);
            json!({
                "machine": app.machine,
                "config": app.config,
                "state": app_state,
                "address": address.filter(|_| app_state == MicroAppSpaceState::Active),
                "url": (address.is_some() && app.config.kind == MicroAppKind::Http)
                    .then(|| cfg.url(&app.config.name)),
            })
        })
        .collect();
    Json(json!({ "micro_apps": apps })).into_response()
}

pub(crate) async fn register(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let cfg = &state.cfg.publish;
    let file = match headers
        .get(header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .map(|value| value.split(';').next().unwrap_or(value).trim())
    {
        Some("application/toml") => TOML_FILE,
        Some("application/json") | None => JSON_FILE,
        Some(_) => {
            return error(
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
                "Send JSON or TOML.",
                "invalid",
            );
        }
    };
    let Ok(source) = std::str::from_utf8(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "Micro-app config must be UTF-8.",
            "invalid",
        );
    };
    let config = match parse_micro_app_config(file, source) {
        Ok(config) => config,
        Err(err) => return storage_error(err),
    };
    let app = RegisteredMicroApp { machine, config };
    if endpoint(cfg, &app).is_none() {
        return error(
            StatusCode::BAD_REQUEST,
            format!(
                "The NetBird port must be between {} and {}.",
                cfg.port_min, cfg.port_max
            ),
            "invalid",
        );
    }
    if app.config.kind == MicroAppKind::Http
        && app.config.auth == MicroAppAuth::Owner
        && cfg.auth_url.is_empty()
    {
        return error(
            StatusCode::BAD_REQUEST,
            "QuickMe sign-in needs publish.auth_url.",
            "invalid",
        );
    }
    let name = &app.config.name;
    let legacy = match state.client.live_publications((state.now_fn)()).await {
        Ok(legacy) => legacy,
        Err(err) => return storage_error(err),
    };
    if crate::publications::reserved(cfg, name) || legacy.iter().any(|row| row.name == *name) {
        return error(StatusCode::CONFLICT, "That hostname is in use.", "conflict");
    }
    match state
        .client
        .register_micro_app(&app.machine, &app.config)
        .await
    {
        Ok(true) => (StatusCode::CREATED, Json(app)).into_response(),
        Ok(false) => Json(app).into_response(),
        Err(err) => storage_error(err),
    }
}

pub(crate) async fn delete(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(name): Path<String>,
) -> Response {
    match state.client.delete_micro_app(&machine, &name).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => storage_error(err),
    }
}

#[derive(Deserialize)]
pub(crate) struct SpaceUpdate {
    state: MicroAppSpaceState,
}

pub(crate) async fn set_space(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    Json(update): Json<SpaceUpdate>,
) -> Response {
    match state
        .client
        .set_micro_app_space_state(&machine, &id, update.state)
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(err) => storage_error(err),
    }
}

pub(crate) async fn list_wakes(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
) -> Response {
    match state.client.pending_micro_app_wakes(&machine).await {
        Ok(ids) => Json(json!({ "space_ids": ids })).into_response(),
        Err(err) => storage_error(err),
    }
}

fn wake_token(key: &[u8], app: &RegisteredMicroApp) -> Option<Hmac<Sha256>> {
    let id = app.config.space_id.as_ref()?;
    if key.len() < 32 {
        return None;
    }
    let mut mac = Hmac::<Sha256>::new_from_slice(key).ok()?;
    mac.update(b"prism-micro-app-wake-v1\0");
    for part in [&app.config.name, &app.machine, id] {
        mac.update(part.as_bytes());
        mac.update(b"\0");
    }
    mac.update(&[u8::from(app.config.auth == MicroAppAuth::Owner)]);
    Some(mac)
}

/// The holding route can only wake the app whose token the edge supplies.
/// The host API is also reachable over NetBird, where Host alone proves
/// nothing about the identity or authorization of the caller.
pub(crate) async fn hold(State(state): State<AppState>, headers: HeaderMap) -> Response {
    let Some(host) = headers
        .get(header::HOST)
        .and_then(|value| value.to_str().ok())
    else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(token) = headers
        .get(HOLD_HEADER)
        .and_then(|value| hex::decode(value.as_bytes()).ok())
    else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let registry = match state.client.micro_app_registry().await {
        Ok(registry) => registry,
        Err(err) => return storage_error(err),
    };
    let cfg = &state.cfg.publish;
    let app = registry.apps.iter().find(|app| {
        app.config.kind == MicroAppKind::Http
            && host.eq_ignore_ascii_case(&format!("{}.{}", app.config.name, cfg.domain))
    });
    let Some(app) = app else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let authorized = state
        .event_key
        .as_deref()
        .and_then(|key| wake_token(key, app))
        .is_some_and(|mac| mac.verify_slice(&token).is_ok());
    if !authorized {
        return StatusCode::NOT_FOUND.into_response();
    }
    let Some(space_id) = &app.config.space_id else {
        return StatusCode::NOT_FOUND.into_response();
    };
    match state
        .client
        .request_micro_app_wake(&app.machine, space_id)
        .await
    {
        Ok(state) => holding_page(state),
        Err(err) => storage_error(err),
    }
}

fn holding_page(state: MicroAppSpaceState) -> Response {
    let message = match state {
        MicroAppSpaceState::Active => "Opening the micro-app",
        MicroAppSpaceState::Suspended => "Waking this Space",
    };
    (
        StatusCode::SERVICE_UNAVAILABLE,
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::RETRY_AFTER, "6"),
        ],
        Html(format!(
            r#"<!doctype html>
<html lang="en">
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="refresh" content="6">
<title>{message} · Prism</title>
<style>
  :root {{ color-scheme: light dark; font-family: system-ui, sans-serif; }}
  body {{ margin: 0; min-height: 100vh; display: grid; place-items: center; }}
  main {{ max-width: 34rem; padding: 2rem; }}
  h1 {{ font-size: 1.8rem; margin-bottom: .5rem; }}
</style>
<main><h1>{message}</h1><p>This page reloads automatically.</p></main>
</html>"#
        )),
    )
        .into_response()
}

pub(crate) fn holding_route() -> axum::Router<AppState> {
    axum::Router::new().route(
        HOLD_PATH,
        axum::routing::get(hold).head(|| async { StatusCode::METHOD_NOT_ALLOWED }),
    )
}

pub(crate) fn claims_hostname(registry: &MicroAppRegistry, name: &str) -> bool {
    registry
        .apps
        .iter()
        .any(|app| app.config.kind == MicroAppKind::Http && app.config.name == name)
}

/// Add micro-apps to the existing HTTP provider configuration. Ports and
/// remote desktops are discovered through the registry and reached directly
/// over NetBird.
pub(crate) fn add_traefik_routes(
    http: &mut Value,
    cfg: &PublishConfig,
    registry: &MicroAppRegistry,
    legacy: &[rocky_prism::PublicationRow],
    key: Option<&[u8]>,
) {
    for app in &registry.apps {
        let config = &app.config;
        if config.kind != MicroAppKind::Http
            || crate::publications::reserved(cfg, &config.name)
            || legacy.iter().any(|row| row.name == config.name)
        {
            continue;
        }
        let Some(address) = endpoint(cfg, app) else {
            continue;
        };
        let id = format!("micro-app-{}", config.name);
        let host = format!("{}.{}", config.name, cfg.domain);
        let owner = config.auth == MicroAppAuth::Owner;
        if owner && cfg.auth_url.is_empty() {
            continue;
        }
        let mut chain = Vec::new();
        if owner {
            chain.push("publication-auth".to_owned());
            crate::publications::add_owner_auth(http, cfg);
            http["routers"][format!("oauth2-{id}")] = json!({
                "rule": format!("Host(`{host}`) && (Path(`/oauth2`) || PathPrefix(`/oauth2/`))"),
                "priority": 3,
                "entryPoints": ["websecure"],
                "service": "publication-auth",
                "tls": {},
            });
        }
        chain.push("publication-headers".to_owned());
        let service = match registry.state(app) {
            MicroAppSpaceState::Active => {
                http["services"][&id] = json!({"loadBalancer": {
                    "servers": [{"url": format!("http://{address}:{}", config.port)}],
                    "passHostHeader": false,
                }});
                id.clone()
            }
            MicroAppSpaceState::Suspended => {
                let Some(mac) = key.and_then(|key| wake_token(key, app)) else {
                    continue;
                };
                let wake = format!("wake-{id}");
                http["middlewares"][&wake] = json!({"headers": {
                    "customRequestHeaders": {HOLD_HEADER: hex::encode(mac.finalize().into_bytes())},
                }});
                http["middlewares"]["micro-app-holding-path"] =
                    json!({"replacePath": {"path": HOLD_PATH}});
                chain.extend([wake, "micro-app-holding-path".into()]);
                "holding-micro-app".into()
            }
        };
        http["routers"][&id] = json!({
            "rule": format!("Host(`{host}`)"),
            "priority": 2,
            "entryPoints": ["websecure"],
            "service": service,
            "middlewares": chain,
            "tls": {},
        });
    }
    if http["middlewares"].get("micro-app-holding-path").is_some() {
        let mut addresses: Vec<_> = cfg
            .machines
            .values()
            .filter(|address| crate::publications::netbird_address(address))
            .collect();
        addresses.sort();
        addresses.dedup();
        let servers: Vec<_> = addresses
            .into_iter()
            .map(|address| json!({"url": format!("http://{address}:{HOST_HEALTH_PORT}")}))
            .collect();
        http["services"]["holding-micro-app"] = json!({"loadBalancer": {
            "servers": servers,
            "passHostHeader": true,
            "healthCheck": {"path": "/health", "interval": "5s", "timeout": "2s"},
        }});
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use crate::config::Config;
    use crate::host::HealthAnswer;
    use crate::host_api::{TraefikAccess, host_router};
    use axum::{
        Router,
        body::{Body, to_bytes},
        http::Request,
    };
    use rocky_prism::PrismClient;
    use std::sync::Arc;
    use tower::ServiceExt;

    const KEY: &[u8] = b"micro-app-test-event-key-0123456789";
    const MACHINE: &str = "dev-a";
    const EDGE_TOKEN: &str = "edge-test-token";
    const TOML: &str = r#"
name = "demo"
kind = "http"
port = 47000
command = "bun run dev"
auth = "owner"
space_id = "demo-space"
ephemeral = true

[card]
title = "Demo"
subtitle = "Status"
icon = "activity"
"#;
    const JSON: &str = r#"{
        "name":"demo", "kind":"http", "port":47000, "command":"bun run dev",
        "auth":"owner", "space_id":"demo-space", "ephemeral":true,
        "card":{"title":"Demo","subtitle":"Status","icon":"activity"}
    }"#;

    #[test]
    fn parses_both_config_files_and_checks_the_declaration() {
        let config = parse_micro_app_config(TOML_FILE, TOML).unwrap();
        assert_eq!(parse_micro_app_config(JSON_FILE, JSON).unwrap(), config);
        assert_eq!(config.command.as_deref(), Some("bun run dev"));
        assert_eq!(config.space_id.as_deref(), Some("demo-space"));
        assert_eq!(config.card.subtitle, "Status");
        assert!(config.ephemeral);
        assert!(parse_micro_app_config(TOML_FILE, &TOML.replace("47000", "0")).is_err());
        assert!(
            parse_micro_app_config(TOML_FILE, &TOML.replace("\"demo\"", "\"demo.example\""))
                .is_err()
        );

        let dir = tempfile::tempdir().unwrap();
        assert_eq!(load_micro_app_config(dir.path()).unwrap(), None);
        std::fs::write(dir.path().join(TOML_FILE), TOML).unwrap();
        assert_eq!(load_micro_app_config(dir.path()).unwrap(), Some(config));
        std::fs::write(dir.path().join(JSON_FILE), JSON).unwrap();
        assert!(load_micro_app_config(dir.path()).is_err());
    }

    #[test]
    fn preview_is_ephemeral_owner_http_with_an_agentless_checkout() {
        let preview = pr_preview_config("example.org/team/project", 42, "refs/pull/42/head");
        assert_eq!(preview.space.repo, "example.org/team/project");
        assert_eq!(preview.space.pr_number, 42);
        assert_eq!(preview.space.branch, "refs/pull/42/head");
        assert_eq!(
            preview.micro_app.space_id.as_deref(),
            Some(preview.space.id.as_str())
        );
        assert_eq!(preview.micro_app.auth, MicroAppAuth::Owner);
        assert_eq!(preview.micro_app.kind, MicroAppKind::Http);
        assert!(preview.micro_app.ephemeral);
        assert_eq!(preview.micro_app.command, None);
        preview.micro_app.validate().unwrap();
        assert_ne!(
            preview.micro_app.name,
            pr_preview_config("example.org/other/project", 42, "feature")
                .micro_app
                .name,
        );
        assert_eq!(
            preview.micro_app.name,
            pr_preview_config("example.org/team/project", 42, "feature")
                .micro_app
                .name,
        );
        pr_preview_config("long-project-slug", u64::MAX, "branch")
            .micro_app
            .validate()
            .unwrap();
    }

    async fn test_app() -> (tempfile::TempDir, Router, Arc<PrismClient>) {
        let dir = tempfile::tempdir().unwrap();
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .unwrap(),
        );
        let cfg = Config::parse(
            r#"{
            "publish": {
                "machines": {"dev-a": "100.64.0.10", "dev-b": "100.64.0.11"},
                "auth_url": "http://publish-auth:4180"
            }
        }"#,
        )
        .unwrap();
        let state = AppState::new(client.clone(), Some(KEY.to_vec())).with_config(Arc::new(cfg));
        let app = host_router(
            state,
            HealthAnswer::shared(MACHINE),
            TraefikAccess::with_token(EDGE_TOKEN),
        );
        (dir, app, client)
    }

    async fn request(
        app: &Router,
        method: &str,
        path: &str,
        headers: &[(&str, &str)],
        body: &str,
    ) -> (StatusCode, String) {
        let mut req = Request::builder().method(method).uri(path);
        for (name, value) in headers {
            req = req.header(*name, *value);
        }
        let response = app
            .clone()
            .oneshot(req.body(Body::from(body.to_owned())).unwrap())
            .await
            .unwrap();
        let status = response.status();
        let bytes = to_bytes(response.into_body(), 64 << 10).await.unwrap();
        (status, String::from_utf8(bytes.to_vec()).unwrap())
    }

    async fn get_traefik(app: &Router) -> Value {
        let (status, body) = request(
            app,
            "GET",
            "/traefik",
            &[("authorization", "Bearer edge-test-token")],
            "",
        )
        .await;
        assert_eq!(status, StatusCode::OK, "{body}");
        serde_json::from_str(&body).unwrap()
    }

    #[tokio::test]
    async fn active_routes_use_configured_netbird_endpoints_and_owner_auth() {
        let (_dir, app, client) = test_app().await;
        let owner = parse_micro_app_config(JSON_FILE, JSON).unwrap();
        client.register_micro_app(MACHINE, &owner).await.unwrap();
        let mut public = owner.clone();
        public.name = "public-demo".into();
        public.auth = MicroAppAuth::Public;
        client.register_micro_app("dev-b", &public).await.unwrap();
        let mut port = owner;
        port.name = "port-demo".into();
        port.kind = MicroAppKind::Port;
        client.register_micro_app(MACHINE, &port).await.unwrap();

        let provider = get_traefik(&app).await;
        assert_eq!(
            provider["http"]["routers"]["micro-app-demo"]["rule"],
            "Host(`demo.quickme.at`)"
        );
        assert_eq!(
            provider["http"]["services"]["micro-app-demo"]["loadBalancer"]["servers"][0]["url"],
            "http://100.64.0.10:47000",
        );
        assert_eq!(
            provider["http"]["routers"]["micro-app-demo"]["middlewares"],
            json!(["publication-auth", "publication-headers"]),
        );
        assert_eq!(
            provider["http"]["routers"]["oauth2-micro-app-demo"]["service"],
            "publication-auth",
        );
        assert_eq!(
            provider["http"]["routers"]["micro-app-public-demo"]["middlewares"],
            json!(["publication-headers"]),
        );
        assert!(
            provider["http"]["routers"]
                .get("micro-app-port-demo")
                .is_none()
        );
    }

    #[tokio::test]
    async fn suspended_route_serves_html_and_queues_one_wake_for_its_host() {
        let (_dir, app, client) = test_app().await;
        let config = parse_micro_app_config(JSON_FILE, JSON).unwrap();
        let id = config.space_id.as_deref().unwrap();
        client.register_micro_app(MACHINE, &config).await.unwrap();
        let token = format!("Bearer {}", machine_token(KEY, MACHINE).unwrap());
        let headers = [
            ("authorization", token.as_str()),
            ("content-type", "application/json"),
        ];
        let space_path = format!("/v1/micro-apps/spaces/{id}");
        assert_eq!(
            request(
                &app,
                "PUT",
                &space_path,
                &headers,
                r#"{"state":"suspended"}"#
            )
            .await
            .0,
            StatusCode::NO_CONTENT,
        );
        let provider = get_traefik(&app).await;
        let http = &provider["http"];
        assert_eq!(
            http["routers"]["micro-app-demo"]["service"],
            "holding-micro-app"
        );
        assert_eq!(
            http["routers"]["micro-app-demo"]["middlewares"][0],
            "publication-auth"
        );
        assert_eq!(
            http["middlewares"]["micro-app-holding-path"]["replacePath"]["path"],
            HOLD_PATH
        );
        assert_eq!(
            http["services"]["holding-micro-app"]["loadBalancer"]["servers"][1]["url"],
            "http://100.64.0.11:7412",
        );

        let token = http["middlewares"]["wake-micro-app-demo"]["headers"]["customRequestHeaders"]
            [HOLD_HEADER]
            .as_str()
            .unwrap();
        let host = ("host", "demo.quickme.at");
        assert_eq!(
            request(&app, "GET", HOLD_PATH, &[host], "").await.0,
            StatusCode::NOT_FOUND
        );
        assert!(
            client
                .pending_micro_app_wakes(MACHINE)
                .await
                .unwrap()
                .is_empty()
        );
        for _ in 0..2 {
            let (status, body) =
                request(&app, "GET", HOLD_PATH, &[host, (HOLD_HEADER, token)], "").await;
            assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
            assert!(body.contains("<h1>Waking this Space</h1>"));
            assert!(body.contains(r#"http-equiv="refresh" content="6""#));
        }
        let (status, body) = request(&app, "GET", "/v1/micro-app-wakes", &headers, "").await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            serde_json::from_str::<Value>(&body).unwrap(),
            json!({"space_ids": [id]})
        );
        assert!(
            client
                .pending_micro_app_wakes("dev-b")
                .await
                .unwrap()
                .is_empty()
        );

        assert_eq!(
            request(&app, "PUT", &space_path, &headers, r#"{"state":"active"}"#)
                .await
                .0,
            StatusCode::NO_CONTENT,
        );
        assert!(
            client
                .pending_micro_app_wakes(MACHINE)
                .await
                .unwrap()
                .is_empty()
        );
        let (_, html) = request(&app, "GET", HOLD_PATH, &[host, (HOLD_HEADER, token)], "").await;
        assert!(html.contains("<h1>Opening the micro-app</h1>"));
        assert_eq!(
            get_traefik(&app).await["http"]["routers"]["micro-app-demo"]["service"],
            "micro-app-demo",
        );
    }

    #[tokio::test]
    async fn management_requires_a_machine_token_and_only_the_owner_can_remove_an_app() {
        let (_dir, app, _) = test_app().await;
        for (method, path) in [
            ("GET", "/v1/micro-apps"),
            ("POST", "/v1/micro-apps"),
            ("DELETE", "/v1/micro-apps/demo"),
            ("GET", "/v1/micro-app-wakes"),
        ] {
            assert_eq!(
                request(&app, method, path, &[], JSON).await.0,
                StatusCode::UNAUTHORIZED
            );
        }
        let owner = format!("Bearer {}", machine_token(KEY, MACHINE).unwrap());
        let another = format!("Bearer {}", machine_token(KEY, "dev-b").unwrap());
        let headers = [
            ("authorization", owner.as_str()),
            ("content-type", "application/toml"),
        ];
        assert_eq!(
            request(&app, "POST", "/v1/micro-apps", &headers, TOML)
                .await
                .0,
            StatusCode::CREATED
        );
        assert_eq!(
            request(&app, "POST", "/v1/micro-apps", &headers, TOML)
                .await
                .0,
            StatusCode::OK
        );
        let (_, listing) = request(&app, "GET", "/v1/micro-apps", &headers, "").await;
        let listing: Value = serde_json::from_str(&listing).unwrap();
        assert_eq!(listing["micro_apps"][0]["config"]["name"], "demo");
        assert_eq!(
            request(
                &app,
                "DELETE",
                "/v1/micro-apps/demo",
                &[("authorization", &another)],
                ""
            )
            .await
            .0,
            StatusCode::NOT_FOUND
        );
        assert_eq!(
            request(&app, "DELETE", "/v1/micro-apps/demo", &headers, "")
                .await
                .0,
            StatusCode::NO_CONTENT
        );
        assert!(
            get_traefik(&app).await["http"]["routers"]
                .get("micro-app-demo")
                .is_none()
        );
    }
}
