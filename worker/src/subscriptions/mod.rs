//! The leader runs the owner's subscriptions (docs/prism-api.md,
//! "Subscriptions"): each enabled one when its cron schedule comes round (or
//! a device asked for a run), in QuickJS (`runtime`), with `fetch` to the
//! public internet (`net`) and the owner's mail (`mail`). What `notify()`
//! sent becomes `subscription_events` rows and `subscription.fired` pushes;
//! the state, the outcome and the next run go to `subscription_state`. It
//! also runs the dry runs devices ask for (`subscription_tests`).
//!
//! A run the leader missed (no leader for a while) runs once when it is
//! back. Three failures in a row open a `SubscriptionFailing` warning alert,
//! which the next successful run ends (or pausing or deleting it).

pub mod mail;
pub mod net;
pub mod runtime;

use crate::leader::LeaderWork;
use futures_util::StreamExt;
use rocky_prism::{
    Notification, SubscriptionEventRow, SubscriptionRow, SubscriptionStateRow, next_run,
};
use runtime::{FetchRequest, FetchResponse, Host, MailItem, MailQuery, RunInput, RunOutput};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// How often the leader looks for subscriptions that are due.
const TICK: Duration = Duration::from_secs(15);
/// How often it looks for dry runs and posts new notifications (a ring
/// from `prism ring` should ring at once).
const FAST_TICK: Duration = Duration::from_secs(1);
/// How many runs go at once.
const PARALLEL: usize = 4;
/// A dry run claimed this long ago and never finished is claimed again.
const TEST_CLAIM_TIMEOUT_SECS: i64 = 2 * 60;
/// Failures in a row that open a `SubscriptionFailing` warning alert.
pub const FAILURE_ALERT_AFTER: i64 = 3;
/// How far back the push outbox looks for notifications not posted yet.
const OUTBOX_SECS: i64 = 60 * 60;
const PRUNE_EVERY: Duration = Duration::from_secs(60 * 60);
const MAX_LOG_CHARS: usize = 4_000;
const MAX_ERROR_CHARS: usize = 2_000;

/// What the scripts reach: the public internet and the owner's mail.
struct WorkerHost {
    runtime: tokio::runtime::Handle,
    accounts: Vec<mail::MailAccount>,
    tokens: crate::quickme::MailTokens,
    now: i64,
}

impl Host for WorkerHost {
    fn fetch(&self, request: FetchRequest, deadline: Instant) -> Result<FetchResponse, String> {
        self.runtime.block_on(net::fetch(request, deadline))
    }

    fn mail_search(&self, query: MailQuery, deadline: Instant) -> Result<Vec<MailItem>, String> {
        self.runtime.block_on(mail::search(
            &self.accounts,
            &query,
            self.now,
            deadline,
            &self.tokens,
        ))
    }
}

/// Runs `script` from `state_json` on a blocking thread.
async fn run_script(
    work: &LeaderWork,
    script: &str,
    state_json: &str,
    first: bool,
    now: i64,
) -> RunOutput {
    let accounts = match work.client.get_setting(mail::MAIL_SETTING).await {
        Ok(Some(json)) => mail::parse_accounts(&json),
        _ => Vec::new(),
    };
    let tokens = if accounts
        .iter()
        .any(|a| a.auth == crate::quickme::AUTH_QUICKME)
    {
        crate::quickme::MailTokens::load(&work.client, &work.cfg, now).await
    } else {
        crate::quickme::MailTokens::none()
    };
    let host = Arc::new(WorkerHost {
        runtime: tokio::runtime::Handle::current(),
        accounts,
        tokens,
        now,
    });
    let (script, state) = (script.to_string(), state_json.to_string());
    let run = tokio::task::spawn_blocking(move || {
        runtime::run(
            &RunInput {
                script: &script,
                state_json: &state,
                first,
                now,
            },
            host,
        )
    });
    // The interrupt handler stops the script and the host calls give up
    // by the deadline; this is only in case something doesn't.
    match tokio::time::timeout(runtime::RUN_TIMEOUT + Duration::from_secs(15), run).await {
        Ok(Ok(out)) => out,
        Ok(Err(err)) => RunOutput {
            error: format!("The script engine failed: {err}"),
            state_json: state_json.to_string(),
            ..Default::default()
        },
        Err(_) => RunOutput {
            error: "The script did not stop in time.".into(),
            state_json: state_json.to_string(),
            ..Default::default()
        },
    }
}

