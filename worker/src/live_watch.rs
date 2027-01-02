//! Live's watches on T3 threads and the reports they bring back
//! (docs/live-watches.md, prism-state/src/live.rs).
//!
//! - **Watches.** The phone's Live session asks a thread to report on
//!   something (`POST /v1/live/watches`, a configured device). Prism writes
//!   the watch first (`pending`, keyed by the phone's stable watch ID), then
//!   sends the thread a short instruction of its own wording with
//!   `t3_thread_send` and the watch's own `clientRequestId`, so a retry is
//!   the same send. T3's answer says what it did (started, queued, steered);
//!   a refusal or a thread T3 doesn't have ends the watch `undeliverable`. A
//!   send whose outcome is unknown stays pending and the leader sends it
//!   again ([`sweep`]).
//! - **Reports.** The thread calls the `report` MCP tool (or `POST
//!   /v1/threads/{id}/reports`) with the dev host's machine token. Only the
//!   host that runs the thread may report for it ([`check_owned_thread`]),
//!   and only on a watch of that thread that is open and not expired; the
//!   store bounds and coalesces them ([`PrismClient::record_live_report`]).
//! - **Milestones.** Each `prism host` (and the leader for the T3s no host
//!   scans) polls its T3's SEP-3415 events (`events/poll`) for
//!   `thread.run_settled`, `thread.needs_input` and `thread.input_resolved`,
//!   filtered to watched threads, so unrelated threads never reach Prism
//!   ([`MilestoneFeed`]). T3 keeps 1,000 milestones in memory: a cursor it
//!   no longer has, a restart of either side, or no milestones at all (an
//!   older T3, a linked environment) make Prism read the watched threads'
//!   current state instead ([`reconcile`]) and mark what it finds as
//!   reconstructed.
//!
//! - **Following only.** A watch with mode `observe` sends the thread nothing:
//!   Prism tells when its turn ends or it asks the owner something. What a
//!   chat waits for without a condition of its own (`wait_for`) uses it.
//! - **Waking the phone.** The leader pushes news that ends a watch or needs
//!   the owner ([`push_news`], `live.update`), since a sleeping phone's
//!   replica is closed.
//!
//! Nothing here speaks to the owner: rows land in `live_inbox`, which
//! replicates to the phone, and the phone decides what, if anything, to say.

