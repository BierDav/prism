//! The apps' Prism API (`docs/prism-api.md`), answered from the local replica.
//!
//! `Replica::call` takes a request as `shared/`'s `PrismClient` sends it
//! (method, path with query, JSON body) and returns the status and JSON body
//! the Go server answered with, so the apps keep their client, their models
//! and their sample mode, and only swap the transport.
//!
//! Reads come from the replica. Each action writes a request row (an alert
//! action, an agent start, message or stop, a question or approval answer),
//! which the worker leading the cluster claims and runs; `call` then waits up
//! to `wait_seconds` for its outcome to replicate back and answers with it,
//! like the server did. While the leader is unreachable (offline, no worker
//! leading) it answers `202` with `"pending": true` and the row stays queued:
//! the leader runs it once it syncs.
//!
//! This device never runs a request itself: it only routes it. A request for
//! a machine whose `prism host` is live to this device (it probes the host
//! first when it has no answer from it yet) is written pre-claimed
//! `host:<machine>`, and that host runs it with or without the cluster;
//! anything else is written unclaimed for the leader. When the workers are
//! unreachable (`prism_url`'s health check fails) and no host holds the
//! request, `call` answers `202` at once with the reason: it waits for them.

use crate::{ReplicaError, now_unix, retrying};
use prism_worker::agent_status::{MESSAGE_APPROVAL_PREFIX, message_json};
use prism_worker::quickme;
use rocky_prism::{
    ACTION_FIX, ASSISTANT_DELETED, AgentRow, AlertActionRequest, AlertFilter, AlertView,
    AssistantConversationRow, AssistantEntry, PlacementPolicy, PrismClient, PrismError,
    PutPlacementProfileRequest, QuestionRow, RequestOutcome, RequestTable,
    SetPlacementActionsRequest, SubscriptionRow, SubscriptionView, check_subscription, sha256_hex,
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
    /// This device's name (`david-pixel`, `david-mb`): who requested an
    /// action, and whose key the worker checks an approval's signature with.
    pub device: String,
    /// The T3 host whose models count as the cluster's (placement, models);
    /// empty: the one the leader names (the `cluster_machine` setting).
    #[uniffi(default = "")]
    pub cluster_machine: String,
    /// How long an action waits for the leader's outcome before it answers
    /// `202` (pending).
    #[uniffi(default = 20)]
    pub wait_seconds: u32,
    /// The workers' public URL (`https://prism.quickme.at`), whose health
    /// decides whether a call waits for the request's outcome or answers
    /// `202` at once (no worker or host runs it now); empty: always wait.
    /// The device never runs a request itself.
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
/// The most images one follow-up refers to (uploaded ahead to its T3).
const MAX_MESSAGE_ATTACHMENTS: usize = 4;
const MAX_ATTACHMENT_BYTES: u64 = 1024 * 1024;
/// The images T3 takes as attachments.
const ATTACHMENT_TYPES: [&str; 4] = ["image/jpeg", "image/png", "image/webp", "image/gif"];
const MAX_REQUEST_ID_BYTES: usize = 200;
const POLL: Duration = Duration::from_millis(200);
/// How long a health check's answer holds: reachable, and unreachable.
const REACHABLE_FOR: Duration = Duration::from_secs(30);
const UNREACHABLE_FOR: Duration = Duration::from_secs(10);
/// The `settings` key of the model launches that name none start with.
const MODEL_SETTING: &str = "model";
/// The `settings` key of the user's configured mail accounts (JSON array).
const MAIL_SETTINGS: &str = "mail.accounts";
/// The `settings` key of the Moodle sites and their tokens (JSON array).
const MOODLE_SETTINGS: &str = "moodle.sites";
/// The `settings` keys of each phone's published settings, by device name.
const ANDROID_SETTINGS: &str = "android.settings.";
/// The `settings` key the leader names the cluster machine with.
const CLUSTER_MACHINE_SETTING: &str = "cluster_machine";
/// Ended publications the list still shows for this long.
const PUBLICATION_RECENT_SECS: i64 = 24 * 60 * 60;
/// The links' domain and short host while the leader has written none
/// (`publish.links`, worker/src/publications.rs).
pub(crate) const PUBLISH_DOMAIN: &str = "quickme.at";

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
pub(crate) async fn call(client: Arc<PrismClient>, request: ApiRequest) -> ApiResponse {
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
        device: request.device.clone(),
        cluster_machine,
        wait: Duration::from_secs(u64::from(request.wait_seconds)),
        prism_url: request.prism_url.trim_end_matches('/').to_string(),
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

/// The path's segments (percent-decoded) and its query.
fn split(path: &str) -> (Vec<String>, Vec<(String, String)>) {
    let (path, query) = path.split_once('?').unwrap_or((path, ""));
    let segments = path
        .trim_matches('/')
        .split('/')
        .filter(|s| !s.is_empty())
        .map(decode)
        .collect();
    let query = query
        .split('&')
        .filter(|s| !s.is_empty())
        .map(|pair| {
            let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
            (decode(k), decode(&v.replace('+', " ")))
        })
        .collect();
    (segments, query)
}

fn decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let Ok(hex) = std::str::from_utf8(&bytes[i + 1..i + 3])
            && let Ok(b) = u8::from_str_radix(hex, 16)
        {
            out.push(b);
            i += 3;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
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

/// A follow-up's `attachments`: the images the workers already uploaded to
/// the thread's T3 (`POST /v1/agents/{id}/attachments`), as
/// `[{id, name, mimeType, sizeBytes}]`, at most [`MAX_MESSAGE_ATTACHMENTS`].
/// Only these references are stored (in `settings`), never the images.
fn message_attachments(body: &Value) -> Result<Vec<rocky_prism::MessageAttachment>, ApiError> {
    let Some(items) = body.get("attachments").filter(|v| !v.is_null()) else {
        return Ok(Vec::new());
    };
    let Some(items) = items.as_array() else {
        return Err(ApiError::invalid("Attachments must be a list."));
    };
    if items.len() > MAX_MESSAGE_ATTACHMENTS {
        return Err(ApiError::invalid(format!(
            "Send at most {MAX_MESSAGE_ATTACHMENTS} pictures with a message."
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
                return Err(ApiError::invalid("A picture has no valid attachment ID."));
            }
            let mime = str_field(item, "mimeType");
            if !ATTACHMENT_TYPES.contains(&mime.as_str()) {
                return Err(ApiError::invalid(
                    "Only JPEG, PNG, WebP or GIF pictures can be sent to an agent.",
                ));
            }
            let size = item.get("sizeBytes").and_then(Value::as_u64).unwrap_or(0);
            if !(1..=MAX_ATTACHMENT_BYTES).contains(&size) {
                return Err(ApiError::invalid("A picture is empty or larger than 1 MB."));
            }
            let raw_name = str_field(item, "name");
            let name: String = raw_name
                .chars()
                .filter(|c| !c.is_control() && *c != '/' && *c != '\\')
                .take(100)
                .collect();
            if matches!(raw_name.trim(), "." | "..") || matches!(name.trim(), "." | "..") {
                return Err(ApiError::invalid("A picture has an invalid file name."));
            }
            Ok(rocky_prism::MessageAttachment {
                id,
                name: if name.trim().is_empty() {
                    "image".into()
                } else {
                    name
                },
                mime_type: mime,
                size_bytes: size,
            })
        })
        .collect()
}

fn parse(json: &str) -> Value {
    serde_json::from_str(json).unwrap_or(Value::Null)
}

struct Api {
    client: Arc<PrismClient>,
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

/// Probes the hosts a fix or an answer may go to ([`probe_host_for`]'s
/// probe, all at once): the writer pre-claims it only for one live to it.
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

/// Whether the workers answer at `url` (`GET /v1/health`), remembered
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
    /// This device's name, which a claim or an outcome is recorded under.
    fn sender(&self) -> Result<String, ApiError> {
        if self.device.trim().is_empty() {
            return Err(ApiError::invalid("This device has no name."));
        }
        Ok(self.device.clone())
    }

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
            ("GET", ["v1", "alerts"]) => self.alerts(query(&q, "state").unwrap_or("open")).await,
            ("GET", ["v1", "alerts", id]) => {
                let row = self.alert_row(id).await?;
                ok(self.alert_json(row).await?)
            }
            ("POST", ["v1", "alerts", id, "fix"]) => self.fix_alert(id, &body).await,
            ("GET", ["v1", "agents"]) => self.agents(query(&q, "state").unwrap_or("active")).await,
            ("POST", ["v1", "agents"]) => self.start_agent(&body).await,
            ("GET", ["v1", "agents", id]) => {
                let agent = self.agent(id).await?;
                ok(self.agent_view(&agent))
            }
            ("GET", ["v1", "agents", id, "activity"]) => self.activity(id).await,
            ("POST", ["v1", "agents", id, "messages"]) => self.message(id, &body).await,
            ("POST", ["v1", "agents", id, "stop"]) => self.stop(id, &body).await,
            ("GET", ["v1", "agent-options"]) => {
                self.agent_options(query(&q, "target").unwrap_or("")).await
            }
            ("GET", ["v1", "projects"]) => self.projects().await,
            ("GET", ["v1", "threads"]) => self.threads().await,
            ("GET", ["v1", "projects", id, "favicon"]) => self.project_favicon(id).await,
            ("GET", ["v1", "questions"]) => self.questions().await,
            ("POST", ["v1", "questions", id, "answer"]) => self.answer_question(id, &body).await,
            ("GET", ["v1", "approvals"]) => self.approvals().await,
            ("POST", ["v1", "approvals", id, "answer"]) => self.answer_approval(id, &body).await,
            ("GET", ["v1", "subscriptions"]) => self.subscriptions().await,
            ("POST", ["v1", "subscriptions"]) => self.save_subscription(&body).await,
            ("POST", ["v1", "subscriptions", "test"]) => self.test_subscription(&body).await,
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
            ("GET", ["v1", "settings", "mail"]) => self.mail_settings().await,
            ("PUT", ["v1", "settings", "mail"]) => self.set_mail_settings(&body).await,
            ("GET", ["v1", "settings", "moodle"]) => self.moodle_settings().await,
            ("PUT", ["v1", "settings", "moodle"]) => self.set_moodle_settings(&body).await,
            ("GET", ["v1", "quickme"]) => self.quickme().await,
            ("PUT", ["v1", "quickme", "session"]) => self.quickme_sign_in(&body).await,
            ("DELETE", ["v1", "quickme"]) => self.quickme_sign_out().await,
            ("GET", ["v1", "quickme", "access-token"]) => self.quickme_access_token().await,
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
            ("GET", ["v1", "placement"]) => self.placement().await,
            ("PUT", ["v1", "placement", "profiles", id]) => {
                let req: PutPlacementProfileRequest = serde_json::from_value(body)?;
                let (c, id) = (&self.client, id.to_string());
                retrying(|| c.put_placement_profile(id.clone(), req.clone(), now_unix())).await?;
                self.placement().await
            }
            ("DELETE", ["v1", "placement", "profiles", id]) => {
                let (c, id) = (&self.client, id.to_string());
                retrying(|| c.delete_placement_profile(id.clone())).await?;
                self.placement().await
            }
            ("PUT", ["v1", "placement", "order"]) => {
                let ids: Vec<String> =
                    serde_json::from_value(body.get("ids").cloned().unwrap_or(json!([])))?;
                let c = &self.client;
                retrying(|| c.order_placement_profiles(ids.clone())).await?;
                self.placement().await
            }
            ("PUT", ["v1", "placement", "alert-fix-profile"]) => {
                let profile = str_field(&body, "profile");
                let c = &self.client;
                retrying(|| c.set_alert_fix_profile(profile.clone())).await?;
                self.placement().await
            }
            ("PUT", ["v1", "placement", "actions"]) => {
                let req: SetPlacementActionsRequest = serde_json::from_value(body)?;
                let c = &self.client;
                retrying(|| c.set_placement_actions(req.clone())).await?;
                self.placement().await
            }
            ("PUT", ["v1", "placement", "account-limits", account]) => {
                let limit: rocky_prism::PlacementAccountLimit = serde_json::from_value(body)?;
                let (c, account) = (&self.client, account.to_string());
                retrying(|| c.set_account_limit(&account, Some(limit.clone()), now_unix())).await?;
                self.placement().await
            }
            ("DELETE", ["v1", "placement", "account-limits", account]) => {
                let (c, account) = (&self.client, account.to_string());
                retrying(|| c.set_account_limit(&account, None, now_unix())).await?;
                self.placement().await
            }
            ("PUT", ["v1", "placement", "policy"]) => {
                let policy: PlacementPolicy = serde_json::from_value(body)?;
                let c = &self.client;
                retrying(|| c.set_placement_policy(policy.clone())).await?;
                self.placement().await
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
            // Messages agents asked to send as the owner
            // (worker/src/agent_status.rs, android's OutboundMessages.kt).
            ("POST", ["v1", "outbound-messages", "sweep"]) => self.sweep_messages().await,
            ("POST", ["v1", "outbound-messages", id, "resolved"]) => {
                self.resolved_message(id, &body).await
            }
            ("POST", ["v1", "outbound-messages", id, "claim"]) => {
                self.claim_message(id, &body).await
            }
            ("POST", ["v1", "outbound-messages", id, "done"]) => {
                let error = str_field(&body, "error").trim().to_string();
                let outcome = if error.is_empty() {
                    Ok(str_field(&body, "eventId"))
                } else {
                    Err(error)
                };
                let (c, id, device) = (&self.client, id.to_string(), self.sender()?);
                let row = retrying(|| {
                    c.finish_outbound_message(&id, &device, outcome.clone(), now_unix())
                })
                .await?;
                ok(json!({"message": message_json(&row, now_unix())}))
            }
            ("GET", ["v1", "publications"]) => self.publications().await,
            ("POST", ["v1", "publications", id, "stop"]) => {
                // The owner ends a publication (worker/src/publications.rs);
                // its `prism publish` sees it at its next renewal and stops.
                let (c, id) = (&self.client, id.to_string());
                let by = if self.device.is_empty() {
                    "device"
                } else {
                    self.device.as_str()
                };
                let row = retrying(|| {
                    c.end_publication(&id, None, rocky_prism::END_STOPPED, by, now_unix())
                })
                .await?;
                ok(json!({"ok": true, "state": row.state_at(now_unix())}))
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
            _ => Err(ApiError::not_found()),
        }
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
        if workers_reachable(&self.prism_url).await {
            return Ok(None);
        }
        let held_by_host = self
            .client
            .request_outcome(table, id)
            .await?
            .and_then(|o| o.claimed_by)
            .is_some_and(|c| c.starts_with(rocky_prism::HOST_CLAIM_PREFIX));
        Ok((!held_by_host).then(|| "Prism is unreachable; the request waits for it.".into()))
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
        loop {
            if let Some(o) = outcome().await?
                && o.done_at.is_some()
            {
                if !o.error.is_empty() {
                    return Err(ApiError::from_outcome(&o.error));
                }
                return Ok(Some(o));
            }
            if tokio::time::Instant::now() >= deadline {
                return Ok(None);
            }
            tokio::time::sleep(POLL).await;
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
            probe_hosts(c, &c.alert_action_candidates(&row).await?).await;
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

    /// Go's `agentView`: an agent's state and where its thread is.
    fn agent_view(&self, a: &AgentRow) -> Value {
        let state = match a.state.as_str() {
            "done" => "stale",
            "active" if a.question_pending => "waiting",
            "active" => "running",
            _ if matches!(
                a.run_status.as_str(),
                "failed" | "interrupted" | "cancelled" | "rolled_back"
            ) =>
            {
                "failed"
            }
            _ => "finished",
        };
        let target = if a.target.is_empty() {
            CLUSTER_TARGET
        } else {
            &a.target
        };
        let environment = link_environment(&a.link).unwrap_or_else(|| a.environment_id.clone());
        let host = if !a.host.is_empty() {
            a.host.clone()
        } else if !a.environment_id.is_empty() && target != CLUSTER_TARGET {
            target.to_string()
        } else if !a.client.is_empty() {
            a.client.clone()
        } else {
            self.cluster_machine.clone()
        };
        json!({
            "id": a.thread_id,
            "task": a.kind,
            "title": a.title,
            "alertId": a.alert_id,
            "target": target,
            "state": state,
            "runStatus": a.run_status,
            "questionPending": a.question_pending,
            "lastMessage": a.last_message,
            "createdAt": if a.created_at == 0 { a.updated_at } else { a.created_at },
            "updatedAt": a.updated_at,
            "requestedBy": a.requested_by,
            "t3": {
                "environmentId": environment,
                "threadId": a.thread_id,
                "host": host,
                "link": a.link,
            },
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
        let mut out = Vec::new();
        for a in self.client.list_agents().await? {
            if a.updated_at.max(a.created_at) < since {
                continue;
            }
            let v = self.agent_view(&a);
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

    async fn activity(&self, id: &str) -> Result<Reply, ApiError> {
        let agent = self.agent(id).await?;
        let activity = self.client.get_agent_activity(id).await?;
        let (status, items) = match activity {
            Some(a) => (a.status, parse(&a.items_json)),
            None => (String::new(), json!([])),
        };
        let items = if items.is_array() { items } else { json!([]) };
        let mut out = json!({"agent": self.agent_view(&agent), "status": status, "items": items});
        // The thread's own status, an A2UI surface it published with the
        // Prism SDK (worker/src/agent_status.rs validated it).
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
        let c = &self.client;
        probe_host_for(c, &target).await;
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
        let agent = self.agent(id).await?;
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
        let agent = self.agent(id).await?;
        if agent.state != "active" {
            return ok(json!({"ok": true}));
        }
        let request_id = self.request_id(body, &format!("stop:{id}"))?;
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

    /// What the agent screen offers for `target`: the placement models on
    /// that machine, the placement profiles, and its projects.
    async fn agent_options(&self, target: &str) -> Result<Reply, ApiError> {
        let target = target.trim().trim_start_matches('@').to_lowercase();
        let picked = target == "auto";
        let machine = if target.is_empty() || target == CLUSTER_TARGET || picked {
            self.cluster_machine.clone()
        } else {
            target.clone()
        };
        let placement = self.placement_value().await?;
        let all: Vec<&Value> = placement["models"]
            .as_array()
            .into_iter()
            .flatten()
            .collect();
        let on_machine: Vec<&Value> = all
            .iter()
            .copied()
            .filter(|m| {
                m["machines"]
                    .as_array()
                    .is_some_and(|ms| ms.iter().any(|x| x.as_str() == Some(machine.as_str())))
            })
            .collect();
        let models: Vec<Value> = if on_machine.is_empty() {
            all
        } else {
            on_machine
        }
        .into_iter()
        .map(|m| {
            json!({
                "instanceId": m["instanceId"],
                "provider": m["provider"],
                "model": m["model"],
            })
        })
        .collect();
        let default_model = self
            .default_model()
            .await?
            .or_else(|| models.first().cloned())
            .unwrap_or_else(|| json!({}));
        let profiles: Vec<Value> = placement["profiles"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|p| json!({"id": p["id"], "label": p["label"]}))
            .collect();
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
            "models": models,
            "defaultModel": default_model,
            "projects": projects,
            "profiles": profiles,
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
        let rows = self.client.list_running_threads(now_unix()).await?;
        let favicons: std::collections::BTreeMap<String, String> = self
            .client
            .list_project_icons()
            .await?
            .into_iter()
            .filter(|i| !i.data.is_empty())
            .map(|i| (i.project_id, i.revision))
            .collect();
        let mut out = Vec::with_capacity(rows.len());
        for r in rows {
            let agent = self.client.get_agent(&r.thread_id).await?.is_some();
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

    // --- Questions and approvals -------------------------------------------

    async fn question_view(&self, q: &QuestionRow) -> Result<Value, ApiError> {
        let agent = self.client.get_agent(&q.thread_id).await?;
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
        let mut open = self.client.list_open_questions().await?;
        open.sort_by_key(|q| (q.created_at, q.question_id.clone()));
        for q in &open {
            out.push(self.question_view(q).await?);
        }
        ok(json!({"questions": out}))
    }

    async fn answer_question(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let answers = body.get("answers").cloned().unwrap_or(Value::Null);
        if answers.as_object().is_none_or(Map::is_empty) {
            return Err(ApiError::invalid("answers is required."));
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

    async fn approvals(&self) -> Result<Reply, ApiError> {
        let now = now_unix();
        let mut out: Vec<(i64, Value)> = Vec::new();
        for a in self.client.list_open_approvals(None).await? {
            let v = parse(&a.payload);
            let expires = v["expiresAt"].as_i64().unwrap_or(0);
            if !v.is_object() || (expires != 0 && expires <= now) {
                continue;
            }
            if a.approval_id.starts_with(MESSAGE_APPROVAL_PREFIX)
                && !self
                    .client
                    .get_outbound_message(&a.request_id)
                    .await?
                    .is_some_and(|m| {
                        m.state_at(now) == rocky_prism::MESSAGE_AWAITING
                            && m.resolved_by == self.device
                    })
            {
                continue;
            }
            out.push((a.created_at, v));
        }
        out.sort_by_key(|(at, _)| *at);
        ok(json!({"approvals": out.into_iter().map(|(_, v)| v).collect::<Vec<_>>()}))
    }

    /// The answer as the device signed it; the worker checks the signature
    /// with this device's key (worker/src/approvals.rs).
    async fn answer_approval(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let message = str_field(body, "message");
        let signature = str_field(body, "signature");
        if message.is_empty() {
            return Err(ApiError::invalid("message is required."));
        }
        let Some(approval) = self.client.get_open_approval(id).await? else {
            return Err(ApiError::not_found());
        };
        // The body has no request ID: the same signed answer is one request.
        let request_id = format!(
            "approval:{}",
            sha256_hex(&format!("{}:{id}:{message}:{signature}", self.device))
        );
        let c = &self.client;
        probe_hosts(c, &host_of(c, &approval.machine).await).await;
        retrying(|| {
            c.request_approval_answer(
                &request_id,
                id,
                &message,
                &signature,
                &self.device,
                now_unix(),
            )
        })
        .await?;
        let unreachable = self
            .unless_reachable(RequestTable::ApprovalAnswers, &request_id)
            .await?;
        let done = self
            .idempotent_finished(
                RequestTable::ApprovalAnswers,
                &request_id,
                unreachable.clone(),
            )
            .await?;
        Ok(pending_detail(
            done_or_pending(done.is_some()),
            &unreachable,
        ))
    }

    // --- Outbound messages --------------------------------------------------

    /// This device's work on the agents' outbound messages: it reopens the
    /// approvals of messages it resolved (a pass cut short between
    /// resolving and opening one), then lists the messages to resolve and
    /// those whose approval it signed, to send.
    async fn sweep_messages(&self) -> Result<Reply, ApiError> {
        let (c, device, now) = (&self.client, self.sender()?, now_unix());
        for m in c.awaiting_outbound_messages(&device, now).await? {
            retrying(|| prism_worker::agent_status::open_message_approval(c, &m, now)).await?;
        }
        let resolve = c.resolvable_outbound_messages(now).await?;
        let deliver = c.deliverable_outbound_messages(&device, now).await?;
        let list = |rows: &[rocky_prism::OutboundMessageRow]| {
            rows.iter()
                .map(|m| message_json(m, now))
                .collect::<Vec<_>>()
        };
        ok(json!({"resolve": list(&resolve), "deliver": list(&deliver)}))
    }

    /// The phone resolved a message's recipient to one room (`roomId`,
    /// `roomName`, `account`: its Matrix user) or couldn't (`error`); a
    /// resolved message's approval opens at once.
    async fn resolved_message(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        let (c, id, device) = (&self.client, id.to_string(), self.sender()?);
        let error = str_field(body, "error").trim().to_string();
        let outcome = if error.is_empty() {
            Ok((
                str_field(body, "roomId").trim().to_string(),
                str_field(body, "roomName").trim().to_string(),
                str_field(body, "account").trim().to_string(),
            ))
        } else {
            Err(error)
        };
        let row =
            retrying(|| c.resolve_outbound_message(&id, &device, outcome.clone(), now_unix()))
                .await?;
        if row.state == rocky_prism::MESSAGE_AWAITING {
            let now = now_unix();
            retrying(|| prism_worker::agent_status::open_message_approval(c, &row, now)).await?;
        }
        ok(json!({"message": message_json(&row, now_unix())}))
    }

    /// Takes an approved message to send it, only on this device's own
    /// signature: an answer this device gave, signed with the key whose
    /// public half the app passes (`publicKey`, from its keystore, never
    /// from the replica), over exactly the approval the message makes now,
    /// accepting it, before it expires. The replicated `approved` state
    /// alone never sends anything: any replica may write it. Answers with
    /// what the signature covers, which is all the app sends: the room ID,
    /// the account, the requested recipient (`to`), the text and the Matrix
    /// transaction ID.
    async fn claim_message(&self, id: &str, body: &Value) -> Result<Reply, ApiError> {
        use prism_worker::agent_status::message_approval;
        use prism_worker::approvals::{APPROVAL_NAMESPACE, ApprovalView, verify_sshsig};
        let (c, device, now) = (&self.client, self.sender()?, now_unix());
        let key = str_field(body, "publicKey");
        if key.trim().is_empty() {
            return Err(ApiError::invalid(
                "publicKey is required: this device's own key.",
            ));
        }
        let Some(row) = c.get_outbound_message(id).await? else {
            return Err(ApiError::not_found());
        };
        let state = row.state_at(now);
        if state != rocky_prism::MESSAGE_APPROVED
            || row.decided_by != device
            || row.resolved_by != device
            || row.approval_id != format!("{MESSAGE_APPROVAL_PREFIX}{id}")
            || row.network != "matrix"
        {
            return Err(ApiError::conflict(format!(
                "Message {id} is {state}{}: this device doesn't send it.",
                if row.decided_by.is_empty() || row.decided_by == device {
                    String::new()
                } else {
                    format!(", approved on {}", row.decided_by)
                }
            )));
        }
        let expected = message_approval(&row);
        let signed = c
            .approval_answers_by(&row.approval_id, &device)
            .await?
            .into_iter()
            .any(|a| {
                let Ok(message) = data_encoding::BASE64.decode(a.message.as_bytes()) else {
                    return false;
                };
                serde_json::from_slice::<ApprovalView>(&message).is_ok_and(|view| view == expected)
                    && verify_sshsig(&key, APPROVAL_NAMESPACE, &message, &a.signature).is_ok()
            });
        if !signed {
            return Err(ApiError::conflict(format!(
                "Message {id} needs an approval of its current contents signed with this device's key."
            )));
        }
        if row.room_id.is_empty()
            || row.account.is_empty()
            || row.recipient.is_empty()
            || row.text.is_empty()
        {
            return Err(ApiError::conflict(
                "The signed approval names no room, account, recipient or text.",
            ));
        }
        let id = id.to_string();
        let claimed = retrying(|| c.claim_outbound_message(&id, &device, now_unix())).await?;
        ok(json!({
            "message": message_json(&claimed, now),
            "send": {
                "roomId": row.room_id,
                "account": row.account,
                "to": row.recipient,
                "text": row.text,
                "txnId": claimed.txn_id,
            },
        }))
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
        let base = self.prism_url.trim_end_matches('/');
        if base.is_empty() {
            return Err(ApiError::unavailable(
                "Host metrics require a Prism server URL.",
            ));
        }
        static HTTP: std::sync::LazyLock<Option<reqwest::Client>> =
            std::sync::LazyLock::new(|| {
                reqwest::Client::builder()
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

    // --- Publications ---------------------------------------------------------

    /// `GET /v1/publications`: the live ones, newest first, then those that
    /// ended within [`PUBLICATION_RECENT_SECS`], most recently ended first.
    async fn publications(&self) -> Result<Reply, ApiError> {
        let links = self
            .client
            .get_setting(prism_worker::publications::PUBLISH_LINKS_SETTING)
            .await?
            .map(|s| parse(&s))
            .unwrap_or(Value::Null);
        let host = |key: &str| match links[key].as_str() {
            Some(h) if !h.is_empty() => h.to_string(),
            _ => PUBLISH_DOMAIN.to_string(),
        };
        let (domain, short_host) = (host("domain"), host("shortHost"));
        let now = now_unix();
        let (mut live, mut ended): (Vec<_>, Vec<_>) = self
            .client
            .list_publications()
            .await?
            .into_iter()
            .partition(|p| p.live_at(now));
        // A lapsed one that `prism publish` took back (same machine, name and
        // code) is that live one, not another entry.
        ended.retain(|p| {
            publication_ended_at(p) >= now - PUBLICATION_RECENT_SECS
                && !live
                    .iter()
                    .any(|l| l.machine == p.machine && l.name == p.name && l.code == p.code)
        });
        live.sort_by_key(|p| std::cmp::Reverse(p.created_at));
        ended.sort_by_key(|p| std::cmp::Reverse(publication_ended_at(p)));
        let out: Vec<Value> = live
            .iter()
            .chain(&ended)
            .map(|p| {
                json!({
                    "publicationId": p.publication_id,
                    "machine": p.machine,
                    "name": p.name,
                    "code": p.code,
                    "url": format!("https://{}.{domain}/", p.name),
                    "shortUrl": format!("https://{short_host}/{}", p.code),
                    "target": p.target,
                    "title": p.title,
                    "authenticated": p.authenticated(),
                    "state": p.state_at(now),
                    "endReason": p.end_reason_at(now),
                    "createdAt": p.created_at,
                    "expiresAt": p.expires_at,
                    "deadline": p.deadline,
                    "verifiedAt": p.verified_at,
                    "endedAt": if p.live_at(now) { 0 } else { publication_ended_at(p) },
                })
            })
            .collect();
        ok(json!({"publications": out}))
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

    /// `GET /v1/settings/model`: the model launches without one start with,
    /// its reasoning level, and the models the cluster machine offers (from
    /// the placement reports).
    async fn model_settings(&self) -> Result<Reply, ApiError> {
        let placement = self.placement_value().await?;
        let reported: Vec<&Value> = placement["models"]
            .as_array()
            .into_iter()
            .flatten()
            .collect();
        let models: Vec<Value> = reported
            .iter()
            .map(|m| json!({"instanceId": m["instanceId"], "provider": m["provider"], "model": m["model"]}))
            .collect();
        let model = self
            .default_model()
            .await?
            .or_else(|| models.first().cloned())
            .unwrap_or_else(|| json!({}));
        let reasoning = reported
            .iter()
            .find(|m| m["instanceId"] == model["instanceId"] && m["model"] == model["model"])
            .and_then(|m| m["reasoning"].as_object().cloned());
        let reasoning = match reasoning {
            Some(r)
                if r.get("levels")
                    .and_then(Value::as_array)
                    .is_some_and(|l| !l.is_empty()) =>
            {
                let current = self
                    .client
                    .get_setting(&reasoning_key(&model))
                    .await?
                    .unwrap_or_default();
                json!({
                    "current": current,
                    "default": r.get("default").cloned().unwrap_or(json!("")),
                    "levels": r.get("levels").cloned().unwrap_or(json!([])),
                })
            }
            _ => Value::Null,
        };
        ok(json!({"model": model, "reasoning": reasoning, "models": models}))
    }

    async fn set_model(&self, body: &Value) -> Result<Reply, ApiError> {
        let instance = str_field(body, "instanceId");
        let model = str_field(body, "model");
        if instance.is_empty() || model.is_empty() {
            return Err(ApiError::invalid("instanceId and model are required."));
        }
        let placement = self.placement_value().await?;
        let found = placement["models"]
            .as_array()
            .into_iter()
            .flatten()
            .find(|m| m["instanceId"] == json!(instance) && m["model"] == json!(model))
            .cloned();
        let Some(found) = found else {
            return Err(ApiError::invalid(format!(
                "{model} is not a model the cluster machine offers."
            )));
        };
        let value = json!({"instanceId": instance, "provider": found["provider"], "model": model})
            .to_string();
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

    /// `GET /v1/settings/mail`: the mail server accounts synced via Rocky.
    async fn mail_settings(&self) -> Result<Reply, ApiError> {
        let accounts = self
            .client
            .get_setting(MAIL_SETTINGS)
            .await?
            .map(|s| parse(&s))
            .filter(Value::is_array)
            .unwrap_or_else(|| json!([]));
        ok(json!({ "accounts": accounts }))
    }

    /// `PUT /v1/settings/mail`: replaces the synced mail server accounts.
    async fn set_mail_settings(&self, body: &Value) -> Result<Reply, ApiError> {
        let Some(accounts) = body.get("accounts").and_then(Value::as_array) else {
            return Err(ApiError::invalid("accounts must be a list."));
        };
        for account in accounts {
            check_mail_account(account)?;
        }
        let value = Value::Array(accounts.clone()).to_string();
        let c = &self.client;
        retrying(|| c.set_setting(MAIL_SETTINGS, &value, now_unix())).await?;
        self.mail_settings().await
    }

    /// `GET /v1/settings/moodle`: the Moodle sites and their tokens.
    async fn moodle_settings(&self) -> Result<Reply, ApiError> {
        let sites = self
            .client
            .get_setting(MOODLE_SETTINGS)
            .await?
            .map(|s| parse(&s))
            .filter(Value::is_array)
            .unwrap_or_else(|| json!([]));
        ok(json!({ "sites": sites }))
    }

    /// `PUT /v1/settings/moodle`: replaces the Moodle sites.
    async fn set_moodle_settings(&self, body: &Value) -> Result<Reply, ApiError> {
        let Some(sites) = body.get("sites").and_then(Value::as_array) else {
            return Err(ApiError::invalid("sites must be a list."));
        };
        for site in sites {
            if !site.is_object() {
                return Err(ApiError::invalid("Each Moodle site must be an object."));
            }
            let url = str_field(site, "url");
            if !url.starts_with("https://") && !url.starts_with("http://") {
                return Err(ApiError::invalid("Each Moodle site needs its URL."));
            }
            if str_field(site, "token").trim().is_empty() {
                return Err(ApiError::invalid("Each Moodle site needs its token."));
            }
        }
        let value = Value::Array(sites.clone()).to_string();
        let c = &self.client;
        retrying(|| c.set_setting(MOODLE_SETTINGS, &value, now_unix())).await?;
        self.moodle_settings().await
    }

    // --- QuickMe (docs/quickme.md) ----------------------------------------------

    async fn quickme_settings(
        &self,
    ) -> Result<(Option<quickme::Session>, Option<quickme::Access>), ApiError> {
        let session = quickme::parse_setting::<quickme::Session>(
            self.client.get_setting(quickme::SESSION_SETTING).await?,
        )
        .filter(|s| !s.refresh_token.is_empty());
        let access =
            quickme::parse_setting(self.client.get_setting(quickme::ACCESS_SETTING).await?);
        Ok((session, access))
    }

    /// `GET /v1/quickme`: who is signed in and what the account links.
    async fn quickme(&self) -> Result<Reply, ApiError> {
        let (session, access) = self.quickme_settings().await?;
        ok(quickme::status_json(session.as_ref(), access.as_ref()))
    }

    /// `PUT /v1/quickme/session`: the app's fresh sign-in, which the leading
    /// worker refreshes from now on. The first access token is published at
    /// once, so the apps work before the leader's first refresh.
    async fn quickme_sign_in(&self, body: &Value) -> Result<Reply, ApiError> {
        let refresh_token = str_field(body, "refreshToken");
        let access_token = str_field(body, "accessToken");
        if refresh_token.is_empty() || access_token.is_empty() {
            return Err(ApiError::invalid(
                "refreshToken and accessToken are required.",
            ));
        }
        let Some(expires_in) = body
            .get("expiresIn")
            .and_then(Value::as_i64)
            .filter(|n| *n > 0)
        else {
            return Err(ApiError::invalid(
                "expiresIn must be a positive number of seconds.",
            ));
        };
        let claims =
            quickme::id_token_claims(&str_field(body, "idToken")).map_err(ApiError::invalid)?;
        let now = now_unix();
        let session = quickme::Session {
            refresh_token,
            subject: claims.sub.clone(),
            username: claims.username.clone(),
            email: claims.email.clone(),
            name: claims.name.clone(),
            signed_in_at: now,
            device: self.device.clone(),
        };
        // The linked accounts stay empty until the leader reads them.
        let access = quickme::Access {
            access_token,
            expires_at: now + expires_in,
            subject: claims.sub,
            username: claims.username,
            email: claims.email,
            name: claims.name,
            identities: Vec::new(),
            updated_at: now,
            error: String::new(),
        };
        let (session_json, access_json) = (
            serde_json::to_string(&session)?,
            serde_json::to_string(&access)?,
        );
        let c = &self.client;
        retrying(|| c.set_setting(quickme::SESSION_SETTING, &session_json, now)).await?;
        retrying(|| c.set_setting(quickme::ACCESS_SETTING, &access_json, now)).await?;
        ok(quickme::status_json(Some(&session), Some(&access)))
    }

    /// `DELETE /v1/quickme`: forgets the session and removes the mail
    /// accounts that signed in with it.
    async fn quickme_sign_out(&self) -> Result<Reply, ApiError> {
        let c = &self.client;
        retrying(|| c.delete_setting(quickme::SESSION_SETTING)).await?;
        retrying(|| c.delete_setting(quickme::ACCESS_SETTING)).await?;
        let raw = c.get_setting(MAIL_SETTINGS).await?;
        let accounts = quickme::mail_accounts(raw.as_deref());
        let kept: Vec<Value> = accounts
            .iter()
            .filter(|a| !quickme::is_quickme_account(a))
            .cloned()
            .collect();
        if kept.len() != accounts.len() {
            let value = Value::Array(kept).to_string();
            retrying(|| c.set_setting(MAIL_SETTINGS, &value, now_unix())).await?;
        }
        ok(quickme::status_json(None, None))
    }

    /// `GET /v1/quickme/access-token`: the leader's current QuickMe access
    /// token, for the Account API; 404 signed out, 409 expired.
    async fn quickme_access_token(&self) -> Result<Reply, ApiError> {
        let (session, access) = self.quickme_settings().await?;
        match quickme::token_state(session.as_ref(), access.as_ref(), now_unix()) {
            quickme::TokenState::Valid(a) => {
                ok(json!({"accessToken": a.access_token, "expiresAt": a.expires_at}))
            }
            quickme::TokenState::SignedOut => Err(ApiError {
                message: "Prism isn't signed in to QuickMe.".into(),
                ..ApiError::not_found()
            }),
            // The session is gone: like signed out, the app signs in again.
            quickme::TokenState::Refused(why) => Err(ApiError {
                message: why.to_string(),
                ..ApiError::not_found()
            }),
            quickme::TokenState::Expired => Err(ApiError {
                status: 409,
                code: "expired",
                message: "The QuickMe access token has expired; the leading worker refreshes it."
                    .into(),
            }),
        }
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

    // --- Placement ------------------------------------------------------------

    async fn placement_value(&self) -> Result<Value, ApiError> {
        let view = self
            .client
            .placement_view(self.cluster_machine.clone(), now_unix())
            .await?;
        Ok(serde_json::to_value(view)?)
    }

    async fn placement(&self) -> Result<Reply, ApiError> {
        ok(self.placement_value().await?)
    }
}

/// One mail account of `PUT /v1/settings/mail`, checked.
fn check_mail_account(account: &Value) -> Result<(), ApiError> {
    if !account.is_object() {
        return Err(ApiError::invalid("Each mail account must be an object."));
    }
    if str_field(account, "id").is_empty() {
        return Err(ApiError::invalid("Each mail account needs an id."));
    }
    if str_field(account, "email").is_empty() {
        return Err(ApiError::invalid(
            "Each mail account needs an email address.",
        ));
    }
    // Older clients omitted the default IMAP/SMTP protocol when saving.
    let protocol = match account.get("protocol") {
        None => "imap_smtp",
        Some(value) => value.as_str().unwrap_or_default(),
    };
    if protocol != "imap_smtp" && protocol != "jmap" {
        return Err(ApiError::invalid(format!(
            "Unsupported mail protocol \"{protocol}\" (use imap_smtp or jmap)."
        )));
    }
    match account.get("auth") {
        None | Some(Value::Null) => {}
        Some(Value::String(a)) if a == quickme::AUTH_PASSWORD => {}
        Some(Value::String(a)) if a == quickme::AUTH_QUICKME => {
            if protocol != "imap_smtp" {
                return Err(ApiError::invalid(
                    "A mail account that signs in with QuickMe uses IMAP and SMTP.",
                ));
            }
            let target = str_field(account, "quickmeTarget");
            if target != quickme::TARGET_GMAIL && target != quickme::TARGET_MICROSOFT {
                return Err(ApiError::invalid(format!(
                    "Unsupported QuickMe account \"{target}\" (use gmail or microsoft)."
                )));
            }
        }
        Some(other) => {
            return Err(ApiError::invalid(format!(
                "Unsupported mail sign-in {other} (use password or quickme)."
            )));
        }
    }
    Ok(())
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

/// When a publication that is no longer live ended: when it was marked
/// ended, or, until the leader marks it, when its lease or deadline passed.
fn publication_ended_at(p: &rocky_prism::PublicationRow) -> i64 {
    if p.ended_at > 0 {
        p.ended_at
    } else if p.deadline > 0 {
        p.deadline.min(p.expires_at)
    } else {
        p.expires_at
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
                return Some(decode(env));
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
        let subscriptions: Vec<_> = self
            .client
            .list_subscriptions(false)
            .await?
            .iter()
            .map(|s| SubscriptionView::new(s, states.get(&s.id), now))
            .collect();
        let events = self
            .client
            .subscription_events(now - rocky_prism::EVENT_KEEP_SECS, SUBSCRIPTION_EVENT_LIMIT)
            .await?;
        ok(json!({"subscriptions": subscriptions, "events": events}))
    }

    async fn subscription_view(&self, id: &str) -> Result<Reply, ApiError> {
        let sub = self
            .client
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(ApiError::not_found)?;
        let states = self.client.subscription_states().await?;
        ok(json!({"subscription": SubscriptionView::new(&sub, states.get(id), now_unix())}))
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
        let c = &self.client;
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
    fn paths_split_into_decoded_segments_and_query() {
        let (s, q) = split("/v1/agents/a%2Fb/activity?state=recent&x=a+b");
        assert_eq!(s, ["v1", "agents", "a/b", "activity"]);
        assert_eq!(query(&q, "state"), Some("recent"));
        assert_eq!(query(&q, "x"), Some("a b"));
        assert_eq!(decode("100%"), "100%");
    }

    #[test]
    fn a_follow_ups_pictures_are_checked() {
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
            }]
        );
        assert_eq!(
            message_attachments(&json!({"attachments": [one("p", "", "image/png", 1)]})).unwrap()
                [0]
            .name,
            "image"
        );
        for bad in [
            json!({"attachments": "x"}),
            json!({"attachments": [one("", "x.jpg", "image/jpeg", 1)]}),
            json!({"attachments": [one("a b", "x.jpg", "image/jpeg", 1)]}),
            json!({"attachments": [one("p", "x.pdf", "application/pdf", 1)]}),
            json!({"attachments": [one("p", "x.jpg", "image/jpeg", 0)]}),
            json!({"attachments": [one("p", "x.jpg", "image/jpeg", MAX_ATTACHMENT_BYTES + 1)]}),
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
    fn mail_accounts_sign_in_with_a_password_or_quickme() {
        let base = json!({"id": "1", "email": "me@gmail.com", "protocol": "imap_smtp"});
        let with = |extra: Value| {
            let mut a = base.clone();
            a.as_object_mut()
                .unwrap()
                .extend(extra.as_object().unwrap().clone());
            check_mail_account(&a)
        };
        assert!(with(json!({})).is_ok());
        assert!(with(json!({"auth": "password", "password": "p"})).is_ok());
        assert!(with(json!({"auth": "quickme", "quickmeTarget": "gmail"})).is_ok());
        assert!(with(json!({"auth": "quickme", "quickmeTarget": "microsoft"})).is_ok());
        assert!(
            check_mail_account(
                &json!({"id": "w4y", "email": "me@example.com", "imapHost": "imap.world4you.com"})
            )
            .is_ok()
        );
        for bad in [
            json!({"auth": "quickme"}),
            json!({"auth": "quickme", "quickmeTarget": "github"}),
            json!({"auth": "quickme", "quickmeTarget": "gmail", "protocol": "jmap"}),
            json!({"auth": "oauth"}),
            json!({"auth": 3}),
            json!({"protocol": null}),
            json!({"protocol": 3}),
            json!({"protocol": "pop3"}),
        ] {
            let err = with(bad.clone()).unwrap_err();
            assert_eq!(err.status, 400, "{bad}");
        }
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
