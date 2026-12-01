//! The ntfy wake-up (Go's `push.go`). Only the leader posts. The phone wakes
//! up, syncs over Rocky and shows the notification from its replica; the
//! message is the same JSON the apps read today.
//!
//! A `prism host` runs the leader's code with a [`Pusher::deferred`]: each
//! push it makes becomes a pending-push row in the replica
//! ([`PrismClient::queue_push`]), which the leader delivers whenever it sees
//! it ([`Pusher::deliver_pending`]), after checking that what it announces
//! still holds.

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
}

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
    /// first. Each is posted only if its key isn't recorded yet and what it
    /// announces still holds ([`still_current`]); either way its key is
    /// recorded (so it never goes out twice, and a stale one never goes
    /// out) and its row forgotten. Returns how many it posted.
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
            if !sent.contains(&n.key) {
                if let Some(token) = token.as_deref()
                    && !self.deferred
                    && still_current(client, n, now).await?
                {
                    self.publish(token, n).await?;
                    posted += 1;
                }
                client.record_push(&n.key, now).await?;
            }
            client.forget_pending_push(&n.key).await?;
        }
        Ok(posted)
    }
}

/// Whether a pending push still announces something true at `now`: at most
/// [`PENDING_PUSH_MAX_AGE_SECS`] old, and for a condition, the condition
/// still holds: an approval or a question still open, an agent still
/// running. Pushes of events that ended something (closed, finished) stay
/// true.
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
        _ => true,
    })
}
