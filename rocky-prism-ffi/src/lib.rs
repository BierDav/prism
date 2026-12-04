//! rocky-prism for the Android and Mac apps, through UniFFI.
//!
//! gobley's bindgen (`uniffi-bindgen/`) turns this into Kotlin Multiplatform
//! sources for `shared/` (package `at.quickme.prism.rocky`): JNA on the JVM
//! and Android, cinterop on Kotlin/Native. Every function here is a Kotlin
//! `suspend fun` (an `async` function in Swift through PrismShared.framework).
//!
//! The futures run on this library's own tokio runtime, which Rocky and
//! rocky-tcp need; Kotlin only polls a handle to them. Cancelling the
//! coroutine aborts the task.
//!
//! Structured values cross as JSON in the HTTP API's shapes
//! (`docs/prism-api.md`): the placement view is `GET /v1/placement`'s body,
//! and each edit takes the body its `PUT` takes. `shared/` already models
//! those (`Api.kt`), so the apps decode them with the serializers they use
//! for the server, and keep one model while both paths exist.

use rocky_prism::automations::AutomationRow;
use rocky_prism::micro_apps::{MicroAppKind, MicroAppSpaceState, RegisteredMicroApp};
use rocky_prism::space_threads::SpaceThreadView;
use rocky_prism::spaces::SpaceRow;
use rocky_prism::{
    PlacementPolicy, PrismClient, PrismError, PutPlacementProfileRequest,
    SetPlacementActionsRequest,
};
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, LazyLock};
use std::task::{Context, Poll};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::runtime::Runtime;
use tokio::sync::RwLock;
use tokio::task::JoinHandle;

mod api;

pub use api::{ApiRequest, ApiResponse};

uniffi::setup_scaffolding!();

static RUNTIME: LazyLock<Runtime> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .thread_name("rocky-prism")
        .enable_all()
        .build()
        .expect("rocky-prism-ffi: starting the tokio runtime")
});

/// What a replica call fails with. Kotlin sees one exception class per
/// variant (`ReplicaException.NotFound`, …), each with the message.
#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum ReplicaError {
    /// The input was refused (an invalid profile id, a policy out of range).
    #[error("{0}")]
    InvalidInput(String),
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    /// Rocky failed: opening, reading, writing, or the network.
    #[error("storage error: {0}")]
    Storage(String),
    /// The replica was closed.
    #[error("the replica is closed")]
    Closed,
    /// A JSON argument didn't parse.
    #[error("invalid JSON: {0}")]
    Json(String),
}

impl From<PrismError> for ReplicaError {
    fn from(err: PrismError) -> Self {
        match err {
            PrismError::InvalidInput(m) => Self::InvalidInput(m),
            PrismError::Conflict(m) => Self::Conflict(m),
            PrismError::NotFound => Self::NotFound,
            PrismError::Storage(m)
            | PrismError::SchemaMismatch(m)
            | PrismError::Unavailable(m)
            | PrismError::OldReplica(m)
            | PrismError::JoinUnfinished(m)
            | PrismError::BrokenReplica(m) => Self::Storage(m),
        }
    }
}

impl From<serde_json::Error> for ReplicaError {
    fn from(err: serde_json::Error) -> Self {
        Self::Json(err.to_string())
    }
}

/// Runs `future` on the runtime; dropping the returned future aborts it.
async fn on_runtime<T, F>(future: F) -> Result<T, ReplicaError>
where
    T: Send + 'static,
    F: Future<Output = Result<T, ReplicaError>> + Send + 'static,
{
    AbortOnDrop(RUNTIME.spawn(future)).await
}

struct AbortOnDrop<T>(JoinHandle<Result<T, ReplicaError>>);

impl<T> Future for AbortOnDrop<T> {
    type Output = Result<T, ReplicaError>;
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        Pin::new(&mut self.0).poll(cx).map(|joined| {
            joined.unwrap_or_else(|err| Err(ReplicaError::Storage(format!("task failed: {err}"))))
        })
    }
}

