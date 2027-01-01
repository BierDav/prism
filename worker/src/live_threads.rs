//! What T3 runs now, on every machine, for the devices (docs/prism-api.md,
//! "Live threads"): the running threads, the open questions and the turns
//! that just ended, asked of T3 and answered without Rocky. The replica has
//! the same from the scans (`crate::threads`, `crate::questions`), later and
//! only while it syncs: the devices show that when no host answers.
//!
//! One snapshot serves every device, and is made only while one asks. A
//! device that names the revision it has waits for the next one.

use crate::admin::error;
use crate::agents;
use crate::http::AppState;
use crate::thread_reach::{self, Reach, STORAGE_WAIT};
use crate::threads::{ACTIVE_STATUSES, ListedThread, ProjectNames, SourceThreads};
use axum::{
    Json,
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use futures_util::future::join_all;
use prism_state::{QuestionRow, RunningThreadRow, sha256_hex};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};
use tokio::time::timeout;

/// How often T3 is asked while a device waits for a change.
const EVERY: Duration = Duration::from_secs(5);
/// A device that doesn't wait gets a snapshot this old at most.
const FRESH: Duration = Duration::from_secs(2);
const MAX_WAIT: Duration = Duration::from_secs(25);
/// How long a T3's projects stay known: names and icons rarely change.
const PROJECTS_FOR: Duration = Duration::from_secs(5 * 60);
const PROJECTS_WAIT: Duration = Duration::from_secs(6);
const QUESTION_WAIT: Duration = Duration::from_secs(6);
/// The threads per machine whose turn ended last.
const ENDED: usize = 20;
/// How turns end, for a thread that no longer runs.
const ENDED_STATUSES: [&str; 5] = ["idle", "completed", "failed", "interrupted", "cancelled"];

/// What T3 runs now.
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Live {
    /// Changes when anything else here does.
    pub revision: String,
    pub threads: Vec<RunningThreadRow>,
    pub questions: Vec<QuestionRow>,
    pub ended: Vec<Ended>,
    /// The machines this is about, and those that didn't answer.
    pub answered: Vec<String>,
    pub unanswered: Vec<String>,
}

/// A thread whose turn ended lately, and T3's status of it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct Ended {
    pub id: String,
    pub status: String,
}

/// This process's snapshot of [`Live`].
#[derive(Default)]
pub struct LiveThreads {
    last: Mutex<Option<(Instant, Arc<Live>)>>,
    /// One asks T3 at a time. The projects per route, as last read.
    asking: tokio::sync::Mutex<BTreeMap<String, (Instant, ProjectNames)>>,
}

impl LiveThreads {
    fn last(&self, age: Duration) -> Option<Arc<Live>> {
        let last = self.last.lock().unwrap_or_else(PoisonError::into_inner);
        let (at, live) = last.as_ref()?;
        (at.elapsed() < age).then(|| Arc::clone(live))
    }

    /// The snapshot, at most `age` old.
    async fn at_most(&self, state: &AppState, age: Duration) -> Arc<Live> {
        if let Some(live) = self.last(age) {
            return live;
        }
        let mut projects = self.asking.lock().await;
        // Another device's question was answered meanwhile.
        if let Some(live) = self.last(age) {
            return live;
        }
        let known = self.last(Duration::MAX).unwrap_or_default();
        let live = Arc::new(ask(state, &mut projects, &known).await);
        *self.last.lock().unwrap_or_else(PoisonError::into_inner) =
            Some((Instant::now(), Arc::clone(&live)));
        live
    }
}

