use crate::authorize::{HttpRoutes, MachineIdentity, SurfacePermission as Permission};
use crate::config::Config;
use crate::health::Eligibility;
use crate::rocky_route::{RockyRoute, rocky_upgrade};
use crate::t3_rpc::register_t3_client_session;
use axum::{
    Extension, Json, Router,
    body::Bytes,
    extract::{DefaultBodyLimit, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post, put},
};
use chrono::Utc;
use rocky_prism::{
    AlertWebhookError, HostEventError, HostEventReport, PrismClient, T3ClientSessionRow,
};
use serde::Deserialize;
use serde_json::json;
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::watch;

const MAX_WEBHOOK_BYTES: usize = 2 << 20;
const MAX_EVENT_BODY_BYTES: usize = 256 << 10;
const MAX_NOTIFY_BODY_BYTES: usize = 16 << 10;

#[derive(Clone)]
pub struct AppState {
    pub client: Arc<PrismClient>,
    pub event_key: Option<Vec<u8>>,
    /// On `prism host`, the host's own machine token
    /// (`PRISM_HOST_MACHINE_TOKEN(_FILE)`): a bearer equal to it is this host
    /// ([`Self::node`]) without the event key, which only the workers hold.
    pub host_token: Option<Arc<str>>,
    pub now_fn: Arc<dyn Fn() -> i64 + Send + Sync>,
    pub rocky: Option<RockyRoute>,
    /// When set, Alertmanager's webhook must carry it as a bearer token.
    pub alerts_token: Option<String>,
    pub cfg: Arc<Config>,
    pub data_dir: PathBuf,
    /// The pod name for a worker or the machine name for a host.
    pub node: String,
    /// Another worker's HTTP base URL by node name, to fetch an APK it stores.
    pub peer_http: Option<PeerHttp>,
    /// On a host, the worker ingress for APKs still stored on a pod.
    pub host_cluster_url: Option<String>,
    /// Where an uploaded APK goes (`crate::android::ApkStore`).
    pub apk_store: crate::android::ApkStore,
    /// Reads the T3 credentials the config names (`prism machines`).
    pub secrets: crate::t3::Secrets,
    /// Whether this worker's replica can serve (`/ready`); ready unless set.
    pub eligible: watch::Receiver<Eligibility>,
    pub mesh_health: crate::mesh::Health,
    /// Where `GET /v1/machines/metrics` reads host metrics from ClickHouse,
    /// when configured.
    pub metrics: Option<Arc<crate::metrics::HostMetricsSource>>,
    /// On `prism host`, this host's own machine name and local T3 config so
    /// attachment staging routes identically to `HostWork` (`thread_route`).
    pub local_t3: Option<(String, crate::host::HostT3)>,
    /// Per-caller rate limiter for `POST /v1/agents/{id}/attachments`.
    pub attachment_limiter: crate::agent_attachments::AttachmentRateLimiter,
    pub(crate) device_requests: Arc<crate::device_api::DeviceRequests>,
    pub(crate) live_threads: Arc<crate::live_threads::LiveThreads>,
}

pub type PeerHttp = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

impl AppState {
    pub fn new(client: Arc<PrismClient>, event_key: Option<Vec<u8>>) -> Self {
        Self {
            client,
            event_key,
            host_token: None,
            now_fn: Arc::new(|| Utc::now().timestamp()),
            rocky: None,
            alerts_token: None,
            cfg: Arc::new(Config::default()),
            data_dir: PathBuf::from("./local/prism"),
            node: "local".into(),
            peer_http: None,
            host_cluster_url: None,
            apk_store: crate::android::ApkStore::Local,
            secrets: Arc::new(crate::auth::secret),
            eligible: watch::channel(Eligibility::Ready).1,
            mesh_health: Default::default(),
            metrics: None,
            local_t3: None,
            attachment_limiter: crate::agent_attachments::AttachmentRateLimiter::default(),
            device_requests: Default::default(),
            live_threads: Default::default(),
        }
    }

    /// The T3 client API session for `machine`'s T3: on `prism host` its own,
    /// else the one that machine registered with the workers.
    pub(crate) async fn t3_client_session(
        &self,
        machine: &str,
        now: i64,
    ) -> Result<Option<rocky_prism::T3ClientSessionRow>, rocky_prism::PrismError> {
        if let Some((own, t3)) = &self.local_t3
            && own.eq_ignore_ascii_case(machine)
            && let Some(session) = t3.client_session(own)
        {
            return Ok(Some(session));
        }
        let sessions = self.client.list_t3_client_sessions(now).await?;
        Ok(sessions
            .into_iter()
            .find(|s| s.machine.eq_ignore_ascii_case(machine)))
    }

    pub fn with_eligibility(mut self, eligible: watch::Receiver<Eligibility>) -> Self {
        self.eligible = eligible;
        self
    }

    #[cfg(test)]
    pub fn with_secrets(mut self, secrets: crate::t3::Secrets) -> Self {
        self.secrets = secrets;
        self
    }

    pub fn with_alerts_token(mut self, token: Option<String>) -> Self {
        self.alerts_token = token.filter(|t| !t.is_empty());
        self
    }

    pub fn with_rocky(mut self, route: RockyRoute) -> Self {
        self.rocky = Some(route);
        self
    }

    pub fn with_config(mut self, cfg: Arc<Config>) -> Self {
        self.metrics = crate::metrics::HostMetricsSource::from_config(
            Arc::clone(&cfg),
            Arc::clone(&self.secrets),
            Arc::clone(&self.now_fn),
        );
        self.cfg = cfg;
        self
    }

    pub fn with_peer_http(mut self, peer_http: PeerHttp) -> Self {
        self.peer_http = Some(peer_http);
        self
    }

    pub(crate) fn with_host_api(mut self, cluster_url: &str) -> Self {
        let url = cluster_url.trim_end_matches('/');
        self.host_cluster_url = (!url.is_empty()).then(|| url.to_string());
        self
    }

    pub(crate) fn with_local_t3(mut self, machine: &str, t3: crate::host::HostT3) -> Self {
        self.local_t3 = Some((machine.to_string(), t3));
        self
    }

    #[cfg(test)]
    pub(crate) fn with_attachment_limiter(
        mut self,
        limiter: crate::agent_attachments::AttachmentRateLimiter,
    ) -> Self {
        self.attachment_limiter = limiter;
        self
    }

    pub fn with_node(mut self, node: impl Into<String>) -> Self {
        self.node = node.into();
        self
    }

