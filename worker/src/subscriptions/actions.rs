//! What the leader does with the actions subscriptions propose
//! (docs/automations.md, rocky-prism/src/subscription_actions.rs): it calls
//! the tool, or rings, once the owner approved an action or allowed its
//! scope, never twice and never late; and the dry run's preview and fixtures.

use super::gateway::{self, CallError};
use super::runtime::{FetchRequest, FetchResponse, Host, RunOutput};
use crate::leader::LeaderWork;
use crate::run_records::{RunLog, RunTracker};
use rocky_prism::{
    ACTION_APPLIED, ACTION_APPLYING, ACTION_APPROVED, ACTION_EXPIRED, ACTION_FAILED, ACTION_NOTIFY,
    ACTION_PENDING, ACTION_RING, ACTION_UNKNOWN, ACTION_WITHDRAWN, Access, ActionWrite,
    NOTIFY_KEY_PREFIX, SubscriptionActionRow, SubscriptionEventRow, SubscriptionRow,
    URGENCY_NORMAL, URGENCY_RING, URGENCY_SILENT, URGENCY_URGENT, plan_actions, retry_unavailable,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};
use std::time::Instant;

/// How many tool calls go at once.
const PARALLEL: usize = 4;
/// A call claimed this long ago ended with its leader: nobody knows how.
const APPLY_TIMEOUT_SECS: i64 = 3 * 60;
/// How long after a call that never left the leader it is tried again.
const RETRY_SECS: i64 = 60;
/// The most of a tool's answer kept for the script's `action(key)`.
const MAX_RESULT_BYTES: usize = 8 * 1024;
/// The most titles the notification about new proposals names.
const MAX_TITLES: usize = 6;

