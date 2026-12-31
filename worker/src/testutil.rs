//! Local fakes for tests: health probes, ntfy and T3's MCP endpoint.

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

/// Serves `app` on a loopback port and returns its base URL.
pub async fn serve(app: Router) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind");
    let addr = listener.local_addr().expect("addr");
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    format!("http://{addr}")
}

/// A `prism host`'s `/health` (`crate::host::health_router`), switchable
/// down (503) and up again.
#[derive(Clone)]
pub struct FakeHealth {
    pub up: Arc<std::sync::atomic::AtomicBool>,
    /// The URL to register as the host's `health`.
    pub url: String,
    scans: Arc<Mutex<Vec<String>>>,
    runs: Arc<Mutex<Vec<String>>>,
    load: Arc<Mutex<Option<rocky_prism::HostLoad>>>,
    election: Arc<Mutex<Option<crate::mesh::Health>>>,
}

impl FakeHealth {
    pub async fn start(machine: &str) -> Self {
        let up = Arc::new(std::sync::atomic::AtomicBool::new(true));
        let scans: Arc<Mutex<Vec<String>>> = Arc::default();
        let runs: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(
            ["launches", "fixes", "questions"]
                .map(String::from)
                .to_vec(),
        ));
        let flag = Arc::clone(&up);
        let said = Arc::clone(&scans);
        let can = Arc::clone(&runs);
        let load: Arc<Mutex<Option<rocky_prism::HostLoad>>> = Arc::default();
        let reports = Arc::clone(&load);
        let machine = machine.to_string();
        let election: Arc<Mutex<Option<crate::mesh::Health>>> = Arc::default();
        let state = Arc::clone(&election);
        let app = Router::new().route(
            "/health",
            get(move || {
                let leading = state
                    .lock()
                    .expect("election")
                    .as_ref()
                    .is_some_and(|h| h.answer(machine.clone()).leading);
                let answer = crate::host::HealthAnswer {
                    machine: machine.clone(),
                    scans: said.lock().expect("scans").clone(),
                    runs: can.lock().expect("runs").clone(),
                    leading,
                    load: reports.lock().expect("load").clone(),
                };
                let up = flag.load(std::sync::atomic::Ordering::SeqCst);
                async move {
                    if up {
                        Json(answer).into_response()
                    } else {
                        StatusCode::SERVICE_UNAVAILABLE.into_response()
                    }
                }
            }),
        );
        Self {
            url: format!("{}/health", serve(app).await),
            up,
            scans,
            runs,
            load,
            election,
        }
    }

    /// The live load it answers ([`crate::host::HealthAnswer::load`]): None
    /// is a binary from before slice 3, or no sample yet.
    pub fn set_load(&self, load: Option<rocky_prism::HostLoad>) {
        *self.load.lock().expect("load") = load;
    }

    pub fn publish(&self, election: &crate::leader::Leader) {
        *self.election.lock().expect("election") = Some(election.health.clone());
    }

    pub fn set(&self, up: bool) {
        self.up.store(up, std::sync::atomic::Ordering::SeqCst);
    }

    /// What it says it scans itself ([`crate::host::HealthAnswer::scans`]):
    /// empty is a binary from before P10 step 6.
    pub fn set_scans(&self, scans: &[&str]) {
        *self.scans.lock().expect("scans") = scans.iter().map(|s| s.to_string()).collect();
    }

    /// What it says it can run ([`crate::host::HealthAnswer::runs`]): all of
    /// it by default; empty is a binary from before P10 step 6.
    pub fn set_runs(&self, runs: &[&str]) {
        *self.runs.lock().expect("runs") = runs.iter().map(|s| s.to_string()).collect();
    }
}

/// A Lease API with optimistic concurrency on `metadata.resourceVersion`.
#[derive(Clone, Default)]
pub struct FakeLeases {
    pub lease: Arc<Mutex<Option<Value>>>,
    pub version: Arc<Mutex<u64>>,
    /// While true every request fails with 500.
    pub broken: Arc<Mutex<bool>>,
}

impl FakeLeases {
    pub fn holder(&self) -> Option<String> {
        self.lease
            .lock()
            .expect("lease")
            .as_ref()
            .and_then(|l| l.pointer("/spec/holderIdentity"))
            .and_then(Value::as_str)
            .map(str::to_string)
    }