    pub(crate) fn with_apk_store(mut self, store: crate::android::ApkStore) -> Self {
        self.apk_store = store;
        self
    }

    pub fn with_data_dir(mut self, data_dir: PathBuf) -> Self {
        self.data_dir = data_dir;
        self
    }
}

/// Worker-only routes and the shared API, admin and Alertmanager routes.
pub fn router(state: AppState) -> Router {
    HttpRoutes::new(state.clone())
        .route("/health", Permission::None, get(health))
        .route("/ready", Permission::None, get(ready))
        .route("/rocky/{node}", Permission::None, get(rocky_upgrade))
        .route(
            "/v1/proxy/fetch",
            Permission::ProxyFetch,
            post(crate::credential_proxy::post_fetch).layer(DefaultBodyLimit::max(
                crate::credential_proxy::MAX_REQUEST_BYTES,
            )),
        )
        .into_router()
        .merge(api_routes(state.clone()))
        .merge(alertmanager_routes(state.clone()))
        .merge(admin_routes(state))
}

/// Alertmanager ingress for cluster workers and explicitly configured hosts.
pub(crate) fn alertmanager_routes(state: AppState) -> Router {
    HttpRoutes::new(state)
        .route(
            "/alerts/cluster",
            Permission::ClusterAlerts,
            post(alerts_cluster).layer(DefaultBodyLimit::max(MAX_WEBHOOK_BYTES + 1)),
        )
        .into_router()
}

/// The machine and device routes served by a worker pod or a `prism host`.
pub fn api_routes(state: AppState) -> Router {
    HttpRoutes::new(state)
        .dedupe_posts()
        .route("/v1/health", Permission::None, get(v1_health))
        .route(
            "/v1/events",
            Permission::Machine,
            post(post_event).layer(DefaultBodyLimit::max(MAX_EVENT_BODY_BYTES + 1)),
        )
        .route("/v1/ping", Permission::Machine, get(ping))
        .route(
            "/v1/threads/search",
            Permission::Mcp,
            get(crate::thread_reach::search_threads),
        )
        .route(
            "/v1/threads/{id}/conversation",
            Permission::Mcp,
            get(crate::threads::read_conversation)
                .post(crate::threads::send_conversation_message)
                .layer(DefaultBodyLimit::max(64 << 10)),
        )
        .route(
            "/v1/threads/{id}/retry",
            Permission::Mcp,
            post(crate::threads::retry_preparation).layer(DefaultBodyLimit::max(4 << 10)),
        )
        .route(
            "/v1/threads/{id}/read",
            Permission::Mcp,
            get(crate::live_watch::read_thread_page),
        )
        .route(
            "/v1/threads/{id}/reports",
            Permission::DevHost,
            post(crate::live_watch::post_report).layer(DefaultBodyLimit::max(16 << 10)),
        )
        .route(
            "/v1/live/watches",
            Permission::Mcp,
            get(crate::live_watch::list_watches)
                .post(crate::live_watch::create_watch)
                .layer(DefaultBodyLimit::max(16 << 10)),
        )
        .route(
            "/v1/live/watches/{id}",
            Permission::Mcp,
            axum::routing::delete(crate::live_watch::cancel_watch),
        )
        .route(
            "/v1/live/inbox",
            Permission::Mcp,
            get(crate::live_watch::get_inbox),
        )
        .route(
            "/v1/live/inbox/ack",
            Permission::Mcp,
            post(crate::live_watch::ack_inbox).layer(DefaultBodyLimit::max(16 << 10)),
        )
        .route(
            "/v1/spaces",
            Permission::Machine,
            get(crate::spaces::list_spaces).post(crate::spaces::create_space),
        )
        .route(
            "/v1/spaces/{id}",
            Permission::Machine,
            get(crate::spaces::get_space).delete(crate::spaces::delete_space),
        )
        .route(
            "/v1/spaces/{id}/suspend",
            Permission::Machine,
            post(crate::spaces::suspend_space),
        )
        .route(
            "/v1/spaces/{id}/wake",
            Permission::Machine,
            post(crate::spaces::wake_space),
        )
        .route(
            "/v1/spaces/{id}/threads",
            Permission::Machine,
            post(crate::spaces::attach_thread),
        )
        .route(
            "/v1/spaces/{id}/threads/{thread}",
            Permission::Machine,
            axum::routing::delete(crate::spaces::detach_thread),
        )
        .route(
            "/v1/notify",
            Permission::Machine,
            post(post_notify).layer(DefaultBodyLimit::max(MAX_NOTIFY_BODY_BYTES + 1)),
        )
        .route(
            "/v1/memories",
            Permission::MemoryRead,
            get(crate::memories::list_memories),
        )
        .route(
            "/v1/memories/{key}",
            Permission::MemoryWrite,
            get(crate::memories::get_memory)
                .put(crate::memories::put_memory)
                .delete(crate::memories::delete_memory),
        )
        .route(
            "/v1/threads/{id}/status",
            Permission::DevHost,
            get(crate::agent_status::get_status)
                .put(crate::agent_status::put_status)
                .delete(crate::agent_status::delete_status),
        )
        .route(
            "/mcp",
            Permission::Mcp,
            post(crate::mcp::handle_post)
                .delete(crate::mcp::handle_delete)
                .get(crate::mcp::handle_get)
                .layer(DefaultBodyLimit::max(crate::mcp::MAX_MCP_BODY_BYTES + 1)),
        )
        .route(
            "/v1/t3/client-session",
            Permission::Machine,
            put(put_t3_client_session),
        )
        .route(
            "/v1/t3/device-session",
            Permission::Machine,
            put(put_t3_device_session),
        )
        .route(
            "/v1/t3/device-sessions",
            Permission::Machine,
            get(get_t3_device_sessions),
        )
        .route(
            "/v1/t3/mcp-session",
            Permission::Machine,
            get(get_t3_mcp_session).put(put_t3_mcp_session),
        )
        .route(
            "/v1/android/release",
            Permission::None,
            get(crate::android::get_release),
        )
        .route(
            "/v1/android/release",
            Permission::ReleasePublisher,
            put(crate::android::put_release),
        )
        .route(
            "/v1/android/release.apk",
            Permission::None,
            get(crate::android::get_release_apk),
        )
        .route(
            "/v1/android/settings",
            Permission::SettingsPublisher,
            put(crate::android_settings::put_settings),
        )
        .route(
            "/v1/telemetry/write",
            Permission::TelemetryWrite,
            post(crate::telemetry::post_write)
                .layer(DefaultBodyLimit::max(crate::telemetry::MAX_BODY + 1)),
        )
        .route(
            "/v1/threads/start",
            Permission::Mcp,
            post(crate::device_api::start_agent).layer(DefaultBodyLimit::max(64 << 10)),
        )
        .route(
            "/v1/threads/live",
            Permission::Mcp,
            get(crate::live_threads::get_live),
        )
        .route(
            "/v1/threads/{id}/activity",
            Permission::Mcp,
            get(crate::live_threads::get_activity),
        )
        .route(
            "/v1/threads/{id}/messages",
            Permission::Mcp,
            post(crate::device_api::send_message).layer(DefaultBodyLimit::max(64 << 10)),
        )
        .route(
            "/v1/threads/{id}/stop",
            Permission::Mcp,
            post(crate::device_api::stop_agent).layer(DefaultBodyLimit::max(4 << 10)),
        )
        .route(
            "/v1/threads/{id}/organize",
            Permission::Mcp,
            post(crate::device_api::organize_thread).layer(DefaultBodyLimit::max(4 << 10)),
        )
        .route(
            "/v1/threads/{id}/questions/{question}/answer",
            Permission::Mcp,
            post(crate::device_api::answer_question).layer(DefaultBodyLimit::max(64 << 10)),
        )
        .route(
            "/v1/agents/{id}/attachments",
            Permission::DeviceUpload,
            post(crate::agent_attachments::upload).layer(DefaultBodyLimit::max(
                crate::agent_attachments::MAX_BYTES + 1,
            )),
        )
        .route(
            "/v1/telemetry/assistant-routes",
            Permission::TelemetryWrite,
            post(crate::assistant_routes::post_routes)
                .layer(DefaultBodyLimit::max(crate::assistant_routes::MAX_BODY)),
        )
        .route(
            "/v1/health-data/records",
            Permission::HealthWrite,
            post(crate::health_data::post_records)
                .layer(DefaultBodyLimit::max(crate::health_data::MAX_BODY)),
        )
        .route("/v1/chats", Permission::Chats, get(crate::chats::get_chats))
        .route(
            "/v1/chats/{id}",
            Permission::Chats,
            get(crate::chats::get_chat)
                .put(crate::chats::put_chat)
                .delete(crate::chats::delete_chat)
                .layer(DefaultBodyLimit::max(crate::chats::MAX_BODY)),
        )
        .route(
            "/v1/recordings/{id}/audio",
            Permission::RecordingWrite,
            put(crate::recordings::put_audio)
                .layer(DefaultBodyLimit::max(crate::recordings::MAX_AUDIO)),
        )
        .route(
            "/v1/recordings/{id}",
            Permission::RecordingWrite,
            put(crate::recordings::put_recording)
                .layer(DefaultBodyLimit::max(crate::recordings::MAX_BODY)),
        )
        .route(
            "/v1/machines/metrics",
            Permission::None,
            get(get_machine_metrics),
        )
        .into_router()
}

