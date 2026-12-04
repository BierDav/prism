//! `prism host`'s HTTP API (P10, slice 2b step 3): the worker's routes on the
//! host's NetBird address and on loopback, port 7412, beside its `/health`.
//!
//! The worker's machine and device API shares the host's health listeners
//! (the NetBird address and loopback; a wildcard bind serves `/health`
//! alone). Admin requests must connect over loopback. Edge Traefik reads
//! the exposure routes at `GET /traefik` with its token ([`TraefikAccess`]),
//! on loopback too.

use crate::authorize::{HttpRoutes, SurfacePermission};
use crate::config::Config;
use crate::host::{SharedHealth, host_health_router};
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
    Defaults,
}

impl std::fmt::Display for ConfigSource {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ConfigSource::File(path) => write!(f, "config from {path}"),
            ConfigSource::Defaults => write!(
                f,
                "NO fleet config ({DEFAULT_HOST_CONFIG} is missing, PRISM_HOST_CONFIG unset): \
                 publications, APK uploads, T3 session registrations, the devices' routes and \
                 every server connection (ClickHouse, telemetry, ntfy) are off until fleet \
                 renders it and the host restarts"
            ),
        }
    }
}

/// The host API's config, read once at start: the file `PRISM_HOST_CONFIG`
/// names (an error if it can't be read), else [`DEFAULT_HOST_CONFIG`] when
/// it exists, else the defaults, which turn every configured feature off.
///
/// Only fleet's local file counts. The workers' config replicated for the
/// devices (`crate::direct::CONFIG_SETTING`) is never read here: any
/// enrolled replica that may write `settings` could otherwise widen the
/// publisher allowlists, the publication policy or the server connections
/// this host enforces.
pub fn host_config(env: impl Fn(&str) -> Option<String>) -> Result<(Config, ConfigSource), String> {
    if let Some(path) = env("PRISM_HOST_CONFIG").filter(|p| !p.trim().is_empty()) {
        return Ok((Config::load(&path)?, ConfigSource::File(path)));
    }
    if Path::new(DEFAULT_HOST_CONFIG).exists() {
        return Ok((
            Config::load(DEFAULT_HOST_CONFIG)?,
            ConfigSource::File(DEFAULT_HOST_CONFIG.into()),
        ));
    }
    Ok((Config::parse("{}")?, ConfigSource::Defaults))
}

/// The host API's state: this host's replica and node (`machine`), the event
/// key (`PRISM_EVENT_KEY(_FILE)`) or the host's own machine token
/// ([`host_token`]; without either every machine-token route answers 503),
/// its server config, and its data directory for APKs.
pub fn host_state(
    client: Arc<PrismClient>,
    machine: &str,
    data_dir: &Path,
    cfg: Config,
    cluster_url: &str,
    env: impl Fn(&str) -> Option<String>,
) -> AppState {
    let event_key = crate::auth::secret_from("PRISM_EVENT_KEY", &env).map(String::into_bytes);
    let mut state = AppState::new(client, event_key);
    state.host_token = host_token(machine, &env);
    state
        .with_node(machine)
        .with_host_api(cluster_url)
        .with_apk_store(crate::android::ApkStore::Relay)
        .with_data_dir(data_dir.to_path_buf())
        .with_config(Arc::new(cfg))
}

/// This host's own machine token (`PRISM_HOST_MACHINE_TOKEN(_FILE)`, the
/// `token_file` of /etc/prism/client.json that fleet gives every dev host),
/// which the host's agents send to its loopback API (the Prism SDK). The
/// host can't verify machine tokens without the workers' event key, which a
/// dev host must not hold (it mints every machine's token), so it accepts
/// exactly its own: a bearer equal to it is this machine. A token issued for
/// another machine name is ignored, so the host never takes on another
/// machine's identity.
pub(crate) fn host_token(machine: &str, env: impl Fn(&str) -> Option<String>) -> Option<Arc<str>> {
    let token = crate::auth::secret_from("PRISM_HOST_MACHINE_TOKEN", env)?;
    let named = token.split_once('.').map(|(name, _)| name);
    if named != Some(machine) {
        eprintln!(
            "prism-worker: host: PRISM_HOST_MACHINE_TOKEN is not {machine}'s machine token; ignoring it"
        );
        return None;
    }
    Some(Arc::from(token))
}

