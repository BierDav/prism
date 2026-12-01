//! `prism host`'s HTTP API (P10, slice 2b step 3): the worker's routes on the
//! host's NetBird address and on loopback, port 7412, beside its `/health`.
//!
//! The worker's machine and device API shares the host's health listeners.
//! Admin requests must connect over loopback. Publication routes are also
//! available to edge Traefik at `GET /traefik`.

use crate::config::Config;
use crate::host::{HealthAnswer, health_router};
use crate::http::AppState;
use axum::{
    Json, Router,
    extract::{ConnectInfo, Request, connect_info::Connected},
    http::StatusCode,
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::get,
    serve::IncomingStream,
};
use rocky_prism::PrismClient;
use serde_json::json;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use tokio::net::TcpListener;

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// Where fleet renders the dev hosts' Prism config (P10, "Secrets and config
/// in fleet"), unless `PRISM_HOST_CONFIG` names another file.
pub const DEFAULT_HOST_CONFIG: &str = "/etc/prism/config.json";

/// Where the host's config came from, for its start-up line.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ConfigSource {
    File(String),
    Published,
    Defaults,
}

impl std::fmt::Display for ConfigSource {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ConfigSource::File(path) => write!(f, "config from {path}"),
            ConfigSource::Published => write!(
                f,
                "the workers' published config (no {DEFAULT_HOST_CONFIG}; publications and \
                 T3 sessions work, APK uploads, the phone's metrics and placement's usage don't)"
            ),
            ConfigSource::Defaults => write!(
                f,
                "default config (no {DEFAULT_HOST_CONFIG} and none published yet: publications \
                 are refused until a restart finds one)"
            ),
        }
    }
}

/// The host API's config: the file `PRISM_HOST_CONFIG` names (an error if
/// it can't be read), else [`DEFAULT_HOST_CONFIG`] when it exists, else the
/// workers' config as published in the replica for the devices
/// (`crate::direct::CONFIG_SETTING`), without the cluster-internal URLs it
/// may still carry (ClickHouse, the telemetry write: from a dev host those
/// come only from fleet's file), else the defaults. Read once at start.
pub async fn host_config(
    client: &PrismClient,
    env: impl Fn(&str) -> Option<String>,
) -> Result<(Config, ConfigSource), String> {
    if let Some(path) = env("PRISM_HOST_CONFIG").filter(|p| !p.trim().is_empty()) {
        return Ok((Config::load(&path)?, ConfigSource::File(path)));
    }
    if Path::new(DEFAULT_HOST_CONFIG).exists() {
        return Ok((
            Config::load(DEFAULT_HOST_CONFIG)?,
            ConfigSource::File(DEFAULT_HOST_CONFIG.into()),
        ));
    }
    published_config(client).await
}

async fn published_config(client: &PrismClient) -> Result<(Config, ConfigSource), String> {
    match client.get_setting(crate::direct::CONFIG_SETTING).await {
        Ok(Some(raw)) => {
            let mut cfg = Config::parse(&raw)?;
            cfg.usage_url.clear();
            cfg.placement_log_url.clear();
            cfg.telemetry_url.clear();
            cfg.metrics_url.clear();
            Ok((cfg, ConfigSource::Published))
        }
        Ok(None) => Ok((Config::parse("{}")?, ConfigSource::Defaults)),
        Err(err) => {
            eprintln!("prism-worker: host could not read the published config: {err}");
            Ok((Config::parse("{}")?, ConfigSource::Defaults))
        }
    }
}

/// The host API's state: this host's replica and node (`machine`), the event
/// key (`PRISM_EVENT_KEY(_FILE)`, without which every machine-token route
/// answers 503), its server config, and its data directory for APKs.
pub fn host_state(
    client: Arc<PrismClient>,
    machine: &str,
    data_dir: &Path,
    cfg: Config,
    cluster_url: &str,
    env: impl Fn(&str) -> Option<String>,
) -> AppState {
    let event_key = crate::auth::secret_from("PRISM_EVENT_KEY", env).map(String::into_bytes);
    AppState::new(client, event_key)
        .with_node(machine)
        .with_host_api(cluster_url)
        .with_data_dir(data_dir.to_path_buf())
        .with_config(Arc::new(cfg))
}

/// The host's health, machine and device routes, and loopback admin API.
pub fn host_router(state: AppState, answer: HealthAnswer) -> Router {
    let public = crate::http::api_routes()
        .route("/traefik", get(crate::publications::get_traefik))
        .with_state(state.clone());
    let admin = crate::http::admin_routes()
        .with_state(state.clone())
        .merge(crate::admin::internal_router(state))
        .route_layer(middleware::from_fn(loopback_only));
    health_router(answer).merge(public).merge(admin)
}

#[derive(Clone)]
struct LoopbackConnection {
    allowed: bool,
}

impl Connected<IncomingStream<'_, TcpListener>> for LoopbackConnection {
    fn connect_info(stream: IncomingStream<'_, TcpListener>) -> Self {
        Self {
            allowed: stream.remote_addr().ip().is_loopback()
                && stream
                    .io()
                    .local_addr()
                    .is_ok_and(|addr| addr.ip().is_loopback()),
        }
    }
}

async fn loopback_only(request: Request, next: Next) -> Response {
    if request
        .extensions()
        .get::<ConnectInfo<LoopbackConnection>>()
        .is_some_and(|info| info.0.allowed)
    {
        return next.run(request).await;
    }
    (
        StatusCode::FORBIDDEN,
        Json(json!({
            "error": "Prism's admin routes answer on loopback only. Run prism on the host itself.",
            "code": "loopback_only",
        })),
    )
        .into_response()
}

/// What [`serve_api`] started.
pub struct Served {
    pub task: tokio::task::JoinHandle<()>,
    /// The bound addresses, in the order of the binds.
    pub addrs: Vec<SocketAddr>,
}

/// Serves `router` on each of `binds` in one task of its own, with each
/// connection's peer address for [`loopback_only`]. Fails unless every one
/// binds.
pub async fn serve_api(binds: &[SocketAddr], router: Router) -> Result<Served, Failure> {
    let mut listeners = Vec::new();
    for bind in binds {
        listeners.push(
            TcpListener::bind(bind)
                .await
                .map_err(|err| format!("binding the host API on {bind}: {err}"))?,
        );
    }
    let addrs = listeners
        .iter()
        .map(|l| l.local_addr())
        .collect::<Result<Vec<_>, _>>()?;
    let task = tokio::spawn(async move {
        let serves = listeners.into_iter().map(|listener| {
            let service = router
                .clone()
                .into_make_service_with_connect_info::<LoopbackConnection>();
            async move {
                if let Err(err) = axum::serve(listener, service).await {
                    eprintln!("prism-worker: host API stopped: {err}");
                }
            }
        });
        futures_util::future::join_all(serves).await;
    });
    Ok(Served { task, addrs })
}

#[cfg(test)]
mod tests;