impl<T> Drop for AbortOnDrop<T> {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// Rocky reports a write as `Revoked` while the session's authority changes
/// under it, typically during a new device's first syncs; the same write
/// succeeds once the new authority is in place, so writes retry it briefly.
async fn retrying<T, F, Fut>(mut write: F) -> Result<T, ReplicaError>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = Result<T, PrismError>>,
{
    let mut attempt = 0u64;
    loop {
        match write().await {
            Err(PrismError::Unavailable(_)) if attempt < 20 => {
                attempt += 1;
                tokio::time::sleep(Duration::from_millis(50 * attempt)).await;
            }
            // A revocation that Rocky reports outside a SQL failure.
            Err(PrismError::Storage(message)) if message.contains("Revoked") && attempt < 20 => {
                attempt += 1;
                tokio::time::sleep(Duration::from_millis(50 * attempt)).await;
            }
            other => return other.map_err(ReplicaError::from),
        }
    }
}

fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn automation_json(row: AutomationRow) -> serde_json::Value {
    let micro_app = row.micro_app();
    serde_json::json!({
        "id": row.id,
        "name": row.name,
        "description": row.description,
        "triggerKind": row.trigger_kind,
        "intervalSecs": row.interval_secs,
        "microApp": micro_app,
        "enabled": row.enabled,
        "host": row.host,
        "status": row.status,
        "lastError": row.last_error,
        "updatedAt": row.updated_at,
    })
}

/// The domain micro-apps and publications are served under, as the leader
/// writes it (`publish.links`, worker/src/publications.rs); `quickme.at`
/// until it has.
async fn publish_domain(client: &PrismClient) -> String {
    client
        .get_setting(prism_worker::publications::PUBLISH_LINKS_SETTING)
        .await
        .ok()
        .flatten()
        .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok())
        .and_then(|v| v["domain"].as_str().map(str::to_owned))
        .filter(|d| !d.is_empty())
        .unwrap_or_else(|| api::PUBLISH_DOMAIN.to_owned())
}

/// An HTTP micro-app's URL, as the worker routes it (`PublishConfig::url`).
fn micro_app_url(app: &RegisteredMicroApp, domain: &str) -> String {
    if app.config.kind == MicroAppKind::Http {
        format!("https://{}.{domain}/", app.config.name)
    } else {
        String::new()
    }
}

fn micro_app_json(
    app: &RegisteredMicroApp,
    state: MicroAppSpaceState,
    domain: &str,
) -> serde_json::Value {
    serde_json::json!({
        "name": app.config.name,
        "machine": app.machine,
        "kind": app.config.kind,
        "port": app.config.port,
        "auth": app.config.auth,
        "card": app.config.card,
        "spaceId": app.config.space_id,
        "ephemeral": app.config.ephemeral,
        "state": state,
        "url": micro_app_url(app, domain),
    })
}

/// A Space's micro-app: an HTTP app registered by the Space's own host for
/// exactly this Space's id. Nothing is matched by name.
fn space_micro_app<'a>(
    space: &SpaceRow,
    apps: &'a [RegisteredMicroApp],
) -> Option<&'a RegisteredMicroApp> {
    apps.iter().find(|app| {
        app.config.kind == MicroAppKind::Http
            && app.machine == space.host
            && app.config.space_id.as_deref() == Some(space.id.as_str())
    })
}

fn space_overview_json(
    space: &SpaceRow,
    apps: &[RegisteredMicroApp],
    threads: &[SpaceThreadView],
    domain: &str,
) -> serde_json::Value {
    let micro_app = space_micro_app(space, apps);
    let threads: Vec<serde_json::Value> = threads
        .iter()
        .filter(|t| t.space_id == space.id)
        .take(10)
        .map(|t| {
            serde_json::json!({
                "threadId": t.thread_id,
                "title": t.title,
                "status": t.status,
                "running": t.running,
                "host": t.host,
                "environmentId": t.environment_id,
                "updatedAt": t.updated_at,
            })
        })
        .collect();

    serde_json::json!({
        "id": space.id,
        "name": space.name,
        "host": space.host,
        "status": space.status,
        "workPath": space.work_path,
        "repoUrl": space.repo_url,
        "branch": space.branch,
        "microAppName": micro_app.map(|a| a.config.name.clone()).unwrap_or_default(),
        "microAppUrl": micro_app.map(|a| micro_app_url(a, domain)).unwrap_or_default(),
        "threads": threads,
        "updatedAt": space.updated_at,
    })
}