/// The leader's subscription work, until leadership ends (the caller drops it).
pub async fn lead(work: &LeaderWork) {
    tokio::join!(lead_schedules(work), lead_fast(work));
}

async fn lead_schedules(work: &LeaderWork) {
    let mut ticker = tokio::time::interval(TICK);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut last_prune: Option<Instant> = None;
    loop {
        ticker.tick().await;
        if let Err(err) = tick(work).await {
            eprintln!("prism-worker: subscriptions failed; retrying: {err}");
        }
        if last_prune.is_none_or(|t| t.elapsed() >= PRUNE_EVERY) {
            last_prune = Some(Instant::now());
            if let Err(err) = work.client.prune_subscriptions((work.now)()).await {
                eprintln!("prism-worker: pruning subscriptions failed; retrying: {err}");
            }
        }
    }
}

async fn lead_fast(work: &LeaderWork) {
    // Posting never waits for a dry run (up to 45 s): a ring goes at once.
    let post = async {
        let mut ticker = tokio::time::interval(FAST_TICK);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if let Err(err) = deliver(work, (work.now)()).await {
                eprintln!(
                    "prism-worker: posting subscription notifications failed; retrying: {err}"
                );
            }
        }
    };
    let test = async {
        let mut ticker = tokio::time::interval(FAST_TICK);
        ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            ticker.tick().await;
            if let Err(err) = run_tests(work).await {
                eprintln!("prism-worker: subscription tests failed; retrying: {err}");
            }
        }
    };
    tokio::join!(post, test);
}

/// Runs the dry runs devices asked for.
pub async fn run_tests(work: &LeaderWork) -> Result<(), String> {
    let now = (work.now)();
    let tests = work
        .client
        .claimable_subscription_tests(now - TEST_CLAIM_TIMEOUT_SECS)
        .await
        .map_err(|e| e.to_string())?;
    futures_util::stream::iter(tests)
        .for_each_concurrent(PARALLEL, |t| async move {
            let now = (work.now)();
            match work
                .client
                .claim_subscription_test(
                    &t.request_id,
                    &work.worker,
                    now,
                    now - TEST_CLAIM_TIMEOUT_SECS,
                )
                .await
            {
                Ok(true) => {}
                Ok(false) => return,
                Err(err) => {
                    eprintln!(
                        "prism-worker: claiming subscription test {} failed: {err}",
                        t.request_id
                    );
                    return;
                }
            }
            // From no state it runs as a first run would; from a state, as a later one.
            let state = t.state_json.trim();
            let first = state.is_empty() || state == "{}";
            let state = if state.is_empty() { "{}" } else { state };
            let out = run_script(work, &t.script, state, first, now).await;
            let result = out.test_json().to_string();
            if let Err(err) = work
                .client
                .finish_subscription_test(
                    &t.request_id,
                    &work.worker,
                    (work.now)(),
                    &result,
                    &out.error,
                )
                .await
            {
                eprintln!(
                    "prism-worker: recording subscription test {} failed: {err}",
                    t.request_id
                );
            }
        })
        .await;
    Ok(())
}

/// What to do with a subscription at `now`.
#[derive(Debug, PartialEq)]
enum Due {
    /// Nothing: not yet, or paused.
    No,
    /// Its schedule changed (or it is new): compute the next run, don't run.
    Reschedule,
    Run,
}

fn due(sub: &SubscriptionRow, state: Option<&SubscriptionStateRow>, now: i64) -> Due {
    // Run now comes first: also for a new subscription, or one whose
    // schedule just changed. A run asked for while paused runs on resume.
    if sub.enabled && sub.run_requested_at > state.map_or(0, |s| s.handled_run_request) {
        return Due::Run;
    }
    let Some(state) = state else {
        return if sub.enabled {
            Due::Reschedule
        } else {
            Due::No
        };
    };
    if state.schedule_key != sub.schedule_key() {
        return Due::Reschedule;
    }
    if sub.enabled && state.next_run_at > 0 && now >= state.next_run_at {
        Due::Run
    } else {
        Due::No
    }
}

