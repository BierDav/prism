//! The apps' Prism API (`docs/prism-api.md`), answered from the local replica.
//!
//! `Replica::call` takes a request as `shared/`'s `PrismClient` sends it
//! (method, path with query, JSON body) and returns the status and JSON body
//! the Go server answered with, so the apps keep their client, their models
//! and their sample mode, and only swap the transport.
//!
//! Reads come from the replica. Each action writes a request row (an alert
//! action, an agent start, message or stop, a question answer), which
//! the worker leading the cluster claims and runs; `call` then waits up
//! to `wait_seconds` for its outcome to replicate back and answers with it,
//! like the server did. While the leader is unreachable (offline, no worker
//! leading) it answers `202` with `"pending": true` and the row stays queued:
//! the leader runs it once it syncs.
//!
//! This device never runs a request itself: it only routes it. A request for
//! a machine whose `prism host` is live to this device (it probes the host
//! first when it has no answer from it yet) is written pre-claimed
//! `host:<machine>`, and that host runs it with or without the cluster;
//! anything else is written unclaimed for the leader. If no host answers,
//! the call returns 202 while that request waits for the mesh.

use crate::link::{HostLink, Sent};
use crate::{ReplicaError, now_unix, retrying};
use prism_worker::live_threads::Live;
use rocky_prism::{
    ACTION_FIX, ASSISTANT_DELETED, AgentRow, AlertActionRequest, AlertFilter, AlertView,
    AssistantConversationRow, AssistantEntry, PrismClient, PrismError, QuestionRow, RequestOutcome,
    RequestTable, SubscriptionRow, SubscriptionView, check_subscription, percent_decode,
    sha256_hex,
};
use serde_json::{Map, Value, json};
use std::sync::Arc;
use std::time::Duration;

/// A request in the HTTP API's terms.
#[derive(Clone, Debug, uniffi::Record)]
pub struct ApiRequest {
    /// `GET`, `POST`, `PUT` or `DELETE`.
    pub method: String,
    /// The path with its query, e.g. `/v1/alerts?state=open`.
    pub path: String,
    /// The JSON body, if any.
    #[uniffi(default = None)]
    pub body: Option<String>,
    /// This device's name (`demo-pixel`, `demo-mb`): who requested an action.
    pub device: String,
    /// The T3 host the agent screen launches on by default;
    /// empty: the one the leader names (the `cluster_machine` setting).
    #[uniffi(default = "")]
    pub cluster_machine: String,
    /// How long an action waits for the leader's outcome before it answers
    /// `202` (pending).
    #[uniffi(default = 20)]
    pub wait_seconds: u32,
    /// Optional explicit API origin for standalone clients. The apps leave
    /// this empty to use registered mesh hosts for liveness and metrics.
    #[uniffi(default = "")]
    pub prism_url: String,
}

/// The status and JSON body the server would have answered with.
#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct ApiResponse {
    pub status: i32,
    pub body: String,
}

/// Agents and alerts that ended within this long count as recent.
const RECENT_SECS: i64 = 7 * 24 * 60 * 60;
const AGENT_LIMIT: usize = 200;
/// The most assistant conversations one list returns.
const CONVERSATION_LIMIT: usize = 500;
const CLUSTER_TARGET: &str = "cluster";
const AGENT_TASKS: [&str; 5] = ["alert", "fix", "deploy", "retire", "do"];
const MAX_TEXT_CHARS: usize = 10_000;
/// The most attachments one follow-up refers to (uploaded ahead to its T3).
const MAX_MESSAGE_ATTACHMENTS: usize = 10;
const MAX_REQUEST_ID_BYTES: usize = 200;
const POLL: Duration = Duration::from_millis(200);
/// The tables the outcome of a request the API writes syncs back in.
const REQUEST_TABLES: [&str; 4] = [
    "agent_requests",
    "agent_messages",
    "alert_actions",
    "question_answers",
];
/// How long a health check's answer holds: reachable, and unreachable.
const REACHABLE_FOR: Duration = Duration::from_secs(30);
const UNREACHABLE_FOR: Duration = Duration::from_secs(10);
/// The `settings` key of the model launches that name none start with.
const MODEL_SETTING: &str = "model";
/// The `settings` keys of each phone's published settings, by device name.
const ANDROID_SETTINGS: &str = "android.settings.";
/// The `settings` key the leader names the cluster machine with.
const CLUSTER_MACHINE_SETTING: &str = "cluster_machine";

struct Reply {
    status: i32,
    body: Value,
}

fn ok(body: Value) -> Result<Reply, ApiError> {
    Ok(Reply { status: 200, body })
}

/// An error as the API returns it: `{"error", "code"}` with its status.
#[derive(Debug)]
struct ApiError {
    status: i32,
    code: &'static str,
    message: String,
}

impl ApiError {
    fn invalid(message: impl Into<String>) -> Self {
        Self {
            status: 400,
            code: "invalid",
            message: message.into(),
        }
    }
    fn not_found() -> Self {
        Self {
            status: 404,
            code: "not_found",
            message: "Not found.".into(),
        }
    }
    fn conflict(message: impl Into<String>) -> Self {
        Self {
            status: 409,
            code: "conflict",
            message: message.into(),
        }
    }
    fn unavailable(message: impl Into<String>) -> Self {
        Self {
            status: 503,
            code: "unavailable",
            message: message.into(),
        }
    }

    /// The leader's error text for a request it ran, with the status the
    /// server gave the same failure.
    fn from_outcome(error: &str) -> Self {
        let lower = error.to_lowercase();
        if lower.contains("not found") || lower.contains("is gone") {
            Self {
                message: error.into(),
                ..Self::not_found()
            }
        } else if lower.contains("try again") || lower.contains("does not answer") {
            // The leader ran it and it failed: asking again with the same
            // request ID reads the same outcome, unlike "unavailable" from
            // the replica itself, so it carries its own code.
            Self {
                code: "failed",
                ..Self::unavailable(error)
            }
        } else if lower.contains("already ended")
            || lower.contains("no longer open")
            || lower.contains("can be resolved")
            || lower.contains("changed or expired")
        {
            Self::conflict(error)
        } else {
            Self::invalid(error)
        }
    }
}

impl From<PrismError> for ApiError {
    fn from(err: PrismError) -> Self {
        match err {
            PrismError::InvalidInput(m) => Self::invalid(m),
            PrismError::Conflict(m) => Self::conflict(m),
            PrismError::NotFound => Self::not_found(),
            PrismError::Storage(m)
            | PrismError::SchemaMismatch(m)
            | PrismError::OldReplica(m)
            | PrismError::JoinUnfinished(m)
            | PrismError::BrokenReplica(m) => Self::unavailable(format!("The replica failed: {m}")),
            PrismError::Unavailable(m) => Self {
                status: 503,
                code: BUSY,
                message: format!("The replica is still applying synced changes; try again. ({m})"),
            },
            PrismError::HistoryFull(m) => Self::unavailable(format!(
                "The replica's history is full; writes resume once an admin seals and it catches up. ({m})"
            )),
        }
    }
}

impl From<ReplicaError> for ApiError {
    fn from(err: ReplicaError) -> Self {
        match err {
            ReplicaError::InvalidInput(m) => Self::invalid(m),
            ReplicaError::Conflict(m) => Self::conflict(m),
            ReplicaError::NotFound => Self::not_found(),
            ReplicaError::Json(m) => {
                Self::invalid(format!("The request body is not valid JSON: {m}"))
            }
            other => Self::unavailable(other.to_string()),
        }
    }
}

impl From<serde_json::Error> for ApiError {
    fn from(_: serde_json::Error) -> Self {
        Self::invalid("The request body is not valid JSON.")
    }
}

/// The `code` of an ApiError for `PrismError::Unavailable`.
const BUSY: &str = "busy";
/// How long `call` retries a route that fails with BUSY.
const BUSY_RETRY_FOR: Duration = Duration::from_secs(6);

/// Answers `request` from `client`'s replica.
pub(crate) async fn call(
    client: Arc<PrismClient>,
    link: Option<Arc<HostLink>>,
    request: ApiRequest,
) -> ApiResponse {
    let cluster_machine = match request.cluster_machine.as_str() {
        "" => client
            .get_setting(CLUSTER_MACHINE_SETTING)
            .await
            .ok()
            .flatten()
            .unwrap_or_default(),
        name => name.to_string(),
    };
    let api = Api {
        client,
        link,
        device: request.device.clone(),
        cluster_machine,
        wait: Duration::from_secs(u64::from(request.wait_seconds)),
        prism_url: api_override(&request.prism_url).to_string(),
    };
    // A replica refuses reads and new rows of a table while it applies synced
    // changes to it (Rocky's `Incomplete`), which passes within moments. Every
    // route is safe to run again: reads have no effect, and actions are keyed
    // by their request ID.
    let started = std::time::Instant::now();
    let mut delay = Duration::from_millis(100);
    let reply = loop {
        match api.route(&request).await {
            Err(e) if e.code == BUSY && started.elapsed() + delay < BUSY_RETRY_FOR => {
                tokio::time::sleep(delay).await;
                delay = (delay * 2).min(Duration::from_secs(1));
            }
            other => break other,
        }
    };
    match reply {
        Ok(r) => ApiResponse {
            status: r.status,
            body: r.body.to_string(),
        },
        Err(e) => ApiResponse {
            status: e.status,
            body: json!({"error": e.message, "code": e.code}).to_string(),
        },
    }
}

/// Puts what T3 says of the agent's thread over what its row says.
fn show_live(agent: &mut Value, live: &Live) {
    let id = agent["id"].as_str().unwrap_or_default().to_string();
    let asks = live.questions.iter().any(|q| q.thread_id == id);
    if let Some(running) = live.threads.iter().find(|t| t.thread_id == id) {
        agent["state"] = if asks { "waiting" } else { "running" }.into();
        agent["runStatus"] = running.status.clone().into();
        agent["questionPending"] = asks.into();
    } else if matches!(agent["state"].as_str(), Some("running" | "waiting"))
        && let Some(ended) = live.ended.iter().find(|e| e.id == id)
    {
        let failed = matches!(
            ended.status.as_str(),
            "failed" | "interrupted" | "cancelled"
        );
        agent["state"] = if failed { "failed" } else { "finished" }.into();
        agent["runStatus"] = ended.status.clone().into();
        agent["questionPending"] = false.into();
    }
}

/// `id` as one segment of a path.
pub(crate) fn segment(id: &str) -> String {
    id.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                char::from(b).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

/// The path's segments (percent-decoded) and its query.
fn split(path: &str) -> (Vec<String>, Vec<(String, String)>) {
    let (path, query) = path.split_once('?').unwrap_or((path, ""));
    let segments = path
        .trim_matches('/')
        .split('/')
        .filter(|s| !s.is_empty())
        .map(percent_decode)
        .collect();
    let query = query
        .split('&')
        .filter(|s| !s.is_empty())
        .map(|pair| {
            let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
            (percent_decode(k), percent_decode(&v.replace('+', " ")))
        })
        .collect();
    (segments, query)
}

fn query<'a>(q: &'a [(String, String)], key: &str) -> Option<&'a str> {
    q.iter().find(|(k, _)| k == key).map(|(_, v)| v.as_str())
}