    /// Someone else takes the lease behind the holder's back.
    pub fn steal(&self, identity: &str) {
        let mut lease = self.lease.lock().expect("lease");
        let l = lease.as_mut().expect("a lease");
        l["spec"]["holderIdentity"] = identity.into();
        l["spec"]["renewTime"] = chrono::Utc::now()
            .to_rfc3339_opts(chrono::SecondsFormat::Micros, true)
            .into();
        l["spec"]["leaseDurationSeconds"] = 3600.into();
        let mut v = self.version.lock().expect("version");
        *v += 1;
        l["metadata"]["resourceVersion"] = v.to_string().into();
    }

    pub fn router(&self) -> Router {
        Router::new()
            .route(
                "/apis/coordination.k8s.io/v1/namespaces/{ns}/leases",
                post(create_lease),
            )
            .route(
                "/apis/coordination.k8s.io/v1/namespaces/{ns}/leases/{name}",
                get(read_lease).put(update_lease),
            )
            .with_state(self.clone())
    }

    fn check(&self, headers: &HeaderMap) -> Option<Response> {
        if *self.broken.lock().expect("broken") {
            return Some(StatusCode::INTERNAL_SERVER_ERROR.into_response());
        }
        if headers.get("authorization").and_then(|v| v.to_str().ok()) != Some("Bearer sa-token") {
            return Some(StatusCode::UNAUTHORIZED.into_response());
        }
        None
    }
}

async fn create_lease(
    State(f): State<FakeLeases>,
    headers: HeaderMap,
    Json(mut body): Json<Value>,
) -> Response {
    if let Some(r) = f.check(&headers) {
        return r;
    }
    let mut lease = f.lease.lock().expect("lease");
    if lease.is_some() {
        return StatusCode::CONFLICT.into_response();
    }
    let mut v = f.version.lock().expect("version");
    *v += 1;
    body["metadata"]["resourceVersion"] = v.to_string().into();
    *lease = Some(body.clone());
    (StatusCode::CREATED, Json(body)).into_response()
}

async fn read_lease(
    State(f): State<FakeLeases>,
    headers: HeaderMap,
    Path(_): Path<(String, String)>,
) -> Response {
    if let Some(r) = f.check(&headers) {
        return r;
    }
    match f.lease.lock().expect("lease").clone() {
        Some(l) => Json(l).into_response(),
        None => StatusCode::NOT_FOUND.into_response(),
    }
}

async fn update_lease(
    State(f): State<FakeLeases>,
    headers: HeaderMap,
    Path(_): Path<(String, String)>,
    Json(mut body): Json<Value>,
) -> Response {
    if let Some(r) = f.check(&headers) {
        return r;
    }
    let mut lease = f.lease.lock().expect("lease");
    let mut v = f.version.lock().expect("version");
    if body
        .pointer("/metadata/resourceVersion")
        .and_then(Value::as_str)
        != Some(&v.to_string())
    {
        return StatusCode::CONFLICT.into_response();
    }
    *v += 1;
    body["metadata"]["resourceVersion"] = v.to_string().into();
    *lease = Some(body.clone());
    Json(body).into_response()
}

/// ntfy: records every published JSON body with its Authorization header.
#[derive(Clone, Default)]
pub struct FakeNtfy {
    pub posts: Arc<Mutex<Vec<(String, Value)>>>,
}

impl FakeNtfy {
    pub fn router(&self) -> Router {
        Router::new()
            .route(
                "/",
                post(|State(f): State<FakeNtfy>, headers: HeaderMap, Json(body): Json<Value>| async move {
                    let auth = headers
                        .get("authorization")
                        .and_then(|v| v.to_str().ok())
                        .unwrap_or("")
                        .to_string();
                    f.posts.lock().expect("posts").push((auth, body));
                    Json(json!({"id": "x"}))
                }),
            )
            .with_state(self.clone())
    }
}

/// Pending user-input requests per thread: (request ID, payload).
pub type PendingByThread = BTreeMap<String, Vec<(String, Value)>>;