/// A QR code: `size` × `size` modules, row by row, `true` for dark.
#[derive(Clone, Debug, PartialEq, Eq, uniffi::Record)]
pub struct QrModules {
    pub size: u32,
    pub modules: Vec<bool>,
}

/// The QR code of `text` (a publication's link), at error correction level
/// M, for the apps to draw: the modules only, without the quiet zone, which
/// the drawing leaves around them (four modules).
#[uniffi::export]
pub fn qr_modules(text: String) -> Result<QrModules, ReplicaError> {
    let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M)
        .map_err(|e| ReplicaError::InvalidInput(format!("no QR code for that text: {e}")))?;
    Ok(QrModules {
        size: code.width() as u32,
        modules: code
            .to_colors()
            .into_iter()
            .map(|c| c == qrcode::Color::Dark)
            .collect(),
    })
}

/// Opens the replica in `directory`, creating an empty database (seeded with
/// the default profiles) when the directory is missing or empty.
///
/// With `dial`, the replica gets a rocky-tcp attachment with WebSockets (see
/// [`device_attachment`]). Without it the replica stays local.
#[uniffi::export]
pub async fn open_replica(directory: String, dial: bool) -> Result<Arc<Replica>, ReplicaError> {
    on_runtime(async move {
        let attachment = match dial {
            true => Some(device_attachment().await?),
            false => None,
        };
        let network = attachment
            .as_ref()
            .map(|a| rocky_sdk::Network::Borrowed(a.transport()));
        let client = match PrismClient::open_or_create(directory, network).await {
            Ok(client) => client,
            Err(err) => {
                if let Some(attachment) = attachment {
                    attachment.close().await;
                }
                return Err(err.into());
            }
        };
        Ok(Arc::new(Replica {
            client: RwLock::new(Some(Arc::new(client))),
            attachment,
            peer_sync: std::sync::Mutex::new(None),
        }))
    })
    .await
}

/// A phone's or a Mac's network: it only dials, the hosts' `tcp://` contacts
/// and the workers' `wss://` routes (docs/worker.md), and syncs over the
/// links it opens. A dial-only attachment advertises no route, so no peer
/// learns one for it or tries to dial it.
async fn device_attachment() -> Result<rocky_tcp::Attachment, ReplicaError> {
    rocky_tcp::Options::dialer()
        .start()
        .await
        .map_err(|err| ReplicaError::Storage(format!("starting rocky-tcp: {err}")))
}

/// Opens this device's enrolled replica in `directory`: installed from
/// `provisioning` (`prism-device-v1:...`, minted by fleet with
/// `prism-worker provision`) on the first open, reused afterwards. `peers`
/// are the configured contacts (hosts and/or workers). Before it returns, the
/// replica adds one contact per node: a host's current registration, else
/// the configured contact, so a host that moved keeps its new address across
/// restarts. While open, it adds newly registered hosts by itself
/// ([`rocky_prism::HostPeerSync`]); it never removes a peer.
#[uniffi::export]
pub async fn open_provisioned_replica(
    directory: String,
    provisioning: String,
    peers: Vec<String>,
) -> Result<Arc<Replica>, ReplicaError> {
    on_runtime(async move {
        let attachment = device_attachment().await?;
        let network = rocky_sdk::Network::Borrowed(attachment.transport());
        match PrismClient::open_invited(directory, provisioning, Some(network)).await {
            Ok(client) => {
                let client = Arc::new(client);
                let mut sync = rocky_prism::HostPeerSync::new(peers);
                // The configured contacts aren't applied blindly: a stale one
                // would replace a moved host's registered route.
                match sync.reconcile(&client).await {
                    Ok(report) => {
                        for skipped in report.skipped {
                            eprintln!("prism: skipped a peer: {skipped}");
                        }
                    }
                    // The watcher tries again.
                    Err(err) => eprintln!("prism: adding the peers failed: {err}"),
                }
                let watched = Arc::clone(&client);
                let peer_sync = RUNTIME.spawn(async move { sync.run(&watched).await });
                Ok(Arc::new(Replica {
                    client: RwLock::new(Some(client)),
                    attachment: Some(attachment),
                    peer_sync: std::sync::Mutex::new(Some(peer_sync)),
                }))
            }
            Err(err) => {
                attachment.close().await;
                Err(err.into())
            }
        }
    })
    .await
}

