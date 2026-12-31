//! rocky-prism for the Android and Mac apps, through UniFFI.
//!
//! gobley's bindgen (`uniffi-bindgen/`) turns this into Kotlin Multiplatform
//! sources for `shared/` (package `at.quickme.prism.rocky`): JNA on the JVM
//! and Android, cinterop on Kotlin/Native. Every function here is a Kotlin
//! `suspend fun`.
//!
//! The futures run on this library's own tokio runtime, which Rocky and
//! rocky-tcp need; Kotlin only polls a handle to them. Cancelling the
//! coroutine aborts the task.
//!
//! Structured values cross as JSON in the HTTP API's shapes
//! (`docs/prism-api.md`). `shared/` already models those (`Api.kt`), so the
//! apps decode them with the serializers they use for the server, and keep
//! one model while both paths exist.

use rocky_prism::space_threads::SpaceThreadView;
use rocky_prism::spaces::SpaceRow;
use rocky_prism::{PrismClient, PrismError};
use std::future::Future;
use std::path::PathBuf;
use std::pin::Pin;
use std::sync::{Arc, LazyLock};
use std::task::{Context, Poll};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::runtime::Runtime;
use tokio::sync::RwLock;
use tokio::task::JoinHandle;

mod api;
mod link;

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
    /// The input was refused.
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
            | PrismError::HistoryFull(m)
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

fn space_overview_json(space: &SpaceRow, threads: &[SpaceThreadView]) -> serde_json::Value {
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
        "threads": threads,
        "updatedAt": space.updated_at,
    })
}

/// Opens the replica in `directory`, creating an empty database (seeded with
/// the default profiles) when the directory is missing or empty.
///
/// With `dial`, the replica gets a rocky-tcp attachment with WebSockets (see
/// [`device_attachment`]). Without it the replica stays local.
#[uniffi::export]
pub async fn open_replica(directory: String, dial: bool) -> Result<Arc<Replica>, ReplicaError> {
    let outbox = outbox_of(&directory);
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
            outbox,
            link: std::sync::Mutex::new(None),
        }))
    })
    .await
}

/// Where the requests to the hosts wait: beside the replica, not in it, so
/// they survive a replica that is made anew.
fn outbox_of(directory: &str) -> PathBuf {
    PathBuf::from(format!("{}.outbox", directory.trim_end_matches('/')))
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
    let outbox = outbox_of(&directory);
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
                    outbox,
                    link: std::sync::Mutex::new(None),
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
    outbox: PathBuf,
    /// The direct line to the hosts, and the task that sends what waits.
    link: std::sync::Mutex<Option<(Arc<link::HostLink>, JoinHandle<()>)>>,
}

impl Drop for Replica {
    fn drop(&mut self) {
        self.set_link(None);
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
    fn set_link(&self, link: Option<(Arc<link::HostLink>, JoinHandle<()>)>) {
        let mut current = self
            .link
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some((_, sender)) = std::mem::replace(&mut *current, link) {
            sender.abort();
        }
    }

    fn link(&self) -> Option<Arc<link::HostLink>> {
        self.link
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .as_ref()
            .map(|(link, _)| Arc::clone(link))
    }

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
    /// Has the Prism hosts at `hosts` (origins, the preferred one first) run
    /// this device's T3 requests over HTTP, with its `token`; `ca` is the
    /// PEM certificate their TLS is checked against (empty: the public
    /// ones). Until then, and without hosts or a token, requests go through
    /// the replica. What waited since the last time goes out now.
    pub async fn use_hosts(
        &self,
        hosts: Vec<String>,
        token: String,
        ca: String,
    ) -> Result<(), ReplicaError> {
        if token.trim().is_empty() || hosts.iter().all(|h| h.trim().is_empty()) {
            self.set_link(None);
            return Ok(());
        }
        let token = token.trim().to_string();
        let link = Arc::new(link::HostLink::new(hosts, token, &ca, self.outbox.clone())?);
        let running = Arc::clone(&link);
        let sender = RUNTIME.spawn(async move {
            tokio::join!(Arc::clone(&running).run(), running.follow());
        });
        self.set_link(Some((link, sender)));
        Ok(())
    }

    /// Closes the database and the network. Calls still running finish first
    /// (up to five seconds); calls after this fail with `Closed`. (Not
    /// `close`: the Kotlin object's `close()` is AutoCloseable's, which frees
    /// the handle.)
    pub async fn shutdown(&self) -> Result<(), ReplicaError> {
        self.set_link(None);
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

    /// Lists all active Spaces with the T3 threads attached to them
    /// (`space_threads`, ADR 0002), as JSON.
    pub async fn list_spaces(&self) -> Result<String, ReplicaError> {
        let client = self.client().await?;
        on_runtime(async move {
            let spaces = client.list_spaces().await?;
            let threads = client.space_thread_views(now_unix()).await?;
            let views: Vec<serde_json::Value> = spaces
                .iter()
                .map(|space| space_overview_json(space, &threads))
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
        let link = self.link();
        on_runtime(async move { Ok(api::call(client, link, request).await) })
            .await
            .unwrap_or_else(|err| ApiResponse {
                status: 503,
                body: serde_json::json!({"error": err.to_string(), "code": "unavailable"})
                    .to_string(),
            })
    }

    /// Watches the replica for changes to `tables` (every table when null),
    /// whether this device wrote them or they arrived by sync. What a host
    /// says T3 runs now counts as a change of the tables that hold the same.
    pub async fn changes(&self, tables: Option<Vec<String>>) -> Result<Arc<Changes>, ReplicaError> {
        let client = self.client().await?;
        let watched: Vec<String> = LIVE_TABLES
            .iter()
            .map(|t| t.to_string())
            .filter(|t| tables.as_ref().is_none_or(|tables| tables.contains(t)))
            .collect();
        let live = self
            .link()
            .filter(|_| !watched.is_empty())
            .map(|link| (link.changes(), watched));
        on_runtime(async move {
            let events = client.observe(tables).await?;
            Ok(Arc::new(Changes {
                events: Arc::new(tokio::sync::Mutex::new((events, live))),
            }))
        })
        .await
    }
}

/// The tables whose rows the hosts' live threads stand in for (`api.rs`).
const LIVE_TABLES: [&str; 3] = ["running_threads", "questions", "agents"];

type Live = Option<(tokio::sync::watch::Receiver<u64>, Vec<String>)>;

/// A stream of the replica's changes (`Replica.changes`).
#[derive(uniffi::Object)]
pub struct Changes {
    events: Arc<tokio::sync::Mutex<(rocky_sdk::TableEvents, Live)>>,
}

#[uniffi::export]
impl Changes {
    /// Waits for the next committed change and returns the tables it touched.
    /// Fails once the replica is closed.
    pub async fn next(&self) -> Result<Vec<String>, ReplicaError> {
        let events = Arc::clone(&self.events);
        on_runtime(async move {
            let mut events = events.lock().await;
            let (stored, live) = &mut *events;
            let live = async {
                if let Some((changed, tables)) = live
                    && changed.changed().await.is_ok()
                {
                    return tables.clone();
                }
                // No direct line, or it was closed: only the replica changes.
                std::future::pending().await
            };
            tokio::select! {
                change = stored.next() => match change {
                    Ok(change) => Ok(change.tables),
                    Err(err) => Err(ReplicaError::Storage(err.to_string())),
                },
                tables = live => Ok(tables),
            }
        })
        .await
    }
}
