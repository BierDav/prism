//! Prism client for the Android, macOS, and e-reader apps, through UniFFI.
//!
//! gobley's bindgen (`uniffi-bindgen/`) turns this into Kotlin Multiplatform
//! sources for `shared/` (package `at.quickme.prism.client`): JNA on the JVM
//! and Android, cinterop on Kotlin/Native. Every function here is a Kotlin
//! `suspend fun`.
//!
//! The futures run on this library's own tokio runtime; Kotlin only polls a
//! handle to them. Cancelling the coroutine aborts the task.
//!
//! Structured values cross as JSON in the HTTP API's shapes
//! (`docs/prism-api.md`). `shared/` already models those (`Api.kt`), so the
//! apps decode them with the serializers they use for the server.

use prism_state::space_threads::SpaceThreadView;
use prism_state::spaces::SpaceRow;
use prism_state::{PrismClient, PrismError, TableEvents};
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
        .thread_name("prism-client")
        .enable_all()
        .build()
        .expect("prism-client: starting the tokio runtime")
});

/// What a client call fails with. Kotlin sees one exception class per
/// variant (`ClientException.NotFound`, …), each with the message.
#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum ClientError {
    /// The input was refused.
    #[error("{0}")]
    InvalidInput(String),
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    /// Local storage or transport failed.
    #[error("storage error: {0}")]
    Storage(String),
    /// The client was closed.
    #[error("the client is closed")]
    Closed,
    /// A JSON argument didn't parse.
    #[error("invalid JSON: {0}")]
    Json(String),
}

impl From<PrismError> for ClientError {
    fn from(err: PrismError) -> Self {
        match err {
            PrismError::InvalidInput(m) => Self::InvalidInput(m),
            PrismError::Conflict(m) => Self::Conflict(m),
            PrismError::NotFound => Self::NotFound,
            PrismError::Storage(m) | PrismError::SchemaMismatch(m) | PrismError::Unavailable(m) => {
                Self::Storage(m)
            }
        }
    }
}

impl From<serde_json::Error> for ClientError {
    fn from(err: serde_json::Error) -> Self {
        Self::Json(err.to_string())
    }
}

/// Runs `future` on the runtime; dropping the returned future aborts it.
async fn on_runtime<T, F>(future: F) -> Result<T, ClientError>
where
    T: Send + 'static,
    F: Future<Output = Result<T, ClientError>> + Send + 'static,
{
    AbortOnDrop(RUNTIME.spawn(future)).await
}

struct AbortOnDrop<T>(JoinHandle<Result<T, ClientError>>);

impl<T> Future for AbortOnDrop<T> {
    type Output = Result<T, ClientError>;
    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Self::Output> {
        Pin::new(&mut self.0).poll(cx).map(|joined| {
            joined.unwrap_or_else(|err| Err(ClientError::Storage(format!("task failed: {err}"))))
        })
    }
}

impl<T> Drop for AbortOnDrop<T> {
    fn drop(&mut self) {
        self.0.abort();
    }
}

/// Retries briefly when local SQLite reports transient busy/locked contention.
async fn retrying<T, F, Fut>(mut write: F) -> Result<T, ClientError>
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
            other => return other.map_err(ClientError::from),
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

/// Opens the local Prism cache in `directory`, creating an empty SQLite
/// database when the directory is missing or empty. Call `use_hosts` to
/// connect to the Prism hosts over HTTP.
#[uniffi::export]
pub async fn open_client(directory: String) -> Result<Arc<Client>, ClientError> {
    let outbox = outbox_of(&directory)?;
    on_runtime(async move {
        let client = PrismClient::open_or_create(directory, None).await?;
        Ok(Arc::new(Client {
            client: RwLock::new(Some(Arc::new(client))),
            outbox,
            link: std::sync::Mutex::new(None),
        }))
    })
    .await
}