fn str_field(body: &Value, key: &str) -> String {
    body.get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string()
}

/// A follow-up's `attachments`: the files the workers already uploaded to
/// the thread's T3 (`POST /v1/agents/{id}/attachments`), as
/// `[{id, name, mimeType, sizeBytes, type}]`, at most
/// [`MAX_MESSAGE_ATTACHMENTS`]. `type` is T3's attachment type the upload
/// answered: `image` (JPEG, PNG, WebP or GIF of at most 10 MB) or `file`
/// (any type, at most 50 MB); without one, the type it would be staged as.
/// Only these references are stored (in `settings`), never the files.
fn message_attachments(body: &Value) -> Result<Vec<rocky_prism::MessageAttachment>, ApiError> {
    let Some(items) = body.get("attachments").filter(|v| !v.is_null()) else {
        return Ok(Vec::new());
    };
    let Some(items) = items.as_array() else {
        return Err(ApiError::invalid("Attachments must be a list."));
    };
    if items.len() > MAX_MESSAGE_ATTACHMENTS {
        return Err(ApiError::invalid(format!(
            "Send at most {MAX_MESSAGE_ATTACHMENTS} attachments with a message."
        )));
    }
    items
        .iter()
        .map(|item| {
            let id = str_field(item, "id");
            if id.trim().is_empty()
                || id.len() > 256
                || !id
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || "-_:.".contains(c))
            {
                return Err(ApiError::invalid(
                    "An attachment has no valid attachment ID.",
                ));
            }
            let mime = str_field(item, "mimeType").trim().to_ascii_lowercase();
            if mime.len() > 127
                || !mime.split_once('/').is_some_and(|(k, s)| {
                    let token = |t: &str| {
                        !t.is_empty()
                            && t.chars()
                                .all(|c| c.is_ascii_alphanumeric() || "!#$&-^_.+".contains(c))
                    };
                    token(k) && token(s)
                })
            {
                return Err(ApiError::invalid("An attachment has no valid MIME type."));
            }
            let size = item.get("sizeBytes").and_then(Value::as_u64).unwrap_or(0);
            let kind = match str_field(item, "type").as_str() {
                "" => rocky_prism::attachment_type(&mime, size).to_string(),
                k @ (rocky_prism::ATTACHMENT_IMAGE | rocky_prism::ATTACHMENT_FILE) => k.to_string(),
                _ => return Err(ApiError::invalid("An attachment's type is image or file.")),
            };
            if kind == rocky_prism::ATTACHMENT_IMAGE
                && (!rocky_prism::IMAGE_ATTACHMENT_TYPES.contains(&mime.as_str())
                    || !(1..=rocky_prism::MAX_IMAGE_ATTACHMENT_BYTES).contains(&size))
            {
                return Err(ApiError::invalid(
                    "An image attachment is a JPEG, PNG, WebP or GIF of at most 10 MB.",
                ));
            }
            if !(1..=rocky_prism::MAX_FILE_ATTACHMENT_BYTES).contains(&size) {
                return Err(ApiError::invalid(
                    "An attachment is empty or larger than 50 MB.",
                ));
            }
            let raw_name = str_field(item, "name");
            let name: String = raw_name
                .chars()
                .filter(|c| !c.is_control() && *c != '/' && *c != '\\')
                .take(100)
                .collect();
            if matches!(raw_name.trim(), "." | "..") || matches!(name.trim(), "." | "..") {
                return Err(ApiError::invalid("An attachment has an invalid file name."));
            }
            Ok(rocky_prism::MessageAttachment {
                id,
                name: if !name.trim().is_empty() {
                    name
                } else if kind == rocky_prism::ATTACHMENT_IMAGE {
                    "image".into()
                } else {
                    "file".into()
                },
                mime_type: mime,
                size_bytes: size,
                kind,
            })
        })
        .collect()
}

fn parse(json: &str) -> Value {
    serde_json::from_str(json).unwrap_or(Value::Null)
}

struct Api {
    client: Arc<PrismClient>,
    /// This device's direct line to the hosts, once the app set it.
    link: Option<Arc<HostLink>>,
    device: String,
    cluster_machine: String,
    wait: Duration,
    prism_url: String,
}

/// The last health check: for which URL, when, and its answer.
static HEALTH: std::sync::Mutex<Option<(String, std::time::Instant, bool)>> =
    std::sync::Mutex::new(None);

/// Probes the `prism host` a request for `target` would go to, when this
/// device can't tell yet whether it is up, so the request is written
/// pre-claimed for a live host (`rocky_prism::hosts`). One probe of at most
/// `prism_worker::host::HOST_PROBE_TIMEOUT` (two seconds, name lookup
/// included; every prober uses it), and only for a registered host running
/// requests; nothing is written.
async fn probe_host_for(client: &PrismClient, target: &str) {
    static HTTP: std::sync::LazyLock<Option<reqwest::Client>> =
        std::sync::LazyLock::new(|| prism_worker::host::probe_client().ok());
    if let Some(http) = HTTP.as_ref() {
        prism_worker::host::probe_target(client, http, target, now_unix()).await;
    }
}

/// Probes the hosts a fix of `row` may run on ([`probe_host_for`]'s probe,
/// all at once) until one can take it: the writer pre-claims it for the
/// least busy one live to it.
async fn probe_fix_hosts(
    client: &PrismClient,
    row: &rocky_prism::AlertRow,
) -> Result<(), PrismError> {
    static HTTP: std::sync::LazyLock<Option<reqwest::Client>> =
        std::sync::LazyLock::new(|| prism_worker::host::probe_client().ok());
    match HTTP.as_ref() {
        Some(http) => prism_worker::host::probe_fix_hosts(client, http, row, now_unix()).await,
        None => Ok(()),
    }
}

/// Probes the hosts an answer may go to ([`probe_host_for`]'s probe, all at
/// once): the writer pre-claims it only for one live to it.
async fn probe_hosts(client: &PrismClient, hosts: &[rocky_prism::HostEntry]) {
    static HTTP: std::sync::LazyLock<Option<reqwest::Client>> =
        std::sync::LazyLock::new(|| prism_worker::host::probe_client().ok());
    if let Some(http) = HTTP.as_ref() {
        prism_worker::host::probe_hosts_now(client, http, hosts, now_unix()).await;
    }
}

/// The registered host of `machine`, if any.
async fn host_of(client: &PrismClient, machine: &str) -> Vec<rocky_prism::HostEntry> {
    client
        .host_for_target(machine)
        .await
        .ok()
        .flatten()
        .into_iter()
        .collect()
}

/// The machine whose T3 runs an agent, as follow-ups are addressed.
fn agent_machine(agent: &AgentRow) -> &str {
    if agent.client.is_empty() {
        &agent.target
    } else {
        &agent.client
    }
}

/// Existing e-reader configurations may still name the retired ingress.
fn api_override(configured: &str) -> &str {
    let origin = configured.trim().trim_end_matches('/');
    match reqwest::Url::parse(origin)
        .ok()
        .as_ref()
        .and_then(reqwest::Url::host_str)
    {
        Some("prism.quickme.at" | "prism-events.quickme.at") => "",
        _ => origin,
    }
}

/// Registrations are replicated data. Accept only the private listener,
/// with no credentials, DNS, paths or query strings supplied by a peer.
fn mesh_origin(health: &str, own: Option<std::net::Ipv4Addr>) -> Option<String> {
    let addr: std::net::SocketAddrV4 = health
        .strip_prefix("http://")?
        .strip_suffix("/health")?
        .parse()
        .ok()?;
    if addr.port() != rocky_prism::HOST_HEALTH_PORT
        || !prism_worker::host::in_netbird_range(*addr.ip())
    {
        return None;
    }
    let ip = if Some(*addr.ip()) == own {
        std::net::Ipv4Addr::LOCALHOST
    } else {
        *addr.ip()
    };
    Some(format!("http://{ip}:{}", addr.port()))
}

/// A slow or sleeping host must not hold up an answer from a healthy one.
/// Dropping the JoinSet cancels the outstanding probes.
fn probe_origins(origins: Vec<String>) -> tokio::task::JoinSet<Option<String>> {
    static HTTP: std::sync::LazyLock<Option<reqwest::Client>> = std::sync::LazyLock::new(|| {
        reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(prism_worker::host::HOST_PROBE_TIMEOUT)
            .build()
            .ok()
    });
    let mut probes = tokio::task::JoinSet::new();
    let Some(http) = HTTP.as_ref() else {
        return probes;
    };
    for origin in origins {
        probes.spawn(async move {
            let response = http.get(format!("{origin}/v1/health")).send().await.ok()?;
            if !response.status().is_success() {
                return None;
            }
            let body: Value = serde_json::from_str(&response.text().await.ok()?).ok()?;
            (body["ok"] == true).then_some(origin)
        });
    }
    probes
}

async fn next_ready(probes: &mut tokio::task::JoinSet<Option<String>>) -> Option<String> {
    while let Some(answer) = probes.join_next().await {
        if let Ok(Some(origin)) = answer {
            return Some(origin);
        }
    }
    None
}

fn mesh_origins(hosts: &[rocky_prism::HostEntry]) -> Vec<String> {
    let own = prism_worker::host::netbird_address();
    hosts
        .iter()
        .filter_map(|host| mesh_origin(&host.health, own))
        .collect()
}

async fn ready_origin(origins: Vec<String>) -> Option<String> {
    next_ready(&mut probe_origins(origins)).await
}

/// Whether an explicitly configured origin answers at `url` (`GET /v1/health`), remembered
/// briefly so a burst of actions checks once.
async fn workers_reachable(url: &str) -> bool {
    if url.is_empty() {
        return true;
    }
    if let Some((checked, at, ok)) = HEALTH.lock().expect("health").clone()
        && checked == url
        && at.elapsed() < if ok { REACHABLE_FOR } else { UNREACHABLE_FOR }
    {
        return ok;
    }
    static HTTP: std::sync::LazyLock<Option<reqwest::Client>> = std::sync::LazyLock::new(|| {
        reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(4))
            .timeout(Duration::from_secs(5))
            .build()
            .ok()
    });
    let ok = match HTTP.as_ref() {
        Some(http) => match http.get(format!("{url}/v1/health")).send().await {
            Ok(resp) if resp.status().is_success() => resp
                .text()
                .await
                .ok()
                .and_then(|t| serde_json::from_str::<Value>(&t).ok())
                .is_some_and(|v| v["ok"] == json!(true)),
            _ => false,
        },
        None => false,
    };
    *HEALTH.lock().expect("health") = Some((url.to_string(), std::time::Instant::now(), ok));
    ok
}