/// What to do with an open action now.
enum Next {
    Ring,
    Call,
    /// The opt-in that approved it is gone: the owner decides.
    Ask,
    /// It is over: its state, and why when it was to be done and wasn't.
    End(&'static str, String),
}

/// The open actions something is to be done with at `now`, each with its
/// subscription.
async fn due(
    work: &LeaderWork,
    now: i64,
) -> Result<Vec<(SubscriptionRow, SubscriptionActionRow, Next)>, String> {
    let text = |e: rocky_prism::PrismError| e.to_string();
    let open = work
        .client
        .open_subscription_actions()
        .await
        .map_err(text)?;
    // Most seconds: only what waits for the owner, without an end.
    if !open
        .iter()
        .any(|a| a.state != ACTION_PENDING || a.expired(now))
    {
        return Ok(Vec::new());
    }
    let subs = work.client.list_subscriptions(true).await.map_err(text)?;
    let options = work.client.subscription_options().await.map_err(text)?;
    let states = work.client.subscription_states().await.map_err(text)?;
    let mut out = Vec::new();
    for action in open {
        // One this replica doesn't know (yet) is left alone.
        let Some(sub) = subs.iter().find(|s| s.id == action.subscription_id) else {
            continue;
        };
        let held = action.state != ACTION_APPROVED || !sub.enabled;
        let next = if action.state == ACTION_APPLYING {
            if now - action.updated_at < APPLY_TIMEOUT_SECS {
                continue;
            }
            let why = "Prism stopped while it was doing this. Check whether it was done.";
            Next::End(ACTION_UNKNOWN, why.into())
        } else if sub.deleted {
            Next::End(ACTION_WITHDRAWN, String::new())
        } else if action.expired(now) {
            let why = match action.error.as_str() {
                _ if held => "",
                "" => "Prism couldn't do it in time.",
                error => error,
            };
            Next::End(ACTION_EXPIRED, why.into())
        } else if held {
            continue;
        } else if action.automatic() && !still_allowed(sub, options.get(&sub.id), &action) {
            // At once, not when it is due: the owner needs the time.
            Next::Ask
        } else if action.action.at > now {
            continue;
        } else if action.action.kind == ACTION_RING {
            Next::Ring
        } else {
            // What nobody looked at goes out only on data that is current:
            // not while the subscription fails. A ring still rings.
            let failing = states.get(&sub.id).is_some_and(|s| s.last_status != "ok");
            let waits = !action.error.is_empty() && now - action.updated_at < RETRY_SECS;
            if waits || (action.automatic() && failing) {
                continue;
            }
            Next::Call
        };
        out.push((sub.clone(), action, next));
    }
    Ok(out)
}

/// One pass over the actions still open: rings, ends those that are over and
/// asks about those no longer allowed. It waits for no tool ([`call_due`]).
pub async fn apply(work: &LeaderWork) -> Result<(), String> {
    let now = (work.now)();
    let mut ask: BTreeMap<String, (SubscriptionRow, Vec<SubscriptionActionRow>)> = BTreeMap::new();
    for (sub, action, next) in due(work, now).await? {
        let (to, why, event) = match next {
            Next::Call => continue,
            Next::Ask => {
                let (_, actions) = ask.entry(sub.id.clone()).or_insert((sub, Vec::new()));
                actions.push(action);
                continue;
            }
            Next::Ring => (
                ACTION_APPLIED,
                String::new(),
                Some(ring_event(&sub, &action, now)),
            ),
            Next::End(to, why) => {
                let event = (!why.is_empty()).then(|| trouble_event(&sub, &action, to, &why, now));
                (to, why, event)
            }
        };
        move_actions(work, &[action], to, &why, &Value::Null, event, now).await;
    }
    for (sub, actions) in ask.into_values() {
        let titles: Vec<&str> = actions.iter().map(|a| a.action.title.as_str()).collect();
        let event = asks(&sub, &titles, format!("{}-{now}-asks-again", sub.id), now);
        move_actions(work, &actions, ACTION_PENDING, "", &Value::Null, event, now).await;
    }
    Ok(())
}

/// Calls the tools of what is approved and due, a few at a time, and says how
/// many: what is left is looked at again, so a pause or an end still counts.
pub async fn call_due(work: &LeaderWork) -> Result<usize, String> {
    let calls: Vec<_> = due(work, (work.now)())
        .await?
        .into_iter()
        .filter(|(_, _, next)| matches!(next, Next::Call))
        .take(PARALLEL)
        .collect();
    let calls = calls
        .iter()
        .map(|(sub, action, _)| call_tool(work, sub, action));
    Ok(futures_util::future::join_all(calls).await.len())
}

/// Moves `actions` on, with the notification about it. A failure is logged:
/// the next pass finds them as they were.
async fn move_actions(
    work: &LeaderWork,
    actions: &[SubscriptionActionRow],
    to: &str,
    error: &str,
    result: &Value,
    event: Option<SubscriptionEventRow>,
    now: i64,
) {
    let moved = retry_unavailable(|| {
        work.client
            .move_subscription_actions(actions, to, error, result, event.as_ref(), now)
    })
    .await;
    if let Err(err) = moved {
        for action in actions {
            eprintln!(
                "prism-worker: subscription action {} is not {to} yet: {err}",
                action.id
            );
        }
    }
}

/// Whether the owner's opt-in still covers an action it approved.
fn still_allowed(
    sub: &SubscriptionRow,
    options: Option<&rocky_prism::SubscriptionOptions>,
    action: &SubscriptionActionRow,
) -> bool {
    let allowed = options
        .map(|o| o.allowed_access(&sub.script))
        .unwrap_or_default();
    allowed.iter().any(|a| a.covers(&action.action))
}

fn ring_event(
    sub: &SubscriptionRow,
    action: &SubscriptionActionRow,
    now: i64,
) -> SubscriptionEventRow {
    SubscriptionEventRow {
        id: format!("action-{}-{}", action.id, action.revision),
        subscription_id: sub.id.clone(),
        title: action.action.title.clone(),
        body: action.action.detail.clone(),
        urgency: URGENCY_RING.into(),
        at: now,
        ..Default::default()
    }
}

/// The notification that something approved wasn't done, or maybe wasn't.
fn trouble_event(
    sub: &SubscriptionRow,
    action: &SubscriptionActionRow,
    state: &str,
    why: &str,
    now: i64,
) -> SubscriptionEventRow {
    let missed_ring = action.action.kind == ACTION_RING;
    let what = match state {
        _ if missed_ring => "Didn't ring",
        ACTION_EXPIRED => "Not done in time",
        ACTION_UNKNOWN => "Maybe not done",
        _ => "Didn't work",
    };
    SubscriptionEventRow {
        id: format!("action-{}-{state}-{now}", action.id),
        subscription_id: sub.id.clone(),
        title: rocky_prism::truncate(&format!("{what}: {}", action.action.title), 200),
        body: rocky_prism::truncate(why, 1_000),
        urgency: if missed_ring {
            URGENCY_URGENT
        } else {
            quiet(sub)
        }
        .into(),
        at: now,
        ..Default::default()
    }
}

/// Never louder than a regular notification.
fn quiet(sub: &SubscriptionRow) -> &'static str {
    if sub.urgency == URGENCY_SILENT {
        URGENCY_SILENT
    } else {
        URGENCY_NORMAL
    }
}