/// An uploaded attachment: (attachment ID, content type, bytes).
pub type Upload = (String, String, Vec<u8>);

/// T3's MCP endpoint: sessions, capabilities, projects, links and launches
/// deduplicated by `clientRequestId` within one MCP session, as T3 does: a
/// launch on another session (another runner, a restarted one) starts
/// another thread. Launched threads are listed (when a list names no
/// statuses) and their messages read, so a runner can find an earlier
/// launch by its request marker.
#[derive(Clone, Default)]
pub struct FakeT3 {
    /// Every `t3_thread_launch` call, as sent, duplicates included.
    pub launches: Arc<Mutex<Vec<Value>>>,
    /// What `t3_thread_place` answers (None: a T3 without the tool).
    pub place: Arc<Mutex<Option<Value>>>,
    /// `t3_thread_place` calls, as sent.
    pub places: Arc<Mutex<Vec<Value>>>,
    /// Thread per `<session>\0<clientRequestId>`.
    pub threads: Arc<Mutex<BTreeMap<String, String>>>,
    /// Sessions handed out so far (`s1`, `s2`, ...).
    pub sessions: Arc<std::sync::atomic::AtomicUsize>,
    /// Launched threads: (thread, title, first message).
    pub launched: Arc<Mutex<Vec<(String, String, String)>>>,
    pub pending: Arc<Mutex<PendingByThread>>,
    /// `t3_pending_request` respond calls, as sent.
    pub responds: Arc<Mutex<Vec<Value>>>,
    /// Makes respond fail with this tool error text.
    pub respond_error: Arc<Mutex<Option<String>>>,
    /// Threads whose pending list fails.
    pub broken_threads: Arc<Mutex<Vec<String>>>,
    /// Makes every tool call hang, as an unreachable T3 does.
    pub stalled: Arc<std::sync::atomic::AtomicBool>,
    /// `t3_thread_interrupt` calls, as sent.
    pub interrupts: Arc<Mutex<Vec<Value>>>,
    /// `t3_thread_organize` and `t3_thread_update` calls: (tool, arguments).
    pub organized: Arc<Mutex<Vec<(String, Value)>>>,
    /// More threads `t3_thread_list` lists, as T3 lists them (`status`
    /// filtered by the call's `statuses`), newest change first.
    pub listed: Arc<Mutex<Vec<Value>>>,
    pub thread_lists: Arc<std::sync::atomic::AtomicUsize>,
    /// What `t3_thread_read` answers per thread.
    pub reads: Arc<Mutex<BTreeMap<String, Value>>>,
    /// The whole text of items by `<thread>\0<itemId>`, which a read by
    /// `itemId` pages through (`textOffset`, `maxCharsPerItem`), as T3 does.
    pub item_texts: Arc<Mutex<BTreeMap<String, String>>>,
    /// Reads by `itemId` so far.
    pub item_reads: Arc<std::sync::atomic::AtomicUsize>,
    /// Launches start their thread and then answer 502, as a launch whose
    /// reply never reached its runner (a timeout, a crash).
    pub lose_launch_reply: Arc<std::sync::atomic::AtomicBool>,
    /// Launches start their thread and then answer this HTTP status (0:
    /// off), as a proxy that timed out on a launch T3 ran (408).
    pub launch_reply_status: Arc<std::sync::atomic::AtomicU16>,
    /// Threads launched while set are never listed, as an archived one.
    pub hide_new_threads: Arc<std::sync::atomic::AtomicBool>,
    pub hidden: Arc<Mutex<Vec<String>>>,
    /// `t3_thread_list` answers 503, as a T3 that doesn't answer.
    pub list_down: Arc<std::sync::atomic::AtomicBool>,
    /// Tools that fail with T3's coded failure (`code`, message) instead,
    /// as T3 answers them (`OrchestratorMcpFailure`).
    pub failing_tools: Arc<Mutex<BTreeMap<String, (String, String)>>>,
    /// `t3_thread_send` and `t3_thread_send_attachments` calls: (tool, arguments).
    pub sends: Arc<Mutex<Vec<(String, Value)>>>,
    pub uploads: Arc<Mutex<Vec<Upload>>>,
    /// `t3_attachment_prepare_upload`'s `upload` arguments, in order.
    pub prepared: Arc<Mutex<Vec<Value>>>,
    /// Uploads answer this HTTP status (0: 204, as T3 answers).
    pub upload_status: Arc<std::sync::atomic::AtomicU16>,
    /// The T3s this one links, by environment ID.
    pub links: Arc<Mutex<BTreeMap<String, FakeLink>>>,
    /// What `t3_thread_search` answers per query (none: no matches).
    pub searches: Arc<Mutex<BTreeMap<String, Vec<Value>>>>,
    /// SEP-3415 milestones (`events/poll`), as T3's hub keeps them.
    pub milestones: Arc<Mutex<FakeMilestones>>,
    /// `events/poll` calls so far.
    pub polls: Arc<std::sync::atomic::AtomicUsize>,
}

