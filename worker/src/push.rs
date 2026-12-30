//! The ntfy wake-up (Go's `push.go`). Only the leader posts. The phone wakes
//! up, syncs over Rocky and shows the notification from its replica; the
//! message is the same JSON the apps read today.
//!
//! A `prism host` runs the leader's code with a [`Pusher::deferred`]: each
//! push it makes becomes a pending-push row in the replica
//! ([`PrismClient::queue_push`]), which the leader delivers whenever it sees
//! it ([`Pusher::deliver_pending`]), after checking that what it announces
//! still holds. Pending pushes wait in the replica while nobody leads.

use crate::t3::Secrets;
use rocky_prism::{
    Notification, PENDING_PUSH_MAX_AGE_SECS, PUSH_STALE_SECS, PrismClient, PrismError,
};
use serde_json::json;
use std::time::Duration;

#[derive(Debug, thiserror::Error)]
pub enum PushError {
    #[error("ntfy request failed: {0}")]
    Request(String),
    #[error("ntfy answered HTTP {0}")]
    Status(u16),
    #[error(transparent)]
    Storage(#[from] PrismError),
}

pub struct Pusher {
    url: String,
    topic: String,
    secrets: Secrets,
    http: reqwest::Client,
    /// Leaves each push for the leader instead of posting it (a `prism
    /// host`): only the leader posts, and it re-checks each one first.
    deferred: bool,
    require_token: bool,
    /// The leader's timers share one pusher and reserve keys serially.
    delivery: tokio::sync::Mutex<()>,
    /// Pending pushes whose posts failed, in this process's memory: each is
    /// tried again with a backoff and dropped after
    /// [`PENDING_PUSH_GIVE_UP_SECS`] (a question's only once it closes), so
    /// one message ntfy refuses never
    /// holds up the rest, and an ntfy that is down a while loses nothing.
    /// Lost with the process: after a restart or failover the row is posted
    /// again at once ([`Pusher::deliver_pending`]).
    failing: std::sync::Mutex<std::collections::BTreeMap<String, Failing>>,
}

/// One pending push whose posts failed.
#[derive(Clone, Copy, Debug)]
struct Failing {
    /// When its first post failed (unix seconds).
    first: i64,
    /// How many posts failed.
    failures: u32,
    /// Not tried again before this.
    next_at: i64,
}

/// The wait after a pending push's first failed post; it doubles with each
/// failure up to [`PENDING_PUSH_RETRY_MAX_SECS`].
pub const PENDING_PUSH_RETRY_FIRST_SECS: i64 = 5;
/// The longest wait between two posts of one pending push.
pub const PENDING_PUSH_RETRY_MAX_SECS: i64 = 5 * 60;
/// A pending push whose posts have failed this long is dropped (if it isn't
/// dropped earlier for no longer being current, [`still_current`]).
pub const PENDING_PUSH_GIVE_UP_SECS: i64 = 60 * 60;

/// The wait before the next post of a push that failed `failures` times.
fn retry_after(failures: u32) -> i64 {
    let doublings = failures.saturating_sub(1).min(16);
    (PENDING_PUSH_RETRY_FIRST_SECS << doublings).min(PENDING_PUSH_RETRY_MAX_SECS)
}
/// A pending push for an event (an agent finished, an approval closed) older
/// than this is dropped instead of posted late: it would only be noise.
pub const PENDING_EVENT_MAX_AGE_SECS: i64 = 60 * 60;

impl Pusher {
    pub fn new(url: &str, topic: &str, secrets: Secrets) -> Self {
        Self {
            url: url.trim_end_matches('/').to_string(),
            topic: topic.to_string(),
            secrets,
            http: reqwest::Client::builder()
                .timeout(Duration::from_secs(15))
                .build()
                .expect("reqwest client"),
            deferred: false,
            require_token: false,
            delivery: Default::default(),
            failing: Default::default(),
        }
    }