use crate::admin::error;
use crate::agent_status::{OwnedThreadError, check_owned_thread, valid_thread_id};
use crate::authorize::{DeviceIdentity, MachineIdentity};
use crate::http::AppState;
use crate::t3::{T3Error, T3Hub, THREAD_NOT_FOUND};
use crate::thread_reach::{self, ThreadRoute};
use axum::{
    Extension, Json,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use prism_state::{
    INBOX_UNDELIVERABLE, LIVE_WATCH_DEFAULT_SECS, LiveReport, LiveWatchRow, MODE_OBSERVE,
    Notification, PrismClient, PrismError, ReportOutcome, WATCH_PENDING, WATCH_UNDELIVERABLE,
    clean_text, valid_live_id,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};
use std::time::Duration;

/// How often milestones are polled while a watch is open.
pub const MILESTONE_EVERY: Duration = Duration::from_secs(5);
/// How often watched threads without milestones are read instead.
const RECONCILE_EVERY_SECS: i64 = 30;
/// A T3 that can't serve milestones is asked again after this long.
const UNAVAILABLE_RETRY_SECS: i64 = 10 * 60;
/// Dispatch attempts of a watch before it is undeliverable.
pub const DISPATCH_ATTEMPTS: i64 = 5;
/// The milestones Live cares about.
pub const MILESTONES: [&str; 3] = [
    "thread.run_settled",
    "thread.needs_input",
    "thread.input_resolved",
];
/// News this old is pushed no more: the phone's own look finds it.
const NEWS_SECS: i64 = 10 * 60;
/// Milestones one poll reads at most, and pages one tick follows.
const POLL_MAX: u32 = 200;
const POLL_PAGES: usize = 5;

/// The instruction a watched thread gets: Prism's words, the owner's
/// condition quoted, and how to report.
pub fn instruction(w: &LiveWatchRow) -> String {
    let expires = chrono::DateTime::from_timestamp(w.expires_at, 0)
        .map(|t| t.format("%Y-%m-%d %H:%M UTC").to_string())
        .unwrap_or_default();
    format!(
        "Prism Live watch {id}. The owner asked to hear from this thread when: \"{condition}\"\n\n\
         When that happens, or if it fails or you are blocked, call the `prism` MCP tool `report` with \
         watchId \"{id}\", threadId \"{thread}\", kind `done`, `failed`, `blocked` or `progress`, a summary of \
         one or two plain sentences, and an idempotencyKey that is new for each report. Send `done` or \
         `failed` once, when it is settled; `progress` only now and then. A turn that ends without a report \
         tells the owner nothing passed. Keep working on your task as before; this only asks you to report. \
         The watch expires {expires}. If this message comes again, it is the same watch.",
        id = w.watch_id,
        condition = w.condition,
        thread = w.thread_id,
    )
}

/// The `clientRequestId` of a watch's send: the same for every attempt.
pub fn send_key(watch_id: &str) -> String {
    format!("prism:live-watch:{watch_id}")
}

/// What a dispatch came to.
#[derive(Debug, PartialEq, Eq)]
pub enum Dispatched {
    Accepted {
        delivery: String,
        run_id: String,
    },
    /// T3 refused it, or doesn't have the thread: it will never go.
    Refused(String),
    /// It may not have reached T3: try again.
    Unknown(String),
}

/// Sends a pending watch's instruction to its thread, and records what T3
/// said: active, undeliverable, or (unknown) another attempt.
pub async fn dispatch(
    client: &PrismClient,
    hub: &T3Hub,
    w: &LiveWatchRow,
    now: i64,
) -> Result<Dispatched, PrismError> {
    if w.state != WATCH_PENDING {
        return Ok(Dispatched::Accepted {
            delivery: w.delivery.clone(),
            run_id: w.run_id.clone(),
        });
    }
    client.note_live_dispatch_attempt(&w.watch_id, now).await?;
    let (source, environment) = hub.thread_route(&w.host, &w.client, &w.via);
    let sent = hub
        .call(
            source,
            environment,
            "t3_thread_send",
            json!({
                "threadId": w.thread_id,
                "message": instruction(w),
                "mode": w.mode,
                "clientRequestId": send_key(&w.watch_id),
            }),
        )
        .await;
    let outcome = classify(sent);
    match &outcome {
        Dispatched::Accepted { delivery, run_id } => {
            let detail = match delivery.as_str() {
                "steered" => "T3 put the request into the running turn.",
                "queued" => "T3 queued the request after the running turn.",
                "restarted" => "T3 restarted the turn with the request.",
                _ => "T3 started a turn with the request.",
            };
            client
                .mark_live_watch_dispatched(&w.watch_id, delivery, run_id, detail, now)
                .await?;
        }
        Dispatched::Refused(why) => {
            client
                .close_live_watch(
                    &w.watch_id,
                    WATCH_UNDELIVERABLE,
                    INBOX_UNDELIVERABLE,
                    why,
                    now,
                )
                .await?;
        }
        Dispatched::Unknown(why) => {
            if w.attempts + 1 >= DISPATCH_ATTEMPTS {
                client
                    .close_live_watch(
                        &w.watch_id,
                        WATCH_UNDELIVERABLE,
                        INBOX_UNDELIVERABLE,
                        &format!(
                            "T3 didn't confirm the request after {DISPATCH_ATTEMPTS} tries: {why}"
                        ),
                        now,
                    )
                    .await?;
            }
        }
    }
    Ok(outcome)
}

fn classify(sent: Result<Value, T3Error>) -> Dispatched {
    match sent {
        Ok(v) => Dispatched::Accepted {
            delivery: v
                .get("delivery")
                .and_then(Value::as_str)
                .unwrap_or("started")
                .to_string(),
            run_id: v
                .get("runId")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string(),
        },
        Err(e) if e.code() == THREAD_NOT_FOUND => {
            Dispatched::Refused("T3 doesn't have that thread any more.".into())
        }
        Err(e) if e.is_refusal() => Dispatched::Refused(format!(
            "T3 refused the request: {}",
            clean_text(&e.to_string(), 200)
        )),
        Err(e) => Dispatched::Unknown(clean_text(&e.to_string(), 200)),
    }
}

// --- HTTP: the phone's watches and inbox ----------------------------------

fn storage(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => error(StatusCode::BAD_REQUEST, m, "invalid"),
        PrismError::Conflict(m) => error(StatusCode::CONFLICT, m, "conflict"),
        PrismError::NotFound => error(StatusCode::NOT_FOUND, "Not found.", "not_found"),
        other => {
            eprintln!("prism-worker: live watch storage failed: {other}");
            error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Prism's storage is unavailable; try again.",
                "unavailable",
            )
        }
    }
}

