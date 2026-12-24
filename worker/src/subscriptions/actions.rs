//! What the leader does with the actions subscriptions propose
//! (docs/automations.md, rocky-prism/src/subscription_actions.rs): it calls
//! the tool, or rings, once the owner approved an action or allowed its
//! scope, never twice and never late; and the dry run's preview and fixtures.

use super::gateway::{self, CallError};
use super::runtime::{FetchRequest, FetchResponse, Host, RunOutput};
use crate::leader::LeaderWork;
use crate::run_records::{RunLog, RunTracker};
use futures_util::StreamExt;
use rocky_prism::{
    ACTION_APPLIED, ACTION_APPLYING, ACTION_APPROVED, ACTION_EXPIRED, ACTION_FAILED, ACTION_NOTIFY,
    ACTION_PENDING, ACTION_RING, ACTION_UNKNOWN, ACTION_WITHDRAWN, Access, ActionWrite,
    NOTIFY_KEY_PREFIX, SubscriptionActionRow, SubscriptionEventRow, SubscriptionRow,
    URGENCY_NORMAL, URGENCY_RING, URGENCY_SILENT, plan_actions,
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

/// One pass over the actions still open: ends those that are over, rings,
/// and calls the tools of what is approved and due.
pub async fn apply(work: &LeaderWork) -> Result<(), String> {
    let open = work
        .client
        .open_subscription_actions()
        .await
        .map_err(|e| e.to_string())?;
    // Most seconds: only what waits for the owner, without an end.
    let now = (work.now)();
    if !open
        .iter()
        .any(|a| a.state != ACTION_PENDING || a.expired(now))
    {
        return Ok(());
    }
    let subs = work
        .client
        .list_subscriptions(true)
        .await
        .map_err(|e| e.to_string())?;
    let options = work
        .client
        .subscription_options()
        .await
        .map_err(|e| e.to_string())?;
    let states = work
        .client
        .subscription_states()
        .await
        .map_err(|e| e.to_string())?;
    let mut calls = Vec::new();
    for action in open {
        // One this replica doesn't know (yet) is left alone.
        let Some(sub) = subs.iter().find(|s| s.id == action.subscription_id) else {
            continue;
        };
        let close = |to: &'static str, why: &'static str| {
            work.client.close_subscription_action(&action, to, why, now)
        };
        let done = if action.state == ACTION_APPLYING {
            if now - action.updated_at < APPLY_TIMEOUT_SECS {
                continue;
            }
            close(
                ACTION_UNKNOWN,
                "Prism stopped while it was doing this. Check whether it was done.",
            )
            .await
        } else if sub.deleted {
            close(ACTION_WITHDRAWN, "").await
        } else if action.expired(now) {
            close(ACTION_EXPIRED, "").await
        } else if action.state != ACTION_APPROVED || !sub.enabled || action.action.at > now {
            continue;
        } else if action.automatic() && !still_allowed(sub, options.get(&sub.id), &action) {
            close(ACTION_PENDING, "").await
        } else if action.action.kind == ACTION_RING {
            work.client
                .ring_subscription_action(&action, &ring_event(sub, &action, now), now)
                .await
        } else {
            // What nobody looked at goes out only on data that is current:
            // not while the subscription fails. A ring still rings.
            let failing = states.get(&sub.id).is_some_and(|s| s.last_status != "ok");
            let waits = !action.error.is_empty() && now - action.updated_at < RETRY_SECS;
            if !waits && !(action.automatic() && failing) {
                calls.push(action);
            }
            continue;
        };
        if let Err(err) = done {
            eprintln!(
                "prism-worker: subscription action {} failed; retrying: {err}",
                action.id
            );
        }
    }
    futures_util::stream::iter(calls)
        .for_each_concurrent(PARALLEL, |action| async move {
            if let Err(err) = call_tool(work, &action).await {
                eprintln!(
                    "prism-worker: subscription action {} failed to record: {err}",
                    action.id
                );
            }
        })
        .await;
    Ok(())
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

/// Calls an approved action's tool, once: it is claimed first, and an
/// outcome nobody knows is never tried again by itself.
async fn call_tool(work: &LeaderWork, action: &SubscriptionActionRow) -> Result<(), String> {
    let text = |e: rocky_prism::PrismError| e.to_string();
    if !work
        .client
        .claim_subscription_action(action, &work.worker, (work.now)())
        .await
        .map_err(text)?
    {
        return Ok(());
    }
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
    work.client
        .finish_subscription_action(
            &action.id,
            &work.worker,
            state,
            &result,
            &error,
            (work.now)(),
        )
        .await
        .map_err(text)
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
        id: format!("{}-{run}-asks", sub.id),
        subscription_id: sub.id.clone(),
        title: rocky_prism::truncate(&format!("{}: {things} to approve", sub.title), 200),
        body: rocky_prism::truncate(&lines.join("\n"), 1_000),
        // Never louder than a regular notification: nothing happens until
        // the owner looks.
        urgency: if sub.urgency == URGENCY_SILENT {
            URGENCY_SILENT
        } else {
            URGENCY_NORMAL
        }
        .into(),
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