/// Asks every T3 what runs. `known` is the last snapshot: a question it has
/// isn't read again.
async fn ask(
    state: &AppState,
    projects: &mut BTreeMap<String, (Instant, ProjectNames)>,
    known: &Live,
) -> Live {
    let now = (state.now_fn)();
    let reach = Reach::of(state).await;
    let list = |statuses: &[&str], limit: usize| json!({"allProjects": true, "statuses": statuses, "includeSubagents": true, "limit": limit});
    let (running, ended) = (list(&ACTIVE_STATUSES, 100), list(&ENDED_STATUSES, ENDED));
    let ((running, mut unanswered), (ended, _)) = tokio::join!(
        reach.list_all(&running),
        reach.ask_all("t3_thread_list", &ended),
    );
    let sources: Vec<SourceThreads> = running
        .into_iter()
        .map(|a| SourceThreads {
            threads: Some(threads_of(&a.value)),
            client: a.client,
            via: a.via,
            host: a.host,
        })
        .collect();

    projects.retain(|_, (at, _)| at.elapsed() < PROJECTS_FOR);
    let unread: Vec<&SourceThreads> = sources
        .iter()
        .filter(|s| !projects.contains_key(&s.key()))
        .filter(|s| s.threads.iter().flatten().any(|t| !t.project_id.is_empty()))
        .collect();
    let read = join_all(unread.iter().map(|source| {
        let hub = reach.hub();
        async move {
            let names = crate::threads::project_names(&hub, source);
            Some((source.key(), timeout(PROJECTS_WAIT, names).await.ok()??))
        }
    }))
    .await;
    for (route, names) in read.into_iter().flatten() {
        projects.insert(route, (Instant::now(), names));
    }
    let names = projects
        .iter()
        .map(|(route, (_, names))| (route.clone(), names.clone()))
        .collect();
    let (mut threads, _) = crate::threads::plan_running_threads(&[], &sources, &names, now);
    threads.sort_by(|a, b| (b.created_at, &a.thread_id).cmp(&(a.created_at, &b.thread_id)));

    let asking = sources.iter().flat_map(|source| {
        let threads = source.threads.iter().flatten();
        threads.filter(|t| t.asks()).map(move |t| (source, t))
    });
    let mut questions: Vec<QuestionRow> = join_all(asking.map(|(source, thread)| {
        let asked = questions_of(&reach, source, thread, known, now);
        async move {
            timeout(QUESTION_WAIT, asked).await.unwrap_or_else(|_| {
                let had = known.questions.iter();
                had.filter(|q| q.thread_id == thread.thread_id)
                    .cloned()
                    .collect()
            })
        }
    }))
    .await
    .into_iter()
    .flatten()
    .collect();
    questions.sort_by(|a, b| (a.created_at, &a.question_id).cmp(&(b.created_at, &b.question_id)));
    questions.dedup_by(|a, b| a.question_id == b.question_id);

    unanswered.sort();
    let mut answered: Vec<String> = sources.into_iter().map(|s| s.host).collect();
    answered.sort();
    let mut live = Live {
        revision: String::new(),
        threads,
        questions,
        ended: ended
            .iter()
            .flat_map(|a| threads_of(&a.value))
            .map(|t| Ended {
                id: t.thread_id,
                status: t.status,
            })
            .collect(),
        answered,
        unanswered,
    };
    live.revision = revision(&live);
    live
}

/// `live`'s content without the times that move by themselves.
fn revision(live: &Live) -> String {
    let mut shown = live.clone();
    for t in &mut shown.threads {
        t.seen_at = 0;
        t.updated_at = 0;
    }
    for q in &mut shown.questions {
        q.updated_at = 0;
    }
    shown.ended.sort_by(|a, b| a.id.cmp(&b.id));
    sha256_hex(&json!(shown).to_string())[..16].to_string()
}

fn threads_of(page: &Value) -> Vec<ListedThread> {
    let rows = page["threads"].as_array().into_iter().flatten();
    rows.filter_map(|t| serde_json::from_value(t.clone()).ok())
        .collect()
}