#[allow(clippy::result_large_err)]
fn device_of(device: Option<Extension<DeviceIdentity>>) -> Result<String, Response> {
    match device {
        Some(Extension(DeviceIdentity(d))) => Ok(d),
        None => Err(error(
            StatusCode::FORBIDDEN,
            "A configured Prism device is required.",
            "forbidden",
        )),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct WatchRequest {
    watch_id: String,
    thread_id: String,
    /// What the thread should report on; `observe` has none.
    #[serde(default)]
    condition: String,
    #[serde(default)]
    announce: bool,
    #[serde(default)]
    mode: Option<String>,
    #[serde(default)]
    minutes: Option<i64>,
}

pub fn watch_json(w: &LiveWatchRow) -> Value {
    json!({
        "watchId": w.watch_id,
        "threadId": w.thread_id,
        "title": w.title,
        "host": w.host,
        "condition": w.condition,
        "announce": w.announce,
        "mode": w.mode,
        "state": w.state,
        "detail": w.detail,
        "delivery": w.delivery,
        "runId": w.run_id,
        "reports": w.report_count,
        "createdAt": w.created_at,
        "expiresAt": w.expires_at,
    })
}

/// `POST /v1/live/watches`: writes the watch, then sends it to the thread.
/// Answers what T3 accepted; `202` while that is unknown (the leader tries
/// again), `409` when it can't be delivered.
pub(crate) async fn create_watch(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Json(req): Json<WatchRequest>,
) -> Response {
    let device = match device_of(device) {
        Ok(d) => d,
        Err(r) => return r,
    };
    if !valid_live_id(&req.watch_id) || !valid_thread_id(&req.thread_id) {
        return error(
            StatusCode::BAD_REQUEST,
            "A watch ID and a thread ID are required.",
            "invalid",
        );
    }
    let now = (state.now_fn)();
    let secs = req
        .minutes
        .map_or(LIVE_WATCH_DEFAULT_SECS, |m| m.saturating_mul(60));
    let existing = match state.client.get_live_watch(&req.watch_id).await {
        Ok(w) => w,
        Err(e) => return storage(e),
    };
    let (
        ThreadRoute {
            host,
            client,
            via,
            title,
        },
        hub,
    ) = match &existing {
        Some(w) => (
            ThreadRoute {
                host: w.host.clone(),
                client: w.client.clone(),
                via: w.via.clone(),
                title: w.title.clone(),
            },
            thread_reach::Reach::of(&state).await.hub(),
        ),
        None => match thread_reach::route(&state, &req.thread_id).await {
            Ok(found) => found,
            Err(e) => return e.into_response(),
        },
    };
    let observe = req.mode.as_deref() == Some(MODE_OBSERVE);
    // The turn it follows: the one running now, else the last. One that
    // ended while the phone asked is told at the first look.
    let run_id = if observe && existing.is_none() {
        let args = json!({"threadId": req.thread_id, "view": "messages", "limit": 1, "runLimit": 1, "maxCharsPerItem": 1});
        match thread_reach::read(&state, &req.thread_id, args).await {
            Ok((_, raw)) => current_run(&raw),
            Err(e) => return e.into_response(),
        }
    } else {
        String::new()
    };
    let row = LiveWatchRow {
        watch_id: req.watch_id,
        device,
        thread_id: req.thread_id,
        title,
        host,
        client,
        via,
        condition: if observe {
            "its turn ends or it asks something".into()
        } else {
            req.condition
        },
        announce: req.announce,
        run_id,
        detail: if observe {
            "Prism follows the thread; nothing was sent to it.".into()
        } else {
            String::new()
        },
        mode: req.mode.unwrap_or_else(|| "auto".into()),
        created_at: now,
        expires_at: now + secs,
        ..Default::default()
    };
    let w = match state.client.create_live_watch(&row).await {
        Ok((w, _)) => w,
        Err(e) => return storage(e),
    };
    let outcome = match dispatch(&state.client, &hub, &w, now).await {
        Ok(o) => o,
        Err(e) => return storage(e),
    };
    let w = match state.client.get_live_watch(&w.watch_id).await {
        Ok(Some(w)) => w,
        Ok(None) => return storage(PrismError::NotFound),
        Err(e) => return storage(e),
    };
    let status = match outcome {
        Dispatched::Accepted { .. } => StatusCode::OK,
        Dispatched::Refused(_) => StatusCode::CONFLICT,
        Dispatched::Unknown(_) if w.state == WATCH_PENDING => StatusCode::ACCEPTED,
        Dispatched::Unknown(_) => StatusCode::CONFLICT,
    };
    (status, Json(json!({"watch": watch_json(&w)}))).into_response()
}

/// The run a thread is in, else its last one, from a `t3_thread_read`.
fn current_run(raw: &Value) -> String {
    raw["thread"]["activeRunId"]
        .as_str()
        .or_else(|| raw["recentRuns"][0]["runId"].as_str())
        .unwrap_or_default()
        .to_string()
}

#[derive(Deserialize, Default)]
pub(crate) struct ListQuery {
    #[serde(default)]
    closed: Option<bool>,
}

/// `GET /v1/live/watches`: the device's open watches (`?closed=true`: and
/// those that ended in the last day).
pub(crate) async fn list_watches(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Query(q): Query<ListQuery>,
) -> Response {
    let device = match device_of(device) {
        Ok(d) => d,
        Err(r) => return r,
    };
    match state
        .client
        .list_live_watches(&device, q.closed.unwrap_or(false), (state.now_fn)())
        .await
    {
        Ok(ws) => {
            Json(json!({"watches": ws.iter().map(watch_json).collect::<Vec<_>>()})).into_response()
        }
        Err(e) => storage(e),
    }
}

/// `DELETE /v1/live/watches/{id}`: the owner cancels it.
pub(crate) async fn cancel_watch(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Path(id): Path<String>,
) -> Response {
    let device = match device_of(device) {
        Ok(d) => d,
        Err(r) => return r,
    };
    match state
        .client
        .cancel_live_watch(&id, &device, (state.now_fn)())
        .await
    {
        Ok(was_open) => Json(json!({"cancelled": was_open})).into_response(),
        Err(e) => storage(e),
    }
}

#[derive(Deserialize, Default)]
pub(crate) struct InboxQuery {
    #[serde(default)]
    cursor: Option<String>,
    #[serde(default)]
    limit: Option<usize>,
}

pub fn inbox_json(page: &prism_state::LiveInboxPage) -> Value {
    json!({
        "items": page.items.iter().map(|i| json!({
            "key": i.key,
            "watchId": i.watch_id,
            "threadId": i.thread_id,
            "title": i.title,
            "kind": i.kind,
            "summary": i.summary,
            "announce": i.announce,
            "source": i.source,
            "version": i.version,
            "reconstructed": i.reconstructed,
            "createdAt": i.created_at,
            "updatedAt": i.updated_at,
        })).collect::<Vec<_>>(),
        "nextCursor": page.next_cursor,
        "unread": page.unread,
    })
}

/// `GET /v1/live/inbox?cursor=&limit=`: the device's unread rows, a page.
pub(crate) async fn get_inbox(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Query(q): Query<InboxQuery>,
) -> Response {
    let device = match device_of(device) {
        Ok(d) => d,
        Err(r) => return r,
    };
    match state
        .client
        .live_inbox(
            &device,
            q.cursor.as_deref().unwrap_or(""),
            q.limit.unwrap_or(20),
        )
        .await
    {
        Ok(page) => Json(inbox_json(&page)).into_response(),
        Err(e) => storage(e),
    }
}

/// The acks a request carries: `{acks: [{key, version}]}`.
pub fn parse_acks(body: &Value) -> Result<Vec<(String, i64)>, String> {
    let list = body
        .get("acks")
        .and_then(Value::as_array)
        .ok_or("Send {\"acks\": [{\"key\", \"version\"}]}.")?;
    list.iter()
        .map(|a| {
            let key = a
                .get("key")
                .and_then(Value::as_str)
                .ok_or("Each ack needs a key.")?;
            let version = a
                .get("version")
                .and_then(Value::as_i64)
                .ok_or("Each ack needs a version.")?;
            Ok((key.to_string(), version))
        })
        .collect()
}

/// `POST /v1/live/inbox/ack`: the device has these rows.
pub(crate) async fn ack_inbox(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Json(body): Json<Value>,
) -> Response {
    let device = match device_of(device) {
        Ok(d) => d,
        Err(r) => return r,
    };
    let acks = match parse_acks(&body) {
        Ok(a) => a,
        Err(m) => return error(StatusCode::BAD_REQUEST, m, "invalid"),
    };
    match state
        .client
        .ack_live_inbox(&device, &acks, (state.now_fn)())
        .await
    {
        Ok(n) => Json(json!({"acked": n})).into_response(),
        Err(e) => storage(e),
    }
}

// --- Reading a thread a page at a time -------------------------------------

#[derive(Deserialize, Default)]
pub(crate) struct ReadQuery {
    /// `messages` (default) or `changes`: file changes, diffs and commands.
    #[serde(default)]
    view: Option<String>,
    /// Reads older than this position (the last page's `earlierPosition`).
    #[serde(default)]
    before: Option<u64>,
    #[serde(default)]
    limit: Option<u64>,
}

/// Items a `changes` page keeps.
const CHANGE_TYPES: &[&str] = &["file_change", "diff", "command_execution"];

/// `GET /v1/threads/{id}/read?view=&before=&limit=`: a bounded page of a
/// thread on any of the owner's T3s, newest first, with the cursor to read older:
/// its messages, or its file changes and commands (`changes`), for a code
/// walk without fetching the transcript.
pub(crate) async fn read_thread_page(
    State(state): State<AppState>,
    device: Option<Extension<DeviceIdentity>>,
    Path(id): Path<String>,
    Query(q): Query<ReadQuery>,
) -> Response {
    if let Err(r) = device_of(device) {
        return r;
    }
    if !valid_thread_id(&id) {
        return error(StatusCode::BAD_REQUEST, "Invalid thread ID.", "invalid");
    }
    let id = thread_reach::current_id(&state, id).await;
    let changes = match q.view.as_deref().unwrap_or("messages") {
        "messages" => false,
        "changes" => true,
        _ => {
            return error(
                StatusCode::BAD_REQUEST,
                "view is messages or changes.",
                "invalid",
            );
        }
    };
    let limit = q.limit.unwrap_or(8).clamp(1, 20);
    let mut args = json!({
        "threadId": id,
        "view": if changes { "activity" } else { "messages" },
        "limit": if changes { 40 } else { limit },
        "maxCharsPerItem": 1200,
    });
    if let Some(before) = q.before {
        args["beforePosition"] = json!(before);
    }
    let raw = match thread_reach::read(&state, &id, args).await {
        Ok((_, raw)) => raw,
        Err(e) => return e.into_response(),
    };
    let thread = raw.get("thread").cloned().unwrap_or(Value::Null);
    let mut matching: Vec<&Value> = raw
        .get("items")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter(|i| {
            let t = i.get("type").and_then(Value::as_str).unwrap_or("");
            if changes {
                CHANGE_TYPES.contains(&t)
            } else {
                matches!(t, "user_message" | "assistant_message")
            }
        })
        .collect();
    // Newest first whatever order T3 sends, so a cut page keeps the latest.
    let position = |i: &Value| {
        i.get("position")
            .and_then(Value::as_i64)
            .unwrap_or(i64::MIN)
    };
    matching.sort_by_key(|i| std::cmp::Reverse(position(i)));
    // Cut short: read on from the oldest item shown, not past the ones left out.
    let earlier = if matching.len() > limit as usize {
        matching[limit as usize - 1]
            .get("position")
            .cloned()
            .unwrap_or(Value::Null)
    } else {
        raw.get("earlierPosition").cloned().unwrap_or(Value::Null)
    };
    matching.truncate(limit as usize);
    matching.reverse();
    let items: Vec<Value> = matching
        .into_iter()
        .map(|i| {
            json!({
                "type": i.get("type"),
                "title": i.get("title"),
                "text": i.get("text"),
                "truncated": i.get("textTruncated"),
                "position": i.get("position"),
            })
        })
        .collect();
    let s = |k: &str| thread.get(k).cloned().unwrap_or(Value::Null);
    Json(json!({
        "title": s("title"),
        "status": s("status"),
        "branch": s("branch"),
        "worktreePath": s("worktreePath"),
        "pendingRequests": s("pendingRequestCount"),
        "items": items,
        "earlierPosition": earlier,
    }))
    .into_response()
}

// --- Reports ---------------------------------------------------------------

/// What a report call carries.
#[derive(Clone, Debug, Default)]
pub struct ReportArgs {
    pub watch_id: String,
    pub thread_id: String,
    pub kind: String,
    pub summary: String,
    pub idempotency_key: String,
}

/// A report's answer: HTTP status and body, the MCP tool's too.
pub async fn report(state: &AppState, machine: &str, args: ReportArgs) -> (StatusCode, Value) {
    if !valid_thread_id(&args.thread_id) {
        return (
            StatusCode::BAD_REQUEST,
            json!({"error": "Invalid thread ID.", "code": "invalid"}),
        );
    }
    match check_owned_thread(state, &args.thread_id, machine).await {
        Ok(_) => {}
        Err(OwnedThreadError::Forbidden(m)) => {
            return (
                StatusCode::FORBIDDEN,
                json!({"error": m, "code": "forbidden"}),
            );
        }
        Err(OwnedThreadError::NotFound(m)) => {
            return (
                StatusCode::NOT_FOUND,
                json!({"error": m, "code": "not_found"}),
            );
        }
        Err(OwnedThreadError::Storage(e)) => {
            eprintln!("prism-worker: live report: {e}");
            return (
                StatusCode::SERVICE_UNAVAILABLE,
                json!({"error": "Prism's storage is unavailable; try again.", "code": "unavailable"}),
            );
        }
    }
    let r = LiveReport {
        watch_id: args.watch_id,
        thread_id: args.thread_id,
        source: machine.to_string(),
        kind: args.kind,
        summary: args.summary,
        idempotency_key: args.idempotency_key,
        now: (state.now_fn)(),
    };
    match state.client.record_live_report(&r).await {
        Ok(ReportOutcome::Recorded { key, ended }) => (
            StatusCode::OK,
            json!({"recorded": true, "key": key, "watchEnded": ended}),
        ),
        Ok(ReportOutcome::Duplicate { key }) => (
            StatusCode::OK,
            json!({"recorded": true, "duplicate": true, "key": key}),
        ),
        Ok(ReportOutcome::TooSoon(wait)) => (
            StatusCode::TOO_MANY_REQUESTS,
            json!({
                "error": format!("A {} report replaces the last one at most every {} seconds; send the latest in {wait} s, or the final report now.", r.kind, prism_state::LIVE_PROGRESS_MIN_INTERVAL_SECS),
                "code": "rate_limited",
                "retryAfter": wait,
            }),
        ),
        Ok(ReportOutcome::Refused { code, message }) => {
            let status = match code {
                "unknown_watch" => StatusCode::NOT_FOUND,
                "forbidden" => StatusCode::FORBIDDEN,
                "closed" | "expired" => StatusCode::GONE,
                "rate_limited" => StatusCode::TOO_MANY_REQUESTS,
                _ => StatusCode::BAD_REQUEST,
            };
            (status, json!({"error": message, "code": code}))
        }
        Err(PrismError::InvalidInput(m)) => (
            StatusCode::BAD_REQUEST,
            json!({"error": m, "code": "invalid"}),
        ),
        Err(e) => {
            eprintln!("prism-worker: live report: {e}");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                json!({"error": "Prism's storage is unavailable; try again.", "code": "unavailable"}),
            )
        }
    }
}

/// `POST /v1/threads/{id}/reports` (dev hosts): the REST form of the
/// `report` MCP tool, for scripts and harnesses without MCP.
pub(crate) async fn post_report(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    Json(body): Json<Value>,
) -> Response {
    let s = |k: &str| {
        body.get(k)
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string()
    };
    let args = ReportArgs {
        watch_id: s("watchId"),
        thread_id: id,
        kind: s("kind"),
        summary: s("summary"),
        idempotency_key: s("idempotencyKey"),
    };
    let (status, body) = report(&state, &machine, args).await;
    (status, Json(body)).into_response()
}

// --- Milestones and recovery ----------------------------------------------

/// One T3's milestone cursors, kept in memory: a restart starts over from
/// now and reads the watched threads' state for what it missed.
#[derive(Default)]
pub struct MilestoneFeed {
    cursors: BTreeMap<&'static str, String>,
    /// The watched threads the cursors were opened for.
    threads: BTreeSet<String>,
    /// Until when this T3 is taken to have no milestones.
    unavailable_until: i64,
    last_reconcile: i64,
}

/// One milestone of `events/poll`.
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Milestone {
    #[serde(default)]
    pub id: String,
    #[serde(default, rename = "type")]
    pub kind: String,
    #[serde(default)]
    pub thread_id: Option<String>,
    #[serde(default)]
    pub run_id: Option<String>,
    #[serde(default)]
    pub request_id: Option<String>,
    #[serde(default, rename = "kind")]
    pub input_kind: Option<String>,
    #[serde(default)]
    pub resolution: Option<String>,
    #[serde(default)]
    pub outcome: Option<String>,
}

/// Applies one milestone to the watches open on its thread.
pub async fn apply_milestone(
    client: &PrismClient,
    watches: &[LiveWatchRow],
    m: &Milestone,
    now: i64,
) -> Result<(), PrismError> {
    let Some(thread) = m.thread_id.as_deref() else {
        return Ok(());
    };
    for w in watches.iter().filter(|w| w.thread_id == thread) {
        match m.kind.as_str() {
            "thread.run_settled" => {
                if let Some(run) = m.run_id.as_deref() {
                    client
                        .note_live_settled(&w.watch_id, run, false, now)
                        .await?;
                }
            }
            "thread.needs_input" => {
                if let Some(req) = m.request_id.as_deref() {
                    client
                        .note_live_input(
                            w,
                            req,
                            m.input_kind.as_deref().unwrap_or("user_input"),
                            false,
                            now,
                        )
                        .await?;
                }
            }
            "thread.input_resolved" => {
                if let Some(req) = m.request_id.as_deref() {
                    client
                        .note_live_input_resolved(
                            &w.watch_id,
                            req,
                            m.resolution.as_deref().unwrap_or("resolved"),
                            now,
                        )
                        .await?;
                }
            }
            _ => {}
        }
    }
    Ok(())
}

impl MilestoneFeed {
    /// One tick for `machine`'s own T3 and the watches on it: follows its
    /// milestones, or reads the threads' state after a gap or without them.
    pub async fn tick(
        &mut self,
        client: &PrismClient,
        hub: &T3Hub,
        machine: &str,
        watches: &[LiveWatchRow],
        now: i64,
    ) {
        let threads: BTreeSet<String> = watches
            .iter()
            .filter(|w| w.state != WATCH_PENDING)
            .map(|w| w.thread_id.clone())
            .collect();
        if threads.is_empty() {
            // Nothing watched: nothing polled. The next watch starts from now.
            self.cursors.clear();
            self.threads.clear();
            return;
        }
        let mut gap = threads != self.threads;
        if now >= self.unavailable_until {
            let filter = json!({"threadIds": threads.iter().collect::<Vec<_>>()});
            let mut events = Vec::new();
            let mut failed = false;
            for name in MILESTONES {
                let mut cursor = if gap {
                    None
                } else {
                    self.cursors.get(name).cloned()
                };
                // A new or changed set of threads starts from now; the reconcile below covers before.
                if cursor.is_none() {
                    match hub
                        .poll_events(machine, name, None, filter.clone(), 1)
                        .await
                    {
                        Ok(page) => {
                            cursor = page
                                .get("cursor")
                                .and_then(Value::as_str)
                                .map(str::to_string);
                        }
                        Err(e) => {
                            eprintln!(
                                "prism-worker: live: {machine}'s T3 serves no milestones ({e}); reading thread state instead"
                            );
                            failed = true;
                            break;
                        }
                    }
                    gap = true;
                }
                for _ in 0..POLL_PAGES {
                    let page = match hub
                        .poll_events(machine, name, cursor.as_deref(), filter.clone(), POLL_MAX)
                        .await
                    {
                        Ok(p) => p,
                        Err(e) => {
                            eprintln!(
                                "prism-worker: live: polling {name} on {machine} failed: {e}"
                            );
                            failed = true;
                            break;
                        }
                    };
                    if page.get("truncated").and_then(Value::as_bool) == Some(true) {
                        // T3 no longer has everything after the cursor (its
                        // buffer, or it restarted): read the state instead.
                        gap = true;
                    }
                    for e in page
                        .get("events")
                        .and_then(Value::as_array)
                        .into_iter()
                        .flatten()
                    {
                        if let Some(data) = e.get("data")
                            && let Ok(m) = serde_json::from_value::<Milestone>(data.clone())
                        {
                            events.push(m);
                        }
                    }
                    cursor = page
                        .get("cursor")
                        .and_then(Value::as_str)
                        .map(str::to_string);
                    if page.get("hasMore").and_then(Value::as_bool) != Some(true) {
                        break;
                    }
                }
                if failed {
                    break;
                }
                if let Some(c) = cursor {
                    self.cursors.insert(name, c);
                }
            }
            if failed {
                self.cursors.clear();
                self.unavailable_until = now + UNAVAILABLE_RETRY_SECS;
                gap = true;
            } else {
                self.threads = threads;
                // The same milestone twice (a replay after a gap) is one: the
                // store's transitions are idempotent, and this drops repeats
                // within a tick.
                let mut seen = BTreeSet::new();
                for m in events
                    .iter()
                    .filter(|m| m.id.is_empty() || seen.insert(m.id.clone()))
                {
                    if let Err(e) = apply_milestone(client, watches, m, now).await {
                        eprintln!("prism-worker: live: applying {} failed: {e}", m.kind);
                    }
                }
            }
        } else {
            gap = gap || now - self.last_reconcile >= RECONCILE_EVERY_SECS;
        }
        if gap {
            self.last_reconcile = now;
            for w in watches.iter().filter(|w| w.state != WATCH_PENDING) {
                if let Err(e) = reconcile(client, hub, w, now).await {
                    eprintln!("prism-worker: live: reading {} failed: {e}", w.thread_id);
                }
            }
        }
    }
}

/// Reads a watched thread's current state from T3 (its status and recent
/// runs, no transcript) and applies what milestones would have said: its
/// runs that ended and the questions it waits on, marked reconstructed.
pub async fn reconcile(
    client: &PrismClient,
    hub: &T3Hub,
    w: &LiveWatchRow,
    now: i64,
) -> Result<(), String> {
    let (source, environment) = hub.thread_route(&w.host, &w.client, &w.via);
    let raw = hub
        .call(
            source,
            environment,
            "t3_thread_read",
            json!({"threadId": w.thread_id, "view": "messages", "limit": 1, "runLimit": 10, "maxCharsPerItem": 1}),
        )
        .await
        .map_err(|e| e.to_string())?;
    let thread = raw.get("thread").cloned().unwrap_or(Value::Null);
    let active = thread
        .get("activeRunId")
        .and_then(Value::as_str)
        .unwrap_or("");
    let runs: Vec<(String, bool)> = raw
        .get("recentRuns")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|r| {
            let id = r.get("runId").and_then(Value::as_str)?.to_string();
            let done = r.get("completedAt").is_some_and(|c| !c.is_null()) && id != active;
            Some((id, done))
        })
        .collect();
    // The watch's own run first; then the latest ended run after it.
    let own_done = runs.iter().any(|(id, done)| *done && *id == w.run_id);
    let fresh = client
        .get_live_watch(&w.watch_id)
        .await
        .map_err(|e| e.to_string())?;
    let first_settled = fresh.as_ref().is_some_and(|f| f.first_settled_at > 0);
    if own_done && !first_settled {
        client
            .note_live_settled(&w.watch_id, &w.run_id, true, now)
            .await
            .map_err(|e| e.to_string())?;
    } else if first_settled
        && let Some((latest, true)) = runs.first().cloned()
        && latest != w.run_id
    {
        client
            .note_live_settled(&w.watch_id, &latest, true, now)
            .await
            .map_err(|e| e.to_string())?;
    }
    let pending: BTreeSet<String> = thread
        .get("pendingQuestionRequestIds")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter_map(|v| v.as_str().map(str::to_string))
        .collect();
    for req in &pending {
        client
            .note_live_input(w, req, "user_input", true, now)
            .await
            .map_err(|e| e.to_string())?;
    }
    // Questions told as waiting that no longer are were answered or lapsed
    // while Prism wasn't listening. (Approvals aren't listed by T3, so only
    // their milestones resolve them.)
    for open in client
        .live_open_inputs(&w.watch_id)
        .await
        .map_err(|e| e.to_string())?
    {
        if !open.kind_is_approval && !pending.contains(&open.request_id) {
            client
                .note_live_input_resolved(&w.watch_id, &open.request_id, "resolved or lapsed", now)
                .await
                .map_err(|e| e.to_string())?;
        }
    }
    Ok(())
}

