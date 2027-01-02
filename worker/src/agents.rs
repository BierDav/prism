//! Prism's own agents: where a new one starts, watching active/idle agents (`agents` + `agent_activity` +
//! `agent.finished` push), credential-expiry reminders, and machine/project
//! catalog refresh.

use crate::config::{CLUSTER_TARGET, Config};
use crate::magic::{AUTO_CHOICE, Placed, pick_machine, pick_project};
use crate::push::Pusher;
use crate::t3::{Launch, LaunchError, Secrets, T3Hub};
use prism_state::{
    AgentActivityRow, AgentRow, LaunchRecord, MachineRow, Notification, PrismClient, ProjectRow,
    truncate,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;

const ACTIVE_POLL_SECS: i64 = 10;
const IDLE_POLL_SECS: i64 = 5 * 60;
const SETTLE_DELAY_SECS: i64 = 15;
const FORGET_IDLE_SECS: i64 = 3 * 24 * 60 * 60;
/// Cap on exponential backoff between failed agent checks.
const MAX_FAILURE_BACKOFF_SECS: i64 = 10 * 60;
const MAX_LAST_MESSAGE: usize = 4000;
const ACTIVITY_ITEMS: usize = 40;
const ACTIVITY_TEXT: usize = 4000;
const ACTIVITY_STEP_TEXT: usize = 300;
/// The `settings` key the apps store the default launch model under.
pub(crate) const MODEL_SETTING: &str = "model";
const LAUNCH_PROMPT_PREFIX: &str = "Prism, the owner's alert and operations app, started you.";

pub(crate) fn is_terminal_status(status: &str) -> bool {
    matches!(
        status,
        "idle" | "completed" | "interrupted" | "failed" | "cancelled" | "rolled_back"
    )
}

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActivityItem {
    pub id: String,
    pub position: i64,
    pub run_id: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub status: String,
    pub title: String,
    pub text: String,
    pub truncated: bool,
    /// The page an `html_render` step shows (crate::html_embeds); left out
    /// for any other step, so apps from before it read the same items.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub embed: Option<crate::html_embeds::HtmlEmbed>,
}

/// T3 sends `null` for a field it has no value for (an item's `title`, say),
/// where `#[serde(default)]` alone covers only a missing one.
fn null_default<'de, D, T>(d: D) -> Result<T, D::Error>
where
    D: serde::Deserializer<'de>,
    T: Default + Deserialize<'de>,
{
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadItem {
    #[serde(default, deserialize_with = "null_default")]
    position: i64,
    #[serde(default, deserialize_with = "null_default")]
    item_id: String,
    #[serde(default, deserialize_with = "null_default")]
    run_id: String,
    #[serde(default, rename = "type", deserialize_with = "null_default")]
    kind: String,
    #[serde(default, deserialize_with = "null_default")]
    status: String,
    #[serde(default, deserialize_with = "null_default")]
    title: String,
    #[serde(default, deserialize_with = "null_default")]
    text: String,
    #[serde(default, deserialize_with = "null_default")]
    text_truncated: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadRead {
    #[serde(default, deserialize_with = "null_default")]
    thread: ThreadMeta,
    #[serde(default, deserialize_with = "null_default")]
    items: Vec<ThreadItem>,
    #[serde(default, deserialize_with = "null_default")]
    recent_runs: Vec<ThreadRun>,
    #[serde(default, deserialize_with = "null_default")]
    has_more: bool,
    earlier_position: Option<i64>,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadRun {
    #[serde(default, deserialize_with = "null_default")]
    run_id: String,
    #[serde(default, deserialize_with = "null_default")]
    started_at: String,
    #[serde(default, deserialize_with = "null_default")]
    completed_at: String,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ThreadMeta {
    #[serde(default, deserialize_with = "null_default")]
    status: String,
    #[serde(default, deserialize_with = "null_default")]
    latest_run_id: String,
    /// Where the thread goes on, on the copy a move to another machine left.
    moved_to: Option<MovedTo>,
    /// T3 is moving it: its turn stops here and goes on there.
    #[serde(default, deserialize_with = "null_default")]
    moving: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MovedTo {
    environment_id: String,
    label: String,
    thread_id: String,
}

const MAX_REQUEST_CHARS: usize = 10_000;

/// A request says what the agent should do, in at most 10,000 characters.
/// Its `task` is what the apps send ("do"); it no longer chooses anything.
fn check_agent_request(req: &prism_state::AgentRequestRow) -> Result<(), String> {
    let request = req.request_text.trim();
    if request.is_empty() {
        return Err("Say what the agent should do.".into());
    }
    if request.chars().count() > MAX_REQUEST_CHARS {
        return Err("Please keep the request under 10,000 characters.".into());
    }
    Ok(())
}

/// An agent's title: the request, with the machine for a machine's agent.
fn agent_title(request: &str, target: &str) -> String {
    let mut title = request.to_string();
    if target != CLUSTER_TARGET {
        title += &format!(" ({target})");
    }
    truncate(&title, 200)
}

/// The agent row of a launch, as its runner records it.
#[allow(clippy::too_many_arguments)]
pub(crate) fn launched_agent(
    req: &prism_state::AgentRequestRow,
    launch: &Launch,
    title: &str,
    target: &str,
    t3_client: &str,
    environment_id: &str,
    host: &str,
    now: i64,
) -> AgentRow {
    AgentRow {
        thread_id: launch.thread_id.clone(),
        kind: req.task.clone(),
        title: title.to_string(),
        alert_id: 0,
        target: target.to_string(),
        client: t3_client.to_string(),
        environment_id: environment_id.to_string(),
        host: host.to_string(),
        link: launch.link.clone(),
        request_text: req.request_text.clone(),
        state: "active".into(),
        run_status: "running".into(),
        question_pending: false,
        last_message: String::new(),
        requested_by: req.requested_by.clone(),
        created_at: now,
        updated_at: now,
        next_check: now + ACTIVE_POLL_SECS,
        reported_run: String::new(),
        terminal_run: String::new(),
        terminal_seen: 0,
    }
}

pub(crate) fn started(agent: &AgentRow, now: i64) -> Notification {
    Notification {
        kind: "agent.started".into(),
        key: format!("agent.started:{}", agent.thread_id),
        time: now,
        title: format!("Agent started: {}", agent.title),
        agent_id: agent.thread_id.clone(),
        host: agent.host.clone(),
        environment_id: agent.environment_id.clone(),
        thread_id: agent.thread_id.clone(),
        ..Notification::default()
    }
}

/// An agent as the apps read it (`docs/prism-api.md`): its state and where
/// its thread is.
pub fn agent_view(a: &AgentRow, cluster_machine: &str) -> Value {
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
    let environment = match crate::threads::environment_from_link(&a.link) {
        env if env.is_empty() => a.environment_id.clone(),
        env => prism_state::percent_decode(&env),
    };
    let host = if !a.host.is_empty() {
        a.host.as_str()
    } else if !a.environment_id.is_empty() && target != CLUSTER_TARGET {
        target
    } else if !a.client.is_empty() {
        a.client.as_str()
    } else {
        cluster_machine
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

/// The launch of `req`, planned ([`T3Hub::plan_agent`]), not sent. `model` is
/// the one it starts with ([`chosen_model`]).
pub(crate) async fn plan(
    t3: &T3Hub,
    worker: &str,
    now: i64,
    req: &prism_state::AgentRequestRow,
    placed: &Placed,
    model: Option<&Value>,
) -> Result<LaunchRecord, LaunchError> {
    let title = agent_title(req.request_text.trim(), &placed.machine);
    let prompt = if t3.target_is_dev_host(&placed.machine) {
        format!(
            "{LAUNCH_PROMPT_PREFIX}\n{}\n\n{}",
            crate::agent_status::MCP_PROMPT_NOTE,
            req.request_text
        )
    } else {
        format!("{LAUNCH_PROMPT_PREFIX}\n\n{}", req.request_text)
    };
    let key = crate::t3::agent_request_key(&req.requested_by, &req.request_id);
    let mut first = t3.plan_agent(placed, &title, &prompt, &key, model).await?;
    first.table = "agent_requests".into();
    first.request_id = req.request_id.clone();
    first.runner = worker.to_string();
    first.started_at = now;
    Ok(first)
}

/// The model `model_json` names, as T3 takes it.
pub(crate) fn chosen_model(model_json: &str) -> Option<Value> {
    serde_json::from_str::<Value>(model_json)
        .ok()
        .filter(|m| {
            m.get("model")
                .and_then(Value::as_str)
                .is_some_and(|s| !s.is_empty())
        })
        .map(|mut m| {
            // T3's model selection takes the instance and the model only.
            if let Some(o) = m.as_object_mut() {
                o.retain(|k, _| k == "instanceId" || k == "model");
            }
            m
        })
}

/// Where `req` starts and the project it was asked for, picked from
/// `catalog` for `auto`. An error is for the owner: the request can't run
/// as asked.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn place(
    client: &PrismClient,
    cfg: &Config,
    t3: &T3Hub,
    secrets: &Secrets,
    now: i64,
    req: &prism_state::AgentRequestRow,
    mut catalog: Vec<ProjectRow>,
    model: Option<&Value>,
) -> Result<(Placed, String), String> {
    check_agent_request(req)?;
    let mut target_name = req.target.trim().trim_start_matches('@').to_lowercase();
    if target_name.is_empty() {
        target_name = CLUSTER_TARGET.to_string();
    }
    let mut project_id = req.project_id.clone();
    let all = catalog.clone();
    if project_id == AUTO_CHOICE {
        if target_name != AUTO_CHOICE {
            let machine = match target_name.as_str() {
                CLUSTER_TARGET => cfg.cluster_machine.clone(),
                name => cfg
                    .machine_by_name(name)
                    .map_or_else(|| name.to_string(), |(machine, _)| machine),
            };
            catalog.retain(|p| {
                prism_state::host_project(&p.project_id).is_none_or(|(host, _)| host == machine)
            });
        }
        project_id = pick_project(cfg, secrets, &catalog, &req.request_text).await?;
    }
    let placed = if target_name == AUTO_CHOICE {
        let request = req.request_text.trim();
        pick_machine(client, cfg, t3, &all, &project_id, request, model, now).await
    } else {
        Placed {
            machine: target_name,
            project_id: project_id.clone(),
            ..Placed::default()
        }
    };
    Ok((placed, project_id))
}

/// T3 moved `agent`'s thread to another machine: the agent goes on as the
/// thread there, watched by that machine's host.
async fn follow(
    client: &PrismClient,
    t3: &T3Hub,
    agent: &AgentRow,
    moved: &MovedTo,
    now: i64,
) -> Result<(), String> {
    let host = t3.link_host(&moved.label);
    let encode =
        |id: &str| -> String { url::form_urlencoded::byte_serialize(id.as_bytes()).collect() };
    let base = agent.link.split_once("/threads/").map(|(base, _)| base);
    let link = format!(
        "{}{}/{}",
        base.map_or_else(
            || "t3-thread://v2/".into(),
            |base| format!("{base}/threads/")
        ),
        encode(&moved.environment_id),
        encode(&moved.thread_id),
    );
    eprintln!(
        "prism-worker: agent {} moved to {host} as {}",
        agent.thread_id, moved.thread_id
    );
    let there = AgentRow {
        thread_id: moved.thread_id.clone(),
        client: host.clone(),
        environment_id: String::new(),
        host,
        link,
        state: "active".into(),
        updated_at: now,
        next_check: now,
        terminal_run: String::new(),
        terminal_seen: 0,
        ..agent.clone()
    };
    client
        .move_agent(agent, &there)
        .await
        .map_err(|e| e.to_string())
}

/// `attachments` as T3 takes them: each signed reference checked against
/// the thread it was staged for (`agent_attachments.rs`) and unwrapped.
/// None when one isn't valid.
pub(crate) fn verified_attachments(
    key: &[u8],
    thread_id: &str,
    attachments: &[prism_state::MessageAttachment],
) -> Option<Vec<Value>> {
    attachments
        .iter()
        .map(|a| {
            let raw_id = crate::auth::verify_attachment_ref(key, thread_id, &a.id)?;
            Some(json!({
                "type": a.t3_type(),
                "id": raw_id,
                "name": a.name,
                "mimeType": a.mime_type,
                "sizeBytes": a.size_bytes,
            }))
        })
        .collect()
}

/// Appended to a follow-up whose pictures could not be attached.
pub(crate) const ATTACHMENTS_MISSING: &str =
    "\n\n(The owner's phone sent pictures with this message, but they could not be attached.)";

/// The agent got a follow-up: it is active and checked at once.
pub(crate) async fn finish_message(
    client: &PrismClient,
    mut agent: AgentRow,
    now: i64,
) -> Result<(), String> {
    agent.state = "active".into();
    agent.updated_at = now;
    agent.next_check = now;
    agent.terminal_run.clear();
    agent.terminal_seen = 0;
    client.save_agent(&agent).await.map_err(|e| e.to_string())?;
    Ok(())
}

/// T3 prepares the workspace of an agent's run again
/// ([`crate::threads::retry_preparation`]). It keeps the run and its ID, so
/// the failure reported for it no longer stands for how it ends.
pub(crate) async fn finish_retry(
    client: &PrismClient,
    mut agent: AgentRow,
    now: i64,
) -> Result<(), String> {
    agent.reported_run.clear();
    finish_message(client, agent, now).await
}

/// Watches due agents, refreshes `agent_activity`, and records
/// `agent.finished` in the outbox. Scheduling and backoff are kept in this
/// process's memory, so polling and retries do not rewrite replicated
/// `agents` rows: only changes to an agent go into Rocky.
#[derive(Debug, Default)]
pub struct AgentWatchState {
    entries: std::sync::Mutex<BTreeMap<String, WatchEntry>>,
}

impl AgentWatchState {
    /// Earliest unix timestamp the watcher will next check `thread_id`, or `0`
    /// if it has not been scheduled yet.
    pub fn next_check(&self, thread_id: &str) -> i64 {
        self.entries
            .lock()
            .expect("agent watch state")
            .get(thread_id)
            .map_or(0, |e| e.next_check)
    }
}

#[derive(Clone, Debug, Default)]
struct WatchEntry {
    next_check: i64,
    failures: u32,
    terminal_run: String,
    terminal_seen: i64,
    last_updated_at: i64,
    /// The pages of the thread's `html_render` steps read so far, by item
    /// (None: the call published none), so each is read from T3 once.
    embeds: BTreeMap<String, Option<crate::html_embeds::HtmlEmbed>>,
    /// When to read again a page in `embeds` that couldn't be read for now
    /// (crate::html_embeds::Fetched::settled), by item.
    embed_retry_at: BTreeMap<String, i64>,
}

/// How long a page T3 couldn't serve for now waits before it is read again.
const EMBED_RETRY_SECS: i64 = 120;

fn failure_backoff_secs(failures: u32) -> i64 {
    let shift = failures.saturating_sub(1).min(6);
    (ACTIVE_POLL_SECS.saturating_mul(1_i64 << shift)).min(MAX_FAILURE_BACKOFF_SECS)
}

impl AgentWatchState {
    /// Checks the due agents `keep` picks: a host the agents of its own T3,
    /// the leader the rest.
    ///
    /// `sessions`: the T3 client sessions known, for the pages threads show
    /// (crate::html_embeds), each read through its host's.
    pub(crate) async fn scan(
        &self,
        client: &PrismClient,
        t3: &T3Hub,
        sessions: &[prism_state::T3ClientSessionRow],
        now: i64,
        keep: impl Fn(&AgentRow) -> bool,
    ) -> Result<(), String> {
        let state = self;
        let agents = client.due_agents(now).await.map_err(|e| e.to_string())?;
        // Forget agents that are done or gone, so the map holds only the agents
        // still watched.
        {
            let live: std::collections::BTreeSet<&str> =
                agents.iter().map(|a| a.thread_id.as_str()).collect();
            state
                .entries
                .lock()
                .expect("agent watch state")
                .retain(|id, _| live.contains(id.as_str()));
        }
        for mut agent in agents.into_iter().filter(|a| keep(a)) {
            let mut entry = {
                let map = state.entries.lock().expect("agent watch state");
                map.get(&agent.thread_id)
                    .cloned()
                    .unwrap_or_else(|| WatchEntry {
                        terminal_run: agent.terminal_run.clone(),
                        terminal_seen: agent.terminal_seen,
                        last_updated_at: agent.updated_at,
                        ..WatchEntry::default()
                    })
            };
            // If another writer (e.g. a follow-up message) updated the agent row,
            // reset our local schedule so we check it immediately.
            if entry.last_updated_at != agent.updated_at {
                entry = WatchEntry {
                    terminal_run: agent.terminal_run.clone(),
                    terminal_seen: agent.terminal_seen,
                    last_updated_at: agent.updated_at,
                    ..WatchEntry::default()
                };
            }
            if entry.next_check > now {
                continue;
            }
            let session = sessions
                .iter()
                .find(|s| s.machine.eq_ignore_ascii_case(agent_host(&agent)));
            match check_agent(client, t3, session, &mut agent, &mut entry, now).await {
                Ok(()) => {
                    entry.failures = 0;
                    entry.last_updated_at = agent.updated_at;
                    let mut map = state.entries.lock().expect("agent watch state");
                    if agent.state == "done" {
                        map.remove(&agent.thread_id);
                    } else {
                        map.insert(agent.thread_id.clone(), entry);
                    }
                }
                Err(err) => {
                    // An unreachable T3 (a laptop asleep overnight) is retried
                    // with backoff held in memory; the agent row is not touched.
                    entry.failures = entry.failures.saturating_add(1);
                    let backoff = failure_backoff_secs(entry.failures);
                    eprintln!(
                        "prism-worker: agent watcher failed for {} (retry in {backoff}s): {err}",
                        agent.thread_id
                    );
                    entry.next_check = now + backoff;
                    state
                        .entries
                        .lock()
                        .expect("agent watch state")
                        .insert(agent.thread_id.clone(), entry);
                }
            }
        }
        Ok(())
    }
}

pub(crate) fn agent_host(agent: &AgentRow) -> &str {
    if agent.host.is_empty() {
        &agent.client
    } else {
        &agent.host
    }
}

/// The steps of a thread as the apps show them, oldest first, and those that
/// published a page (`crate::html_embeds`). The prompt Prism launched it with
/// is shown as the owner's request alone: `request`, or what the prompt says
/// when that isn't known (None).
fn activity_items(
    read: &ThreadRead,
    request: Option<&str>,
) -> (Vec<ActivityItem>, std::collections::BTreeSet<String>) {
    let thread_start = read.earlier_position.is_none() && !read.has_more;
    let mut first_user = true;
    let mut activity = Vec::new();
    let mut pages = std::collections::BTreeSet::new();
    for it in &read.items {
        if it.kind == "reasoning" {
            continue;
        }
        let mut text = it.text.clone();
        let mut truncated = it.text_truncated;
        if it.kind == "user_message" {
            let ours = text.trim_start().starts_with(LAUNCH_PROMPT_PREFIX);
            let launch = ours || (thread_start && first_user && request.is_some());
            first_user = false;
            if launch {
                let said = match request {
                    Some(request) => request.to_string(),
                    None => launch_request(&text),
                };
                if said.is_empty() {
                    continue;
                }
                truncated &= request.is_none();
                text = said;
            }
        }
        if crate::html_embeds::looks_like_html_render(&it.kind, &it.status, &it.text) {
            pages.insert(it.item_id.clone());
        }
        let limit = if it.kind == "assistant_message" || it.kind == "user_message" {
            ACTIVITY_TEXT
        } else {
            ACTIVITY_STEP_TEXT
        };
        let cut = truncate(&text, limit);
        if cut != text {
            text = cut;
            truncated = true;
        }
        activity.push(ActivityItem {
            id: it.item_id.clone(),
            position: it.position,
            run_id: it.run_id.clone(),
            kind: it.kind.clone(),
            status: it.status.clone(),
            title: it.title.clone(),
            text,
            truncated,
            embed: None,
        });
    }
    if activity.len() > ACTIVITY_ITEMS {
        activity = activity.split_off(activity.len() - ACTIVITY_ITEMS);
    }
    (activity, pages)
}

/// The owner's request in the prompt [`plan`] made of it.
fn launch_request(prompt: &str) -> String {
    let after = |mark: &str| prompt.split_once(mark).map(|(_, rest)| rest.trim());
    after(crate::agent_status::MCP_PROMPT_NOTE)
        .or_else(|| after("\n\n"))
        .unwrap_or_default()
        .to_string()
}

/// What [`activity_now`] asks T3 for.
pub(crate) fn activity_args(thread_id: &str) -> Value {
    json!({
        "threadId": thread_id,
        "view": "activity",
        "limit": 60,
        "beforePosition": 1_i64 << 30,
        "maxCharsPerItem": ACTIVITY_TEXT,
        // The thread's latest run may have later ones queued behind it.
        "runLimit": 50,
    })
}

/// A thread's status and steps from T3's answer to [`activity_args`].
/// `request`: what the owner asked for, when Prism's agent is known.
pub(crate) fn activity_now(
    raw: Value,
    request: Option<&str>,
) -> Result<(String, Vec<ActivityItem>), String> {
    let mut read: ThreadRead = serde_json::from_value(raw).map_err(|e| e.to_string())?;
    read.items.sort_by_key(|i| i.position);
    let (items, _) = activity_items(&read, request);
    Ok((read.thread.status, items))
}

/// Whether any field shown to the apps changed on `agent`.
fn agent_visible_changed(before: &AgentRow, after: &AgentRow) -> bool {
    before.state != after.state
        || before.run_status != after.run_status
        || before.last_message != after.last_message
        || before.reported_run != after.reported_run
}

async fn check_agent(
    client: &PrismClient,
    t3: &T3Hub,
    session: Option<&prism_state::T3ClientSessionRow>,
    agent: &mut AgentRow,
    entry: &mut WatchEntry,
    now: i64,
) -> Result<(), String> {
    let before = agent.clone();
    let (source, via) = t3.thread_route(&agent.host, &agent.client, &agent.environment_id);
    let raw = t3
        .call(
            source,
            via,
            "t3_thread_read",
            activity_args(&agent.thread_id),
        )
        .await
        .map_err(|e| e.to_string())?;
    let mut read: ThreadRead = serde_json::from_value(raw).map_err(|e| e.to_string())?;
    let status = read.thread.status.as_str();
    let stopped = matches!(status, "interrupted" | "cancelled");
    // A turn that ended by itself before the move is reported first.
    if let Some(moved) = &read.thread.moved_to
        && (stopped
            || !is_terminal_status(status)
            || [agent.reported_run.as_str(), ""].contains(&read.thread.latest_run_id.as_str()))
    {
        follow(client, t3, agent, moved, now).await?;
        agent.state = "done".into();
        return Ok(());
    }
    read.items.sort_by_key(|i| i.position);

    // Update replicated agent_activity table.
    let (mut activity, pages) = activity_items(&read, Some(&agent.request_text));
    // The pages the thread shows (html_render), each read from T3 once.
    entry
        .embeds
        .retain(|id, _| activity.iter().any(|a| &a.id == id));
    entry
        .embed_retry_at
        .retain(|id, _| activity.iter().any(|a| &a.id == id));
    for item in activity.iter_mut().filter(|a| pages.contains(&a.id)) {
        if let Some(known) = entry.embeds.get(&item.id) {
            item.embed = known.clone();
            if entry
                .embed_retry_at
                .get(&item.id)
                .is_none_or(|&at| at > now)
            {
                continue;
            }
        }
        let (source, via) = t3.thread_route(&agent.host, &agent.client, &agent.environment_id);
        match crate::html_embeds::fetch(t3, source, via, session, &agent.thread_id, &item.id).await
        {
            Ok(fetched) => {
                item.embed = fetched.embed.clone();
                entry.embeds.insert(item.id.clone(), fetched.embed);
                if fetched.settled {
                    entry.embed_retry_at.remove(&item.id);
                } else {
                    entry
                        .embed_retry_at
                        .insert(item.id.clone(), now + EMBED_RETRY_SECS);
                }
            }
            // Tried again on the next check.
            Err(err) => eprintln!(
                "prism-worker: reading the page of {} in {} failed: {err}",
                item.id, agent.thread_id
            ),
        }
    }
    crate::html_embeds::keep_newest(activity.iter_mut().filter_map(|a| a.embed.as_mut()));
    let _ = client
        .save_agent_activity(&AgentActivityRow {
            agent_id: agent.thread_id.clone(),
            status: read.thread.status.clone(),
            items_json: serde_json::to_string(&activity).unwrap_or_else(|_| "[]".into()),
            updated_at: now,
        })
        .await;

    let latest = read.thread.latest_run_id.as_str();
    if !status.is_empty() && status != agent.run_status {
        agent.run_status = status.to_string();
        agent.updated_at = now;
    }
    if !is_terminal_status(status) || (read.thread.moving && stopped) {
        if agent.state != "active" {
            agent.state = "active".into();
            agent.updated_at = now;
        }
        // T3's Retry runs a reported run again: how it ends now is news.
        if latest == agent.reported_run && !stopped {
            agent.reported_run.clear();
        }
        entry.terminal_run.clear();
        entry.terminal_seen = 0;
        entry.next_check = now + ACTIVE_POLL_SECS;
        if agent_visible_changed(&before, agent) {
            client.save_agent(agent).await.map_err(|e| e.to_string())?;
        }
        return Ok(());
    }
    if latest.is_empty() || latest == agent.reported_run {
        if agent.state == "active" && now - agent.updated_at < 120 {
            entry.next_check = now + ACTIVE_POLL_SECS;
            if agent_visible_changed(&before, agent) {
                client.save_agent(agent).await.map_err(|e| e.to_string())?;
            }
            return Ok(());
        }
        if agent.state == "active" {
            agent.state = "idle".into();
            agent.updated_at = now;
        } else if now - agent.updated_at > FORGET_IDLE_SECS {
            agent.state = "done".into();
            agent.updated_at = now;
        }
        entry.next_check = now + IDLE_POLL_SECS;
        if agent_visible_changed(&before, agent) {
            client.save_agent(agent).await.map_err(|e| e.to_string())?;
        }
        return Ok(());
    }
    if entry.terminal_run != latest {
        entry.terminal_run = latest.to_string();
        entry.terminal_seen = now;
        entry.next_check = now + SETTLE_DELAY_SECS;
        if agent_visible_changed(&before, agent) {
            client.save_agent(agent).await.map_err(|e| e.to_string())?;
        }
        return Ok(());
    }
    if now - entry.terminal_seen < SETTLE_DELAY_SECS {
        entry.next_check = entry.terminal_seen + SETTLE_DELAY_SECS;
        if agent_visible_changed(&before, agent) {
            client.save_agent(agent).await.map_err(|e| e.to_string())?;
        }
        return Ok(());
    }

    let final_text = read
        .items
        .iter()
        .rev()
        .find(|i| i.kind == "assistant_message" && i.run_id == latest)
        .map(|i| i.text.trim().to_string())
        .unwrap_or_default();
    agent.last_message = truncate(&final_text, MAX_LAST_MESSAGE);
    agent.reported_run = latest.to_string();
    agent.state = "idle".into();
    agent.updated_at = now;
    entry.next_check = now + IDLE_POLL_SECS;

    let display_title = if agent.title.is_empty() {
        &agent.kind
    } else {
        &agent.title
    };
    let failed = matches!(
        status,
        "failed" | "interrupted" | "cancelled" | "rolled_back"
    );
    let title = if failed {
        format!("Agent {}: {display_title}", status.replace('_', " "))
    } else {
        format!("Agent finished: {display_title}")
    };
    let body = if agent.last_message.is_empty() {
        "The agent ended without a final message.".to_string()
    } else {
        agent.last_message.clone()
    };
    // A key is pushed once. A run that never started may be retried under the
    // same ID, so each such failure gets a key of its own and leaves the
    // run's for how it ends.
    let mut key = format!("agent.finished:{}:{latest}", agent.thread_id);
    if let Some(run) = read
        .recent_runs
        .iter()
        .find(|r| r.run_id == latest && r.started_at.is_empty() && !r.completed_at.is_empty())
    {
        key = format!("{key}:{}", run.completed_at);
    }
    let n = Notification {
        kind: "agent.finished".into(),
        key,
        time: now,
        title,
        body,
        agent_id: agent.thread_id.clone(),
        alert_id: agent.alert_id,
        state: if failed {
            "failed".into()
        } else {
            "finished".into()
        },
        host: agent.host.clone(),
        environment_id: agent.environment_id.clone(),
        thread_id: agent.thread_id.clone(),
        ..Notification::default()
    };
    // The reported run and its push in one write: the leader's outbox
    // (`Pusher::deliver_pending`) is the one path that posts it, whoever
    // scanned the agent.
    client
        .save_agent_with_push(agent, &n, now)
        .await
        .map_err(|e| e.to_string())
}

/// What the reminder of an expiring paired session says: a machine that
/// renews it itself has a failing job; any other needs `prism pair`.
fn session_expiry_text(cfg: &Config, machine: &str, date: &str) -> String {
    let manual = format!(
        "create a fresh pairing link on {machine} and run `prism pair {machine}` in a prism-worker pod"
    );
    let renew = if crate::pairing::host_session_refusal(cfg, machine).is_none() {
        format!(
            "{machine} renews it itself every hour from 15 days before (prism-t3-client-session, `prism register-t3-mcp`), so that job is failing there: check its log, or {manual}"
        )
    } else {
        format!("To renew it, {manual}")
    };
    format!(
        "Prism's T3 session with {machine} expires on {date}. {renew}. Until then agents cannot start there."
    )
}

/// Sends daily `notice` pushes when the cluster T3 token (< 7 days) or any
/// paired T3 session (< 5 days) expires soon. The cluster token is only the
/// fallback while the cluster machine has no unexpired session of its own
/// (`prism register-t3-mcp`), so it is quiet while it has one.
pub async fn expiry_reminders(
    client: &PrismClient,
    cfg: &Config,
    pusher: &Pusher,
    secrets: &Secrets,
    now: i64,
) -> Result<(), String> {
    let day = now / 86_400;
    let sessions = client.list_t3_sessions().await.map_err(|e| e.to_string())?;
    let cluster_renews = sessions.iter().any(|s| {
        s.machine == cfg.cluster_machine
            && !s.token.is_empty()
            && (s.expires_at == 0 || s.expires_at > now)
    });
    if !cluster_renews
        && let Some(raw) = secrets("T3_TOKEN_EXPIRES_AT")
        && let Ok(expiry) = raw.trim().parse::<i64>()
        && expiry > 0
        && expiry - now < 7 * 86_400
    {
        let days = ((expiry - now) / 86_400).max(0);
        let n = Notification {
            kind: "notice".into(),
            key: format!("notice:t3-expiry:{expiry}:{day}"),
            time: now,
            title: "Prism's T3 credential expires soon".into(),
            body: format!(
                "It expires in {days} days, and {} has registered no T3 session of its own, which it renews every hour (prism-t3-client-session, `prism register-t3-mcp`): check that job's log there, or run python3 scripts/setup-alerting-t3.py in selfhosted-platform and push the sealed secret to main; Prism picks it up without a restart.",
                cfg.cluster_machine
            ),
            ..Notification::default()
        };
        let _ = pusher.deliver(client, &[n], now).await;
    }
    for s in sessions {
        if s.expires_at == 0 || s.expires_at - now > 5 * 86_400 {
            continue;
        }
        let date = chrono::DateTime::<chrono::Utc>::from_timestamp(s.expires_at, 0)
            .map(|dt| dt.format("%Y-%m-%d").to_string())
            .unwrap_or_default();
        let n = Notification {
            kind: "notice".into(),
            key: format!("notice:session-expiry:{}:{}:{day}", s.machine, s.paired_at),
            time: now,
            title: format!("T3 session with {} expires", s.machine),
            body: session_expiry_text(cfg, &s.machine, &date),
            ..Notification::default()
        };
        let _ = pusher.deliver(client, &[n], now).await;
    }
    Ok(())
}

/// Publishes one machine's metadata from the common config.
pub(crate) async fn refresh_machine(
    client: &PrismClient,
    cfg: &Config,
    name: &str,
    now: i64,
) -> Result<(), prism_state::PrismError> {
    let Some(m) = cfg.machines.get(name) else {
        return Ok(());
    };
    let has_t3 = m.has_t3();
    let status = json!({
        "name": name,
        "aliases": m.aliases,
        "description": m.description,
        "t3": has_t3,
        "reachable": has_t3,
        "t3WebOrigin": if has_t3 { cfg.t3_web_origin(name) } else { String::new() },
    });
    client
        .upsert_machine(&MachineRow {
            name: name.into(),
            status_json: status.to_string(),
            metrics_json: String::new(),
            updated_at: now,
        })
        .await
}

/// A failed or invalid reply leaves the last catalogue available.
pub(crate) async fn refresh_machine_projects(
    client: &PrismClient,
    t3: &T3Hub,
    machine: &str,
    now: i64,
) -> Result<(), String> {
    let val = t3
        .call(machine, "", "t3_project_list", json!({}))
        .await
        .map_err(|e| e.to_string())?;
    let Some(projects) = val.get("projects").and_then(Value::as_array) else {
        return Ok(());
    };
    let mut rows = BTreeMap::new();
    for p in projects {
        let id = p.get("id").and_then(Value::as_str).unwrap_or("");
        let name = p
            .get("title")
            .or_else(|| p.get("name"))
            .and_then(Value::as_str)
            .unwrap_or("");
        if id.is_empty() || name.is_empty() {
            continue;
        }
        let pid = format!("host:{machine}/{id}");
        rows.insert(
            pid.clone(),
            ProjectRow {
                project_id: pid,
                name: name.into(),
                icon_json: p
                    .get("projectIcon")
                    .map(|v| v.to_string())
                    .unwrap_or_default(),
                machines_json: json!([machine]).to_string(),
                repository: false,
                updated_at: now,
            },
        );
    }
    client
        .replace_machine_projects(machine, &rows.into_values().collect::<Vec<_>>())
        .await
        .map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req(task: &str, text: &str) -> prism_state::AgentRequestRow {
        prism_state::AgentRequestRow {
            task: task.into(),
            request_text: text.into(),
            ..Default::default()
        }
    }

    #[tokio::test]
    async fn assistant_starts_agents_in_the_requested_project_or_scratch() {
        use crate::magic::DEFAULT_PROJECT;
        use crate::testutil::{FakeT3, serve};
        use prism_state::T3SessionRow;
        use std::sync::Arc;

        const PLATFORM: &str = "repo:gitea.example.org/x/selfhosted-platform";
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let cluster = FakeT3::default();
        let mac = FakeT3::default();
        let cfg = Arc::new(Config {
            cluster_machine: "demo-server".into(),
            t3_url: format!("{}/mcp", serve(cluster.router()).await),
            t3_workspace: "/srv/selfhosted-platform".into(),
            ..Default::default()
        });
        let secrets: Secrets = Arc::new(|_| Some("t3-token".into()));
        let hub = T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets));
        hub.load_paired_sessions(&[T3SessionRow {
            machine: "demo-mb".into(),
            origin: serve(mac.router()).await,
            token: "t3-token".into(),
            ..Default::default()
        }]);
        let start = async |target: &str, project: &str| -> Result<LaunchRecord, String> {
            let request = prism_state::AgentRequestRow {
                request_id: format!("{target}/{project}"),
                target: target.into(),
                model_json: r#"{"instanceId":"placement","model":"coding"}"#.into(),
                project_id: project.into(),
                ..req("do", "Read the README")
            };
            let model = chosen_model(&request.model_json);
            let (catalog, model) = (Vec::new(), model.as_ref());
            let (placed, _) =
                place(&client, &cfg, &hub, &secrets, 0, &request, catalog, model).await?;
            let planned = plan(&hub, "w0", 0, &request, &placed, model).await;
            let planned = planned.map_err(|err| err.to_string())?;
            let sent = hub.launch_unrecorded(&planned).await;
            sent.map(|_| planned).map_err(|err| err.to_string())
        };
        let named = start(AUTO_CHOICE, "host:demo-mb/project-on-mac").await;
        assert_eq!(named.unwrap().host, "demo-mb");
        // T3 picks the Mac for a repository's agent, which keeps its worktree.
        *cluster.place.lock().unwrap() = Some(json!({
            "environmentId": "env-mb", "label": "demo-mb",
            "projectId": "project-on-mac", "autoPlaced": true,
        }));
        start(AUTO_CHOICE, PLATFORM).await.unwrap();
        for project in ["", DEFAULT_PROJECT, PLATFORM] {
            start(CLUSTER_TARGET, project).await.unwrap();
        }
        let wrong = start(CLUSTER_TARGET, "host:demo-mb/project-on-mac").await;
        let wrong = wrong.unwrap_err();
        assert!(wrong.contains("project is on demo-mb"), "{wrong}");
        {
            let calls = mac.launches.lock().unwrap();
            assert_eq!(calls.len(), 2);
            assert_eq!(calls[0]["projectId"], "project-on-mac");
            assert_eq!(calls[0]["placementProfile"], "coding");
            assert_eq!(calls[1]["projectId"], "project-on-mac");
            assert_eq!(calls[1]["workspaceStrategy"]["type"], "worktree");
            let calls = cluster.launches.lock().unwrap();
            assert_eq!(calls.len(), 3);
            assert_eq!(calls[0]["scratch"], true);
            assert_eq!(calls[1]["projectId"], "project-platform");
            assert_eq!(calls[2]["projectId"], "project-platform");
        }

        // With Auto off in T3 it stays on the cluster's machine, as isolated.
        *cluster.place.lock().unwrap() = Some(json!({
            "environmentId": "env", "label": "demo-server",
            "projectId": "project-platform", "autoPlaced": false,
        }));
        start(AUTO_CHOICE, PLATFORM).await.unwrap();
        let calls = cluster.launches.lock().unwrap();
        let last = calls.last().unwrap();
        assert_eq!(calls.len(), 4);
        assert_eq!(last["workspaceStrategy"]["type"], "worktree", "{last}");
        assert!(last.get("autoPlaced").is_none(), "{last}");
    }

    #[test]
    fn agent_requests_are_checked_like_start_agent() {
        assert!(check_agent_request(&req("do", "the disk")).is_ok());
        assert!(check_agent_request(&req("do", "   ")).is_err());
        assert!(check_agent_request(&req("do", &"x".repeat(10_001))).is_err());
        assert!(check_agent_request(&req("do", &"x".repeat(10_000))).is_ok());
        assert_eq!(agent_title("disk full", CLUSTER_TARGET), "disk full");
        assert_eq!(agent_title("brew", "demo-mb"), "brew (demo-mb)");
    }

    /// T3's `t3_thread_read` (activity view) as it answers now: `null` for
    /// an item's title, messageId and createdBy, and for the thread's
    /// activeRunId. The watcher read it as "invalid type: null, expected a
    /// string" and never updated the agent.
    #[test]
    fn thread_reads_take_t3_nulls_as_empty() {
        let raw = json!({
            "thread": {
                "threadId": "mcp:launch:t1",
                "status": "completed",
                "latestRunId": "run:5",
                "activeRunId": null,
                "linkedPullRequest": null,
            },
            "items": [{
                "position": 169,
                "itemId": "turn-item:1",
                "runId": "run:5",
                "messageId": null,
                "createdBy": null,
                "type": "assistant_message",
                "status": "completed",
                "title": null,
                "text": "Done.",
                "textTruncated": false,
                "nextTextOffset": null,
            }, {
                "position": 170,
                "itemId": "turn-item:2",
                "runId": null,
                "type": "checkpoint",
                "status": null,
                "title": null,
                "text": null,
                "textTruncated": null,
            }],
            "nextPosition": 170,
            "hasMore": false,
            "earlierPosition": 168,
        });
        let read: ThreadRead = serde_json::from_value(raw).expect("thread read");
        assert_eq!(read.thread.status, "completed");
        assert_eq!(read.thread.latest_run_id, "run:5");
        assert_eq!(read.items.len(), 2);
        assert_eq!(read.items[0].title, "");
        assert_eq!(read.items[0].text, "Done.");
        assert_eq!(read.items[1].run_id, "");
        assert!(!read.items[1].text_truncated);
        assert_eq!(read.earlier_position, Some(168));
    }

    #[test]
    fn session_reminders_name_the_renewal_that_applies() {
        let cfg = Config::parse(
            r#"{"cluster_machine": "demo-server", "machines": {
                "demo-server": {}, "demo-mb": {}}}"#,
        )
        .expect("config");
        let own = session_expiry_text(&cfg, "demo-mb", "2027-01-16");
        assert!(own.contains("demo-mb renews it itself"), "{own}");
        assert!(own.contains("`prism pair demo-mb`"), "{own}");
        let paired = session_expiry_text(&cfg, "elsewhere", "2027-01-16");
        assert_eq!(
            paired,
            "Prism's T3 session with elsewhere expires on 2027-01-16. To renew it, create a fresh pairing link on elsewhere and run `prism pair elsewhere` in a prism-worker pod. Until then agents cannot start there."
        );
    }

    /// T3's Retry runs a run whose workspace couldn't be prepared again under
    /// its ID: each such failure is told, and so is how the run ends.
    #[tokio::test]
    async fn a_retried_run_is_reported_again_when_it_ends() {
        use crate::testutil::{FakeT3, serve};
        use std::sync::Arc;

        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        let cfg = Arc::new(Config {
            cluster_machine: "demo-server".into(),
            t3_url: format!("{}/mcp", serve(t3.router()).await),
            ..Default::default()
        });
        let hub = T3Hub::new(cfg, Arc::new(|_| Some("t3-token".into())));
        let mut now = 1_800_000_000_i64;
        client
            .save_agent(&AgentRow {
                thread_id: "t1".into(),
                title: "Automations".into(),
                state: "active".into(),
                updated_at: now,
                ..Default::default()
            })
            .await
            .unwrap();
        let state = AgentWatchState::default();
        let mut told = Vec::new();
        for (status, started, completed) in [
            ("failed", None, Some("T1")),
            ("preparing", None, None),
            ("failed", None, Some("T2")),
            ("running", Some("T3"), None),
            ("completed", Some("T3"), Some("T4")),
        ] {
            t3.reads.lock().unwrap().insert(
                "t1".into(),
                json!({
                    "thread": {"status": status, "latestRunId": "run:1"},
                    "recentRuns": [{"runId": "run:1", "startedAt": started, "completedAt": completed}],
                    "items": [],
                }),
            );
            // Seen, settled, reported; later than an idle agent's next check.
            for _ in 0..3 {
                now += IDLE_POLL_SECS;
                state.scan(&client, &hub, &[], now, |_| true).await.unwrap();
            }
            // Posted: a key goes out once.
            for n in client.pending_pushes().await.unwrap() {
                told.push((n.key.clone(), n.state.clone()));
                client.settle_push(&n.key, now).await.unwrap();
            }
        }
        let told: Vec<_> = told.iter().map(|(k, s)| (k.as_str(), s.as_str())).collect();
        assert_eq!(
            told,
            [
                ("agent.finished:t1:run:1:T1", "failed"),
                ("agent.finished:t1:run:1:T2", "failed"),
                ("agent.finished:t1:run:1", "finished"),
            ]
        );
    }

    /// A thread that shows a page (T3's html_render) carries it to the
    /// apps: its step gets the page's title, height and HTML, read once
    /// (its whole text, page by page), and a page over the limit only says so.
    #[tokio::test]
    async fn html_render_steps_carry_their_page_to_the_apps() {
        use crate::html_embeds::{MAX_HTML_BYTES, OK, TOO_LARGE};
        use crate::testutil::{FakeT3, serve};
        use std::sync::Arc;
        use std::sync::atomic::Ordering;

        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        let cfg = Arc::new(Config {
            cluster_machine: "demo-server".into(),
            t3_url: format!("{}/mcp", serve(t3.router()).await),
            ..Default::default()
        });
        let secrets: Secrets = Arc::new(|_| Some("t3-token".into()));
        let hub = T3Hub::new(Arc::clone(&cfg), secrets);
        let now = 1_800_000_000_i64;
        // Two pages, called with inline HTML: one of 30 KB, one over the limit.
        let page = format!(
            "<!doctype html><h1>Chart</h1><p>{}</p>",
            "\"x\" ".repeat(7_500)
        );
        // As T3 writes a tool step (JSON.stringify, `toolName` first).
        let call = |html: &str, title: &str, id: &str| {
            let input = json!({"html": html, "title": title, "height": 420});
            let output = json!({"content": [{"type": "text", "text": json!({
                "htmlRender": {"attachmentId": id, "title": title, "height": 420},
                "message": "Shown to the reader above your reply."
            }).to_string()}]});
            format!(
                "{{\n  \"toolName\": \"mcp__t3-code__html_render\",\n  \"input\": {input},\n  \"output\": {output}\n}}"
            )
        };
        let small = call(&page, "Sales chart", "a-small-html");
        let big = call(&"y".repeat(MAX_HTML_BYTES + 10), "Huge", "a-big-html");
        let cut = |text: &str| text.chars().take(ACTIVITY_TEXT).collect::<String>();
        t3.reads.lock().unwrap().insert(
            "t-html".into(),
            json!({
                "thread": {"status": "running", "latestRunId": "run:1"},
                "items": [
                    {"position": 1, "itemId": "i1", "runId": "run:1", "type": "dynamic_tool",
                     "status": "completed", "title": "Render HTML", "text": cut(&small), "textTruncated": true},
                    {"position": 2, "itemId": "i2", "runId": "run:1", "type": "dynamic_tool",
                     "status": "completed", "title": "Render HTML", "text": cut(&big), "textTruncated": true},
                    {"position": 3, "itemId": "i3", "runId": "run:1", "type": "assistant_message",
                     "status": "completed", "text": "Here it is."},
                ],
                "hasMore": false,
            }),
        );
        {
            let mut texts = t3.item_texts.lock().unwrap();
            texts.insert("t-html\0i1".into(), small.clone());
            texts.insert("t-html\0i2".into(), big);
        }
        client
            .save_agent(&AgentRow {
                thread_id: "t-html".into(),
                client: "demo-server".into(),
                state: "active".into(),
                updated_at: now,
                ..AgentRow::default()
            })
            .await
            .unwrap();
        let state = AgentWatchState::default();
        state.scan(&client, &hub, &[], now, |_| true).await.unwrap();

        let row = client
            .get_agent_activity("t-html")
            .await
            .unwrap()
            .expect("activity");
        let items: Vec<ActivityItem> = serde_json::from_str(&row.items_json).unwrap();
        let shown = items[0].embed.as_ref().expect("the page");
        assert_eq!(
            (shown.title.as_str(), shown.height, shown.state.as_str()),
            ("Sales chart", 420, OK)
        );
        assert_eq!(shown.html, page);
        assert!(
            items[0].text.chars().count() <= ACTIVITY_STEP_TEXT + 1,
            "the step's text stays short"
        );
        let huge = items[1].embed.as_ref().expect("the big page");
        assert_eq!((huge.state.as_str(), huge.html.as_str()), (TOO_LARGE, ""));
        assert!(items[2].embed.is_none(), "an answer has no page");
        let raw: Value = serde_json::from_str(&row.items_json).unwrap();
        assert!(raw[2].get("embed").is_none(), "left out of other items");

        // Read once: the next check takes them from memory.
        let reads = t3.item_reads.load(Ordering::SeqCst);
        assert!(reads >= 3, "the 30 KB page took pages of reads: {reads}");
        state
            .scan(&client, &hub, &[], now + ACTIVE_POLL_SECS, |_| true)
            .await
            .unwrap();
        assert_eq!(t3.item_reads.load(Ordering::SeqCst), reads);
    }

    #[tokio::test]
    async fn unreachable_agent_stays_active_and_done_agents_leave_the_watch_state() {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let cfg = std::sync::Arc::new(Config::parse(r#"{"machines": {}}"#).unwrap());
        let secrets: Secrets = std::sync::Arc::new(|_: &str| None);
        let hub = T3Hub::new(cfg, secrets);
        let state = AgentWatchState::default();
        let now = 1_800_000_000_i64;

        let agent = AgentRow {
            thread_id: "t-unreachable".into(),
            client: "missing-host".into(),
            state: "active".into(),
            updated_at: now,
            ..AgentRow::default()
        };
        client.save_agent(&agent).await.unwrap();

        // A laptop asleep overnight: failures back off in memory, and the
        // agent stays active however long its T3 is away.
        let mut at = now;
        while at < now + 12 * 60 * 60 {
            state.scan(&client, &hub, &[], at, |_| true).await.unwrap();
            let next = state.next_check("t-unreachable");
            assert!(next > at && next - at <= MAX_FAILURE_BACKOFF_SECS);
            at = next;
        }
        let still = client.due_agents(at).await.unwrap();
        assert_eq!(still.len(), 1);
        assert_eq!(still[0].state, "active");
        assert_eq!(still[0].updated_at, now, "failures write nothing");

        // Marked done elsewhere (stopped from the app): the next pass forgets it.
        client
            .save_agent(&AgentRow {
                state: "done".into(),
                updated_at: at,
                ..agent
            })
            .await
            .unwrap();
        state.scan(&client, &hub, &[], at, |_| true).await.unwrap();
        assert!(state.entries.lock().expect("state").is_empty());
    }
}