/// Who may read `GET /traefik` on a host: only a request with
/// `Authorization: Bearer <token>`, the secret in
/// `PRISM_HOST_TRAEFIK_TOKEN(_FILE)` that fleet gives the host and edge
/// Traefik's HTTP provider (its `headers`), on loopback as over NetBird.
/// Without the secret the route answers 401 to everyone. The document names
/// every live publication, its short code and its backend address, so it
/// is not for anyone who reaches the listener.
#[derive(Clone, Default)]
pub struct TraefikAccess {
    token: Option<Arc<str>>,
}

impl TraefikAccess {
    pub fn from_env(env: impl Fn(&str) -> Option<String>) -> Self {
        Self {
            token: crate::auth::secret_from("PRISM_HOST_TRAEFIK_TOKEN", env).map(Arc::from),
        }
    }

    pub fn configured(&self) -> bool {
        self.token.is_some()
    }

    #[cfg(test)]
    pub(crate) fn with_token(token: &str) -> Self {
        Self {
            token: Some(Arc::from(token)),
        }
    }
}

/// The host's health, machine and device routes, and loopback admin API.
pub fn host_router(state: AppState, answer: SharedHealth, traefik: TraefikAccess) -> Router {
    host_router_with_mesh(state, answer, traefik, None)
}

/// [`host_router`] whose `/health` answers the mesh election's view
/// (`mesh_health`) when the host takes part in it.
pub fn host_router_with_mesh(
    state: AppState,
    answer: SharedHealth,
    traefik: TraefikAccess,
    mesh_health: Option<crate::mesh::Health>,
) -> Router {
    let edge = HttpRoutes::new(state.clone())
        .with_edge_token(traefik.token)
        .route(
            "/traefik",
            SurfacePermission::EdgeConfig,
            get(crate::publications::get_traefik),
        )
        .into_router();
    let public = crate::http::api_routes(state.clone());
    let holding = crate::micro_apps::holding_route().with_state(state.clone());
    let admin = crate::http::admin_routes(state.clone())
        .merge(crate::admin::internal_router(state))
        .route_layer(middleware::from_fn(loopback_only));
    host_health_router(answer, mesh_health)
        .merge(public)
        .merge(edge)
        .merge(holding)
        .merge(admin)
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

fn over_loopback(request: &Request) -> bool {
    request
        .extensions()
        .get::<ConnectInfo<LoopbackConnection>>()
        .is_some_and(|info| info.0.allowed)
}

/// Only a connection whose both ends are loopback addresses. A local reverse
/// proxy in front of the listener would make every request look local, so
/// none may forward the admin paths (`docs/worker.md`, "HTTP API and client
/// rollout").
async fn loopback_only(request: Request, next: Next) -> Response {
    if over_loopback(&request) {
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
/// connection's peer address for [`loopback_only`]. A wildcard bind (only
/// ever an explicit `PRISM_HOST_HEALTH_BIND`) always serves `wildcard`
/// (`/health` alone). Fails unless every one binds.
pub async fn serve_api(
    binds: &[SocketAddr],
    router: Router,
    wildcard: Router,
) -> Result<Served, Failure> {
    let mut listeners = Vec::new();
    for bind in binds {
        let app = if bind.ip().is_unspecified() {
            wildcard.clone()
        } else {
            router.clone()
        };
        listeners.push((
            TcpListener::bind(bind)
                .await
                .map_err(|err| format!("binding the host API on {bind}: {err}"))?,
            app,
        ));
    }
    let addrs = listeners
        .iter()
        .map(|(l, _)| l.local_addr())
        .collect::<Result<Vec<_>, _>>()?;
    let task = tokio::spawn(async move {
        let serves = listeners.into_iter().map(|(listener, app)| {
            let service = app.into_make_service_with_connect_info::<LoopbackConnection>();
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