/// The periodic work any process may do (each step is guarded, so two
/// doing it change nothing twice): expiry, settled turns whose grace
/// passed, and, with `dispatch` (the leader), pending watches sent again.
pub async fn sweep(client: &PrismClient, hub: Option<&T3Hub>, now: i64) {
    if let Err(e) = client.expire_live_watches(now).await {
        eprintln!("prism-worker: live: expiring watches failed: {e}");
    }
    if let Err(e) = client.finish_live_settlements(now).await {
        eprintln!("prism-worker: live: settling watches failed: {e}");
    }
    let Some(hub) = hub else {
        return;
    };
    match client.open_live_watches().await {
        Ok(ws) => {
            for w in ws
                .iter()
                .filter(|w| w.state == WATCH_PENDING && now - w.updated_at >= 10)
            {
                if let Err(e) = dispatch(client, hub, w, now).await {
                    eprintln!(
                        "prism-worker: live: sending watch {} failed: {e}",
                        w.watch_id
                    );
                }
            }
        }
        Err(e) => eprintln!("prism-worker: live: reading watches failed: {e}"),
    }
}

/// The watches whose thread `machine`'s own T3 serves.
pub fn watches_on(watches: &[LiveWatchRow], machine: &str) -> Vec<LiveWatchRow> {
    watches
        .iter()
        .filter(|w| {
            w.via.is_empty()
                && (w.client.eq_ignore_ascii_case(machine)
                    || (w.client.is_empty() && w.host.eq_ignore_ascii_case(machine)))
        })
        .cloned()
        .collect()
}

