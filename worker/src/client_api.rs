//! Server-side implementation of the Prism client API (`POST /v1/device/api`).
//!
//! Devices and standalone clients send `(method, path, body)` requests to the
//! owner host over HTTP. Direct T3 calls (`start`, `messages`, `stop`, T3
//! question answers) go straight to the host's `/v1/threads/*` endpoints from
//! `prism-client`; all shared state reads and writes (alerts, subscriptions,
//! presence, calls, spaces, machines, settings, live watches/inbox, metrics)
//! execute directly against the owner host's local SQLite store here.

use crate::http::AppState;
use prism_state::{
    ACTION_FIX, AgentRow, AlertActionRequest, AlertFilter, AlertView, PrismError, QuestionRow,
    RequestOutcome, SpaceRow, SubscriptionRow, SubscriptionView, check_subscription,
    percent_decode, retry_unavailable, sha256_hex, space_threads::SpaceThreadView,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::collections::BTreeSet;
use std::time::Duration;

fn default_wait_seconds() -> u32 {
    20
}

/// Request payload for `POST /v1/device/api`.
#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceApiRequest {
    pub method: String,
    pub path: String,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub cluster_machine: String,
    #[serde(default = "default_wait_seconds")]
    pub wait_seconds: u32,
}

/// Response payload from `POST /v1/device/api`.
#[derive(Clone, Debug, PartialEq, Eq, Deserialize, Serialize)]
pub struct DeviceApiResponse {
    pub status: i32,
    pub body: String,
}

/// Agents and alerts that ended within this long count as recent.
const RECENT_SECS: i64 = 7 * 24 * 60 * 60;
const AGENT_LIMIT: usize = 200;
const CLUSTER_TARGET: &str = "cluster";
const MAX_REQUEST_ID_BYTES: usize = 200;
const POLL: Duration = Duration::from_millis(200);
const REQUEST_TABLES: [&str; 1] = ["alert_actions"];
const MODEL_SETTING: &str = "model";
const CLUSTER_MACHINE_SETTING: &str = "cluster_machine";
const SUBSCRIPTION_EVENT_LIMIT: usize = 100;

struct Reply {
    status: i32,
    body: Value,
}

fn ok(body: Value) -> Result<Reply, ApiError> {
    Ok(Reply { status: 200, body })
}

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

    fn from_outcome(error: &str) -> Self {
        let lower = error.to_lowercase();
        if lower.contains("not found") || lower.contains("is gone") {
            Self {
                message: error.into(),
                ..Self::not_found()
            }
        } else if lower.contains("try again") || lower.contains("does not answer") {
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
            PrismError::Unavailable(m) => Self {
                status: 503,
                code: "busy",
                message: format!("Storage is busy; try again. ({m})"),
            },
            PrismError::Storage(m) | PrismError::SchemaMismatch(m) => {
                Self::unavailable(format!("Local state failed: {m}"))
            }
        }
    }
}

