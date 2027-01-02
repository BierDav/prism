//! What a device asks of T3, over HTTP: start a thread, send it a message,
//! stop it, organize it, answer its question (docs/prism-api.md, "Direct requests").
//!
//! T3 answers the direct request. The accepting host journals the result and
//! retries registration with the job owner independently. An owner outage
//! delays shared agent views and notifications while the thread continues.
//!
//! **Once only.** A device repeats a request it got no answer to, with the
//! same `requestId`, to the same host. T3 takes a repeated message as the
//! same one (`clientRequestId`). A launch is written down first ([`Entry`],
//! one file per request in [`DIR`]): where it goes and its exact arguments.
//! A repeat looks for the thread by the launch's marker, and only then sends
//! the same launch again, under the same key.
//!
//! **What the codes say.** `not_started`: nothing was done, any host may be
//! asked. `unknown`: it may have been done, so only this host may be asked
//! again. Every other error is final.

use crate::admin::error;
use crate::agents::{self, agent_view};
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::http::AppState;
use crate::magic::{AUTO_CHOICE, DEFAULT_PROJECT};
use crate::push::Pusher;
use crate::questions::{BAD_ANSWERS, NotAnswered};
use crate::t3::{LaunchError, T3Error, T3Hub, THREAD_NOT_FOUND};
use crate::thread_reach::{self, Reach, STORAGE_WAIT, ThreadRoute, Unreached, kept};
use axum::{
    Extension, Json,
    extract::{Path as UrlPath, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use prism_state::{
    AgentRequestRow, AgentRow, LaunchRecord, MessageAttachment, ProjectRow, agent_request_key,
    sha256_hex,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::collections::BTreeMap;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::time::timeout;

/// The requests' files, in the process's data directory.
const DIR: &str = "device-requests";
/// Last known project catalog and model for offline launches.
const PROJECTS_FILE: &str = "projects.json";
const MODEL_FILE: &str = "default-model.json";
/// How long a request's file stays: as long as a device may repeat it.
const KEEP_SECS: i64 = 7 * 24 * 60 * 60;
/// How often to retry unacknowledged launch receipts.
const SAVE_EVERY: Duration = Duration::from_secs(15);
const MAX_TEXT_CHARS: usize = 10_000;
const MAX_ATTACHMENTS: usize = 10;
/// Nothing was done.
const NOT_STARTED: &str = "not_started";
/// It may have been done.
const UNKNOWN: &str = "unknown";

/// A request of a device, as this process keeps it.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Entry {
    at: i64,
    request: AgentRequestRow,
    /// The launch, planned before T3 gets it.
    launch: Option<LaunchRecord>,
    /// The agent, once T3 answered with its thread.
    agent: Option<AgentRow>,
    /// The owner has committed the agent and its notification.
    saved: bool,
    /// Why T3 refused it.
    refused: String,
    /// A message with attachments, which T3 takes no key for: it went out.
    sending: bool,
    sent: bool,
}

/// The device requests of this process.
#[derive(Default)]
pub struct DeviceRequests {
    /// One run at a time per request.
    running: Mutex<BTreeMap<String, Arc<tokio::sync::Mutex<()>>>>,
    /// Serialize scans of the request journal, including retries after a failed write.
    saving: tokio::sync::Mutex<()>,
    /// Every completed launch has been acknowledged by the owner.
    saved: AtomicBool,
}

impl DeviceRequests {
    async fn alone(&self, key: &str) -> tokio::sync::OwnedMutexGuard<()> {
        let lock = {
            let mut running = self
                .running
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            running.retain(|_, lock| Arc::strong_count(lock) > 1);
            Arc::clone(running.entry(key.to_string()).or_default())
        };
        lock.lock_owned().await
    }
}

/// Replaces `file` with `text`, readable by this user only and on disk when
/// this returns.
pub fn write_private(file: &Path, text: &str) -> std::io::Result<()> {
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
    static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
    if let Some(dir) = file.parent() {
        std::fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(dir)?;
    }
    let n = NEXT.fetch_add(1, Ordering::Relaxed);
    let new = file.with_extension(format!("{}-{n}.new", std::process::id()));
    let written = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .open(&new)
        .and_then(|mut f| {
            f.write_all(text.as_bytes())?;
            f.sync_all()
        })
        .and_then(|()| std::fs::rename(&new, file));
    if written.is_err() {
        let _ = std::fs::remove_file(&new);
    }
    written
}

fn file_of(state: &AppState, key: &str) -> PathBuf {
    state
        .data_dir
        .join(DIR)
        .join(format!("{}.json", sha256_hex(key)))
}

/// The request's entry. One that can't be read is an error, not a new
/// request: it may have launched.
fn read_entry(file: &Path) -> Result<Option<Entry>, Failure> {
    let text = match std::fs::read_to_string(file) {
        Ok(text) => text,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(err) => return Err(Failure::storage(&err)),
    };
    serde_json::from_str(&text)
        .map(Some)
        .map_err(|err| Failure::storage(&err))
}

fn write_entry(file: &Path, entry: &Entry) -> Result<(), Failure> {
    let text = serde_json::to_string(entry).map_err(|err| Failure::storage(&err))?;
    write_private(file, &text).map_err(|err| Failure::storage(&err))
}

/// [`write_entry`] before T3 gets the request: when it fails, nothing was done.
fn write_first(file: &Path, entry: &Entry) -> Result<(), Failure> {
    write_entry(file, entry).map_err(|Failure(_, message, _)| Failure::not_started(message))
}

/// An answer that isn't the thing asked for.
#[derive(Debug)]
struct Failure(StatusCode, String, &'static str);

impl Failure {
    fn invalid(message: impl Into<String>) -> Self {
        Self(StatusCode::BAD_REQUEST, message.into(), "invalid")
    }
    fn not_started(message: impl Into<String>) -> Self {
        Self(StatusCode::SERVICE_UNAVAILABLE, message.into(), NOT_STARTED)
    }
    fn unknown(message: impl Into<String>) -> Self {
        Self(StatusCode::GATEWAY_TIMEOUT, message.into(), UNKNOWN)
    }
    fn not_found(message: &str) -> Self {
        Self(StatusCode::NOT_FOUND, message.into(), "not_found")
    }
    fn refused(message: impl Into<String>) -> Self {
        Self(StatusCode::CONFLICT, message.into(), "refused")
    }
    fn storage(err: &dyn std::fmt::Display) -> Self {
        eprintln!("prism-worker: a device's request can't be kept: {err}");
        Self::unknown("This Prism host can't read or write its files.")
    }

    /// `err` of a call that acts on a thread.
    fn of_call(err: T3Error, what: &str) -> Self {
        eprintln!(
            "prism-worker: a device's request: {what} failed: {}",
            err.for_log()
        );
        match &err {
            T3Error::Tool { code, .. } if code == THREAD_NOT_FOUND => {
                Self::not_found("T3 no longer has that thread.")
            }
            T3Error::User {
                message,
                unavailable: true,
            } => Self::not_started(message.clone()),
            T3Error::Unreachable(_) => Self::not_started("T3 is unreachable."),
            T3Error::Tool { message, .. } if err.is_refusal() => Self::refused(message.clone()),
            _ if err.is_refusal() => Self::refused(err.for_owner()),
            _ => Self::unknown(format!("T3 didn't confirm {what}.")),
        }
    }
}

impl From<Unreached> for Failure {
    fn from(why: Unreached) -> Self {
        match why.status() {
            (StatusCode::BAD_GATEWAY, message, _) => Self::not_started(message),
            (status, message, code) => Self(status, message, code),
        }
    }
}

impl IntoResponse for Failure {
    fn into_response(self) -> Response {
        error(self.0, self.1, self.2)
    }
}

type Answer = Result<(StatusCode, Value), Failure>;

/// Who asks: a configured device, or a dev host for the owner's app on it.
fn caller(
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
) -> Result<String, Failure> {
    match (device, machine) {
        (Some(Extension(DeviceIdentity(name))), _)
        | (None, Some(Extension(MachineIdentity(name)))) => Ok(name),
        (None, None) => Err(Failure(
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.".into(),
            "forbidden",
        )),
    }
}

/// Runs `work` to its end even when the device hangs up meanwhile.
async fn detached(work: impl Future<Output = Answer> + Send + 'static) -> Response {
    match tokio::spawn(work).await {
        Ok(Ok((status, body))) => (status, Json(body)).into_response(),
        Ok(Err(failure)) => failure.into_response(),
        Err(err) => {
            eprintln!("prism-worker: a device's request failed: {err}");
            Failure::unknown("The request failed on the Prism host.").into_response()
        }
    }
}

fn check_text(text: &str) -> Result<&str, Failure> {
    let text = text.trim();
    if text.is_empty() {
        return Err(Failure::invalid("Say what the agent should do."));
    }
    if text.chars().count() > MAX_TEXT_CHARS {
        return Err(Failure::invalid(
            "Please keep the message under 10,000 characters.",
        ));
    }
    Ok(text)
}

fn check_request_id(id: &str) -> Result<(), Failure> {
    if id.is_empty() || id.len() > 200 {
        return Err(Failure::invalid("A request ID is required."));
    }
    Ok(())
}

/// The local storage result, or None if unavailable.
async fn stored<T>(read: impl Future<Output = Result<T, prism_state::PrismError>>) -> Option<T> {
    timeout(STORAGE_WAIT, read).await.ok()?.ok()
}

// --- Starting a thread ------------------------------------------------------

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(crate) struct StartBody {
    task: String,
    target: String,
    request: String,
    request_id: String,
    project_id: Option<String>,
    model: Option<Value>,
}

/// `POST /v1/threads/start`: starts a thread in T3 and answers with its agent.
pub(crate) async fn start_agent(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    Json(body): Json<StartBody>,
) -> Response {
    let by = match caller(device, machine) {
        Ok(by) => by,
        Err(failure) => return failure.into_response(),
    };
    detached(async move { start(&state, by, body).await }).await
}

async fn start(state: &AppState, by: String, body: StartBody) -> Answer {
    check_text(&body.request)?;
    check_request_id(&body.request_id)?;
    let key = agent_request_key(&by, &body.request_id);
    let _alone = state.device_requests.alone(&key).await;
    let file = file_of(state, &key);
    let now = (state.now_fn)();
    let started = |agent: &AgentRow| {
        let view = agent_view(agent, &state.cfg.cluster_machine);
        Ok((StatusCode::CREATED, json!({"agent": view})))
    };
    let mut entry = match read_entry(&file)? {
        Some(entry) => entry,
        None => Entry {
            at: now,
            request: AgentRequestRow {
                request_id: body.request_id,
                task: body.task,
                target: body.target,
                request_text: body.request,
                model_json: body
                    .model
                    .filter(Value::is_object)
                    .map(|m| m.to_string())
                    .unwrap_or_default(),
                project_id: body.project_id.unwrap_or_else(|| DEFAULT_PROJECT.into()),
                requested_by: by,
                requested_at: now,
            },
            ..Entry::default()
        },
    };
    if let Some(agent) = &entry.agent {
        return started(agent);
    }
    if !entry.refused.is_empty() {
        return Err(Failure::refused(entry.refused));
    }
    let hub = Reach::of(state).await.hub();
    let launch = match entry.launch.clone() {
        // It may have reached T3 before.
        Some(launch) => match hub.find_launch(&launch).await {
            Ok(Some(found)) => {
                return finish(state, &file, entry, &launch, found, now)
                    .and_then(|agent| started(&agent));
            }
            Ok(None) => launch,
            Err(err) => {
                eprintln!(
                    "prism-worker: looking for a device's launch failed: {}",
                    err.for_log()
                );
                return Err(Failure::unknown(format!(
                    "T3 on {} doesn't answer whether the thread started.",
                    launch.place()
                )));
            }
        },
        None => {
            let launch = match plan(state, &hub, &entry.request, now).await {
                Ok(launch) => launch,
                Err(LaunchError::Failed(err)) => return Err(refuse(&file, entry, &err)),
                Err(err) => {
                    return Err(Failure::not_started(format!(
                        "The thread wasn't started: {err}"
                    )));
                }
            };
            entry.launch = Some(launch.clone());
            write_first(&file, &entry)?;
            launch
        }
    };
    match hub.launch_unrecorded(&launch).await {
        Ok(found) => {
            finish(state, &file, entry, &launch, found, now).and_then(|agent| started(&agent))
        }
        Err(LaunchError::Failed(err)) => Err(refuse(&file, entry, &err)),
        Err(LaunchError::Pending(why)) => Err(Failure::not_started(format!(
            "The launch didn't reach T3 on {}: {why}",
            launch.place()
        ))),
        Err(LaunchError::Unknown(err)) => {
            eprintln!(
                "prism-worker: a device's launch has no outcome yet: {}",
                err.for_log()
            );
            Err(Failure::unknown(format!(
                "T3 on {} didn't confirm the thread.",
                launch.place()
            )))
        }
    }
}

pub(crate) const CACHE_ROUTE: &str = "/v1/host/launch-context";

#[derive(Serialize, Deserialize)]
pub(crate) struct LaunchContext {
    sessions: Vec<prism_state::T3SessionRow>,
    projects: Vec<ProjectRow>,
    model: Option<String>,
}

/// Only authenticated Prism hosts may read paired T3 sessions.
pub(crate) async fn launch_context(State(state): State<AppState>) -> Response {
    let client = &state.client;
    let Ok((sessions, projects, model)) = tokio::try_join!(
        client.list_t3_sessions(),
        client.list_projects(),
        client.get_setting(agents::MODEL_SETTING),
    ) else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    (
        [(axum::http::header::CACHE_CONTROL, "no-store")],
        Json(LaunchContext {
            sessions,
            projects,
            model,
        }),
    )
        .into_response()
}

/// Fetch in the background so a direct call never waits for the owner.
/// Decode the entire response before replacing any of the private files.
async fn refresh_launch_context(state: &AppState) -> Result<(), &'static str> {
    let request = crate::owner::host_request(state, reqwest::Method::GET, CACHE_ROUTE)
        .ok_or("owner or host credential unavailable")?;
    let response = request
        .timeout(Duration::from_secs(5))
        .send()
        .await
        .map_err(|_| "owner unreachable")?;
    if response.status() != StatusCode::OK {
        return Err("owner did not provide launch information");
    }
    let context = response
        .json::<LaunchContext>()
        .await
        .map_err(|_| "invalid launch information")?;
    for (name, value) in [
        (thread_reach::SESSIONS_FILE, json!(context.sessions)),
        (PROJECTS_FILE, json!(context.projects)),
        (MODEL_FILE, json!(context.model)),
    ] {
        let path = state.data_dir.join(name);
        let text = value.to_string();
        if std::fs::read_to_string(&path).ok().as_ref() != Some(&text) {
            write_private(&path, &text).map_err(|_| "could not persist launch information")?;
        }
    }
    Ok(())
}

/// The owner's current choices or the last successful refresh on this host.
async fn choices(state: &AppState) -> (Option<Vec<ProjectRow>>, String) {
    let client = &state.client;
    let (projects, model) = tokio::join!(
        kept(state, PROJECTS_FILE, client.list_projects()),
        kept(state, MODEL_FILE, client.get_setting(agents::MODEL_SETTING)),
    );
    (projects, model.flatten().unwrap_or_default())
}

/// Where the request runs and what T3 gets.
async fn plan(
    state: &AppState,
    hub: &T3Hub,
    request: &AgentRequestRow,
    now: i64,
) -> Result<LaunchRecord, LaunchError> {
    let client = &state.client;
    let (projects, default_model) = choices(state).await;
    if projects.is_none() && request.project_id == AUTO_CHOICE {
        return Err(LaunchError::Pending(
            "This Prism host doesn't know the projects yet.".into(),
        ));
    }
    let catalog = projects.unwrap_or_default();
    let model = agents::chosen_model(if request.model_json.is_empty() {
        &default_model
    } else {
        &request.model_json
    });
    let (placed, _) = agents::place(
        client,
        &state.cfg,
        hub,
        &state.secrets,
        now,
        request,
        catalog,
        model.as_ref(),
    )
    .await
    .map_err(|message| {
        LaunchError::Failed(T3Error::User {
            message,
            unavailable: false,
        })
    })?;
    agents::plan(hub, &state.node, now, request, &placed, model.as_ref()).await
}

/// T3 won't start it: the same answer to every repeat, unless a machine was
/// only away.
fn refuse(file: &Path, mut entry: Entry, err: &T3Error) -> Failure {
    let message = match err {
        T3Error::Tool { message, .. } => message.clone(),
        _ => err.for_owner(),
    };
    if matches!(
        err,
        T3Error::User {
            unavailable: true,
            ..
        }
    ) {
        return Failure::not_started(message);
    }
    entry.refused.clone_from(&message);
    if let Err(failure) = write_entry(file, &entry) {
        return failure;
    }
    Failure::refused(message)
}

/// The thread runs. Journal it here before sending it to the owner ([`save_agents`]).
fn finish(
    state: &AppState,
    file: &Path,
    mut entry: Entry,
    launch: &LaunchRecord,
    found: crate::t3::Launch,
    now: i64,
) -> Result<AgentRow, Failure> {
    let agent = agents::launched_agent(
        &entry.request,
        &found,
        &launch.title,
        &launch.machine,
        &launch.client,
        &launch.environment_id,
        &launch.host,
        now,
    );
    entry.agent = Some(agent.clone());
    write_entry(file, &entry)?;
    state.device_requests.saved.store(false, Ordering::SeqCst);
    let state = state.clone();
    tokio::spawn(async move { save_agents(&state).await });
    Ok(agent)
}

pub(crate) const STARTED_ROUTE: &str = "/v1/host/agents/started";

async fn register_start(state: &AppState, agent: &AgentRow) -> Result<(), prism_state::PrismError> {
    let now = (state.now_fn)();
    state
        .client
        .register_started_agent(agent, &agents::started(agent, now), now)
        .await
}

/// HostSync middleware checks the sending host and the owner's import marker.
pub(crate) async fn receive_start(
    State(state): State<AppState>,
    Json(agent): Json<AgentRow>,
) -> StatusCode {
    if !crate::agent_status::valid_thread_id(&agent.thread_id)
        || agent.state != "active"
        || agent.alert_id != 0
    {
        return StatusCode::BAD_REQUEST;
    }
    match register_start(&state, &agent).await {
        Ok(()) => StatusCode::NO_CONTENT,
        Err(_) => StatusCode::SERVICE_UNAVAILABLE,
    }
}

async fn report_start(state: &AppState, agent: &AgentRow) -> bool {
    if state.owner.is_local() {
        return stored(register_start(state, agent)).await.is_some();
    }
    let Some(request) = crate::owner::host_request(state, reqwest::Method::POST, STARTED_ROUTE)
    else {
        return false;
    };
    request
        .timeout(Duration::from_secs(5))
        .json(agent)
        .send()
        .await
        .is_ok_and(|response| response.status() == StatusCode::NO_CONTENT)
}

/// Keep retrying each journal entry until the owner confirms durable storage.
async fn save_agents(state: &AppState) {
    let _saving = state.device_requests.saving.lock().await;
    // Set first: a launch that ends meanwhile clears it again.
    if state.device_requests.saved.swap(true, Ordering::SeqCst) {
        return;
    }
    let now = (state.now_fn)();
    let mut left = false;
    let files = match std::fs::read_dir(state.data_dir.join(DIR)) {
        Ok(files) => files,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return,
        Err(_) => {
            state.device_requests.saved.store(false, Ordering::SeqCst);
            return;
        }
    };
    for file in files {
        let Ok(file) = file else {
            left = true;
            continue;
        };
        let file = file.path();
        if file.extension().and_then(|ext| ext.to_str()) != Some("json") {
            continue;
        }
        let mut entry = match read_entry(&file) {
            Ok(Some(entry)) => entry,
            Ok(None) => continue,
            Err(_) => {
                left = true;
                continue;
            }
        };
        let waits = entry.agent.is_some() && !entry.saved;
        if let Some(agent) = entry.agent.as_ref().filter(|_| waits) {
            if !report_start(state, agent).await {
                left = true;
                continue;
            }
            entry.saved = true;
            if write_entry(&file, &entry).is_err() {
                left = true;
            }
        } else if now - entry.at > KEEP_SECS {
            let _ = std::fs::remove_file(&file);
        }
    }
    if left {
        state.device_requests.saved.store(false, Ordering::SeqCst);
    }
}

/// Retry unacknowledged launches after restart or owner downtime.
pub async fn keep_saving(state: AppState) {
    if state.owner.is_local() {
        choices(&state).await;
    }
    let mut refresh_failed = false;
    loop {
        if !state.owner.is_local() {
            match refresh_launch_context(&state).await {
                Ok(()) => refresh_failed = false,
                Err(reason) => {
                    if !refresh_failed {
                        eprintln!("prism-worker: keeping cached launch information: {reason}");
                    }
                    refresh_failed = true;
                }
            }
        }
        save_agents(&state).await;
        tokio::time::sleep(SAVE_EVERY).await;
    }
}

// --- A thread that runs -----------------------------------------------------

/// A thread where it is now.
struct Thread {
    id: String,
    route: ThreadRoute,
    hub: T3Hub,
    status: String,
}

/// The thread `id`, on the machine T3 moved it to if it did.
async fn thread_now(state: &AppState, id: &str) -> Result<Thread, Failure> {
    if !crate::agent_status::valid_thread_id(id) {
        return Err(Failure::invalid("That is no thread ID."));
    }
    let mut id = thread_reach::current_id(state, id.to_string()).await;
    // A thread that moved twice is found from its second copy.
    for _ in 0..3 {
        let args = json!({"threadId": id, "view": "messages", "limit": 1, "maxCharsPerItem": 1});
        let (route, read) = thread_reach::read(state, &id, args).await?;
        let thread = &read["thread"];
        if let Some(moved) = thread["movedTo"]["threadId"].as_str() {
            id = moved.to_string();
            continue;
        }
        if thread["moving"] == true {
            return Err(Failure::not_started("T3 is moving that thread."));
        }
        return Ok(Thread {
            status: thread["status"].as_str().unwrap_or_default().to_string(),
            hub: Reach::of(state).await.hub(),
            id,
            route,
        });
    }
    Err(Failure::not_started("T3 is moving that thread."))
}

/// The thread's agent as the apps read it, also when it is none of Prism's.
async fn view_of(state: &AppState, thread: &Thread) -> Value {
    let agent = stored(state.client.get_agent(&thread.id)).await.flatten();
    let agent = agent.unwrap_or_else(|| AgentRow {
        thread_id: thread.id.clone(),
        title: thread.route.title.clone(),
        target: thread.route.host.clone(),
        host: thread.route.host.clone(),
        client: thread.route.client.clone(),
        environment_id: thread.route.via.clone(),
        ..AgentRow::default()
    });
    let running = AgentRow {
        state: "active".into(),
        ..agent
    };
    agent_view(&running, &state.cfg.cluster_machine)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(crate) struct MessageBody {
    text: String,
    request_id: String,
    attachments: Vec<MessageAttachment>,
}

/// `POST /v1/threads/{id}/messages`: the owner's message into a thread.
pub(crate) async fn send_message(
    State(state): State<AppState>,
    UrlPath(id): UrlPath<String>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    Json(body): Json<MessageBody>,
) -> Response {
    let by = match caller(device, machine) {
        Ok(by) => by,
        Err(failure) => return failure.into_response(),
    };
    detached(async move { message(&state, &by, &id, body).await }).await
}

async fn message(state: &AppState, by: &str, id: &str, body: MessageBody) -> Answer {
    let text = check_text(&body.text)?;
    check_request_id(&body.request_id)?;
    if body.attachments.len() > MAX_ATTACHMENTS {
        return Err(Failure::invalid(
            "Send at most 10 attachments with a message.",
        ));
    }
    let key = format!(
        "prism:message:{}",
        sha256_hex(&format!("{by}:{}", body.request_id))
    );
    let _alone = state.device_requests.alone(&key).await;
    let thread = thread_now(state, id).await?;
    let attached = !body.attachments.is_empty();
    let sent = attached && send_attached(state, &key, &thread, text, &body.attachments).await?;
    if !sent {
        let note = if attached {
            agents::ATTACHMENTS_MISSING
        } else {
            ""
        };
        thread
            .hub
            .call(
                &thread.route.client,
                &thread.route.via,
                "t3_thread_send",
                json!({"threadId": thread.id, "message": format!("{text}{note}"),
                       "mode": "auto", "clientRequestId": key}),
            )
            .await
            .map_err(|err| Failure::of_call(err, "the message"))?;
    }
    let view = view_of(state, &thread).await;
    // Its agent runs again: the watcher looks at once.
    let (client, now) = (Arc::clone(&state.client), (state.now_fn)());
    tokio::spawn(async move {
        if let Some(Some(agent)) = stored(client.get_agent(&thread.id)).await {
            let _ = timeout(STORAGE_WAIT, agents::finish_message(&client, agent, now)).await;
        }
    });
    Ok((StatusCode::OK, json!({"agent": view})))
}

/// Sends `text` with its attachments; false when T3 can't take them, and
/// the text goes alone. T3 takes no key for such a message, so one without
/// an answer is never sent again.
async fn send_attached(
    state: &AppState,
    key: &str,
    thread: &Thread,
    text: &str,
    attachments: &[MessageAttachment],
) -> Result<bool, Failure> {
    let file = file_of(state, key);
    let mut entry = read_entry(&file)?.unwrap_or(Entry {
        at: (state.now_fn)(),
        ..Entry::default()
    });
    if entry.sent {
        return Ok(true);
    }
    if entry.sending {
        return Err(Failure::refused(
            "T3 didn't confirm this message. Look at the thread before you send it again.",
        ));
    }
    // T3 takes an upload only from the machine Prism calls.
    let refs = state
        .event_key
        .as_deref()
        .filter(|_| thread.route.via.is_empty())
        .and_then(|key| agents::verified_attachments(key, &thread.id, attachments));
    let Some(refs) = refs else {
        return Ok(false);
    };
    entry.sending = true;
    write_first(&file, &entry)?;
    let sent = thread
        .hub
        .call(
            &thread.route.client,
            "",
            "t3_thread_send_attachments",
            json!({"threadId": thread.id, "message": text, "attachments": refs}),
        )
        .await;
    match sent {
        Ok(_) => {
            entry.sent = true;
            // Sent all the same: a repeat then says it isn't confirmed.
            let _ = write_entry(&file, &entry);
            Ok(true)
        }
        // T3 answered and refused, or never got it.
        Err(err @ (T3Error::Tool { .. } | T3Error::Unreachable(_))) => {
            entry.sending = false;
            write_entry(&file, &entry)?;
            match err {
                T3Error::Tool { .. } => {
                    eprintln!(
                        "prism-worker: T3 refused a message's attachments: {}",
                        err.for_log()
                    );
                    Ok(false)
                }
                err => Err(Failure::of_call(err, "the message")),
            }
        }
        Err(err) => {
            eprintln!(
                "prism-worker: a message with attachments has no answer: {}",
                err.for_log()
            );
            Err(Failure::refused(
                "T3 didn't confirm this message. Look at the thread before you send it again.",
            ))
        }
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(crate) struct StopBody {
    request_id: String,
}

/// `POST /v1/threads/{id}/stop`: stops the thread's run, if it has one.
pub(crate) async fn stop_agent(
    State(state): State<AppState>,
    UrlPath(id): UrlPath<String>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    Json(body): Json<StopBody>,
) -> Response {
    let by = match caller(device, machine) {
        Ok(by) => by,
        Err(failure) => return failure.into_response(),
    };
    detached(async move { stop(&state, &by, &id, &body.request_id).await }).await
}

async fn stop(state: &AppState, by: &str, id: &str, request_id: &str) -> Answer {
    check_request_id(request_id)?;
    let thread = thread_now(state, id).await?;
    if !agents::is_terminal_status(&thread.status) {
        let key = format!("prism:stop:{}", sha256_hex(&format!("{by}:{request_id}")));
        thread
            .hub
            .call(
                &thread.route.client,
                &thread.route.via,
                "t3_thread_interrupt",
                json!({"threadId": thread.id, "stop": true, "clientRequestId": key}),
            )
            .await
            .map_err(|err| Failure::of_call(err, "the stop"))?;
    }
    Ok((StatusCode::OK, json!({"ok": true})))
}

// --- Organizing threads -----------------------------------------------------

/// What `t3_thread_organize` does to a thread. T3 decides whether it can be
/// done now, and says why not.
const ORGANIZE: [&str; 9] = [
    "pin",
    "unpin",
    "snooze",
    "unsnooze",
    "settle",
    "unsettle",
    "archive",
    "unarchive",
    "mark_unread",
];
const MAX_TITLE_CHARS: usize = 200;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(crate) struct OrganizeBody {
    /// One of [`ORGANIZE`], `rename` or `regenerate_title`.
    action: String,
    /// When a snoozed thread wakes (RFC 3339); without it only the owner wakes it.
    snoozed_until: Option<String>,
    /// The new title, for `rename`.
    title: Option<String>,
}

/// `POST /v1/threads/{id}/organize`: pins, snoozes, settles, archives, marks
/// unread or renames a thread, as T3's own menu does.
pub(crate) async fn organize_thread(
    State(state): State<AppState>,
    UrlPath(id): UrlPath<String>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    Json(body): Json<OrganizeBody>,
) -> Response {
    if let Err(failure) = caller(device, machine) {
        return failure.into_response();
    }
    detached(async move { organize(&state, &id, body).await }).await
}

async fn organize(state: &AppState, id: &str, body: OrganizeBody) -> Answer {
    let action = body.action.as_str();
    let (tool, mut args) = match action {
        "rename" => {
            let title = body.title.as_deref().unwrap_or_default().trim();
            if title.is_empty() || title.chars().count() > MAX_TITLE_CHARS {
                return Err(Failure::invalid(
                    "A title of 1 to 200 characters is required.",
                ));
            }
            (
                "t3_thread_update",
                json!({"action": action, "title": title}),
            )
        }
        "regenerate_title" => ("t3_thread_update", json!({"action": action})),
        _ if ORGANIZE.contains(&action) => ("t3_thread_organize", json!({"action": action})),
        _ => return Err(Failure::invalid("That is nothing T3 does to a thread.")),
    };
    if let Some(until) = &body.snoozed_until {
        let wakes = chrono::DateTime::parse_from_rfc3339(until)
            .map_err(|_| Failure::invalid("snoozedUntil must be an RFC 3339 time."))?;
        if action != "snooze" || wakes.timestamp() <= (state.now_fn)() {
            return Err(Failure::invalid(
                "snoozedUntil is a time to come, and only for snooze.",
            ));
        }
        args["snoozedUntil"] = json!(
            wakes
                .to_utc()
                .to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
        );
    }
    let thread = thread_now(state, id).await?;
    // T3's apps don't offer it then either: its server would end the turn.
    let runs = ["preparing", "queued", "starting", "running"].contains(&thread.status.as_str());
    if action == "archive" && runs {
        return Err(Failure::refused(
            "The thread is still at work. Stop it, or wait for its turn to end, before you archive it.",
        ));
    }
    args["threadId"] = json!(thread.id);
    thread
        .hub
        .call(&thread.route.client, &thread.route.via, tool, args)
        .await
        .map_err(|err| match err {
            // T3's reason ("is still running. Stop it before settling.").
            T3Error::Tool { code, message }
                if code == "orchestration_error" && !message.is_empty() =>
            {
                Failure::refused(message)
            }
            err => Failure::of_call(err, "the change"),
        })?;
    Ok((
        StatusCode::OK,
        json!({"ok": true, "title": thread.route.title}),
    ))
}

// --- Questions --------------------------------------------------------------

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub(crate) struct AnswerBody {
    answers: Value,
}

/// `POST /v1/threads/{id}/questions/{question}/answer`: the owner's answers to a thread's
/// question.
pub(crate) async fn answer_question(
    State(state): State<AppState>,
    UrlPath((thread, question)): UrlPath<(String, String)>,
    device: Option<Extension<DeviceIdentity>>,
    machine: Option<Extension<MachineIdentity>>,
    Json(body): Json<AnswerBody>,
) -> Response {
    if let Err(failure) = caller(device, machine) {
        return failure.into_response();
    }
    detached(async move { answer(&state, &thread, &question, body).await }).await
}

async fn answer(state: &AppState, thread: &str, id: &str, body: AnswerBody) -> Answer {
    let input: Map<String, Value> = match body.answers {
        Value::Object(answers) if !answers.is_empty() => answers,
        Value::Object(_) | Value::Null => return Err(Failure::invalid("answers is required.")),
        _ => return Err(Failure::invalid(BAD_ANSWERS)),
    };
    let row = stored(state.client.get_open_question(id)).await.flatten();
    let thread = thread_now(state, thread).await?;
    let (client, via) = (&thread.route.client, &thread.route.via);
    let done = crate::questions::answer_in_t3(
        &thread.hub,
        client,
        via,
        &thread.id,
        id,
        Value::Null,
        &input,
    )
    .await;
    let (closed, answer) = match done {
        Ok(()) => ("answered", Ok((StatusCode::OK, json!({"ok": true})))),
        Err(NotAnswered::Gone) => ("closed", Err(Failure::not_found("Not found."))),
        Err(NotAnswered::Invalid(message)) => return Err(Failure::invalid(message)),
        // An answer that got there is no longer pending: asking again is safe.
        Err(NotAnswered::T3(err)) => {
            eprintln!("prism-worker: a device's answer failed: {}", err.for_log());
            let message = crate::questions::no_answer(&thread.route.host, &err);
            return Err(Failure::not_started(message));
        }
    };
    if let Some(row) = row {
        let (state, now) = (state.clone(), (state.now_fn)());
        // The next scan closes it too, should this fail.
        tokio::spawn(async move {
            let pusher = Pusher::deferred(Arc::clone(&state.secrets));
            let close = crate::questions::close_question_with_push(
                &state.client,
                &pusher,
                &row,
                closed,
                now,
            );
            let _ = timeout(STORAGE_WAIT, close).await;
        });
    }
    answer
}

#[cfg(test)]
mod tests;