impl Api {
    async fn route(&self, request: &ApiRequest) -> Result<Reply, ApiError> {
        let (segments, q) = split(&request.path);
        let body = match request.body.as_deref().map(str::trim) {
            None | Some("") => Value::Object(Map::new()),
            Some(text) => serde_json::from_str::<Value>(text)?,
        };
        if !body.is_object() {
            return Err(ApiError::invalid("The request body is not a JSON object."));
        }
        let s: Vec<&str> = segments.iter().map(String::as_str).collect();
        let method = request.method.to_uppercase();
        match (method.as_str(), s.as_slice()) {
            ("GET", ["v1", "health"]) => ok(json!({"ok": true})),
            ("GET", ["v1", "mesh", "health"]) => {
                let hosts = self.client.hosts().await?;
                ok(json!({"ok": ready_origin(mesh_origins(&hosts)).await.is_some()}))
            }
            ("GET", ["v1", "alerts"]) => self.alerts(query(&q, "state").unwrap_or("open")).await,
            ("GET", ["v1", "alerts", id]) => {
                let row = self.alert_row(id).await?;
                ok(self.alert_json(row).await?)
            }
            ("POST", ["v1", "alerts", id, "fix"]) => self.fix_alert(id, &body).await,
            ("GET", ["v1", "agents"]) => self.agents(query(&q, "state").unwrap_or("active")).await,
            ("POST", ["v1", "agents"]) => self.start_agent(&body).await,
            ("GET", ["v1", "agents", id]) => ok(self.shown_agent(id).await?),
            ("GET", ["v1", "agents", id, "activity"]) => self.activity(id).await,
            ("POST", ["v1", "agents", id, "messages"]) => self.message(id, &body).await,
            ("POST", ["v1", "agents", id, "stop"]) => self.stop(id, &body).await,
            ("GET", ["v1", "agent-options"]) => {
                self.agent_options(query(&q, "target").unwrap_or("")).await
            }
            ("GET", ["v1", "projects"]) => self.projects().await,
            ("GET", ["v1", "threads"]) => self.threads().await,
            ("GET", ["v1", "threads", "recent"]) => self.recent_threads().await,
            ("GET", ["v1", "projects", id, "favicon"]) => self.project_favicon(id).await,
            ("GET", ["v1", "questions"]) => self.questions().await,
            ("POST", ["v1", "questions", id, "answer"]) => self.answer_question(id, &body).await,
            ("GET", ["v1", "subscriptions"]) => self.subscriptions().await,
            ("POST", ["v1", "subscriptions"]) => self.save_subscription(&body).await,
            ("POST", ["v1", "subscriptions", "test"]) => self.test_subscription(&body).await,
            ("POST", ["v1", "subscriptions", "events", "dismiss"]) => {
                let Some(ids) = body.get("ids").and_then(Value::as_array) else {
                    return Err(ApiError::invalid(
                        "Name the notifications to dismiss (ids).",
                    ));
                };
                let ids: Vec<String> = ids
                    .iter()
                    .filter_map(|id| id.as_str().map(str::to_owned))
                    .collect();
                let c = &self.client;
                let dismissed = retrying(|| c.dismiss_subscription_events(&ids)).await?;
                ok(json!({"dismissed": dismissed}))
            }
            // Only a device decides (docs/automations.md): Prism's MCP server
            // has no tool for either.
            ("POST", ["v1", "subscriptions", "actions", "decide"]) => {
                self.decide_actions(&body).await
            }
            ("PUT", ["v1", "subscriptions", id, "access"]) => self.allow_access(id, &body).await,
            ("PUT", ["v1", "subscriptions", id, "enabled"]) => {
                let Some(enabled) = body.get("enabled").and_then(Value::as_bool) else {
                    return Err(ApiError::invalid(
                        "Say whether the subscription is enabled.",
                    ));
                };
                self.change_subscription(id, |s, _| s.enabled = enabled)
                    .await
            }
            ("POST", ["v1", "subscriptions", id, "run"]) => {
                self.change_subscription(id, |s, now| s.run_requested_at = now)
                    .await
            }
            ("DELETE", ["v1", "subscriptions", id]) => {
                let (c, id, now) = (&self.client, id.to_string(), now_unix());
                if !retrying(|| c.delete_subscription(&id, now)).await? {
                    return Err(ApiError::not_found());
                }
                ok(json!({"ok": true}))
            }
            ("GET", ["v1", "machines"]) => self.machines().await,
            ("GET", ["v1", "machines", "metrics"]) => self.host_metrics().await,
            ("GET", ["v1", "settings", "model"]) => self.model_settings().await,
            ("PUT", ["v1", "settings", "model"]) => self.set_model(&body).await,
            ("PUT", ["v1", "settings", "reasoning"]) => self.set_reasoning(&body).await,
            ("GET", ["v1", "android", "settings"]) => self.android_settings().await,
            ("GET", ["v1", "assistant", "conversations"]) => {
                self.assistant_conversations(query(&q, "limit")).await
            }
            ("GET", ["v1", "assistant", "conversations", id]) => {
                let c = self.client.assistant_conversation(id).await?;
                ok(json!({
                    "conversation": conversation_json(&c.conversation),
                    "entries": c.entries.iter().map(|e| json!({"id": e.entry_id, "body": e.body})).collect::<Vec<_>>(),
                    "history": c.history,
                }))
            }
            ("PUT", ["v1", "assistant", "conversations", id]) => {
                self.save_assistant_conversation(id, &body).await
            }
            ("DELETE", ["v1", "assistant", "conversations", id]) => {
                let (c, id, now) = (&self.client, id.to_string(), now_unix());
                retrying(|| c.delete_assistant_conversation(&id, &self.device, now)).await?;
                ok(json!({"ok": true}))
            }
            ("POST", ["v1", "calls", "dial"]) => {
                let number = str_field(&body, "number").trim().to_string();
                if number.is_empty() {
                    return Err(ApiError::invalid("Provide a phone number to dial."));
                }
                let request_id = self.request_id(&body, &format!("dial:{number}"))?;
                let c = &self.client;
                retrying(|| c.request_call(&request_id, &number, &self.device, now_unix())).await?;
                ok(json!({"ok": true, "request_id": request_id}))
            }
            ("GET", ["v1", "calls", "pending"]) => {
                let since = now_unix().saturating_sub(120);
                let rows = self.client.pending_call_requests(since).await?;
                ok(json!({"requests": rows}))
            }
            ("POST", ["v1", "calls", request_id, "done"]) => {
                let err = body
                    .get("error")
                    .and_then(Value::as_str)
                    .map(str::to_string);
                let (c, id) = (&self.client, request_id.to_string());
                retrying(|| c.finish_call_request(&id, now_unix(), err.as_deref())).await?;
                ok(json!({"ok": true}))
            }
            ("PUT", ["v1", "presence"]) => {
                // Whether the owner is at this Mac (rocky-prism's presence.rs).
                let Some(present) = body.get("present").and_then(Value::as_bool) else {
                    return Err(ApiError::invalid("Say whether the owner is present."));
                };
                if self.device.is_empty() {
                    return Err(ApiError::invalid("This device has no name."));
                }
                let reason = str_field(&body, "reason");
                let now = now_unix();
                let last_input = body
                    .get("last_input_at")
                    .and_then(Value::as_i64)
                    .unwrap_or(0)
                    .min(now);
                let c = &self.client;
                retrying(|| c.report_presence(&self.device, present, &reason, last_input, now))
                    .await?;
                ok(json!({"ok": true}))
            }
            // Live's watches and inbox (docs/live-watches.md): read and
            // acknowledged on this device's replica, so neither needs the
            // workers; creating a watch needs T3 and goes to them.
            ("GET", ["v1", "live", "inbox"]) => {
                self.need_device()?;
                let limit = query(&q, "limit")
                    .and_then(|l| l.parse().ok())
                    .unwrap_or(20);
                let page = self
                    .client
                    .live_inbox(&self.device, query(&q, "cursor").unwrap_or(""), limit)
                    .await?;
                ok(prism_worker::live_watch::inbox_json(&page))
            }
            ("POST", ["v1", "live", "inbox", "ack"]) => {
                self.need_device()?;
                let acks =
                    prism_worker::live_watch::parse_acks(&body).map_err(ApiError::invalid)?;
                let c = &self.client;
                let n = retrying(|| c.ack_live_inbox(&self.device, &acks, now_unix())).await?;
                ok(json!({"acked": n}))
            }
            ("GET", ["v1", "live", "watches"]) => {
                self.need_device()?;
                let closed = query(&q, "closed") == Some("true");
                let watches = self
                    .client
                    .list_live_watches(&self.device, closed, now_unix())
                    .await?;
                ok(
                    json!({"watches": watches.iter().map(prism_worker::live_watch::watch_json).collect::<Vec<_>>()}),
                )
            }
            ("DELETE", ["v1", "live", "watches", id]) => {
                self.need_device()?;
                let (c, id) = (&self.client, id.to_string());
                let was_open =
                    retrying(|| c.cancel_live_watch(&id, &self.device, now_unix())).await?;
                ok(json!({"cancelled": was_open}))
            }
            _ => Err(ApiError::not_found()),
        }
    }

    fn need_device(&self) -> Result<(), ApiError> {
        if self.device.is_empty() {
            return Err(ApiError::invalid("This device has no name."));
        }
        Ok(())
    }

    // --- Directly --------------------------------------------------------

    /// Has a host do it now, over HTTP (`link.rs`): `Some` with the host's
    /// answer, or with `pending` as a `202` while the request waits for a
    /// host. None: this device has no direct line, or no host takes such
    /// requests yet, and the request goes through the replica.
    async fn direct(
        &self,
        path: String,
        request_id: &str,
        mut body: Value,
        pending: Value,
    ) -> Result<Option<Reply>, ApiError> {
        let Some(link) = &self.link else {
            return Ok(None);
        };
        body["requestId"] = request_id.into();
        let answer = match link.post(&path, request_id, body, self.wait).await {
            Sent::NotTaken => return Ok(None),
            Sent::Waits(why) => {
                let mut body = pending;
                body["pending"] = true.into();
                return Ok(Some(Reply {
                    status: 202,
                    body: detailed(body, &Some(why)),
                }));
            }
            Sent::Answer(answer) => answer,
        };
        let body = parse(&answer.body);
        if (200..300).contains(&answer.status) {
            return Ok(Some(Reply {
                status: answer.status,
                body,
            }));
        }
        let message = match str_field(&body, "error") {
            text if text.is_empty() => format!("Prism answered HTTP {}.", answer.status),
            text => text,
        };
        Err(ApiError {
            status: answer.status,
            code: match body["code"].as_str().unwrap_or_default() {
                "invalid" => "invalid",
                "not_found" => "not_found",
                "refused" => "refused",
                "expired" => "expired",
                "conflict" => "conflict",
                _ => "failed",
            },
            message,
        })
    }

    // --- Who runs it -----------------------------------------------------

