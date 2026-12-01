//! The ntfy wake-up (Go's `push.go`). Only the leader posts. The phone wakes
//! up, syncs over Rocky and shows the notification from its replica; the
//! message is the same JSON the apps read today.
//!
//! A `prism host` runs the leader's code with a [`Pusher::deferred`]: each
//! push it makes becomes a pending-push row in the replica
//! ([`PrismClient::queue_push`]), which the leader delivers whenever it sees
//! it ([`Pusher::deliver_pending`]), after checking that what it announces
//! still holds. Pending pushes need the leader, which until P10 step 5 is a
//! cluster pod: while none leads, they wait in the replica.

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
    /// Failed posts per pending push, in this process's memory: after
    /// [`PENDING_PUSH_ATTEMPTS`] it is dropped, so one message ntfy refuses
    /// doesn't hold up the rest.
    attempts: std::sync::Mutex<std::collections::BTreeMap<String, u32>>,
}

/// How many times the leader tries to post one pending push.
pub const PENDING_PUSH_ATTEMPTS: u32 = 5;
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
            attempts: Default::default(),
        }
    }

    /// A pusher that leaves every push for the leader as a pending-push row
    /// ([`PrismClient::queue_push`]): what a `prism host` runs the leader's
    /// code with, whether or not the cluster is up. Nothing is lost when the
    /// host makes a transition the leader never sees as new, and nothing is
    /// posted twice: the leader records each key it posts.
    pub fn deferred(secrets: Secrets) -> Self {
        Self {
            deferred: true,
            ..Self::new("", "", secrets)
        }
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

    /// Posts each notification not posted yet and records it. Without a
    /// token, or when it is too old to matter, it is recorded unposted.
    pub async fn deliver(
        &self,
        client: &PrismClient,
        notifications: &[Notification],
        now: i64,
    ) -> Result<usize, PushError> {
        if notifications.is_empty() {
            return Ok(0);
        }
        let sent = client.pushed_keys().await?;
        if self.deferred {
            for n in notifications.iter().filter(|n| !sent.contains(&n.key)) {
                client.queue_push(n, now).await?;
            }
            return Ok(0);
        }
        let token = (self.secrets)("PRISM_PUSH_TOKEN");
        let mut posted = 0;
        for n in notifications {
            if sent.contains(&n.key) {
                continue;
            }
            if let Some(token) = token.as_deref()
                && now - n.time <= PUSH_STALE_SECS
            {
                self.publish(token, n).await?;
                posted += 1;
            }
            client.record_push(&n.key, now).await?;
        }
        Ok(posted)
    }
}

impl Pusher {
    /// The leader delivers what hosts left ([`Pusher::deferred`]), oldest
    /// first, at most once each:
    ///
    /// - A key already recorded is not posted (by this leader before a crash,
    ///   or by another before a failover); its row is forgotten.
    /// - One that no longer holds ([`still_current`]) is recorded unposted.
    /// - Otherwise its key is recorded **before** it is posted, so a crash
    ///   or a failover between the two loses that push rather than posting
    ///   it twice. A post that fails keeps the row and is tried again on the
    ///   next tick; after [`PENDING_PUSH_ATTEMPTS`] it is dropped with a log
    ///   line, and the others go out meanwhile.
    ///
    /// Returns how many it posted.
    pub async fn deliver_pending(
        &self,
        client: &PrismClient,
        now: i64,
    ) -> Result<usize, PushError> {
        let pending = client.pending_pushes().await?;
        if pending.is_empty() {
            return Ok(0);
        }
        let sent = client.pushed_keys().await?;
        let token = (self.secrets)("PRISM_PUSH_TOKEN");
        let mut posted = 0;
        for n in &pending {
            let tried = self
                .attempts
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .get(&n.key)
                .copied();
            let post = match tried {
                // Recorded by someone, and not a post of ours that failed.
                None if sent.contains(&n.key) => false,
                None => {
                    let post =
                        token.is_some() && !self.deferred && still_current(client, n, now).await?;
                    client.record_push(&n.key, now).await?;
                    post
                }
                Some(failed) if failed >= PENDING_PUSH_ATTEMPTS => {
                    eprintln!(
                        "prism-worker: dropped push {} after {failed} failed posts",
                        n.key
                    );
                    false
                }
                Some(_) => token.is_some() && still_current(client, n, now).await?,
            };
            if post && let Some(token) = token.as_deref() {
                if let Err(err) = self.publish(token, n).await {
                    let failed = {
                        let mut attempts = self
                            .attempts
                            .lock()
                            .unwrap_or_else(std::sync::PoisonError::into_inner);
                        let failed = attempts.entry(n.key.clone()).or_insert(0);
                        *failed += 1;
                        *failed
                    };
                    eprintln!(
                        "prism-worker: posting push {} failed ({failed}/{PENDING_PUSH_ATTEMPTS}): {err}",
                        n.key
                    );
                    continue;
                }
                posted += 1;
            }
            self.attempts
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .remove(&n.key);
            client.forget_pending_push(&n.key).await?;
        }
        Ok(posted)
    }
}