/// `prism host`'s part: milestones and recovery for its own T3's watched
/// threads, and the guarded sweep. Dispatch retries are the leader's.
pub(crate) async fn run_host(work: std::sync::Arc<crate::host::HostWork>) {
    let mut feed = MilestoneFeed::default();
    let mut ticks = tokio::time::interval(MILESTONE_EVERY);
    ticks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        ticks.tick().await;
        let now = (work.now)();
        let Ok(watches) = work.client.open_live_watches().await else {
            continue;
        };
        if watches.is_empty() {
            feed = MilestoneFeed::default();
            continue;
        }
        sweep(&work.client, None, now).await;
        let mine = watches_on(&watches, &work.machine);
        if mine.is_empty() || work.t3.mcp_token.is_none() {
            continue;
        }
        match work.live_hub().await {
            Ok(hub) => {
                feed.tick(&work.client, &hub, &work.machine, &mine, now)
                    .await
            }
            Err(e) => eprintln!("prism-worker: live: host T3: {e}"),
        }
    }
}

/// Pushes the news of the last [`NEWS_SECS`] that ends a watch or needs the
/// owner (`live.update`), once per version. It only wakes the phone, which
/// shows nothing for it: the chat that waits for it goes on.
pub async fn push_news(
    client: &PrismClient,
    pusher: &crate::push::Pusher,
    now: i64,
) -> Result<usize, String> {
    let news: Vec<Notification> = client
        .live_news(now - NEWS_SECS)
        .await
        .map_err(|e| e.to_string())?
        .into_iter()
        .map(|i| Notification {
            kind: "live.update".into(),
            key: format!("live.update:{}:{}", i.key, i.version),
            time: i.updated_at,
            title: i.title,
            body: i.summary,
            state: i.kind,
            thread_id: i.thread_id,
            device: i.device,
            watch_id: i.watch_id,
            ..Notification::default()
        })
        .collect();
    pusher
        .deliver(client, &news, now)
        .await
        .map_err(|e| e.to_string())
}