    /// Whether request `id` of `table` waits with nobody to run it now:
    /// `Some(why)` while the workers are unreachable and no `prism host`
    /// holds it (it waits for the leader). `None`: the workers or a host run
    /// it, and the call waits for its outcome.
    async fn unless_reachable(
        &self,
        table: RequestTable,
        id: &str,
    ) -> Result<Option<String>, ApiError> {
        // A host that holds it runs it whether the workers answer or not:
        // no need to ask them first (up to five seconds on a bad network).
        let held_by_host = self
            .client
            .request_outcome(table, id)
            .await?
            .and_then(|o| o.claimed_by)
            .is_some_and(|c| c.starts_with(rocky_prism::HOST_CLAIM_PREFIX));
        if held_by_host {
            return Ok(None);
        }
        let reachable = if self.prism_url.is_empty() {
            let hosts = self.client.hosts().await?;
            // Before the first registration syncs, keep waiting for the
            // outcome as an unconfigured replica always has.
            hosts.is_empty() || ready_origin(mesh_origins(&hosts)).await.is_some()
        } else {
            workers_reachable(&self.prism_url).await
        };
        if reachable {
            return Ok(None);
        }
        Ok(Some(
            "Prism is unreachable; the request waits for it.".into(),
        ))
    }

    /// Waits for a request's outcome, unless nobody runs it now.
    async fn idempotent_finished(
        &self,
        table: RequestTable,
        id: &str,
        unreachable: Option<String>,
    ) -> Result<Option<RequestOutcome>, ApiError> {
        if unreachable.is_some() {
            return Ok(None);
        }
        let c = &self.client;
        self.finished_within(self.wait, || c.request_outcome(table, id))
            .await
    }

    // --- Waiting for the leader -----------------------------------------

    /// Polls `outcome` until the leader finished the request or `wait`
    /// passed: `Some(outcome)` once it is done.
    async fn finished_within<F, Fut>(
        &self,
        wait: Duration,
        mut outcome: F,
    ) -> Result<Option<RequestOutcome>, ApiError>
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = Result<Option<RequestOutcome>, PrismError>>,
    {
        let deadline = tokio::time::Instant::now() + wait;
        // Read again as soon as the outcome syncs in (Rocky's observe,
        // watched before the first read so no change slips between), and
        // every POLL besides.
        let mut changes = if wait.is_zero() {
            None
        } else {
            self.client
                .observe(Some(REQUEST_TABLES.iter().map(|t| t.to_string()).collect()))
                .await
                .ok()
        };
        loop {
            if let Some(o) = outcome().await?
                && o.done_at.is_some()
            {
                if !o.error.is_empty() {
                    return Err(ApiError::from_outcome(&o.error));
                }
                return Ok(Some(o));
            }
            let now = tokio::time::Instant::now();
            if now >= deadline {
                return Ok(None);
            }
            let pause = POLL.min(deadline - now);
            match changes.as_mut() {
                Some(events) => {
                    tokio::select! {
                        change = events.next() => if change.is_err() { changes = None; },
                        _ = tokio::time::sleep(pause) => {}
                    }
                }
                None => tokio::time::sleep(pause).await,
            }
        }
    }

    /// How long to wait for the workers: not at all while nobody runs the
    /// request now.
    fn wait_for(&self, unreachable: &Option<String>) -> Duration {
        if unreachable.is_some() {
            Duration::ZERO
        } else {
            self.wait
        }
    }

    fn request_id(&self, body: &Value, fallback: &str) -> Result<String, ApiError> {
        let id = str_field(body, "requestId");
        if id.len() > MAX_REQUEST_ID_BYTES {
            return Err(ApiError::invalid("requestId is too long."));
        }
        Ok(if id.is_empty() {
            // Without one, the same request from this device is the same row.
            sha256_hex(&format!("{}:{fallback}", self.device))
        } else {
            id
        })
    }

    // --- Alerts ----------------------------------------------------------

    async fn alerts(&self, state: &str) -> Result<Reply, ApiError> {
        let filter = match state {
            "open" => AlertFilter::Open,
            "recent" => AlertFilter::Recent {
                since: now_unix() - RECENT_SECS,
            },
            "all" => AlertFilter::All,
            _ => return Err(ApiError::invalid("state must be open, recent or all.")),
        };
        let agents = self.client.list_agents().await?;
        let mut out = Vec::new();
        for alert in self.client.list_alerts(filter).await? {
            // An episode gets its number from the leader; until then it is not shown.
            if alert.id == 0 {
                continue;
            }
            out.push(self.alert_value(alert, &agents));
        }
        out.sort_by_key(|a| std::cmp::Reverse(a.get("id").and_then(Value::as_i64).unwrap_or(0)));
        ok(json!({"alerts": out}))
    }

    async fn alert_row(&self, id: &str) -> Result<AlertView, ApiError> {
        let number: i64 = id
            .trim_start_matches('#')
            .parse()
            .map_err(|_| ApiError::not_found())?;
        self.client
            .list_alerts(AlertFilter::All)
            .await?
            .into_iter()
            .find(|a| a.id == number && number > 0)
            .ok_or_else(ApiError::not_found)
    }

    async fn alert_json(&self, alert: AlertView) -> Result<Value, ApiError> {
        let agents = self.client.list_agents().await?;
        Ok(self.alert_value(alert, &agents))
    }

    /// The app's Alert: the replica's view with its agents instead of its
    /// requests.
    fn alert_value(&self, alert: AlertView, agents: &[AgentRow]) -> Value {
        let number = alert.id;
        let mut v = serde_json::to_value(&alert).unwrap_or_else(|_| json!({}));
        if let Some(map) = v.as_object_mut() {
            map.remove("actions");
            let list: Vec<Value> = agents
                .iter()
                .filter(|a| a.alert_id == number)
                .map(|a| self.agent_view(a))
                .collect();
            map.insert("agents".into(), Value::Array(list));
        }
        v
    }

    async fn fix_alert(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let alert = self.alert_row(id).await?;
        let instruction = str_field(body, "instruction");
        let request_id = self.request_id(body, &format!("{ACTION_FIX}:{}", alert.key))?;
        let c = &self.client;
        if let Some(row) = c.alert_by_key(&alert.key).await? {
            probe_fix_hosts(c, &row).await?;
        }
        let req = AlertActionRequest {
            request_id: request_id.clone(),
            alert: alert.key.clone(),
            kind: ACTION_FIX.into(),
            instruction,
            requested_by: self.device.clone(),
        };
        retrying(|| c.request_alert_action(req.clone(), now_unix())).await?;
        let unreachable = self
            .unless_reachable(RequestTable::AlertActions, &request_id)
            .await?;
        let done = self
            .finished_within(self.wait_for(&unreachable), || async {
                Ok(c.alert_action(&request_id).await?.map(|a| RequestOutcome {
                    requested_at: a.requested_at,
                    claimed_by: a.claimed_by,
                    done_at: a.done_at,
                    error: a.error,
                    thread_id: a.thread_id,
                    link: a.link,
                }))
            })
            .await?;
        Ok(match done {
            Some(o) => Reply {
                status: 201,
                body: json!({"agent": self.started_agent(&o, alert.id).await?}),
            },
            None => Reply {
                status: 202,
                body: detailed(
                    json!({"agent": self.pending_agent(alert.id), "pending": true}),
                    &unreachable,
                ),
            },
        })
    }

    // --- Agents ----------------------------------------------------------

    async fn agent(&self, id: &str) -> Result<AgentRow, ApiError> {
        self.client
            .get_agent(id)
            .await?
            .ok_or_else(ApiError::not_found)
    }

    fn agent_view(&self, a: &AgentRow) -> Value {
        prism_worker::agents::agent_view(a, &self.cluster_machine)
    }

    /// A thread this replica has no agent of.
    fn unknown_agent(&self, id: &str) -> Value {
        self.agent_view(&AgentRow {
            thread_id: id.into(),
            state: "active".into(),
            updated_at: now_unix(),
            ..AgentRow::default()
        })
    }

    /// The agent a finished start launched: its row once it replicated,
    /// else what the request recorded.
    async fn started_agent(&self, o: &RequestOutcome, alert_id: i64) -> Result<Value, ApiError> {
        if let Some(agent) = self.client.get_agent(&o.thread_id).await? {
            return Ok(self.agent_view(&agent));
        }
        Ok(json!({
            "id": o.thread_id,
            "alertId": alert_id,
            "state": "running",
            "runStatus": "running",
            "requestedBy": self.device,
            "createdAt": now_unix(),
            "t3": {"threadId": o.thread_id, "link": o.link,
                   "environmentId": link_environment(&o.link).unwrap_or_default()},
        }))
    }

    /// The agent of a start the leader has not run yet. Its `id` is empty:
    /// there is no thread yet.
    fn pending_agent(&self, alert_id: i64) -> Value {
        json!({
            "id": "",
            "title": "Waiting for Prism",
            "alertId": alert_id,
            "state": "running",
            "runStatus": "pending",
            "requestedBy": self.device,
            "createdAt": now_unix(),
        })
    }

    async fn agents(&self, state: &str) -> Result<Reply, ApiError> {
        let since = match state {
            "active" | "recent" => now_unix() - RECENT_SECS,
            "all" => 0,
            _ => return Err(ApiError::invalid("state must be active, recent or all.")),
        };
        let live = self.live().await;
        let mut views: Vec<Value> = match self.client.list_agents().await {
            Err(_) if self.link.is_some() => Vec::new(),
            agents => agents?.iter().map(|a| self.agent_view(a)).collect(),
        };
        // Those the replica hasn't heard of yet. One that T3 moved is listed
        // under its new ID.
        for agent in self.link.as_ref().map(|l| l.started()).unwrap_or_default() {
            let id = agent["id"].as_str().unwrap_or_default();
            if views.iter().any(|v| v["id"] == id)
                || matches!(self.client.get_agent(id).await, Ok(Some(_)))
            {
                continue;
            }
            views.push(agent);
        }
        views.sort_by_key(|v| std::cmp::Reverse(v["createdAt"].as_i64()));
        let mut out = Vec::new();
        for mut v in views {
            let at = |key: &str| v[key].as_i64().unwrap_or_default();
            if at("updatedAt").max(at("createdAt")) < since {
                continue;
            }
            if let Some(live) = &live {
                show_live(&mut v, live);
            }
            let s = v["state"].as_str().unwrap_or_default();
            if state == "active" && s != "running" && s != "waiting" {
                continue;
            }
            if state == "recent" && s == "stale" {
                continue;
            }
            out.push(v);
            if out.len() == AGENT_LIMIT {
                break;
            }
        }
        ok(json!({"agents": out}))
    }

    /// The agent as a screen shows it: what T3 says now over what is known.
    async fn shown_agent(&self, id: &str) -> Result<Value, ApiError> {
        let mut view = match self.agent(id).await {
            Ok(agent) => self.agent_view(&agent),
            Err(err) => {
                let started = self.link.as_ref().map(|l| l.started()).unwrap_or_default();
                started.into_iter().find(|s| s["id"] == id).ok_or(err)?
            }
        };
        if let Some(live) = self.live().await {
            show_live(&mut view, &live);
        }
        Ok(view)
    }

