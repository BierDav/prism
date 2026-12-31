//! Prism's own agents: start an agent (`agent_requests`), send follow-ups
//! (`agent_messages`), watch active/idle agents (`agents` + `agent_activity` +
//! `agent.finished` push), credential-expiry reminders, and machine/project
//! catalog refresh.

use crate::config::{CLUSTER_TARGET, Config};
use crate::launches::{Prior, Ran, Retries, retry_key};
use crate::magic::{AUTO_CHOICE, Placed, pick_machine, pick_project, project_machine};
use crate::push::Pusher;
use crate::t3::{Launch, LaunchError, Secrets, T3Hub};
use rocky_prism::{
    AGENT_MESSAGE, AGENT_STOP, AgentActivityRow, AgentRow, LaunchRecord, LaunchState, MachineRow,
    Notification, PrismClient, ProjectRow, RequestTable, sha256_hex, truncate,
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
fn check_agent_request(req: &rocky_prism::AgentRequestRow) -> Result<(), String> {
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

/// Claims and launches pending `agent_requests` rows. A request whose
/// launch waits (`crate::launches::Prior::Wait`, an unknown outcome) stays
/// claimed and is tried again after `retries`' backoff, with no write; one
/// waiting for the owner's answer is not even read again until it comes.
#[allow(clippy::too_many_arguments)]
pub async fn run_agent_requests(
    client: &PrismClient,
    cfg: &Config,
    t3: &T3Hub,
    pusher: &Pusher,
    secrets: &Secrets,
    worker: &str,
    now: i64,
    claim_timeout: i64,
    retries: &Retries,
) -> Result<(), String> {
    let mut items = client
        .claimable_agent_requests(now - claim_timeout)
        .await
        .map_err(|e| e.to_string())?;
    // Its own claims that wait (a launch record, or a wait in `retries`),
    // before their claim goes stale: `retries` paces them.
    for own in client
        .held_agent_requests(worker)
        .await
        .map_err(|e| e.to_string())?
    {
        if !items.iter().any(|r| r.request_id == own.request_id)
            && (retries.waiting(&retry_key(RequestTable::AgentRequests, &own.request_id))
                || client
                    .launch_record(RequestTable::AgentRequests, &own.request_id)
                    .await
                    .map_err(|e| e.to_string())?
                    .is_some())
        {
            items.push(own);
        }
    }
    // A leader that hasn't probed every host yet leaves unclaimed requests
    // alone ([`rocky_prism::PrismClient::hosts_unjudged`]).
    let unjudged = client.hosts_unjudged().await.map_err(|e| e.to_string())?;
    for req in items {
        if unjudged && req.claimed_by.is_none() {
            continue;
        }
        let key = retry_key(RequestTable::AgentRequests, &req.request_id);
        if !retries.due(&key, now) {
            continue;
        }
        let record = client
            .launch_record(RequestTable::AgentRequests, &req.request_id)
            .await
            .map_err(|e| e.to_string())?;
        if record
            .as_ref()
            .is_some_and(|r| r.state == LaunchState::Uncertain)
        {
            continue;
        }
        // An older app's stale claim: the owner decides, recorded before it
        // is claimed ([`crate::launches::hold_for_owner`]).
        if record.is_none()
            && let Some(device) = crate::launches::device_claim(req.claimed_by.as_deref())
        {
            let held = LaunchRecord {
                table: "agent_requests".into(),
                request_id: req.request_id.clone(),
                runner: worker.to_string(),
                title: agent_title(req.request_text.trim(), CLUSTER_TARGET),
                started_at: now,
                attempt: 1,
                key: crate::t3::agent_request_key(&req.requested_by, &req.request_id),
                ..LaunchRecord::default()
            };
            let why = crate::launches::hold_for_owner(client, &held, device, now).await;
            eprintln!(
                "prism-worker: agent request {} waits: {why}",
                req.request_id
            );
            retries.wait(&key, now);
            continue;
        }
        // Its own claim, kept while it waited: no new claim to write.
        let own = (record.is_some() || retries.waiting(&key))
            && req.claimed_by.as_deref() == Some(worker);
        if !own
            && !client
                .claim_agent_request(&req.request_id, worker, now, now - claim_timeout)
                .await
                .map_err(|e| e.to_string())?
        {
            continue;
        }
        match process_agent_request(client, cfg, t3, pusher, secrets, worker, now, &req).await? {
            Ran::Done => retries.done(&key),
            Ran::Waiting(why) => {
                eprintln!(
                    "prism-worker: agent request {} waits: {why}",
                    req.request_id
                );
                retries.wait(&key, now);
            }
        }
    }
    Ok(())
}

/// The agent row of a launch, as its runner records it.
#[allow(clippy::too_many_arguments)]
pub(crate) fn launched_agent(
    req: &rocky_prism::AgentRequestRow,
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

/// Saves the launched agent (unless it is there already), finishes the
/// request with its thread and posts "Agent started".
async fn finish_launched(
    client: &PrismClient,
    pusher: &Pusher,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
    agent: AgentRow,
) -> Result<Ran, String> {
    if client
        .get_agent(&agent.thread_id)
        .await
        .map_err(|e| e.to_string())?
        .is_none()
    {
        client.save_agent(&agent).await.map_err(|e| e.to_string())?;
    }
    client
        .finish_agent_request(
            &req.request_id,
            worker,
            now,
            &agent.thread_id,
            &agent.link,
            "",
        )
        .await
        .map_err(|e| e.to_string())?;
    let _ = pusher.deliver(client, &[started(&agent, now)], now).await;
    Ok(Ran::Done)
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
        env => rocky_prism::percent_decode(&env),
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

/// Launches one claimed `agent_requests` row and finishes it: the
/// leader's and a host's. Its launch record comes first
/// (`crate::launches::prior`): a launch that is known is reused, one whose
/// outcome is unknown is looked for and, when it isn't found, left to the
/// owner; it never launches a request again unasked, and every further
/// attempt goes out on the recorded route with the recorded project and
/// arguments. Only one runner of this process launches a request at a time
/// ([`PrismClient::launch_guard`]). [`Ran::Waiting`] leaves it pending.
#[allow(clippy::too_many_arguments)]
pub async fn process_agent_request(
    client: &PrismClient,
    cfg: &Config,
    t3: &T3Hub,
    pusher: &Pusher,
    secrets: &Secrets,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
) -> Result<Ran, String> {
    let Some(_launching) = client.launch_guard(RequestTable::AgentRequests, &req.request_id) else {
        return Ok(Ran::Waiting(
            "another runner of this process launches it".into(),
        ));
    };
    let finished = |launch: Launch, r: LaunchRecord| async move {
        let agent = launched_agent(
            req,
            &launch,
            &r.title,
            &r.machine,
            &r.client,
            &r.environment_id,
            &r.host,
            now,
        );
        finish_launched(client, pusher, worker, now, req, agent).await
    };
    let outcome = match crate::launches::prior(
        client,
        t3,
        RequestTable::AgentRequests,
        &req.request_id,
        now,
    )
    .await?
    {
        Prior::Wait(why) => return Ok(Ran::Waiting(why)),
        Prior::Abandoned(record) => {
            client
                .finish_agent_request(
                    &req.request_id,
                    worker,
                    now,
                    "",
                    "",
                    &crate::launches::declined_error(&record),
                )
                .await
                .map_err(|e| e.to_string())?;
            return Ok(Ran::Done);
        }
        Prior::Launched(launch, r) => return finished(launch, r).await,
        // A record round 2 of P10 step 6 wrote keeps no launch arguments:
        // planned again for its machine and project, then sent as its next
        // attempt.
        // One recorded for an older app's claim names no route either
        // ([`crate::launches::hold_for_owner`]): the request picks it now.
        Prior::Again(record) if record.args.is_null() => {
            let placed = if record.machine.is_empty() {
                match select_target(client, cfg, t3, secrets, worker, now, req).await? {
                    Some((picked, _)) => picked,
                    None => return Ok(Ran::Done),
                }
            } else {
                Placed {
                    machine: record.machine.clone(),
                    project_id: record.project_id.clone(),
                    ..Placed::default()
                }
            };
            match plan_first(t3, client, worker, now, req, &placed).await {
                Ok(planned) => {
                    let from = crate::launches::again_with(&record, planned);
                    crate::launches::launch_again_from(client, t3, &record, &from, worker, now)
                        .await
                }
                Err(err) => Err(err),
            }
        }
        // Its hand-over didn't get through ([`crate::launches::hand_over`]).
        Prior::Again(record) if record.client == record.host && !t3.reaches(&record.client) => {
            client
                .hand_over(
                    RequestTable::AgentRequests,
                    &req.request_id,
                    worker,
                    &record.host,
                )
                .await
                .map_err(|e| e.to_string())?;
            return Ok(Ran::Done);
        }
        Prior::Again(record) => {
            crate::launches::launch_again(client, t3, &record, worker, now).await
        }
        Prior::Fresh => {
            let Some((mut placed, project_id)) =
                select_target(client, cfg, t3, secrets, worker, now, req).await?
            else {
                return Ok(Ran::Done);
            };
            if placed.auto && worker != rocky_prism::host_claim(&placed.machine) {
                let host = client
                    .host_for_target(&placed.machine)
                    .await
                    .map_err(|e| e.to_string())?
                    .filter(|host| client.host_runs_launches(host, now));
                if host.is_some() {
                    return match plan_first(t3, client, worker, now, req, &placed).await {
                        Ok(first) => crate::launches::hand_over(client, first, worker, now)
                            .await
                            .map(|()| Ran::Done),
                        Err(err) => Ok(Ran::Waiting(err.to_string())),
                    };
                }
                if !t3.reaches(&placed.machine) {
                    // Its host can't take it now, so it starts where its project is.
                    placed = project_machine(&project_id);
                }
            }
            if !placed.auto && req.claimed_by.is_none() && !rocky_prism::held_elsewhere(worker) {
                let machine = if placed.machine == CLUSTER_TARGET {
                    &cfg.cluster_machine
                } else {
                    &placed.machine
                };
                if let Some(host) = client
                    .host_for_target(machine)
                    .await
                    .map_err(|e| e.to_string())?
                    && client.host_runs_launches(&host, now)
                {
                    client
                        .handoff_agent_selection(
                            &req.request_id,
                            worker,
                            &host.machine,
                            &placed.machine,
                            &placed.project_id,
                        )
                        .await
                        .map_err(|e| e.to_string())?;
                    return Ok(Ran::Done);
                }
            }
            launch_first(client, t3, worker, now, req, &placed).await
        }
    };
    match outcome {
        Ok((launch, r)) => finished(launch, r).await,
        Err(LaunchError::Failed(err)) => {
            eprintln!(
                "prism-worker: agent launch {} failed: {err}",
                req.request_id
            );
            client
                .finish_agent_request(&req.request_id, worker, now, "", "", &err.for_owner())
                .await
                .map_err(|e| e.to_string())?;
            Ok(Ran::Done)
        }
        Err(err @ (LaunchError::Unknown(_) | LaunchError::Pending(_))) => {
            Ok(Ran::Waiting(err.to_string()))
        }
    }
}

/// Resolves a new request's launch once ([`T3Hub::plan_agent`]) and sends
/// its first attempt, recorded. Without a record, a runner that kept none
/// (an older binary) may have launched it: that thread is looked for first.
/// An older app's stale claim (`device:<name>`) launched without the
/// marker it is looked for by: then the owner decides
/// ([`crate::launches::ask_before_launch`]).
async fn launch_first(
    client: &PrismClient,
    t3: &T3Hub,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
    placed: &Placed,
) -> Result<(Launch, LaunchRecord), LaunchError> {
    let first = plan_first(t3, client, worker, now, req, placed).await?;
    if let Some(since) = crate::t3::retry_since(
        req.requested_at,
        req.claimed_by.as_deref(),
        req.claimed_at,
        worker,
        now,
    ) && let Some(launch) = t3.find_earlier(&first, since).await?
    {
        return Ok((launch, first));
    }
    if let Some(device) = crate::launches::device_claim(req.claimed_by.as_deref()) {
        return Err(crate::launches::ask_before_launch(client, &first, device, now).await);
    }
    t3.launch_recorded(client, None, first, now).await
}

/// A request's first attempt, planned ([`T3Hub::plan_agent`]), not sent.
async fn plan_first(
    t3: &T3Hub,
    client: &PrismClient,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
    placed: &Placed,
) -> Result<LaunchRecord, LaunchError> {
    let model = request_model(client, req).await;
    plan(t3, worker, now, req, placed, model.as_ref()).await
}

/// [`plan_first`] with the model it starts with ([`request_model`]).
pub(crate) async fn plan(
    t3: &T3Hub,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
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

/// The model a request starts with. One that names none starts with the one
/// the owner picked in the apps (`PUT /v1/settings/model`, the `model`
/// setting).
pub(crate) async fn request_model(
    client: &PrismClient,
    req: &rocky_prism::AgentRequestRow,
) -> Option<Value> {
    let model_json = if req.model_json.is_empty() {
        client
            .get_setting(MODEL_SETTING)
            .await
            .ok()
            .flatten()
            .unwrap_or_default()
    } else {
        req.model_json.clone()
    };
    chosen_model(&model_json)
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

/// A new request's machine and project, and the project it was asked for:
/// both as named, or picked for `auto`. None when that failed: the request
/// is finished with the reason.
#[allow(clippy::too_many_arguments)]
async fn select_target(
    client: &PrismClient,
    cfg: &Config,
    t3: &T3Hub,
    secrets: &Secrets,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentRequestRow,
) -> Result<Option<(Placed, String)>, String> {
    // Only an `auto` request needs the projects.
    let catalog = if [&req.project_id, &req.target]
        .iter()
        .any(|v| v.trim().eq_ignore_ascii_case(AUTO_CHOICE))
    {
        client.list_projects().await.map_err(|e| e.to_string())?
    } else {
        Vec::new()
    };
    let model = request_model(client, req).await;
    match place(client, cfg, t3, secrets, now, req, catalog, model.as_ref()).await {
        Ok(placed) => Ok(Some(placed)),
        Err(err) => client
            .finish_agent_request(&req.request_id, worker, now, "", "", &err)
            .await
            .map_err(|e| e.to_string())
            .map(|()| None),
    }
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
    req: &rocky_prism::AgentRequestRow,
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
                rocky_prism::host_project(&p.project_id).is_none_or(|(host, _)| host == machine)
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

/// The agent a request names, on the machine its thread is on now (T3 may
/// have moved the thread since the last scan saw it), and whether T3 is
/// moving it right now.
async fn current_agent(
    client: &PrismClient,
    t3: &T3Hub,
    id: &str,
    now: i64,
) -> Result<(Option<AgentRow>, bool), String> {
    let find = || async { client.get_agent(id).await.map_err(|e| e.to_string()) };
    let Some(agent) = find().await? else {
        return Ok((None, false));
    };
    let (source, via) = t3.thread_route(&agent.host, &agent.client, &agent.environment_id);
    let args = json!({"threadId": agent.thread_id, "limit": 1});
    // A T3 that doesn't answer fails the request itself next.
    let Ok(raw) = t3.call(source, via, "t3_thread_read", args).await else {
        return Ok((Some(agent), false));
    };
    let Ok(ThreadRead { thread, .. }) = serde_json::from_value(raw) else {
        return Ok((Some(agent), false));
    };
    if let Some(moved) = thread.moved_to {
        follow(client, t3, &agent, &moved, now).await?;
        return Ok((find().await?, false));
    }
    Ok((Some(agent), thread.moving))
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

/// Claims and sends pending `agent_messages` follow-ups.
pub async fn run_agent_messages(
    client: &PrismClient,
    t3: &T3Hub,
    worker: &str,
    now: i64,
    claim_timeout: i64,
    event_key: Option<&[u8]>,
) -> Result<(), String> {
    let items = client
        .claimable_agent_messages(now - claim_timeout)
        .await
        .map_err(|e| e.to_string())?;
    for req in items {
        if !client
            .claim_agent_message(&req.request_id, worker, now, now - claim_timeout)
            .await
            .map_err(|e| e.to_string())?
        {
            continue;
        }
        process_agent_message(client, t3, worker, now, &req, event_key).await?;
    }
    Ok(())
}

/// Sends (or stops) one claimed `agent_messages` row and finishes it.
pub async fn process_agent_message(
    client: &PrismClient,
    t3: &T3Hub,
    worker: &str,
    now: i64,
    req: &rocky_prism::AgentMessageRow,
    event_key: Option<&[u8]>,
) -> Result<(), String> {
    let (agent, moving) = current_agent(client, t3, &req.agent_id, now).await?;
    // Only the host of the machine its thread moved to reaches it there.
    if let Some(agent) = &agent
        && rocky_prism::held_elsewhere(worker)
        && !t3.reaches(agent_host(agent))
    {
        return client
            .hand_over(
                RequestTable::AgentMessages,
                &req.request_id,
                worker,
                agent_host(agent),
            )
            .await
            .map_err(|e| e.to_string());
    }
    let err_msg = match send_one_message(client, t3, req, agent, now, event_key).await {
        Ok(()) => String::new(),
        // T3 takes nothing while it moves the thread: sent again, over there.
        Err(e) if moving => return Err(e),
        Err(e) => e,
    };
    client
        .finish_agent_message(&req.request_id, worker, now, &err_msg)
        .await
        .map_err(|e| e.to_string())?;
    if req.kind == AGENT_MESSAGE
        && let Err(err) = client
            .forget_agent_message_attachments(&req.request_id)
            .await
    {
        eprintln!(
            "prism-worker: clearing picture references for {}: {err}",
            req.request_id
        );
    }
    Ok(())
}

async fn send_one_message(
    client: &PrismClient,
    t3: &T3Hub,
    req: &rocky_prism::AgentMessageRow,
    agent: Option<AgentRow>,
    now: i64,
    event_key: Option<&[u8]>,
) -> Result<(), String> {
    if req.kind == AGENT_STOP {
        return stop_agent(t3, req, agent).await;
    }
    let text = req.text.trim();
    if text.is_empty() {
        return Err("Say what the agent should do.".into());
    }
    let Some(agent) = agent else {
        return Err("Agent not found.".into());
    };
    let client_req_id = format!(
        "prism:message:{}",
        sha256_hex(&format!("{}:{}", req.requested_by, req.request_id))
    );
    let (source, via) = t3.thread_route(&agent.host, &agent.client, &agent.environment_id);
    // Pictures were staged on the thread's T3 ahead of the message
    // (`agent_attachments.rs`); only their worker-signed references are in
    // `settings`. Each reference is verified against `agent.thread_id` before
    // unwrapping its raw T3 attachment ID. Unverified references, a thread
    // behind another T3's link, or T3 refusing the references (gone stale,
    // say), sends the text alone with a note that they are missing.
    let attachments = client
        .agent_message_attachments(&req.request_id)
        .await
        .map_err(|e| e.to_string())?;
    let mut note = "";
    // Its references expired unsent (pruned after a day): the pictures are gone.
    if attachments.is_empty()
        && client
            .agent_message_attachments_expired(&req.request_id)
            .await
            .map_err(|e| e.to_string())?
    {
        note = ATTACHMENTS_MISSING;
    }
    if !attachments.is_empty() {
        if via.is_empty() {
            let verified =
                event_key.and_then(|key| verified_attachments(key, &agent.thread_id, &attachments));
            if let Some(refs) = verified {
                match t3
                    .call(
                        source,
                        "",
                        "t3_thread_send_attachments",
                        json!({"threadId": agent.thread_id, "message": text, "attachments": refs}),
                    )
                    .await
                {
                    Ok(_) => return finish_message(client, agent, now).await,
                    // T3 answered and refused: nothing was sent.
                    Err(err @ crate::t3::T3Error::Tool { .. }) => {
                        eprintln!(
                            "prism-worker: T3 refused the pictures for agent {}: {err}",
                            agent.thread_id
                        );
                        note = ATTACHMENTS_MISSING;
                    }
                    // Whether it arrived is unknown, and T3 takes no retry key
                    // for it: the follow-up fails rather than its text go twice.
                    Err(_) => {
                        return Err("T3 could not send this to the agent. Try again later.".into());
                    }
                }
            } else {
                eprintln!(
                    "prism-worker: ignoring unverified picture references for agent {}",
                    agent.thread_id
                );
                note = ATTACHMENTS_MISSING;
            }
        } else {
            note = ATTACHMENTS_MISSING;
        }
    }
    t3.call(
        source,
        via,
        "t3_thread_send",
        json!({
            "threadId": agent.thread_id,
            "message": format!("{text}{note}"),
            "mode": "auto",
            "clientRequestId": client_req_id,
        }),
    )
    .await
    .map_err(|_| "T3 could not send this to the agent. Try again later.".to_string())?;
    finish_message(client, agent, now).await
}

/// `attachments` as T3 takes them: each signed reference checked against
/// the thread it was staged for (`agent_attachments.rs`) and unwrapped.
/// None when one isn't valid.
pub(crate) fn verified_attachments(
    key: &[u8],
    thread_id: &str,
    attachments: &[rocky_prism::MessageAttachment],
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

/// Stops an agent's run through the T3 that launched it (Go's `StopAgent`).
/// An agent that is not running is left alone; the watcher records the
/// outcome when T3 reports it.
async fn stop_agent(
    t3: &T3Hub,
    req: &rocky_prism::AgentMessageRow,
    agent: Option<AgentRow>,
) -> Result<(), String> {
    let Some(agent) = agent else {
        return Err("Agent not found.".into());
    };
    if agent.state != "active" {
        return Ok(());
    }
    let client_req_id = format!(
        "prism:stop:{}",
        sha256_hex(&format!("{}:{}", req.requested_by, req.request_id))
    );
    let (source, via) = t3.thread_route(&agent.host, &agent.client, &agent.environment_id);
    t3.call(
        source,
        via,
        "t3_thread_interrupt",
        json!({
            "threadId": agent.thread_id,
            "stop": true,
            "clientRequestId": client_req_id,
        }),
    )
    .await
    .map_err(|_| "T3 could not stop this agent. Try again later.".to_string())?;
    Ok(())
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
        sessions: &[rocky_prism::T3ClientSessionRow],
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
    session: Option<&rocky_prism::T3ClientSessionRow>,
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
) -> Result<(), rocky_prism::PrismError> {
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

    fn req(task: &str, text: &str) -> rocky_prism::AgentRequestRow {
        rocky_prism::AgentRequestRow {
            task: task.into(),
            request_text: text.into(),
            ..Default::default()
        }
    }

    /// Re-review 1 and 6: a launch whose outcome is unknown (its reply was
    /// lost, or its runner crashed between recording "started" and
    /// "launched") is never launched again by itself. Its next run finds
    /// the thread by its marker and reuses it; when T3 doesn't list it (an
    /// archived thread), the owner is asked and only their yes launches it
    /// again, their no ends it. A T3 that doesn't answer the lookup leaves
    /// it pending, retried with a backoff, and is never a failure.
    #[tokio::test]
    async fn a_launch_that_never_reported_back_is_found_or_left_to_the_owner() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::LaunchState;
        use std::sync::Arc;
        use std::sync::atomic::Ordering::SeqCst;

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
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let retries = Retries::default();
        let now = 1_800_000_000;
        let request = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        CLUSTER_TARGET,
                        "Clean up",
                        "",
                        "",
                        "demo-pixel",
                        now,
                    )
                    .await
                    .unwrap();
            }
        };
        let outcome = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_outcome(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        let record = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .launch_record(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        // Every pass runs with a new hub: a new MCP session, as a restarted
        // or a new runner has, so T3's own dedupe never helps.
        let pass = |at: i64| {
            let (client, cfg, secrets, pusher, retries) =
                (&client, &cfg, &secrets, &pusher, &retries);
            async move {
                let hub = T3Hub::new(Arc::clone(cfg), Arc::clone(secrets));
                run_agent_requests(client, cfg, &hub, pusher, secrets, "w0", at, 300, retries)
                    .await
                    .unwrap();
            }
        };

        // The reply is lost: the request stays pending, its record started.
        t3.lose_launch_reply.store(true, SeqCst);
        request("r1").await;
        pass(now).await;
        assert_eq!(t3.launch_calls(), 1);
        assert!(outcome("r1").await.done_at.is_none());
        assert_eq!(record("r1").await.state, LaunchState::Started);
        assert_eq!(record("r1").await.host, "demo-server");
        t3.lose_launch_reply.store(false, SeqCst);
        // Not tried again before its backoff.
        pass(now + 2).await;
        assert_eq!(t3.thread_lists.load(SeqCst), 0);
        // Then its thread is found and reused: one launch.
        pass(now + 20).await;
        assert_eq!(t3.launch_calls(), 1);
        let done = outcome("r1").await;
        assert_eq!(done.thread_id, "thread-1");
        assert!(done.error.is_empty());
        assert_eq!(record("r1").await.state, LaunchState::Launched);
        assert!(client.get_agent("thread-1").await.unwrap().is_some());

        // A runner that crashed between "started" and "launched", and T3
        // doesn't answer the lookup: pending, nothing written, retried.
        request("r2").await;
        let recorded = LaunchRecord {
            table: "agent_requests".into(),
            request_id: "r2".into(),
            runner: "w-old".into(),
            machine: CLUSTER_TARGET.into(),
            client: "demo-server".into(),
            host: "demo-server".into(),
            title: "Do: Clean up".into(),
            started_at: now,
            attempt: 1,
            key: crate::t3::agent_request_key("demo-pixel", "r2"),
            // Resolved at the first attempt: a project the request no
            // longer resolves to (it names none: scratch).
            args: json!({"title": "Do: Clean up", "message": "recorded prompt", "projectId": "project-recorded"}),
            ..LaunchRecord::default()
        };
        assert!(matches!(
            client.advance_launch(None, &recorded, now).await.unwrap(),
            rocky_prism::Advance::Done(_)
        ));
        t3.list_down.store(true, SeqCst);
        pass(now + 30).await;
        // Retrying writes nothing: no claim, no record, no question.
        let (settings, row) = (client.list_settings().await.unwrap(), outcome("r2").await);
        pass(now + 300).await;
        assert_eq!(client.list_settings().await.unwrap(), settings);
        assert_eq!(outcome("r2").await, row);
        assert!(outcome("r2").await.done_at.is_none());
        assert!(outcome("r2").await.error.is_empty());
        assert_eq!(record("r2").await.state, LaunchState::Started);
        assert!(client.list_open_questions().await.unwrap().is_empty());
        assert_eq!(t3.launch_calls(), 1);

        // T3 answers and has no such thread: the owner is asked, once, and
        // nothing is launched while the question is open.
        t3.list_down.store(false, SeqCst);
        pass(now + 600).await;
        let questions = client.list_open_questions().await.unwrap();
        assert_eq!(questions.len(), 1);
        assert_eq!(
            questions[0].question_id,
            "prism.relaunch.agent_requests.r2.1"
        );
        assert!(
            questions[0].payload.contains("demo-server"),
            "{}",
            questions[0].payload
        );
        assert_eq!(record("r2").await.state, LaunchState::Uncertain);
        // Waiting for the owner writes nothing either.
        let (settings, row) = (client.list_settings().await.unwrap(), outcome("r2").await);
        for t in [now + 900, now + 1200, now + 3600] {
            pass(t).await;
        }
        assert_eq!(client.list_settings().await.unwrap(), settings);
        assert_eq!(outcome("r2").await, row);
        assert_eq!(t3.launch_calls(), 1);
        assert!(outcome("r2").await.done_at.is_none());
        assert_eq!(client.list_open_questions().await.unwrap().len(), 1);
        // Their yes launches it again, once, on the recorded T3.
        client
            .answer_relaunch("prism.relaunch.agent_requests.r2.1", true, now + 3600)
            .await
            .unwrap();
        pass(now + 7200).await;
        assert_eq!(t3.launch_calls(), 2);
        assert!(!outcome("r2").await.thread_id.is_empty());
        assert_eq!(record("r2").await.attempt, 2);
        assert_eq!(record("r2").await.state, LaunchState::Launched);
        // Re-review 5: the recorded project and arguments, under a key and
        // marker of its own, so neither T3's dedupe nor a lookup takes the
        // first attempt's thread for it.
        let again = t3.launches.lock().unwrap()[1].clone();
        let key2 = format!("{}:attempt-2", recorded.key);
        assert_eq!(again["projectId"], "project-recorded", "{again}");
        assert!(again.get("scratch").is_none(), "{again}");
        assert_eq!(again["clientRequestId"], key2.as_str());
        let message = again["message"].as_str().unwrap();
        assert!(message.starts_with("recorded prompt\n"), "{message}");
        assert!(
            message
                .lines()
                .any(|l| l == crate::t3::request_marker(&key2)),
            "{message}"
        );

        // A lost reply of a thread T3 then doesn't list (archived): asked,
        // and their no ends the request without a launch.
        t3.lose_launch_reply.store(true, SeqCst);
        t3.hide_new_threads.store(true, SeqCst);
        request("r3").await;
        pass(now + 7300).await;
        assert_eq!(t3.launch_calls(), 3);
        t3.lose_launch_reply.store(false, SeqCst);
        pass(now + 7400).await;
        assert_eq!(record("r3").await.state, LaunchState::Uncertain);
        client
            .answer_relaunch("prism.relaunch.agent_requests.r3.1", false, now + 7500)
            .await
            .unwrap();
        pass(now + 7600).await;
        let ended = outcome("r3").await;
        assert!(ended.done_at.is_some());
        assert!(
            ended.error.contains("Not launched again"),
            "{}",
            ended.error
        );
        assert_eq!(t3.launch_calls(), 3);
    }

    /// Round-3 finding 4: a proxy's 408 (or 499) can come after T3 ran the
    /// launch. It is an unknown outcome, never "unsent": the next run looks
    /// for the thread and, when T3 doesn't list it, asks the owner instead
    /// of launching a second thread unasked.
    #[tokio::test]
    async fn a_launch_answered_408_is_never_sent_again_unasked() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::LaunchState;
        use std::sync::Arc;
        use std::sync::atomic::Ordering::SeqCst;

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
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let retries = Retries::default();
        let now = 1_800_000_000;
        let pass = |at: i64| {
            let (client, cfg, secrets, pusher, retries) =
                (&client, &cfg, &secrets, &pusher, &retries);
            async move {
                let hub = T3Hub::new(Arc::clone(cfg), Arc::clone(secrets));
                run_agent_requests(client, cfg, &hub, pusher, secrets, "w0", at, 300, retries)
                    .await
                    .unwrap();
            }
        };
        let request = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        CLUSTER_TARGET,
                        "Clean up",
                        "",
                        "",
                        "demo-pixel",
                        now,
                    )
                    .await
                    .unwrap();
            }
        };
        let outcome = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_outcome(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        let record = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .launch_record(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        let _ = outcome;
        for (id, status) in [("r1", 408_u16), ("r2", 499)] {
            request(id).await;
            let calls = t3.launch_calls();
            // T3 runs the launch (a thread it then doesn't list, so the
            // lookup can't find it); the proxy answers `status`.
            t3.hide_new_threads.store(true, SeqCst);
            t3.launch_reply_status.store(status, SeqCst);
            pass(now).await;
            t3.launch_reply_status.store(0, SeqCst);
            assert_eq!(t3.launch_calls(), calls + 1);
            assert_ne!(record(id).await.state, LaunchState::Unsent, "{status}");
            for at in [now + 60, now + 600, now + 3600] {
                retries.done(&retry_key(RequestTable::AgentRequests, id));
                pass(at).await;
            }
            assert_eq!(
                t3.launch_calls(),
                calls + 1,
                "{status}: launched again unasked"
            );
            assert_eq!(record(id).await.state, LaunchState::Uncertain, "{status}");
            let question = format!("prism.relaunch.agent_requests.{id}.1");
            assert!(
                client
                    .list_open_questions()
                    .await
                    .unwrap()
                    .iter()
                    .any(|q| q.question_id == question),
                "{status}: the owner is asked"
            );
        }
    }

    /// Round-3 finding 1: an older app launched without the marker a
    /// thread is looked for by, so a stale `device:` claim is never
    /// launched again unasked: the owner decides. A record round 2 kept
    /// under the request's one key is read: its thread is reused, and an
    /// owner's yes it recorded (no arguments kept) launches once.
    #[tokio::test]
    async fn legacy_takeovers_never_launch_a_second_thread_unasked() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::LaunchState;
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
        let secrets: Secrets = Arc::new(|_| Some("t3-token".into()));
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let retries = Retries::default();
        let now = 1_800_000_000;
        let pass = |at: i64| {
            let (client, cfg, secrets, pusher, retries) =
                (&client, &cfg, &secrets, &pusher, &retries);
            async move {
                let hub = T3Hub::new(Arc::clone(cfg), Arc::clone(secrets));
                run_agent_requests(client, cfg, &hub, pusher, secrets, "w0", at, 300, retries)
                    .await
                    .unwrap();
            }
        };
        let request = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        CLUSTER_TARGET,
                        "Clean up",
                        "",
                        "",
                        "demo-pixel",
                        now,
                    )
                    .await
                    .unwrap();
            }
        };
        let outcome = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_outcome(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        let record = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .launch_record(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };

        // An older app on the phone claimed d1 and went quiet.
        request("d1").await;
        assert!(
            client
                .claim_agent_request("d1", "device:demo-phone", now, now - 300)
                .await
                .unwrap()
        );
        // The first pass finds T3 down: the owner is still asked, before
        // the claim that would forget the phone held it. A restart (no
        // backoff in memory) then finds the question, never a fresh launch.
        {
            let dead = Arc::new(Config {
                cluster_machine: "demo-server".into(),
                t3_url: "http://127.0.0.1:9/mcp".into(),
                ..Default::default()
            });
            let hub = T3Hub::new(Arc::clone(&dead), Arc::clone(&secrets));
            run_agent_requests(
                &client,
                &dead,
                &hub,
                &pusher,
                &secrets,
                "w0",
                now + 390,
                300,
                &Retries::default(),
            )
            .await
            .unwrap();
        }
        assert_eq!(record("d1").await.state, LaunchState::Uncertain);
        pass(now + 400).await;
        assert_eq!(t3.launch_calls(), 0, "nothing launched unasked");
        assert!(outcome("d1").await.done_at.is_none());
        assert_eq!(record("d1").await.state, LaunchState::Uncertain);
        let questions = client.list_open_questions().await.unwrap();
        assert_eq!(questions.len(), 1);
        assert_eq!(
            questions[0].question_id,
            "prism.relaunch.agent_requests.d1.1"
        );
        assert!(
            questions[0].payload.contains("demo-phone"),
            "{}",
            questions[0].payload
        );
        pass(now + 800).await;
        assert_eq!(t3.launch_calls(), 0);
        // Their yes launches it, once.
        client
            .answer_relaunch("prism.relaunch.agent_requests.d1.1", true, now + 900)
            .await
            .unwrap();
        pass(now + 1200).await;
        assert_eq!(t3.launch_calls(), 1);
        assert!(!outcome("d1").await.thread_id.is_empty());
        assert_eq!(record("d1").await.attempt, 2);

        // Round 2 launched l1 and recorded it under the request's one key;
        // this runner restarted since.
        request("l1").await;
        assert!(
            client
                .claim_agent_request("l1", "w0", now, now - 300)
                .await
                .unwrap()
        );
        client
            .set_setting(
                "prism.launch.agent_requests.l1",
                &json!({
                    "table": "agent_requests", "requestId": "l1", "state": "launched",
                    "runner": "host:demo-mb", "machine": "cluster", "client": "demo-server",
                    "host": "demo-server", "startedAt": now, "attempt": 1,
                    "threadId": "t-legacy", "link": "t3-thread://v2/env/t-legacy",
                })
                .to_string(),
                now,
            )
            .await
            .unwrap();
        pass(now + 1300).await;
        let done = outcome("l1").await;
        assert_eq!(done.thread_id, "t-legacy", "the recorded thread is reused");
        assert!(done.error.is_empty(), "{}", done.error);
        assert_eq!(t3.launch_calls(), 1);

        // Round 2 recorded the owner's yes for l2, with no arguments.
        request("l2").await;
        assert!(
            client
                .claim_agent_request("l2", "w0", now, now - 300)
                .await
                .unwrap()
        );
        client
            .set_setting(
                "prism.launch.agent_requests.l2",
                &json!({
                    "table": "agent_requests", "requestId": "l2", "state": "relaunch",
                    "runner": "host:demo-mb", "machine": "cluster", "client": "demo-server",
                    "host": "demo-server", "title": "Clean up", "startedAt": now,
                    "attempt": 1,
                })
                .to_string(),
                now,
            )
            .await
            .unwrap();
        pass(now + 1400).await;
        assert_eq!(t3.launch_calls(), 2);
        let again = t3.launches.lock().unwrap()[1].clone();
        let message = again["message"].as_str().unwrap();
        assert!(message.contains("Clean up"), "{again}");
        assert_eq!(record("l2").await.attempt, 2);
        assert_eq!(record("l2").await.state, LaunchState::Launched);
        assert!(!outcome("l2").await.thread_id.is_empty());
        pass(now + 1500).await;
        assert_eq!(t3.launch_calls(), 2);
    }

    /// One request run twice at once on one replica (the leader's pass and
    /// a retry, or a host's) launches once: the in-process guard keeps the
    /// second out while the first runs, and a runner that read "no record"
    /// before another recorded its start loses the compare-and-set and
    /// launches nothing.
    #[tokio::test]
    async fn concurrent_runs_of_one_request_on_one_replica_launch_once() {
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
        let secrets: Secrets = Arc::new(|_| Some("t3-token".into()));
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let now = 1_800_000_000;
        client
            .request_agent(
                "r1",
                "do",
                CLUSTER_TARGET,
                "Clean up",
                "",
                "",
                "demo-pixel",
                now,
            )
            .await
            .unwrap();
        assert!(
            client
                .claim_agent_request("r1", "w0", now, now - 300)
                .await
                .unwrap()
        );
        let req = client
            .held_agent_requests("w0")
            .await
            .unwrap()
            .into_iter()
            .find(|r| r.request_id == "r1")
            .unwrap();
        // Two hubs: two MCP sessions, so T3's own dedupe never helps.
        let (hub1, hub2) = (
            T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets)),
            T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets)),
        );
        let (a, b) = tokio::join!(
            process_agent_request(&client, &cfg, &hub1, &pusher, &secrets, "w0", now, &req),
            process_agent_request(&client, &cfg, &hub2, &pusher, &secrets, "w0", now, &req),
        );
        let mut ran = [a.unwrap(), b.unwrap()];
        ran.sort_by_key(|r| matches!(r, Ran::Waiting(_)));
        assert_eq!(ran[0], Ran::Done);
        assert!(matches!(ran[1], Ran::Waiting(_)), "{:?}", ran[1]);
        assert_eq!(t3.launch_calls(), 1);
        // The record is there now: a runner that read none loses.
        let mut stale = hub2
            .plan_agent(&Placed::default(), "Do: Clean up", "x", "k", None)
            .await
            .unwrap();
        stale.table = "agent_requests".into();
        stale.request_id = "r1".into();
        assert!(matches!(
            hub2.launch_recorded(&client, None, stale, now).await,
            Err(LaunchError::Pending(_))
        ));
        assert_eq!(t3.launch_calls(), 1);
        // And a later run reuses the thread.
        assert_eq!(
            process_agent_request(&client, &cfg, &hub2, &pusher, &secrets, "w0", now + 1, &req)
                .await
                .unwrap(),
            Ran::Done
        );
        assert_eq!(t3.launch_calls(), 1);
    }

    /// Re-review 6: T3's failures keep their code. Only a refusal ends a
    /// request; a failure that may pass (`orchestration_error`, no code)
    /// leaves it pending and tried again, before the launch (nothing
    /// written) and on it (its outcome unknown, so it is looked for); and a
    /// thread T3 fails to read is no thread "not found".
    #[tokio::test]
    async fn only_a_refusal_ends_a_request_and_other_t3_failures_are_retried() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::LaunchState;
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
        let secrets: Secrets = Arc::new(|_| Some("t3-token".into()));
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let retries = Retries::default();
        let hub = T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets));
        let now = 1_800_000_000;
        let fail = |tool: &str, code: &str| {
            t3.failing_tools.lock().unwrap().insert(
                tool.to_string(),
                (code.to_string(), format!("{tool} failed")),
            );
        };
        let heal = || t3.failing_tools.lock().unwrap().clear();
        let outcome = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_outcome(RequestTable::AgentRequests, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        let pass = |at: i64| {
            let (client, cfg, hub, secrets, pusher, retries) =
                (&client, &cfg, &hub, &secrets, &pusher, &retries);
            async move {
                run_agent_requests(client, cfg, hub, pusher, secrets, "w0", at, 300, retries)
                    .await
                    .unwrap();
            }
        };
        let request = |id: &'static str, at: i64| {
            let client = &client;
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        CLUSTER_TARGET,
                        "Clean up",
                        "",
                        "",
                        "demo-pixel",
                        at,
                    )
                    .await
                    .unwrap();
            }
        };

        // Before the launch: pending, no record, nothing but the claim.
        request("r1", now).await;
        fail("orchestrator_capabilities", "orchestration_error");
        pass(now).await;
        let r1 = outcome("r1").await;
        assert!(r1.done_at.is_none() && r1.error.is_empty(), "{r1:?}");
        assert!(
            client
                .launch_record(RequestTable::AgentRequests, "r1")
                .await
                .unwrap()
                .is_none()
        );
        let settings = client.list_settings().await.unwrap();
        pass(now + 10).await;
        assert_eq!(client.list_settings().await.unwrap(), settings);
        assert_eq!(outcome("r1").await, r1);
        assert_eq!(t3.launch_calls(), 0);
        // T3 is fine again: launched once.
        heal();
        pass(now + 30).await;
        assert_eq!(t3.launch_calls(), 1);
        assert!(outcome("r1").await.done_at.is_some());
        assert!(outcome("r1").await.error.is_empty());

        // On the launch: its outcome is unknown, so the request waits and
        // its next run looks for the thread; a read T3 fails is no "not
        // found", so nobody is asked yet.
        request("r2", now + 40).await;
        fail("t3_thread_launch", "orchestration_error");
        pass(now + 40).await;
        let r2 = outcome("r2").await;
        assert!(r2.done_at.is_none() && r2.error.is_empty(), "{r2:?}");
        assert_eq!(
            client
                .launch_record(RequestTable::AgentRequests, "r2")
                .await
                .unwrap()
                .unwrap()
                .state,
            LaunchState::Started
        );
        heal();
        fail("t3_thread_read", "orchestration_error");
        pass(now + 100).await;
        assert!(outcome("r2").await.done_at.is_none());
        assert!(client.list_open_questions().await.unwrap().is_empty());
        // T3 reads again and has no such thread: the owner decides.
        heal();
        pass(now + 200).await;
        assert_eq!(client.list_open_questions().await.unwrap().len(), 1);
        assert!(outcome("r2").await.done_at.is_none());

        // A refusal ends the request with T3's reason.
        request("r3", now + 300).await;
        fail("t3_thread_launch", "capability_denied");
        pass(now + 300).await;
        let r3 = outcome("r3").await;
        assert!(r3.done_at.is_some(), "{r3:?}");
        assert!(!r3.error.is_empty());
        assert_eq!(t3.launch_calls(), 1);
    }

    #[tokio::test]
    async fn assistant_starts_agents_in_the_requested_project_or_scratch() {
        use crate::magic::DEFAULT_PROJECT;
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::{RequestTable, T3SessionRow};
        use std::sync::Arc;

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
        let pusher = Pusher::new("", "", Arc::clone(&secrets));
        let now = 1_800_000_000;
        let profile = r#"{"instanceId":"placement","model":"coding"}"#;
        let request = |id: &'static str, target: &'static str, project: &'static str| {
            let client = &client;
            async move {
                client
                    .request_agent(
                        id,
                        "do",
                        target,
                        "Read the README",
                        profile,
                        project,
                        "demo-pixel",
                        now,
                    )
                    .await
                    .unwrap();
            }
        };
        // The Mac's launch first, on its own: each fake T3 numbers its
        // threads from thread-1, so a cluster launch would reuse its ID.
        request("host", AUTO_CHOICE, "host:demo-mb/project-on-mac").await;
        run_agent_requests(
            &client,
            &cfg,
            &hub,
            &pusher,
            &secrets,
            "w0",
            now,
            300,
            &Default::default(),
        )
        .await
        .unwrap();
        let named = client
            .request_outcome(RequestTable::AgentRequests, "host")
            .await
            .unwrap()
            .unwrap();
        let agent = client.get_agent(&named.thread_id).await.unwrap().unwrap();
        assert_eq!(agent.host, "demo-mb");
        // T3 picks the Mac for a repository's agent, which keeps its worktree.
        *cluster.place.lock().unwrap() = Some(json!({
            "environmentId": "env-mb", "label": "demo-mb",
            "projectId": "project-on-mac", "autoPlaced": true,
        }));
        request(
            "auto-repo",
            AUTO_CHOICE,
            "repo:gitea.example.org/x/selfhosted-platform",
        )
        .await;
        for (id, target, project) in [
            ("scratch", CLUSTER_TARGET, ""),
            ("configured", CLUSTER_TARGET, DEFAULT_PROJECT),
            (
                "repo",
                CLUSTER_TARGET,
                "repo:gitea.example.org/x/selfhosted-platform",
            ),
            ("wrong-host", CLUSTER_TARGET, "host:demo-mb/project-on-mac"),
        ] {
            request(id, target, project).await;
        }
        run_agent_requests(
            &client,
            &cfg,
            &hub,
            &pusher,
            &secrets,
            "w0",
            now,
            300,
            &Default::default(),
        )
        .await
        .unwrap();
        {
            let mac_calls = mac.launches.lock().unwrap();
            assert_eq!(mac_calls.len(), 2);
            assert_eq!(mac_calls[1]["projectId"], "project-on-mac");
            assert_eq!(mac_calls[1]["workspaceStrategy"]["type"], "worktree");
            assert_eq!(mac_calls[0]["projectId"], "project-on-mac");
            assert_eq!(mac_calls[0]["placementProfile"], "coding");
            let cluster_calls = cluster.launches.lock().unwrap();
            assert_eq!(cluster_calls.len(), 3);
            assert_eq!(
                cluster_calls
                    .iter()
                    .filter(|c| c["scratch"] == true)
                    .count(),
                1
            );
            assert_eq!(
                cluster_calls
                    .iter()
                    .filter(|c| c["projectId"] == "project-platform")
                    .count(),
                2
            );
        }
        let refused = client
            .request_outcome(RequestTable::AgentRequests, "wrong-host")
            .await
            .unwrap()
            .unwrap();
        assert!(
            refused.error.contains("project is on demo-mb"),
            "{}",
            refused.error
        );

        // With Auto off in T3 it stays on the cluster's machine, as isolated.
        *cluster.place.lock().unwrap() = Some(json!({
            "environmentId": "env", "label": "demo-server",
            "projectId": "project-platform", "autoPlaced": false,
        }));
        request(
            "auto-off",
            AUTO_CHOICE,
            "repo:gitea.example.org/x/selfhosted-platform",
        )
        .await;
        run_agent_requests(
            &client,
            &cfg,
            &hub,
            &pusher,
            &secrets,
            "w0",
            now,
            300,
            &Default::default(),
        )
        .await
        .unwrap();
        let cluster_calls = cluster.launches.lock().unwrap();
        let last = cluster_calls.last().unwrap();
        assert_eq!(cluster_calls.len(), 4);
        assert_eq!(last["workspaceStrategy"]["type"], "worktree", "{last}");
        assert!(last.get("autoPlaced").is_none(), "{last}");
    }

    #[tokio::test]
    async fn a_stop_request_interrupts_a_running_agent_through_its_t3() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        let url = serve(t3.router()).await;
        let cfg = std::sync::Arc::new(
            Config::parse(
                &json!({"cluster_machine": "demo-server",
                        "machines": {"demo-server": {"t3_url": url}}})
                .to_string(),
            )
            .unwrap(),
        );
        let secrets: Secrets = std::sync::Arc::new(|name: &str| {
            (name == "T3_ACCESS_TOKEN").then(|| "t3-token".to_string())
        });
        let hub = T3Hub::new(cfg, secrets);
        let now = 1_800_000_000;
        for (thread, state) in [("t-run", "active"), ("t-idle", "idle")] {
            client
                .save_agent(&AgentRow {
                    thread_id: thread.into(),
                    client: "demo-server".into(),
                    state: state.into(),
                    ..AgentRow::default()
                })
                .await
                .unwrap();
        }
        for (request, thread) in [("s1", "t-run"), ("s2", "t-idle"), ("s3", "t-gone")] {
            client
                .request_agent_stop(request, thread, "demo-pixel", now)
                .await
                .unwrap();
        }
        run_agent_messages(&client, &hub, "w0", now, 300, None)
            .await
            .unwrap();
        let interrupts = t3.interrupts.lock().unwrap().clone();
        assert_eq!(interrupts.len(), 1, "{interrupts:?}");
        assert_eq!(interrupts[0]["threadId"], "t-run");
        assert_eq!(interrupts[0]["stop"], true);
        let outcome = |id: &'static str| {
            let client = &client;
            async move {
                client
                    .request_outcome(rocky_prism::RequestTable::AgentMessages, id)
                    .await
                    .unwrap()
                    .unwrap()
            }
        };
        assert_eq!(outcome("s1").await.error, "");
        assert_eq!(outcome("s2").await.error, "");
        assert_eq!(outcome("s3").await.error, "Agent not found.");
        assert!(outcome("s1").await.done_at.is_some());

        // A placement profile picked as the model launches in that profile.
        let planned = hub
            .plan_agent(
                &Placed::default(),
                "x",
                "x",
                "k1",
                Some(&json!({"instanceId": "placement", "model": "coding"})),
            )
            .await
            .unwrap();
        hub.launch_unrecorded(&planned).await.unwrap();
        let launch = t3.launches.lock().unwrap()[0].clone();
        assert_eq!(launch["placementProfile"], "coding");
        assert!(launch.get("modelSelection").is_none(), "{launch}");
    }

    /// A follow-up's pictures, staged on the thread's T3 ahead of it, go
    /// with its text as one T3 message (`t3_thread_send_attachments`), and
    /// their references leave `settings`. T3 refusing them, or a thread
    /// behind another T3's link, sends the text alone, saying they are
    /// missing.
    #[tokio::test]
    async fn a_follow_up_sends_its_pictures_as_t3_attachments() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::MessageAttachment;
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let t3 = FakeT3::default();
        let url = serve(t3.router()).await;
        let cfg = std::sync::Arc::new(
            Config::parse(
                &json!({"cluster_machine": "demo-server",
                        "machines": {"demo-server": {"t3_url": url}}})
                .to_string(),
            )
            .unwrap(),
        );
        let secrets: Secrets = std::sync::Arc::new(|name: &str| {
            (name == "T3_ACCESS_TOKEN").then(|| "t3-token".to_string())
        });
        let hub = T3Hub::new(cfg, secrets);
        let now = 1_800_000_000;
        for (thread, via) in [("t-direct", ""), ("t-linked", "env-other")] {
            client
                .save_agent(&AgentRow {
                    thread_id: thread.into(),
                    client: "demo-server".into(),
                    environment_id: via.into(),
                    state: "idle".into(),
                    ..AgentRow::default()
                })
                .await
                .unwrap();
        }
        let event_key: &[u8] = b"test-event-key-at-least-32-bytes!";
        let signed_id =
            crate::auth::sign_attachment_ref(event_key, "t-direct", "pending-7").unwrap();
        let shot = MessageAttachment {
            id: signed_id,
            name: "screen.jpg".into(),
            mime_type: "image/jpeg".into(),
            size_bytes: 10,
            kind: String::new(),
        };
        let send = |request: &'static str, thread: &'static str, item: MessageAttachment| {
            let client = &client;
            async move {
                client
                    .request_agent_message_with(
                        request,
                        thread,
                        "what is this?",
                        &[item],
                        "demo-pixel",
                        now,
                    )
                    .await
                    .unwrap();
            }
        };
        send("m1", "t-direct", shot.clone()).await;
        assert_eq!(
            client.agent_message_attachments("m1").await.unwrap(),
            vec![shot.clone()]
        );
        client
            .request_agent_message_with(
                "m1",
                "t-direct",
                "what is this?",
                &[MessageAttachment {
                    id: "retry".into(),
                    ..shot.clone()
                }],
                "demo-pixel",
                now,
            )
            .await
            .unwrap();
        assert_eq!(
            client.agent_message_attachments("m1").await.unwrap(),
            vec![shot.clone()]
        );
        run_agent_messages(&client, &hub, "w0", now, 300, Some(event_key))
            .await
            .unwrap();
        let sends = std::mem::take(&mut *t3.sends.lock().unwrap());
        assert_eq!(sends.len(), 1, "{sends:?}");
        assert_eq!(sends[0].0, "t3_thread_send_attachments");
        assert_eq!(sends[0].1["threadId"], "t-direct");
        assert_eq!(sends[0].1["message"], "what is this?");
        assert_eq!(
            sends[0].1["attachments"],
            json!([{"type": "image", "id": "pending-7", "name": "screen.jpg",
                    "mimeType": "image/jpeg", "sizeBytes": 10}])
        );
        assert!(
            client
                .agent_message_attachments("m1")
                .await
                .unwrap()
                .is_empty()
        );
        send("m1", "t-direct", shot.clone()).await;
        assert!(
            client
                .agent_message_attachments("m1")
                .await
                .unwrap()
                .is_empty()
        );

        // T3 refuses the references: the text goes, the pictures are said missing.
        t3.failing_tools.lock().unwrap().insert(
            "t3_thread_send_attachments".into(),
            (
                "attachment_not_found".into(),
                "Attachment not found.".into(),
            ),
        );
        send("m2", "t-direct", shot.clone()).await;
        // Linked through another T3: the references aren't offered to it.
        send(
            "m3",
            "t-linked",
            MessageAttachment {
                id: crate::auth::sign_attachment_ref(event_key, "t-linked", "pending-7").unwrap(),
                ..shot.clone()
            },
        )
        .await;
        run_agent_messages(&client, &hub, "w0", now, 300, Some(event_key))
            .await
            .unwrap();
        let sends = std::mem::take(&mut *t3.sends.lock().unwrap());
        assert_eq!(sends.len(), 2, "{sends:?}");
        for (tool, args) in &sends {
            assert_eq!(tool, "t3_thread_send");
            let message = args["message"].as_str().unwrap();
            assert!(message.starts_with("what is this?\n\n("), "{message}");
            assert!(message.contains("could not be attached"), "{message}");
        }
        let linked: Vec<_> = sends
            .iter()
            .filter(|(_, a)| a["threadId"] == "t-linked")
            .collect();
        assert_eq!(linked.len(), 1);
        assert_eq!(linked[0].1["environmentId"], "env-other");

        // Unsigned/forged refs and refs signed for a different agent are
        // rejected before reaching T3 and fall back to text with the missing note.
        t3.failing_tools
            .lock()
            .unwrap()
            .remove("t3_thread_send_attachments");
        send(
            "m4",
            "t-direct",
            MessageAttachment {
                id: "pending-7".into(),
                ..shot.clone()
            },
        )
        .await;
        send(
            "m5",
            "t-direct",
            MessageAttachment {
                id: crate::auth::sign_attachment_ref(event_key, "t-other", "pending-7").unwrap(),
                ..shot.clone()
            },
        )
        .await;
        run_agent_messages(&client, &hub, "w0", now, 300, Some(event_key))
            .await
            .unwrap();
        let sends = std::mem::take(&mut *t3.sends.lock().unwrap());
        assert_eq!(sends.len(), 2, "{sends:?}");
        for (tool, args) in &sends {
            assert_eq!(tool, "t3_thread_send");
            assert!(
                args["message"]
                    .as_str()
                    .unwrap()
                    .contains("could not be attached"),
                "{args}"
            );
        }

        // Without an event key, refs cannot be verified and fall back too.
        send("m6", "t-direct", shot.clone()).await;
        run_agent_messages(&client, &hub, "w0", now, 300, None)
            .await
            .unwrap();
        let sends = std::mem::take(&mut *t3.sends.lock().unwrap());
        assert_eq!(sends.len(), 1, "{sends:?}");
        assert_eq!(sends[0].0, "t3_thread_send");
        assert!(
            sends[0].1["message"]
                .as_str()
                .unwrap()
                .contains("could not be attached")
        );

        // Refs that expired unsent (pruned after a day) leave the note too.
        send("m7", "t-direct", shot.clone()).await;
        assert_eq!(
            client
                .prune_message_attachments(now + 1, now)
                .await
                .unwrap(),
            1
        );
        run_agent_messages(&client, &hub, "w0", now, 300, Some(event_key))
            .await
            .unwrap();
        let sends = std::mem::take(&mut *t3.sends.lock().unwrap());
        assert_eq!(sends.len(), 1, "{sends:?}");
        assert_eq!(sends[0].0, "t3_thread_send");
        assert!(
            sends[0].1["message"]
                .as_str()
                .unwrap()
                .contains("could not be attached"),
            "{sends:?}"
        );
        assert!(
            !client
                .agent_message_attachments_expired("m7")
                .await
                .unwrap()
        );

        for id in ["m1", "m2", "m3", "m4", "m5", "m6", "m7"] {
            let outcome = client
                .request_outcome(rocky_prism::RequestTable::AgentMessages, id)
                .await
                .unwrap()
                .unwrap();
            assert_eq!(outcome.error, "", "{id}");
            assert!(
                client
                    .agent_message_attachments(id)
                    .await
                    .unwrap()
                    .is_empty(),
                "{id}"
            );
        }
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