impl From<serde_json::Error> for ApiError {
    fn from(_: serde_json::Error) -> Self {
        Self::invalid("The request body is not valid JSON.")
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum CallerKind {
    Device,
    Machine,
}

/// Dispatches `request` against `state`'s local SQLite store for verified `caller`.
pub(crate) async fn call(
    state: &AppState,
    caller: &str,
    kind: CallerKind,
    request: DeviceApiRequest,
) -> DeviceApiResponse {
    let cluster_machine = if !request.cluster_machine.trim().is_empty() {
        request.cluster_machine.trim().to_string()
    } else if !state.cfg.cluster_machine.trim().is_empty() {
        state.cfg.cluster_machine.trim().to_string()
    } else {
        state
            .client
            .get_setting(CLUSTER_MACHINE_SETTING)
            .await
            .ok()
            .flatten()
            .unwrap_or_default()
    };
    let api = Api {
        state,
        caller: caller.to_string(),
        kind,
        cluster_machine,
        wait: Duration::from_secs(u64::from(request.wait_seconds.min(30))),
    };
    match api.route(&request).await {
        Ok(r) => DeviceApiResponse {
            status: r.status,
            body: r.body.to_string(),
        },
        Err(e) => DeviceApiResponse {
            status: e.status,
            body: json!({"error": e.message, "code": e.code}).to_string(),
        },
    }
}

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

fn parse(json: &str) -> Value {
    serde_json::from_str(json).unwrap_or(Value::Null)
}

fn icon(json: &str) -> Value {
    let v = parse(json);
    if v.get("kind").and_then(Value::as_str).is_some() {
        v
    } else {
        Value::Null
    }
}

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

fn reasoning_key(model: &Value) -> String {
    format!(
        "reasoning:{}/{}",
        model["instanceId"].as_str().unwrap_or_default(),
        model["model"].as_str().unwrap_or_default()
    )
}

fn space_overview_json(space: &SpaceRow, threads: &[SpaceThreadView]) -> Value {
    let threads: Vec<Value> = threads
        .iter()
        .filter(|t| t.space_id == space.id)
        .take(10)
        .map(|t| {
            json!({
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
    json!({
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

struct Api<'a> {
    state: &'a AppState,
    caller: String,
    kind: CallerKind,
    cluster_machine: String,
    wait: Duration,
}

impl Api<'_> {
    fn now(&self) -> i64 {
        (self.state.now_fn)()
    }

    async fn route(&self, request: &DeviceApiRequest) -> Result<Reply, ApiError> {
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
                ok(json!({"ok": self.state.client.ping().await.is_ok()}))
            }
            ("GET", ["v1", "alerts"]) => self.alerts(query(&q, "state").unwrap_or("open")).await,
            ("GET", ["v1", "alerts", id]) => {
                let row = self.alert_row(id).await?;
                ok(self.alert_json(row).await?)
            }
            ("POST", ["v1", "alerts", id, "fix"]) => self.fix_alert(id, &body).await,
            ("GET", ["v1", "agents"]) => self.agents(query(&q, "state").unwrap_or("active")).await,
            ("GET", ["v1", "agents", id]) => ok(self.agent_view(&self.agent(id).await?)),
            ("GET", ["v1", "agents", id, "activity"]) => self.activity(id).await,
            ("GET", ["v1", "agent-options"]) => {
                self.agent_options(query(&q, "target").unwrap_or("")).await
            }
            ("GET", ["v1", "projects"]) => self.projects().await,
            ("GET", ["v1", "projects", id, "favicon"]) => self.project_favicon(id).await,
            ("GET", ["v1", "threads"]) => self.threads().await,
            ("GET", ["v1", "threads", "recent"]) => self.recent_threads().await,
            ("GET", ["v1", "questions"]) => self.questions().await,
            ("POST", ["v1", "questions", id, "answer"]) => self.answer_question(id, &body).await,
            ("GET", ["v1", "spaces"]) => self.spaces().await,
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
                let c = &self.state.client;
                let dismissed = retry_unavailable(|| c.dismiss_subscription_events(&ids)).await?;
                ok(json!({"dismissed": dismissed}))
            }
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
                let (c, id, now) = (&self.state.client, id.to_string(), self.now());
                if !retry_unavailable(|| c.delete_subscription(&id, now)).await? {
                    return Err(ApiError::not_found());
                }
                ok(json!({"ok": true}))
            }
            ("GET", ["v1", "machines"]) => self.machines().await,
            ("GET", ["v1", "machines", "metrics"]) => self.host_metrics().await,
            ("GET", ["v1", "settings", "model"]) => self.model_settings().await,
            ("PUT", ["v1", "settings", "model"]) => self.set_model(&body).await,
            ("PUT", ["v1", "settings", "reasoning"]) => self.set_reasoning(&body).await,
            ("POST", ["v1", "calls", "dial"]) => {
                let number = str_field(&body, "number").trim().to_string();
                if number.is_empty() {
                    return Err(ApiError::invalid("Provide a phone number to dial."));
                }
                let request_id = self.request_id(&body, &format!("dial:{number}"))?;
                let (c, now) = (&self.state.client, self.now());
                retry_unavailable(|| c.request_call(&request_id, &number, &self.caller, now))
                    .await?;
                ok(json!({"ok": true, "request_id": request_id}))
            }
            ("GET", ["v1", "calls", "pending"]) => {
                let since = self.now().saturating_sub(120);
                let rows = self.state.client.pending_call_requests(since).await?;
                ok(json!({"requests": rows}))
            }
            ("POST", ["v1", "calls", request_id, "done"]) => {
                let err = body
                    .get("error")
                    .and_then(Value::as_str)
                    .map(str::to_string);
                let (c, id, now) = (&self.state.client, request_id.to_string(), self.now());
                retry_unavailable(|| c.finish_call_request(&id, now, err.as_deref())).await?;
                ok(json!({"ok": true}))
            }
            ("PUT", ["v1", "presence"]) => {
                let Some(present) = body.get("present").and_then(Value::as_bool) else {
                    return Err(ApiError::invalid("Say whether the owner is present."));
                };
                self.need_caller()?;
                let reason = str_field(&body, "reason");
                let now = self.now();
                let last_input = body
                    .get("last_input_at")
                    .and_then(Value::as_i64)
                    .unwrap_or(0)
                    .min(now);
                let c = &self.state.client;
                retry_unavailable(|| {
                    c.report_presence(&self.caller, present, &reason, last_input, now)
                })
                .await?;
                ok(json!({"ok": true}))
            }

            ("GET", ["v1", "live", "inbox"]) => {
                self.need_caller()?;
                let limit = query(&q, "limit")
                    .and_then(|l| l.parse().ok())
                    .unwrap_or(20);
                let page = self
                    .state
                    .client
                    .live_inbox(&self.caller, query(&q, "cursor").unwrap_or(""), limit)
                    .await?;
                ok(crate::live_watch::inbox_json(&page))
            }
            ("POST", ["v1", "live", "inbox", "ack"]) => {
                self.need_caller()?;
                let acks = crate::live_watch::parse_acks(&body).map_err(ApiError::invalid)?;
                let (c, now) = (&self.state.client, self.now());
                let n = retry_unavailable(|| c.ack_live_inbox(&self.caller, &acks, now)).await?;
                ok(json!({"acked": n}))
            }
            ("GET", ["v1", "live", "watches"]) => {
                self.need_caller()?;
                let closed = query(&q, "closed") == Some("true");
                let watches = self
                    .state
                    .client
                    .list_live_watches(&self.caller, closed, self.now())
                    .await?;
                ok(json!({
                    "watches": watches
                        .iter()
                        .map(crate::live_watch::watch_json)
                        .collect::<Vec<_>>()
                }))
            }
            ("DELETE", ["v1", "live", "watches", id]) => {
                self.need_caller()?;
                let (c, id, now) = (&self.state.client, id.to_string(), self.now());
                let was_open =
                    retry_unavailable(|| c.cancel_live_watch(&id, &self.caller, now)).await?;
                ok(json!({"cancelled": was_open}))
            }
            _ => Err(ApiError::not_found()),
        }
    }

    fn need_device(&self) -> Result<(), ApiError> {
        if self.kind != CallerKind::Device {
            return Err(ApiError {
                status: 403,
                code: "forbidden",
                message: "Automation decisions require a configured device.".into(),
            });
        }
        self.need_caller()
    }

    fn need_caller(&self) -> Result<(), ApiError> {
        if self.caller.is_empty() {
            return Err(ApiError::invalid("This device has no name."));
        }
        Ok(())
    }

    fn request_id(&self, body: &Value, fallback: &str) -> Result<String, ApiError> {
        let id = str_field(body, "requestId");
        if id.len() > MAX_REQUEST_ID_BYTES {
            return Err(ApiError::invalid("requestId is too long."));
        }
        Ok(if id.is_empty() {
            sha256_hex(&format!("{}:{fallback}", self.caller))
        } else {
            id
        })
    }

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
        let mut changes = if wait.is_zero() {
            None
        } else {
            self.state
                .client
                .observe(Some(
                    REQUEST_TABLES.iter().map(|t| (*t).to_string()).collect(),
                ))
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

    // --- Alerts --------------------------------------------------------------

    async fn alerts(&self, state: &str) -> Result<Reply, ApiError> {
        let filter = match state {
            "open" => AlertFilter::Open,
            "recent" => AlertFilter::Recent {
                since: self.now() - RECENT_SECS,
            },
            "all" => AlertFilter::All,
            _ => return Err(ApiError::invalid("state must be open, recent or all.")),
        };
        let agents = self.state.client.list_agents().await?;
        let mut out = Vec::new();
        for alert in self.state.client.list_alerts(filter).await? {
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
        self.state
            .client
            .list_alerts(AlertFilter::All)
            .await?
            .into_iter()
            .find(|a| a.id == number && number > 0)
            .ok_or_else(ApiError::not_found)
    }

    async fn alert_json(&self, alert: AlertView) -> Result<Value, ApiError> {
        let agents = self.state.client.list_agents().await?;
        Ok(self.alert_value(alert, &agents))
    }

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
        let c = &self.state.client;
        let now = self.now();
        let req = AlertActionRequest {
            request_id: request_id.clone(),
            alert: alert.key.clone(),
            kind: ACTION_FIX.into(),
            instruction,
            requested_by: self.caller.clone(),
        };
        retry_unavailable(|| c.request_alert_action(req.clone(), now)).await?;
        let done = self
            .finished_within(self.wait, || async {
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
                body: json!({"agent": self.pending_agent(alert.id), "pending": true}),
            },
        })
    }

    // --- Agents --------------------------------------------------------------

    async fn agent(&self, id: &str) -> Result<AgentRow, ApiError> {
        self.state
            .client
            .get_agent(id)
            .await?
            .ok_or_else(ApiError::not_found)
    }

    fn agent_view(&self, a: &AgentRow) -> Value {
        crate::agents::agent_view(a, &self.cluster_machine)
    }

    async fn started_agent(&self, o: &RequestOutcome, alert_id: i64) -> Result<Value, ApiError> {
        if let Some(agent) = self.state.client.get_agent(&o.thread_id).await? {
            return Ok(self.agent_view(&agent));
        }
        Ok(json!({
            "id": o.thread_id,
            "alertId": alert_id,
            "state": "running",
            "runStatus": "running",
            "requestedBy": self.caller,
            "createdAt": self.now(),
            "t3": {
                "threadId": o.thread_id,
                "link": o.link,
                "environmentId": link_environment(&o.link).unwrap_or_default(),
            },
        }))
    }

    fn pending_agent(&self, alert_id: i64) -> Value {
        json!({
            "id": "",
            "title": "Waiting for Prism",
            "alertId": alert_id,
            "state": "running",
            "runStatus": "pending",
            "requestedBy": self.caller,
            "createdAt": self.now(),
        })
    }

    async fn agents(&self, state: &str) -> Result<Reply, ApiError> {
        let since = match state {
            "active" | "recent" => self.now() - RECENT_SECS,
            "all" => 0,
            _ => return Err(ApiError::invalid("state must be active, recent or all.")),
        };
        let mut views: Vec<Value> = self
            .state
            .client
            .list_agents()
            .await?
            .iter()
            .map(|a| self.agent_view(a))
            .collect();
        views.sort_by_key(|v| std::cmp::Reverse(v["createdAt"].as_i64()));
        let mut out = Vec::new();
        for v in views {
            let at = |key: &str| v[key].as_i64().unwrap_or_default();
            if at("updatedAt").max(at("createdAt")) < since {
                continue;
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

    async fn activity(&self, id: &str) -> Result<Reply, ApiError> {
        let agent = self.agent(id).await?;
        let id = agent.thread_id.as_str();
        let activity = self.state.client.get_agent_activity(id).await?;
        let (status, items) = match activity {
            Some(a) => (a.status, parse(&a.items_json)),
            None => (String::new(), json!([])),
        };
        let items = if items.is_array() { items } else { json!([]) };
        let mut out = json!({"agent": self.agent_view(&agent), "status": status, "items": items});
        if let Some(surface) = self
            .state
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

    async fn agent_options(&self, target: &str) -> Result<Reply, ApiError> {
        let target = target.trim().trim_start_matches('@').to_lowercase();
        let picked = target == "auto";
        let machine = if target.is_empty() || target == CLUSTER_TARGET || picked {
            self.cluster_machine.clone()
        } else {
            target
        };
        let default_model = self.default_model().await?.unwrap_or_else(|| json!({}));
        let mut projects: Vec<Value> = self
            .state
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
            "picked": if picked { Value::String(machine) } else { Value::Null },
        }))
    }

    async fn projects(&self) -> Result<Reply, ApiError> {
        let projects: Vec<Value> = self
            .state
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

    async fn project_favicon(&self, id: &str) -> Result<Reply, ApiError> {
        let Some(icon) = self.state.client.project_icon(id).await? else {
            return Err(ApiError::not_found());
        };
        ok(json!({
            "projectId": icon.project_id,
            "revision": icon.revision,
            "mime": icon.mime,
            "data": icon.data,
        }))
    }

    // --- Threads & Spaces ----------------------------------------------------

    async fn threads(&self) -> Result<Reply, ApiError> {
        let rows = self.state.client.list_running_threads(self.now()).await?;
        let icons = self.state.client.list_project_icons().await?;
        let favicons: std::collections::BTreeMap<String, String> = icons
            .into_iter()
            .filter(|i| !i.data.is_empty())
            .map(|i| (i.project_id, i.revision))
            .collect();
        let mut out = Vec::with_capacity(rows.len());
        for r in rows {
            let agent = matches!(self.state.client.get_agent(&r.thread_id).await, Ok(Some(_)));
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

    async fn recent_threads(&self) -> Result<Reply, ApiError> {
        let since = self.now() - RECENT_SECS;
        let mut rows = self.state.client.list_thread_finishes(&[]).await?;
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

    async fn spaces(&self) -> Result<Reply, ApiError> {
        let spaces = self.state.client.list_spaces().await?;
        let threads = self.state.client.space_thread_views(self.now()).await?;
        let views: Vec<Value> = spaces
            .iter()
            .map(|s| space_overview_json(s, &threads))
            .collect();
        ok(Value::Array(views))
    }

    // --- Questions -----------------------------------------------------------

    async fn question_view(&self, q: &QuestionRow) -> Result<Value, ApiError> {
        let agent = self
            .state
            .client
            .get_agent(&q.thread_id)
            .await
            .ok()
            .flatten();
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
        let mut open = self.state.client.list_open_questions().await?;
        open.sort_by_key(|q| (q.created_at, q.question_id.clone()));
        let mut out = Vec::with_capacity(open.len());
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
        if let Some(answer) = prism_state::relaunch_answer(id, &answers.to_string()) {
            if self.state.client.get_open_question(id).await?.is_none() {
                return Err(ApiError::not_found());
            }
            let yes = answer.map_err(ApiError::invalid)?;
            self.state
                .client
                .answer_relaunch(id, yes, self.now())
                .await?;
            return ok(json!({"ok": true}));
        }
        Err(ApiError::invalid(
            "Answer T3 thread questions directly via /v1/threads/{id}/questions/{question}/answer.",
        ))
    }

    // --- Machines & Metrics --------------------------------------------------

    async fn machines(&self) -> Result<Reply, ApiError> {
        let open = self.state.client.list_alerts(AlertFilter::Open).await?;
        let mut out = Vec::new();
        for m in self.state.client.list_machines().await? {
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
        let Some(source) = self.state.metrics.as_ref() else {
            return Err(ApiError::unavailable("Host metrics are not configured."));
        };
        match source.current().await {
            Ok(view) => {
                let mut view = (*view).clone();
                let now = self.now();
                let live: BTreeSet<String> = self
                    .state
                    .client
                    .hosts()
                    .await
                    .unwrap_or_default()
                    .into_iter()
                    .filter(|h| {
                        self.state.client.host_state(&h.machine, now)
                            == prism_state::HostState::Live
                    })
                    .map(|h| h.machine)
                    .collect();
                crate::metrics::with_liveness(&mut view, &live);
                ok(serde_json::to_value(view)?)
            }
            Err(err) => {
                eprintln!("prism-worker: reading host metrics from ClickHouse failed: {err}");
                Err(ApiError::unavailable(
                    "Host metrics are temporarily unavailable.",
                ))
            }
        }
    }

    // --- Model & Settings ----------------------------------------------------

    async fn default_model(&self) -> Result<Option<Value>, ApiError> {
        Ok(self
            .state
            .client
            .get_setting(MODEL_SETTING)
            .await?
            .map(|s| parse(&s))
            .filter(Value::is_object))
    }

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
        let (c, now) = (&self.state.client, self.now());
        retry_unavailable(|| c.set_setting(MODEL_SETTING, &value, now)).await?;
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
        let (c, now) = (&self.state.client, self.now());
        retry_unavailable(|| c.set_setting(&key, &level, now)).await?;
        self.model_settings().await
    }

    // --- Subscriptions -------------------------------------------------------

    async fn subscriptions(&self) -> Result<Reply, ApiError> {
        let now = self.now();
        let states = self.state.client.subscription_states().await?;
        let options = self.state.client.subscription_options().await?;
        let subscriptions: Vec<_> = self
            .state
            .client
            .list_subscriptions(false)
            .await?
            .iter()
            .map(|s| {
                SubscriptionView::new(s, states.get(&s.id), now).with_options(s, options.get(&s.id))
            })
            .collect();
        let actions: Vec<Value> = self
            .state
            .client
            .list_subscription_actions(now - prism_state::EVENT_KEEP_SECS)
            .await?
            .iter()
            .filter(|a| subscriptions.iter().any(|s| s.id == a.subscription_id))
            .map(prism_state::SubscriptionActionRow::json)
            .collect();
        let events = self
            .state
            .client
            .subscription_events(now - prism_state::EVENT_KEEP_SECS, SUBSCRIPTION_EVENT_LIMIT)
            .await?;
        ok(json!({"subscriptions": subscriptions, "events": events, "actions": actions}))
    }

    async fn subscription_view(&self, id: &str) -> Result<Reply, ApiError> {
        let sub = self
            .state
            .client
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(ApiError::not_found)?;
        let states = self.state.client.subscription_states().await?;
        let options = self.state.client.subscription_options().await?;
        let view = SubscriptionView::new(&sub, states.get(id), self.now());
        ok(json!({"subscription": view.with_options(&sub, options.get(id))}))
    }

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
        let (c, now) = (&self.state.client, self.now());
        let decision = retry_unavailable(|| {
            c.decide_subscription_actions(&approve, &dismiss, &self.caller, now)
        })
        .await?;
        ok(json!({"decision": decision}))
    }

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
        let (c, now) = (&self.state.client, self.now());
        retry_unavailable(|| c.allow_subscription_access(id, &allowed, &digest, now)).await?;
        self.subscription_view(id).await
    }

    async fn save_subscription(&self, body: &Value) -> Result<Reply, ApiError> {
        let now = self.now();
        let mut id = str_field(body, "id").trim().to_string();
        let existing = if id.is_empty() {
            None
        } else {
            Some(
                self.state
                    .client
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
                .map_or(self.caller.clone(), |s| s.created_by.clone()),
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
            .map(|v| serde_json::from_value::<Vec<prism_state::Access>>(v.clone()))
            .transpose()
            .map_err(|e| ApiError::invalid(format!("access: {e}")))?;
        let c = &self.state.client;
        retry_unavailable(|| c.put_subscription_options(&id, config.clone(), access.clone(), now))
            .await?;
        retry_unavailable(|| c.put_subscription(&row)).await?;
        self.subscription_view(&id).await
    }

    async fn change_subscription(
        &self,
        id: &str,
        change: impl Fn(&mut SubscriptionRow, i64),
    ) -> Result<Reply, ApiError> {
        let mut row = self
            .state
            .client
            .get_subscription(id)
            .await?
            .filter(|s| !s.deleted)
            .ok_or_else(ApiError::not_found)?;
        let now = self.now();
        change(&mut row, now);
        row.updated_at = now;
        let c = &self.state.client;
        retry_unavailable(|| c.put_subscription(&row)).await?;
        self.subscription_view(id).await
    }

    async fn test_subscription(&self, body: &Value) -> Result<Reply, ApiError> {
        let script = str_field(body, "script");
        if script.trim().is_empty() {
            return Err(ApiError::invalid("Give the script to test."));
        }
        if script.len() > prism_state::MAX_SCRIPT_BYTES {
            return Err(ApiError::invalid("The script is too long."));
        }
        let state = match body.get("state") {
            None | Some(Value::Null) => "{}".to_string(),
            Some(v @ Value::Object(_)) => v.to_string(),
            Some(_) => return Err(ApiError::invalid("state must be a JSON object.")),
        };
        let request_id =
            self.request_id(body, &format!("subscription-test:{}", sha256_hex(&script)))?;
        let (c, now) = (&self.state.client, self.now());
        retry_unavailable(|| {
            c.request_subscription_test(&request_id, &script, &state, &self.caller, now)
        })
        .await?;
        let deadline = tokio::time::Instant::now() + self.wait;
        loop {
            if let Some(t) = self.state.client.get_subscription_test(&request_id).await?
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
                    body: json!({
                        "pending": true,
                        "requestId": request_id,
                        "test": {"done": false},
                    }),
                });
            }
            tokio::time::sleep(POLL).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use prism_state::{NewSpace, PrismClient};
    use std::sync::Arc;

    async fn call(state: &AppState, caller: &str, request: DeviceApiRequest) -> DeviceApiResponse {
        super::call(state, caller, CallerKind::Device, request).await
    }

    async fn test_state() -> (tempfile::TempDir, AppState) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let mut state = AppState::new(client, None);
        state.now_fn = Arc::new(|| 1_798_000_000);
        (dir, state)
    }

    fn req(method: &str, path: &str, body: Option<Value>) -> DeviceApiRequest {
        DeviceApiRequest {
            method: method.into(),
            path: path.into(),
            body: body.map(|v| v.to_string()),
            cluster_machine: "demo-server".into(),
            wait_seconds: 0,
        }
    }

    #[tokio::test]
    async fn health_presence_calls_spaces_and_subscriptions_work_over_local_sqlite() {
        let (_dir, state) = test_state().await;

        let health = call(&state, "demo-pixel", req("GET", "/v1/health", None)).await;
        assert_eq!(health.status, 200);
        assert_eq!(parse(&health.body)["ok"], true);

        let mesh = call(&state, "demo-pixel", req("GET", "/v1/mesh/health", None)).await;
        assert_eq!(mesh.status, 200);
        assert_eq!(parse(&mesh.body)["ok"], true);

        // Presence
        let pres = call(
            &state,
            "demo-mb",
            req(
                "PUT",
                "/v1/presence",
                Some(json!({"present": true, "reason": "typing"})),
            ),
        )
        .await;
        assert_eq!(pres.status, 200);
        let rows = state.client.list_presence().await.unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].device, "demo-mb");

        // Calls
        let dial = call(
            &state,
            "demo-mb",
            req("POST", "/v1/calls/dial", Some(json!({"number": "+431234"}))),
        )
        .await;
        assert_eq!(dial.status, 200);
        let req_id = parse(&dial.body)["request_id"]
            .as_str()
            .unwrap()
            .to_string();
        let pushes = state.client.pending_pushes().await.unwrap();
        assert_eq!(pushes.len(), 1);
        let wake = &pushes[0];
        assert_eq!(wake.kind, "call.requested");
        assert!(!wake.message().contains("+431234"));
        assert!(!wake.message().contains(&req_id));
        state
            .client
            .settle_push(&wake.key, wake.time)
            .await
            .unwrap();
        state
            .client
            .request_call(&req_id, "+431234", "demo-mb", wake.time + 1)
            .await
            .unwrap();
        assert!(state.client.pending_pushes().await.unwrap().is_empty());
        let newer = state
            .client
            .pending_call_requests(wake.time + 1)
            .await
            .unwrap();
        assert!(newer.is_empty());
        let pending = call(&state, "demo-pixel", req("GET", "/v1/calls/pending", None)).await;
        assert_eq!(pending.status, 200);
        assert_eq!(
            parse(&pending.body)["requests"].as_array().unwrap().len(),
            1
        );
        let done = call(
            &state,
            "demo-pixel",
            req("POST", &format!("/v1/calls/{req_id}/done"), Some(json!({}))),
        )
        .await;
        assert_eq!(done.status, 200);

        // Spaces
        state
            .client
            .create_space(
                NewSpace {
                    id: "sp-demo".into(),
                    name: "demo".into(),
                    repo_url: String::new(),
                    branch: "main".into(),
                    host: "demo-server".into(),
                    work_path: "/work/demo".into(),
                    flake_ref: String::new(),
                },
                1_798_000_000,
            )
            .await
            .unwrap();
        let spaces = call(&state, "demo-pixel", req("GET", "/v1/spaces", None)).await;
        assert_eq!(spaces.status, 200);
        let list = parse(&spaces.body);
        assert_eq!(list.as_array().unwrap().len(), 1);
        assert_eq!(list[0]["id"], "sp-demo");

        // Subscriptions
        let saved = call(
            &state,
            "demo-pixel",
            req(
                "POST",
                "/v1/subscriptions",
                Some(json!({
                    "title": "Ping",
                    "timezone": "Europe/Vienna",
                    "schedule": "*/15 * * * *",
                    "script": "log('ok');",
                })),
            ),
        )
        .await;
        assert_eq!(saved.status, 200, "{}", saved.body);
        let sub_id = parse(&saved.body)["subscription"]["id"]
            .as_str()
            .unwrap()
            .to_string();
        let listed = call(&state, "demo-pixel", req("GET", "/v1/subscriptions", None)).await;
        assert_eq!(listed.status, 200);
        assert_eq!(
            parse(&listed.body)["subscriptions"]
                .as_array()
                .unwrap()
                .len(),
            1
        );
        let deleted = call(
            &state,
            "demo-pixel",
            req("DELETE", &format!("/v1/subscriptions/{sub_id}"), None),
        )
        .await;
        assert_eq!(deleted.status, 200);
    }

    #[test]
    fn outcome_errors_map_to_http_statuses() {
        assert_eq!(ApiError::from_outcome("Agent not found.").status, 404);
        assert_eq!(
            ApiError::from_outcome("T3 could not stop this agent. Try again later.").status,
            503
        );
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
