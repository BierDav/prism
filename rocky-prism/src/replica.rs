//! The Rocky database a [`crate::PrismClient`] writes through, and what its
//! writes last found.
//!
//! Rocky refuses every new row once this device's retained history reaches
//! `RetentionLimits::hard_bytes` (`ErrorKind::HistoryFull`), until an admin
//! seals and this device installs the newer checkpoint or compacts. Reads
//! still succeed, and on an admin device Rocky's status raises no alert for
//! it, so a worker whose replica was full kept passing the leader's readiness
//! probe and kept the lease while every leader write failed: alert #45 (a
//! watched CI workflow that had long passed again) stayed open for days.
//! Each write here notes such a refusal, and
//! [`crate::PrismClient::leader_ready`] fails while one is recent, so the
//! worker gives the lease to one whose replica still takes writes.

use crate::types::PrismError;
use rocky_sdk::{Database, ErrorKind, Transaction};
use std::any::Any;
use std::ops::Deref;
use std::sync::Mutex;
use std::time::{Duration, Instant};

/// How long after a write was refused for full history the replica counts as
/// full. A leader writes every minute or so (its mark, reconciliation,
/// pushes), so a full replica keeps refusing well within this; a replica that
/// was relieved stops counting as full this long after its last refusal.
pub const HISTORY_FULL_HOLD: Duration = Duration::from_secs(120);

pub(crate) struct Replica {
    db: Database,
    /// When a write was last refused for full history.
    refused_full: Mutex<Option<Instant>>,
}

impl Replica {
    pub(crate) fn new(db: Database) -> Self {
        Self {
            db,
            refused_full: Mutex::new(None),
        }
    }

    /// [`Database::write`], noting a refusal for full history.
    pub(crate) async fn write<T, E>(
        &self,
        body: impl AsyncFnOnce(&mut Transaction) -> Result<T, E>,
    ) -> Result<T, E>
    where
        E: From<rocky_sdk::Error> + 'static,
    {
        let result = self.db.write(body).await;
        if let Err(err) = &result
            && is_history_full(err)
        {
            self.note_history_full(Instant::now());
        }
        result
    }

    pub(crate) fn note_history_full(&self, at: Instant) {
        *self.refused_full.lock().expect("refused_full") = Some(at);
    }

    /// Whether a write was refused for full history within
    /// [`HISTORY_FULL_HOLD`] of `now`.
    pub(crate) fn history_full(&self, now: Instant) -> bool {
        self.refused_full
            .lock()
            .expect("refused_full")
            .is_some_and(|at| now.saturating_duration_since(at) < HISTORY_FULL_HOLD)
    }
}

impl Deref for Replica {
    type Target = Database;

    fn deref(&self) -> &Database {
        &self.db
    }
}

/// Whether a write's error is Rocky's `HistoryFull`, as Rocky's own error or
/// after the write's body turned it into a [`PrismError`].
fn is_history_full<E: 'static>(err: &E) -> bool {
    let any: &dyn Any = err;
    if let Some(err) = any.downcast_ref::<rocky_sdk::Error>() {
        return matches!(err.kind(), ErrorKind::HistoryFull);
    }
    matches!(
        any.downcast_ref::<PrismError>(),
        Some(PrismError::HistoryFull(_))
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_full_history_counts() {
        assert!(is_history_full(&PrismError::HistoryFull("full".into())));
        assert!(!is_history_full(&PrismError::Unavailable("busy".into())));
        assert!(!is_history_full(&PrismError::Storage("io".into())));
        assert!(!is_history_full(&"history full"));
    }

    /// Alert #45: a replica that refuses writes for full history fails the
    /// leader's readiness probe, though its reads still succeed.
    #[cfg(feature = "test-support")]
    #[tokio::test]
    async fn a_full_replica_is_not_ready_to_lead() {
        let dir = tempfile::tempdir().unwrap();
        let client = crate::PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        client.leader_ready().await.unwrap();
        let before = client.limit_history(1).await.unwrap();
        assert_eq!(before, 64 * 1024 * 1024);
        let refused = client.mark_leader("prism-worker-0", 1_796_800_000).await;
        assert!(
            matches!(refused, Err(PrismError::HistoryFull(_))),
            "{refused:?}"
        );
        let probe = client.leader_ready().await;
        assert!(
            matches!(probe, Err(PrismError::HistoryFull(_))),
            "{probe:?}"
        );
        // A higher limit lets it write again without a restart; it leads
        // again once HISTORY_FULL_HOLD is over.
        assert_eq!(client.limit_history(1 << 30).await.unwrap(), 1);
        client
            .mark_leader("prism-worker-0", 1_796_800_000)
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn a_refusal_counts_for_the_hold_then_lapses() {
        let dir = tempfile::tempdir().unwrap();
        let client = crate::PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        let now = Instant::now();
        assert!(!client.db.history_full(now));
        client.db.note_history_full(now);
        assert!(client.db.history_full(now));
        assert!(
            client
                .db
                .history_full(now + HISTORY_FULL_HOLD - Duration::from_secs(1))
        );
        assert!(!client.db.history_full(now + HISTORY_FULL_HOLD));
    }
}
