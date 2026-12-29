#[derive(Debug, thiserror::Error)]
pub enum PrismError {
    #[error("{0}")]
    InvalidInput(String),
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    #[error("storage error: {0}")]
    Storage(String),
    #[error("storage error: {0}")]
    SchemaMismatch(String),
    /// A failure Rocky marks retryable, such as a table that is not writable
    /// while synced rows are still being imported (`Incomplete`). The same
    /// write usually succeeds moments later; see `retry_unavailable`.
    #[error("storage busy: {0}")]
    Unavailable(String),
    /// The replica file is from an older Rocky (an older replica format,
    /// `ErrorKind::UnsupportedGeneration`); Rocky left it untouched. The
    /// device sets it aside and joins again (a new invitation, or a link).
    #[error("{0}")]
    OldReplica(String),
    /// The replica can't be opened and Rocky says it can't repair it in
    /// place ([`is_broken_replica`]); Rocky left it untouched. A worker pod
    /// other than pod 0 sets it aside and joins again (`provision::open`).
    #[error("{0}")]
    BrokenReplica(String),
    /// Rocky found an interrupted enrollment and no installed database.
    #[error("storage error: {0}")]
    JoinUnfinished(String),
    /// Rocky refused a write because this device's retained history reached
    /// `RetentionLimits::hard_bytes` (`ErrorKind::HistoryFull`). Rocky calls
    /// it retryable, but it lasts until an admin seals and this device
    /// installs the newer checkpoint or compacts, so nothing retries it at
    /// once (`retry_unavailable`); a worker whose replica refuses writes
    /// gives up the lease ([`crate::PrismClient::leader_ready`]).
    #[error("storage full: {0}")]
    HistoryFull(String),
    /// This device's access ran out or was withdrawn ([`is_locked`]). The
    /// replica is intact and stays open, but refuses reads, writes and its
    /// status until a sync with an admin device renews the access. Nothing
    /// retries it at once, and nothing joins again because of it.
    #[error("locked until the next sync with an admin device: {0}")]
    Locked(String),
}

/// Whether Rocky says this replica is inconsistent for good, so it has to be
/// moved aside and the device has to join again. The one place that decides
/// it, by Rocky's typed `ErrorKind`, never by its message. A retryable or
/// transient kind never is, and a replica Rocky repairs while opening (Rocky
/// #132) opens normally.
///
/// Only `ErrorKind::ReplicaDiverged` (Rocky v0.1.0-beta.28, code
/// `replica_diverged`, never retryable): a replica's open-time verification
/// found the copy contradicting its own history, meaning "move the directory
/// aside and join again as a new device". It also covers replicas broken by
/// Rocky's own upgrade bugs, which a later Rocky release may open again, so
/// the directory is set aside and never deleted. This keys on that kind
/// alone, never on `Storage` (which I/O, SQLite and durability failures
/// share), `Rejected` (a peer's rejected message too) or on message text.
pub fn is_broken_replica(kind: &rocky_sdk::ErrorKind) -> bool {
    matches!(kind, rocky_sdk::ErrorKind::ReplicaDiverged)
}

/// Whether Rocky keeps this replica locked until a sync renews the device's
/// access. Unlike `ErrorKind::Removed` this passes by itself, so it is neither
/// a removed device nor a broken replica.
pub fn is_locked(kind: &rocky_sdk::ErrorKind) -> bool {
    matches!(
        kind,
        rocky_sdk::ErrorKind::CredentialsExpired | rocky_sdk::ErrorKind::CredentialsWithdrawn
    )
}

/// What [`PrismError::BrokenReplica`] says.
pub(crate) fn broken_replica(err: &rocky_sdk::Error) -> PrismError {
    PrismError::BrokenReplica(format!(
        "This device's replica can't be opened and Rocky can't repair it ({err}); it has to \
         join again with a fresh replica and a new invitation."
    ))
}

/// What [`PrismError::OldReplica`] says.
pub(crate) fn old_replica(err: &rocky_sdk::Error) -> PrismError {
    PrismError::OldReplica(format!(
        "This device's replica is from an older Rocky version ({err}); it has to join again \
         with a fresh replica and a new invitation."
    ))
}

impl From<rocky_sdk::Error> for PrismError {
    fn from(err: rocky_sdk::Error) -> Self {
        if matches!(err.kind(), rocky_sdk::ErrorKind::UnsupportedGeneration) {
            old_replica(&err)
        } else if is_broken_replica(err.kind()) {
            broken_replica(&err)
        } else if matches!(err.kind(), rocky_sdk::ErrorKind::SchemaMismatch { .. }) {
            PrismError::SchemaMismatch(err.to_string())
        } else if matches!(err.kind(), rocky_sdk::ErrorKind::JoinUnfinished) {
            PrismError::JoinUnfinished(err.to_string())
        } else if matches!(err.kind(), rocky_sdk::ErrorKind::HistoryFull) {
            PrismError::HistoryFull(err.to_string())
        } else if is_locked(err.kind()) {
            PrismError::Locked(err.to_string())
        } else if err.retryable() {
            PrismError::Unavailable(err.to_string())
        } else {
            PrismError::Storage(err.to_string())
        }
    }
}

impl PrismError {
    /// Rocky refused a read or write because this replica doesn't hold
    /// everything the table depends on yet (`Unavailable::Incomplete`). Unlike
    /// a busy database this lasts until the missing operations arrive, and for
    /// a node whose author log forked, forever. Rocky's SQL failure carries the
    /// reason only in its message.
    pub fn is_incomplete(&self) -> bool {
        matches!(self, PrismError::Unavailable(message) | PrismError::Storage(message)
            if message.contains("is not available: Incomplete"))
    }
}

#[cfg(test)]
mod broken_replica_tests {
    use rocky_sdk::ErrorKind;

    /// No kind Rocky has today means "move the replica aside": not `Storage`
    /// (real I/O failures too), not `Rejected`, not any other. The rejoin path
    /// waits for Rocky's dedicated kind.
    #[test]
    fn only_a_diverged_replica_is_set_aside() {
        assert!(super::is_broken_replica(&ErrorKind::ReplicaDiverged));
        for kind in [
            ErrorKind::Storage,
            ErrorKind::Rejected,
            ErrorKind::StoreSuperseded,
            ErrorKind::UnsupportedGeneration,
            ErrorKind::Internal,
            ErrorKind::Busy,
            ErrorKind::Conflict,
            ErrorKind::Closed,
            ErrorKind::NoDatabase,
            ErrorKind::JoinUnfinished,
            ErrorKind::HistoryFull,
            ErrorKind::Quota,
            ErrorKind::Removed,
            ErrorKind::CredentialsExpired,
            ErrorKind::CredentialsWithdrawn,
            ErrorKind::Remote { retryable: false },
        ] {
            assert!(!super::is_broken_replica(&kind), "{kind:?}");
        }
    }

    /// Expired or withdrawn access waits for a sync. A removed device and a
    /// superseded store don't come back that way.
    #[test]
    fn only_a_device_that_renews_its_access_is_locked() {
        assert!(super::is_locked(&ErrorKind::CredentialsExpired));
        assert!(super::is_locked(&ErrorKind::CredentialsWithdrawn));
        for kind in [
            ErrorKind::Removed,
            ErrorKind::StoreSuperseded,
            ErrorKind::ReplicaDiverged,
            ErrorKind::Storage,
            ErrorKind::Busy,
        ] {
            assert!(!super::is_locked(&kind), "{kind:?}");
        }
    }
}