    async fn live(&self) -> Option<Arc<Live>> {
        self.link.as_ref()?.live().await
    }

    /// [`Api::activity`] from the thread's T3 now. The pages its steps show
    /// and the status it published are the replica's.
    async fn live_activity(&self, id: &str) -> Option<Value> {
        let link = self.link.as_ref()?;
        let agent = self.shown_agent(id).await.ok()?;
        let steps = link.steps(&segment(id)).await?;
        let mut items = steps["items"].as_array()?.clone();
        let c = &self.client;
        let kept = c.get_agent_activity(id).await.ok().flatten();
        let kept = kept.map(|a| parse(&a.items_json)).unwrap_or_default();
        for old in kept.as_array().into_iter().flatten() {
            if old["embed"].is_object()
                && let Some(item) = items.iter_mut().find(|i| i["id"] == old["id"])
            {
                item["embed"] = old["embed"].clone();
            }
        }
        let mut out = json!({"agent": agent, "status": steps["status"], "items": items});
        let surface = c.get_agent_status(id).await.ok().flatten();
        if let Some(surface) = surface
            .map(|s| parse(&s.surface_json))
            .filter(Value::is_object)
        {
            out["statusSurface"] = surface;
        }
        Some(out)
    }

    async fn activity(&self, id: &str) -> Result<Reply, ApiError> {
        if let Some(activity) = self.live_activity(id).await {
            return ok(activity);
        }
        let agent = self.agent(id).await?;
        let id = agent.thread_id.as_str();
        let activity = self.client.get_agent_activity(id).await?;
        let (status, items) = match activity {
            Some(a) => (a.status, parse(&a.items_json)),
            None => (String::new(), json!([])),
        };
        let items = if items.is_array() { items } else { json!([]) };
        let mut out = json!({"agent": self.agent_view(&agent), "status": status, "items": items});
        // The thread's own status, an A2UI surface it published with
        // Prism MCP (worker/src/agent_status.rs validated it).
        if let Some(surface) = self
            .client
            .get_agent_status(id)
            .await?
            .map(|s| parse(&s.surface_json))
            .filter(Value::is_object)
        {
            out["statusSurface"] = surface;
        }
        ok(out)
    }

    async fn start_agent(&self, body: &Value) -> Result<Reply, ApiError> {
        let task = str_field(body, "task");
        let request = str_field(body, "request");
        if !AGENT_TASKS.contains(&task.as_str()) {
            return Err(ApiError::invalid(format!(
                "Unknown task {task:?}: use fix, do, alert, deploy or retire."
            )));
        }
        if request.trim().is_empty() {
            return Err(ApiError::invalid("Say what the agent should do."));
        }
        if request.trim().chars().count() > MAX_TEXT_CHARS {
            return Err(ApiError::invalid(
                "Please keep the request under 10,000 characters.",
            ));
        }
        let target = str_field(body, "target");
        let project = body["projectId"]
            .as_str()
            .unwrap_or(prism_worker::magic::DEFAULT_PROJECT);
        let model = match body.get("model") {
            Some(m) if m.is_object() => m.to_string(),
            _ => String::new(),
        };
        let request_id = self.request_id(body, &format!("agent:{task}:{target}:{request}"))?;
        let pending = json!({"agent": self.pending_agent(0)});
        if let Some(reply) = self
            .direct(
                crate::link::START.into(),
                &request_id,
                body.clone(),
                pending,
            )
            .await?
        {
            return Ok(reply);
        }
        let c = &self.client;
        probe_host_for(c, rocky_prism::first_machine(&target, project)).await;
        retrying(|| {
            c.request_agent(
                &request_id,
                &task,
                &target,
                &request,
                &model,
                project,
                &self.device,
                now_unix(),
            )
        })
        .await?;
        let unreachable = self
            .unless_reachable(RequestTable::AgentRequests, &request_id)
            .await?;
        Ok(
            match self
                .finished_within(self.wait_for(&unreachable), || {
                    c.request_outcome(RequestTable::AgentRequests, &request_id)
                })
                .await?
            {
                Some(o) => Reply {
                    status: 201,
                    body: json!({"agent": self.started_agent(&o, 0).await?}),
                },
                None => Reply {
                    status: 202,
                    body: detailed(
                        json!({"agent": self.pending_agent(0), "pending": true}),
                        &unreachable,
                    ),
                },
            },
        )
    }

    async fn message(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let text = str_field(body, "text");
        if text.trim().is_empty() {
            return Err(ApiError::invalid("Say what the agent should do."));
        }
        if text.trim().chars().count() > MAX_TEXT_CHARS {
            return Err(ApiError::invalid(
                "Please keep the message under 10,000 characters.",
            ));
        }
        let attachments = message_attachments(body)?;
        let request_id = self.request_id(body, &format!("message:{id}:{text}"))?;
        let c = &self.client;
        if self.link.is_some() {
            // The host needs no row of the agent to reach its thread.
            let known = c.get_agent(id).await.ok().flatten();
            let agent = known.map_or_else(|| self.unknown_agent(id), |a| self.agent_view(&a));
            let mut direct = json!({"text": text.trim()});
            if !attachments.is_empty() {
                direct["attachments"] = json!(attachments);
            }
            let path = format!("/v1/threads/{}/messages", segment(id));
            if let Some(reply) = self
                .direct(path, &request_id, direct, json!({"agent": agent}))
                .await?
            {
                return Ok(reply);
            }
        }
        let agent = self.agent(id).await?;
        probe_host_for(c, agent_machine(&agent)).await;
        retrying(|| {
            c.request_agent_message_with(
                &request_id,
                id,
                text.trim(),
                &attachments,
                &self.device,
                now_unix(),
            )
        })
        .await?;
        let unreachable = self
            .unless_reachable(RequestTable::AgentMessages, &request_id)
            .await?;
        let done = self
            .finished_within(self.wait_for(&unreachable), || {
                c.request_outcome(RequestTable::AgentMessages, &request_id)
            })
            .await?;
        let agent = self.agent_view(&self.agent(id).await?);
        Ok(match done {
            Some(_) => Reply {
                status: 200,
                body: json!({"agent": agent}),
            },
            None => Reply {
                status: 202,
                body: detailed(json!({"agent": agent, "pending": true}), &unreachable),
            },
        })
    }

    async fn stop(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let request_id = self.request_id(body, &format!("stop:{id}"))?;
        let path = format!("/v1/threads/{}/stop", segment(id));
        if let Some(reply) = self
            .direct(path, &request_id, json!({}), json!({"ok": true}))
            .await?
        {
            return Ok(reply);
        }
        let agent = self.agent(id).await?;
        if agent.state != "active" {
            return ok(json!({"ok": true}));
        }
        let c = &self.client;
        probe_host_for(c, agent_machine(&agent)).await;
        retrying(|| c.request_agent_stop(&request_id, id, &self.device, now_unix())).await?;
        let unreachable = self
            .unless_reachable(RequestTable::AgentMessages, &request_id)
            .await?;
        let done = self
            .idempotent_finished(
                RequestTable::AgentMessages,
                &request_id,
                unreachable.clone(),
            )
            .await?;
        Ok(match done {
            Some(_) => Reply {
                status: 200,
                body: json!({"ok": true}),
            },
            None => Reply {
                status: 202,
                body: detailed(json!({"ok": true, "pending": true}), &unreachable),
            },
        })
    }

    /// What the agent screen offers for `target`: its machine and projects,
    /// and the default model. T3 now owns its model catalog and placement
    /// profiles (nothing reports them to Prism any more), so `models` and
    /// `profiles` are empty: a launch without a model gets T3's defaults.
    async fn agent_options(&self, target: &str) -> Result<Reply, ApiError> {
        let target = target.trim().trim_start_matches('@').to_lowercase();
        let picked = target == "auto";
        let machine = if target.is_empty() || target == CLUSTER_TARGET || picked {
            self.cluster_machine.clone()
        } else {
            target.clone()
        };
        let default_model = self.default_model().await?.unwrap_or_else(|| json!({}));
        let mut projects: Vec<Value> = self
            .client
            .list_projects()
            .await?
            .into_iter()
            .filter(|p| {
                serde_json::from_str::<Vec<String>>(&p.machines_json)
                    .unwrap_or_default()
                    .contains(&machine)
            })
            .map(|p| json!({"id": p.project_id, "name": p.name, "icon": icon(&p.icon_json)}))
            .collect();
        projects.push(json!({"id": "", "name": "Scratch folder"}));
        ok(json!({
            "machine": machine,
            "models": [],
            "defaultModel": default_model,
            "projects": projects,
            "profiles": [],
            "picked": if picked { Value::String(machine.clone()) } else { Value::Null },
        }))
    }

    async fn projects(&self) -> Result<Reply, ApiError> {
        let projects: Vec<Value> = self
            .client
            .list_projects()
            .await?
            .into_iter()
            .map(|p| {
                json!({
                    "id": p.project_id,
                    "name": p.name,
                    "icon": icon(&p.icon_json),
                    "machines": parse(&p.machines_json),
                    "repository": p.repository,
                })
            })
            .collect();
        ok(json!({"projects": projects}))
    }

    // --- Threads ------------------------------------------------------------

    /// Every top-level T3 thread running on every host
    /// (rocky-prism's `running_threads`), newest first.
    async fn threads(&self) -> Result<Reply, ApiError> {
        let live = self.live().await;
        let mut rows = match self.client.list_running_threads(now_unix()).await {
            Err(_) if live.is_some() => Vec::new(),
            rows => rows?,
        };
        if let Some(live) = &live {
            rows.retain(|r| !live.answered.contains(&r.host));
            rows.extend(live.threads.iter().cloned());
            rows.sort_by(|a, b| (b.created_at, &a.thread_id).cmp(&(a.created_at, &b.thread_id)));
        }
        let icons = match self.client.list_project_icons().await {
            Err(_) if live.is_some() => Vec::new(),
            icons => icons?,
        };
        let favicons: std::collections::BTreeMap<String, String> = icons
            .into_iter()
            .filter(|i| !i.data.is_empty())
            .map(|i| (i.project_id, i.revision))
            .collect();
        let mut out = Vec::with_capacity(rows.len());
        for r in rows {
            let agent = matches!(self.client.get_agent(&r.thread_id).await, Ok(Some(_)));
            let icon = serde_json::from_str::<Value>(&r.project_icon)
                .ok()
                .filter(Value::is_object)
                .unwrap_or(Value::Null);
            let favicon = favicons.get(&r.project_id).cloned().unwrap_or_default();
            out.push(json!({
                "id": r.thread_id,
                "environmentId": r.environment_id,
                "host": r.host,
                "projectId": r.project_id,
                "project": r.project_name,
                "projectIcon": icon,
                "projectFavicon": favicon,
                "title": r.title,
                "status": r.status,
                "agentId": if agent { r.thread_id.as_str() } else { "" },
                "createdAt": r.created_at,
                "updatedAt": r.updated_at,
                "seenAt": r.seen_at,
            }));
        }
        ok(json!({"threads": out}))
    }