/// Calls an approved action's tool, once: it is claimed first, and an
/// outcome nobody knows is never tried again by itself.
async fn call_tool(work: &LeaderWork, sub: &SubscriptionRow, action: &SubscriptionActionRow) {
    let now = (work.now)();
    let claimed = retry_unavailable(|| {
        work.client
            .claim_subscription_action(action, &work.worker, now)
    })
    .await;
    let claimed = match claimed {
        Ok(Some(claimed)) => claimed,
        Ok(None) => return,
        Err(err) => {
            eprintln!(
                "prism-worker: claiming subscription action {} failed: {err}",
                action.id
            );
            return;
        }
    };
    let log = RunLog::from_config(&work.cfg, &work.secrets);
    let mut run = RunTracker::start("subscription_action", &action.subscription_id, &work.worker);
    if let Some(log) = &log {
        log.started(&run);
    }
    let answer = gateway::call(
        &work.cfg.tool_gateway,
        &work.secrets,
        &action.action.tool,
        &action.action.arguments,
        None,
    )
    .await;
    if !matches!(answer, Err(CallError::NotSent(_))) {
        run.record_external_write();
    }
    let record = match &answer {
        Ok(_) => run.finish_ok(),
        Err(err) => run.finish_with_error(err.message()),
    };
    if let Some(log) = &log {
        log.finished(&record);
    }
    let (state, result, error) = match answer {
        Ok(result) => (ACTION_APPLIED, kept(result), String::new()),
        // Never sent: it stays approved and goes again in a while.
        Err(CallError::NotSent(why)) => (ACTION_APPROVED, Value::Null, why),
        Err(CallError::Refused(why)) => (ACTION_FAILED, Value::Null, why),
        Err(CallError::Unknown(why)) => (
            ACTION_UNKNOWN,
            Value::Null,
            format!("{why} Check whether it was done."),
        ),
    };
    let now = (work.now)();
    let event = matches!(state, ACTION_FAILED | ACTION_UNKNOWN)
        .then(|| trouble_event(sub, &claimed, state, &error, now));
    move_actions(work, &[claimed], state, &error, &result, event, now).await;
}

/// `result` as it is kept: whole, or the start of its text.
fn kept(result: Value) -> Value {
    let text = result.to_string();
    if text.len() <= MAX_RESULT_BYTES {
        return result;
    }
    json!({"truncated": rocky_prism::truncate(&text, MAX_RESULT_BYTES / 4)})
}

/// What `action(key)` knows: every action by key, apart from withdrawn ones
/// and notifications' keys.
pub(crate) fn known(actions: &BTreeMap<String, SubscriptionActionRow>) -> BTreeMap<String, Value> {
    actions
        .iter()
        .filter(|(_, a)| a.action.kind != ACTION_NOTIFY && a.state != ACTION_WITHDRAWN)
        .map(|(key, a)| (key.clone(), a.script_json()))
        .collect()
}

/// The keys of the notifications already sent.
pub(crate) fn notified(actions: &BTreeMap<String, SubscriptionActionRow>) -> BTreeSet<String> {
    actions
        .keys()
        .filter_map(|key| key.strip_prefix(NOTIFY_KEY_PREFIX).map(str::to_string))
        .collect()
}

/// The notification about what a run newly asks the owner, if anything.
pub(crate) fn asks_event(
    sub: &SubscriptionRow,
    writes: &[ActionWrite],
    run: i64,
    now: i64,
) -> Option<SubscriptionEventRow> {
    let titles: Vec<&str> = writes
        .iter()
        .filter(|w| w.asks())
        .map(|w| w.row().action.title.as_str())
        .collect();
    asks(sub, &titles, format!("{}-{run}-asks", sub.id), now)
}

/// The notification that `titles` wait for the owner, if any do.
fn asks(
    sub: &SubscriptionRow,
    titles: &[&str],
    id: String,
    now: i64,
) -> Option<SubscriptionEventRow> {
    let n = titles.len();
    if n == 0 {
        return None;
    }
    let mut lines: Vec<String> = titles
        .iter()
        .take(MAX_TITLES)
        .map(|t| format!("• {t}"))
        .collect();
    if n > MAX_TITLES {
        lines.push(format!("… and {} more", n - MAX_TITLES));
    }
    let things = if n == 1 {
        "1 action".to_string()
    } else {
        format!("{n} actions")
    };
    Some(SubscriptionEventRow {
        id,
        subscription_id: sub.id.clone(),
        title: rocky_prism::truncate(&format!("{}: {things} to approve", sub.title), 200),
        body: rocky_prism::truncate(&lines.join("\n"), 1_000),
        // Nothing happens until the owner looks.
        urgency: quiet(sub).into(),
        at: now,
        ..Default::default()
    })
}