    /// A pusher that leaves every push for the leader as a pending-push row
    /// ([`PrismClient::queue_push`]): what a `prism host` runs the leader's
    /// code with, whether or not the cluster is up. Nothing is lost when the
    /// host makes a transition the leader never sees as new; a key the
    /// leader recorded as posted is not queued again.
    pub fn deferred(secrets: Secrets) -> Self {
        Self {
            deferred: true,
            ..Self::new("", "", secrets)
        }
    }

    pub(crate) fn require_token(&mut self) {
        self.require_token = true;
    }

    /// Posts one message with ntfy's JSON publishing, which keeps UTF-8
    /// titles intact.
    async fn publish(&self, token: &str, n: &Notification) -> Result<(), PushError> {
        let body = json!({
            "topic": self.topic,
            "message": n.message(),
            "title": rocky_prism::truncate(rocky_prism::first_line(&n.title), 200),
            "priority": n.priority(),
            "tags": ["prism", n.kind.replace('.', "-")],
        });
        let resp = self
            .http
            .post(format!("{}/", self.url))
            .bearer_auth(token)
            .json(&body)
            .send()
            .await
            .map_err(|err| PushError::Request(err.to_string()))?;
        let status = resp.status().as_u16();
        if status >= 300 {
            return Err(PushError::Status(status));
        }
        Ok(())
    }

    /// Reserves each key before posting it. Failed posts use the pending
    /// retry queue. A host without its token leaves recent pushes queued.
    pub async fn deliver(
        &self,
        client: &PrismClient,
        notifications: &[Notification],
        now: i64,
    ) -> Result<usize, PushError> {
        if notifications.is_empty() || (!self.deferred && self.url.is_empty()) {
            return Ok(0);
        }
        let _guard = self.delivery.lock().await;
        let mut sent = client.pushed_keys().await?;
        let token = if self.deferred {
            None
        } else {
            (self.secrets)("PRISM_PUSH_TOKEN")
        };
        let queue_only = self.deferred || (self.require_token && token.is_none());
        if queue_only {
            sent.extend(client.pending_pushes().await?.into_iter().map(|n| n.key));
        }
        let mut posted = 0;
        for n in notifications {
            if !sent.insert(n.key.clone()) {
                continue;
            }
            if queue_only {
                if self.deferred || now - n.time <= PUSH_STALE_SECS {
                    client.queue_push(n, now).await?;
                }
                continue;
            }
            client.record_push(&n.key, now).await?;
            if let Some(token) = token.as_deref()
                && now - n.time <= PUSH_STALE_SECS
            {
                if let Err(err) = self.publish(token, n).await {
                    client.queue_push(n, now).await?;
                    self.note_failure(n, now, &err);
                    continue;
                }
                posted += 1;
            }
        }
        Ok(posted)
    }
}

impl Pusher {
    /// The leader delivers what hosts left ([`Pusher::deferred`]) and the
    /// outbox rows written with their events, oldest first, **at least
    /// once** each: the phone drops a message whose `key` it has handled
    /// (`SeenKeys` in the shared Kotlin core, `PrismPush.kt`), so a
    /// duplicate costs nothing, and a lost one is lost for good.
    ///
    /// - The row is the outbox: it goes only once its push is settled, and
    ///   its key is recorded in the same transaction
    ///   ([`PrismClient::settle_push`]). A crash or a failover before that,
    ///   even after the post, leaves the row, and the next leader posts it
    ///   again. A post ntfy timed out on may have gone out; it is retried.
    /// - One that no longer holds ([`still_current`]) is settled unposted.
    /// - A post that fails keeps the row and is tried again after
    ///   [`PENDING_PUSH_RETRY_FIRST_SECS`], doubling up to
    ///   [`PENDING_PUSH_RETRY_MAX_SECS`] (by `now`, not by ticks), while the
    ///   others go out meanwhile. It is settled with a log line once it no
    ///   longer holds, or once its posts have failed for
    ///   [`PENDING_PUSH_GIVE_UP_SECS`]: an ntfy that is down for minutes
    ///   loses nothing.
    /// - The retry state (`failing`) lives in this process's memory only;
    ///   a leader that restarts or fails over meanwhile starts the backoff
    ///   afresh and posts the row at once.
    ///
    /// Returns how many it posted.
    pub async fn deliver_pending(
        &self,
        client: &PrismClient,
        now: i64,
    ) -> Result<usize, PushError> {
        // Only the leader posts: a host's deferred pusher leaves the outbox.
        if self.deferred || self.url.is_empty() {
            return Ok(0);
        }
        let _guard = self.delivery.lock().await;
        let pending = client.pending_pushes().await?;
        if pending.is_empty() {
            return Ok(0);
        }
        let token = (self.secrets)("PRISM_PUSH_TOKEN");
        if self.require_token && token.is_none() {
            return Ok(0);
        }
        let mut posted = 0;
        for n in &pending {
            let failing = self
                .failing
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .get(&n.key)
                .copied();
            let post = match failing {
                // Waits for its next try; the row stays.
                Some(f) if now < f.next_at => continue,
                // An open question of the owner's keeps its push however
                // long ntfy fails: it settles when the question ends.
                Some(f) if now - f.first >= PENDING_PUSH_GIVE_UP_SECS && !asks_owner(n) => {
                    eprintln!(
                        "prism-worker: dropped push {} after {} failed posts over {} s",
                        n.key,
                        f.failures,
                        now - f.first
                    );
                    false
                }
                _ => {
                    let current = still_current(client, n, now).await?;
                    // Without PRISM_PUSH_TOKEN nothing is posted. An open
                    // question of the owner's (Prism's "launch again?"
                    // among them) keeps its row: the request waits on
                    // the answer, and restoring the token posts it.
                    if token.is_none() && current && asks_owner(n) {
                        continue;
                    }
                    token.is_some() && current
                }
            };
            if post && let Some(token) = token.as_deref() {
                if let Err(err) = self.publish(token, n).await {
                    self.note_failure(n, now, &err);
                    continue;
                }
                posted += 1;
            }
            self.failing
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .remove(&n.key);
            client.settle_push(&n.key, now).await?;
        }
        Ok(posted)
    }