    /// Recently finished top-level threads that Prism observed outside its agent list.
    async fn recent_threads(&self) -> Result<Reply, ApiError> {
        let since = now_unix() - RECENT_SECS;
        let mut rows = self.client.list_thread_finishes(&[]).await?;
        rows.retain(|row| row.finished_at >= since && !row.status.is_empty());
        rows.sort_by(|a, b| {
            b.finished_at
                .cmp(&a.finished_at)
                .then_with(|| a.thread_id.cmp(&b.thread_id))
        });
        let threads: Vec<_> = rows
            .into_iter()
            .take(AGENT_LIMIT)
            .map(|row| {
                json!({
                    "id": row.thread_id,
                    "environmentId": row.environment_id,
                    "host": row.host,
                    "title": row.title,
                    "status": row.status,
                    "updatedAt": row.finished_at,
                })
            })
            .collect();
        ok(json!({"threads": threads}))
    }

    /// The favicon T3 shows for a project (rocky-prism's `project_icons`).
    async fn project_favicon(&self, id: &str) -> Result<Reply, ApiError> {
        let Some(icon) = self.client.project_icon(id).await? else {
            return Err(ApiError::not_found());
        };
        ok(json!({
            "projectId": icon.project_id,
            "revision": icon.revision,
            "mime": icon.mime,
            "data": icon.data,
        }))
    }

    // --- Questions ---------------------------------------------------------

    async fn question_view(&self, q: &QuestionRow) -> Result<Value, ApiError> {
        let agent = self.client.get_agent(&q.thread_id).await.ok().flatten();
        let (mut environment, mut host, mut title) =
            (q.environment_id.clone(), q.host.clone(), q.title.clone());
        let mut agent_id = String::new();
        if let Some(a) = &agent {
            let v = self.agent_view(a);
            agent_id = a.thread_id.clone();
            if environment.is_empty() {
                environment = v["t3"]["environmentId"].as_str().unwrap_or_default().into();
            }
            if host.is_empty() {
                host = v["t3"]["host"].as_str().unwrap_or_default().into();
            }
            if title.is_empty() {
                title = if a.title.is_empty() {
                    a.kind.clone()
                } else {
                    a.title.clone()
                };
            }
        }
        let payload = parse(&q.payload);
        let items: Vec<Value> = payload["questions"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|pq| {
                let options: Vec<Value> = pq["options"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .map(|o| {
                        json!({
                            "label": o["label"].as_str().unwrap_or_default(),
                            "description": o["description"].as_str().unwrap_or_default(),
                        })
                    })
                    .collect();
                json!({
                    "id": pq["id"].as_str().unwrap_or_default(),
                    "header": pq["header"].as_str().unwrap_or_default(),
                    "question": pq["question"].as_str().unwrap_or_default(),
                    "multiSelect": pq["multiSelect"].as_bool().unwrap_or(false),
                    "options": options,
                })
            })
            .collect();
        Ok(json!({
            "id": q.question_id,
            "threadId": q.thread_id,
            "environmentId": environment,
            "host": host,
            "title": title,
            "createdAt": q.created_at,
            "agentId": agent_id,
            "questions": items,
        }))
    }

    async fn questions(&self) -> Result<Reply, ApiError> {
        let mut out = Vec::new();
        let live = self.live().await;
        let mut open = match self.client.list_open_questions().await {
            Err(_) if live.is_some() => Vec::new(),
            open => open?,
        };
        if let Some(live) = &live {
            let own = |q: &QuestionRow| q.client == rocky_prism::PRISM_QUESTION_CLIENT;
            open.retain(|q| own(q) || !live.answered.contains(&q.host));
            open.extend(live.questions.iter().cloned());
        }
        open.sort_by_key(|q| (q.created_at, q.question_id.clone()));
        for q in &open {
            out.push(self.question_view(q).await?);
        }
        ok(json!({"questions": out}))
    }

    /// The thread that asks question `id`: the app's word, else the replica's.
    async fn asking(&self, id: &str, body: &Value) -> Option<String> {
        let named = str_field(body, "threadId");
        if !named.is_empty() {
            return Some(named);
        }
        let question = self.client.get_open_question(id).await.ok().flatten()?;
        Some(question.thread_id).filter(|thread| !thread.is_empty())
    }

    async fn answer_question(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let answers = body.get("answers").cloned().unwrap_or(Value::Null);
        if answers.as_object().is_none_or(Map::is_empty) {
            return Err(ApiError::invalid("answers is required."));
        }
        // Prism's own questions are the replica's; every other one is T3's.
        if self.link.is_some() && !id.starts_with(rocky_prism::RELAUNCH_QUESTION_PREFIX) {
            let request_id = self.request_id(body, &format!("answer:{id}:{answers}"))?;
            if let Some(thread) = self.asking(id, body).await {
                let path = format!(
                    "/v1/threads/{}/questions/{}/answer",
                    segment(&thread),
                    segment(id)
                );
                let direct = json!({"answers": answers});
                if let Some(reply) = self
                    .direct(path, &request_id, direct, json!({"ok": true}))
                    .await?
                {
                    return Ok(reply);
                }
            }
        }
        let Some(question) = self.client.get_open_question(id).await? else {
            return Err(ApiError::not_found());
        };
        // Prism's own "launch again?" question: the answer is a replica
        // write the runner holding the request acts on, no T3 involved.
        if let Some(answer) = rocky_prism::relaunch_answer(id, &answers.to_string()) {
            let yes = answer.map_err(ApiError::invalid)?;
            self.client.answer_relaunch(id, yes, now_unix()).await?;
            return Ok(done_or_pending(true));
        }
        let request_id = self.request_id(body, &format!("answer:{id}:{answers}"))?;
        let c = &self.client;
        let machine = if question.host.is_empty() {
            &question.client
        } else {
            &question.host
        };
        probe_hosts(c, &host_of(c, machine).await).await;
        let text = answers.to_string();
        retrying(|| c.request_question_answer(&request_id, id, &text, &self.device, now_unix()))
            .await?;
        let unreachable = self
            .unless_reachable(RequestTable::QuestionAnswers, &request_id)
            .await?;
        let done = self
            .idempotent_finished(
                RequestTable::QuestionAnswers,
                &request_id,
                unreachable.clone(),
            )
            .await?;
        Ok(pending_detail(
            done_or_pending(done.is_some()),
            &unreachable,
        ))
    }

    // --- Machines -----------------------------------------------------------

    async fn machines(&self) -> Result<Reply, ApiError> {
        let open = self.client.list_alerts(AlertFilter::Open).await?;
        let mut out = Vec::new();
        for m in self.client.list_machines().await? {
            let mut v = parse(&m.status_json);
            if !v.is_object() {
                v = json!({});
            }
            v["name"] = json!(m.name);
            let alerts: Vec<i64> = open
                .iter()
                .filter(|a| a.id > 0 && a.host == m.name)
                .map(|a| a.id)
                .collect();
            v["openAlerts"] = json!(alerts);
            out.push(v);
        }
        ok(json!({"machines": out}))
    }

    async fn host_metrics(&self) -> Result<Reply, ApiError> {
        if !self.prism_url.is_empty() {
            return Self::metrics_from(&self.prism_url).await;
        }
        let hosts = self.client.hosts().await?;
        Self::mesh_metrics(mesh_origins(&hosts)).await
    }

    /// The fastest healthy replica may itself be unable to reach ClickHouse.
    /// Keep the other probes until the read succeeds. Never fan out metrics queries.
    async fn mesh_metrics(origins: Vec<String>) -> Result<Reply, ApiError> {
        let mut probes = probe_origins(origins);
        let mut last = Err(ApiError::unavailable(
            "No Prism host is reachable for metrics.",
        ));
        while let Some(origin) = next_ready(&mut probes).await {
            let result = Self::metrics_from(&origin).await;
            if matches!(&result, Ok(reply) if reply.status < 500) {
                return result;
            }
            last = result;
        }
        last
    }

    async fn metrics_from(base: &str) -> Result<Reply, ApiError> {
        static HTTP: std::sync::LazyLock<Option<reqwest::Client>> =
            std::sync::LazyLock::new(|| {
                reqwest::Client::builder()
                    .no_proxy()
                    .redirect(reqwest::redirect::Policy::none())
                    .connect_timeout(Duration::from_secs(5))
                    .timeout(Duration::from_secs(20))
                    .build()
                    .ok()
            });
        let http = HTTP
            .as_ref()
            .ok_or_else(|| ApiError::unavailable("Could not initialize HTTP client."))?;
        let resp = http
            .get(format!("{base}/v1/machines/metrics"))
            .send()
            .await
            .map_err(|_| ApiError::unavailable("Could not reach Prism for host metrics."))?;
        let status = i32::from(resp.status().as_u16());
        let text = resp
            .text()
            .await
            .map_err(|_| ApiError::unavailable("Could not read host metrics from Prism."))?;
        let body: Value = serde_json::from_str(&text)
            .map_err(|_| ApiError::unavailable("Prism returned invalid host metrics."))?;
        if (200..300).contains(&status) {
            return ok(body);
        }
        if body.is_object() && body.get("error").is_some() {
            return Ok(Reply { status, body });
        }
        Err(ApiError::unavailable(format!(
            "Prism host metrics failed (HTTP {status})."
        )))
    }

    // --- Model and reasoning --------------------------------------------------

    async fn default_model(&self) -> Result<Option<Value>, ApiError> {
        Ok(self
            .client
            .get_setting(MODEL_SETTING)
            .await?
            .map(|s| parse(&s))
            .filter(Value::is_object))
    }

    /// `GET /v1/settings/model`: the model launches without one start with.
    /// T3 owns the model catalog now (no host reports it to Prism), so
    /// `models` is empty and there is no reasoning level to choose.
    async fn model_settings(&self) -> Result<Reply, ApiError> {
        let model = self.default_model().await?.unwrap_or_else(|| json!({}));
        ok(json!({"model": model, "reasoning": Value::Null, "models": []}))
    }

    async fn set_model(&self, body: &Value) -> Result<Reply, ApiError> {
        let instance = str_field(body, "instanceId");
        let model = str_field(body, "model");
        if instance.is_empty() || model.is_empty() {
            return Err(ApiError::invalid("instanceId and model are required."));
        }
        let provider = str_field(body, "provider");
        let value =
            json!({"instanceId": instance, "provider": provider, "model": model}).to_string();
        let c = &self.client;
        retrying(|| c.set_setting(MODEL_SETTING, &value, now_unix())).await?;
        self.model_settings().await
    }

    async fn set_reasoning(&self, body: &Value) -> Result<Reply, ApiError> {
        let level = str_field(body, "level");
        let settings = self.model_settings().await?.body;
        let Some(reasoning) = settings["reasoning"].as_object() else {
            return Err(ApiError::invalid("This model has no reasoning level."));
        };
        let level = if level == "default" {
            String::new()
        } else {
            level
        };
        let known = reasoning["levels"]
            .as_array()
            .is_some_and(|l| l.iter().any(|x| x.as_str() == Some(level.as_str())));
        if !level.is_empty() && !known {
            return Err(ApiError::invalid(format!(
                "{level:?} is not a reasoning level of this model."
            )));
        }
        let key = reasoning_key(&settings["model"]);
        let c = &self.client;
        retrying(|| c.set_setting(&key, &level, now_unix())).await?;
        self.model_settings().await
    }

    // --- The phone's settings -------------------------------------------------

    /// What the publisher set for this device (worker/src/android_settings.rs
    /// stores it under `android.settings.<device>`), or 404.
    async fn android_settings(&self) -> Result<Reply, ApiError> {
        let key = format!("{ANDROID_SETTINGS}{}", self.device);
        match self.client.get_setting(&key).await?.map(|raw| parse(&raw)) {
            Some(v) if v.is_object() => ok(v),
            _ => Err(ApiError::not_found()),
        }
    }

    // --- The assistant's conversations -----------------------------------------

    /// `GET /v1/assistant/conversations`: every device's, newest first.
    async fn assistant_conversations(&self, limit: Option<&str>) -> Result<Reply, ApiError> {
        let limit = match limit {
            None => CONVERSATION_LIMIT,
            Some(n) => n
                .parse::<usize>()
                .ok()
                .filter(|n| (1..=CONVERSATION_LIMIT).contains(n))
                .ok_or_else(|| ApiError::invalid(format!("limit is 1 to {CONVERSATION_LIMIT}.")))?,
        };
        let list = self.client.list_assistant_conversations(limit).await?;
        ok(json!({"conversations": list.iter().map(conversation_json).collect::<Vec<_>>()}))
    }

    /// `PUT /v1/assistant/conversations/{id}`: the conversation as it is now
    /// (the `revision` it builds on, the `saveId` of the revision it makes,
    /// `title`, `createdAt`, `updatedAt`, `entries` `[{id, body}]`, `history`
    /// `[body]`); this device started it if it is new. Answers
    /// `{"conversation": {id, revision}}` with the committed revision, also
    /// to a retry of the save that committed it; 409 when it changed since
    /// `revision`, 410 once deleted.
    async fn save_assistant_conversation(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let entries: Vec<AssistantEntry> = body
            .get("entries")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
            .map(|e| AssistantEntry {
                entry_id: str_field(e, "id"),
                body: str_field(e, "body"),
            })
            .collect();
        let history: Vec<String> =
            serde_json::from_value(body.get("history").cloned().unwrap_or(json!([])))?;
        let now = now_unix();
        let at = |key: &str| body.get(key).and_then(Value::as_i64).unwrap_or(now);
        let row = AssistantConversationRow {
            conversation_id: id.to_string(),
            device: self.device.clone(),
            title: str_field(body, "title"),
            created_at: at("createdAt"),
            updated_at: at("updatedAt"),
            revision: 0,
        };
        let base = body.get("revision").and_then(Value::as_i64).unwrap_or(0);
        let save_id = str_field(body, "saveId");
        let c = &self.client;
        let saved = retrying(|| {
            c.save_assistant_conversation(
                row.clone(),
                base,
                &save_id,
                entries.clone(),
                history.clone(),
            )
        })
        .await;
        match saved {
            Ok(revision) => ok(json!({"conversation": {"id": id, "revision": revision}})),
            // The tombstone of a deleted conversation: the app drops its copy.
            Err(ReplicaError::Conflict(m)) if m == ASSISTANT_DELETED => Err(ApiError {
                status: 410,
                code: "gone",
                message: m,
            }),
            Err(e) => Err(e.into()),
        }
    }
}

fn done_or_pending(done: bool) -> Reply {
    if done {
        Reply {
            status: 200,
            body: json!({"ok": true}),
        }
    } else {
        Reply {
            status: 202,
            body: json!({"ok": true, "pending": true}),
        }
    }
}

/// A pending body with why this device couldn't run the request itself.
fn detailed(mut body: Value, unreachable: &Option<String>) -> Value {
    if let (Some(why), Some(map)) = (unreachable, body.as_object_mut()) {
        map.insert("detail".into(), json!(why));
    }
    body
}

fn pending_detail(reply: Reply, unreachable: &Option<String>) -> Reply {
    Reply {
        body: detailed(reply.body, unreachable),
        ..reply
    }
}

/// A conversation as the API shows it.
fn conversation_json(c: &AssistantConversationRow) -> Value {
    json!({
        "id": c.conversation_id,
        "device": c.device,
        "title": c.title,
        "createdAt": c.created_at,
        "updatedAt": c.updated_at,
        "revision": c.revision,
    })
}

/// The `settings` key of a model's reasoning level: each model keeps its own.
fn reasoning_key(model: &Value) -> String {
    format!(
        "reasoning:{}/{}",
        model["instanceId"].as_str().unwrap_or_default(),
        model["model"].as_str().unwrap_or_default()
    )
}

/// A project icon as the apps take it, or null when T3 sent none.
fn icon(json: &str) -> Value {
    let v = parse(json);
    if v.get("kind").and_then(Value::as_str).is_some() {
        v
    } else {
        Value::Null
    }
}

/// The environment a T3 link names: `…/threads/<env>/…` for a thread on the
/// called machine, `t3-thread://v2/<env>/…` through a link.
fn link_environment(link: &str) -> Option<String> {
    for marker in ["/threads/", "t3-thread://v2/"] {
        if let Some(pos) = link.find(marker) {
            let rest = &link[pos + marker.len()..];
            if let Some((env, _)) = rest.split_once('/')
                && !env.is_empty()
                && env
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"._%-".contains(&b))
            {
                return Some(percent_decode(env));
            }
        }
    }
    None
}