/// One pass: reschedules what changed and runs what is due. What the runs
/// sent is posted by [`deliver`], every second.
pub async fn tick(work: &LeaderWork) -> Result<(), String> {
    let now = (work.now)();
    let all = work
        .client
        .list_subscriptions(true)
        .await
        .map_err(|e| e.to_string())?;
    let states = work
        .client
        .subscription_states()
        .await
        .map_err(|e| e.to_string())?;
    end_alerts_of_stopped(work, &all, now).await;
    let subs: Vec<_> = all.into_iter().filter(|s| !s.deleted).collect();
    let mut runs = Vec::new();
    for sub in subs {
        let state = states.get(&sub.id);
        match due(&sub, state, now) {
            Due::No => {}
            Due::Reschedule => {
                let mut s = state.cloned().unwrap_or_else(|| SubscriptionStateRow {
                    subscription_id: sub.id.clone(),
                    ..Default::default()
                });
                s.schedule_key = sub.schedule_key();
                s.handled_run_request = s.handled_run_request.max(sub.run_requested_at);
                match next_run(&sub.schedule, &sub.timezone, now) {
                    Ok(next) => s.next_run_at = if sub.enabled { next } else { 0 },
                    Err(err) => {
                        s.next_run_at = 0;
                        s.last_status = "error".into();
                        s.last_error = err.to_string();
                    }
                }
                s.updated_at = now;
                if let Err(err) = work.client.record_subscription_run(&s, &[]).await {
                    eprintln!(
                        "prism-worker: scheduling subscription {} failed: {err}",
                        sub.id
                    );
                }
            }
            Due::Run => runs.push((sub, state.cloned())),
        }
    }
    futures_util::stream::iter(runs)
        .for_each_concurrent(PARALLEL, |(sub, state)| async move {
            if let Err(err) = run_one(work, &sub, state).await {
                eprintln!(
                    "prism-worker: subscription {} failed to record: {err}",
                    sub.id
                );
            }
        })
        .await;
    Ok(())
}

/// Ends the failure alert of a subscription that was paused or deleted:
/// nothing runs it any more, so nothing would end it. One this replica
/// doesn't know (yet) is left alone.
async fn end_alerts_of_stopped(work: &LeaderWork, subs: &[SubscriptionRow], now: i64) {
    let failing = match work.client.failing_subscription_alerts().await {
        Ok(failing) => failing,
        Err(err) => {
            eprintln!("prism-worker: reading subscription alerts failed: {err}");
            return;
        }
    };
    for id in failing {
        if !subs.iter().any(|s| s.id == id && (s.deleted || !s.enabled)) {
            continue;
        }
        if let Err(err) = work
            .client
            .record_subscription_failure(&id, None, now)
            .await
        {
            eprintln!("prism-worker: ending subscription {id}'s alert failed: {err}");
        }
    }
}