/// The `Idempotency-Key` a client sends with a POST: the answers this
/// server gave, by caller (a hash of its `Authorization`), path and key,
/// kept in memory for [`REPLAY_KEEP`]. A duplicate gets the first answer
/// again instead of running twice; one that arrives while the first still
/// runs waits for it. It is a best-effort extra and nothing relies on it:
/// the cache is this process's alone, bounded and lost on restart, and
/// behind the workers' ingress a duplicate can reach another pod. So the
/// CLI never resends a POST once any byte of it may have arrived
/// (`prism_cli::client::Client::send_to`).
#[derive(Clone, Default)]
pub struct Replays(Arc<std::sync::Mutex<std::collections::HashMap<String, ReplayEntry>>>);

type ReplayEntry = (std::time::Instant, Arc<tokio::sync::OnceCell<Answered>>);

#[derive(Clone)]
pub(crate) struct Answered {
    status: StatusCode,
    content_type: Option<axum::http::HeaderValue>,
    body: Bytes,
}

const REPLAY_KEEP: std::time::Duration = std::time::Duration::from_secs(10 * 60);
const REPLAY_MAX: usize = 4096;
const REPLAY_BODY_MAX: usize = 64 << 10;
pub const IDEMPOTENCY_KEY: &str = "idempotency-key";

pub async fn dedupe_replays(
    State(replays): State<Replays>,
    request: axum::extract::Request,
    next: axum::middleware::Next,
) -> Response {
    use sha2::Digest;
    let key = request
        .headers()
        .get(IDEMPOTENCY_KEY)
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|k| !k.is_empty() && k.len() <= 128)
        .map(str::to_owned);
    let Some(key) = key.filter(|_| request.method() == axum::http::Method::POST) else {
        return next.run(request).await;
    };
    let caller = request
        .headers()
        .get(axum::http::header::AUTHORIZATION)
        .map(|v| v.as_bytes().to_vec())
        .unwrap_or_default();
    let scope = format!(
        "{}\0{}\0{key}",
        hex::encode(sha2::Sha256::digest(&caller)),
        request.uri().path()
    );
    let cell = {
        let mut map = replays
            .0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let now = std::time::Instant::now();
        map.retain(|_, (at, _)| now.duration_since(*at) < REPLAY_KEEP);
        (map.len() < REPLAY_MAX || map.contains_key(&scope)).then(|| {
            Arc::clone(
                &map.entry(scope.clone())
                    .or_insert_with(|| (now, Arc::default()))
                    .1,
            )
        })
    };
    let Some(cell) = cell else {
        return next.run(request).await;
    };
    let answered = cell
        .get_or_init(|| async move {
            let (parts, body) = next.run(request).await.into_parts();
            Answered {
                status: parts.status,
                content_type: parts.headers.get(axum::http::header::CONTENT_TYPE).cloned(),
                body: axum::body::to_bytes(body, REPLAY_BODY_MAX)
                    .await
                    .unwrap_or_default(),
            }
        })
        .await
        .clone();
    // Not taken (429: Prism answers it only before writing anything): the
    // next resend runs it again. A 5xx may come after a write, so a resend
    // gets that answer again rather than running twice.
    if answered.status == StatusCode::TOO_MANY_REQUESTS {
        let mut map = replays
            .0
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if map.get(&scope).is_some_and(|(_, c)| Arc::ptr_eq(c, &cell)) {
            map.remove(&scope);
        }
    }
    let mut response = (answered.status, answered.body).into_response();
    if let Some(content_type) = answered.content_type {
        response
            .headers_mut()
            .insert(axum::http::header::CONTENT_TYPE, content_type);
    }
    response
}