// --- Subscriptions ---------------------------------------------------------

/// The most notifications `GET /v1/subscriptions` lists.
const SUBSCRIPTION_EVENT_LIMIT: usize = 100;

impl Api {
    async fn subscriptions(&self) -> Result<Reply, ApiError> {
        let now = now_unix();
        let states = self.client.subscription_states().await?;
        let options = self.client.subscription_options().await?;
        let subscriptions: Vec<_> = self
            .client
            .list_subscriptions(false)
            .await?
            .iter()
            .map(|s| {
                SubscriptionView::new(s, states.get(&s.id), now).with_options(s, options.get(&s.id))
            })
            .collect();
        let actions: Vec<Value> = self
            .client
            .list_subscription_actions(now - rocky_prism::EVENT_KEEP_SECS)
            .await?
            .iter()
            .filter(|a| subscriptions.iter().any(|s| s.id == a.subscription_id))
            .map(rocky_prism::SubscriptionActionRow::json)
            .collect();
        let events = self
            .client
            .subscription_events(now - rocky_prism::EVENT_KEEP_SECS, SUBSCRIPTION_EVENT_LIMIT)
            .await?;
        ok(json!({"subscriptions": subscriptions, "events": events, "actions": actions}))
    }

    async fn subscription_view(&self, id: &str) -> Result<Reply, ApiError> {
        let sub = self
            .client
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(ApiError::not_found)?;
        let states = self.client.subscription_states().await?;
        let options = self.client.subscription_options().await?;
        let view = SubscriptionView::new(&sub, states.get(id), now_unix());
        ok(json!({"subscription": view.with_options(&sub, options.get(id))}))
    }

    /// The owner approves (each as the `revision` they saw) and dismisses
    /// what subscriptions proposed.
    async fn decide_actions(&self, body: &Value) -> Result<Reply, ApiError> {
        self.need_device()?;
        let list = |name: &str| {
            body.get(name)
                .and_then(Value::as_array)
                .into_iter()
                .flatten()
        };
        let approve: Vec<(String, String)> = list("approve")
            .map(|a| (str_field(a, "id"), str_field(a, "revision")))
            .collect();
        let dismiss: Vec<String> = list("dismiss")
            .filter_map(|id| id.as_str().map(str::to_owned))
            .collect();
        if approve.is_empty() && dismiss.is_empty() {
            return Err(ApiError::invalid("Name the actions to approve or dismiss."));
        }
        let (c, now) = (&self.client, now_unix());
        let decision =
            retrying(|| c.decide_subscription_actions(&approve, &dismiss, &self.device, now))
                .await?;
        ok(json!({"decision": decision}))
    }

    /// The owner's opt-in: what this subscription may do without asking.
    async fn allow_access(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        self.need_device()?;
        let Some(allowed) = body.get("allowed").and_then(Value::as_array) else {
            return Err(ApiError::invalid("Name the access to allow (allowed)."));
        };
        let allowed: Vec<String> = allowed
            .iter()
            .filter_map(|a| a.as_str().map(str::to_owned))
            .collect();
        let digest = str_field(body, "accessDigest");
        let (c, now) = (&self.client, now_unix());
        retrying(|| c.allow_subscription_access(id, &allowed, &digest, now)).await?;
        self.subscription_view(id).await
    }

    async fn save_subscription(&self, body: &Value) -> Result<Reply, ApiError> {
        let now = now_unix();
        let mut id = str_field(body, "id").trim().to_string();
        let existing = if id.is_empty() {
            None
        } else {
            Some(
                self.client
                    .get_subscription(&id)
                    .await?
                    .ok_or_else(ApiError::not_found)?,
            )
        };
        if existing.as_ref().is_some_and(|s| s.deleted) {
            return Err(ApiError::conflict("This subscription was deleted."));
        }
        let script = str_field(body, "script");
        if id.is_empty() {
            // A retry of the same save is the same subscription.
            let key = format!(
                "subscription:{}:{}",
                str_field(body, "title"),
                sha256_hex(&script)
            );
            id = self
                .request_id(body, &key)?
                .chars()
                .filter(|c| c.is_ascii_alphanumeric())
                .take(20)
                .collect();
        }
        if id.len() > MAX_REQUEST_ID_BYTES || id.contains('/') {
            return Err(ApiError::invalid("The subscription id is not valid."));
        }
        let mut row = SubscriptionRow {
            id: id.clone(),
            title: str_field(body, "title"),
            description: str_field(body, "description"),
            script,
            schedule: str_field(body, "schedule"),
            timezone: str_field(body, "timezone"),
            urgency: str_field(body, "urgency"),
            enabled: body.get("enabled").and_then(Value::as_bool).unwrap_or(true),
            created_by: existing
                .as_ref()
                .map_or(self.device.clone(), |s| s.created_by.clone()),
            created_at: existing.as_ref().map_or(now, |s| s.created_at),
            updated_at: now,
            run_requested_at: existing.as_ref().map_or(0, |s| s.run_requested_at),
            deleted: false,
        };
        check_subscription(&mut row)?;
        let config = body.get("config").filter(|v| !v.is_null()).cloned();
        let access = body
            .get("access")
            .filter(|v| !v.is_null())
            .map(|v| serde_json::from_value::<Vec<rocky_prism::Access>>(v.clone()))
            .transpose()
            .map_err(|e| ApiError::invalid(&format!("access: {e}")))?;
        let c = &self.client;
        retrying(|| c.put_subscription_options(&id, config.clone(), access.clone(), now)).await?;
        retrying(|| c.put_subscription(&row)).await?;
        self.subscription_view(&id).await
    }