/// Whether a pending push still announces something true at `now`: at most
/// [`PENDING_PUSH_MAX_AGE_SECS`] old, and for a condition, the condition
/// still holds: an approval or a question still open, an agent still
/// running. A push of an event that ended something (an agent finished, an
/// approval closed) is current for [`PENDING_EVENT_MAX_AGE_SECS`] only.
pub async fn still_current(
    client: &PrismClient,
    n: &Notification,
    now: i64,
) -> Result<bool, PrismError> {
    if now - n.time > PENDING_PUSH_MAX_AGE_SECS {
        return Ok(false);
    }
    let id = n.key.split_once(':').map(|(_, id)| id).unwrap_or_default();
    Ok(match n.kind.as_str() {
        "approval.pending" => client.get_open_approval(id).await?.is_some(),
        "agent.question" => client.get_open_question(&n.question_id).await?.is_some(),
        "agent.started" => client
            .get_agent(&n.agent_id)
            .await?
            .is_some_and(|a| a.state != "done"),
        _ => now - n.time <= PENDING_EVENT_MAX_AGE_SECS,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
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

    /// Nitpick N1: the leader records a pending push's key before it posts
    /// it (at most once, also across a crash or a failover), retries one ntfy
    /// refuses without holding up the others, drops it after
    /// [`PENDING_PUSH_ATTEMPTS`], and drops an event push older than an hour.
    #[tokio::test]
    async fn pending_pushes_go_out_at_most_once_and_never_block_or_arrive_late() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let posts: Arc<Mutex<Vec<String>>> = Arc::default();
        let app = axum::Router::new().route(
            "/",
            axum::routing::post({
                let posts = Arc::clone(&posts);
                move |axum::Json(body): axum::Json<serde_json::Value>| {
                    let posts = Arc::clone(&posts);
                    async move {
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
        let url = crate::testutil::serve(app).await;
        let secrets: Secrets =
            Arc::new(|name: &str| (name == "PRISM_PUSH_TOKEN").then(|| "push".to_string()));
        let pusher = Pusher::new(&url, "prism-test", Arc::clone(&secrets));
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
        let pending_keys = || async {
            client
                .pending_pushes()
                .await
                .expect("pending")
                .into_iter()
                .map(|n| n.key)
                .collect::<Vec<_>>()
        };

        // The refused one doesn't hold up the fine one; the late one is
        // recorded unposted. Every key is recorded before any post.
        assert_eq!(
            pusher.deliver_pending(&client, now).await.expect("deliver"),
            1
        );
        assert_eq!(*posts.lock().expect("posts"), ["fine"]);
        let keys = client.pushed_keys().await.expect("keys");
        for key in ["agent.finished:r", "agent.finished:f", "agent.finished:old"] {
            assert!(keys.contains(key), "{key}");
        }
        assert_eq!(pending_keys().await, ["agent.finished:r"]);
        // Retried on each tick, then dropped after the fifth failure.
        for _ in 2..=PENDING_PUSH_ATTEMPTS {
            assert_eq!(
                pusher.deliver_pending(&client, now).await.expect("retry"),
                0
            );
            assert_eq!(pending_keys().await, ["agent.finished:r"]);
        }
        assert_eq!(pusher.deliver_pending(&client, now).await.expect("drop"), 0);
        assert!(pending_keys().await.is_empty());
        assert_eq!(*posts.lock().expect("posts"), ["fine"]);

        // A key recorded before its row went (a crash between recording and
        // posting, or the old leader's record after a failover): another
        // leader never posts it.
        let n = event("agent.finished:crash", "again", now);
        client.queue_push(&n, now).await.expect("queue");
        client.record_push(&n.key, now).await.expect("record");
        let next_leader = Pusher::new(&url, "prism-test", secrets);
        assert_eq!(
            next_leader
                .deliver_pending(&client, now)
                .await
                .expect("deliver"),
            0
        );
        assert!(pending_keys().await.is_empty());
        assert_eq!(*posts.lock().expect("posts"), ["fine"]);
        client.close().await.expect("close");
    }
}