    fn note_failure(&self, n: &Notification, now: i64, err: &PushError) {
        let mut failing = self
            .failing
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let f = failing.entry(n.key.clone()).or_insert(Failing {
            first: now,
            failures: 0,
            next_at: now,
        });
        f.failures += 1;
        f.next_at = now + retry_after(f.failures);
        eprintln!(
            "prism-worker: posting push {} failed ({} times since {} s ago), trying again in {} s: {err}",
            n.key,
            f.failures,
            now - f.first,
            f.next_at - now
        );
    }
}

/// Whether a push asks the owner something (a question, Prism's "launch
/// again?" among them): it stays pending, and is posted however late, for
/// as long as the question is open, never given up after
/// [`PENDING_PUSH_GIVE_UP_SECS`] or [`PENDING_PUSH_MAX_AGE_SECS`]. A request
/// waits on the answer.
fn asks_owner(n: &Notification) -> bool {
    n.kind == "agent.question"
}

/// Whether a pending push still announces something true at `now`: at most
/// [`PENDING_PUSH_MAX_AGE_SECS`] old (a question: whatever its age), and for
/// a condition, the condition still holds: a question still open, an agent
/// still running, a finished thread's turn neither taken back
/// (`thread.cleared`) nor superseded. A push of an event that ended something
/// (an agent finished) is current for [`PENDING_EVENT_MAX_AGE_SECS`] only.
/// An approval, which only an older host still announces, never is.
pub async fn still_current(
    client: &PrismClient,
    n: &Notification,
    now: i64,
) -> Result<bool, PrismError> {
    if now - n.time > PENDING_PUSH_MAX_AGE_SECS && !asks_owner(n) {
        return Ok(false);
    }
    let id = n.key.split_once(':').map(|(_, id)| id).unwrap_or_default();
    Ok(match n.kind.as_str() {
        "approval.pending" | "approval.closed" => false,
        "agent.question" => client.get_open_question(&n.question_id).await?.is_some(),
        "agent.started" => client
            .get_agent(&n.agent_id)
            .await?
            .is_some_and(|a| a.state != "done"),
        "thread.finished" => {
            now - n.time <= PENDING_EVENT_MAX_AGE_SECS
                && client
                    .list_thread_finishes(&[rocky_prism::THREAD_SENT])
                    .await?
                    .iter()
                    .any(|r| id == crate::threads::turn(r))
        }
        _ => now - n.time <= PENDING_EVENT_MAX_AGE_SECS,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;
    use std::sync::{Arc, Mutex};

    fn event(key: &str, title: &str, time: i64) -> Notification {
        Notification {
            kind: "agent.finished".into(),
            key: key.into(),
            time,
            title: title.into(),
            ..Notification::default()
        }
    }

    /// An ntfy at `url` that refuses titles `refused`, and answers 503 to
    /// everything while `down`; the titles it took, and how many posts it
    /// saw.
    struct Ntfy {
        url: String,
        posts: Arc<Mutex<Vec<String>>>,
        tries: Arc<std::sync::atomic::AtomicUsize>,
        down: Arc<std::sync::atomic::AtomicBool>,
    }

    impl Ntfy {
        async fn start() -> Self {
            let posts: Arc<Mutex<Vec<String>>> = Arc::default();
            let tries: Arc<std::sync::atomic::AtomicUsize> = Arc::default();
            let down: Arc<std::sync::atomic::AtomicBool> = Arc::default();
            let app = axum::Router::new().route(
                "/",
                axum::routing::post({
                    let (posts, tries, down) =
                        (Arc::clone(&posts), Arc::clone(&tries), Arc::clone(&down));
                    move |axum::Json(body): axum::Json<serde_json::Value>| {
                        let (posts, tries, down) =
                            (Arc::clone(&posts), Arc::clone(&tries), Arc::clone(&down));
                        async move {
                            tries.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                            if down.load(std::sync::atomic::Ordering::SeqCst) {
                                return axum::http::StatusCode::SERVICE_UNAVAILABLE;
                            }
                            let title = body["title"].as_str().unwrap_or_default().to_string();
                            if title == "refused" {
                                return axum::http::StatusCode::BAD_REQUEST;
                            }
                            posts.lock().expect("posts").push(title);
                            axum::http::StatusCode::OK
                        }
                    }
                }),
            );
            Self {
                url: crate::testutil::serve(app).await,
                posts,
                tries,
                down,
            }
        }

        fn posts(&self) -> Vec<String> {
            self.posts.lock().expect("posts").clone()
        }

        fn tries(&self) -> usize {
            self.tries.load(std::sync::atomic::Ordering::SeqCst)
        }
    }

    fn secrets() -> Secrets {
        Arc::new(|name: &str| (name == "PRISM_PUSH_TOKEN").then(|| "push".to_string()))
    }

    async fn pending_keys(client: &PrismClient) -> Vec<String> {
        client
            .pending_pushes()
            .await
            .expect("pending")
            .into_iter()
            .map(|n| n.key)
            .collect()
    }

    #[test]
    fn retries_back_off_from_five_seconds_to_five_minutes() {
        let waits: Vec<i64> = (1..=9).map(retry_after).collect();
        assert_eq!(waits, [5, 10, 20, 40, 80, 160, 300, 300, 300]);
        assert_eq!(retry_after(u32::MAX), PENDING_PUSH_RETRY_MAX_SECS);
    }

    /// Re-review 3: the outbox is at least once. The leader settles a
    /// pending push (records its key, drops its row) only after it posted
    /// it, retries one ntfy refuses without holding up the others, drops an
    /// event push older than an hour unposted, and a row left by a crash
    /// after the post, or after an older leader recorded it before posting,
    /// is posted again: the phone dedupes by key.
    #[tokio::test]
    async fn pending_pushes_go_out_at_least_once_and_never_block_or_arrive_late() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let ntfy = Ntfy::start().await;
        let pusher = Pusher::new(&ntfy.url, "prism-test", secrets());
        let now = 1_800_000_000;
        for n in [
            event("agent.finished:r", "refused", now),
            event("agent.finished:f", "fine", now),
            event(
                "agent.finished:old",
                "late",
                now - PENDING_EVENT_MAX_AGE_SECS - 1,
            ),
        ] {
            client.queue_push(&n, now).await.expect("queue");
        }

        // The refused one doesn't hold up the fine one; the late one is
        // settled unposted. Only what is settled is recorded.
        assert_eq!(
            pusher.deliver_pending(&client, now).await.expect("deliver"),
            1
        );
        assert_eq!(ntfy.posts(), ["fine"]);
        let keys = client.pushed_keys().await.expect("keys");
        for key in ["agent.finished:f", "agent.finished:old"] {
            assert!(keys.contains(key), "{key}");
        }
        assert!(!keys.contains("agent.finished:r"));
        assert_eq!(pending_keys(&client).await, ["agent.finished:r"]);
        // Not tried again before its backoff, however often the leader ticks.
        let tries = ntfy.tries();
        for t in [now + 2, now + 4] {
            assert_eq!(pusher.deliver_pending(&client, t).await.expect("wait"), 0);
        }
        assert_eq!(ntfy.tries(), tries);
        assert_eq!(
            pusher
                .deliver_pending(&client, now + 6)
                .await
                .expect("retry"),
            0
        );
        assert_eq!(ntfy.tries(), tries + 1);
        assert_eq!(pending_keys(&client).await, ["agent.finished:r"]);

        // The leader fails over while that one waits for its backoff, and
        // a crash left another row whose key an older leader recorded
        // before posting: the next leader posts both at once.
        let n = event("agent.finished:crash", "again", now);
        client.queue_push(&n, now).await.expect("queue");
        client.record_push(&n.key, now).await.expect("record");
        let next_leader = Pusher::new(&ntfy.url, "prism-test", secrets());
        assert_eq!(
            next_leader
                .deliver_pending(&client, now + 8)
                .await
                .expect("deliver"),
            1
        );
        assert_eq!(ntfy.posts(), ["fine", "again"]);
        assert_eq!(pending_keys(&client).await, ["agent.finished:r"]);
        client.close().await.expect("close");
    }

    /// A crash after the post and before the row is settled: the next
    /// leader posts it again (a duplicate the phone drops by its key), and
    /// the message names that key.
    #[tokio::test]
    async fn a_push_posted_before_a_crash_is_posted_again_with_its_key() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let bodies: Arc<Mutex<Vec<serde_json::Value>>> = Arc::default();
        let app = axum::Router::new().route(
            "/",
            axum::routing::post({
                let bodies = Arc::clone(&bodies);
                move |axum::Json(body): axum::Json<serde_json::Value>| {
                    let bodies = Arc::clone(&bodies);
                    async move {
                        bodies.lock().expect("bodies").push(body);
                        axum::http::StatusCode::OK
                    }
                }
            }),
        );
        let url = crate::testutil::serve(app).await;
        let now = 1_800_000_000;
        let n = event("agent.finished:t1", "done", now);
        client.queue_push(&n, now).await.expect("queue");
        // The first leader posts it and dies before it settles the row.
        Pusher::new(&url, "prism-test", secrets())
            .publish("push", &n)
            .await
            .expect("post");
        let next_leader = Pusher::new(&url, "prism-test", secrets());
        assert_eq!(
            next_leader
                .deliver_pending(&client, now + 2)
                .await
                .expect("deliver"),
            1
        );
        assert!(pending_keys(&client).await.is_empty());
        let bodies = bodies.lock().expect("bodies").clone();
        assert_eq!(bodies.len(), 2);
        for body in &bodies {
            let message: serde_json::Value =
                serde_json::from_str(body["message"].as_str().expect("message")).expect("json");
            assert_eq!(message["key"], "agent.finished:t1");
            assert_eq!(message["v"], 1);
        }
        client.close().await.expect("close");
    }

    /// Review 3, item 4: an ntfy that is down for two minutes loses nothing.
    /// The leader ticks every two seconds; the push is tried with a backoff
    /// (not every tick) and posted exactly once after ntfy is back, within
    /// one longest backoff.
    #[tokio::test]
    async fn a_push_survives_ntfy_down_for_two_minutes() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let ntfy = Ntfy::start().await;
        ntfy.down.store(true, std::sync::atomic::Ordering::SeqCst);
        let pusher = Pusher::new(&ntfy.url, "prism-test", secrets());
        let start = 1_800_000_000;
        client
            .queue_push(&event("agent.finished:a", "kept", start), start)
            .await
            .expect("queue");
        let mut posted_at = None;
        for t in (start..start + 600).step_by(2) {
            if t >= start + 120 {
                ntfy.down.store(false, std::sync::atomic::Ordering::SeqCst);
            }
            if pusher.deliver_pending(&client, t).await.expect("deliver") > 0 {
                assert!(posted_at.is_none(), "posted twice");
                posted_at = Some(t);
            }
        }
        let posted_at = posted_at.expect("posted once ntfy was back");
        assert!(
            (start + 120..=start + 120 + PENDING_PUSH_RETRY_MAX_SECS).contains(&posted_at),
            "posted {} s after the start",
            posted_at - start
        );
        assert_eq!(ntfy.posts(), ["kept"]);
        // Tried at 0, 5, 15, 35, 75 and 155 s: six posts, not one per tick.
        assert_eq!(ntfy.tries(), 6);
        assert!(pending_keys(&client).await.is_empty());
        client.close().await.expect("close");
    }