    /// Changes one subscription in place with `change` (given the time).
    async fn change_subscription(
        &self,
        id: &str,
        change: impl Fn(&mut SubscriptionRow, i64),
    ) -> Result<Reply, ApiError> {
        let mut row = self
            .client
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(ApiError::not_found)?;
        let now = now_unix();
        change(&mut row, now);
        row.updated_at = now;
        let c = &self.client;
        retrying(|| c.put_subscription(&row)).await?;
        self.subscription_view(id).await
    }

    /// A dry run on the leader: waits for its result, or answers 202 with
    /// `done: false` for the caller to ask again with the same request ID.
    async fn test_subscription(&self, body: &Value) -> Result<Reply, ApiError> {
        let script = str_field(body, "script");
        if script.trim().is_empty() {
            return Err(ApiError::invalid("Give the script to test."));
        }
        if script.len() > rocky_prism::MAX_SCRIPT_BYTES {
            return Err(ApiError::invalid("The script is too long."));
        }
        let state = match body.get("state") {
            None | Some(Value::Null) => "{}".to_string(),
            Some(v @ Value::Object(_)) => v.to_string(),
            Some(_) => return Err(ApiError::invalid("state must be a JSON object.")),
        };
        let request_id =
            self.request_id(body, &format!("subscription-test:{}", sha256_hex(&script)))?;
        let (c, now) = (&self.client, now_unix());
        retrying(|| c.request_subscription_test(&request_id, &script, &state, &self.device, now))
            .await?;
        let deadline = tokio::time::Instant::now() + self.wait;
        loop {
            if let Some(t) = self.client.get_subscription_test(&request_id).await?
                && t.done_at.is_some()
            {
                let mut result = parse(&t.result_json);
                if !result.is_object() {
                    result = json!({"ok": false, "error": t.error});
                }
                result["done"] = json!(true);
                return ok(json!({"test": result}));
            }
            if tokio::time::Instant::now() >= deadline {
                return Ok(Reply {
                    status: 202,
                    body: json!({"pending": true, "requestId": request_id, "test": {"done": false}}),
                });
            }
            tokio::time::sleep(POLL).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn old_device_settings_use_the_mesh() {
        assert_eq!(api_override("https://prism.quickme.at/"), "");
        assert_eq!(api_override("https://prism-events.quickme.at/v1"), "");
        assert_eq!(
            api_override("https://other.example/"),
            "https://other.example"
        );
    }

    #[tokio::test]
    async fn metrics_retry_another_ready_peer_if_the_first_cannot_serve_them() {
        use axum::{Json, Router, http::StatusCode, routing::get};
        let attempted = Arc::new(tokio::sync::Notify::new());
        let mut origins = vec![];
        for primary in [true, false] {
            let socket = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            origins.push(format!("http://{}", socket.local_addr().unwrap()));
            let signal = attempted.clone();
            let wait = attempted.clone();
            let app = Router::new()
                .route(
                    "/v1/health",
                    get(move || {
                        let wait = wait.clone();
                        async move {
                            if !primary {
                                wait.notified().await;
                            }
                            Json(json!({"ok":true}))
                        }
                    }),
                )
                .route(
                    "/v1/machines/metrics",
                    get(move || {
                        let signal = signal.clone();
                        async move {
                            if primary {
                                signal.notify_one();
                                (
                                    StatusCode::SERVICE_UNAVAILABLE,
                                    Json(json!({"error":"not configured"})),
                                )
                            } else {
                                (StatusCode::OK, Json(json!({"hosts":[]})))
                            }
                        }
                    }),
                );
            tokio::spawn(async move { axum::serve(socket, app).await.unwrap() });
        }
        assert_eq!(Api::mesh_metrics(origins).await.unwrap().status, 200);
    }

    #[test]
    fn only_a_registered_private_host_can_supply_the_api_origin() {
        let own = "100.64.0.7".parse().ok();
        assert_eq!(
            mesh_origin("http://100.64.0.7:7412/health", own).as_deref(),
            Some("http://127.0.0.1:7412")
        );
        assert_eq!(
            mesh_origin("http://100.64.0.8:7412/health", own).as_deref(),
            Some("http://100.64.0.8:7412")
        );
        for bad in [
            "http://example.org:7412/health",
            "http://127.0.0.1:7412/health",
            "http://100.64.0.7:7777/health",
            "http://100.64.0.7:7412/other",
        ] {
            assert_eq!(mesh_origin(bad, own), None);
        }
    }

    #[tokio::test]
    async fn one_ready_host_keeps_the_mesh_online() {
        use axum::{Json, Router, routing::get};
        async fn serve(ready: bool) -> String {
            let socket = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let origin = format!("http://{}", socket.local_addr().unwrap());
            let app = Router::new().route(
                "/v1/health",
                get(move || async move { Json(json!({"ok":ready})) }),
            );
            tokio::spawn(async move { axum::serve(socket, app).await.unwrap() });
            origin
        }
        let down = serve(false).await;
        let up = serve(true).await;
        assert_eq!(ready_origin(vec![down.clone(), up.clone()]).await, Some(up));
        assert_eq!(ready_origin(vec![down]).await, None);
        assert_eq!(ready_origin(vec![]).await, None);
    }

    #[test]
    fn paths_split_into_decoded_segments_and_query() {
        let (s, q) = split("/v1/agents/a%2Fb/activity?state=recent&x=a+b");
        assert_eq!(s, ["v1", "agents", "a/b", "activity"]);
        assert_eq!(query(&q, "state"), Some("recent"));
        assert_eq!(query(&q, "x"), Some("a b"));
        assert_eq!(percent_decode("100%"), "100%");
    }

    #[test]
    fn a_follow_ups_attachments_are_checked() {
        let one = |id: &str, name: &str, mime: &str, size: u64| json!({"id": id, "name": name, "mimeType": mime, "sizeBytes": size});
        assert!(
            message_attachments(&json!({"text": "hi"}))
                .unwrap()
                .is_empty()
        );
        assert!(
            message_attachments(&json!({"attachments": null}))
                .unwrap()
                .is_empty()
        );
        let got = message_attachments(
            &json!({"attachments": [one("pending-1", "a/b\nscreen.jpg", "image/jpeg", 10)]}),
        )
        .unwrap();
        assert_eq!(
            got,
            vec![rocky_prism::MessageAttachment {
                id: "pending-1".into(),
                name: "abscreen.jpg".into(),
                mime_type: "image/jpeg".into(),
                size_bytes: 10,
                kind: "image".into(),
            }]
        );
        assert_eq!(
            message_attachments(&json!({"attachments": [one("p", "", "image/png", 1)]})).unwrap()
                [0]
            .name,
            "image"
        );
        // The original files: a PDF, a photo past T3's image limit, a HEIC.
        let typed = |mime: &str, size: u64, kind: &str| {
            let mut a = one("p", "", mime, size);
            a["type"] = json!(kind);
            a
        };
        let got = message_attachments(&json!({"attachments": [
            one("p", "x.pdf", "application/pdf", 40 << 20),
            one("p", "x.jpg", "image/jpeg", (10 << 20) + 1),
            typed("image/heic", 3 << 20, "file"),
            typed("image/jpeg", 2 << 20, "file"),
        ]}))
        .unwrap();
        let kinds: Vec<&str> = got.iter().map(|a| a.kind.as_str()).collect();
        assert_eq!(kinds, ["file", "file", "file", "file"]);
        assert_eq!(got[2].name, "file");
        for bad in [
            json!({"attachments": "x"}),
            json!({"attachments": [one("", "x.jpg", "image/jpeg", 1)]}),
            json!({"attachments": [one("a b", "x.jpg", "image/jpeg", 1)]}),
            json!({"attachments": [one("p", "x", "pdf", 1)]}),
            json!({"attachments": [one("p", "x", "", 1)]}),
            json!({"attachments": [one("p", "x.jpg", "image/jpeg", 0)]}),
            json!({"attachments": [one("p", "x.pdf", "application/pdf", (50 << 20) + 1)]}),
            json!({"attachments": [typed("image/heic", 1, "image")]}),
            json!({"attachments": [typed("image/png", (10 << 20) + 1, "image")]}),
            json!({"attachments": [typed("image/png", 1, "video")]}),
            json!({"attachments": [one("p", ".", "image/jpeg", 1)]}),
            json!({"attachments": [one("p", "..", "image/jpeg", 1)]}),
            json!({"attachments": [one("p", "../", "image/jpeg", 1)]}),
            json!({"attachments": [one("p", " . ", "image/jpeg", 1)]}),
            json!({"attachments": vec![one("p", "x.jpg", "image/jpeg", 1); MAX_MESSAGE_ATTACHMENTS + 1]}),
        ] {
            assert_eq!(message_attachments(&bad).unwrap_err().status, 400, "{bad}");
        }
    }

    #[test]
    fn an_auto_agent_on_a_machines_project_goes_to_that_machine_first() {
        use rocky_prism::first_machine;
        assert_eq!(first_machine("auto", "host:demo-mb/p1"), "demo-mb");
        assert_eq!(first_machine("@Auto", "host:demo-mb/p1"), "demo-mb");
        assert_eq!(first_machine("auto", "auto"), "auto");
        assert_eq!(first_machine("auto", "repo:gitea/x"), "auto");
        assert_eq!(first_machine("auto", ""), "auto");
        assert_eq!(first_machine("demo-tp", "host:demo-mb/p1"), "demo-tp");
    }

    #[test]
    fn links_name_their_environment() {
        assert_eq!(
            link_environment("https://app.t3.codes/threads/env-1/t1").as_deref(),
            Some("env-1")
        );
        assert_eq!(
            link_environment("t3-thread://v2/env%2E2/t1").as_deref(),
            Some("env.2")
        );
        assert_eq!(link_environment("https://example.com/x"), None);
    }

    #[test]
    fn leader_errors_keep_the_servers_statuses() {
        assert_eq!(ApiError::from_outcome("Agent not found.").status, 404);
        assert_eq!(
            ApiError::from_outcome("T3 could not stop this agent. Try again later.").status,
            503
        );
        // A request the leader ran and that failed is told apart from a busy replica.
        assert_eq!(
            ApiError::from_outcome("T3 could not stop this agent. Try again later.").code,
            "failed"
        );
        assert_eq!(ApiError::from_outcome("#4 has already ended.").status, 409);
        assert_eq!(
            ApiError::from_outcome("Say what the agent should do.").status,
            400
        );
    }
}