/// The questions `thread` waits with.
async fn questions_of(
    reach: &Reach,
    source: &SourceThreads,
    thread: &ListedThread,
    known: &Live,
    now: i64,
) -> Vec<QuestionRow> {
    let hub = reach.hub();
    let ask = |args: Value| hub.call(&source.client, &source.via, "t3_pending_request", args);
    let had = |id: &str| {
        known
            .questions
            .iter()
            .find(|q| q.question_id == id)
            .cloned()
    };
    let listed = ask(json!({"action": "list", "threadId": thread.thread_id})).await;
    let Ok(listed) = listed else {
        let of_thread = known.questions.iter();
        return of_thread
            .filter(|q| q.thread_id == thread.thread_id)
            .cloned()
            .collect();
    };
    let mut out = Vec::new();
    for id in listed["requestIds"].as_array().into_iter().flatten() {
        let id = id.as_str().unwrap_or_default();
        if let Some(q) = had(id) {
            out.push(q);
            continue;
        }
        let read = json!({"action": "read", "threadId": thread.thread_id, "requestId": id});
        let Ok(payload) = ask(read).await else {
            continue;
        };
        out.push(QuestionRow {
            question_id: id.to_string(),
            thread_id: thread.thread_id.clone(),
            environment_id: source.environment_of(thread),
            host: source.host.clone(),
            client: source.client.clone(),
            via: source.via.clone(),
            title: thread.title.clone(),
            payload: payload.to_string(),
            state: "open".into(),
            created_at: now,
            updated_at: now,
        });
    }
    out
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub(crate) struct LiveQuery {
    /// The revision the device has.
    since: String,
    /// How long it waits for another, in seconds.
    wait: u64,
}

/// `GET /v1/threads/live?since=&wait=`: [`Live`] once it isn't `since` any
/// more, or as it is after `wait` seconds.
pub(crate) async fn get_live(
    State(state): State<AppState>,
    Query(q): Query<LiveQuery>,
) -> Response {
    let wait = Duration::from_secs(q.wait).min(MAX_WAIT);
    let until = Instant::now() + wait;
    let age = if wait.is_zero() { FRESH } else { EVERY };
    loop {
        let live = state.live_threads.at_most(&state, age).await;
        let left = until.saturating_duration_since(Instant::now());
        if live.revision != q.since || left.is_zero() {
            return Json(&*live).into_response();
        }
        tokio::time::sleep(left.min(EVERY)).await;
    }
}

/// `GET /v1/threads/{id}/activity`: a thread's status and latest steps, read
/// from its T3 now, oldest first. The pages its steps show are the
/// replica's (`agent_activity`), as they are read once.
pub(crate) async fn get_activity(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> Response {
    if !crate::agent_status::valid_thread_id(&id) {
        return error(StatusCode::BAD_REQUEST, "That is no thread ID.", "invalid");
    }
    // The device waits 8 s: a stuck replica costs 2 s of them, once.
    let (agent, reach) = tokio::join!(
        timeout(STORAGE_WAIT, state.client.get_agent(&id)),
        Reach::of(&state)
    );
    let stuck = !matches!(agent, Ok(Ok(_)));
    let agent = agent.ok().and_then(Result::ok).flatten();
    // T3 may have moved the thread.
    let id = agent.as_ref().map_or(id, |a| a.thread_id.clone());
    let args = agents::activity_args(&id);
    let read = if stuck {
        reach.find(&args).await
    } else {
        thread_reach::read_through(&state, &reach, &id, args).await
    };
    let raw = match read {
        Ok((_, raw)) => raw,
        Err(why) => return why.into_response(),
    };
    // How the owner put the thread away in T3, if they did.
    let put_away = ["archived", "snoozed", "settled"]
        .into_iter()
        .find(|how| raw["thread"][how] == true)
        .unwrap_or_default();
    match agents::activity_now(raw, agent.as_ref().map(|a| a.request_text.as_str())) {
        Ok((status, items)) => {
            Json(json!({"id": id, "status": status, "items": items, "putAway": put_away}))
                .into_response()
        }
        Err(err) => {
            eprintln!("prism-worker: reading a thread's steps failed: {err}");
            error(
                StatusCode::BAD_GATEWAY,
                "T3's answer was not understood.",
                "unavailable",
            )
        }
    }
}

#[cfg(test)]
mod tests;