/// A local Rocky replica of Prism's database.
#[derive(uniffi::Object)]
pub struct Replica {
    client: RwLock<Option<Arc<PrismClient>>>,
    attachment: Option<rocky_tcp::Attachment>,
    peer_sync: std::sync::Mutex<Option<JoinHandle<()>>>,
}

impl Drop for Replica {
    fn drop(&mut self) {
        if let Some(handle) = self
            .peer_sync
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
        {
            handle.abort();
        }
    }
}

impl Replica {
    async fn client(&self) -> Result<Arc<PrismClient>, ReplicaError> {
        self.client.read().await.clone().ok_or(ReplicaError::Closed)
    }

    /// The routes this replica dials each peer at, by node (lowercase hex).
    /// Not exported to the apps: for the tests.
    #[doc(hidden)]
    pub async fn peer_routes(
        &self,
    ) -> Result<std::collections::BTreeMap<String, Vec<String>>, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move { Ok(client.peer_routes().await?) }).await
    }

    /// The nodes (hex) this replica lists as peers. Not exported to the
    /// apps: for the tests.
    #[doc(hidden)]
    pub async fn peer_nodes(&self) -> Result<Vec<String>, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            Ok(client
                .peer_devices()
                .await?
                .into_iter()
                .map(|device| device.key().to_hex())
                .collect())
        })
        .await
    }
}

#[uniffi::export]
impl Replica {
    /// Closes the database and the network. Calls still running finish first
    /// (up to five seconds); calls after this fail with `Closed`. (Not
    /// `close`: the Kotlin object's `close()` is AutoCloseable's, which frees
    /// the handle.)
    pub async fn shutdown(&self) -> Result<(), ReplicaError> {
        if let Some(handle) = self
            .peer_sync
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .take()
        {
            handle.abort();
        }
        let Some(mut client) = self.client.write().await.take() else {
            return Ok(());
        };
        let attachment = self.attachment.clone();
        on_runtime(async move {
            let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
            let closed = loop {
                match Arc::try_unwrap(client) {
                    Ok(owned) => break owned.close().await.map_err(ReplicaError::from),
                    Err(shared) if tokio::time::Instant::now() < deadline => {
                        client = shared;
                        tokio::time::sleep(Duration::from_millis(10)).await;
                    }
                    Err(_) => {
                        break Err(ReplicaError::Storage(
                            "calls were still running after five seconds".into(),
                        ));
                    }
                }
            };
            if let Some(attachment) = attachment {
                attachment.close().await;
            }
            closed
        })
        .await
    }