/// A link's label and status, and the T3 that answers calls with its
/// `environmentId`.
pub type FakeLink = (String, String, FakeT3);

/// T3's in-memory milestone hub: a bounded buffer, cursors `<epoch>.<seq>`
/// that a restart (a new epoch) invalidates.
#[derive(Default)]
pub struct FakeMilestones {
    pub epoch: String,
    pub seq: u64,
    /// (seq, milestone), oldest first.
    pub kept: Vec<(u64, Value)>,
    /// How many it keeps (0: 1,000, as T3).
    pub max: usize,
    /// Answers `events/poll` with "method not found", as an older T3.
    pub unsupported: bool,
}

impl FakeMilestones {
    /// Publishes `event` (`{id, type, threadId, ...}`).
    pub fn publish(&mut self, event: Value) {
        if self.epoch.is_empty() {
            self.epoch = "e1".into();
        }
        self.seq += 1;
        self.kept.push((self.seq, event));
        let max = if self.max == 0 { 1000 } else { self.max };
        while self.kept.len() > max {
            self.kept.remove(0);
        }
    }

    /// T3 restarted: nothing kept, a new epoch.
    pub fn restart(&mut self) {
        self.epoch = format!(
            "{}x",
            if self.epoch.is_empty() {
                "e1"
            } else {
                &self.epoch
            }
        );
        self.seq = 0;
        self.kept.clear();
    }

    fn poll(&mut self, params: &Value) -> Value {
        if self.epoch.is_empty() {
            self.epoch = "e1".into();
        }
        let name = params["name"].as_str().unwrap_or("");
        let threads: Option<Vec<&str>> = params["arguments"]["threadIds"]
            .as_array()
            .map(|a| a.iter().filter_map(Value::as_str).collect());
        let limit = params["maxEvents"].as_u64().unwrap_or(100).max(1) as usize;
        let at = |seq: u64| format!("{}.{seq}", self.epoch);
        let Some(cursor) = params["cursor"].as_str() else {
            return json!({"events": [], "cursor": at(self.seq), "truncated": false, "hasMore": false});
        };
        let from = cursor
            .split_once('.')
            .filter(|(e, _)| *e == self.epoch)
            .and_then(|(_, n)| n.parse::<u64>().ok())
            .filter(|n| *n <= self.seq);
        let oldest = self.kept.first().map_or(self.seq + 1, |(s, _)| *s);
        let truncated = from.is_none_or(|f| f + 1 < oldest);
        let matching: Vec<&(u64, Value)> = self
            .kept
            .iter()
            .filter(|(s, _)| from.is_none_or(|f| *s > f))
            .filter(|(_, e)| e["type"] == name)
            .filter(|(_, e)| {
                threads
                    .as_ref()
                    .is_none_or(|t| t.contains(&e["threadId"].as_str().unwrap_or("")))
            })
            .collect();
        let page: Vec<&&(u64, Value)> = matching.iter().take(limit).collect();
        let more = page.len() < matching.len();
        json!({
            "events": page.iter().map(|(s, e)| json!({"eventId": format!("evt_{s}"), "cursor": at(*s), "data": e})).collect::<Vec<_>>(),
            "cursor": if more { at(page.last().map_or(self.seq, |(s, _)| *s)) } else { at(self.seq) },
            "truncated": truncated,
            "hasMore": more,
        })
    }
}