/// The owner's admin routes (the admin token, `crate::admin`): a worker
/// serves them on its HTTP port, a `prism host` on loopback only.
pub fn admin_routes(state: AppState) -> Router {
    HttpRoutes::new(state)
        .route(
            "/v1/t3/pair",
            Permission::Admin,
            post(crate::admin::post_pair),
        )
        .route(
            "/v1/t3/unpair",
            Permission::Admin,
            post(crate::admin::post_unpair),
        )
        .route(
            "/v1/machines",
            Permission::Admin,
            get(crate::admin::get_machines),
        )
        .route(
            "/v1/rocky/contact",
            Permission::Admin,
            get(crate::admin::get_rocky_contact),
        )
        .route(
            "/v1/rocky/invite",
            Permission::Admin,
            post(crate::admin::post_rocky_invite),
        )
        .route(
            "/v1/rocky/peers",
            Permission::Admin,
            post(crate::admin::post_rocky_peers),
        )
        .route(
            "/v1/rocky/members",
            Permission::Admin,
            get(crate::admin::get_rocky_members),
        )
        .route(
            "/v1/rocky/sync",
            Permission::Admin,
            get(crate::admin::get_rocky_sync),
        )
        .route(
            "/v1/rocky/status",
            Permission::Admin,
            get(crate::admin::get_rocky_status),
        )
        .route(
            "/v1/rocky/unlink",
            Permission::Admin,
            post(crate::admin::post_rocky_unlink),
        )
        .route(
            "/v1/rocky/link-requests",
            Permission::Admin,
            get(crate::admin::get_rocky_link_requests),
        )
        .route(
            "/v1/rocky/mesh-leader",
            Permission::Admin,
            get(crate::admin::get_mesh_leader).put(crate::admin::put_mesh_leader),
        )
        .route(
            "/v1/rocky/approve-link",
            Permission::Admin,
            post(crate::admin::post_rocky_approve_link),
        )
        .into_router()
}

async fn health(State(state): State<AppState>) -> Json<crate::mesh::Answer> {
    Json(state.mesh_health.answer(state.node))
}

/// The readiness probe: an incomplete replica takes no traffic (webhooks,
/// the apps' API), so Alertmanager's retries reach a worker that can store
/// them. A merely busy one stays ready, or a slow cluster would take none.
async fn ready(State(state): State<AppState>) -> StatusCode {
    if *state.eligible.borrow() == Eligibility::Incomplete {
        StatusCode::SERVICE_UNAVAILABLE
    } else {
        StatusCode::OK
    }
}

/// Whether this worker takes the devices' requests. A device that gets no
/// `ok` within its 5 s runs its request itself (`docs/direct-fix.md`), so this
/// answers at once from the replica's last verdict, as `/ready` does, and
/// never waits for a read: a busy replica (Preempted, Timeout, a query that
/// takes seconds) still runs the requests, only an incomplete one doesn't.
async fn v1_health(State(state): State<AppState>) -> Response {
    if *state.eligible.borrow() == Eligibility::Incomplete {
        (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({ "ok": false })),
        )
            .into_response()
    } else {
        (StatusCode::OK, Json(json!({ "ok": true }))).into_response()
    }
}

/// `GET /v1/machines/metrics`: live host metrics pulled directly from
/// ClickHouse (cached briefly across clients) instead of replicated in Rocky.
/// A registered host this process's probes find live counts as online even
/// while its samples lag ([`crate::metrics::with_liveness`]).
async fn get_machine_metrics(State(state): State<AppState>) -> Response {
    let Some(source) = state.metrics.as_ref() else {
        return (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({
                "error": "Host metrics are not configured.",
                "code": "unavailable",
            })),
        )
            .into_response();
    };
    match source.current().await {
        Ok(view) => {
            let mut view = (*view).clone();
            crate::metrics::with_liveness(&mut view, &live_hosts(&state).await);
            (StatusCode::OK, Json(view)).into_response()
        }
        Err(err) => {
            eprintln!("prism-worker: reading host metrics from ClickHouse failed: {err}");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(json!({
                    "error": "Host metrics are temporarily unavailable.",
                    "code": "unavailable",
                })),
            )
                .into_response()
        }
    }
}

/// The registered hosts this process's own `/health` probes find live right
/// now ([`crate::host::watch_hosts`], in memory only), by the fleet host name
/// their metrics carry as `instance`. Empty while nothing has been probed yet
/// or the replica can't be read.
async fn live_hosts(state: &AppState) -> std::collections::BTreeSet<String> {
    let now = (state.now_fn)();
    state
        .client
        .hosts()
        .await
        .unwrap_or_default()
        .into_iter()
        .filter(|h| state.client.host_state(&h.machine, now) == rocky_prism::HostState::Live)
        .map(|h| h.machine)
        .collect()
}

/// Alertmanager's webhook. Any worker accepts it and writes the alert rows;
/// the leader numbers the episodes and wakes the phone.
async fn alerts_cluster(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    // As the Go server: a body without a length, empty or over 2 MiB is refused.
    let length = headers
        .get(axum::http::header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(0);
    if length == 0 || length > MAX_WEBHOOK_BYTES || body.len() > MAX_WEBHOOK_BYTES {
        return StatusCode::PAYLOAD_TOO_LARGE.into_response();
    }
    match state
        .client
        .record_alert_webhook(&body, (state.now_fn)())
        .await
    {
        Ok(()) => StatusCode::OK.into_response(),
        Err(AlertWebhookError::Invalid(reason)) => {
            eprintln!("prism-worker: invalid webhook: {reason}");
            StatusCode::BAD_REQUEST.into_response()
        }
        Err(err) => {
            eprintln!("prism-worker: webhook delivery failed; Alertmanager must retry: {err}");
            StatusCode::SERVICE_UNAVAILABLE.into_response()
        }
    }
}

/// Machine check reports (`prism run`).
async fn post_event(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    if body.len() > MAX_EVENT_BODY_BYTES {
        return (StatusCode::PAYLOAD_TOO_LARGE, "body too large").into_response();
    }
    let report: HostEventReport = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(_) => return (StatusCode::BAD_REQUEST, "invalid JSON").into_response(),
    };
    let check = report.check.trim().to_ascii_lowercase();
    // As the Go server answers `prism run`: 202 with the event, plain-text errors.
    match state
        .client
        .record_host_event(&machine, report, (state.now_fn)())
        .await
    {
        Ok(s) => (
            StatusCode::ACCEPTED,
            Json(json!({ "machine": machine, "check": check, "state": s })),
        )
            .into_response(),
        Err(HostEventError::Invalid(msg)) => (StatusCode::BAD_REQUEST, msg).into_response(),
        // 429 only when nothing was written: the CLI sends it again on 429
        // and on nothing else.
        Err(HostEventError::TooManyEvents) => (
            StatusCode::TOO_MANY_REQUESTS,
            "too many open events for this machine",
        )
            .into_response(),
        Err(HostEventError::NotTaken(err)) => {
            eprintln!("prism-worker: event report not taken: {err}");
            (
                StatusCode::TOO_MANY_REQUESTS,
                "busy, nothing recorded; try again",
            )
                .into_response()
        }
        // Something of it may be written (an `ok` report ends duplicate
        // episodes in separate writes): not to be sent again.
        Err(err) => {
            eprintln!("prism-worker: event report failed: {err}");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                "failed; it may be partly recorded",
            )
                .into_response()
        }
    }
}