    /// The placement view, as `GET /v1/placement`'s JSON body.
    /// `cluster_machine` is the T3 host whose models count as the cluster's.
    pub async fn placement(&self, cluster_machine: String) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let view = client.placement_view(cluster_machine, now_unix()).await?;
            Ok(serde_json::to_string(&view)?)
        })
        .await
    }

    /// Creates or replaces profile `id`; `request` is `PUT
    /// /v1/placement/profiles/<id>`'s JSON body (`label`, `entries`).
    pub async fn put_placement_profile(
        &self,
        id: String,
        request: String,
    ) -> Result<(), ReplicaError> {
        let request: PutPlacementProfileRequest = serde_json::from_str(&request)?;
        let client = self.client().await?;
        on_runtime(async move {
            retrying(|| client.put_placement_profile(id.clone(), request.clone(), now_unix())).await
        })
        .await
    }

    pub async fn delete_placement_profile(&self, id: String) -> Result<(), ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move { retrying(|| client.delete_placement_profile(id.clone())).await })
            .await
    }

    /// Orders the profiles as `ids` lists them.
    pub async fn order_placement_profiles(&self, ids: Vec<String>) -> Result<(), ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move { retrying(|| client.order_placement_profiles(ids.clone())).await })
            .await
    }

    pub async fn set_alert_fix_profile(&self, profile: String) -> Result<(), ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move { retrying(|| client.set_alert_fix_profile(profile.clone())).await })
            .await
    }

    /// `request` is `PUT /v1/placement/actions`'s JSON body.
    pub async fn set_placement_actions(&self, request: String) -> Result<(), ReplicaError> {
        let request: SetPlacementActionsRequest = serde_json::from_str(&request)?;
        let client = self.client().await?;
        on_runtime(async move { retrying(|| client.set_placement_actions(request.clone())).await })
            .await
    }

    /// `policy` is `PUT /v1/placement/policy`'s JSON body.
    pub async fn set_placement_policy(&self, policy: String) -> Result<(), ReplicaError> {
        let policy: PlacementPolicy = serde_json::from_str(&policy)?;
        let client = self.client().await?;
        on_runtime(async move { retrying(|| client.set_placement_policy(policy.clone())).await })
            .await
    }

    /// Lists all automations with their parsed micro-app card metadata, as JSON.
    pub async fn list_automations(&self) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let rows = client.list_automations().await?;
            let views: Vec<serde_json::Value> = rows.into_iter().map(automation_json).collect();
            Ok(serde_json::to_string(&views)?)
        })
        .await
    }

    /// Enables or disables an automation by `id`, returning the updated automation as JSON.
    pub async fn set_automation_enabled(
        &self,
        id: String,
        enabled: bool,
    ) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let row = retrying(|| client.set_automation_enabled(&id, enabled, now_unix())).await?;
            Ok(serde_json::to_string(&automation_json(row))?)
        })
        .await
    }

    /// Lists all registered micro-apps with their card metadata and Space state, as JSON.
    pub async fn list_micro_apps(&self) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let registry = client.micro_app_registry().await?;
            let domain = publish_domain(&client).await;
            let views: Vec<serde_json::Value> = registry
                .apps
                .iter()
                .map(|app| micro_app_json(app, registry.state(app), &domain))
                .collect();
            Ok(serde_json::to_string(&views)?)
        })
        .await
    }

    /// Lists all active Spaces with their micro-app URL (registered by the
    /// Space's host for its id) and the T3 threads attached to them
    /// (`space_threads`, ADR 0002), as JSON.
    pub async fn list_spaces(&self) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let spaces = client.list_spaces().await?;
            let registry = client.micro_app_registry().await?;
            let threads = client.space_thread_views(now_unix()).await?;
            let domain = publish_domain(&client).await;
            let views: Vec<serde_json::Value> = spaces
                .iter()
                .map(|space| space_overview_json(space, &registry.apps, &threads, &domain))
                .collect();
            Ok(serde_json::to_string(&views)?)
        })
        .await
    }

    /// Answers an app's Prism API request (`docs/prism-api.md`) from this
    /// replica: reads from its tables, actions as request rows the leader
    /// runs (see `api.rs`). Errors come back as the API's `{"error",
    /// "code"}` bodies with their status.
    pub async fn call(&self, request: ApiRequest) -> ApiResponse {
        let client = match self.client().await {
            Ok(client) => client,
            Err(err) => {
                return ApiResponse {
                    status: 503,
                    body: serde_json::json!({"error": err.to_string(), "code": "unavailable"})
                        .to_string(),
                };
            }
        };
        on_runtime(async move { Ok(api::call(client, request).await) })
            .await
            .unwrap_or_else(|err| ApiResponse {
                status: 503,
                body: serde_json::json!({"error": err.to_string(), "code": "unavailable"})
                    .to_string(),
            })
    }

    /// Watches the replica for changes to `tables` (every table when null),
    /// whether this device wrote them or they arrived by sync.
    pub async fn changes(&self, tables: Option<Vec<String>>) -> Result<Arc<Changes>, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let events = client.observe(tables).await?;
            Ok(Arc::new(Changes {
                events: Arc::new(tokio::sync::Mutex::new(events)),
            }))
        })
        .await
    }
}

/// A stream of the replica's changes (`Replica.changes`).
#[derive(uniffi::Object)]
pub struct Changes {
    events: Arc<tokio::sync::Mutex<rocky_sdk::TableEvents>>,
}

#[uniffi::export]
impl Changes {
    /// Waits for the next committed change and returns the tables it touched.
    /// Fails once the replica is closed.
    pub async fn next(&self) -> Result<Vec<String>, ReplicaError> {
        let events = Arc::clone(&self.events);
        on_runtime(async move {
            let change = events
                .lock()
                .await
                .next()
                .await
                .map_err(|err| ReplicaError::Storage(err.to_string()))?;
            Ok(change.tables)
        })
        .await
    }
}