/// Where outgoing requests to the hosts wait: beside the local cache directory.
fn outbox_of(directory: &str) -> Result<PathBuf, ClientError> {
    let current = PathBuf::from(format!("{}.outbox", directory.trim_end_matches('/')));
    if current
        .file_name()
        .is_some_and(|name| name == "client.outbox")
    {
        let old = current.with_file_name("rocky.outbox");
        let storage = |e: std::io::Error| ClientError::Storage(e.to_string());
        if old.try_exists().map_err(storage)? {
            if current.try_exists().map_err(storage)? {
                return Err(ClientError::Conflict("Both request queues exist. Reconcile pending requests before opening the client.".into()));
            }
            // Preserve pinned hosts, pending requests and completed receipts together.
            std::fs::rename(old, &current).map_err(storage)?;
        }
    }
    Ok(current)
}

/// Native Prism client: local SQLite cache plus authenticated HTTP link to the Prism hosts.
#[derive(uniffi::Object)]
pub struct Client {
    client: RwLock<Option<Arc<PrismClient>>>,
    outbox: PathBuf,
    /// The direct line to the hosts, and the task that sends what waits.
    link: std::sync::Mutex<Option<(Arc<link::HostLink>, JoinHandle<()>)>>,
}

impl Drop for Client {
    fn drop(&mut self) {
        self.set_link(None);
    }
}

impl Client {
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

    async fn client(&self) -> Result<Arc<PrismClient>, ClientError> {
        self.client.read().await.clone().ok_or(ClientError::Closed)
    }
}

#[uniffi::export]
impl Client {
    /// Connects this client to the Prism hosts at `hosts` (origins, the
    /// preferred one first) with its `token`; `ca` is the PEM certificate their
    /// TLS is checked against (empty: system roots). What waited in the outbox
    /// since the last time goes out now.
    pub async fn use_hosts(
        &self,
        hosts: Vec<String>,
        token: String,
        ca: String,
    ) -> Result<(), ClientError> {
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

    /// Closes the local database and stops host connections. Calls still
    /// running finish first (up to five seconds); calls after this fail with
    /// `Closed`.
    pub async fn shutdown(&self) -> Result<(), ClientError> {
        self.set_link(None);
        let Some(mut client) = self.client.write().await.take() else {
            return Ok(());
        };
        on_runtime(async move {
            let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
            loop {
                match Arc::try_unwrap(client) {
                    Ok(owned) => break owned.close().await.map_err(ClientError::from),
                    Err(shared) if tokio::time::Instant::now() < deadline => {
                        client = shared;
                        tokio::time::sleep(Duration::from_millis(10)).await;
                    }
                    Err(_) => {
                        break Err(ClientError::Storage(
                            "calls were still running after five seconds".into(),
                        ));
                    }
                }
            }
        })
        .await
    }

    /// Lists all active Spaces with the T3 threads attached to them, as a JSON array.
    pub async fn list_spaces(&self) -> Result<String, ClientError> {
        let client = self.client().await?;
        let link = self.link();
        on_runtime(async move {
            if let Some(link) = link
                && let Some(resp) = link.device_api("GET", "/v1/spaces", None, "", 20).await
                && (200..300).contains(&resp.status)
                && let Ok(parsed) = serde_json::from_str::<serde_json::Value>(&resp.body)
            {
                if parsed.is_array() {
                    return Ok(resp.body);
                }
                if let Some(spaces) = parsed.get("spaces").filter(|v| v.is_array()) {
                    return Ok(serde_json::to_string(spaces)?);
                }
            }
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

    /// Answers an app's Prism API request (`docs/prism-api.md`), routing over
    /// HTTP to the configured Prism hosts (`use_hosts`) or falling back to the
    /// local SQLite store when offline/standalone.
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

    /// Watches local state and live host updates for changes to `tables`
    /// (every table when null).
    pub async fn changes(&self, tables: Option<Vec<String>>) -> Result<Arc<Changes>, ClientError> {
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

/// A stream of state and live changes (`Client.changes`).
#[derive(uniffi::Object)]
pub struct Changes {
    events: Arc<tokio::sync::Mutex<(TableEvents, Live)>>,
}

#[uniffi::export]
impl Changes {
    /// Waits for the next committed change and returns the tables it touched.
    /// Fails once the client is closed.
    pub async fn next(&self) -> Result<Vec<String>, ClientError> {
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
                std::future::pending().await
            };
            tokio::select! {
                change = stored.next() => match change {
                    Ok(change) => Ok(change.tables),
                    Err(err) => Err(ClientError::Storage(err.to_string())),
                },
                tables = live => Ok(tables),
            }
        })
        .await
    }
}