#[derive(Deserialize)]
pub(crate) struct NotifyRequest {
    /// The sender's id for this notification: a retry with the same one
    /// sends nothing new.
    #[serde(default)]
    pub(crate) id: String,
    #[serde(default)]
    pub(crate) title: String,
    #[serde(default)]
    pub(crate) body: String,
    #[serde(default)]
    pub(crate) url: String,
    #[serde(default)]
    pub(crate) urgency: String,
}

pub(crate) struct RecordedNotification {
    pub(crate) id: String,
    pub(crate) urgency: String,
}

pub(crate) async fn record_notification(
    state: &AppState,
    source: &str,
    req: NotifyRequest,
    id_seed: &str,
) -> Result<RecordedNotification, (StatusCode, String)> {
    let (title, text, url) = (req.title.trim(), req.body.trim(), req.url.trim());
    if title.is_empty() && text.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "give a title or a body".into()));
    }
    let urgency = match req.urgency.trim().to_ascii_lowercase() {
        u if u.is_empty() => rocky_prism::URGENCY_NORMAL.to_string(),
        u if rocky_prism::URGENCIES.contains(&u.as_str()) => u,
        u => {
            return Err((
                StatusCode::BAD_REQUEST,
                format!(
                    "urgency {u:?} is not one of {}",
                    rocky_prism::URGENCIES.join(", ")
                ),
            ));
        }
    };
    if !url.is_empty() && !(url.starts_with("https://") || url.starts_with("http://")) {
        return Err((StatusCode::BAD_REQUEST, "url must be http(s)".into()));
    }
    let id = req.id.trim();
    if id.len() > 100
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
    {
        return Err((StatusCode::BAD_REQUEST, "invalid id".into()));
    }
    let now = (state.now_fn)();
    let id = if id.is_empty() {
        format!(
            "{now}-{}",
            rocky_prism::sha256_hex(id_seed).get(..12).unwrap_or("")
        )
    } else {
        id.to_string()
    };
    let event = rocky_prism::SubscriptionEventRow {
        id: format!("notify-{source}-{id}"),
        subscription_id: String::new(),
        title: rocky_prism::truncate(if title.is_empty() { source } else { title }, 200),
        body: rocky_prism::truncate(text, 1_000),
        url: url.to_string(),
        urgency: urgency.clone(),
        source: source.to_string(),
        at: now,
    };
    match state.client.record_machine_notification(&event).await {
        Ok(_) => Ok(RecordedNotification {
            id: event.id,
            urgency,
        }),
        Err(rocky_prism::PrismError::Conflict(msg)) => Err((StatusCode::TOO_MANY_REQUESTS, msg)),
        Err(err) => {
            eprintln!("prism-worker: a notification from {source} failed: {err}");
            Err((StatusCode::SERVICE_UNAVAILABLE, "try again".into()))
        }
    }
}

/// A machine notifies the owner (`prism notify`, `prism ring`): recorded as
/// subscriptions' notifications are, with the machine as its source, and
/// posted by the leader within a second (`subscription.fired`), so it rings
/// the phone when its urgency is `ring`.
async fn post_notify(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    if body.len() > MAX_NOTIFY_BODY_BYTES {
        return (StatusCode::PAYLOAD_TOO_LARGE, "body too large").into_response();
    }
    let req: NotifyRequest = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(_) => return (StatusCode::BAD_REQUEST, "invalid JSON").into_response(),
    };
    let seed = String::from_utf8_lossy(&body);
    match record_notification(&state, &machine, req, &seed).await {
        Ok(recorded) => (
            StatusCode::ACCEPTED,
            Json(json!({ "machine": machine, "id": recorded.id, "urgency": recorded.urgency })),
        )
            .into_response(),
        Err((status, msg)) => (status, msg).into_response(),
    }
}

/// `prism` checks its machine token (`GET /v1/ping`).
async fn ping(Extension(MachineIdentity(machine)): Extension<MachineIdentity>) -> Response {
    Json(json!({ "machine": machine })).into_response()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ClientSessionPayload {
    #[serde(default)]
    origin: String,
    #[serde(default)]
    token: String,
    #[serde(default)]
    environment_id: String,
    #[serde(default)]
    expires_at: i64,
}

/// Registers a machine's T3 client API session (`prism register-t3`).
async fn put_t3_client_session(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let req: ClientSessionPayload = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(_) => return (StatusCode::BAD_REQUEST, "invalid JSON").into_response(),
    };
    let row = T3ClientSessionRow {
        machine: machine.clone(),
        origin: req.origin,
        token: req.token,
        environment_id: req.environment_id,
        expires_at: req.expires_at,
    };
    match register_t3_client_session(&state.client, &state.cfg, &machine, row, (state.now_fn)())
        .await
    {
        Ok(()) => (StatusCode::OK, Json(json!({ "ok": true }))).into_response(),
        Err((status, msg)) => (status, Json(json!({ "error": msg }))).into_response(),
    }
}

/// Registers a device's session with this machine's T3 (`prism
/// register-t3-devices`, `crate::direct`).
async fn put_t3_device_session(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let Ok(payload) = serde_json::from_slice(&body) else {
        return (StatusCode::BAD_REQUEST, "invalid JSON").into_response();
    };
    match crate::direct::register_device_session(
        &state.client,
        &state.cfg,
        &machine,
        payload,
        (state.now_fn)(),
    )
    .await
    {
        Ok(()) => (StatusCode::OK, Json(json!({ "ok": true }))).into_response(),
        Err((status, msg)) => (status, Json(json!({ "error": msg }))).into_response(),
    }
}