/// A dry run's answer: what the script did, and for each action it proposes
/// what a real run would do with it now (`outcome`): `asks` the owner, goes
/// ahead `automatic`ally, is `approved` already, or is over (`applied`,
/// `dismissed`, …). `withdrawn` are the keys it would no longer propose.
pub(crate) fn preview(
    out: &RunOutput,
    existing: &BTreeMap<String, SubscriptionActionRow>,
    allowed: &[Access],
    now: i64,
) -> Value {
    let writes = plan_actions("preview", existing, &out.actions, allowed, now);
    let after = |key: &str| {
        writes
            .iter()
            .map(ActionWrite::row)
            .find(|r| r.action.key == key)
    };
    let actions: Vec<Value> = out
        .actions
        .iter()
        .map(|a| {
            let row = after(&a.key).or_else(|| existing.get(&a.key));
            let outcome = match row {
                None => ACTION_EXPIRED,
                Some(r) if r.state == ACTION_PENDING => "asks",
                Some(r) if r.state == ACTION_APPROVED && r.automatic() => "automatic",
                Some(r) => r.state.as_str(),
            };
            let mut v = serde_json::to_value(a).unwrap_or_default();
            v["outcome"] = json!(outcome);
            v
        })
        .collect();
    let withdrawn: Vec<&str> = writes
        .iter()
        .map(ActionWrite::row)
        .filter(|r| out.ok && r.state == ACTION_WITHDRAWN)
        .map(|r| r.action.key.as_str())
        .collect();
    let mut v = out.test_json();
    v["actions"] = json!(actions);
    v["withdrawn"] = json!(withdrawn);
    v
}

/// What a dry run reaches instead of the internet and the owner's tools:
/// only what the caller gives it.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Fixtures {
    /// By tool name: the first case whose `arguments` the call includes answers.
    #[serde(default)]
    pub tools: BTreeMap<String, Vec<ToolCase>>,
    /// By URL.
    #[serde(default)]
    pub fetch: BTreeMap<String, FetchCase>,
    /// What the text model writes: the first case whose `contains` is in the
    /// instructions or in what it goes by.
    #[serde(default)]
    pub write: Vec<WriteCase>,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WriteCase {
    #[serde(default)]
    pub contains: String,
    pub text: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ToolCase {
    #[serde(default)]
    pub arguments: serde_json::Map<String, Value>,
    #[serde(default)]
    pub result: Value,
    #[serde(default)]
    pub error: String,
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct FetchCase {
    #[serde(default)]
    pub status: Option<u16>,
    /// A string, or JSON sent as its text.
    #[serde(default)]
    pub body: Value,
}

impl Fixtures {
    pub fn tool(&self, tool: &str, arguments: &Value) -> Result<Value, String> {
        let cases = self
            .tools
            .get(tool)
            .ok_or("the fixtures have no such tool")?;
        let case = cases
            .iter()
            .find(|c| c.arguments.iter().all(|(k, v)| arguments.get(k) == Some(v)))
            .ok_or_else(|| format!("the fixtures have no case for {arguments}"))?;
        if case.error.is_empty() {
            Ok(case.result.clone())
        } else {
            Err(case.error.clone())
        }
    }
}

impl Host for Fixtures {
    fn fetch(&self, request: FetchRequest, _: Instant) -> Result<FetchResponse, String> {
        let case = self
            .fetch
            .get(&request.url)
            .ok_or_else(|| format!("the fixtures have no {}", request.url))?;
        Ok(FetchResponse {
            status: case.status.unwrap_or(200),
            url: request.url,
            headers: Default::default(),
            text: match &case.body {
                Value::String(s) => s.clone(),
                other => other.to_string(),
            },
        })
    }

    fn read_tool(&self, tool: &str, arguments: Value, _: Instant) -> Result<Value, String> {
        self.tool(tool, &arguments)
    }

    fn write(&self, instructions: &str, about: &str, _: Instant) -> Result<String, String> {
        self.write
            .iter()
            .find(|c| instructions.contains(&c.contains) || about.contains(&c.contains))
            .map(|c| c.text.clone())
            .ok_or_else(|| "the fixtures have no text for it".into())
    }
}