impl FakeT3 {
    pub fn router(&self) -> Router {
        Router::new()
            .route("/mcp", post(mcp))
            .route(
                "/api/attachments/upload/{token}",
                post(upload).layer(axum::extract::DefaultBodyLimit::disable()),
            )
            .with_state(self.clone())
    }

    pub fn distinct_threads(&self) -> usize {
        self.threads.lock().expect("threads").len()
    }

    /// How many `t3_thread_launch` calls it took, duplicates included.
    pub fn launch_calls(&self) -> usize {
        self.launches.lock().expect("launches").len()
    }
}

/// T3's signed upload URL: the token is the attachment ID here.
async fn upload(
    State(f): State<FakeT3>,
    axum::extract::Path(token): axum::extract::Path<String>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let status = f.upload_status.load(std::sync::atomic::Ordering::SeqCst);
    if status != 0 {
        return StatusCode::from_u16(status)
            .expect("status")
            .into_response();
    }
    let mime = headers
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    f.uploads
        .lock()
        .expect("uploads")
        .push((token, mime, body.to_vec()));
    StatusCode::NO_CONTENT.into_response()
}

async fn mcp(State(f): State<FakeT3>, headers: HeaderMap, Json(req): Json<Value>) -> Response {
    if headers.get("authorization").and_then(|v| v.to_str().ok()) != Some("Bearer t3-token") {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let method = req["method"].as_str().unwrap_or("");
    // Stateless MCP 2026-07-28: no session, as T3 serves events.
    if method == "events/poll" {
        f.polls.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let mut hub = f.milestones.lock().expect("milestones");
        if hub.unsupported {
            return Json(json!({"jsonrpc": "2.0", "id": 1, "error": {"code": -32601, "message": "Method not found"}})).into_response();
        }
        if headers.get("mcp-method").and_then(|v| v.to_str().ok()) != Some("events/poll")
            || headers
                .get("mcp-protocol-version")
                .and_then(|v| v.to_str().ok())
                != Some("2026-07-28")
        {
            return StatusCode::BAD_REQUEST.into_response();
        }
        let result = hub.poll(&req["params"]);
        return Json(json!({"jsonrpc": "2.0", "id": 1, "result": result})).into_response();
    }
    if method == "initialize" {
        let n = f.sessions.fetch_add(1, std::sync::atomic::Ordering::SeqCst) + 1;
        return (
            [("Mcp-Session-Id", format!("s{n}"))],
            Json(json!({"jsonrpc": "2.0", "id": 1, "result": {}})),
        )
            .into_response();
    }
    if method == "notifications/initialized" {
        return StatusCode::ACCEPTED.into_response();
    }
    let session = headers
        .get("mcp-session-id")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.strip_prefix('s'))
        .and_then(|n| n.parse::<usize>().ok())
        .filter(|n| (1..=f.sessions.load(std::sync::atomic::Ordering::SeqCst)).contains(n));
    let Some(session) = session else {
        return StatusCode::NOT_FOUND.into_response();
    };
    if f.stalled.load(std::sync::atomic::Ordering::SeqCst) {
        tokio::time::sleep(std::time::Duration::from_secs(3600)).await;
    }
    let args = &req["params"]["arguments"];
    let tool = req["params"]["name"].as_str().unwrap_or("");
    // An environment no link names is answered here, as if it were linked.
    let linked = args["environmentId"]
        .as_str()
        .and_then(|env| f.links.lock().expect("links").get(env).cloned())
        .map(|(_, _, t3)| t3);
    let f = linked.unwrap_or(f);
    if f.stalled.load(std::sync::atomic::Ordering::SeqCst) {
        tokio::time::sleep(std::time::Duration::from_secs(3600)).await;
    }
    if let Some((code, message)) = f.failing_tools.lock().expect("failing").get(tool).cloned() {
        return tool_failure(&code, &message);
    }
    let result = match tool {
        "orchestrator_capabilities" => json!({"providers": []}),
        "t3_project_list" => json!({"projects": [{
            "id": "project-platform", "title": "selfhosted-platform",
            "workspaceRoot": "/srv/selfhosted-platform",
            "repositoryIdentity": {"canonicalKey": "gitea.example.org/x/selfhosted-platform",
                "locator": {"source": "git-remote", "remoteName": "origin"}}
        }]}),
        "t3_environment_links" => {
            let links = f.links.lock().expect("links");
            json!({"links": links.iter().map(|(env, (label, status, _))| {
                json!({"environmentId": env, "label": label, "status": status})
            }).collect::<Vec<_>>()})
        }
        "t3_thread_search" => {
            let searches = f.searches.lock().expect("searches");
            let query = args["query"].as_str().unwrap_or("");
            json!({"matches": searches.get(query).cloned().unwrap_or_default()})
        }
        // The open threads, two to a page, as T3 cuts a page that grows too large.
        "t3_thread_list" if args["settled"] == false && args["snoozed"] == false => {
            let listed = f.listed.lock().expect("listed");
            let open: Vec<&Value> = listed
                .iter()
                .filter(|t| t["settled"] != true && t["snoozed"] != true)
                .collect();
            let from = args["cursor"].as_u64().unwrap_or(0) as usize;
            let next = (from + 2 < open.len()).then_some(from + 2);
            let page: Vec<&&Value> = open.iter().skip(from).take(2).collect();
            json!({"threads": page, "nextCursor": next, "total": open.len()})
        }
        // The threads put away in one way.
        "t3_thread_list"
            if ["settled", "snoozed", "archived"]
                .iter()
                .any(|k| args[k] == true) =>
        {
            let listed = f.listed.lock().expect("listed");
            let page: Vec<&Value> = listed
                .iter()
                .filter(|t| {
                    ["settled", "snoozed", "archived"]
                        .iter()
                        .all(|k| args[k] != true || t[k] == true)
                })
                .collect();
            json!({"threads": page, "nextCursor": null})
        }
        "t3_thread_list" => {
            f.thread_lists
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            if f.list_down.load(std::sync::atomic::Ordering::SeqCst) {
                return StatusCode::SERVICE_UNAVAILABLE.into_response();
            }
            let hidden = f.hidden.lock().expect("hidden").clone();
            let statuses: Vec<&str> = args["statuses"]
                .as_array()
                .map(|a| a.iter().filter_map(Value::as_str).collect())
                .unwrap_or_default();
            let mut threads: Vec<Value> = if statuses.contains(&"running") {
                f.pending
                    .lock()
                    .expect("pending")
                    .keys()
                    .map(|t| json!({"threadId": t, "title": format!("Thread {t}"), "link": format!("t3-thread://v2/threads/env/{t}")}))
                    .collect()
            } else {
                Vec::new()
            };
            threads.extend(
                f.listed
                    .lock()
                    .expect("listed")
                    .iter()
                    .filter(|t| statuses.contains(&t["status"].as_str().unwrap_or("")))
                    .cloned(),
            );
            if statuses.is_empty() {
                let title = args["titleContains"].as_str().unwrap_or("");
                threads.extend(
                    f.launched
                        .lock()
                        .expect("launched")
                        .iter()
                        .rev()
                        .filter(|(id, t, _)| t.contains(title) && !hidden.contains(id))
                        .map(|(id, t, _)| {
                            json!({
                                "threadId": id, "title": t, "status": "running",
                                "link": format!("t3-thread://v2/env/{id}")
                            })
                        }),
                );
            }
            let from = args["cursor"].as_u64().unwrap_or(0) as usize;
            let limit = args["limit"].as_u64().unwrap_or(100) as usize;
            let next = (from + limit < threads.len()).then_some(from + limit);
            let page: Vec<Value> = threads.into_iter().skip(from).take(limit).collect();
            json!({"threads": page, "nextCursor": next})
        }
        "t3_thread_read" if args["itemId"].is_string() => {
            let key = format!(
                "{}\0{}",
                args["threadId"].as_str().unwrap_or(""),
                args["itemId"].as_str().unwrap_or("")
            );
            f.item_reads
                .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let Some(text) = f.item_texts.lock().expect("item texts").get(&key).cloned() else {
                return tool_failure("thread_not_found", "Item not found.");
            };
            let chars: Vec<char> = text.chars().collect();
            let offset = (args["textOffset"].as_u64().unwrap_or(0) as usize).min(chars.len());
            let max = args["maxCharsPerItem"].as_u64().unwrap_or(500) as usize;
            let end = (offset + max).min(chars.len());
            let truncated = end < chars.len();
            json!({
                "thread": {"status": "completed"},
                "items": [{
                    "itemId": args["itemId"],
                    "type": "dynamic_tool",
                    "status": "completed",
                    "text": chars[offset..end].iter().collect::<String>(),
                    "textTruncated": truncated,
                    "nextTextOffset": if truncated { json!(end) } else { Value::Null },
                }]
            })
        }
        "t3_thread_read" => {
            let thread = args["threadId"].as_str().unwrap_or("");
            let launched = f
                .launched
                .lock()
                .expect("launched")
                .iter()
                .find(|(id, _, _)| id == thread)
                .cloned();
            match (f.reads.lock().expect("reads").get(thread), launched) {
                (Some(read), _) => read.clone(),
                (None, Some((_, title, message))) if args["view"] == "messages" => json!({
                    "thread": {"status": "running", "title": title},
                    "items": [{"type": "user_message", "text": message}]
                }),
                _ => return tool_failure("thread_not_found", "Thread not found."),
            }
        }
        "t3_pending_request" => {
            let thread = args["threadId"].as_str().unwrap_or("").to_string();
            let pending = f
                .pending
                .lock()
                .expect("pending")
                .get(&thread)
                .cloned()
                .unwrap_or_default();
            match args["action"].as_str().unwrap_or("") {
                "list" if f.broken_threads.lock().expect("broken").contains(&thread) => {
                    return tool_error("thread unavailable");
                }
                "list" => {
                    json!({"requestIds": pending.iter().map(|(id, _)| id.clone()).collect::<Vec<_>>()})
                }
                "read" => {
                    let id = args["requestId"].as_str().unwrap_or("");
                    match pending.iter().find(|(p, _)| p == id) {
                        Some((_, payload)) => payload.clone(),
                        None => return tool_error("The user-input request was not found."),
                    }
                }
                "respond" => {
                    if let Some(err) = f.respond_error.lock().expect("respond error").clone() {
                        return tool_error(&err);
                    }
                    f.responds.lock().expect("responds").push(args.clone());
                    let id = args["requestId"].as_str().unwrap_or("").to_string();
                    if let Some(list) = f.pending.lock().expect("pending").get_mut(&thread) {
                        list.retain(|(p, _)| *p != id);
                    }
                    json!({"sequence": 1})
                }
                _ => return tool_error("unknown action"),
            }
        }
        "t3_thread_send" | "t3_thread_send_attachments" => {
            let mut sends = f.sends.lock().expect("sends");
            sends.push((tool.to_string(), args.clone()));
            // As T3 answers: the run it went into and how.
            let delivery = match args["mode"].as_str().unwrap_or("auto") {
                "queue" => "queued",
                "steer" | "auto" => "steered",
                "restart" => "restarted",
                _ => "started",
            };
            json!({"ok": true, "threadId": args["threadId"], "messageId": format!("msg-{}", sends.len()),
                   "runId": format!("run-send-{}", sends.len()), "status": "running", "delivery": delivery})
        }
        "t3_attachment_prepare_upload" => {
            let n = {
                let mut prepared = f.prepared.lock().expect("prepared");
                prepared.push(args["upload"].clone());
                prepared.len()
            };
            let id = format!("pending-{n}");
            json!({
                "attachmentId": id,
                "relativeUrl": format!("/api/attachments/upload/{id}"),
                "uploadUrl": format!("http://127.0.0.1:1/api/attachments/upload/{id}"),
            })
        }
        "t3_thread_interrupt" => {
            f.interrupts.lock().expect("interrupts").push(args.clone());
            json!({"interrupted": true})
        }
        "t3_thread_organize" | "t3_thread_update" => {
            let mut organized = f.organized.lock().expect("organized");
            organized.push((tool.to_string(), args.clone()));
            json!({"sequence": organized.len()})
        }
        "t3_thread_place" => {
            f.places.lock().expect("places").push(args.clone());
            match f.place.lock().expect("place").clone() {
                Some(place) => place,
                None => return tool_error("unknown tool t3_thread_place"),
            }
        }
        "t3_thread_launch" => {
            let project = args["projectId"].as_str().is_some_and(|id| !id.is_empty());
            let scratch = args["scratch"].as_bool().unwrap_or(false);
            if project == scratch {
                return tool_error("Outside a thread, pass either projectId or scratch.");
            }
            f.launches.lock().expect("launches").push(args.clone());
            let key = format!(
                "s{session}\x00{}",
                args["clientRequestId"].as_str().unwrap_or("")
            );
            let mut threads = f.threads.lock().expect("threads");
            let n = threads.len() + 1;
            let thread = match threads.get(&key) {
                Some(thread) => thread.clone(),
                None => {
                    let thread = format!("thread-{n}");
                    threads.insert(key, thread.clone());
                    f.launched.lock().expect("launched").push((
                        thread.clone(),
                        args["title"].as_str().unwrap_or("").to_string(),
                        args["message"].as_str().unwrap_or("").to_string(),
                    ));
                    if f.hide_new_threads.load(std::sync::atomic::Ordering::SeqCst) {
                        f.hidden.lock().expect("hidden").push(thread.clone());
                    }
                    thread
                }
            };
            if f.lose_launch_reply
                .load(std::sync::atomic::Ordering::SeqCst)
            {
                return StatusCode::BAD_GATEWAY.into_response();
            }
            let status = f
                .launch_reply_status
                .load(std::sync::atomic::Ordering::SeqCst);
            if status != 0 {
                return StatusCode::from_u16(status)
                    .expect("status")
                    .into_response();
            }
            json!({"threadId": thread, "link": format!("t3-thread://v2/env/{thread}")})
        }
        other => return tool_error(&format!("unknown tool {other}")),
    };
    // Answer as SSE, as Streamable HTTP may, with a progress event first.
    let reply = json!({"jsonrpc": "2.0", "id": 1, "result": {"structuredContent": result}});
    (
        [("content-type", "text/event-stream")],
        format!("event: message\ndata: {{\"jsonrpc\":\"2.0\",\"method\":\"progress\"}}\n\ndata: {reply}\n\n"),
    )
        .into_response()
}