/// When the devices' sessions with this machine's T3 expire.
async fn get_t3_device_sessions(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
) -> Response {
    match crate::direct::device_session_expiries(
        &state.client,
        &state.cfg,
        &machine,
        (state.now_fn)(),
    )
    .await
    {
        Ok(body) => (StatusCode::OK, Json(body)).into_response(),
        Err(err) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

/// Whether the workers want an MCP session from this machine, and when
/// theirs expires (`prism register-t3-mcp`).
async fn get_t3_mcp_session(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
) -> Response {
    match crate::pairing::host_session_state(&state.client, &state.cfg, &machine, (state.now_fn)())
        .await
    {
        Ok(body) => (StatusCode::OK, Json(body)).into_response(),
        Err(err) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(json!({ "error": err.to_string() })),
        )
            .into_response(),
    }
}

/// Registers the workers' MCP session with this machine's T3, which the
/// machine minted itself (`prism register-t3-mcp`).
async fn put_t3_mcp_session(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let Ok(payload) = serde_json::from_slice(&body) else {
        return (StatusCode::BAD_REQUEST, "invalid JSON").into_response();
    };
    match crate::pairing::register_host_session(
        &state.client,
        &state.cfg,
        &machine,
        payload,
        (state.now_fn)(),
    )
    .await
    {
        Ok(()) => (StatusCode::OK, Json(json!({ "ok": true }))).into_response(),
        Err((status, msg)) => (status, Json(json!({ "error": msg }))).into_response(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use tower::ServiceExt;

    /// A POST resent with its `Idempotency-Key` gets the first answer and
    /// runs once, even while the first still runs; another caller's key, a
    /// request without one, and a resend after 429 run again. A 503 may
    /// follow a write, so a resend after it gets the 503 again.
    #[tokio::test]
    async fn a_resent_post_with_its_key_runs_once() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let runs = Arc::new(AtomicUsize::new(0));
        let counted = Arc::clone(&runs);
        let fail_next = Arc::new(std::sync::atomic::AtomicU16::new(0));
        let failing = Arc::clone(&fail_next);
        let app = Router::new()
            .route(
                "/v1/events",
                post(move || {
                    let counted = Arc::clone(&counted);
                    let failing = Arc::clone(&failing);
                    async move {
                        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                        let n = counted.fetch_add(1, Ordering::SeqCst) + 1;
                        match failing.swap(0, Ordering::SeqCst) {
                            429 => return (StatusCode::TOO_MANY_REQUESTS, "busy".to_string()),
                            503 => {
                                return (StatusCode::SERVICE_UNAVAILABLE, "failed".to_string());
                            }
                            _ => {}
                        }
                        (StatusCode::ACCEPTED, format!("{{\"run\":{n}}}"))
                    }
                }),
            )
            .layer(axum::middleware::from_fn_with_state(
                Replays::default(),
                dedupe_replays,
            ));
        let send = |auth: &'static str, key: Option<&'static str>| {
            let app = app.clone();
            async move {
                let mut req = Request::builder()
                    .method("POST")
                    .uri("/v1/events")
                    .header("authorization", auth);
                if let Some(key) = key {
                    req = req.header(IDEMPOTENCY_KEY, key);
                }
                let res = app
                    .oneshot(req.body(Body::empty()).expect("req"))
                    .await
                    .expect("response");
                let status = res.status();
                let body = res.into_body().collect().await.expect("body").to_bytes();
                (status, String::from_utf8_lossy(&body).into_owned())
            }
        };
        let (a, b) = tokio::join!(send("Bearer m1", Some("k1")), send("Bearer m1", Some("k1")));
        assert_eq!(a, (StatusCode::ACCEPTED, r#"{"run":1}"#.into()));
        assert_eq!(b, a, "the concurrent resend waited for the first");
        assert_eq!(send("Bearer m1", Some("k1")).await, a, "a later resend");
        assert_eq!(runs.load(Ordering::SeqCst), 1);
        assert_eq!(
            send("Bearer m2", Some("k1")).await.1,
            r#"{"run":2}"#,
            "another caller"
        );
        assert_eq!(send("Bearer m1", None).await.1, r#"{"run":3}"#, "no key");
        fail_next.store(429, Ordering::SeqCst);
        assert_eq!(
            send("Bearer m1", Some("k2")).await.0,
            StatusCode::TOO_MANY_REQUESTS
        );
        assert_eq!(
            send("Bearer m1", Some("k2")).await,
            (StatusCode::ACCEPTED, r#"{"run":5}"#.into()),
            "not taken the first time: run again"
        );
        fail_next.store(503, Ordering::SeqCst);
        assert_eq!(
            send("Bearer m1", Some("k3")).await,
            (StatusCode::SERVICE_UNAVAILABLE, "failed".into())
        );
        assert_eq!(
            send("Bearer m1", Some("k3")).await,
            (StatusCode::SERVICE_UNAVAILABLE, "failed".into()),
            "it may have written: the same answer, not a second run"
        );
        assert_eq!(runs.load(Ordering::SeqCst), 6);
    }

    #[tokio::test]
    async fn ready_follows_the_replica_and_health_does_not() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let (eligible, rx) = watch::channel(Eligibility::Unknown);
        let app = router(AppState::new(Arc::clone(&client), None).with_eligibility(rx));
        let status = |uri: &'static str| {
            let app = app.clone();
            async move {
                app.oneshot(
                    Request::builder()
                        .uri(uri)
                        .body(Body::empty())
                        .expect("req"),
                )
                .await
                .expect("response")
                .status()
            }
        };
        assert_eq!(
            status("/ready").await,
            StatusCode::OK,
            "unknown still serves"
        );
        eligible.send_replace(Eligibility::Incomplete);
        assert_eq!(status("/ready").await, StatusCode::SERVICE_UNAVAILABLE);
        assert_eq!(
            status("/health").await,
            StatusCode::OK,
            "liveness is unaffected"
        );
        eligible.send_replace(Eligibility::Ready);
        assert_eq!(status("/ready").await, StatusCode::OK);
    }

    /// The devices' reachability check (`GET /v1/health`, 5 s) follows the
    /// replica's verdict like `/ready` and reads nothing. It used to run a
    /// `SELECT 1`, which a busy replica took over 5 s to answer (measured on
    /// all three workers on 2026-11-24), so the phone took workers that were
    /// up and leading for unreachable and ran its request itself.
    #[tokio::test]
    async fn v1_health_answers_from_the_replica_verdict() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let (eligible, rx) = watch::channel(Eligibility::Unknown);
        let app = router(AppState::new(Arc::clone(&client), None).with_eligibility(rx));
        let health = || {
            let app = app.clone();
            async move {
                let res = app
                    .oneshot(
                        Request::builder()
                            .uri("/v1/health")
                            .body(Body::empty())
                            .expect("req"),
                    )
                    .await
                    .expect("response");
                let status = res.status();
                let bytes = res.into_body().collect().await.expect("body").to_bytes();
                let v: serde_json::Value = serde_json::from_slice(&bytes).expect("json");
                (status, v["ok"].clone())
            }
        };
        assert_eq!(health().await, (StatusCode::OK, json!(true)), "busy so far");
        eligible.send_replace(Eligibility::Incomplete);
        assert_eq!(
            health().await,
            (StatusCode::SERVICE_UNAVAILABLE, json!(false)),
            "an incomplete replica can't run the requests, though SELECT 1 works"
        );
        eligible.send_replace(Eligibility::Ready);
        assert_eq!(health().await, (StatusCode::OK, json!(true)));
    }

    #[tokio::test]
    async fn health_and_sync_endpoints() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let key = b"test-event-key-0123456789abcdef0123456789".to_vec();
        let token = machine_token(&key, "demo-mb").expect("machine_token");
        let app = router(AppState::new(Arc::clone(&client), Some(key)));

        // GET /health
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/health")
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("health");
        assert_eq!(res.status(), StatusCode::OK);

        // GET /v1/health
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/health")
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("v1 health");
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.expect("body").to_bytes();
        let v: serde_json::Value = serde_json::from_slice(&bytes).expect("json");
        assert_eq!(v["ok"], true);

        // A machine route without auth -> 401
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/ping")
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("unauth");
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);

        // ... and with the machine's token -> 200
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/ping")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .expect("req"),
            )
            .await
            .expect("ping");
        assert_eq!(res.status(), StatusCode::OK);

        // T3 runs placement itself now: the old sync route is gone.
        let res = app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/placement/sync")
                    .header("authorization", format!("Bearer {token}"))
                    .header("content-type", "application/json")
                    .body(Body::from("{}"))
                    .expect("req"),
            )
            .await
            .expect("sync");
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
    }

    async fn post_webhook(app: &Router, body: &str, auth: Option<&str>) -> StatusCode {
        let mut req = Request::builder()
            .method("POST")
            .uri("/alerts/cluster")
            .header("content-type", "application/json")
            .header("content-length", body.len().to_string());
        if let Some(auth) = auth {
            req = req.header("authorization", auth);
        }
        app.clone()
            .oneshot(req.body(Body::from(body.to_string())).expect("req"))
            .await
            .expect("webhook")
            .status()
    }

    #[tokio::test]
    async fn alertmanager_webhook() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let app = router(AppState::new(Arc::clone(&client), None));
        let firing = serde_json::json!({"status": "firing", "alerts": [{
            "labels": {"alertname": "PodCrashLooping", "pod": "x"},
            "startsAt": "2026-11-21T10:00:00Z"}]})
        .to_string();
        assert_eq!(post_webhook(&app, &firing, None).await, StatusCode::OK);
        assert_eq!(post_webhook(&app, &firing, None).await, StatusCode::OK);
        let alerts = client
            .list_alerts(rocky_prism::AlertFilter::Open)
            .await
            .expect("list");
        assert_eq!(alerts.len(), 1);
        assert_eq!(alerts[0].category, "Workloads");
        assert_eq!(
            post_webhook(&app, "{nope", None).await,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            post_webhook(&app, "", None).await,
            StatusCode::PAYLOAD_TOO_LARGE
        );
        let huge = format!("{{\"pad\": \"{}\"}}", "x".repeat(MAX_WEBHOOK_BYTES));
        assert_eq!(
            post_webhook(&app, &huge, None).await,
            StatusCode::PAYLOAD_TOO_LARGE
        );

        // With PRISM_ALERTS_TOKEN set, the webhook needs it.
        let app =
            router(AppState::new(Arc::clone(&client), None).with_alerts_token(Some("hook".into())));
        assert_eq!(
            post_webhook(&app, &firing, None).await,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            post_webhook(&app, &firing, Some("Bearer wrong")).await,
            StatusCode::UNAUTHORIZED
        );
        assert_eq!(
            post_webhook(&app, &firing, Some("Bearer hook")).await,
            StatusCode::OK
        );
    }

    #[tokio::test]
    async fn host_events_and_ping() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let key = b"test-event-key-0123456789abcdef0123456789";
        let state = AppState::new(Arc::clone(&client), Some(key.to_vec()));
        let app = router(state);

        let host_token = machine_token(key, "home-mac").unwrap();

        // 1. POST /v1/events requires a valid token
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/events")
                    .header("content-type", "application/json")
                    .body(Body::from(
                        json!({"check": "disk", "status": "failed", "summary": "95% full"})
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);

        // Valid POST /v1/events opens a HostCheckFailed alert
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/events")
                    .header("authorization", format!("Bearer {host_token}"))
                    .header("content-type", "application/json")
                    .body(Body::from(
                        json!({"check": "disk", "status": "failed", "summary": "95% full"})
                            .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::ACCEPTED);
        let body = res.into_body().collect().await.unwrap().to_bytes();
        let body: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(
            body,
            json!({"machine": "home-mac", "check": "disk", "state": "firing"})
        );
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/ping")
                    .header("authorization", format!("Bearer {host_token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let body = res.into_body().collect().await.unwrap().to_bytes();
        assert_eq!(body.as_ref(), br#"{"machine":"home-mac"}"#);
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/ping")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
        let open = client
            .list_alerts(rocky_prism::AlertFilter::Open)
            .await
            .unwrap();
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].name, "disk");
    }

    #[tokio::test]
    async fn machines_notify_the_owner_once_per_id() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let key = b"test-event-key-0123456789abcdef0123456789";
        let app = router(AppState::new(Arc::clone(&client), Some(key.to_vec())));
        let token = machine_token(key, "demo-mb").unwrap();
        let notify = |body: serde_json::Value, auth: Option<&str>| {
            let mut req = Request::builder()
                .method("POST")
                .uri("/v1/notify")
                .header("content-type", "application/json");
            if let Some(t) = auth {
                req = req.header("authorization", format!("Bearer {t}"));
            }
            app.clone()
                .oneshot(req.body(Body::from(body.to_string())).unwrap())
        };
        let ring =
            json!({"id": "abc", "title": "Deploy failed", "body": "exit 1", "urgency": "ring"});
        assert_eq!(
            notify(ring.clone(), None).await.unwrap().status(),
            StatusCode::UNAUTHORIZED
        );
        let res = notify(ring.clone(), Some(&token)).await.unwrap();
        assert_eq!(res.status(), StatusCode::ACCEPTED);
        let body = res.into_body().collect().await.unwrap().to_bytes();
        let body: serde_json::Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(
            body,
            json!({"machine": "demo-mb", "id": "notify-demo-mb-abc", "urgency": "ring"})
        );
        // The client's retry: nothing new.
        assert_eq!(
            notify(ring, Some(&token)).await.unwrap().status(),
            StatusCode::ACCEPTED
        );
        let events = client.subscription_events(0, 10).await.unwrap();
        assert_eq!(events.len(), 1);
        assert_eq!(
            (
                events[0].title.as_str(),
                events[0].urgency.as_str(),
                events[0].source.as_str(),
                events[0].subscription_id.as_str()
            ),
            ("Deploy failed", "ring", "demo-mb", "")
        );
        // Checked: an urgency, a link, something to say.
        for bad in [
            json!({"title": "x", "urgency": "loud"}),
            json!({"title": "x", "url": "file:///etc/passwd"}),
            json!({"title": " ", "body": ""}),
            json!({"id": "a/b", "title": "x"}),
        ] {
            assert_eq!(
                notify(bad.clone(), Some(&token)).await.unwrap().status(),
                StatusCode::BAD_REQUEST,
                "{bad}"
            );
        }
        // At most 30 an hour per machine.
        for i in 1..rocky_prism::MACHINE_NOTIFY_PER_HOUR {
            let res = notify(json!({"id": format!("n{i}"), "title": "x"}), Some(&token))
                .await
                .unwrap();
            assert_eq!(res.status(), StatusCode::ACCEPTED);
        }
        let res = notify(json!({"id": "one-too-many", "title": "x"}), Some(&token))
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::TOO_MANY_REQUESTS);
    }

    #[tokio::test]
    async fn machine_metrics_endpoint_pulls_from_clickhouse() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );

        // Without metrics_url configured, GET /v1/machines/metrics returns 503.
        let unconfigured = router(AppState::new(Arc::clone(&client), None));
        let res = unconfigured
            .oneshot(
                Request::builder()
                    .uri("/v1/machines/metrics")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::SERVICE_UNAVAILABLE);

        // With metrics_url configured, GET /v1/machines/metrics pulls from ClickHouse.
        let prom = Router::new()
            .route(
                "/api/v1/query",
                get(
                    |axum::extract::Query(q): axum::extract::Query<
                        std::collections::BTreeMap<String, String>,
                    >| async move {
                        let expr = q.get("query").map(String::as_str).unwrap_or("");
                        let result = if expr.contains("node_time_seconds") {
                            json!([{"metric": {"instance": "demo-mb"}, "value": [1000, "995"]}])
                        } else if expr.contains("node_cpu_seconds_total") && expr.contains("count")
                        {
                            json!([{"metric": {"instance": "demo-mb"}, "value": [1000, "12"]}])
                        } else {
                            json!([])
                        };
                        Json(json!({"status": "success", "data": {"result": result}}))
                    },
                ),
            )
            .route(
                "/api/v1/query_range",
                get(|| async { Json(json!({"status": "success", "data": {"result": []}})) }),
            );
        let prom_url = crate::testutil::serve(prom).await;
        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.metrics_url = prom_url;
        let mut state = AppState::new(Arc::clone(&client), None);
        state.now_fn = Arc::new(|| 1000);
        let app = router(state.with_config(Arc::new(cfg)));

        let res = app
            .oneshot(
                Request::builder()
                    .uri("/v1/machines/metrics")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        let body: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(body["time"], 1000);
        assert_eq!(body["hosts"][0]["name"], "demo-mb");
        assert_eq!(body["hosts"][0]["cores"], 12);
    }

    #[tokio::test]
    async fn machine_metrics_count_a_live_host_with_lagging_samples_as_online() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let now = 10_000;
        for machine in ["demo-tp", "demo-mb"] {
            let entry = rocky_prism::HostEntry {
                machine: machine.into(),
                contact: format!("rocky://peer/{machine}"),
                registered_at: now,
                ..Default::default()
            };
            client
                .set_setting(
                    &format!("{}{machine}", rocky_prism::HOST_SETTING_PREFIX),
                    &serde_json::to_string(&entry).expect("json"),
                    now,
                )
                .await
                .expect("register host");
        }
        // demo-tp answers its probes but its newest sample is an hour old (a
        // vmagent backlog); demo-mb's samples are fresh but its probe failed.
        client.note_host_probe("demo-tp", rocky_prism::Probe::Answered, now);
        client.note_host_probe("demo-mb", rocky_prism::Probe::Failed, now);

        let prom = Router::new()
            .route(
                "/api/v1/query",
                get(
                    |axum::extract::Query(q): axum::extract::Query<
                        std::collections::BTreeMap<String, String>,
                    >| async move {
                        let expr = q.get("query").map(String::as_str).unwrap_or("");
                        let result = if expr.contains("node_time_seconds") {
                            json!([
                                {"metric": {"instance": "demo-tp"}, "value": [10000, "6400"]},
                                {"metric": {"instance": "demo-mb"}, "value": [10000, "9990"]},
                                {"metric": {"instance": "gone"}, "value": [10000, "6400"]}
                            ])
                        } else {
                            json!([])
                        };
                        Json(json!({"status": "success", "data": {"result": result}}))
                    },
                ),
            )
            .route(
                "/api/v1/query_range",
                get(|| async { Json(json!({"status": "success", "data": {"result": []}})) }),
            );
        let mut cfg = Config::parse("{}").expect("cfg");
        cfg.metrics_url = crate::testutil::serve(prom).await;
        let mut state = AppState::new(Arc::clone(&client), None);
        state.now_fn = Arc::new(move || now);
        let app = router(state.with_config(Arc::new(cfg)));

        let res = app
            .oneshot(
                Request::builder()
                    .uri("/v1/machines/metrics")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        let body: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        let state: std::collections::BTreeMap<String, (bool, bool)> = body["hosts"]
            .as_array()
            .unwrap()
            .iter()
            .map(|h| {
                (
                    h["name"].as_str().unwrap().to_string(),
                    (
                        h["online"].as_bool().unwrap(),
                        h["metricsDelayed"].as_bool().unwrap(),
                    ),
                )
            })
            .collect();
        assert_eq!(state["demo-tp"], (true, true));
        assert_eq!(state["demo-mb"], (true, false));
        assert_eq!(state["gone"], (false, false));
    }
}