/// The leader's part: dispatch retries and the sweep for every watch, and
/// milestones for the T3s no live `prism host` scans; a thread reached only
/// through an environment link (no milestones) is read every
/// [`RECONCILE_EVERY_SECS`].
pub(crate) async fn lead(work: &crate::leader::LeaderWork) {
    let mut feeds: BTreeMap<String, MilestoneFeed> = BTreeMap::new();
    let mut linked_read: BTreeMap<String, i64> = BTreeMap::new();
    let mut pruned = 0i64;
    let mut ticks = tokio::time::interval(MILESTONE_EVERY);
    ticks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        ticks.tick().await;
        let now = (work.now)();
        if now - pruned >= 3600 {
            pruned = now;
            if let Err(e) = work.client.prune_live(now).await {
                eprintln!("prism-worker: live: pruning failed: {e}");
            }
        }
        // Also with no watch open: a final report closes the last one.
        if let Err(e) = push_news(&work.client, &work.pusher, now).await {
            eprintln!("prism-worker: live: pushing news failed; retrying: {e}");
        }
        let Ok(watches) = work.client.open_live_watches().await else {
            continue;
        };
        if watches.is_empty() {
            feeds.clear();
            linked_read.clear();
            continue;
        }
        sweep(&work.client, Some(&work.t3), now).await;
        let owned = work.hosts_scanning_t3(now).await;
        let mut machines: BTreeSet<String> = BTreeSet::new();
        for w in &watches {
            if w.via.is_empty() {
                let m = if w.client.is_empty() {
                    w.host.clone()
                } else {
                    w.client.clone()
                };
                if !owned.contains(&m) && !owned.contains(&w.host) {
                    machines.insert(m);
                }
            } else if w.state != WATCH_PENDING {
                // No host follows a linked environment's thread (it has no
                // milestones there): the leader reads it, whoever scans.
                let last = linked_read.entry(w.watch_id.clone()).or_insert(0);
                if now - *last >= RECONCILE_EVERY_SECS {
                    *last = now;
                    if let Err(e) = reconcile(&work.client, &work.t3, w, now).await {
                        eprintln!("prism-worker: live: reading {} failed: {e}", w.thread_id);
                    }
                }
            }
        }
        feeds.retain(|m, _| machines.contains(m));
        for m in machines {
            let mine = watches_on(&watches, &m);
            feeds
                .entry(m.clone())
                .or_default()
                .tick(&work.client, &work.t3, &m, &mine, now)
                .await;
        }
    }
}

#[cfg(test)]
mod tests;