    /// Re-review 7: the push of an open owner question (Prism's "launch
    /// again?", which a request waits on) is never given up while the
    /// question is open: through an ntfy outage of more than a day it stays
    /// pending and is posted once ntfy is back. It settles, unposted, once
    /// the question is answered.
    #[tokio::test]
    async fn an_open_questions_push_outlasts_any_outage_and_settles_when_it_ends() {
        use rocky_prism::{Advance, LaunchRecord, LaunchState, PENDING_PUSH_MAX_AGE_SECS};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let ntfy = Ntfy::start().await;
        let pusher = Pusher::new(&ntfy.url, "prism-test", secrets());
        let start = 1_800_000_000;
        let ask = |id: &'static str| {
            let client = &client;
            async move {
                let record = LaunchRecord {
                    table: "agent_requests".into(),
                    request_id: id.into(),
                    state: LaunchState::Started,
                    host: "demo-tp".into(),
                    title: "clean up".into(),
                    started_at: start,
                    attempt: 1,
                    ..LaunchRecord::default()
                };
                let Advance::Done(started) = client
                    .advance_launch(None, &record, start)
                    .await
                    .expect("start")
                else {
                    panic!("start");
                };
                assert!(matches!(
                    client.ask_relaunch(&started, start).await.expect("ask"),
                    Advance::Done(_)
                ));
                started.question_id()
            }
        };
        let q1 = ask("r1").await;
        let q2 = ask("r2").await;
        ntfy.down.store(true, std::sync::atomic::Ordering::SeqCst);
        let end = start + PENDING_PUSH_MAX_AGE_SECS + 2 * PENDING_PUSH_GIVE_UP_SECS;
        let mut answered = false;
        for t in (start..end).step_by(60) {
            pusher.deliver_pending(&client, t).await.expect("deliver");
            if !answered && t >= start + 2 * PENDING_PUSH_GIVE_UP_SECS {
                client.answer_relaunch(&q2, false, t).await.expect("no");
                answered = true;
            }
        }
        let keys = pending_keys(&client).await;
        assert_eq!(keys, vec![format!("agent.question:{q1}")], "{keys:?}");
        assert!(ntfy.posts().is_empty());
        // ntfy is back: posted, late but while the owner still has to answer.
        ntfy.down.store(false, std::sync::atomic::Ordering::SeqCst);
        pusher
            .deliver_pending(&client, end + PENDING_PUSH_RETRY_MAX_SECS)
            .await
            .expect("deliver");
        assert_eq!(ntfy.posts(), vec!["Launch again?".to_string()]);
        assert!(pending_keys(&client).await.is_empty());
        client.close().await.expect("close");
    }

    /// Round-3 finding 6: without PRISM_PUSH_TOKEN the leader posts
    /// nothing, but an open "launch again?" question's push stays pending
    /// (the request waits on the answer); restoring the token posts it.
    /// Other pushes settle unposted, as before.
    #[tokio::test]
    async fn an_open_questions_push_waits_for_the_push_token() {
        use rocky_prism::{Advance, LaunchRecord, LaunchState};
        use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let ntfy = Ntfy::start().await;
        let has_token = Arc::new(AtomicBool::new(false));
        let token = Arc::clone(&has_token);
        let secrets: Secrets = Arc::new(move |name: &str| {
            (name == "PRISM_PUSH_TOKEN" && token.load(SeqCst)).then(|| "push".to_string())
        });
        let pusher = Pusher::new(&ntfy.url, "prism-test", secrets);
        let start = 1_800_000_000;
        let record = LaunchRecord {
            table: "agent_requests".into(),
            request_id: "r1".into(),
            state: LaunchState::Started,
            host: "demo-tp".into(),
            title: "clean up".into(),
            started_at: start,
            attempt: 1,
            ..LaunchRecord::default()
        };
        let Advance::Done(started) = client
            .advance_launch(None, &record, start)
            .await
            .expect("start")
        else {
            panic!("start");
        };
        assert!(matches!(
            client.ask_relaunch(&started, start).await.expect("ask"),
            Advance::Done(_)
        ));
        client
            .queue_push(&event("agent.finished:a", "dropped", start), start)
            .await
            .expect("queue");
        let question = format!("agent.question:{}", started.question_id());
        for t in [start, start + 60, start + 3600] {
            assert_eq!(
                pusher.deliver_pending(&client, t).await.expect("deliver"),
                0
            );
        }
        assert_eq!(pending_keys(&client).await, vec![question]);
        assert!(ntfy.posts().is_empty());
        has_token.store(true, SeqCst);
        assert_eq!(
            pusher
                .deliver_pending(&client, start + 3700)
                .await
                .expect("deliver"),
            1
        );
        assert_eq!(ntfy.posts(), vec!["Launch again?".to_string()]);
        assert!(pending_keys(&client).await.is_empty());
        client.close().await.expect("close");
    }

    /// A push ntfy keeps refusing is dropped after an hour of failures, and
    /// one whose condition ends is dropped as soon as it no longer holds.
    #[tokio::test]
    async fn a_failing_push_is_dropped_after_an_hour_or_once_it_no_longer_holds() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let ntfy = Ntfy::start().await;
        let pusher = Pusher::new(&ntfy.url, "prism-test", secrets());
        let start = 1_800_000_000;
        // A running agent's push stays current: only the hour drops it.
        client
            .save_agent(&rocky_prism::AgentRow {
                thread_id: "t1".into(),
                state: "active".into(),
                ..Default::default()
            })
            .await
            .expect("agent");
        let started = Notification {
            kind: "agent.started".into(),
            key: "agent.started:t1".into(),
            time: start,
            title: "refused".into(),
            agent_id: "t1".into(),
            ..Notification::default()
        };
        // An event a minute short of its hour: it stops holding first.
        let finished = event(
            "agent.finished:b",
            "refused",
            start - PENDING_EVENT_MAX_AGE_SECS + 60,
        );
        for n in [&started, &finished] {
            client.queue_push(n, start).await.expect("queue");
        }
        let mut gone = BTreeMap::new();
        for t in (start..start + 2 * PENDING_PUSH_GIVE_UP_SECS).step_by(2) {
            pusher.deliver_pending(&client, t).await.expect("deliver");
            let pending = pending_keys(&client).await;
            for key in ["agent.started:t1", "agent.finished:b"] {
                if !pending.iter().any(|k| k == key) {
                    gone.entry(key).or_insert(t - start);
                }
            }
        }
        let finished_gone = gone["agent.finished:b"];
        assert!(
            (60..60 + PENDING_PUSH_RETRY_MAX_SECS).contains(&finished_gone),
            "dropped after {finished_gone} s"
        );
        let started_gone = gone["agent.started:t1"];
        assert!(
            (PENDING_PUSH_GIVE_UP_SECS..PENDING_PUSH_GIVE_UP_SECS + PENDING_PUSH_RETRY_MAX_SECS)
                .contains(&started_gone),
            "dropped after {started_gone} s"
        );
        assert!(ntfy.posts().is_empty());
        client.close().await.expect("close");
    }
}