/// A tool error as T3 answers one: its `OrchestratorMcpFailure` as text.
fn tool_failure(code: &str, message: &str) -> Response {
    let text = json!({"_tag": "OrchestratorMcpFailure", "code": code, "message": message});
    tool_error(&text.to_string())
}

fn tool_error(text: &str) -> Response {
    Json(json!({"jsonrpc": "2.0", "id": 1, "result":
        {"isError": true, "content": [{"type": "text", "text": text}]}}))
    .into_response()
}

/// A fix that `machine`'s host holds, of an alert of its own.
pub async fn held_fix(client: &rocky_prism::PrismClient, id: &str, machine: &str, now: i64) {
    unheld_fix(client, id, machine, now).await;
    let table = rocky_prism::RequestTable::AlertActions;
    let held = client.handoff_unclaimed(table, id, machine).await;
    held.expect("hand off");
}

/// A fix of an alert of its own about `machine`.
pub async fn unheld_fix(client: &rocky_prism::PrismClient, id: &str, machine: &str, now: i64) {
    let firing = json!({"status": "firing", "alerts": [{
        "labels": {"alertname": id, "severity": "critical", "machine": machine},
        "annotations": {"summary": "It fired"},
        "startsAt": "2026-11-21T10:00:00Z",
        "endsAt": "0001-01-01T00:00:00Z",
    }]});
    let firing = firing.to_string();
    let fired = client.record_alert_webhook(firing.as_bytes(), now).await;
    fired.expect("fire");
    let open = client.list_alerts(rocky_prism::AlertFilter::Open).await;
    let open = open.expect("alerts");
    let alert = open.iter().find(|a| a.name == id).expect("the alert");
    let request = rocky_prism::AlertActionRequest {
        request_id: id.into(),
        alert: alert.key.clone(),
        kind: rocky_prism::ACTION_FIX.into(),
        instruction: String::new(),
        requested_by: "demo-pixel".into(),
    };
    client
        .request_alert_action(request, now)
        .await
        .expect("fix");
}