/// Runs one subscription and records what it did.
async fn run_one(
    work: &LeaderWork,
    sub: &SubscriptionRow,
    state: Option<SubscriptionStateRow>,
) -> Result<(), String> {
    let now = (work.now)();
    let mut s = state.unwrap_or_else(|| SubscriptionStateRow {
        subscription_id: sub.id.clone(),
        ..Default::default()
    });
    // No state yet: it never ran to the end.
    let first = s.state_json.is_empty();
    let input_state = if first {
        "{}".to_string()
    } else {
        s.state_json.clone()
    };
    let out = run_script(work, &sub.script, &input_state, first, now).await;
    s.runs += 1;
    s.last_run_at = now;
    s.handled_run_request = s.handled_run_request.max(sub.run_requested_at);
    s.schedule_key = sub.schedule_key();
    s.next_run_at = next_run(&sub.schedule, &sub.timezone, now).unwrap_or(0);
    s.last_log = tail(&out.logs.join("\n"), MAX_LOG_CHARS);
    let mut events = Vec::new();
    let was_failing = s.failures >= FAILURE_ALERT_AFTER;
    if out.ok {
        s.state_json = out.state_json.clone();
        s.last_status = "ok".into();
        s.last_error.clear();
        s.failures = 0;
        for (i, n) in out.notifications.iter().enumerate() {
            let urgency = if n.urgency.is_empty() {
                sub.urgency.clone()
            } else {
                n.urgency.clone()
            };
            events.push(SubscriptionEventRow {
                id: format!("{}-{}-{}", sub.id, s.runs, i),
                subscription_id: sub.id.clone(),
                title: rocky_prism::truncate(
                    if n.title.is_empty() {
                        &sub.title
                    } else {
                        &n.title
                    },
                    200,
                ),
                body: rocky_prism::truncate(&n.body, 1_000),
                url: n.url.clone(),
                urgency,
                source: String::new(),
                at: now,
            });
        }
        s.fired += events.len() as i64;
    } else {
        s.last_status = "error".into();
        s.last_error = rocky_prism::truncate(&out.error, MAX_ERROR_CHARS);
        s.failures += 1;
    }
    s.updated_at = (work.now)();
    work.client
        .record_subscription_run(&s, &events)
        .await
        .map_err(|e| e.to_string())?;
    // A script that keeps failing is a warning alert (the alerts' own push
    // and Fix), updated by every further failure and ended by a success.
    let failure = (s.failures >= FAILURE_ALERT_AFTER).then(|| {
        format!(
            "\"{}\" ({}, {}) failed {} runs in a row. The last error:\n{}",
            sub.title, sub.schedule, sub.timezone, s.failures, s.last_error
        )
    });
    if failure.is_some() || was_failing {
        work.client
            .record_subscription_failure(
                &sub.id,
                failure.as_deref().map(|d| (sub.title.as_str(), d)),
                (work.now)(),
            )
            .await
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

/// Posts every notification of the last hour not posted yet, the scripts'
/// and the machines' (the push outbox: a failed post is tried again on the
/// next tick).
pub async fn deliver(work: &LeaderWork, now: i64) -> Result<(), String> {
    let events = work
        .client
        .subscription_events(now - OUTBOX_SECS, 500)
        .await
        .map_err(|e| e.to_string())?;
    if events.is_empty() {
        return Ok(());
    }
    let mut notifications: Vec<Notification> = events.iter().map(notification).collect();
    notifications.reverse(); // oldest first
    work.pusher
        .deliver(&work.client, &notifications, now)
        .await
        .map(drop)
        .map_err(|e| e.to_string())
}

fn notification(e: &SubscriptionEventRow) -> Notification {
    Notification {
        kind: "subscription.fired".into(),
        key: format!("subscription.fired:{}", e.id),
        time: e.at,
        title: e.title.clone(),
        body: e.body.clone(),
        subscription_id: e.subscription_id.clone(),
        urgency: e.urgency.clone(),
        url: e.url.clone(),
        host: e.source.clone(),
        ..Default::default()
    }
}

/// The last `max` characters of `s`.
fn tail(s: &str, max: usize) -> String {
    let n = s.chars().count();
    if n <= max {
        s.to_string()
    } else {
        s.chars().skip(n - max).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rocky_prism::PrismClient;

    fn sub(enabled: bool) -> SubscriptionRow {
        SubscriptionRow {
            id: "s".into(),
            schedule: "*/5 * * * *".into(),
            timezone: "Europe/Vienna".into(),
            enabled,
            ..Default::default()
        }
    }

    #[test]
    fn what_is_due() {
        let s = sub(true);
        assert_eq!(due(&s, None, 100), Due::Reschedule);
        assert_eq!(due(&sub(false), None, 100), Due::No);
        let state = SubscriptionStateRow {
            schedule_key: s.schedule_key(),
            next_run_at: 200,
            ..Default::default()
        };
        assert_eq!(due(&s, Some(&state), 100), Due::No);
        assert_eq!(due(&s, Some(&state), 200), Due::Run);
        // A changed schedule computes the next run again.
        let changed = SubscriptionRow {
            schedule: "0 * * * *".into(),
            ..s.clone()
        };
        assert_eq!(due(&changed, Some(&state), 200), Due::Reschedule);
        // Paused: rescheduled once (to nothing), then left alone.
        let paused = SubscriptionRow {
            enabled: false,
            ..s.clone()
        };
        assert_eq!(due(&paused, Some(&state), 200), Due::Reschedule);
        let paused_state = SubscriptionStateRow {
            schedule_key: paused.schedule_key(),
            next_run_at: 0,
            ..state.clone()
        };
        assert_eq!(due(&paused, Some(&paused_state), 200), Due::No);
        // Run now, also before the first scheduling or right after a change.
        let fresh = SubscriptionRow {
            run_requested_at: 50,
            ..s.clone()
        };
        assert_eq!(due(&fresh, None, 100), Due::Run);
        let changed_now = SubscriptionRow {
            run_requested_at: 150,
            ..changed.clone()
        };
        assert_eq!(due(&changed_now, Some(&state), 100), Due::Run);
        // Run now.
        let asked = SubscriptionRow {
            run_requested_at: 150,
            ..s.clone()
        };
        assert_eq!(due(&asked, Some(&state), 100), Due::Run);
        let handled = SubscriptionStateRow {
            handled_run_request: 150,
            ..state
        };
        assert_eq!(due(&asked, Some(&handled), 100), Due::No);
    }

    use crate::config::Config;
    use crate::t3::Secrets;
    use crate::testutil::{FakeNtfy, serve};
    use serde_json::{Value, json};
    use std::sync::atomic::{AtomicI64, Ordering};

    // Sunday 29 November 2026, 10:07 UTC.
    const NOW: i64 = 1_795_946_820;

    /// A schedule pass and the posting that follows within a second.
    async fn tick(work: &LeaderWork) -> Result<(), String> {
        super::tick(work).await?;
        deliver(work, (work.now)()).await
    }

    struct Rig {
        client: Arc<PrismClient>,
        ntfy: FakeNtfy,
        clock: Arc<AtomicI64>,
        work: LeaderWork,
        _dir: tempfile::TempDir,
    }

    async fn rig() -> Rig {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let ntfy = FakeNtfy::default();
        let url = serve(ntfy.router()).await;
        let cfg = Arc::new(
            Config::parse(&json!({"push": {"url": url, "topic": "prism-test"}}).to_string())
                .expect("config"),
        );
        let secrets: Secrets =
            Arc::new(|name: &str| (name == "PRISM_PUSH_TOKEN").then(|| "push-token".into()));
        let mut work = LeaderWork::new(Arc::clone(&client), cfg, "prism-worker-0".into(), secrets);
        let clock = Arc::new(AtomicI64::new(NOW));
        let c = Arc::clone(&clock);
        work.now = Arc::new(move || c.load(Ordering::SeqCst));
        Rig {
            client,
            ntfy,
            clock,
            work,
            _dir: dir,
        }
    }

    impl Rig {
        fn posts(&self) -> Vec<Value> {
            self.ntfy
                .posts
                .lock()
                .expect("posts")
                .iter()
                .map(|(_, body)| {
                    serde_json::from_str(body["message"].as_str().unwrap_or("{}"))
                        .unwrap_or(Value::Null)
                })
                .collect()
        }
        async fn state(&self, id: &str) -> SubscriptionStateRow {
            self.client
                .subscription_states()
                .await
                .expect("states")
                .remove(id)
                .expect("state")
        }
        fn at(&self, t: i64) {
            self.clock.store(t, Ordering::SeqCst);
        }
    }

    #[tokio::test]
    async fn the_leader_runs_subscriptions_on_their_schedule_and_pushes_what_they_send() {
        let r = rig().await;
        let script = "state.n = (state.n || 0) + 1; if (!first) notify({title: 'Run ' + state.n, url: 'https://github.com/t3dotgg'});";
        let sub = SubscriptionRow {
            id: "theo".into(),
            title: "Theo's t3skills".into(),
            script: script.into(),
            schedule: "*/15 * * * *".into(),
            timezone: "Europe/Vienna".into(),
            urgency: "ring".into(),
            enabled: true,
            created_at: NOW,
            updated_at: NOW,
            ..Default::default()
        };
        r.client.put_subscription(&sub).await.expect("save");

        // New: scheduled, not run.
        tick(&r.work).await.expect("tick");
        let s = r.state("theo").await;
        assert_eq!((s.runs, s.next_run_at), (0, NOW + 8 * 60));

        // The first run only remembers.
        r.at(NOW + 8 * 60);
        tick(&r.work).await.expect("tick");
        let s = r.state("theo").await;
        assert_eq!(
            (s.runs, s.last_status.as_str(), s.state_json.as_str()),
            (1, "ok", r#"{"n":1}"#)
        );
        assert_eq!(s.next_run_at, NOW + 23 * 60);
        assert!(r.posts().is_empty());

        // Not due yet: nothing.
        r.at(NOW + 20 * 60);
        tick(&r.work).await.expect("tick");
        assert_eq!(r.state("theo").await.runs, 1);

        // The next one notifies, with the subscription's urgency.
        r.at(NOW + 23 * 60);
        tick(&r.work).await.expect("tick");
        let posts = r.posts();
        assert_eq!(posts.len(), 1);
        assert_eq!(posts[0]["type"], "subscription.fired");
        assert_eq!(posts[0]["title"], "Run 2");
        assert_eq!(posts[0]["urgency"], "ring");
        assert_eq!(posts[0]["subscriptionId"], "theo");
        assert_eq!(posts[0]["url"], "https://github.com/t3dotgg");
        assert_eq!(r.ntfy.posts.lock().unwrap()[0].1["priority"], 5);
        let events = r.client.subscription_events(0, 10).await.expect("events");
        assert_eq!(events.len(), 1);
        assert_eq!(r.state("theo").await.fired, 1);

        // A tick later posts nothing again.
        tick(&r.work).await.expect("tick");
        assert_eq!(r.posts().len(), 1);

        // Run now.
        r.client
            .put_subscription(&SubscriptionRow {
                run_requested_at: NOW + 24 * 60,
                ..sub.clone()
            })
            .await
            .expect("run now");
        r.at(NOW + 24 * 60);
        tick(&r.work).await.expect("tick");
        assert_eq!(r.state("theo").await.runs, 3);
        tick(&r.work).await.expect("tick");
        assert_eq!(r.state("theo").await.runs, 3);

        // Paused: no runs.
        r.client
            .put_subscription(&SubscriptionRow {
                enabled: false,
                ..sub.clone()
            })
            .await
            .expect("pause");
        r.at(NOW + 60 * 60);
        tick(&r.work).await.expect("tick");
        tick(&r.work).await.expect("tick");
        let s = r.state("theo").await;
        assert_eq!((s.runs, s.next_run_at), (3, 0));
    }

    #[tokio::test]
    async fn a_subscription_that_keeps_failing_is_a_warning_alert_until_it_runs() {
        let r = rig().await;
        let failing = "state.x = 1; throw new Error('GitHub answered 500')";
        let sub = SubscriptionRow {
            id: "broken".into(),
            title: "Broken".into(),
            script: failing.into(),
            schedule: "* * * * *".into(),
            timezone: "Europe/Vienna".into(),
            urgency: "normal".into(),
            enabled: true,
            ..Default::default()
        };
        r.client.put_subscription(&sub).await.expect("save");
        tick(&r.work).await.expect("schedule");
        let open = |r: &Rig| {
            let client = Arc::clone(&r.client);
            async move {
                client
                    .alert_rows()
                    .await
                    .expect("alerts")
                    .into_iter()
                    .filter(|a| a.is_open())
                    .collect::<Vec<_>>()
            }
        };
        let mut minute = 0;
        let mut run = |r: &Rig| {
            minute += 1;
            r.at(NOW + minute * 60);
        };

        // Two failures: no alert yet.
        for _ in 0..2 {
            run(&r);
            tick(&r.work).await.expect("tick");
        }
        assert!(open(&r).await.is_empty());

        // The third opens one warning alert, the fourth updates it.
        run(&r);
        tick(&r.work).await.expect("tick");
        let alerts = open(&r).await;
        assert_eq!(alerts.len(), 1);
        let alert = alerts[0].alert();
        assert_eq!(alert.name(), rocky_prism::SUBSCRIPTION_ALERT_NAME);
        assert_eq!(alert.label("severity"), "warning");
        assert_eq!(alert.label("subscription"), "broken");
        assert_eq!(alert.annotation("summary"), "Subscription failing: Broken");
        assert!(
            alert
                .annotation("description")
                .contains("failed 3 runs in a row")
        );
        assert!(
            alert
                .annotation("description")
                .contains("GitHub answered 500")
        );
        run(&r);
        tick(&r.work).await.expect("tick");
        let alerts = open(&r).await;
        assert_eq!(alerts.len(), 1);
        assert!(
            alerts[0]
                .alert()
                .annotation("description")
                .contains("failed 4 runs in a row")
        );
        let s = r.state("broken").await;
        assert_eq!((s.runs, s.failures, s.state_json.as_str()), (4, 4, ""));
        // No subscription notifications for a failure; the alert pushes itself.
        assert!(r.posts().is_empty());

        // A run that works ends it.
        r.client
            .put_subscription(&SubscriptionRow {
                script: "state.ok = true".into(),
                ..sub.clone()
            })
            .await
            .expect("fix");
        run(&r);
        tick(&r.work).await.expect("tick");
        assert!(open(&r).await.is_empty());
        assert_eq!(r.state("broken").await.failures, 0);

        // Failing again, then paused: pausing ends the alert too.
        r.client.put_subscription(&sub).await.expect("break");
        for _ in 0..3 {
            run(&r);
            tick(&r.work).await.expect("tick");
        }
        assert_eq!(open(&r).await.len(), 1);
        r.client
            .put_subscription(&SubscriptionRow {
                enabled: false,
                ..sub.clone()
            })
            .await
            .expect("pause");
        tick(&r.work).await.expect("tick");
        assert!(open(&r).await.is_empty());
    }

    #[tokio::test]
    async fn a_machines_ring_is_posted_within_the_second() {
        let r = rig().await;
        r.client
            .record_machine_notification(&SubscriptionEventRow {
                id: "notify-david-mb-1".into(),
                title: "Deploy failed".into(),
                urgency: "ring".into(),
                source: "david-mb".into(),
                at: NOW,
                ..Default::default()
            })
            .await
            .expect("record");
        deliver(&r.work, NOW).await.expect("deliver");
        let posts = r.posts();
        assert_eq!(posts.len(), 1);
        assert_eq!(
            (
                posts[0]["type"].as_str(),
                posts[0]["urgency"].as_str(),
                posts[0]["host"].as_str()
            ),
            (Some("subscription.fired"), Some("ring"), Some("david-mb"))
        );
        deliver(&r.work, NOW + 1).await.expect("deliver");
        assert_eq!(r.posts().len(), 1);
    }

    #[tokio::test]
    async fn a_dry_run_reports_without_sending() {
        let r = rig().await;
        r.client
            .request_subscription_test(
                "t1",
                "log('hi', first); notify('Would send'); state.seen = ['a'];",
                "{}",
                "david-pixel",
                NOW,
            )
            .await
            .expect("request");
        run_tests(&r.work).await.expect("tests");
        let t = r
            .client
            .get_subscription_test("t1")
            .await
            .expect("get")
            .expect("test");
        assert!(t.done_at.is_some());
        let result: Value = serde_json::from_str(&t.result_json).expect("json");
        assert_eq!(result["ok"], true);
        assert_eq!(result["logs"], json!(["hi true"]));
        assert_eq!(result["notifications"][0]["title"], "Would send");
        assert_eq!(result["state"], json!({"seen": ["a"]}));
        assert!(r.posts().is_empty());
        // Done is done.
        run_tests(&r.work).await.expect("tests");
    }
}
