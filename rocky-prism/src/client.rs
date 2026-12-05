use crate::enroll::{
    Recorded, clear_join_intent, contact_node, has_join_intent, has_only_join_identity,
    invitation_recorded, invitation_unknown, load_identity, matches_invitation,
    promote_join_intent, read_recorded, save_identity, save_invitation_hash, save_join_intent,
    save_root, sync_directory, unfinished_join_with, write_marker,
};
use crate::rank::{
    PLACEMENT_BURN_WINDOW_SECS, PROFILE_ENTRY_INSTANCE, accepts_new_work, compute_burn_rate,
    expand_profile_references, guess_driver, is_profile_entry, live_used, model_key,
    parse_placement_time, placement_compact_target, placement_compact_window_start,
    placement_drain_target, placement_move_target, placement_waits_for_reset,
    rank_placement_profile, referenced_profiles, same_placement_entry, selection_for_entry,
    vienna_tz,
};
use crate::restart::{
    DelegateRestartOutcome, INSTRUCTION_KIND_MOVE, INSTRUCTION_KIND_RESTART, RESTART_BACKOFF_SECS,
    RESTART_MAX_AGE_SECS, classify_restart_cause, evaluate_delegate_restart,
    extract_restart_run_id, restart_gave_up_id, restart_instruction_id, restart_prompt,
};
use crate::schema::prism_schema;
use crate::types::{
    PLACEMENT_ROLES, PlacementAccountLimit, PlacementActions, PlacementActiveHours,
    PlacementEntryDecision, PlacementEntryInput, PlacementEntryRow, PlacementEntryView,
    PlacementHostModel, PlacementLoad, PlacementModelReasoningView, PlacementModelView,
    PlacementMoveRow, PlacementMoveView, PlacementPolicy, PlacementProfileRow,
    PlacementProfileView, PlacementRestartGaveUp, PlacementSample, PlacementSelection,
    PlacementSyncActions, PlacementSyncCapabilities, PlacementSyncEntryResp, PlacementSyncModel,
    PlacementSyncMoveResp, PlacementSyncProfileResp, PlacementSyncRequest, PlacementSyncResponse,
    PlacementSyncThread, PlacementUsageReading, PlacementUsageSnapshot, PlacementView,
    PlacementWindow, PrismError, PutPlacementEntryInput, PutPlacementProfileRequest,
    SetPlacementActionsRequest, UsageByAccount,
};
use crate::weekly::{
    ANTIGRAVITY, WeeklyActivation, WeeklyActivationState, WeeklyActivationStep, account_of,
    antigravity_activation_model, is_third_party_model, weekly_activation_step,
};
use chrono::{DateTime, SecondsFormat, Utc};
use rocky_sdk::{
    Access, Configuration, Database, IdentityKey, InvitationCode, Invite, Network, SqlValue,
    SyncMode, params,
};
use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;

/// What opening an absent or empty directory does.
/// A missing or empty directory: no replica in it yet.
fn dir_is_empty(directory: &str) -> bool {
    !Path::new(directory).exists()
        || std::fs::read_dir(directory)
            .map(|mut d| d.next().is_none())
            .unwrap_or(true)
}

enum First<'a> {
    Create,
    Join { invitation: &'a str, replace: bool },
}

/// What [`PrismClient::probe_installed`] finds in a directory that records
/// neither an invitation digest nor a join intent.
enum Probe {
    /// Rocky opened an installed replica: its invitation is unknown.
    Installed(Database),
    /// Rocky's own join intent is there: resumed in place.
    JoinUnfinished,
    /// No installed replica (`NoDatabase`), or one from an older Rocky
    /// (`UnsupportedGeneration`): re-enrolled through a staged join.
    NotInstalled,
}

/// Where [`PrismClient::open_invited`] stages a re-enrollment of
/// `<directory>`: `<directory>-invite-stage/replica`, its `joining` marker
/// (the digest of the invitation it joins with, written before Rocky is
/// called) and its `ready` marker (the same digest, once the join reopened),
/// and `<directory>-invite-backup` for the old replica while they swap.
/// Fixed names, so a stopped attempt is found and resumed or finished.
struct StagedJoin {
    directory: PathBuf,
    stage: PathBuf,
    backup: PathBuf,
}

impl StagedJoin {
    fn of(directory: &Path) -> Self {
        let name = directory.display().to_string();
        let name = name.trim_end_matches('/');
        Self {
            directory: PathBuf::from(name),
            stage: PathBuf::from(format!("{name}-invite-stage")),
            backup: PathBuf::from(format!("{name}-invite-backup")),
        }
    }

    fn replica(&self) -> PathBuf {
        self.stage.join("replica")
    }

    fn ready(&self) -> PathBuf {
        self.stage.join("ready")
    }

    fn joining(&self) -> PathBuf {
        self.stage.join("joining")
    }

    fn parent(&self) -> &Path {
        self.directory
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or(Path::new("."))
    }

    /// Removes a staging attempt for another invitation.
    fn clear(&self) -> Result<(), PrismError> {
        match std::fs::remove_dir_all(&self.stage) {
            Ok(()) => sync_dir(self.parent()),
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(storage_err(err)),
        }
    }
}

fn sync_dir(path: &Path) -> Result<(), PrismError> {
    sync_directory(path)
}

fn rename_synced(from: &Path, to: &Path, parent: &Path) -> Result<(), PrismError> {
    std::fs::rename(from, to).map_err(|err| {
        PrismError::Storage(format!(
            "could not move {} to {}: {err}",
            from.display(),
            to.display()
        ))
    })?;
    sync_dir(parent)?;
    if let Some(source) = from.parent().filter(|p| *p != parent) {
        sync_dir(source)?;
    }
    Ok(())
}

/// Puts the old replica back from [`StagedJoin::backup`] when a swap for
/// another invitation stopped with the data directory empty and the backup
/// is the replica of the invitation presented now (`digest`): an operator
/// went back to the old invitation. Nothing is deleted.
fn restore_backup(staged: &StagedJoin, digest: &str) -> Result<(), PrismError> {
    if dir_is_empty(&staged.directory.display().to_string())
        && invitation_recorded(&staged.backup) == Recorded::Digest(digest.to_owned())
    {
        if staged.directory.exists() {
            std::fs::remove_dir(&staged.directory).map_err(storage_err)?;
        }
        rename_synced(&staged.backup, &staged.directory, staged.parent())?;
    }
    Ok(())
}

/// Swaps a staged replica marked `ready` in, from where a stop left it: the
/// old replica to the backup, the staged one into place, then the backup and
/// the staging go. Each rename is synced; the marker goes only once the new
/// replica is in place.
fn finish_staged_swap(staged: &StagedJoin) -> Result<(), PrismError> {
    let parent = staged.parent().to_path_buf();
    let replica = staged.replica();
    if replica.try_exists().map_err(storage_err)? {
        if !dir_is_empty(&staged.directory.display().to_string()) {
            if staged.backup.try_exists().map_err(storage_err)? {
                return Err(PrismError::Storage(format!(
                    "{} and {} both hold a replica while {} waits to replace them; keeping all three",
                    staged.directory.display(),
                    staged.backup.display(),
                    replica.display()
                )));
            }
            rename_synced(&staged.directory, &staged.backup, &parent)?;
        } else if staged.directory.exists() {
            std::fs::remove_dir(&staged.directory).map_err(storage_err)?;
        }
        rename_synced(&replica, &staged.directory, &parent)?;
    } else if dir_is_empty(&staged.directory.display().to_string()) {
        return Err(PrismError::Storage(format!(
            "{} is marked ready but holds no replica, and {} is empty; keeping {} for a person \
             to look at",
            staged.stage.display(),
            staged.directory.display(),
            staged.backup.display()
        )));
    }
    clear_after_install(staged)
}

/// What a finished swap leaves once the new replica is in place: the backup
/// (the old replica), then the staging. The backup goes first: while the
/// staging is there, a stop in between brings the next open back to finish.
fn clear_after_install(staged: &StagedJoin) -> Result<(), PrismError> {
    let parent = staged.parent();
    match std::fs::remove_dir_all(&staged.backup) {
        Ok(()) => sync_dir(parent)?,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(err) => return Err(storage_err(err)),
    }
    match std::fs::remove_dir_all(&staged.stage) {
        Ok(()) => sync_dir(parent),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(err) => Err(storage_err(err)),
    }
}

fn missing_before_join(err: &rocky_sdk::Error, directory: &Path) -> bool {
    matches!(err.kind(), rocky_sdk::ErrorKind::NoDatabase)
        && (has_join_intent(directory) || has_only_join_identity(directory))
}

/// How long a report with running threads counts: its host refreshes it
/// every [`HOST_SEEN_REFRESH_SECS`] while they run, so a host that went
/// away stops counting them within this on every replica.
const PLACEMENT_FRESH_REPORT_SECS: i64 = 15 * 60;
/// How long a report without running threads counts. Nothing in it needs
/// evicting (it adds no load), so an idle host refreshes it only every
/// [`HOST_IDLE_REFRESH_SECS`], and an idle mesh writes ~nothing: its
/// catalog stays known for up to this long after its T3 went away.
const PLACEMENT_IDLE_FRESH_REPORT_SECS: i64 = 12 * 60 * 60;
/// How often an account with unchanged usage gets a new burn-rate sample.
const PLACEMENT_SAMPLE_EVERY_SECS: i64 = 5 * 60;
const PLACEMENT_DAY_REPORT_SECS: i64 = 24 * 60 * 60;
const PLACEMENT_MOVE_COOLDOWN_SECS: i64 = 2 * 60;
/// How old a ClickHouse reading may be and still rank as the account's usage.
/// The gateway reads each account every few minutes; past this, the host's
/// own reading counts, and the old reading only as a floor until its window
/// resets ([`usage_readings`]).
pub const USAGE_FRESH_SECS: i64 = 20 * 60;
/// Why a model whose gateway account is turned off is skipped
/// (`AccountUsage::disabled`).
pub const GATEWAY_DISABLED: &str = "the gateway turned its account off";
/// How often the apps' usage snapshot may change unless an account ran out
/// or came back: each change replicates everywhere.
const USAGE_SNAPSHOT_EVERY_SECS: i64 = 5 * 60;
/// How long an account's new state (ran out, came back, turned off or on)
/// must hold on the leader before it skips [`USAGE_SNAPSHOT_EVERY_SECS`].
const USAGE_STATE_SETTLE_SECS: i64 = 60;
/// How far apart two readings' resets may be and still be the same window:
/// sources compute a reset from "resets in N seconds" and disagree by a
/// little, while a new window resets hours after the one before.
const RESET_JITTER_SECS: i64 = 10 * 60;
/// How long a session window lasts.
const SESSION_WINDOW_SECS: i64 = 5 * 60 * 60;
/// How long a weekly window lasts.
const WEEKLY_WINDOW_SECS: i64 = 7 * 24 * 60 * 60;
/// The setting that holds the apps' [`PlacementUsageSnapshot`].
const SETTING_PLACEMENT_USAGE: &str = "placement_usage";

const ACTION_ALERT_FIX: &str = "alert-fix";
const ACTION_TEXT_GENERATION: &str = "text-generation";

const POLICY_SWITCH_AT: &str = "switch_at_percent";
const POLICY_WEEKLY_SLACK: &str = "weekly_slack_sessions";
const POLICY_ACTIVE_HOURS: &str = "active_hours";
const POLICY_WEEKLY_MOVE_SLACK: &str = "weekly_move_slack_sessions";
/// Per account, what [`PrismClient::due_weekly_activations`] keeps
/// (`crate::weekly::WeeklyActivationState`), as `weekly_activation:<account>`.
const POLICY_WEEKLY_ACTIVATION: &str = "weekly_activation:";
/// Per account, its temporary limit (`PlacementAccountLimit`), as
/// `account_limit:<account>`.
const POLICY_ACCOUNT_LIMIT: &str = "account_limit:";

pub struct PrismClient {
    pub(crate) db: Arc<Database>,
    /// Serialises this process's alert writes (webhooks, reconciliation, actions).
    pub(crate) alerts_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's machine event reports (`record_host_event`).
    pub(crate) events_lock: tokio::sync::Mutex<()>,
    /// Burn-rate samples per model key, kept in memory only: every replicated
    /// write grows Rocky's history, and each worker sees enough syncs to keep
    /// its own over `PLACEMENT_BURN_WINDOW_SECS`.
    samples: std::sync::Mutex<BTreeMap<String, Vec<PlacementSample>>>,
    /// Host-reported usage per model key and reporting machine (for pooled
    /// models like `agy-pro/*` that have no single-account ClickHouse row),
    /// kept in memory so a host that reports no usage inherits another
    /// host's recent reading. Each key reads as the worst of its machines'
    /// fresh readings ([`worst_window`]), whichever machine synced last.
    host_usage: std::sync::Mutex<HostUsage>,
    /// What each snapshot model last read as (ran out per window, blocked)
    /// and since when, in memory: a change skips the snapshot's rate limit
    /// only once it held for [`USAGE_STATE_SETTLE_SECS`].
    usage_states: std::sync::Mutex<BTreeMap<String, (UsageState, i64)>>,
    /// Active Lease generation for writing the apps' usage snapshot (0 when
    /// this process is not the leader). Only the leader sets a non-zero
    /// generation ([`PrismClient::set_usage_writer_generation`]); every other
    /// worker and every host only reads it.
    usage_writer: std::sync::atomic::AtomicU64,
    placement_usage_changed: tokio::sync::watch::Sender<()>,
    /// Serialises this process's writes of assistant conversations.
    pub(crate) assistant_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's publication writes (publications.rs).
    pub(crate) publications_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's memory writes (memories.rs), so the version
    /// a write checks is still the current one when it writes.
    pub(crate) memories_lock: tokio::sync::Mutex<()>,
    pub(crate) micro_apps_lock: tokio::sync::Mutex<()>,
    /// What this process's probes of the hosts' `/health` found
    /// ([`crate::hosts::HostLiveness`]): kept in memory only, since every
    /// replicated write costs every replica, phones included.
    pub(crate) liveness: std::sync::Mutex<crate::hosts::HostLiveness>,
    /// The requests a runner of this process is launching now
    /// ([`PrismClient::launch_guard`]).
    pub(crate) launching: std::sync::Mutex<std::collections::BTreeSet<String>>,
}

impl PrismClient {
    /// Opens an existing Rocky database at `directory`, or creates a new one if absent/empty.
    pub async fn open_or_create(
        directory: String,
        network: Option<Network>,
    ) -> Result<Self, PrismError> {
        Self::open_with(&directory, network, First::Create).await
    }

    /// Opens an existing Rocky database at `directory`, or joins an existing
    /// database using `invitation` (from [`PrismClient::invite`]) if the
    /// directory is absent/empty or has an unfinished join.
    pub async fn open_invited(
        directory: String,
        invitation: String,
        network: Option<Network>,
    ) -> Result<Self, PrismError> {
        Self::open_with_invitation(&directory, &invitation, network, true).await
    }

    /// Joins or resumes enrollment without clearing the directory when the
    /// invitation changes. Automatic enrollment uses this after checking
    /// that it is provisioning a new or unfinished replica.
    pub async fn join_invited(
        directory: &str,
        invitation: &str,
        network: Option<Network>,
    ) -> Result<Self, PrismError> {
        Self::open_with_invitation(directory, invitation, network, false).await
    }

    async fn open_with_invitation(
        directory: &str,
        invitation: &str,
        network: Option<Network>,
        replace: bool,
    ) -> Result<Self, PrismError> {
        let networked = network.is_some();
        if replace {
            Self::resume_staged_join(Path::new(directory), invitation.trim(), network.clone())
                .await?;
        }
        let client = Self::open_with(
            directory,
            network,
            First::Join {
                invitation: invitation.trim(),
                replace,
            },
        )
        .await?;
        if networked {
            client
                .db
                .set_sync(SyncMode::Live)
                .await
                .map_err(storage_err)?;
        }
        Ok(client)
    }

    /// [`PrismClient::open_invited`], then [`PrismClient::add_peers`].
    /// Returns the client and how many peers it added.
    pub async fn open_invited_with_peers(
        directory: String,
        invitation: String,
        network: Option<Network>,
        peers: Vec<String>,
    ) -> Result<(Self, u32), PrismError> {
        let client = Self::open_invited(directory, invitation, network).await?;
        let added = client.add_peers(peers).await?;
        Ok((client, added))
    }

    async fn open_with(
        directory: &str,
        network: Option<Network>,
        first: First<'_>,
    ) -> Result<Self, PrismError> {
        let dir_path = Path::new(directory);
        let schema = prism_schema()?;
        let is_empty = dir_is_empty(directory);
        // Never clear a directory that already holds a replica in order to
        // join in place. When re-enrolling with a different invitation, stage
        // and verify the new join in a sibling directory first, then swap.
        let invitation_hash = match first {
            First::Join {
                invitation,
                replace,
            } => {
                let hash = crate::sha256_hex(invitation);
                // A replica whose invitation is unknown (an empty or cut-short
                // digest) is opened in place, never re-enrolled on a guess:
                // the invitation presented may be the one it spent.
                if replace
                    && !is_empty
                    && !has_join_intent(dir_path)
                    && !has_only_join_identity(dir_path)
                    && !invitation_unknown(dir_path)
                    && !invitation_recorded(dir_path).is(invitation)
                {
                    let _: InvitationCode = invitation.parse().map_err(|e| {
                        PrismError::InvalidInput(format!("invalid invitation code: {e}"))
                    })?;
                    // No digest and no join intent: an older Prism may have
                    // stopped between Rocky's join and writing the digest.
                    // Rocky decides by its error kind whether a replica is
                    // installed here; one is opened in place, its invitation
                    // unknown, like an empty digest.
                    if invitation_recorded(dir_path) != Recorded::Absent {
                        return Self::replace_by_staged_join(directory, invitation, network).await;
                    }
                    match Self::probe_installed(directory, network.clone()).await? {
                        Probe::Installed(db) => {
                            eprintln!(
                                "prism: replica: {directory} records no invitation digest; \
                                 opening it in place instead of re-enrolling on a guess"
                            );
                            return Ok(Self::from_database(db));
                        }
                        // Rocky's own join intent: resumed in place below.
                        Probe::JoinUnfinished => {}
                        Probe::NotInstalled => {
                            return Self::replace_by_staged_join(directory, invitation, network)
                                .await;
                        }
                    }
                }
                Some(hash)
            }
            First::Create => None,
        };
        let mut config = Configuration::new(directory, &schema).map_err(storage_err)?;
        if let Some(net) = network {
            config = config.network(net);
        }
        let identity = match (load_identity(dir_path)?, &first) {
            (Some(identity), _) => Some(identity),
            // Rocky's join signs with the joiner's own person key: mint it and
            // keep its phrase first, so a join that has to resume uses it again.
            (None, First::Join { .. }) => {
                save_join_intent(dir_path, invitation_hash.as_deref().unwrap_or_default())?;
                let identity = IdentityKey::generate();
                save_identity(dir_path, &identity)?;
                Some(Arc::new(identity))
            }
            (None, First::Create) => None,
        };
        if let Some(identity) = identity {
            config = config.identity(identity);
        }
        let db = match (is_empty, first) {
            (false, First::Join { invitation, .. }) => match config.open().await {
                Ok(db) => {
                    promote_join_intent(dir_path)?;
                    db
                }
                Err(err)
                    if matches!(err.kind(), rocky_sdk::ErrorKind::JoinUnfinished)
                        || missing_before_join(&err, dir_path) =>
                {
                    let code: InvitationCode = invitation.parse().map_err(|e| {
                        PrismError::InvalidInput(format!("invalid invitation code: {e}"))
                    })?;
                    save_join_intent(dir_path, invitation_hash.as_deref().unwrap_or_default())?;
                    let database = config.join(&code).await.map_err(storage_err)?;
                    if let Some(hash) = &invitation_hash {
                        save_invitation_hash(dir_path, hash)?;
                    }
                    clear_join_intent(dir_path)?;
                    database
                }
                Err(err) => return Err(storage_err(err)),
            },
            (false, First::Create) => match config.open().await {
                Ok(db) => {
                    promote_join_intent(dir_path)?;
                    db
                }
                Err(err) => {
                    return Err(if missing_before_join(&err, dir_path) {
                        PrismError::JoinUnfinished(err.to_string())
                    } else {
                        storage_err(err)
                    });
                }
            },
            (true, First::Create) => {
                let created = config.create().await.map_err(storage_err)?;
                save_identity(dir_path, &created.owner)?;
                save_root(dir_path, &created.root)?;
                created.database
            }
            (true, First::Join { invitation, .. }) => {
                let code: InvitationCode = invitation.parse().map_err(|e| {
                    PrismError::InvalidInput(format!("invalid invitation code: {e}"))
                })?;
                save_join_intent(dir_path, invitation_hash.as_deref().unwrap_or_default())?;
                let database = config.join(&code).await.map_err(storage_err)?;
                if let Some(hash) = &invitation_hash {
                    save_invitation_hash(dir_path, hash)?;
                }
                clear_join_intent(dir_path)?;
                database
            }
        };
        Ok(Self::from_database(db))
    }

    /// Whether Rocky has an installed replica in `directory`, which records
    /// no invitation digest and no join intent: opened as it is (with its
    /// person key, minting nothing). Decided by Rocky's error kind alone.
    /// Any other failure is returned, so nothing is re-enrolled on a guess.
    async fn probe_installed(
        directory: &str,
        network: Option<Network>,
    ) -> Result<Probe, PrismError> {
        let schema = prism_schema()?;
        let mut config = Configuration::new(directory, &schema).map_err(storage_err)?;
        if let Some(net) = network {
            config = config.network(net);
        }
        if let Some(identity) = load_identity(Path::new(directory))? {
            config = config.identity(identity);
        }
        match config.open().await {
            Ok(db) => Ok(Probe::Installed(db)),
            Err(err) => match err.kind() {
                rocky_sdk::ErrorKind::JoinUnfinished => Ok(Probe::JoinUnfinished),
                rocky_sdk::ErrorKind::NoDatabase | rocky_sdk::ErrorKind::UnsupportedGeneration => {
                    Ok(Probe::NotInstalled)
                }
                _ => Err(storage_err(err)),
            },
        }
    }

    /// Re-enrolls `directory` with a different `invitation` without ever
    /// clearing it in place. The staging ([`StagedJoin`]) records the
    /// invitation (`joining`, synced) before Rocky is called. The new device
    /// joins in [`StagedJoin::replica`] and reopens there, a synced `ready`
    /// marker records that, and only then is it swapped in
    /// ([`finish_staged_swap`]; the old replica goes once the new one is in
    /// place). A failure keeps the staging: Rocky may have spent the
    /// invitation already, and the next open with it resumes the staged join
    /// ([`PrismClient::resume_staged_join`]). The volume needs room for both
    /// replicas while it runs.
    async fn replace_by_staged_join(
        directory: &str,
        invitation: &str,
        network: Option<Network>,
    ) -> Result<Self, PrismError> {
        let staged = StagedJoin::of(Path::new(directory));
        if staged.stage.try_exists().map_err(storage_err)? {
            return Err(PrismError::Storage(format!(
                "{} holds a re-enrollment for another invitation, or one whose invitation is \
                 unknown; keeping it and {} (remove them by hand to re-enroll)",
                staged.stage.display(),
                staged.backup.display()
            )));
        }
        std::fs::create_dir_all(&staged.stage).map_err(storage_err)?;
        sync_dir(staged.parent())?;
        write_marker(&staged.joining(), &crate::sha256_hex(invitation))?;
        Self::complete_staged_join(&staged, invitation, network.clone()).await?;
        finish_staged_swap(&staged)?;
        Box::pin(Self::open_with(directory, network, First::Create)).await
    }

    /// Joins (or resumes joining, or opens a finished join) in the staged
    /// replica, reopens it, and marks it `ready`, each step synced.
    async fn complete_staged_join(
        staged: &StagedJoin,
        invitation: &str,
        network: Option<Network>,
    ) -> Result<(), PrismError> {
        let replica = staged.replica();
        let replica_dir = replica.display().to_string();
        Box::pin(Self::open_with(
            &replica_dir,
            network,
            First::Join {
                invitation,
                replace: false,
            },
        ))
        .await?
        .close()
        .await?;
        sync_dir(&staged.stage)?;
        Box::pin(Self::open_with(&replica_dir, None, First::Create))
            .await?
            .close()
            .await?;
        sync_dir(&replica)?;
        write_marker(&staged.ready(), &crate::sha256_hex(invitation))
    }

    /// What a re-enrollment of `directory` left, for the invitation presented
    /// now. The installed replica comes first: when `directory` already holds
    /// this invitation's replica, a stop during the cleanup after its swap
    /// left the rest, which goes without joining again (the invitation is
    /// spent); staging for another invitation stays. Otherwise, by the
    /// staging's markers (an empty or cut-short one is unknown, never a
    /// match):
    /// - ready for this invitation: the swap is finished;
    /// - ready for another invitation, or an unknown `ready` not this
    ///   invitation's `joining`: nothing is deleted, and the old replica comes
    ///   back from the backup if the swap stopped halfway and the backup is
    ///   this invitation's ([`restore_backup`]);
    /// - joining with this invitation (or, with no whole `joining`, a staged
    ///   replica whose own digest or join intent is this invitation's): the
    ///   staged join is resumed (Rocky may have spent the invitation
    ///   already) and the swap finished;
    /// - joining with another invitation, or nothing staged yet: it spent
    ///   nothing of this one, cleared;
    /// - a staged replica of an unknown invitation: kept, as Rocky may have
    ///   spent that invitation.
    async fn resume_staged_join(
        directory: &Path,
        invitation: &str,
        network: Option<Network>,
    ) -> Result<(), PrismError> {
        let staged = StagedJoin::of(directory);
        if !staged.stage.try_exists().map_err(storage_err)? {
            return Ok(());
        }
        let ready = read_recorded(&staged.ready());
        let joining = read_recorded(&staged.joining());
        let replica = staged.replica();
        let replica_empty = dir_is_empty(&replica.display().to_string());
        if !dir_is_empty(&directory.display().to_string())
            && matches_invitation(directory, invitation)?
        {
            if !ready.is_other_than(invitation)
                && !joining.is_other_than(invitation)
                && replica_empty
            {
                return clear_after_install(&staged);
            }
            return Ok(());
        }
        match ready {
            Recorded::Digest(_) if ready.is(invitation) => return finish_staged_swap(&staged),
            Recorded::Digest(_) => return restore_backup(&staged, &crate::sha256_hex(invitation)),
            Recorded::Unknown if !joining.is(invitation) => {
                return restore_backup(&staged, &crate::sha256_hex(invitation));
            }
            Recorded::Unknown | Recorded::Absent => {}
        }
        let resumable = match &joining {
            Recorded::Digest(_) => joining.is(invitation),
            Recorded::Unknown | Recorded::Absent => {
                !replica_empty
                    && (matches_invitation(&replica, invitation)?
                        || unfinished_join_with(&replica, invitation))
            }
        };
        if resumable {
            Self::complete_staged_join(&staged, invitation, network).await?;
            return finish_staged_swap(&staged);
        }
        if matches!(joining, Recorded::Digest(_)) || replica_empty {
            return staged.clear();
        }
        Ok(())
    }

    fn from_database(db: Database) -> Self {
        Self {
            db: Arc::new(db),
            alerts_lock: tokio::sync::Mutex::new(()),
            events_lock: tokio::sync::Mutex::new(()),
            samples: std::sync::Mutex::default(),
            host_usage: std::sync::Mutex::default(),
            usage_states: std::sync::Mutex::default(),
            placement_usage_changed: tokio::sync::watch::channel(()).0,
            usage_writer: std::sync::atomic::AtomicU64::new(0),
            assistant_lock: tokio::sync::Mutex::new(()),
            publications_lock: tokio::sync::Mutex::new(()),
            memories_lock: tokio::sync::Mutex::new(()),
            micro_apps_lock: tokio::sync::Mutex::new(()),
            liveness: std::sync::Mutex::default(),
            launching: std::sync::Mutex::default(),
        }
    }

    /// Starts linking a new device of the owner at `directory` (empty) to the
    /// owner's existing device at `contact`: the owner's person key is copied
    /// from `identity` (another device's directory, `prism-identity.key`)
    /// first, so the new device acts as the owner, with the issuing authority,
    /// once linked. The existing device approves it ([`PrismClient::approve_link`])
    /// with the code [`OwnerLink::code`] shows; [`OwnerLink::confirm`] then
    /// opens it. For moving the owner's worker to a new replica file.
    pub async fn link_owner(
        directory: String,
        identity: &Path,
        contact: &str,
        network: Network,
    ) -> Result<OwnerLink, PrismError> {
        let dir_path = Path::new(&directory);
        if !dir_is_empty(&directory) {
            return Err(PrismError::InvalidInput(format!(
                "{directory} is not empty; a new owner device links into an empty directory"
            )));
        }
        let key = load_identity(identity)?.ok_or_else(|| {
            PrismError::InvalidInput(format!("{} holds no person key", identity.display()))
        })?;
        save_identity(dir_path, &key)?;
        let schema = prism_schema()?;
        let config = Configuration::new(&directory, &schema)
            .map_err(storage_err)?
            .network(network)
            .identity(key);
        let pending = config.link(contact.trim()).await.map_err(storage_err)?;
        Ok(OwnerLink { pending })
    }

    /// The link requests of new devices of this device's person, for
    /// [`PrismClient::approve_link`].
    pub async fn link_requests(&self) -> Result<Vec<LinkRequestView>, PrismError> {
        let requests = self.db.link_requests().await.map_err(storage_err)?;
        Ok(requests
            .into_iter()
            .map(|r| LinkRequestView {
                device: r.device.to_string(),
                code: r.code.to_string(),
                received: r.received.unix_micros().div_euclid(1_000_000),
                approved: r.approved,
            })
            .collect())
    }

    /// Approves the link request of `device` (hex) whose code is `code`, as
    /// the new device shows it.
    pub async fn approve_link(&self, device: &str, code: &str) -> Result<(), PrismError> {
        let key: rocky_sdk::PublicKey = device
            .trim()
            .parse()
            .map_err(|_| PrismError::InvalidInput(format!("{device:?} is not a node key")))?;
        let code: rocky_sdk::LinkCode = code
            .parse()
            .map_err(|_| PrismError::InvalidInput(format!("{code:?} is not a link code")))?;
        self.db
            .approve_link(rocky_sdk::DeviceId::new(key), &code)
            .await
            .map_err(|err| match err.kind() {
                rocky_sdk::ErrorKind::Link(_) => PrismError::InvalidInput(err.to_string()),
                _ => storage_err(err),
            })
    }

    /// Issues an invitation code that lets a new device join this database
    /// with full access while this device is online.
    pub async fn invite(&self, label: Option<&str>) -> Result<String, PrismError> {
        self.invite_for(label, None).await
    }

    /// [`PrismClient::invite`], redeemable for `valid_for` (Rocky takes one
    /// minute to 30 days) instead of Rocky's default ten minutes.
    pub async fn invite_for(
        &self,
        label: Option<&str>,
        valid_for: Option<std::time::Duration>,
    ) -> Result<String, PrismError> {
        let mut invite = Invite::new(Access::Full);
        if let Some(label) = label {
            invite = invite.label(label);
        }
        if let Some(valid_for) = valid_for {
            invite = invite.valid_for(valid_for);
        }
        let issued = self.db.invite(invite).await.map_err(storage_err)?;
        Ok(issued.code.to_string())
    }

    /// This device's peer contact URI (`rocky://peer/...`).
    pub async fn contact(&self) -> Result<String, PrismError> {
        Ok(self.db.contact().await.map_err(storage_err)?.uri)
    }

    /// Runs one sync pass with known peers.
    pub async fn sync_now(&self) -> Result<(), PrismError> {
        self.db.sync_now().await.map_err(storage_err)?;
        Ok(())
    }

    /// Runs one sync pass with known peers and returns each peer's part of
    /// it ([`PeerSync`]): what moved each way, and whether the exchange
    /// completed. A pass that reached no peer is an error.
    pub async fn sync_pass(&self) -> Result<Vec<PeerSync>, PrismError> {
        let report = self.db.sync_now().await.map_err(storage_err)?;
        peer_syncs(&report)
    }

    /// Runs one sync pass with known peers and returns Rocky's whole report,
    /// for diagnostics (`GET /v1/rocky/status?sync=1`).
    pub async fn rocky_sync_report(&self) -> Result<rocky_sdk::SyncReport, PrismError> {
        self.db.sync_now().await.map_err(storage_err)
    }

    /// Adds one peer from its contact and returns its node key (hex), as
    /// [`PeerSync::node`] names it. Adding a known peer again changes nothing.
    pub async fn add_peer(&self, contact: &str) -> Result<String, PrismError> {
        let device = self
            .db
            .add_peer(contact.trim())
            .await
            .map_err(storage_err)?;
        Ok(device.to_string())
    }

    /// This device's Rocky node key, hex.
    pub async fn node(&self) -> Result<String, PrismError> {
        Ok(self.own_node().await?.to_hex())
    }

    async fn own_node(&self) -> Result<rocky_sdk::PublicKey, PrismError> {
        let me = self.db.me().await.map_err(storage_err)?;
        Ok(me.device.key())
    }

    /// Adds the peers this device syncs with, as peer contacts. A contact
    /// naming this device is skipped, so every worker can get the same list,
    /// and so is one naming a device that was unlinked (a replaced worker's
    /// old node, still in a list set at enrollment): Rocky refuses it, and it
    /// must not keep the replica from opening. An old app contact, whose only
    /// route is `tcp://127.0.0.1:9` ([`crate::enroll::is_legacy_app_contact`]),
    /// is skipped too: the apps dial, and nobody dials that route. Returns how
    /// many were added.
    ///
    /// A contact Rocky refuses for good fails with
    /// [`PrismError::InvalidInput`]; a retryable failure (`Busy`, a conflict)
    /// with [`PrismError::Unavailable`].
    pub async fn add_peers(&self, contacts: Vec<String>) -> Result<u32, PrismError> {
        let own = serde_json::to_value(self.own_node().await?).map_err(storage_err)?;
        let mut added = 0;
        for contact in &contacts {
            // An old app contact (`tcp://127.0.0.1:9`): the apps dial, and
            // nobody can dial that route.
            if crate::enroll::is_legacy_app_contact(contact) {
                continue;
            }
            match contact_node(contact) {
                Ok(node) if node == own => continue,
                Ok(_) => {}
                Err(err) => return Err(err),
            }
            match self.db.add_peer(contact.trim()).await {
                Ok(_) => added += 1,
                Err(err) if err.to_string().contains(REVOKED_CONTACT) => {}
                // A busy or closed Rocky: the same call may pass later, so
                // the caller retries ([`PrismError::Unavailable`]) or stops.
                Err(err)
                    if err.retryable() || matches!(err.kind(), rocky_sdk::ErrorKind::Closed) =>
                {
                    return Err(storage_err(err));
                }
                Err(err) => {
                    return Err(PrismError::InvalidInput(format!(
                        "could not add a peer: {err}"
                    )));
                }
            }
        }
        Ok(added)
    }

    /// The routes this replica dials each peer at, by node (lowercase hex),
    /// as Rocky's status lists them. Local only.
    pub async fn peer_routes(
        &self,
    ) -> Result<std::collections::BTreeMap<String, Vec<String>>, PrismError> {
        let status = serde_json::to_value(self.rocky_status().await?).map_err(storage_err)?;
        let mut out = std::collections::BTreeMap::new();
        for peer in status["network"]["peers"].as_array().into_iter().flatten() {
            let Some(node) = peer["node"].as_str() else {
                continue;
            };
            let routes = peer["routes"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|r| r.as_str().map(str::to_owned))
                .collect();
            out.insert(node.to_ascii_lowercase(), routes);
        }
        Ok(out)
    }

    /// The devices currently in this replica's local peer list.
    pub async fn peer_devices(&self) -> Result<Vec<rocky_sdk::DeviceId>, PrismError> {
        Ok(self
            .rocky_status()
            .await?
            .peers()
            .iter()
            .map(|p| p.device)
            .collect())
    }

    /// Every member and their devices, as Rocky lists them. Rocky lists them
    /// only to an admin; any other device gets [`Members::NotAdmin`].
    pub async fn members(&self) -> Result<Members, PrismError> {
        let people = match self.db.people().await {
            Ok(people) => people,
            Err(err) if denied(&err) => return Ok(Members::NotAdmin),
            Err(err) => return Err(storage_err(err)),
        };
        let own = self.own_node().await?;
        let seconds = |t: rocky_sdk::Timestamp| t.unix_micros().div_euclid(1_000_000);
        Ok(Members::Listed(
            people
                .into_iter()
                .map(|person| RockyMember {
                    person: person.id.to_string(),
                    label: person.label,
                    admin: person.admin,
                    owner: person.owner,
                    joined: seconds(person.joined),
                    devices: person
                        .devices
                        .into_iter()
                        .map(|device| RockyMemberDevice {
                            node: device.id.to_string(),
                            label: device.label,
                            linked: seconds(device.linked),
                            last_seen: device.last_seen.map(seconds),
                            this_device: device.id.key() == own,
                        })
                        .collect(),
                })
                .collect(),
        ))
    }

    /// This device's person and whether Rocky counts it an admin (every
    /// worker pod and every `prism host` should be: [`PrismClient::make_admins`]).
    pub async fn admin_status(&self) -> Result<AdminStatus, PrismError> {
        let me = self.db.me().await.map_err(storage_err)?;
        Ok(AdminStatus {
            person: me.person.to_string(),
            node: me.device.to_string(),
            admin: me.admin,
            owner: me.owner,
        })
    }

    /// Makes each person in `people` (hex person keys, as
    /// [`PrismClient::members`] lists them) a Rocky admin, signed with the
    /// database's root key `root` (its 24-word phrase, as `prism-root.key`
    /// holds it). Rocky lets only an admin device ask, with the root key
    /// lent for that one call: Prism never stores it. A person who already
    /// is an admin is left alone. Returns what happened to each person, in
    /// order; one refusal doesn't stop the others.
    pub async fn make_admins(
        &self,
        people: &[String],
        root: &str,
    ) -> Result<Vec<Promotion>, PrismError> {
        let root: Arc<dyn rocky_sdk::IdentityProvider> = Arc::new(parse_root_key(root)?);
        let me = self.db.me().await.map_err(storage_err)?;
        if !me.admin {
            return Err(PrismError::InvalidInput(
                "this device is not a Rocky admin; promote on an admin replica".into(),
            ));
        }
        let listed = match self.members().await? {
            Members::Listed(members) => members,
            Members::NotAdmin => {
                return Err(PrismError::InvalidInput(
                    "this device can't list the members".into(),
                ));
            }
        };
        let mut out = Vec::with_capacity(people.len());
        for person in people {
            let person = person.trim().to_ascii_lowercase();
            let outcome = match listed
                .iter()
                .find(|m| m.person.eq_ignore_ascii_case(&person))
            {
                None => PromotionOutcome::UnknownPerson,
                Some(member) if member.admin || member.owner => PromotionOutcome::AlreadyAdmin,
                Some(_) => {
                    let key: Result<rocky_sdk::PublicKey, _> = person.parse();
                    match key {
                        Err(_) => PromotionOutcome::UnknownPerson,
                        Ok(key) => match self
                            .db
                            .make_admin(rocky_sdk::PersonId::new(key), Arc::clone(&root))
                            .await
                        {
                            Ok(()) => PromotionOutcome::Promoted,
                            Err(err) => PromotionOutcome::Refused(err.to_string()),
                        },
                    }
                }
            };
            out.push(Promotion { person, outcome });
        }
        Ok(out)
    }

    /// Ends the admin standing of each person in `people` (hex person
    /// keys), signed with the root key `root` like [`PrismClient::make_admins`]:
    /// for worker pods and hosts that are gone (no live device), so they
    /// don't fill Rocky's admin limit. Rocky removes them as departed: what
    /// they wrote stays valid. The owner and this device's own person are
    /// never demoted.
    pub async fn revoke_admins(
        &self,
        people: &[String],
        root: &str,
    ) -> Result<Vec<Promotion>, PrismError> {
        let root: Arc<dyn rocky_sdk::IdentityProvider> = Arc::new(parse_root_key(root)?);
        let me = self.db.me().await.map_err(storage_err)?;
        if !me.admin {
            return Err(PrismError::InvalidInput(
                "this device is not a Rocky admin; demote on an admin replica".into(),
            ));
        }
        let listed = match self.members().await? {
            Members::Listed(members) => members,
            Members::NotAdmin => {
                return Err(PrismError::InvalidInput(
                    "this device can't list the members".into(),
                ));
            }
        };
        let own = me.person.to_string();
        let mut out = Vec::with_capacity(people.len());
        for person in people {
            let person = person.trim().to_ascii_lowercase();
            let outcome = match listed
                .iter()
                .find(|m| m.person.eq_ignore_ascii_case(&person))
            {
                None => PromotionOutcome::UnknownPerson,
                Some(member) if member.owner || member.person.eq_ignore_ascii_case(&own) => {
                    PromotionOutcome::Refused("the owner and this device stay admins".into())
                }
                Some(member) if !member.admin => PromotionOutcome::NotAdmin,
                Some(_) => match person.parse::<rocky_sdk::PublicKey>() {
                    Err(_) => PromotionOutcome::UnknownPerson,
                    Ok(key) => match self
                        .db
                        .revoke_admin(
                            rocky_sdk::PersonId::new(key),
                            rocky_sdk::Removal::Departed,
                            Arc::clone(&root),
                        )
                        .await
                    {
                        Ok(()) => PromotionOutcome::Demoted,
                        Err(err) => PromotionOutcome::Refused(err.to_string()),
                    },
                },
            };
            out.push(Promotion { person, outcome });
        }
        Ok(out)
    }

    /// This device's Rocky identity, as status alerts name nodes.
    pub async fn device_id(&self) -> Result<rocky_sdk::DeviceId, PrismError> {
        Ok(self.db.me().await.map_err(storage_err)?.device)
    }

    /// Clears the `WriteDropped` alert of transaction `token` once Prism
    /// reported it, so the alert doesn't stay forever.
    pub async fn acknowledge_drop(
        &self,
        token: rocky_sdk::TransactionToken,
    ) -> Result<(), PrismError> {
        self.db.acknowledge_drop(token).await.map_err(storage_err)
    }

    /// How close this replica's releasable history is to Rocky's retention
    /// limits ([`RetentionPressure`]), from Rocky's tip status (beta.16:
    /// `test-support` only; a host measures its files instead).
    #[cfg(feature = "test-support")]
    pub async fn retention_pressure(&self) -> Result<RetentionPressure, PrismError> {
        let limits = self.db.retention_limits().await.map_err(storage_err)?;
        let tips = self.db.tip_status().await.map_err(storage_err)?;
        let evidence = tips.evidence_releasable.unwrap_or(rocky_sdk::TipEvidence {
            operations: 0,
            bytes: 0,
        });
        Ok(RetentionPressure {
            bytes: evidence.bytes,
            hard_bytes: limits.hard_bytes as u64,
            operations: evidence.operations,
            handles: limits.handles as u64,
        })
    }

    /// Seals the followed tip now (an admin device). Rocky seals on its own
    /// as history grows; tests seal at a chosen moment. Rocky beta.16 offers
    /// it with its `test-support` feature only.
    #[cfg(feature = "test-support")]
    pub async fn seal_now(&self) -> Result<(), PrismError> {
        self.db.seal().await.map(drop).map_err(storage_err)
    }

    /// Compacts this replica's history behind its seals (an admin device).
    /// Rocky beta.16 offers it with its `test-support` feature only, so no
    /// production replica asks for it; tests use it for the worst case.
    #[cfg(feature = "test-support")]
    pub async fn compact_history(&self) -> Result<(), PrismError> {
        self.db.compact(0).await.map(drop).map_err(storage_err)
    }

    /// Approves the checkpoints Rocky holds back as `UnlistedCheckpoint`
    /// whose signer is a device of a current member: after a Rocky
    /// replica-format migration a rejoined worker's checkpoints are not yet in
    /// the list this replica follows, and Rocky leaves that call to the
    /// application. A
    /// signer that is no member's device stays blocked. Only an admin lists
    /// the members; any other device approves none. Returns the approved
    /// checkpoints, hex.
    pub async fn approve_member_checkpoints(&self) -> Result<Vec<String>, PrismError> {
        let status = self.db.status().await.map_err(storage_err)?;
        let unlisted: Vec<(rocky_sdk::CheckpointId, String)> = status
            .blockers()
            .into_iter()
            .filter(|blocker| matches!(blocker.clears_by, rocky_sdk::ClearsBy::Application))
            .filter_map(|blocker| match blocker.kind {
                rocky_sdk::BlockerKind::UnlistedCheckpoint {
                    checkpoint, signer, ..
                } => Some((checkpoint, signer)),
                _ => None,
            })
            .collect();
        if unlisted.is_empty() {
            return Ok(Vec::new());
        }
        let Members::Listed(members) = self.members().await? else {
            return Ok(Vec::new());
        };
        let nodes: std::collections::BTreeSet<String> = members
            .iter()
            .flat_map(|m| m.devices.iter().map(|d| d.node.to_ascii_lowercase()))
            .collect();
        let mut approved = Vec::new();
        for (checkpoint, signer) in unlisted {
            if nodes.contains(&signer.to_ascii_lowercase()) {
                self.db
                    .approve_checkpoint(checkpoint)
                    .await
                    .map_err(storage_err)?;
                approved.push(checkpoint.to_string());
            }
        }
        Ok(approved)
    }

    /// Ends the member device `node` (hex): Rocky signs a node revocation
    /// that replicates to every peer, so they stop syncing with it and
    /// dialing it. For a re-seeded worker's old node, or a pod that is gone.
    /// Only the device holding the database's issuing authority, the one that
    /// created it, may end another person's device; any other gets
    /// [`Unlink::NotIssuer`].
    pub async fn unlink_node(&self, node: &str) -> Result<Unlink, PrismError> {
        let key: rocky_sdk::PublicKey = node
            .trim()
            .parse()
            .map_err(|_| PrismError::InvalidInput(format!("{node:?} is not a node key")))?;
        if key == self.own_node().await? {
            return Err(PrismError::InvalidInput(
                "This is the worker's own node; unlink it from another device.".into(),
            ));
        }
        match self.db.unlink(rocky_sdk::DeviceId::new(key)).await {
            Ok(()) => Ok(Unlink::Unlinked),
            Err(err) if denied(&err) => Ok(Unlink::NotIssuer),
            Err(err)
                if matches!(
                    err.kind(),
                    rocky_sdk::ErrorKind::Link(rocky_sdk::LinkError::UnknownDevice)
                ) =>
            {
                Ok(Unlink::UnknownDevice)
            }
            Err(err) => Err(storage_err(err)),
        }
    }

    pub async fn close(self) -> Result<(), PrismError> {
        self.db.close().await.map_err(storage_err)
    }

    /// Watches the replica for committed changes to `tables` (all tables when
    /// `None`), local writes and synced ones alike.
    pub async fn observe(
        &self,
        tables: Option<Vec<String>>,
    ) -> Result<rocky_sdk::TableEvents, PrismError> {
        let refs: Vec<&str> = tables
            .as_deref()
            .unwrap_or(&[])
            .iter()
            .map(String::as_str)
            .collect();
        self.db.observe(&refs).await.map_err(storage_err)
    }

    pub async fn ping(&self) -> Result<(), PrismError> {
        let mut rows = self
            .db
            .query("SELECT 1 AS ok", params![])
            .await
            .map_err(storage_err)?;
        let _ = rows.next().await.map_err(storage_err)?;
        Ok(())
    }

    /// Rocky's own view of this replica: its alerts, blockers, and sync state.
    pub async fn rocky_status(&self) -> Result<rocky_sdk::DatabaseStatus, PrismError> {
        self.db.status().await.map_err(storage_err)
    }

    /// Handles `POST /v1/placement/sync` from a T3 host with the host's own
    /// usage readings ([`PrismClient::sync_placement_with_usage`] with none
    /// from ClickHouse).
    pub async fn sync_placement(
        &self,
        machine: String,
        req: PlacementSyncRequest,
        now_unix: i64,
    ) -> Result<PlacementSyncResponse, PrismError> {
        self.sync_placement_with_usage(machine, req, now_unix, &UsageByAccount::new())
            .await
    }

    /// Handles `POST /v1/placement/sync` from a T3 host. A model whose account
    /// `usage` knows (read from ClickHouse within [`USAGE_FRESH_SECS`]) ranks
    /// with those windows; any other with the host's reading, but never below
    /// an older ClickHouse reading of a window that has not reset. A model
    /// whose account the gateway turned off is unavailable. Retries while
    /// Rocky refuses the write (`PrismError::Unavailable`).
    pub async fn sync_placement_with_usage(
        &self,
        machine: String,
        req: PlacementSyncRequest,
        now_unix: i64,
        usage: &UsageByAccount,
    ) -> Result<PlacementSyncResponse, PrismError> {
        retry_unavailable(|| {
            self.sync_placement_once(machine.clone(), req.clone(), now_unix, usage)
        })
        .await
    }

    pub fn placement_usage_changes(&self) -> tokio::sync::watch::Receiver<()> {
        self.placement_usage_changed.subscribe()
    }

    /// Sets the Lease generation with which this process writes the apps'
    /// usage snapshot (`Some(gen)` while leading, `None` otherwise).
    pub fn set_usage_writer_generation(&self, generation: Option<u64>) {
        self.usage_writer
            .store(generation.unwrap_or(0), std::sync::atomic::Ordering::SeqCst);
    }

    /// Makes this process the one that writes the apps' usage snapshot
    /// (`true`, generation 1), or one that only reads it (`false`).
    pub fn set_usage_writer(&self, writer: bool) {
        self.set_usage_writer_generation(writer.then_some(1));
    }

    /// Re-ranks a connected host without writing its cached report back over a newer one.
    pub async fn refresh_placement(
        &self,
        machine: String,
        req: PlacementSyncRequest,
        now_unix: i64,
        usage: &UsageByAccount,
    ) -> Result<PlacementSyncResponse, PrismError> {
        let now_time = DateTime::from_timestamp(now_unix, 0).unwrap_or_else(Utc::now);
        self.after_report(machine, req, now_unix, now_time, usage, false)
            .await
    }

    async fn sync_placement_once(
        &self,
        machine: String,
        req: PlacementSyncRequest,
        now_unix: i64,
        usage: &UsageByAccount,
    ) -> Result<PlacementSyncResponse, PrismError> {
        let now_time = DateTime::from_timestamp(now_unix, 0).unwrap_or_else(Utc::now);

        // 1. Record move acknowledgements and store this host's report + threads.
        // Acknowledgements are their own rows keyed by move id, so they count even
        // when the move row has not replicated to this worker yet.
        // The report keeps the host's catalog without its usage readings:
        // usage changes all the time, and every stored change replicates to
        // every worker, phone and Mac and stays in Rocky's history. Ranking
        // reads usage from ClickHouse (or this request), the apps from the
        // `placement_usage` setting.
        let catalog: Vec<PlacementSyncModel> = req
            .models
            .iter()
            .map(|m| PlacementSyncModel {
                session: None,
                weekly: None,
                ..m.clone()
            })
            .collect();
        let models_json = serde_json::to_string(&catalog).map_err(storage_err)?;
        // T3 keeps every acknowledgement until a sync goes through and then
        // sends them all at once: after one move per idle thread that is
        // hundreds. Each one is stored once (a resent one, or one repeated in
        // the request, adds no row), in transactions of its own of at most
        // MOVE_ACKS_PER_WRITE, so the report write stays small and no
        // transaction outgrows Rocky's statement quota or write timeout.
        let acks = self.new_move_acks(&machine, &req.moves).await?;
        self.write_move_acks(&machine, &acks, now_unix).await?;
        // Every write here replicates to every worker, phone and Mac, stays
        // in Rocky's history, and a replica refuses reads and new rows while
        // it applies synced changes (`Incomplete`). So an unchanged report
        // rewrites nothing, and only refreshes `seen_at` in place: every
        // HOST_SEEN_REFRESH_SECS while it has running threads (every replica
        // drops a vanished host's running threads by that age, even when the
        // server that took its reports vanished with it, as a sleeping
        // laptop's own `prism host` does), every HOST_IDLE_REFRESH_SECS when
        // it has none, so an idle T3 adds nothing.
        // Only running threads are stored: they are all the fleet-wide load
        // counts, and a host keeps every idle profile thread it ever ran
        // (hundreds), which would rewrite them all on every start and stop
        // and outgrow a Rocky transaction. Moves use the request's threads.
        let threads: Vec<StoredThread> = req
            .threads
            .iter()
            .filter(|t| t.running)
            .map(|t| {
                Ok(StoredThread {
                    thread_id: t.thread_id.clone(),
                    title: t.title.clone(),
                    profile: t.profile.clone(),
                    selection_json: serde_json::to_string(&t.selection).map_err(storage_err)?,
                    model: t.selection.model.clone(),
                    running: t.running,
                })
            })
            .collect::<Result<_, PrismError>>()?;
        let stored = self.stored_report(&machine).await?;
        let threads_changed = stored
            .as_ref()
            .is_none_or(|s| !same_threads(&s.threads, &threads));

        // 1a. `hosts` in its own single-table transaction (never multi-table with
        // `threads`, so Rocky emits no cross-table outcome frames). `models_json`
        // is only written on initial insert or when the catalog / environment
        // actually changes, never on a thread change or `seen_at` refresh.
        // An idle report refreshes only every HOST_IDLE_REFRESH_SECS (6 h),
        // which a worker without PLACEMENT_IDLE_FRESH_REPORT_SECS (beta.21:
        // 3 minutes) does not wait for: while the pods roll, one of those may
        // briefly drop an idle host's catalog. A permanent short refresh
        // would cost every idle mesh history instead. The interval follows
        // the threads this report stores, so a host that starts running
        // threads after hours idle refreshes `seen_at` with them, and they
        // count at once.
        let refresh_every = if threads.is_empty() {
            HOST_IDLE_REFRESH_SECS
        } else {
            HOST_SEEN_REFRESH_SECS
        };
        let report_id: String = match &stored {
            None => {
                let machine_w = machine.clone();
                let env_id_w = req.environment_id.clone();
                let models_w = models_json.clone();
                self.db
                    .write(async move |tx| {
                        tx.execute("DELETE FROM hosts WHERE name = ?", params![machine_w.clone()])
                            .await
                            .map_err(storage_err)?;
                        let hid = tx.next_id("hosts").await.map_err(storage_err)?;
                        let report = hid.to_string();
                        tx.execute(
                            "INSERT INTO hosts (id, name, seen_at, environment_id, models_json) VALUES (?, ?, ?, ?, ?)",
                            params![hid, machine_w, now_unix, env_id_w, models_w],
                        )
                        .await
                        .map_err(storage_err)?;
                        Ok::<String, PrismError>(report)
                    })
                    .await?
            }
            Some(s) => {
                let report = hex_string(&id_bytes(&s.id));
                if s.environment_id != req.environment_id || s.models_json != models_json {
                    let id = s.id.clone();
                    let env_id_w = req.environment_id.clone();
                    let models_w = models_json.clone();
                    self.db
                        .write(async move |tx| {
                            tx.execute(
                                "UPDATE hosts SET seen_at = ?, environment_id = ?, models_json = ? WHERE id = ?",
                                params![now_unix, env_id_w, models_w, id],
                            )
                            .await?;
                            Ok::<_, PrismError>(())
                        })
                        .await?;
                } else if now_unix - s.seen_at >= refresh_every {
                    let id = s.id.clone();
                    self.db
                        .write(async move |tx| {
                            tx.execute(
                                "UPDATE hosts SET seen_at = ? WHERE id = ?",
                                params![now_unix, id],
                            )
                            .await?;
                            Ok::<_, PrismError>(())
                        })
                        .await?;
                }
                report
            }
        };

        // 1b. `threads` in its own single-table transaction, only when the set
        // of running threads actually changed.
        if threads_changed {
            let machine_w = machine.clone();
            self.db
                .write(async move |tx| {
                    tx.execute(
                        "DELETE FROM threads WHERE host = ?",
                        params![machine_w.clone()],
                    )
                    .await
                    .map_err(storage_err)?;
                    for thread in threads {
                        let tid = tx.next_id("threads").await.map_err(storage_err)?;
                        tx.execute(
                            "INSERT INTO threads (id, host, thread_id, title, profile, selection_json, model, running, updated_at, report) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            params![
                                tid,
                                machine_w.clone(),
                                thread.thread_id,
                                thread.title,
                                thread.profile,
                                thread.selection_json,
                                thread.model,
                                thread.running,
                                now_unix,
                                report_id.clone(),
                            ],
                        )
                        .await
                        .map_err(storage_err)?;
                    }
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        self.after_report(machine, req, now_unix, now_time, usage, true)
            .await
    }
}

impl PrismClient {
    /// The rest of a placement sync, after this host's report is stored.
    async fn after_report(
        &self,
        machine: String,
        req: PlacementSyncRequest,
        now_unix: i64,
        now_time: DateTime<Utc>,
        usage: &UsageByAccount,
        fresh_report: bool,
    ) -> Result<PlacementSyncResponse, PrismError> {
        // 2. Load fresh reports for fleet-wide running counts and optionId fallbacks.
        let fresh_hosts = self.fresh_hosts(now_unix).await?;
        let fresh_threads = self.running_threads_for_hosts(&fresh_hosts).await?;

        let mut running_by_account: BTreeMap<String, i32> = BTreeMap::new();
        for (model, count) in fresh_threads {
            running_by_account.insert(model, count);
        }

        let mut option_ids: BTreeMap<String, String> = BTreeMap::new();
        for host in &fresh_hosts {
            for m in &host.models {
                if let Some(r) = &m.reasoning
                    && !r.option_id.is_empty()
                {
                    let k = model_key(&m.instance_id, &m.model);
                    option_ids.entry(k).or_insert_with(|| r.option_id.clone());
                }
            }
        }

        // Share host-reported usage (e.g. pooled models like agy-pro/* that
        // have no single-account ClickHouse row) across hosts via in-memory
        // cache + the replicated usage snapshot.
        // Two hosts may read the same account differently (99% and 100%):
        // each key reads as the worst of every machine's fresh reading, the
        // same whichever host synced last, so the snapshot doesn't flap.
        let shared_host_usage: BTreeMap<String, PlacementUsageReading> = {
            let mut cache = self.host_usage.lock().expect("host_usage");
            let mut changed = false;
            if fresh_report {
                for m in &req.models {
                    if m.session.is_some() || m.weekly.is_some() {
                        let key = model_key(&m.instance_id, &m.model);
                        let reading = PlacementUsageReading {
                            session: m.session.clone(),
                            session_at: m.session.as_ref().map(|_| now_unix),
                            session_latest_reset: None,
                            weekly: m.weekly.clone(),
                            weekly_at: m.weekly.as_ref().map(|_| now_unix),
                            weekly_latest_reset: None,
                            blocked: None,
                        };
                        let by_machine = cache.entry(key).or_default();
                        changed |= by_machine.get(&machine).is_none_or(|(_, old)| {
                            old.session != reading.session || old.weekly != reading.weekly
                        });
                        by_machine.insert(machine.clone(), (now_unix, reading));
                    }
                }
            }
            cache.retain(|_, by_machine| {
                by_machine.retain(|_, (at, _)| now_unix - *at <= USAGE_FRESH_SECS);
                !by_machine.is_empty()
            });
            if changed {
                self.placement_usage_changed.send_replace(());
            }
            cache
                .iter()
                .map(|(key, by_machine)| {
                    let sessions: Vec<&PlacementWindow> = by_machine
                        .values()
                        .filter_map(|(_, r)| r.session.as_ref())
                        .collect();
                    let weeklies: Vec<&PlacementWindow> = by_machine
                        .values()
                        .filter_map(|(_, r)| r.weekly.as_ref())
                        .collect();
                    let (session, session_latest_reset) = merge_windows(&sessions, &[], now_time);
                    let (weekly, weekly_latest_reset) = merge_windows(&weeklies, &[], now_time);
                    let reading = PlacementUsageReading {
                        session,
                        session_at: None,
                        session_latest_reset,
                        weekly,
                        weekly_at: None,
                        weekly_latest_reset,
                        blocked: None,
                    };
                    (key.clone(), reading)
                })
                .collect()
        };
        // The leader's snapshot counts beside this server's own readings,
        // anchored to the latest reset ([`merge_windows`]), so every server
        // ranks an account alike once the snapshot synced to it, whatever its
        // own hosts read.
        let snapshot = self.usage_snapshot().await.ok().flatten();
        let writer = self.usage_writer.load(std::sync::atomic::Ordering::SeqCst) != 0;

        // Prefer this host's own optionIds.
        let mut host_models: BTreeMap<String, PlacementHostModel> = BTreeMap::new();
        let mut host_anchors: BTreeMap<String, (Option<String>, Option<String>)> = BTreeMap::new();
        for m in &req.models {
            let k = model_key(&m.instance_id, &m.model);
            if let Some(r) = &m.reasoning
                && !r.option_id.is_empty()
            {
                option_ids.insert(k.clone(), r.option_id.clone());
            }
            let shared = merged_usage(
                shared_host_usage.get(&k),
                snapshot.as_ref().and_then(|s| {
                    s.models
                        .get(&k.replace('\0', "/"))
                        .map(|r| snapshot_reading(r, s.at, writer, now_time))
                }),
                now_time,
            );
            let (hm, anchors) = usage_readings_with_anchors(m, usage, shared.as_ref(), now_time);
            host_models.insert(k.clone(), hm);
            host_anchors.insert(k, anchors);
        }

        // 3. Record session samples for burn rate, in memory. Every host
        // reports every account each 30 seconds; a new sample is kept only
        // when the usage moved or the last one is PLACEMENT_SAMPLE_EVERY_SECS
        // old, which is plenty for a burn rate over PLACEMENT_BURN_WINDOW_SECS.
        let mut sessions: Vec<(String, PlacementWindow)> = Vec::new();
        for m in &req.models {
            let k = model_key(&m.instance_id, &m.model);
            if let Some(live) = host_models
                .get(&k)
                .and_then(|h| live_used(h.session.as_ref(), now_time))
            {
                sessions.push((m.model.clone(), live));
            }
        }
        let samples_by_account = self.record_samples(&sessions, &running_by_account, now_unix);

        // 4. Compute burn rates per account key.
        let mut loads: BTreeMap<String, PlacementLoad> = BTreeMap::new();
        for (acct, count) in &running_by_account {
            loads.entry(acct.clone()).or_default().running = *count;
        }
        for (acct, samples) in &samples_by_account {
            if let Some(burn) = compute_burn_rate(samples, now_unix) {
                loads
                    .entry(acct.clone())
                    .or_default()
                    .burn_per_thread_per_hour = Some(burn);
            }
        }
        // Best effort: the apps' copy of these readings. A busy replica only
        // delays it to a later sync.
        let _ = self
            .store_usage_snapshot(&host_models, &host_anchors, &loads, now_unix)
            .await;

        // 5. Rank all profiles for this host, each with the profiles it
        // names expanded in place: T3 only ever sees models.
        let profiles = expand_profile_references(&self.placement_profiles().await?);
        let policy = self.placement_policy().await?;
        let text_gen = self.text_generation_profile().await?;

        let mut decisions_by_id = BTreeMap::new();
        let mut inputs_by_id: BTreeMap<String, Vec<PlacementEntryInput>> = BTreeMap::new();
        let mut resp_profiles = Vec::with_capacity(profiles.len());
        for p in &profiles {
            let mut inputs = Vec::with_capacity(p.entries.len());
            let mut resp_entries = Vec::with_capacity(p.entries.len());
            for e in &p.entries {
                let sel = selection_for_entry(e, &option_ids);
                inputs.push(PlacementEntryInput {
                    selection: sel.clone(),
                    enabled: e.enabled,
                    session_share_of_weekly: e.session_share_of_weekly,
                });
                resp_entries.push(PlacementSyncEntryResp {
                    selection: sel,
                    enabled: e.enabled,
                    session_share_of_weekly: e.session_share_of_weekly,
                });
            }
            let dec = rank_placement_profile(
                &p.id,
                &p.label,
                &inputs,
                &policy,
                &host_models,
                &loads,
                now_time,
                vienna_tz(),
            );
            resp_profiles.push(PlacementSyncProfileResp {
                id: p.id.clone(),
                label: p.label.clone(),
                entries: resp_entries,
                next: dec.next.clone(),
                ranked: dec.ranked.clone(),
            });
            decisions_by_id.insert(p.id.clone(), dec);
            inputs_by_id.insert(p.id.clone(), inputs);
        }
        // Ranks the profiles again once this sync moved running threads, so
        // that a host evacuating one account doesn't pile every thread onto the
        // same entry: each moved thread counts where it goes.
        let rerank = |loads: &BTreeMap<String, PlacementLoad>| {
            profiles
                .iter()
                .filter_map(|p| {
                    let inputs = inputs_by_id.get(&p.id)?;
                    let dec = rank_placement_profile(
                        &p.id,
                        &p.label,
                        inputs,
                        &policy,
                        &host_models,
                        loads,
                        now_time,
                        vienna_tz(),
                    );
                    Some((p.id.clone(), dec))
                })
                .collect::<BTreeMap<_, _>>()
        };

        // 6. Compute moves and delegate restarts for this host's reported threads.
        let cooldown_since = now_unix - PLACEMENT_MOVE_COOLDOWN_SECS;
        let existing_moves = self.machine_placement_moves(machine.clone(), 0).await?;

        // Instructions come sorted by (created_at, id). Several workers may have
        // asked for the same thread at once: the earliest instruction of each kind
        // wins, and any duplicate created within its race window lost the race and
        // is dropped, whatever the winner's state. Winners that are still open are
        // asked and closed together.
        let mut asked_by_thread: BTreeMap<String, PlacementMoveRow> = BTreeMap::new();
        let mut open_by_thread: BTreeMap<String, Vec<String>> = BTreeMap::new();
        let mut recent_move_by_thread: BTreeSet<String> = BTreeSet::new();
        let mut winner_at: BTreeMap<(String, String), i64> = BTreeMap::new();
        let mut lost_races: Vec<String> = Vec::new();
        let mut lost_race_ids: BTreeSet<String> = BTreeSet::new();
        for m in &existing_moves {
            if m.kind == INSTRUCTION_KIND_MOVE && m.at >= cooldown_since {
                recent_move_by_thread.insert(m.thread_id.clone());
            }
            if m.state == "gave_up" || (m.kind == INSTRUCTION_KIND_RESTART && m.state == "dropped")
            {
                continue;
            }
            let race_window = if m.kind == INSTRUCTION_KIND_RESTART {
                RESTART_BACKOFF_SECS[0]
            } else {
                PLACEMENT_MOVE_COOLDOWN_SECS
            };
            let race_key = (m.thread_id.clone(), m.kind.clone());
            match winner_at.get(&race_key) {
                Some(&at) if m.at < at + race_window => {
                    if m.state == "asked" {
                        lost_races.push(m.id.clone());
                        lost_race_ids.insert(m.id.clone());
                    }
                    continue;
                }
                _ => {
                    winner_at.insert(race_key, m.at);
                }
            }
            if m.state == "asked" {
                open_by_thread
                    .entry(m.thread_id.clone())
                    .or_default()
                    .push(m.id.clone());
                asked_by_thread
                    .entry(m.thread_id.clone())
                    .or_insert_with(|| m.clone());
            }
        }
        let effective_restarts: Vec<PlacementMoveRow> = existing_moves
            .iter()
            .filter(|m| m.kind == INSTRUCTION_KIND_RESTART && !lost_race_ids.contains(&m.id))
            .cloned()
            .collect();

        let reported_threads: BTreeMap<&str, &PlacementSyncThread> = req
            .threads
            .iter()
            .map(|t| (t.thread_id.as_str(), t))
            .collect();

        let mut moves_to_drop: Vec<String> = lost_races;
        for (thread_id, open) in &open_by_thread {
            if !reported_threads.contains_key(thread_id.as_str()) {
                moves_to_drop.extend(open.iter().cloned());
            }
        }

        let mut moves_to_continue: Vec<String> = Vec::new();
        let mut moves_to_insert: Vec<PlacementMoveRow> = Vec::new();
        let mut resp_moves: Vec<PlacementSyncMoveResp> = Vec::new();
        struct GaveUpAlert {
            required_insert_id: Option<String>,
            thread_id: String,
            title: String,
            profile: String,
            run_id: String,
            description: String,
            episode_at: i64,
        }
        let mut restart_gave_up: Vec<PlacementRestartGaveUp> = Vec::new();
        let mut gave_up_alerts: Vec<GaveUpAlert> = Vec::new();
        let mut newly_gave_up_threads: BTreeSet<String> = BTreeSet::new();
        let mut drained_this_sync = std::collections::BTreeSet::new();

        let gave_up_description = |t: &PlacementSyncThread, reason: &str| {
            if t.last_error.trim().is_empty() {
                format!(
                    "{reason} Thread: {} on profile {} ({}).",
                    t.thread_id, t.profile, t.selection.model
                )
            } else {
                format!(
                    "{reason} Last error: {} Thread: {} on profile {} ({}).",
                    t.last_error.trim(),
                    t.thread_id,
                    t.profile,
                    t.selection.model
                )
            }
        };

        for t in &req.threads {
            if let Some(asked) = asked_by_thread.get(&t.thread_id) {
                if asked.kind == INSTRUCTION_KIND_RESTART {
                    let asked_run_id = extract_restart_run_id(&asked.id, &machine, &t.thread_id);
                    let run_advanced = !t.latest_run_id.is_empty()
                        && asked_run_id.is_some_and(|r| r != t.latest_run_id);
                    if t.running || run_advanced {
                        if let Some(open) = open_by_thread.get(&t.thread_id) {
                            moves_to_continue.extend(open.iter().cloned());
                        }
                        continue;
                    }
                    let failed_at_ts = parse_placement_time(&t.latest_run_completed_at)
                        .unwrap_or(now_time)
                        .timestamp()
                        .min(now_unix);
                    let target_accepts = decisions_by_id
                        .get(&t.profile)
                        .and_then(|dec| {
                            dec.ranked
                                .iter()
                                .find(|e| same_placement_entry(&e.selection, &asked.to))
                        })
                        .is_some_and(accepts_new_work);
                    let stale_or_ineligible = classify_restart_cause(t).is_none()
                        || now_unix - failed_at_ts > RESTART_MAX_AGE_SECS
                        || !same_placement_entry(&t.selection, &asked.from)
                        || !target_accepts;
                    if stale_or_ineligible {
                        if let Some(open) = open_by_thread.get(&t.thread_id) {
                            moves_to_drop.extend(open.iter().cloned());
                        }
                        continue;
                    }
                    let prompt = restart_prompt(&asked.from, &asked.to, &asked.reason);
                    resp_moves.push(PlacementSyncMoveResp {
                        id: asked.id.clone(),
                        thread_id: asked.thread_id.clone(),
                        kind: Some(INSTRUCTION_KIND_RESTART.into()),
                        from: asked.from.clone(),
                        to: asked.to.clone(),
                        reason: asked.reason.clone(),
                        prompt: Some(prompt),
                        expected_run_id: asked_run_id.filter(|r| !r.is_empty()).map(str::to_string),
                    });
                    continue;
                }
                if !same_placement_entry(&asked.from, &asked.to)
                    && same_placement_entry(&t.selection, &asked.to)
                {
                    if let Some(open) = open_by_thread.get(&t.thread_id) {
                        moves_to_continue.extend(open.iter().cloned());
                    }
                    continue;
                }
                resp_moves.push(PlacementSyncMoveResp {
                    id: asked.id.clone(),
                    thread_id: asked.thread_id.clone(),
                    kind: None,
                    from: asked.from.clone(),
                    to: asked.to.clone(),
                    reason: asked.reason.clone(),
                    prompt: None,
                    expected_run_id: None,
                });
                continue;
            }
            let Some(dec) = decisions_by_id.get(&t.profile) else {
                continue;
            };
            if t.delegate && !t.running {
                match evaluate_delegate_restart(
                    &machine,
                    t,
                    dec,
                    &policy,
                    &effective_restarts,
                    now_unix,
                    now_time,
                ) {
                    // Never fall through to ordinary idle moves/continuations for stopped delegates.
                    DelegateRestartOutcome::NotEligible
                    | DelegateRestartOutcome::AlreadyContinued
                    | DelegateRestartOutcome::WaitingForReset
                    | DelegateRestartOutcome::Backoff { .. }
                    | DelegateRestartOutcome::WaitingForCapacity => {
                        continue;
                    }
                    DelegateRestartOutcome::AlreadyGaveUp { id: _, at, reason } => {
                        // Do not re-emit `restart_gave_up` to ClickHouse on subsequent syncs:
                        // `observability.placement_decisions` has no server-side dedupe, so
                        // re-emitting across worker restarts or multiple workers would duplicate
                        // rows. Alerts are deduplicated by `(fingerprint, episode_at)` and still
                        // retry idempotently here.
                        let description = gave_up_description(t, &reason);
                        newly_gave_up_threads.insert(t.thread_id.clone());
                        gave_up_alerts.push(GaveUpAlert {
                            required_insert_id: None,
                            thread_id: t.thread_id.clone(),
                            title: t.title.clone(),
                            profile: t.profile.clone(),
                            run_id: t.latest_run_id.clone(),
                            description,
                            episode_at: at,
                        });
                        continue;
                    }
                    DelegateRestartOutcome::Restart {
                        to,
                        instruction_seq,
                        reason,
                        prompt,
                        ..
                    } => {
                        loads.entry(to.model.clone()).or_default().running += 1;
                        decisions_by_id = rerank(&loads);
                        let move_id = restart_instruction_id(
                            &machine,
                            &t.thread_id,
                            &t.latest_run_id,
                            instruction_seq,
                        );
                        let move_row = PlacementMoveRow {
                            id: move_id.clone(),
                            machine: machine.clone(),
                            thread_id: t.thread_id.clone(),
                            kind: INSTRUCTION_KIND_RESTART.into(),
                            from: t.selection.clone(),
                            to: to.clone(),
                            reason: reason.clone(),
                            at: now_unix,
                            state: "asked".into(),
                            done_at: None,
                        };
                        resp_moves.push(PlacementSyncMoveResp {
                            id: move_id,
                            thread_id: t.thread_id.clone(),
                            kind: Some(INSTRUCTION_KIND_RESTART.into()),
                            from: t.selection.clone(),
                            to,
                            reason,
                            prompt: Some(prompt),
                            expected_run_id: (!t.latest_run_id.is_empty())
                                .then(|| t.latest_run_id.clone()),
                        });
                        moves_to_insert.push(move_row);
                        continue;
                    }
                    DelegateRestartOutcome::GaveUp { reason, .. } => {
                        let gave_up_id =
                            restart_gave_up_id(&machine, &t.thread_id, &t.latest_run_id);
                        let description = gave_up_description(t, &reason);
                        moves_to_insert.push(PlacementMoveRow {
                            id: gave_up_id.clone(),
                            machine: machine.clone(),
                            thread_id: t.thread_id.clone(),
                            kind: INSTRUCTION_KIND_RESTART.into(),
                            from: t.selection.clone(),
                            to: t.selection.clone(),
                            reason: reason.clone(),
                            at: now_unix,
                            state: "gave_up".into(),
                            done_at: Some(now_unix),
                        });
                        restart_gave_up.push(PlacementRestartGaveUp {
                            id: gave_up_id.clone(),
                            profile: t.profile.clone(),
                            thread_id: t.thread_id.clone(),
                            from_model: t.selection.model.clone(),
                            reason,
                        });
                        newly_gave_up_threads.insert(t.thread_id.clone());
                        gave_up_alerts.push(GaveUpAlert {
                            required_insert_id: Some(gave_up_id),
                            thread_id: t.thread_id.clone(),
                            title: t.title.clone(),
                            profile: t.profile.clone(),
                            run_id: t.latest_run_id.clone(),
                            description,
                            episode_at: now_unix,
                        });
                        continue;
                    }
                }
            }
            if recent_move_by_thread.contains(&t.thread_id) {
                continue;
            }
            // One running thread per drained entry per sync: the next report
            // counts it there, so the entry turns full before it overfills.
            if placement_waits_for_reset(dec, &t.selection, &policy, now_time) {
                continue;
            }
            let mut drain = || {
                let drain = placement_drain_target(dec, &t.selection, &policy)?;
                drained_this_sync
                    .insert(model_key(&drain.to.instance_id, &drain.to.model))
                    .then_some(drain)
            };
            // Compacting in place happens once per session window: the thread then
            // runs on until the limit and moves with the short context.
            let compact = || {
                if !t.running {
                    return None;
                }
                let target = placement_compact_target(dec, &t.selection)?;
                let since = placement_compact_window_start(dec, &t.selection, now_time);
                let compacted = existing_moves.iter().any(|m| {
                    m.kind == INSTRUCTION_KIND_MOVE
                        && m.thread_id == t.thread_id
                        && m.at >= since
                        && same_placement_entry(&m.from, &m.to)
                        && same_placement_entry(&m.from, &t.selection)
                });
                (!compacted).then_some(target)
            };
            let Some(target) = placement_move_target(dec, &t.selection)
                .or_else(|| if t.running { drain() } else { None })
                .or_else(compact)
            else {
                continue;
            };
            if t.running && t.selection.model != target.to.model {
                if let Some(from) = loads.get_mut(&t.selection.model) {
                    from.running = (from.running - 1).max(0);
                }
                loads.entry(target.to.model.clone()).or_default().running += 1;
                decisions_by_id = rerank(&loads);
            }
            let move_id = format!("{machine}:{}:{}:{now_unix}", t.thread_id, target.to.model);
            let move_row = PlacementMoveRow {
                id: move_id.clone(),
                machine: machine.clone(),
                thread_id: t.thread_id.clone(),
                kind: INSTRUCTION_KIND_MOVE.into(),
                from: t.selection.clone(),
                to: target.to.clone(),
                reason: target.reason.clone(),
                at: now_unix,
                state: "asked".into(),
                done_at: None,
            };
            resp_moves.push(PlacementSyncMoveResp {
                id: move_id,
                thread_id: t.thread_id.clone(),
                kind: None,
                from: t.selection.clone(),
                to: target.to,
                reason: target.reason,
                prompt: None,
                expected_run_id: None,
            });
            moves_to_insert.push(move_row);
        }

        let mut inserted_gave_up_ids: BTreeSet<String> = BTreeSet::new();
        if !moves_to_drop.is_empty() || !moves_to_continue.is_empty() || !moves_to_insert.is_empty()
        {
            // Rocky limits a single write transaction to 256 SQL statements;
            // chunk acks and move inserts so large hosts never hit the quota.
            let closed: Vec<(String, String)> = moves_to_drop
                .into_iter()
                .map(|id| (id, "dropped".to_string()))
                .chain(
                    moves_to_continue
                        .into_iter()
                        .map(|id| (id, "continued".to_string())),
                )
                .collect();
            self.write_move_acks(&machine, &closed, now_unix).await?;
            for chunk in moves_to_insert.chunks(64) {
                let chunk = chunk.to_vec();
                let chunk_inserted = self
                    .db
                    .write(async move |tx| {
                        let mut inserted_ids = Vec::new();
                        for m in chunk {
                            let from_json = serde_json::to_string(&m.from).map_err(storage_err)?;
                            let to_json = serde_json::to_string(&m.to).map_err(storage_err)?;
                            if m.state == "gave_up" {
                                // Only the first concurrent sync to record a terminal `gave_up`
                                // row may emit `PlacementRestartGaveUp`, preventing duplicate
                                // ClickHouse events from simultaneous syncs on the same replica.
                                let iid = tx.next_id("instructions").await?;
                                let rows = tx
                                    .execute(
                                        "INSERT INTO instructions (id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, state, created_at, done_at) \
                                         SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ? \
                                         WHERE NOT EXISTS (SELECT 1 FROM instructions WHERE instruction_id = ?)",
                                        params![
                                            iid,
                                            m.id.clone(),
                                            m.machine,
                                            m.thread_id,
                                            m.kind,
                                            from_json,
                                            to_json,
                                            m.reason,
                                            m.state,
                                            m.at,
                                            m.done_at,
                                            m.id.clone(),
                                        ],
                                    )
                                    .await?;
                                if rows == 1 {
                                    inserted_ids.push(m.id);
                                }
                                continue;
                            }
                            tx.execute(
                                "DELETE FROM instructions WHERE instruction_id = ?",
                                params![m.id.clone()],
                            )
                            .await?;
                            let iid = tx.next_id("instructions").await?;
                            tx.execute(
                                "INSERT INTO instructions (id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, state, created_at, done_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                params![
                                    iid,
                                    m.id,
                                    m.machine,
                                    m.thread_id,
                                    m.kind,
                                    from_json,
                                    to_json,
                                    m.reason,
                                    m.state,
                                    m.at,
                                    m.done_at,
                                ],
                            )
                            .await?;
                        }
                        Ok::<_, PrismError>(inserted_ids)
                    })
                    .await?;
                inserted_gave_up_ids.extend(chunk_inserted);
            }
        }
        restart_gave_up.retain(|g| inserted_gave_up_ids.contains(&g.id));

        // Best-effort alert lifecycle for exhausted delegate restarts so a busy
        // alerts write never blocks a placement sync.
        for alert in &gave_up_alerts {
            if let Some(id) = &alert.required_insert_id
                && !inserted_gave_up_ids.contains(id)
            {
                continue;
            }
            let _ = self
                .record_delegate_restart_gave_up(
                    &machine,
                    &alert.thread_id,
                    Some((
                        &alert.title,
                        &alert.profile,
                        &alert.run_id,
                        &alert.description,
                        alert.episode_at,
                    )),
                    now_unix,
                )
                .await;
        }
        if fresh_report && let Ok(open_alerts) = self.open_delegate_restart_alerts(&machine).await {
            for (thread_id, alert_run_id) in open_alerts {
                if newly_gave_up_threads.contains(&thread_id) {
                    continue;
                }
                let recovered = match reported_threads.get(thread_id.as_str()) {
                    None => true,
                    Some(t) => {
                        t.running
                            || !t.delegate
                            || t.settled
                            || t.stop_requested
                            || matches!(t.status.as_str(), "completed" | "idle" | "rolled_back")
                            || (!alert_run_id.is_empty()
                                && !t.latest_run_id.is_empty()
                                && t.latest_run_id != alert_run_id)
                    }
                };
                if recovered {
                    let _ = self
                        .record_delegate_restart_gave_up(&machine, &thread_id, None, now_unix)
                        .await;
                }
            }
        }

        Ok(PlacementSyncResponse {
            v: 1,
            checked_at: now_time.to_rfc3339_opts(SecondsFormat::Secs, true),
            capabilities: Some(PlacementSyncCapabilities {
                delegate_restart: true,
            }),
            policy,
            profiles: resp_profiles,
            actions: PlacementSyncActions {
                text_generation: text_gen,
            },
            moves: resp_moves,
            restart_gave_up,
        })
    }

    /// Builds the phone/Mac `GET /v1/placement` view from the local Rocky replica.
    pub async fn placement_view(
        &self,
        cluster_machine: String,
        now_unix: i64,
    ) -> Result<PlacementView, PrismError> {
        let now_time = DateTime::from_timestamp(now_unix, 0).unwrap_or_else(Utc::now);
        let day_hosts = self
            .hosts_since(now_unix - PLACEMENT_DAY_REPORT_SECS)
            .await?;
        let fresh_hosts = self.fresh_hosts(now_unix).await?;
        let fresh_reports: BTreeSet<(&str, &str)> = fresh_hosts
            .iter()
            .map(|h| (h.name.as_str(), h.report.as_str()))
            .collect();
        let running_by_account = self.running_threads_for_hosts(&fresh_hosts).await?;

        struct ModelAgg {
            view: PlacementModelView,
            cluster_hidden: Option<bool>,
            machines: BTreeSet<String>,
        }
        let mut models_map: BTreeMap<String, ModelAgg> = BTreeMap::new();
        let mut cluster_models: Option<BTreeMap<String, PlacementHostModel>> = None;
        // Host reports carry no usage any more (reports stored before did);
        // the workers keep the readings they rank with in the snapshot.
        let snapshot = self.usage_snapshot().await?.unwrap_or_default();

        for host in &day_hosts {
            if host.name == cluster_machine
                && fresh_reports.contains(&(host.name.as_str(), host.report.as_str()))
            {
                let mut cm = BTreeMap::new();
                for m in &host.models {
                    let raw_reading = snapshot
                        .models
                        .get(&format!("{}/{}", m.instance_id, m.model));
                    let reading =
                        raw_reading.map(|r| snapshot_reading(r, snapshot.at, false, now_time));
                    cm.insert(
                        model_key(&m.instance_id, &m.model),
                        PlacementHostModel {
                            blocked: m
                                .blocked
                                .clone()
                                .filter(|b| !b.is_empty())
                                .or_else(|| raw_reading.and_then(|r| r.blocked.clone()))
                                .or_else(|| m.blocked.clone()),
                            session: reading
                                .as_ref()
                                .and_then(|r| r.session.clone())
                                .or_else(|| m.session.clone()),
                            weekly: reading
                                .as_ref()
                                .and_then(|r| r.weekly.clone())
                                .or_else(|| m.weekly.clone()),
                        },
                    );
                }
                cluster_models = Some(cm);
            }
            for m in &host.models {
                let k = model_key(&m.instance_id, &m.model);
                let agg = models_map.entry(k).or_insert_with(|| ModelAgg {
                    view: PlacementModelView {
                        instance_id: m.instance_id.clone(),
                        model: m.model.clone(),
                        label: m.label.clone(),
                        driver: String::new(),
                        provider: String::new(),
                        hidden: true,
                        reasoning: None,
                        machines: Vec::new(),
                    },
                    machines: BTreeSet::new(),
                    cluster_hidden: None,
                });
                let cluster = host.name == cluster_machine;
                if cluster {
                    agg.cluster_hidden = Some(m.hidden);
                }
                agg.view.hidden &= m.hidden;
                if (cluster || agg.view.label.is_empty()) && !m.label.is_empty() {
                    agg.view.label = m.label.clone();
                }
                if (cluster || agg.view.driver.is_empty()) && !m.driver.is_empty() {
                    agg.view.driver = m.driver.clone();
                }
                if (cluster || agg.view.provider.is_empty()) && !m.provider.is_empty() {
                    agg.view.provider = m.provider.clone();
                }
                if (cluster || agg.view.reasoning.is_none())
                    && let Some(r) = &m.reasoning
                {
                    agg.view.reasoning = Some(PlacementModelReasoningView {
                        levels: r.levels.clone(),
                        default: r.default.clone(),
                    });
                }
                agg.machines.insert(host.name.clone());
            }
        }

        let mut models = Vec::with_capacity(models_map.len());
        for agg in models_map.values_mut() {
            if agg.view.driver.is_empty() {
                agg.view.driver = guess_driver(&agg.view.instance_id);
            }
            if agg.view.provider.is_empty() {
                agg.view.provider = agg.view.instance_id.clone();
            }
            agg.view.hidden = agg.cluster_hidden.unwrap_or(agg.view.hidden);
            agg.view.machines = agg.machines.iter().cloned().collect();
            models.push(agg.view.clone());
        }
        models.sort_by(|a, b| {
            a.instance_id
                .cmp(&b.instance_id)
                .then_with(|| a.model.cmp(&b.model))
        });

        let mut loads: BTreeMap<String, PlacementLoad> = BTreeMap::new();
        for (acct, count) in &running_by_account {
            loads.entry(acct.clone()).or_default().running = *count;
        }
        for (acct, burn) in &snapshot.burn {
            loads
                .entry(acct.clone())
                .or_default()
                .burn_per_thread_per_hour = Some(*burn);
        }

        let profiles = self.placement_profiles().await?;
        let policy = self.placement_policy().await?;
        let alert_fix = self.alert_fix_profile().await?;
        let text_gen = self.text_generation_profile().await?;

        // Ranking sees each profile with the profiles it names expanded in
        // place (as the workers rank it); the rows show what the owner set.
        let expanded = expand_profile_references(&profiles);
        let mut profile_views = Vec::with_capacity(profiles.len());
        for (p, flat) in profiles.iter().zip(&expanded) {
            let ranked: Option<Vec<PlacementEntryDecision>> = cluster_models.as_ref().map(|cm| {
                let inputs: Vec<PlacementEntryInput> = flat
                    .entries
                    .iter()
                    .map(|e| PlacementEntryInput {
                        selection: PlacementSelection {
                            instance_id: e.instance_id.clone(),
                            model: e.model.clone(),
                            options: Vec::new(),
                        },
                        enabled: e.enabled,
                        session_share_of_weekly: e.session_share_of_weekly,
                    })
                    .collect();
                let dec = rank_placement_profile(
                    &p.id,
                    &p.label,
                    &inputs,
                    &policy,
                    cm,
                    &loads,
                    now_time,
                    vienna_tz(),
                );
                dec.ranked
            });
            let decision_by_key: Option<BTreeMap<String, &PlacementEntryDecision>> =
                ranked.as_ref().map(|ranked| {
                    ranked
                        .iter()
                        .map(|r| (model_key(&r.selection.instance_id, &r.selection.model), r))
                        .collect()
                });

            let mut rows = p.entries.clone();
            let held: BTreeSet<String> = p
                .entries
                .iter()
                .map(|e| model_key(&e.instance_id, &e.model))
                .collect();
            for m in &models {
                if !held.contains(&model_key(&m.instance_id, &m.model)) {
                    rows.push(PlacementEntryRow {
                        profile_id: p.id.clone(),
                        position: rows.len() as i32,
                        instance_id: m.instance_id.clone(),
                        model: m.model.clone(),
                        reasoning: String::new(),
                        enabled: false,
                        session_share_of_weekly: None,
                    });
                }
            }

            let mut entries = Vec::with_capacity(rows.len());
            for e in rows {
                let k = model_key(&e.instance_id, &e.model);
                let mut ev = PlacementEntryView {
                    instance_id: e.instance_id.clone(),
                    model: e.model.clone(),
                    label: String::new(),
                    driver: guess_driver(&e.instance_id),
                    provider: e.instance_id.clone(),
                    reasoning: e.reasoning,
                    enabled: e.enabled,
                    session_share_of_weekly: e.session_share_of_weekly,
                    state: String::new(),
                    reason: String::new(),
                    running_threads: None,
                };
                if let Some(agg) = models_map.get(&k) {
                    ev.label = agg.view.label.clone();
                    ev.driver = agg.view.driver.clone();
                    ev.provider = agg.view.provider.clone();
                }
                if is_profile_entry(&e.instance_id) {
                    let named = profiles.iter().position(|q| q.id == e.model);
                    ev.label = named.map_or_else(|| e.model.clone(), |i| profiles[i].label.clone());
                    ev.driver = PROFILE_ENTRY_INSTANCE.into();
                    ev.provider = "Profile".into();
                    // Its models as this profile ranks them: the best one speaks for it.
                    let members: BTreeSet<String> = named
                        .map(|i| {
                            expanded[i]
                                .entries
                                .iter()
                                .filter(|m| m.enabled)
                                .map(|m| model_key(&m.instance_id, &m.model))
                                .collect()
                        })
                        .unwrap_or_default();
                    if named.is_none() {
                        ev.state = "unavailable".into();
                        ev.reason = "Skipped: the profile it names no longer exists.".into();
                    } else if let Some(ranked) = &ranked {
                        let mine: Vec<&PlacementEntryDecision> = ranked
                            .iter()
                            .filter(|r| {
                                members.contains(&model_key(
                                    &r.selection.instance_id,
                                    &r.selection.model,
                                ))
                            })
                            .collect();
                        ev.running_threads = Some(mine.iter().map(|r| r.running_threads).sum());
                        if let Some(best) = mine.first() {
                            let name = models_map
                                .get(&model_key(
                                    &best.selection.instance_id,
                                    &best.selection.model,
                                ))
                                .map_or_else(
                                    || best.selection.model.clone(),
                                    |m| m.view.label.clone(),
                                );
                            ev.state = best.state.clone();
                            ev.reason = format!("Best of {}: {name}. {}", ev.label, best.reason)
                                .trim_end()
                                .to_string();
                        } else {
                            ev.state = "unavailable".into();
                            ev.reason = format!("{} has no enabled models.", ev.label);
                        }
                    }
                } else if let Some(dec_map) = &decision_by_key
                    && let Some(d) = dec_map.get(&k)
                {
                    ev.state = d.state.clone();
                    ev.reason = d.reason.clone();
                    ev.running_threads = Some(d.running_threads);
                }
                entries.push(ev);
            }
            profile_views.push(PlacementProfileView {
                id: p.id.clone(),
                label: p.label.clone(),
                configured_entry_count: p.entries.len(),
                entries,
            });
        }

        let move_rows = self.recent_placement_moves(20).await?;
        let moves = move_rows
            .into_iter()
            .map(|m| PlacementMoveView {
                machine: m.machine,
                thread_id: m.thread_id,
                kind: (m.kind != INSTRUCTION_KIND_MOVE).then_some(m.kind),
                from: m.from.model,
                to: m.to.model,
                reason: m.reason,
                at: m.at,
                state: m.state,
            })
            .collect();

        Ok(PlacementView {
            profiles: profile_views,
            models,
            alert_fix_profile: alert_fix.clone(),
            actions: PlacementActions {
                alert_fix,
                text_generation: text_gen,
            },
            roles: PLACEMENT_ROLES.iter().map(|s| (*s).to_string()).collect(),
            policy,
            moves,
        })
    }

    /// Saves every profile that ends in padding again, which drops it (see
    /// `put_placement_profile`). Returns the ids it trimmed. Editors that
    /// saved the padded list stored it before saves dropped it.
    pub async fn trim_profile_padding(&self, now_unix: i64) -> Result<Vec<String>, PrismError> {
        let mut trimmed = Vec::new();
        for profile in self.placement_profiles().await? {
            if !profile.entries.last().is_some_and(is_padding) {
                continue;
            }
            let entries = profile
                .entries
                .iter()
                .map(|e| PutPlacementEntryInput {
                    instance_id: e.instance_id.clone(),
                    model: e.model.clone(),
                    reasoning: e.reasoning.clone(),
                    enabled: e.enabled,
                    session_share_of_weekly: e.session_share_of_weekly,
                })
                .collect();
            let label = profile.label.clone();
            self.put_placement_profile(
                profile.id.clone(),
                PutPlacementProfileRequest { label, entries },
                now_unix,
            )
            .await?;
            trimmed.push(profile.id);
        }
        Ok(trimmed)
    }

    pub async fn put_placement_profile(
        &self,
        id: String,
        req: PutPlacementProfileRequest,
        now_unix: i64,
    ) -> Result<(), PrismError> {
        if !is_valid_profile_id(&id) {
            return Err(PrismError::InvalidInput(
                "Profile id must match ^[a-z0-9][a-z0-9-]{0,39}$.".into(),
            ));
        }
        let label = req.label.trim().to_string();
        if label.is_empty() {
            return Err(PrismError::InvalidInput(
                "Profile label is required.".into(),
            ));
        }

        let existing = self.placement_profiles().await?;
        let previous = existing.iter().find(|p| p.id == id);

        let day_hosts = self
            .hosts_since(now_unix - PLACEMENT_DAY_REPORT_SECS)
            .await?;
        let mut reasoning_levels: BTreeMap<String, Vec<String>> = BTreeMap::new();
        let mut known_models: BTreeSet<String> = BTreeSet::new();
        for host in &day_hosts {
            for m in &host.models {
                let k = model_key(&m.instance_id, &m.model);
                known_models.insert(k.clone());
                if let Some(r) = &m.reasoning
                    && !r.levels.is_empty()
                {
                    reasoning_levels.insert(k, r.levels.clone());
                }
            }
        }

        let mut entries = Vec::with_capacity(req.entries.len());
        for (i, e) in req.entries.iter().enumerate() {
            let inst = e.instance_id.trim().to_string();
            let model = e.model.trim().to_string();
            if inst.is_empty() || model.is_empty() {
                return Err(PrismError::InvalidInput(format!(
                    "Entry {} must name both instanceId and model.",
                    i + 1
                )));
            }
            if let Some(share) = e.session_share_of_weekly
                && !(0.1..=100.0).contains(&share)
            {
                return Err(PrismError::InvalidInput(
                    "sessionShareOfWeekly must be between 0.1 and 100.".into(),
                ));
            }
            let reasoning = e.reasoning.trim().to_string();
            if !reasoning.is_empty() {
                let k = model_key(&inst, &model);
                if known_models.contains(&k) {
                    let allowed = reasoning_levels
                        .get(&k)
                        .is_some_and(|levels| levels.iter().any(|l| l == &reasoning));
                    // A provider can change its advertised levels, including for
                    // hidden models that an editor preserves without showing.
                    let retained = previous.is_some_and(|profile| {
                        profile.entries.iter().any(|entry| {
                            entry.instance_id == inst
                                && entry.model == model
                                && entry.reasoning == reasoning
                        })
                    });
                    if !allowed && !retained {
                        return Err(PrismError::InvalidInput(format!(
                            "Unsupported reasoning level {reasoning:?} for {model}."
                        )));
                    }
                }
            }
            entries.push(PlacementEntryRow {
                profile_id: id.clone(),
                position: i as i32,
                instance_id: inst,
                model,
                reasoning,
                enabled: e.enabled,
                session_share_of_weekly: e.session_share_of_weekly,
            });
        }

        // The view lists every model a host reports, appending the ones a
        // profile doesn't name as disabled rows. An editor that saves the
        // list it shows sends them back: a disabled entry at the end with
        // nothing set says no more than its absence, so it isn't stored.
        while entries.last().is_some_and(is_padding) {
            entries.pop();
        }
        // A profile entry names another existing profile and must not lead
        // back to this one: ranking expands it in place.
        let mut with_this: Vec<PlacementProfileRow> =
            existing.iter().filter(|p| p.id != id).cloned().collect();
        with_this.push(PlacementProfileRow {
            id: id.clone(),
            label: label.clone(),
            position: 0,
            entries: entries.clone(),
        });
        for e in entries.iter().filter(|e| is_profile_entry(&e.instance_id)) {
            if !existing.iter().any(|p| p.id == e.model && p.id != id) {
                return Err(PrismError::InvalidInput(format!(
                    "Profile entry {:?} names no other profile.",
                    e.model
                )));
            }
            if !e.reasoning.is_empty() || e.session_share_of_weekly.is_some() {
                return Err(PrismError::InvalidInput(
                    "A profile entry takes no reasoning or weekly share.".into(),
                ));
            }
        }
        if referenced_profiles(&with_this, &id).contains(&id) {
            return Err(PrismError::InvalidInput(
                "This profile would include itself through its profile entries.".into(),
            ));
        }
        if previous.is_some_and(|p| p.label == label && p.entries == entries) {
            return Ok(());
        }
        let next_pos = existing
            .iter()
            .map(|p| p.position)
            .max()
            .map_or(0, |m| m + 1);

        let previous = previous.cloned();
        self.db
            .write(async move |tx| {
                let mut previous_by_position = BTreeMap::new();
                if let Some(profile) = &previous {
                    if profile.label != label {
                        tx.execute(
                            "UPDATE profiles SET label = ? WHERE slug = ?",
                            params![label.clone(), id.clone()],
                        )
                        .await?;
                    }
                    for row in &profile.entries {
                        // Multiple replicas can have inserted different entries at
                        // the same position. Treat such a position as changed.
                        previous_by_position
                            .entry(row.position)
                            .and_modify(|entry| *entry = None)
                            .or_insert(Some(row));
                    }
                    for (&position, &old) in &previous_by_position {
                        if old.is_some() && old == entries.get(position as usize) {
                            continue;
                        }
                        tx.execute(
                            "DELETE FROM profile_entries WHERE profile = ? AND position = ?",
                            params![id.clone(), position],
                        )
                        .await?;
                    }
                } else {
                    let pid = tx.next_id("profiles").await?;
                    tx.execute(
                        "INSERT INTO profiles (id, slug, label, position) VALUES (?, ?, ?, ?)",
                        params![pid, id.clone(), label, next_pos],
                    )
                    .await?;
                }
                for (i, e) in entries.iter().enumerate() {
                    if previous_by_position.get(&e.position) == Some(&Some(e)) {
                        continue;
                    }
                    let eid = tx.next_id("profile_entries").await?;
                    tx.execute(
                        "INSERT INTO profile_entries (id, profile, position, instance_id, model, reasoning, enabled, session_share_of_weekly) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        params![
                            eid,
                            id.clone(),
                            i as i32,
                            e.instance_id.clone(),
                            e.model.clone(),
                            e.reasoning.clone(),
                            e.enabled,
                            opt_f64_to_sql(e.session_share_of_weekly)?,
                        ],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await?;
        Ok(())
    }

    pub async fn delete_placement_profile(&self, id: String) -> Result<(), PrismError> {
        if !is_valid_profile_id(&id) {
            return Err(PrismError::NotFound);
        }
        if id == self.alert_fix_profile().await? {
            return Err(PrismError::Conflict(
                "Cannot delete the profile used for alert fixes.".into(),
            ));
        }
        if id == self.text_generation_profile().await? {
            return Err(PrismError::Conflict(
                "Cannot delete the profile used for text generation.".into(),
            ));
        }
        let policy = self.placement_policy().await?;
        for (role, profile) in &policy.role_profiles {
            if profile == &id {
                return Err(PrismError::Conflict(format!(
                    "Cannot delete the profile the {role} role uses."
                )));
            }
        }
        let existing = self.placement_profiles().await?;
        if !existing.iter().any(|p| p.id == id) {
            return Err(PrismError::NotFound);
        }
        let users: Vec<&str> = existing
            .iter()
            .filter(|p| {
                p.id != id
                    && p.entries
                        .iter()
                        .any(|e| is_profile_entry(&e.instance_id) && e.model == id)
            })
            .map(|p| p.label.as_str())
            .collect();
        if !users.is_empty() {
            return Err(PrismError::Conflict(format!(
                "Cannot delete a profile that {} uses.",
                users.join(", ")
            )));
        }
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM profile_entries WHERE profile = ?",
                    params![id.clone()],
                )
                .await?;
                tx.execute("DELETE FROM profiles WHERE slug = ?", params![id])
                    .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn order_placement_profiles(&self, ids: Vec<String>) -> Result<(), PrismError> {
        let profiles = self.placement_profiles().await?;
        let existing: BTreeSet<String> = profiles.into_iter().map(|p| p.id).collect();
        let mut seen: BTreeSet<String> = BTreeSet::new();
        for id in &ids {
            if !existing.contains(id) {
                return Err(PrismError::InvalidInput(format!("Unknown profile {id:?}.")));
            }
            if !seen.insert(id.clone()) {
                return Err(PrismError::InvalidInput(format!(
                    "Duplicate profile {id:?}."
                )));
            }
        }
        if seen.len() != existing.len() {
            return Err(PrismError::InvalidInput(
                "Order must list every profile.".into(),
            ));
        }
        self.db
            .write(async move |tx| {
                for (i, id) in ids.into_iter().enumerate() {
                    tx.execute(
                        "UPDATE profiles SET position = ? WHERE slug = ?",
                        params![i as i32, id],
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn set_alert_fix_profile(&self, profile_id: String) -> Result<(), PrismError> {
        let profile_id = profile_id.trim().to_string();
        let profiles = self.placement_profiles().await?;
        if !profiles.iter().any(|p| p.id == profile_id) {
            return Err(PrismError::InvalidInput(format!(
                "Unknown profile {profile_id:?}."
            )));
        }
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM actions WHERE action = ?",
                    params![ACTION_ALERT_FIX],
                )
                .await?;
                let aid = tx.next_id("actions").await?;
                tx.execute(
                    "INSERT INTO actions (id, action, profile) VALUES (?, ?, ?)",
                    params![aid, ACTION_ALERT_FIX, profile_id],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn set_placement_actions(
        &self,
        req: SetPlacementActionsRequest,
    ) -> Result<(), PrismError> {
        let profiles = self.placement_profiles().await?;
        let exists: BTreeSet<String> = profiles.into_iter().map(|p| p.id).collect();
        let check_known = |what: &str, id: &str| -> Result<(), PrismError> {
            if !exists.contains(id) {
                return Err(PrismError::InvalidInput(format!(
                    "Unknown profile {id:?} for {what}."
                )));
            }
            Ok(())
        };

        if let Some(af) = &req.alert_fix {
            check_known("alert fixes", af.trim())?;
        }
        if let Some(tg) = &req.text_generation {
            let trimmed = tg.trim();
            if !trimmed.is_empty() {
                check_known("text generation", trimmed)?;
            }
        }
        let mut roles_to_set: Option<BTreeMap<String, String>> = None;
        if let Some(role_map) = &req.role_profiles {
            let mut roles = BTreeMap::new();
            for (role, id_opt) in role_map {
                if !PLACEMENT_ROLES.contains(&role.as_str()) {
                    return Err(PrismError::InvalidInput(format!("Unknown role {role:?}.")));
                }
                if let Some(id) = id_opt {
                    let trimmed = id.trim();
                    if !trimmed.is_empty() {
                        check_known(&format!("the {role} role"), trimmed)?;
                        roles.insert(role.clone(), trimmed.to_string());
                    }
                }
            }
            roles_to_set = Some(roles);
        }

        self.db
            .write(async move |tx| {
                if let Some(af) = req.alert_fix {
                    tx.execute(
                        "DELETE FROM actions WHERE action = ?",
                        params![ACTION_ALERT_FIX],
                    )
                    .await?;
                    let aid = tx.next_id("actions").await?;
                    tx.execute(
                        "INSERT INTO actions (id, action, profile) VALUES (?, ?, ?)",
                        params![aid, ACTION_ALERT_FIX, af.trim()],
                    )
                    .await?;
                }
                if let Some(tg) = req.text_generation {
                    tx.execute(
                        "DELETE FROM actions WHERE action = ?",
                        params![ACTION_TEXT_GENERATION],
                    )
                    .await?;
                    let trimmed = tg.trim();
                    if !trimmed.is_empty() {
                        let aid = tx.next_id("actions").await?;
                        tx.execute(
                            "INSERT INTO actions (id, action, profile) VALUES (?, ?, ?)",
                            params![aid, ACTION_TEXT_GENERATION, trimmed],
                        )
                        .await?;
                    }
                }
                if let Some(roles) = roles_to_set {
                    for role in PLACEMENT_ROLES {
                        tx.execute("DELETE FROM actions WHERE action = ?", params![*role])
                            .await?;
                    }
                    for (role, profile) in roles {
                        let aid = tx.next_id("actions").await?;
                        tx.execute(
                            "INSERT INTO actions (id, action, profile) VALUES (?, ?, ?)",
                            params![aid, role, profile],
                        )
                        .await?;
                    }
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn set_placement_policy(&self, policy: PlacementPolicy) -> Result<(), PrismError> {
        if !(50.0..=100.0).contains(&policy.switch_at_percent) {
            return Err(PrismError::InvalidInput(
                "switchAtPercent must be between 50 and 100.".into(),
            ));
        }
        if !(0.0..=20.0).contains(&policy.weekly_slack_sessions) {
            return Err(PrismError::InvalidInput(
                "weeklySlackSessions must be between 0 and 20.".into(),
            ));
        }
        if let Some(m) = policy.weekly_move_slack_sessions
            && !(0.0..=20.0).contains(&m)
        {
            return Err(PrismError::InvalidInput(
                "weeklyMoveSlackSessions must be between 0 and 20.".into(),
            ));
        }
        if let Some(h) = &policy.active_hours
            && (h.start < 0 || h.start > 23 || h.end < 1 || h.end > 24 || h.start == h.end)
        {
            return Err(PrismError::InvalidInput(
                "activeHours start must be 0..23 and end 1..24, and they must differ.".into(),
            ));
        }
        for (role, profile) in &policy.role_profiles {
            if !is_valid_profile_id(profile) {
                return Err(PrismError::InvalidInput(format!(
                    "Role {role:?} names an invalid profile id."
                )));
            }
        }

        self.db
            .write(async move |tx| {
                for key in [
                    POLICY_SWITCH_AT,
                    POLICY_WEEKLY_SLACK,
                    POLICY_WEEKLY_MOVE_SLACK,
                    POLICY_ACTIVE_HOURS,
                ] {
                    tx.execute("DELETE FROM policy WHERE key = ?", params![key])
                        .await?;
                }
                let pid1 = tx.next_id("policy").await?;
                tx.execute(
                    "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                    params![pid1, POLICY_SWITCH_AT, policy.switch_at_percent.to_string()],
                )
                .await?;
                let pid2 = tx.next_id("policy").await?;
                tx.execute(
                    "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                    params![
                        pid2,
                        POLICY_WEEKLY_SLACK,
                        policy.weekly_slack_sessions.to_string()
                    ],
                )
                .await?;
                if let Some(slack) = policy.weekly_move_slack_sessions {
                    let pid = tx.next_id("policy").await?;
                    tx.execute(
                        "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                        params![pid, POLICY_WEEKLY_MOVE_SLACK, slack.to_string()],
                    )
                    .await?;
                }
                if let Some(ah) = &policy.active_hours {
                    let ah_json = serde_json::to_string(ah).map_err(storage_err)?;
                    let pid3 = tx.next_id("policy").await?;
                    tx.execute(
                        "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                        params![pid3, POLICY_ACTIVE_HOURS, ah_json],
                    )
                    .await?;
                }
                for role in PLACEMENT_ROLES {
                    tx.execute("DELETE FROM actions WHERE action = ?", params![*role])
                        .await?;
                }
                for (role, profile) in policy.role_profiles {
                    let aid = tx.next_id("actions").await?;
                    tx.execute(
                        "INSERT INTO actions (id, action, profile) VALUES (?, ?, ?)",
                        params![aid, role, profile],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await?;
        Ok(())
    }

    /// Sets `account`'s temporary limit, or removes it with `None`. Each
    /// percent is how much of the window placement lets the account use,
    /// 1 to 100; `until` (RFC 3339, empty for no end) must lie ahead.
    pub async fn set_account_limit(
        &self,
        account: &str,
        limit: Option<PlacementAccountLimit>,
        now_unix: i64,
    ) -> Result<(), PrismError> {
        if account.is_empty() || account.contains('/') {
            return Err(PrismError::InvalidInput(
                "Name a gateway account, like claude-alex.".into(),
            ));
        }
        if let Some(limit) = &limit {
            if limit.session_percent.is_none() && limit.weekly_percent.is_none() {
                return Err(PrismError::InvalidInput(
                    "Give sessionPercent, weeklyPercent or both.".into(),
                ));
            }
            for p in [limit.session_percent, limit.weekly_percent]
                .into_iter()
                .flatten()
            {
                if !(1.0..=100.0).contains(&p) {
                    return Err(PrismError::InvalidInput(
                        "Limits are percents from 1 to 100.".into(),
                    ));
                }
            }
            if !limit.until.is_empty()
                && !crate::rank::parse_placement_time(&limit.until)
                    .is_some_and(|t| t.timestamp() > now_unix)
            {
                return Err(PrismError::InvalidInput(
                    "until must be a time ahead, like 2026-11-28T08:00:00Z.".into(),
                ));
            }
        }
        let key = format!("{POLICY_ACCOUNT_LIMIT}{account}");
        self.db
            .write(async move |tx| {
                tx.execute("DELETE FROM policy WHERE key = ?", params![key.clone()])
                    .await?;
                if let Some(limit) = limit {
                    let value = serde_json::to_string(&limit).map_err(storage_err)?;
                    let id = tx.next_id("policy").await?;
                    tx.execute(
                        "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                        params![id, key, value],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await?;
        Ok(())
    }

    /// The profile accounts whose weekly window ended and has not started
    /// again, for the leader to send each a very small prompt (`crate::weekly`).
    /// An account counts when an enabled profile entry names it and `usage`
    /// (ClickHouse) has a weekly reading for it within [`USAGE_FRESH_SECS`]:
    /// pooled names (`agy-pro`) are no single account. Antigravity's pools
    /// stand for its accounts instead: once an enabled entry runs a
    /// third-party model on Antigravity, every Antigravity account counts,
    /// prompted on a third-party model of its own from `gateway_models` (its
    /// weekly window is the third-party allowance). Stores each running
    /// window's reset the first time it shows, and counts a prompt as sent
    /// when it returns the account, so a lost or failed prompt is tried again
    /// only after `WEEKLY_ACTIVATION_RETRY_SECS`.
    pub async fn due_weekly_activations(
        &self,
        now_unix: i64,
        usage: &UsageByAccount,
        gateway_models: &[String],
    ) -> Result<Vec<WeeklyActivation>, PrismError> {
        let now_time = DateTime::from_timestamp(now_unix, 0).unwrap_or_else(Utc::now);
        // Each account with the models its enabled entries name, in profile order.
        let mut models_by_account: BTreeMap<String, Vec<String>> = BTreeMap::new();
        let mut antigravity_third_party = false;
        for p in expand_profile_references(&self.placement_profiles().await?) {
            for e in p.entries.iter().filter(|e| e.enabled) {
                let account = account_of(&e.model);
                if (guess_driver(&e.instance_id) == ANTIGRAVITY
                    || guess_driver(account) == ANTIGRAVITY)
                    && is_third_party_model(&e.model)
                {
                    antigravity_third_party = true;
                }
                let models = models_by_account.entry(account.to_string()).or_default();
                if !models.contains(&e.model) {
                    models.push(e.model.clone());
                }
            }
        }
        // The account to prompt with the model to send it to.
        let mut targets: BTreeMap<String, String> = models_by_account
            .iter()
            .filter(|(account, _)| {
                usage
                    .get(*account)
                    .is_none_or(|u| u.provider != ANTIGRAVITY)
            })
            .map(|(account, models)| (account.clone(), models[0].clone()))
            .collect();
        if antigravity_third_party {
            for (account, _) in usage.iter().filter(|(_, u)| u.provider == ANTIGRAVITY) {
                let named = models_by_account
                    .get(account)
                    .map_or(&[][..], Vec::as_slice);
                if let Some(model) = antigravity_activation_model(account, named, gateway_models) {
                    targets.insert(account.clone(), model);
                }
            }
        }
        if targets.is_empty() {
            return Ok(Vec::new());
        }

        let mut states: BTreeMap<String, WeeklyActivationState> = BTreeMap::new();
        let mut rows = self
            .db
            .query("SELECT key, value FROM policy", params![])
            .await
            .map_err(storage_err)?;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let key: String = row.get("key").map_err(storage_err)?;
            let Some(account) = key.strip_prefix(POLICY_WEEKLY_ACTIVATION) else {
                continue;
            };
            let value: String = row.get("value").map_err(storage_err)?;
            let Ok(state) = serde_json::from_str::<WeeklyActivationState>(&value) else {
                continue;
            };
            // Two leaders in a row may each have written one; the later prompt counts.
            if states
                .get(account)
                .is_none_or(|kept| kept.pinged_at < state.pinged_at)
            {
                states.insert(account.to_string(), state);
            }
        }
        drop(rows);

        let mut writes: Vec<(String, WeeklyActivationState)> = Vec::new();
        let mut due = Vec::new();
        for (account, model) in &targets {
            let account_readings: Vec<PlacementWindow> = usage
                .get(account)
                .filter(|u| now_unix - u.observed_at <= USAGE_FRESH_SECS)
                .and_then(|u| u.weekly.clone())
                .into_iter()
                .collect();
            let state = states.get(account).cloned().unwrap_or_default();
            match weekly_activation_step(&account_readings, &state, now_time) {
                WeeklyActivationStep::Wait => {}
                WeeklyActivationStep::Remember(resets_at) => writes.push((
                    account.clone(),
                    WeeklyActivationState {
                        resets_at,
                        pinged_at: state.pinged_at,
                        tries: 0,
                    },
                )),
                WeeklyActivationStep::Activate => {
                    writes.push((
                        account.clone(),
                        WeeklyActivationState {
                            pinged_at: now_unix,
                            tries: state.tries + 1,
                            ..state
                        },
                    ));
                    due.push(WeeklyActivation {
                        account: account.clone(),
                        model: model.clone(),
                    });
                }
            }
        }
        if !writes.is_empty() {
            self.db
                .write(async move |tx| {
                    for (account, state) in writes {
                        let key = format!("{POLICY_WEEKLY_ACTIVATION}{account}");
                        let value = serde_json::to_string(&state).map_err(storage_err)?;
                        tx.execute("DELETE FROM policy WHERE key = ?", params![key.clone()])
                            .await?;
                        let id = tx.next_id("policy").await?;
                        tx.execute(
                            "INSERT INTO policy (id, key, value) VALUES (?, ?, ?)",
                            params![id, key, value],
                        )
                        .await?;
                    }
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        Ok(due)
    }

    /// Returns the moves and delegate restarts for `machine` that are still
    /// asked or were created at or after `since`, sorted by (created_at, instruction_id).
    pub async fn machine_placement_moves(
        &self,
        machine: String,
        since: i64,
    ) -> Result<Vec<PlacementMoveRow>, PrismError> {
        let mut moves = self
            .placement_moves(
                "SELECT id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, created_at, state, done_at \
                 FROM instructions WHERE host = ? AND kind IN ('move', 'restart')",
                params![machine],
            )
            .await?;
        moves.retain(|m| m.state == "asked" || m.at >= since);
        Ok(moves)
    }

    async fn recent_placement_moves(
        &self,
        limit: usize,
    ) -> Result<Vec<PlacementMoveRow>, PrismError> {
        let mut moves = self
            .placement_moves(
                "SELECT id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, created_at, state, done_at \
                 FROM instructions WHERE kind IN ('move', 'restart')",
                params![],
            )
            .await?;
        moves.reverse();
        moves.truncate(limit);
        Ok(moves)
    }

    /// Reads move and restart rows, keeps one row per instruction id (the smallest Rocky id),
    /// resolves each state from its acknowledgements and sorts by (created_at, id).
    async fn placement_moves(
        &self,
        sql: &str,
        params: Vec<SqlValue>,
    ) -> Result<Vec<PlacementMoveRow>, PrismError> {
        let mut rows = self.db.query(sql, params).await.map_err(storage_err)?;
        let mut by_id: BTreeMap<String, (Vec<u8>, PlacementMoveRow)> = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let row_id = id_bytes(&row.get::<SqlValue>("id").map_err(storage_err)?);
            let from_raw: String = row.get("from_selection_json").map_err(storage_err)?;
            let to_raw: String = row.get("selection_json").map_err(storage_err)?;
            let from: PlacementSelection = serde_json::from_str(&from_raw).map_err(storage_err)?;
            let to: PlacementSelection = serde_json::from_str(&to_raw).map_err(storage_err)?;
            let m = PlacementMoveRow {
                id: row.get("instruction_id").map_err(storage_err)?,
                machine: row.get("host").map_err(storage_err)?,
                thread_id: row.get("thread_id").map_err(storage_err)?,
                kind: row.get("kind").map_err(storage_err)?,
                from,
                to,
                reason: row.get("reason").map_err(storage_err)?,
                at: row.get("created_at").map_err(storage_err)?,
                state: row.get("state").map_err(storage_err)?,
                done_at: row.get("done_at").map_err(storage_err)?,
            };
            match by_id.get(&m.id) {
                Some((kept, _)) if *kept <= row_id => {}
                _ => {
                    by_id.insert(m.id.clone(), (row_id, m));
                }
            }
        }
        drop(rows);

        let acks = self.move_ack_states().await?;
        let mut out: Vec<PlacementMoveRow> = by_id
            .into_values()
            .map(|(_, mut m)| {
                if let Some(state) = acks.get(&(m.machine.clone(), m.id.clone())) {
                    m.state = state.clone();
                }
                m
            })
            .collect();
        out.sort_by(|a, b| a.at.cmp(&b.at).then_with(|| a.id.cmp(&b.id)));
        Ok(out)
    }

    /// The acknowledgements in `moves` that change what is stored for
    /// `machine`: one per move id (the last the request names), and none
    /// whose move already has that state.
    async fn new_move_acks(
        &self,
        machine: &str,
        moves: &[crate::types::PlacementMoveAck],
    ) -> Result<Vec<(String, String)>, PrismError> {
        let mut by_id: BTreeMap<&str, &str> = BTreeMap::new();
        for ack in moves {
            if !ack.id.is_empty() && (ack.state == "continued" || ack.state == "failed") {
                by_id.insert(&ack.id, &ack.state);
            }
        }
        if by_id.is_empty() {
            return Ok(Vec::new());
        }
        let stored = self.move_ack_states().await?;
        Ok(by_id
            .into_iter()
            .filter(|(id, state)| {
                stored
                    .get(&(machine.to_string(), (*id).to_string()))
                    .map(String::as_str)
                    != Some(*state)
            })
            .map(|(id, state)| (id.to_string(), state.to_string()))
            .collect())
    }

    /// Stores `(move id, state)` acknowledgements for `machine`, at most
    /// [`MOVE_ACKS_PER_WRITE`] per transaction, and marks the acknowledged
    /// `instructions` rows done in separate single-table transactions. A write
    /// that fails leaves the earlier ones stored; the retry skips them
    /// ([`Self::new_move_acks`]).
    async fn write_move_acks(
        &self,
        machine: &str,
        acks: &[(String, String)],
        now_unix: i64,
    ) -> Result<(), PrismError> {
        for chunk in acks.chunks(MOVE_ACKS_PER_WRITE) {
            let chunk = chunk.to_vec();
            let machine_w = machine.to_string();
            self.db
                .write(async move |tx| {
                    for (id, state) in chunk {
                        let aid = tx.next_id("move_acks").await?;
                        tx.execute(
                            "INSERT INTO move_acks (id, instruction_id, host, state, at) VALUES (?, ?, ?, ?, ?)",
                            params![aid, id, machine_w.clone(), state, now_unix],
                        )
                        .await?;
                    }
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        for chunk in acks.chunks(MOVE_ACKS_PER_WRITE) {
            let chunk = chunk.to_vec();
            let machine_w = machine.to_string();
            self.db
                .write(async move |tx| {
                    for (id, state) in chunk {
                        tx.execute(
                            "UPDATE instructions SET state = ?, done_at = ? WHERE instruction_id = ? AND host = ? AND done_at IS NULL",
                            params![state, now_unix, id, machine_w.clone()],
                        )
                        .await?;
                    }
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        Ok(())
    }

    /// Removes acknowledged `instructions` and `move_acks` older than `before`,
    /// writing nothing when there is nothing to prune.
    ///
    /// A move's state comes from its acknowledgements as well as its
    /// `instructions` row, and rows acknowledged before `done_at` existed (or
    /// whose done update was lost) still have `done_at IS NULL`. Those are first
    /// marked done from their latest acknowledgement, so dropping an old
    /// acknowledgement never turns an answered move back into an open one.
    pub async fn prune_done_instructions(&self, before: i64) -> Result<(), PrismError> {
        self.backfill_acked_instructions().await?;
        let mut rows = self
            .db
            .query(
                "SELECT id FROM instructions WHERE done_at IS NOT NULL AND done_at < ? LIMIT 1",
                params![before],
            )
            .await
            .map_err(storage_err)?;
        let has_done = rows.next().await.map_err(storage_err)?.is_some();
        drop(rows);
        if has_done {
            self.db
                .write(async move |tx| {
                    tx.execute(
                        "DELETE FROM instructions WHERE done_at IS NOT NULL AND done_at < ?",
                        params![before],
                    )
                    .await?;
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        let mut rows = self
            .db
            .query(
                "SELECT id FROM move_acks WHERE at < ? LIMIT 1",
                params![before],
            )
            .await
            .map_err(storage_err)?;
        let has_acks = rows.next().await.map_err(storage_err)?.is_some();
        drop(rows);
        if has_acks {
            self.db
                .write(async move |tx| {
                    tx.execute("DELETE FROM move_acks WHERE at < ?", params![before])
                        .await?;
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        Ok(())
    }

    /// Marks every acknowledged move whose `instructions` row still has
    /// `done_at IS NULL` done, with the state and time of its latest
    /// acknowledgement. Writes nothing when no such row exists.
    async fn backfill_acked_instructions(&self) -> Result<(), PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT instruction_id, host FROM instructions WHERE kind IN ('move', 'restart') AND done_at IS NULL",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut pending: BTreeSet<(String, String)> = BTreeSet::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            pending.insert((
                row.get::<String>("host").map_err(storage_err)?,
                row.get::<String>("instruction_id").map_err(storage_err)?,
            ));
        }
        drop(rows);
        if pending.is_empty() {
            return Ok(());
        }
        let acks = self.latest_move_acks().await?;
        let backfill: Vec<(String, String, String, i64)> = pending
            .into_iter()
            .filter_map(|key| {
                let (state, at) = acks.get(&key)?.clone();
                Some((key.0, key.1, state, at))
            })
            .collect();
        for chunk in backfill.chunks(MOVE_ACKS_PER_WRITE) {
            let chunk = chunk.to_vec();
            self.db
                .write(async move |tx| {
                    for (host, id, state, at) in chunk {
                        tx.execute(
                            "UPDATE instructions SET state = ?, done_at = ? WHERE instruction_id = ? AND host = ? AND done_at IS NULL",
                            params![state, at, id, host],
                        )
                        .await?;
                    }
                    Ok::<_, PrismError>(())
                })
                .await?;
        }
        Ok(())
    }

    /// Returns the acknowledged state per (host, move id): the latest by time,
    /// ties broken by the larger Rocky id.
    async fn move_ack_states(&self) -> Result<BTreeMap<(String, String), String>, PrismError> {
        Ok(self
            .latest_move_acks()
            .await?
            .into_iter()
            .map(|(k, (state, _))| (k, state))
            .collect())
    }

    /// Returns the latest acknowledgement per (host, move id) as (state, at):
    /// the latest by time, ties broken by the larger Rocky id.
    async fn latest_move_acks(
        &self,
    ) -> Result<BTreeMap<(String, String), (String, i64)>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT id, instruction_id, host, state, at FROM move_acks",
                params![],
            )
            .await
            .map_err(storage_err)?;
        // (host, move id) -> ((at, row id), state)
        type Latest = BTreeMap<(String, String), ((i64, Vec<u8>), String)>;
        let mut latest: Latest = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let order = (
                row.get::<i64>("at").map_err(storage_err)?,
                id_bytes(&row.get::<SqlValue>("id").map_err(storage_err)?),
            );
            let key = (
                row.get::<String>("host").map_err(storage_err)?,
                row.get::<String>("instruction_id").map_err(storage_err)?,
            );
            let state: String = row.get("state").map_err(storage_err)?;
            match latest.get(&key) {
                Some((kept, _)) if *kept >= order => {}
                _ => {
                    latest.insert(key, (order, state));
                }
            }
        }
        Ok(latest
            .into_iter()
            .map(|(k, ((at, _), state))| (k, (state, at)))
            .collect())
    }

    async fn placement_profiles(&self) -> Result<Vec<PlacementProfileRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT slug, label, position FROM profiles ORDER BY position ASC, slug ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut profiles = Vec::new();
        let mut by_id: BTreeMap<String, usize> = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let id: String = row.get("slug").map_err(storage_err)?;
            let label: String = row.get("label").map_err(storage_err)?;
            let position: i32 = row.get("position").map_err(storage_err)?;
            by_id.insert(id.clone(), profiles.len());
            profiles.push(PlacementProfileRow {
                id,
                label,
                position,
                entries: Vec::new(),
            });
        }
        drop(rows);

        let mut erows = self
            .db
            .query(
                "SELECT profile, position, instance_id, model, reasoning, enabled, session_share_of_weekly \
                 FROM profile_entries ORDER BY profile ASC, position ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        while let Some(row) = erows.next().await.map_err(storage_err)? {
            let profile_id: String = row.get("profile").map_err(storage_err)?;
            let share_val: SqlValue = row.get("session_share_of_weekly").map_err(storage_err)?;
            let entry = PlacementEntryRow {
                profile_id: profile_id.clone(),
                position: row.get("position").map_err(storage_err)?,
                instance_id: row.get("instance_id").map_err(storage_err)?,
                model: row.get("model").map_err(storage_err)?,
                reasoning: row.get("reasoning").map_err(storage_err)?,
                enabled: row.get("enabled").map_err(storage_err)?,
                session_share_of_weekly: sql_to_opt_f64(&share_val),
            };
            if let Some(&idx) = by_id.get(&profile_id) {
                profiles[idx].entries.push(entry);
            }
        }
        Ok(profiles)
    }

    async fn placement_policy(&self) -> Result<PlacementPolicy, PrismError> {
        let mut policy = PlacementPolicy::default();
        let mut rows = self
            .db
            .query("SELECT key, value FROM policy", params![])
            .await
            .map_err(storage_err)?;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let key: String = row.get("key").map_err(storage_err)?;
            let value: String = row.get("value").map_err(storage_err)?;
            match key.as_str() {
                POLICY_SWITCH_AT => {
                    if let Ok(v) = value.parse::<f64>() {
                        policy.switch_at_percent = v;
                    }
                }
                POLICY_WEEKLY_SLACK => {
                    if let Ok(v) = value.parse::<f64>() {
                        policy.weekly_slack_sessions = v;
                    }
                }
                POLICY_WEEKLY_MOVE_SLACK => {
                    if let Ok(v) = value.parse::<f64>() {
                        policy.weekly_move_slack_sessions = Some(v);
                    }
                }
                POLICY_ACTIVE_HOURS => {
                    if let Ok(ah) = serde_json::from_str::<PlacementActiveHours>(&value) {
                        policy.active_hours = Some(ah);
                    }
                }
                _ => {
                    if let Some(account) = key.strip_prefix(POLICY_ACCOUNT_LIMIT)
                        && let Ok(limit) = serde_json::from_str::<PlacementAccountLimit>(&value)
                    {
                        policy.account_limits.insert(account.to_string(), limit);
                    }
                }
            }
        }
        drop(rows);

        let mut role_profiles = BTreeMap::new();
        let mut arows = self
            .db
            .query("SELECT action, profile FROM actions", params![])
            .await
            .map_err(storage_err)?;
        while let Some(row) = arows.next().await.map_err(storage_err)? {
            let action: String = row.get("action").map_err(storage_err)?;
            let profile: String = row.get("profile").map_err(storage_err)?;
            if PLACEMENT_ROLES.contains(&action.as_str()) && !profile.is_empty() {
                role_profiles.insert(action, profile);
            }
        }
        policy.role_profiles = role_profiles;
        Ok(policy)
    }

    /// The placement profile alert fixes launch in, or `""` when the owner
    /// picked none (T3 then uses its own default).
    pub async fn alert_fix_profile(&self) -> Result<String, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT profile FROM actions WHERE action = ?",
                params![ACTION_ALERT_FIX],
            )
            .await
            .map_err(storage_err)?;
        if let Some(row) = rows.next().await.map_err(storage_err)? {
            return row.get("profile").map_err(storage_err);
        }
        Ok(String::new())
    }

    async fn text_generation_profile(&self) -> Result<String, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT profile FROM actions WHERE action = ?",
                params![ACTION_TEXT_GENERATION],
            )
            .await
            .map_err(storage_err)?;
        if let Some(row) = rows.next().await.map_err(storage_err)? {
            return row.get("profile").map_err(storage_err);
        }
        Ok(String::new())
    }

    /// This host's latest stored report, if any: the `hosts` row with the
    /// largest (`seen_at`, id) and the `threads` rows that came with it.
    async fn stored_report(&self, machine: &str) -> Result<Option<StoredReport>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT id, seen_at, environment_id, models_json FROM hosts WHERE name = ?",
                params![machine.to_string()],
            )
            .await
            .map_err(storage_err)?;
        let mut latest: Option<((i64, Vec<u8>), StoredReport)> = None;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let id: SqlValue = row.get("id").map_err(storage_err)?;
            let seen_at: i64 = row.get("seen_at").map_err(storage_err)?;
            let order = (seen_at, id_bytes(&id));
            if latest.as_ref().is_some_and(|(kept, _)| *kept >= order) {
                continue;
            }
            latest = Some((
                order,
                StoredReport {
                    id,
                    seen_at,
                    environment_id: row.get("environment_id").map_err(storage_err)?,
                    models_json: row.get("models_json").map_err(storage_err)?,
                    threads: Vec::new(),
                },
            ));
        }
        drop(rows);
        let Some(((_, id), mut report)) = latest else {
            return Ok(None);
        };
        let mut rows = self
            .db
            .query(
                "SELECT thread_id, title, profile, selection_json, model, running FROM threads WHERE host = ? AND report = ?",
                params![machine.to_string(), hex_string(&id)],
            )
            .await
            .map_err(storage_err)?;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let running: i64 = row.get("running").map_err(storage_err)?;
            report.threads.push(StoredThread {
                thread_id: row.get("thread_id").map_err(storage_err)?,
                title: row.get("title").map_err(storage_err)?,
                profile: row.get("profile").map_err(storage_err)?,
                selection_json: row.get("selection_json").map_err(storage_err)?,
                model: row.get("model").map_err(storage_err)?,
                running: running != 0,
            });
        }
        Ok(Some(report))
    }

    /// Returns each host's latest report (by `seen_at`, ties broken by the larger
    /// Rocky id) when it was seen at or after `since`, sorted by host name. Two
    /// workers may each have stored a report for the same host.
    async fn hosts_since(&self, since: i64) -> Result<Vec<HostReport>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT id, name, seen_at, models_json FROM hosts",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut latest: BTreeMap<String, ((i64, Vec<u8>), String)> = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let name: String = row.get("name").map_err(storage_err)?;
            let seen_at: i64 = row.get("seen_at").map_err(storage_err)?;
            let id = id_bytes(&row.get::<SqlValue>("id").map_err(storage_err)?);
            let raw: String = row.get("models_json").map_err(storage_err)?;
            let order = (seen_at, id);
            match latest.get(&name) {
                Some((kept, _)) if *kept >= order => {}
                _ => {
                    latest.insert(name, (order, raw));
                }
            }
        }
        let mut out = Vec::new();
        for (name, ((seen_at, id), raw)) in latest {
            if seen_at < since {
                continue;
            }
            if let Ok(models) = serde_json::from_str::<Vec<PlacementSyncModel>>(&raw) {
                out.push(HostReport {
                    name,
                    seen_at,
                    report: hex_string(&id),
                    models,
                });
            }
        }
        Ok(out)
    }

    /// The reports that count now: each host's latest, when it is younger
    /// than [`PLACEMENT_FRESH_REPORT_SECS`], or younger than
    /// [`PLACEMENT_IDLE_FRESH_REPORT_SECS`] and without running threads.
    async fn fresh_hosts(&self, now_unix: i64) -> Result<Vec<HostReport>, PrismError> {
        let hosts = self
            .hosts_since(now_unix - PLACEMENT_IDLE_FRESH_REPORT_SECS)
            .await?;
        let fresh_since = now_unix - PLACEMENT_FRESH_REPORT_SECS;
        if hosts.iter().all(|h| h.seen_at >= fresh_since) {
            return Ok(hosts);
        }
        let mut running = BTreeSet::new();
        let mut rows = self
            .db
            .query(
                "SELECT host, report FROM threads WHERE running != 0",
                params![],
            )
            .await
            .map_err(storage_err)?;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let host: String = row.get("host").map_err(storage_err)?;
            let report: String = row.get("report").map_err(storage_err)?;
            running.insert((host, report));
        }
        Ok(hosts
            .into_iter()
            .filter(|h| {
                h.seen_at >= fresh_since || !running.contains(&(h.name.clone(), h.report.clone()))
            })
            .collect())
    }

    /// Counts running threads per account, taking each host's threads only from
    /// the report `hosts` resolved to.
    async fn running_threads_for_hosts(
        &self,
        hosts: &[HostReport],
    ) -> Result<BTreeMap<String, i32>, PrismError> {
        let reports: BTreeMap<&str, &str> = hosts
            .iter()
            .map(|h| (h.name.as_str(), h.report.as_str()))
            .collect();
        let mut out: BTreeMap<String, i32> = BTreeMap::new();
        if reports.is_empty() {
            return Ok(out);
        }
        let mut rows = self
            .db
            .query(
                "SELECT host, model, report FROM threads WHERE running != 0",
                params![],
            )
            .await
            .map_err(storage_err)?;
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let host: String = row.get("host").map_err(storage_err)?;
            let model: String = row.get("model").map_err(storage_err)?;
            let report: String = row.get("report").map_err(storage_err)?;
            if reports.get(host.as_str()) == Some(&report.as_str()) && !model.is_empty() {
                *out.entry(model).or_insert(0) += 1;
            }
        }
        Ok(out)
    }

    /// Adds this sync's session readings to the in-memory samples and returns
    /// every account's samples within `PLACEMENT_BURN_WINDOW_SECS`.
    fn record_samples(
        &self,
        sessions: &[(String, PlacementWindow)],
        running_by_account: &BTreeMap<String, i32>,
        now_unix: i64,
    ) -> BTreeMap<String, Vec<PlacementSample>> {
        let mut samples = self
            .samples
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let mut recorded: BTreeSet<&str> = BTreeSet::new();
        for (model, live) in sessions {
            if !recorded.insert(model) {
                continue;
            }
            let running = *running_by_account.get(model).unwrap_or(&0);
            let kept = samples.entry(model.clone()).or_default();
            if let Some(last) = kept.last()
                && (last.at >= now_unix
                    || now_unix - last.at < PLACEMENT_SAMPLE_EVERY_SECS
                        && (last.used - live.used_percent).abs() < 0.05
                        && last.running == running)
            {
                continue;
            }
            kept.push(PlacementSample {
                account: model.clone(),
                at: now_unix,
                used: live.used_percent,
                running,
            });
        }
        let since = now_unix - PLACEMENT_BURN_WINDOW_SECS;
        samples.retain(|_, kept| {
            kept.retain(|s| s.at >= since);
            !kept.is_empty()
        });
        samples.clone()
    }

    /// The readings and burn rates the workers ranked with last, for the apps.
    pub async fn usage_snapshot(&self) -> Result<Option<PlacementUsageSnapshot>, PrismError> {
        Ok(self
            .get_setting_by_generation(SETTING_PLACEMENT_USAGE)
            .await?
            .and_then(|raw| serde_json::from_str(&raw).ok()))
    }

    /// On the leader only ([`PrismClient::set_usage_writer_generation`]):
    /// merges this sync's measured readings (unrounded, so 99.5% never falsely
    /// exhausts an account) and the leader's burn rates into the apps'
    /// snapshot, fenced by the active Lease generation. Each window tracks
    /// its own observation time so an unrelated write never revives an
    /// expired minimum. Writes only when something materially changed
    /// (whole-percent rounding or an exhaustion-threshold crossing), and then
    /// at most every `USAGE_SNAPSHOT_EVERY_SECS` unless a window ran out or
    /// came back, or the gateway turned an account off or on, and only once
    /// that held for [`USAGE_STATE_SETTLE_SECS`] on the leader.
    async fn store_usage_snapshot(
        &self,
        host_models: &BTreeMap<String, PlacementHostModel>,
        host_anchors: &BTreeMap<String, (Option<String>, Option<String>)>,
        loads: &BTreeMap<String, PlacementLoad>,
        now_unix: i64,
    ) -> Result<(), PrismError> {
        let generation = self.usage_writer.load(std::sync::atomic::Ordering::SeqCst);
        if generation == 0 {
            return Ok(());
        }
        let old = self.usage_snapshot().await?.unwrap_or_default();
        if old.generation > generation {
            return Ok(());
        }
        let now_time = DateTime::from_timestamp(now_unix, 0).unwrap_or_else(Utc::now);
        let mut next = old.clone();
        next.generation = generation;
        for (k, h) in host_models {
            let key = k.replace('\0', "/");
            // Only the workers' own block: the apps see the host's in its report.
            let blocked = h.blocked.clone().filter(|b| b == GATEWAY_DISABLED);
            let (s_anchor, w_anchor) = host_anchors
                .get(k)
                .map(|(s, w)| (s.as_deref(), w.as_deref()))
                .unwrap_or((None, None));
            if h.session.is_some() || h.weekly.is_some() || blocked.is_some() {
                let before = old.models.get(&key);
                let merge_one =
                    |fresh: Option<&PlacementWindow>,
                     fresh_anchor: Option<&str>,
                     prev: Option<&PlacementWindow>,
                     prev_at: Option<i64>,
                     prev_anchor: Option<&str>,
                     length: i64|
                     -> (Option<PlacementWindow>, Option<i64>, Option<String>) {
                        let prev_obs = prev_at.unwrap_or(old.at);
                        let floor = prev.filter(|f| floor_counts(f, prev_obs, length, now_time));
                        let floor_anchor = prev_anchor
                            .filter(|_| floor.is_some())
                            .filter(|a| anchor_counts(a, prev_obs, length, now_time));
                        let mut cands = Vec::new();
                        if let Some(w) = fresh {
                            cands.push(w);
                        }
                        if let Some(f) = floor {
                            cands.push(f);
                        }
                        let mut anchors = Vec::new();
                        if let Some(a) = fresh_anchor {
                            anchors.push(a);
                        }
                        if let Some(a) = floor_anchor {
                            anchors.push(a);
                        }
                        let (winner, latest_reset) = merge_windows(&cands, &anchors, now_time);
                        let obs_at = match (&winner, fresh, floor) {
                            (None, _, _) => None,
                            (Some(w), Some(f), _) if w == f => Some(now_unix),
                            (Some(_), _, Some(_)) => Some(prev_obs),
                            (Some(_), _, None) => Some(now_unix),
                        };
                        (winner, obs_at, latest_reset)
                    };
                let (session, session_at, session_latest_reset) = merge_one(
                    h.session.as_ref(),
                    s_anchor,
                    before.and_then(|b| b.session.as_ref()),
                    before.and_then(|b| b.session_at),
                    before.and_then(|b| b.session_latest_reset.as_deref()),
                    SESSION_WINDOW_SECS,
                );
                let (weekly, weekly_at, weekly_latest_reset) = merge_one(
                    h.weekly.as_ref(),
                    w_anchor,
                    before.and_then(|b| b.weekly.as_ref()),
                    before.and_then(|b| b.weekly_at),
                    before.and_then(|b| b.weekly_latest_reset.as_deref()),
                    WEEKLY_WINDOW_SECS,
                );
                next.models.insert(
                    key,
                    PlacementUsageReading {
                        session,
                        session_at,
                        session_latest_reset,
                        weekly,
                        weekly_at,
                        weekly_latest_reset,
                        blocked,
                    },
                );
            } else if let Some(old_entry) = next.models.get_mut(&key) {
                old_entry.blocked = None;
            }
        }
        next.burn = loads
            .iter()
            .filter_map(|(acct, load)| {
                let burn = load.burn_per_thread_per_hour?;
                Some((acct.clone(), (burn * 10.0).round() / 10.0))
            })
            .collect();
        // A state change counts only once it held here for a while: one that
        // flips back and forth never skips the rate limit.
        let ran_out_or_back = {
            let mut states = self.usage_states.lock().expect("usage_states");
            states.retain(|k, _| next.models.contains_key(k));
            next.models.iter().fold(false, |settled, (k, r)| {
                let state = usage_state(Some(r));
                let since = match states.get(k) {
                    Some((held, since)) if *held == state => *since,
                    _ => {
                        states.insert(k.clone(), (state, now_unix));
                        now_unix
                    }
                };
                settled
                    || (state != usage_state(old.models.get(k))
                        && now_unix - since >= USAGE_STATE_SETTLE_SECS)
            })
        };
        if snapshots_equivalent(&old, &next) {
            return Ok(());
        }
        if !ran_out_or_back && now_unix - old.at < USAGE_SNAPSHOT_EVERY_SECS {
            return Ok(());
        }
        next.at = now_unix;
        let raw = serde_json::to_string(&next).map_err(storage_err)?;
        self.set_setting_if_generation(SETTING_PLACEMENT_USAGE, &raw, generation, now_unix)
            .await
    }
}

#[derive(Clone)]
struct HostReport {
    name: String,
    seen_at: i64,
    /// The Rocky id (hex) of the `hosts` row this report was read from.
    report: String,
    models: Vec<PlacementSyncModel>,
}

/// How often an unchanged host report with running threads refreshes its
/// `seen_at`. Such reports count as fresh for PLACEMENT_FRESH_REPORT_SECS
/// (15 minutes).
const HOST_SEEN_REFRESH_SECS: i64 = 10 * 60;
/// How often an unchanged report without running threads refreshes it,
/// well inside PLACEMENT_IDLE_FRESH_REPORT_SECS.
const HOST_IDLE_REFRESH_SECS: i64 = 6 * 60 * 60;
/// Move acknowledgements stored per write transaction: two statements each,
/// well inside Rocky's 256 statements and its 5-second write timeout.
const MOVE_ACKS_PER_WRITE: usize = 64;

/// One `threads` row as a placement sync stores it.
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord)]
struct StoredThread {
    thread_id: String,
    title: String,
    profile: String,
    selection_json: String,
    model: String,
    running: bool,
}

/// A host's stored report: its latest `hosts` row and that report's threads.
struct StoredReport {
    id: SqlValue,
    seen_at: i64,
    environment_id: String,
    models_json: String,
    threads: Vec<StoredThread>,
}

/// What a model ranks with. Each window is its account's from ClickHouse
/// when `usage` read it within [`USAGE_FRESH_SECS`], else the worst of this
/// host's reading and the hosts' recent ones (for pooled models like
/// `agy-pro/*`). An older ClickHouse reading still counts as a floor until
/// its window resets: usage only grows until then, and a host may report
/// nothing or 0% for an account the gateway stopped reading. A model whose
/// account the gateway turned off is blocked ([`GATEWAY_DISABLED`]).
fn usage_readings_with_anchors(
    m: &PlacementSyncModel,
    usage: &UsageByAccount,
    shared: Option<&PlacementUsageReading>,
    now: DateTime<Utc>,
) -> (PlacementHostModel, (Option<String>, Option<String>)) {
    let account = usage.get(account_of(&m.model));
    let fresh = account.is_some_and(|u| now.timestamp() - u.observed_at <= USAGE_FRESH_SECS);
    let window = |ch: Option<&PlacementWindow>,
                  host: Option<&PlacementWindow>,
                  other: Option<&PlacementWindow>,
                  other_anchor: Option<&str>,
                  length: i64| {
        if fresh && let Some(ch) = ch {
            return (Some(ch.clone()), None);
        }
        let mut cands = Vec::new();
        if let Some(w) = host {
            cands.push(w);
        }
        if let Some(w) = other {
            cands.push(w);
        }
        if let Some(w) =
            ch.filter(|w| account.is_some_and(|u| floor_counts(w, u.observed_at, length, now)))
        {
            cands.push(w);
        }
        let anchors: Vec<&str> = other_anchor.into_iter().collect();
        merge_windows(&cands, &anchors, now)
    };
    let blocked = m
        .blocked
        .clone()
        .filter(|b| !b.is_empty())
        .or_else(|| {
            account
                .is_some_and(|u| u.disabled)
                .then(|| GATEWAY_DISABLED.to_string())
        })
        .or_else(|| m.blocked.clone());
    let (session, session_anchor) = window(
        account.and_then(|u| u.session.as_ref()),
        m.session.as_ref(),
        shared.and_then(|s| s.session.as_ref()),
        shared.and_then(|s| s.session_latest_reset.as_deref()),
        SESSION_WINDOW_SECS,
    );
    let (weekly, weekly_anchor) = window(
        account.and_then(|u| u.weekly_for(&m.model)),
        m.weekly.as_ref(),
        shared.and_then(|s| s.weekly.as_ref()),
        shared.and_then(|s| s.weekly_latest_reset.as_deref()),
        WEEKLY_WINDOW_SECS,
    );
    (
        PlacementHostModel {
            blocked,
            session,
            weekly,
        },
        (session_anchor, weekly_anchor),
    )
}

/// Whether two windows are equivalent for snapshot write suppression: same
/// reset, same display-rounded percent, and on the same side of the
/// exhaustion threshold ([`crate::rank::is_spent`]), so a reading that
/// crosses it is never suppressed.
fn windows_equivalent(a: Option<&PlacementWindow>, b: Option<&PlacementWindow>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(a), Some(b)) => {
            a.resets_at == b.resets_at
                && a.used_percent.round() == b.used_percent.round()
                && crate::rank::is_spent(a) == crate::rank::is_spent(b)
        }
        _ => false,
    }
}

fn snapshots_equivalent(old: &PlacementUsageSnapshot, next: &PlacementUsageSnapshot) -> bool {
    if old.burn != next.burn || old.models.len() != next.models.len() {
        return false;
    }
    old.models.iter().all(|(k, a)| {
        next.models.get(k).is_some_and(|b| {
            windows_equivalent(a.session.as_ref(), b.session.as_ref())
                && windows_equivalent(a.weekly.as_ref(), b.weekly.as_ref())
                && a.session_latest_reset == b.session_latest_reset
                && a.weekly_latest_reset == b.weekly_latest_reset
                && a.blocked == b.blocked
        })
    })
}

/// [`PrismClient::host_usage`]: per model key, each machine's last reading
/// and when it came.
type HostUsage = BTreeMap<String, BTreeMap<String, (i64, PlacementUsageReading)>>;

/// A snapshot model's state as the apps act on it: each window ran out
/// (session, weekly), and whether it is blocked.
type UsageState = ([bool; 2], bool);

fn usage_state(r: Option<&PlacementUsageReading>) -> UsageState {
    let full = r
        .map(|r| [&r.session, &r.weekly].map(|w| w.as_ref().is_some_and(crate::rank::is_spent)))
        .unwrap_or_default();
    (full, r.is_some_and(|r| r.blocked.is_some()))
}

/// Merges candidate readings of a window by anchoring to the latest known
/// future reset across `candidates` and `anchors`. Only readings whose future
/// reset is within [`RESET_JITTER_SECS`] of that latest reset participate;
/// among them, the highest `live_used` wins (tie-breaking by later `resets_at`,
/// then higher raw `used_percent`). Returns the winning window and, if the
/// latest reset was strictly later than the winner's own `resets_at`, that
/// latest reset string so readers apply the same anchor.
fn merge_windows(
    candidates: &[&PlacementWindow],
    anchors: &[&str],
    now: DateTime<Utc>,
) -> (Option<PlacementWindow>, Option<String>) {
    let mut max_reset: Option<(DateTime<Utc>, &str)> = None;
    for s in candidates
        .iter()
        .map(|w| w.resets_at.as_str())
        .chain(anchors.iter().copied())
    {
        if let Some(t) = parse_placement_time(s).filter(|t| *t > now)
            && max_reset.is_none_or(|(best, _)| t > best)
        {
            max_reset = Some((t, s));
        }
    }
    let used = |w: &PlacementWindow| live_used(Some(w), now).map_or(0.0, |w| w.used_percent);
    let cmp_in_window = |a: &&PlacementWindow, b: &&PlacementWindow| {
        used(a)
            .total_cmp(&used(b))
            .then_with(|| a.resets_at.cmp(&b.resets_at))
            .then(a.used_percent.total_cmp(&b.used_percent))
    };
    let winner = if let Some((max_r, _)) = max_reset {
        candidates
            .iter()
            .copied()
            .filter(|w| {
                parse_placement_time(&w.resets_at)
                    .is_some_and(|r| r > now && (max_r - r).num_seconds() <= RESET_JITTER_SECS)
            })
            .max_by(cmp_in_window)
    } else {
        candidates.iter().copied().max_by(cmp_in_window)
    };
    let latest_reset = max_reset.and_then(|(_, max_s)| {
        winner
            .filter(|w| w.resets_at != max_s)
            .map(|_| max_s.to_string())
    });
    (winner.cloned(), latest_reset)
}

/// Whether a window read at `read_at` (a snapshot's write, a ClickHouse
/// reading) still counts as a floor at `now`: its reset is known and ahead,
/// and neither the reading nor its reset is further from `read_at` than
/// twice the window's `length`, which no real reading of it is.
fn floor_counts(w: &PlacementWindow, read_at: i64, length: i64, now: DateTime<Utc>) -> bool {
    parse_placement_time(&w.resets_at).is_some_and(|reset| {
        reset > now
            && reset.timestamp() - read_at <= 2 * length
            && now.timestamp() - read_at <= 2 * length
    })
}

fn anchor_counts(resets_at: &str, read_at: i64, length: i64, now: DateTime<Utc>) -> bool {
    parse_placement_time(resets_at).is_some_and(|reset| {
        reset > now
            && reset.timestamp() - read_at <= 2 * length
            && now.timestamp() - read_at <= 2 * length
    })
}

/// A model's reading in the leader's snapshot written at `snapshot_at`, as it
/// counts at `now`: each window expires by its own observation time
/// (`session_at` / `weekly_at`, falling back to `snapshot_at` for legacy
/// snapshots). A window without a reset never ends by itself, so it counts
/// only on a server that doesn't write the snapshot (`writer` false), and
/// only while at most twice the window old.
fn snapshot_reading(
    r: &PlacementUsageReading,
    snapshot_at: i64,
    writer: bool,
    now: DateTime<Utc>,
) -> PlacementUsageReading {
    let window =
        |w: &Option<PlacementWindow>, obs_at: Option<i64>, anchor: &Option<String>, length: i64| {
            let read_at = obs_at.unwrap_or(snapshot_at);
            let kept = w.clone().filter(|w| {
                if parse_placement_time(&w.resets_at).is_some() {
                    floor_counts(w, read_at, length, now)
                } else {
                    !writer && (0..=2 * length).contains(&(now.timestamp() - read_at))
                }
            });
            let kept_anchor = anchor
                .clone()
                .filter(|_| kept.is_some())
                .filter(|a| anchor_counts(a, read_at, length, now));
            (kept, kept_anchor)
        };
    let (session, session_latest_reset) = window(
        &r.session,
        r.session_at,
        &r.session_latest_reset,
        SESSION_WINDOW_SECS,
    );
    let (weekly, weekly_latest_reset) = window(
        &r.weekly,
        r.weekly_at,
        &r.weekly_latest_reset,
        WEEKLY_WINDOW_SECS,
    );
    PlacementUsageReading {
        session,
        session_at: None,
        session_latest_reset,
        weekly,
        weekly_at: None,
        weekly_latest_reset,
        blocked: None,
    }
}

/// This server's readings of a model and the leader's snapshot of it,
/// merged per window ([`merge_windows`]): the same on every server with the
/// same inputs, whichever it holds locally.
fn merged_usage(
    local: Option<&PlacementUsageReading>,
    snapshot: Option<PlacementUsageReading>,
    now: DateTime<Utc>,
) -> Option<PlacementUsageReading> {
    let Some(snapshot) = snapshot else {
        return local.cloned();
    };
    let Some(local) = local else {
        return Some(snapshot);
    };
    let merge_pair = |a: Option<&PlacementWindow>,
                      a_anchor: Option<&str>,
                      b: Option<&PlacementWindow>,
                      b_anchor: Option<&str>| {
        let mut cands = Vec::new();
        if let Some(w) = a {
            cands.push(w);
        }
        if let Some(w) = b {
            cands.push(w);
        }
        let mut anchors = Vec::new();
        if let Some(s) = a_anchor {
            anchors.push(s);
        }
        if let Some(s) = b_anchor {
            anchors.push(s);
        }
        merge_windows(&cands, &anchors, now)
    };
    let (session, session_latest_reset) = merge_pair(
        local.session.as_ref(),
        local.session_latest_reset.as_deref(),
        snapshot.session.as_ref(),
        snapshot.session_latest_reset.as_deref(),
    );
    let (weekly, weekly_latest_reset) = merge_pair(
        local.weekly.as_ref(),
        local.weekly_latest_reset.as_deref(),
        snapshot.weekly.as_ref(),
        snapshot.weekly_latest_reset.as_deref(),
    );
    Some(PlacementUsageReading {
        session,
        session_at: None,
        session_latest_reset,
        weekly,
        weekly_at: None,
        weekly_latest_reset,
        blocked: None,
    })
}

fn same_threads(a: &[StoredThread], b: &[StoredThread]) -> bool {
    let mut a = a.to_vec();
    let mut b = b.to_vec();
    a.sort();
    b.sort();
    a == b
}

/// A new owner device waiting for the existing one to approve it
/// ([`PrismClient::link_owner`]).
pub struct OwnerLink {
    pending: rocky_sdk::PendingLink,
}

impl OwnerLink {
    /// The new device's node key, hex.
    pub fn device(&self) -> String {
        self.pending.device().to_string()
    }

    /// The code the existing device must see in its link requests.
    pub fn code(&self) -> String {
        self.pending.code().to_string()
    }

    /// Opens the new device once the existing one approved it; waits up to
    /// `wait` for that, asking again every second.
    pub async fn confirm(&self, wait: std::time::Duration) -> Result<PrismClient, PrismError> {
        let deadline = std::time::Instant::now() + wait;
        loop {
            match self.pending.confirm().await {
                Ok(db) => {
                    db.set_sync(SyncMode::Live).await.map_err(storage_err)?;
                    return Ok(PrismClient::from_database(db));
                }
                Err(err)
                    if matches!(
                        err.kind(),
                        rocky_sdk::ErrorKind::Link(rocky_sdk::LinkError::NotApproved)
                    ) && std::time::Instant::now() < deadline =>
                {
                    tokio::time::sleep(std::time::Duration::from_secs(1)).await;
                }
                Err(err) => return Err(storage_err(err)),
            }
        }
    }
}

/// A link request as [`PrismClient::link_requests`] lists it.
#[derive(Clone, Debug, PartialEq, serde::Serialize)]
pub struct LinkRequestView {
    /// The new device's node key, hex.
    pub device: String,
    pub code: String,
    /// Unix seconds.
    pub received: i64,
    pub approved: bool,
}

/// How Rocky refuses a peer contact for a device that was unlinked
/// (`Settings::add_peer`, `Node::add_peer`); it has no error kind of its own.
const REVOKED_CONTACT: &str = "the contact names a revoked device";

/// Whether Rocky refused the call because this device lacks the right, as
/// `people` and `unlink` do on a device that is not an admin or the issuer.
fn denied(err: &rocky_sdk::Error) -> bool {
    matches!(err.kind(), rocky_sdk::ErrorKind::Denied { .. })
}

/// This device's standing in Rocky ([`PrismClient::admin_status`]).
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct AdminStatus {
    /// Its person key, hex.
    pub person: String,
    /// Its node key, hex.
    pub node: String,
    pub admin: bool,
    pub owner: bool,
}

/// What [`PrismClient::make_admins`] did for one person.
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Promotion {
    pub person: String,
    #[serde(flatten)]
    pub outcome: PromotionOutcome,
}

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase", tag = "outcome", content = "error")]
pub enum PromotionOutcome {
    Promoted,
    /// An admin or the owner already.
    AlreadyAdmin,
    /// No member is this person.
    UnknownPerson,
    /// Rocky refused (a wrong root key, the admin limit, a revoked person).
    Refused(String),
    /// [`PrismClient::revoke_admins`]: no longer an admin.
    Demoted,
    /// [`PrismClient::revoke_admins`]: not an admin, nothing to end.
    NotAdmin,
}

/// A replica's releasable history against Rocky's retention limits.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, serde::Serialize)]
pub struct RetentionPressure {
    pub bytes: u64,
    pub hard_bytes: u64,
    pub operations: u64,
    pub handles: u64,
}

impl RetentionPressure {
    /// Whether either measure is at `percent` of its limit or above.
    pub fn above(&self, percent: u64) -> bool {
        let over = |used: u64, limit: u64| {
            limit > 0 && used.saturating_mul(100) >= limit.saturating_mul(percent)
        };
        over(self.bytes, self.hard_bytes) || over(self.operations, self.handles)
    }
}

/// The database's root key from its 24-word phrase, as `prism-root.key`
/// holds it (surrounding whitespace and a trailing newline are fine).
/// The error never repeats the text.
pub fn parse_root_key(text: &str) -> Result<rocky_sdk::RootKey, PrismError> {
    let phrase = text.split_whitespace().collect::<Vec<_>>().join(" ");
    rocky_sdk::RootKey::from_phrase(&phrase).map_err(|_| {
        PrismError::InvalidInput(
            "the root key is not a 24-word root key phrase (prism-root.key)".into(),
        )
    })
}

/// What [`PrismClient::members`] found.
#[derive(Clone, Debug, PartialEq)]
pub enum Members {
    Listed(Vec<RockyMember>),
    /// Rocky lists members only to an admin.
    NotAdmin,
}

/// One member (a Rocky person) and their devices. Every Prism device joins
/// as its own person, so each normally has one device.
#[derive(Clone, Debug, PartialEq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RockyMember {
    pub person: String,
    pub label: Option<String>,
    pub admin: bool,
    pub owner: bool,
    /// Unix seconds.
    pub joined: i64,
    pub devices: Vec<RockyMemberDevice>,
}

#[derive(Clone, Debug, PartialEq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RockyMemberDevice {
    /// The node key, hex, as `unlink_node` takes it.
    pub node: String,
    pub label: Option<String>,
    /// Unix seconds.
    pub linked: i64,
    /// When this device last heard from it, unix seconds.
    pub last_seen: Option<i64>,
    pub this_device: bool,
}

/// One peer's part of a sync pass ([`PrismClient::sync_pass`]).
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PeerSync {
    /// The peer's node key, hex.
    pub node: String,
    /// Whether a reconciliation with the peer completed in this pass without
    /// any failed reconcile attempt. A peer the pass skipped (another one
    /// already covered what it would bring, or it is backing off) did not.
    pub reconciled: bool,
    /// Whether Rocky marked a retry pending for this peer (an error or owed
    /// work remaining after the pass).
    pub retry_pending: bool,
    /// Encrypted frames received from the peer (not rows).
    pub pulled: u64,
    /// Encrypted frames sent to the peer (not rows).
    pub pushed: u64,
    /// The peer's scopes it refused in this pass: a member without the
    /// rights for a scope (a non-admin and the admins' registry) never holds
    /// it.
    pub refused_scopes: usize,
    /// The peer's other scopes that didn't sync in this pass: waiting,
    /// still importing, failed or interrupted.
    pub unsynced_scopes: usize,
}

impl PeerSync {
    /// A completed exchange that moved nothing either way and synced every
    /// scope: this device and the peer each lacked nothing the other held.
    pub fn in_step(&self) -> bool {
        self.reconciled
            && !self.retry_pending
            && self.pulled == 0
            && self.pushed == 0
            && self.refused_scopes == 0
            && self.unsynced_scopes == 0
    }
}

/// [`PeerSync`] per peer of a Rocky sync report. Rocky keeps the per-peer
/// part of `SyncReport` crate-private but serializes it, so it is read back
/// from that form (unknown fields ignored).
fn peer_syncs(report: &rocky_sdk::SyncReport) -> Result<Vec<PeerSync>, PrismError> {
    #[derive(serde::Deserialize)]
    struct Report {
        #[serde(default)]
        peers: Vec<Peer>,
    }
    #[derive(serde::Deserialize)]
    struct Peer {
        node: rocky_sdk::DeviceId,
        #[serde(default)]
        attempts: Vec<Attempt>,
        #[serde(default)]
        transfers: Vec<Transfer>,
        #[serde(default)]
        refused: Vec<serde::de::IgnoredAny>,
        #[serde(default)]
        waiting: Vec<serde::de::IgnoredAny>,
        #[serde(default)]
        scopes: Vec<Scope>,
        #[serde(default)]
        retry_pending: bool,
    }
    #[derive(serde::Deserialize)]
    struct Attempt {
        operation: String,
        outcome: Option<String>,
    }
    #[derive(serde::Deserialize)]
    struct Transfer {
        pulled: u64,
        pushed: u64,
    }
    #[derive(serde::Deserialize)]
    struct Scope {
        outcome: String,
    }
    let value = serde_json::to_value(report).map_err(storage_err)?;
    let report: Report = serde_json::from_value(value)
        .map_err(|err| PrismError::Storage(format!("reading Rocky's sync report: {err}")))?;
    Ok(report
        .peers
        .into_iter()
        .map(|peer| PeerSync {
            node: peer.node.to_string(),
            reconciled: peer
                .attempts
                .iter()
                .any(|a| a.operation == "reconcile" && a.outcome.as_deref() == Some("completed"))
                && peer.attempts.iter().all(|a| {
                    a.operation != "reconcile" || a.outcome.as_deref() == Some("completed")
                }),
            retry_pending: peer.retry_pending,
            pulled: peer.transfers.iter().map(|t| t.pulled).sum(),
            pushed: peer.transfers.iter().map(|t| t.pushed).sum(),
            refused_scopes: peer.refused.len().max(
                peer.scopes
                    .iter()
                    .filter(|s| s.outcome == "refused")
                    .count(),
            ),
            unsynced_scopes: peer.waiting.len()
                + peer
                    .scopes
                    .iter()
                    .filter(|s| s.outcome != "synced" && s.outcome != "refused")
                    .count(),
        })
        .collect())
}

/// What [`PrismClient::unlink_node`] did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Unlink {
    Unlinked,
    /// No member has a device with that key.
    UnknownDevice,
    /// This device does not hold the issuing authority.
    NotIssuer,
}

pub(crate) fn storage_err<E: std::fmt::Display + 'static>(err: E) -> PrismError {
    let any: &dyn std::any::Any = &err;
    if let Some(error) = any.downcast_ref::<rocky_sdk::Error>() {
        // One classification by Rocky's kind, `From<rocky_sdk::Error>`.
        return PrismError::from(error.clone());
    }
    PrismError::Storage(err.to_string())
}

/// How long `retry_unavailable` keeps trying: Rocky refuses new rows while it
/// imports synced rows, which on a busy worker lasts a few seconds at a time.
const RETRY_UNAVAILABLE_FOR: std::time::Duration = std::time::Duration::from_secs(8);

/// Runs `write` again while it fails with `PrismError::Unavailable`, backing
/// off from 100 ms to 2 s, for up to `RETRY_UNAVAILABLE_FOR`. Each attempt must
/// be a whole transaction.
pub async fn retry_unavailable<T, F, Fut>(mut write: F) -> Result<T, PrismError>
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = Result<T, PrismError>>,
{
    let started = std::time::Instant::now();
    let mut delay = std::time::Duration::from_millis(100);
    loop {
        match write().await {
            Err(PrismError::Unavailable(_))
                if started.elapsed() + delay < RETRY_UNAVAILABLE_FOR =>
            {
                tokio::time::sleep(delay).await;
                delay = (delay * 2).min(std::time::Duration::from_secs(2));
            }
            other => return other,
        }
    }
}

fn f64_to_sql(v: f64) -> Result<SqlValue, PrismError> {
    SqlValue::real(v).ok_or_else(|| PrismError::InvalidInput("non-finite float".into()))
}

fn opt_f64_to_sql(v: Option<f64>) -> Result<SqlValue, PrismError> {
    match v {
        Some(f) => f64_to_sql(f),
        None => Ok(SqlValue::Null),
    }
}

/// Returns the bytes of a Rocky row id, for deterministic tie-breaks.
pub(crate) fn id_bytes(v: &SqlValue) -> Vec<u8> {
    match v {
        SqlValue::Blob(b) => b.clone(),
        SqlValue::Text(t) => t.as_bytes().to_vec(),
        _ => Vec::new(),
    }
}

/// Formats row id bytes as lowercase hex, as `RowIdentity` displays itself.
pub(crate) fn hex_string(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn sql_to_opt_f64(v: &SqlValue) -> Option<f64> {
    match v {
        SqlValue::Real(r) => Some(r.get()),
        SqlValue::Integer(i) => Some(*i as f64),
        _ => None,
    }
}

/// A disabled entry with no reasoning and no session share: what the view
/// adds for a model a profile doesn't name.
fn is_padding(entry: &PlacementEntryRow) -> bool {
    !entry.enabled
        && !is_profile_entry(&entry.instance_id)
        && entry.reasoning.is_empty()
        && entry.session_share_of_weekly.is_none()
}

pub fn is_valid_profile_id(id: &str) -> bool {
    let bytes = id.as_bytes();
    if bytes.is_empty() || bytes.len() > 40 {
        return false;
    }
    let first = bytes[0];
    if !(first.is_ascii_lowercase() || first.is_ascii_digit()) {
        return false;
    }
    bytes
        .iter()
        .all(|&b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::types::{AccountUsage, PlacementMoveAck, PlacementWindow};

    // 2026-11-21T18:00:00Z
    const NOW: i64 = 1_795_284_000;
    const DAVID: &str = "claude-david/claude-opus-5-5";

    fn sel(model: &str) -> PlacementSelection {
        PlacementSelection {
            instance_id: "claudeAgent".into(),
            model: model.into(),
            options: Vec::new(),
        }
    }

    fn request(used: f64, now: i64, threads: Vec<PlacementSyncThread>) -> PlacementSyncRequest {
        let resets_at = DateTime::from_timestamp(now + 2 * 3600, 0)
            .map(|t| t.to_rfc3339_opts(SecondsFormat::Secs, true))
            .unwrap_or_default();
        PlacementSyncRequest {
            v: 1,
            environment_id: "env".into(),
            models: vec![PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: DAVID.into(),
                label: String::new(),
                driver: String::new(),
                hidden: false,
                provider: String::new(),
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: used,
                    resets_at,
                }),
                weekly: None,
            }],
            threads,
            moves: Vec::new(),
        }
    }

    fn thread(id: &str, profile: &str, model: &str) -> PlacementSyncThread {
        PlacementSyncThread {
            thread_id: id.into(),
            title: String::new(),
            profile: profile.into(),
            selection: sel(model),
            running: true,
            ..PlacementSyncThread::default()
        }
    }

    async fn host_rows(client: &PrismClient) -> Vec<(String, i64)> {
        let mut rows = client
            .db
            .query("SELECT id, seen_at FROM hosts", params![])
            .await
            .expect("hosts");
        let mut out = Vec::new();
        while let Some(row) = rows.next().await.expect("row") {
            let id: SqlValue = row.get("id").expect("id");
            out.push((
                hex_string(&id_bytes(&id)),
                row.get("seen_at").expect("seen_at"),
            ));
        }
        out
    }

    #[tokio::test]
    async fn an_unchanged_report_rewrites_nothing() {
        let (_dir, client) = open().await;
        let req = request(50.0, NOW, vec![thread("thr-1", "default", DAVID)]);
        client
            .sync_placement("host-a".into(), req.clone(), NOW)
            .await
            .expect("first sync");
        let first = host_rows(&client).await;
        assert_eq!(first.len(), 1);

        // Within HOST_SEEN_REFRESH_SECS (10 minutes): nothing is written.
        client
            .sync_placement("host-a".into(), req.clone(), NOW + 300)
            .await
            .expect("same report");
        assert_eq!(host_rows(&client).await, first);

        // After HOST_SEEN_REFRESH_SECS: seen_at moves, the row stays.
        let refresh_at = NOW + HOST_SEEN_REFRESH_SECS;
        client
            .sync_placement("host-a".into(), req.clone(), refresh_at)
            .await
            .expect("refresh");
        assert_eq!(
            host_rows(&client).await,
            vec![(first[0].0.clone(), refresh_at)]
        );
        // The threads still belong to the report, so they count as running.
        let fresh = client.hosts_since(NOW).await.expect("hosts");
        let running = client
            .running_threads_for_hosts(&fresh)
            .await
            .expect("running");
        assert_eq!(running.get(DAVID), Some(&1));

        // Catalog and usage changes update the report without rewriting its threads.
        let mut catalog = req.clone();
        catalog.models[0].label = "New model label".into();
        client
            .sync_placement("host-a".into(), catalog, refresh_at + 5)
            .await
            .expect("catalog change");
        assert_eq!(
            host_rows(&client).await,
            vec![(first[0].0.clone(), refresh_at + 5)]
        );
        let fresh = client.hosts_since(NOW).await.expect("new catalog");
        assert_eq!(fresh[0].models[0].label, "New model label");
        assert_eq!(
            client
                .running_threads_for_hosts(&fresh)
                .await
                .unwrap()
                .get(DAVID),
            Some(&1)
        );

        // A changed thread updates `threads` without rewriting `hosts` or `models_json`.
        let mut changed = req.clone();
        changed.threads[0].running = false;
        client
            .sync_placement("host-a".into(), changed.clone(), NOW + 70)
            .await
            .expect("changed");
        let after = host_rows(&client).await;
        assert_eq!(after.len(), 1);
        assert_eq!(after[0].0, first[0].0);
        // `changed` reverts the catalog label, which refreshes seen_at in place.
        assert_eq!(after[0].1, NOW + 70);

        // Nothing runs now: an unchanged idle report writes nothing for
        // hours (an idle mesh's history stays put), and it still counts,
        // with its catalog and no load.
        for at in [NOW + 130, NOW + 70 + 3600, NOW + 70 + 5 * 3600] {
            client
                .sync_placement("host-a".into(), changed.clone(), at)
                .await
                .expect("idle");
            assert_eq!(host_rows(&client).await, after, "at +{}", at - NOW);
            let fresh = client.fresh_hosts(at).await.expect("fresh");
            assert_eq!(fresh.len(), 1, "at +{}", at - NOW);
            assert!(
                client
                    .running_threads_for_hosts(&fresh)
                    .await
                    .expect("running")
                    .is_empty()
            );
        }
        let at = NOW + 70 + HOST_IDLE_REFRESH_SECS;
        client
            .sync_placement("host-a".into(), changed, at)
            .await
            .expect("idle refresh");
        assert_eq!(host_rows(&client).await, vec![(after[0].0.clone(), at)]);
        assert!(
            client
                .fresh_hosts(at + PLACEMENT_IDLE_FRESH_REPORT_SECS + 1)
                .await
                .expect("fresh")
                .is_empty(),
            "an idle host gone for half a day no longer counts"
        );

        // Threads that start running after an hour idle refresh seen_at with
        // them, so they count at once.
        let running_at = at + 3600;
        client
            .sync_placement("host-a".into(), req, running_at)
            .await
            .expect("running again");
        assert_eq!(
            host_rows(&client).await,
            vec![(after[0].0.clone(), running_at)]
        );
        let fresh = client.fresh_hosts(running_at).await.expect("fresh");
        assert_eq!(fresh.len(), 1);
        assert_eq!(
            client
                .running_threads_for_hosts(&fresh)
                .await
                .expect("running")
                .get(DAVID),
            Some(&1)
        );
        // A report with running threads stops counting
        // PLACEMENT_FRESH_REPORT_SECS after its last refresh, wherever it is
        // read.
        assert!(
            client
                .fresh_hosts(running_at + PLACEMENT_FRESH_REPORT_SECS + 1)
                .await
                .expect("fresh")
                .is_empty(),
            "its running threads are evicted"
        );
    }

    /// A replica that leads: it writes the apps' usage snapshot.
    async fn open() -> (tempfile::TempDir, PrismClient) {
        let (dir, client) = open_reader().await;
        client.set_usage_writer(true);
        (dir, client)
    }

    /// A replica that doesn't lead (another worker, a host): it only reads
    /// the usage snapshot.
    async fn open_reader() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open_or_create");
        (dir, client)
    }

    /// Writes what a second worker stores for a report of `host` it received.
    async fn insert_report(client: &PrismClient, host: &str, seen_at: i64, threads: &[&str]) {
        let models_json =
            serde_json::to_string(&request(50.0, seen_at, Vec::new()).models).expect("json");
        let sel_json = serde_json::to_string(&sel(DAVID)).expect("json");
        let host = host.to_owned();
        let threads: Vec<String> = threads.iter().map(|t| (*t).to_owned()).collect();
        client
            .db
            .write(async move |tx| {
                let hid = tx.next_id("hosts").await?;
                let report = hid.to_string();
                tx.execute(
                    "INSERT INTO hosts (id, name, seen_at, environment_id, models_json) VALUES (?, ?, ?, '', ?)",
                    params![hid, host.clone(), seen_at, models_json],
                )
                .await?;
                for t in threads {
                    let tid = tx.next_id("threads").await?;
                    tx.execute(
                        "INSERT INTO threads (id, host, thread_id, title, profile, selection_json, model, running, updated_at, report) VALUES (?, ?, ?, '', 'coding', ?, ?, 1, ?, ?)",
                        params![tid, host.clone(), t, sel_json.clone(), DAVID, seen_at, report.clone()],
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .expect("commit");
    }

    /// Adds a burn-rate sample for claude-david with one thread running.
    fn insert_sample(client: &PrismClient, at: i64, used: f64) {
        let mut samples = client.samples.lock().expect("samples");
        let kept = samples.entry(DAVID.into()).or_default();
        kept.push(PlacementSample {
            account: DAVID.into(),
            at,
            used,
            running: 1,
        });
        kept.sort_by_key(|s| s.at);
    }

    async fn insert_move(client: &PrismClient, id: &str, thread_id: &str, created_at: i64) {
        let from = serde_json::to_string(&sel(DAVID)).expect("json");
        let to = serde_json::to_string(&sel("claude-1/claude-opus-5-5")).expect("json");
        let id = id.to_owned();
        let thread_id = thread_id.to_owned();
        client
            .db
            .write(async move |tx| {
                let iid = tx.next_id("instructions").await?;
                tx.execute(
                    "INSERT INTO instructions (id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, state, created_at, done_at) VALUES (?, ?, 'host-a', ?, 'move', ?, ?, 'full', 'asked', ?, NULL)",
                    params![iid, id, thread_id, from, to, created_at],
                )
                .await
            })
            .await
            .expect("commit");
    }

    /// Saves the profile `id` with `models` (Claude accounts), all enabled.
    async fn put_profile(client: &PrismClient, id: &str, models: &[&str]) {
        let entries = models
            .iter()
            .map(|model| PutPlacementEntryInput {
                instance_id: "claudeAgent".into(),
                model: (*model).into(),
                reasoning: String::new(),
                enabled: true,
                session_share_of_weekly: None,
            })
            .collect();
        client
            .put_placement_profile(
                id.into(),
                PutPlacementProfileRequest {
                    label: id.into(),
                    entries,
                },
                NOW,
            )
            .await
            .expect("put profile");
    }

    /// Returns claude-david's (running threads, predicted session %) as host-b sees it.
    async fn david_load(duplicates: bool) -> (i32, Option<f64>) {
        let (_dir, client) = open().await;
        put_profile(&client, "coding", &[DAVID]).await;
        let threads = || vec![thread("thr-1", "coding", DAVID)];
        client
            .sync_placement(
                "host-a".into(),
                request(40.0, NOW - 1200, threads()),
                NOW - 1200,
            )
            .await
            .expect("sync t0");
        client
            .sync_placement(
                "host-a".into(),
                request(50.0, NOW - 60, threads()),
                NOW - 60,
            )
            .await
            .expect("sync t1");
        if duplicates {
            // A second worker got host-a's previous report a second before and
            // stored it with its own Rocky ids.
            insert_report(&client, "host-a", NOW - 61, &["thr-1"]).await;
        }
        let resp = client
            .sync_placement("host-b".into(), request(55.0, NOW, Vec::new()), NOW)
            .await
            .expect("sync host-b");
        let david = resp.profiles[0]
            .ranked
            .iter()
            .find(|r| r.selection.model == DAVID)
            .expect("claude-david ranked");
        let out = (david.running_threads, david.predicted_session_percent);
        client.close().await.expect("close");
        out
    }

    #[tokio::test]
    async fn duplicate_reports_from_two_workers_count_once() {
        let single = david_load(false).await;
        assert_eq!(single.0, 1);
        assert!(single.1.is_some(), "burn rate from the samples");
        assert_eq!(david_load(true).await, single);
    }

    #[tokio::test]
    async fn a_host_with_hundreds_of_idle_threads_syncs() {
        // david-mb reported 178 profile threads, one of them running; storing
        // them all outgrew a Rocky transaction and every sync failed.
        let (_dir, client) = open().await;
        put_profile(&client, "default", &[DAVID]).await;
        let mut threads: Vec<PlacementSyncThread> = (0..300)
            .map(|i| PlacementSyncThread {
                title: format!("An idle thread with a title of some length, number {i}"),
                running: false,
                ..thread(&format!("thr-idle-{i:03}"), "default", DAVID)
            })
            .collect();
        threads.push(thread("thr-running", "default", DAVID));
        client
            .sync_placement("host-a".into(), request(50.0, NOW, threads), NOW)
            .await
            .expect("sync");
        let fresh = client.hosts_since(NOW).await.expect("hosts");
        let running = client
            .running_threads_for_hosts(&fresh)
            .await
            .expect("running");
        assert_eq!(running.get(DAVID), Some(&1));
        let stored = client.stored_report("host-a").await.expect("stored");
        assert_eq!(stored.expect("report").threads.len(), 1);
    }

    #[tokio::test]
    async fn an_evacuation_spreads_running_threads_by_load() {
        // claude-1 is spent for hours; five threads running on it move. Each
        // moved thread counts on claude-david, so once claude-david would
        // fill up the rest go to claude-alex instead of all to the first.
        const ONE: &str = "claude-1/claude-opus-5-5";
        const ALEX: &str = "claude-alex/claude-opus-5-5";
        let (_dir, client) = open().await;
        put_profile(&client, "default", &[ONE, DAVID, ALEX]).await;
        // claude-david burns 6% per thread per hour.
        insert_sample(&client, NOW - 1200, 40.0);
        insert_sample(&client, NOW - 60, 42.0);
        let window = |used: f64, hours: i64| PlacementWindow {
            used_percent: used,
            resets_at: DateTime::from_timestamp(NOW + hours * 3600, 0)
                .map(|t| t.to_rfc3339_opts(SecondsFormat::Secs, true))
                .unwrap_or_default(),
        };
        let mut req = request(42.0, NOW, Vec::new());
        let david = req.models[0].clone();
        req.models = vec![
            PlacementSyncModel {
                model: ONE.into(),
                session: Some(window(100.0, 3)),
                ..david.clone()
            },
            PlacementSyncModel {
                session: Some(window(42.0, 2)),
                ..david.clone()
            },
            PlacementSyncModel {
                model: ALEX.into(),
                session: Some(window(10.0, 4)),
                ..david
            },
        ];
        req.threads = (0..5)
            .map(|i| thread(&format!("thr-{i}"), "default", ONE))
            .collect();
        let resp = client
            .sync_placement("host-a".into(), req, NOW)
            .await
            .expect("sync");
        assert_eq!(resp.moves.len(), 5, "{:?}", resp.moves);
        let to_david = resp.moves.iter().filter(|m| m.to.model == DAVID).count();
        let to_alex = resp.moves.iter().filter(|m| m.to.model == ALEX).count();
        assert!(
            to_david >= 1 && to_alex >= 1,
            "david {to_david}, alex {to_alex}"
        );
        assert_eq!(to_david + to_alex, 5);
    }

    #[tokio::test]
    async fn usage_comes_from_clickhouse_and_is_never_stored_with_the_report() {
        let (_dir, client) = open().await;
        put_profile(&client, "coding", &[DAVID]).await;
        let reading = |used: f64, observed_at: i64| {
            UsageByAccount::from([(
                "claude-david".to_string(),
                AccountUsage {
                    session: Some(PlacementWindow {
                        used_percent: used,
                        resets_at: DateTime::from_timestamp(NOW + 2 * 3600, 0)
                            .map(|t| t.to_rfc3339_opts(SecondsFormat::Secs, true))
                            .unwrap_or_default(),
                    }),
                    weekly: None,
                    model_weekly: Default::default(),
                    observed_at,
                    provider: "claude".into(),
                    disabled: false,
                },
            )])
        };
        let session_of = |resp: &PlacementSyncResponse| {
            resp.profiles[0].ranked[0]
                .session
                .as_ref()
                .map(|w| w.used_percent)
        };
        // The host says 10%, ClickHouse 98%: ClickHouse ranks.
        let resp = client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW, vec![thread("thr-1", "coding", DAVID)]),
                NOW,
                &reading(98.0, NOW - 60),
            )
            .await
            .expect("sync");
        assert_eq!(session_of(&resp), Some(98.0));
        assert_ne!(resp.profiles[0].ranked[0].state, "ok");
        let stored = client.stored_report("host-a").await.expect("stored");
        assert!(
            !stored.expect("report").models_json.contains("usedPercent"),
            "the stored report keeps no usage"
        );

        // The apps rank with the snapshot.
        let snapshot = client
            .usage_snapshot()
            .await
            .expect("read")
            .expect("written");
        assert_eq!(snapshot.at, NOW);
        let key = format!("claudeAgent/{DAVID}");
        assert_eq!(
            snapshot.models[&key]
                .session
                .as_ref()
                .map(|w| w.used_percent),
            Some(98.0)
        );
        let view = client
            .placement_view("host-a".into(), NOW)
            .await
            .expect("view");
        assert_eq!(
            view.profiles[0].entries[0].state,
            resp.profiles[0].ranked[0].state
        );

        // A minute later at 99%: not worth replicating yet.
        client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 60, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 60,
                &reading(99.0, NOW + 30),
            )
            .await
            .expect("sync");
        assert_eq!(client.usage_snapshot().await.unwrap().unwrap().at, NOW);
        // Out at 100%: the apps learn as soon as it held for
        // USAGE_STATE_SETTLE_SECS, not after USAGE_SNAPSHOT_EVERY_SECS.
        client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 120, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 120,
                &reading(100.0, NOW + 90),
            )
            .await
            .expect("sync");
        assert_eq!(client.usage_snapshot().await.unwrap().unwrap().at, NOW);
        client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 180, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 120 + USAGE_STATE_SETTLE_SECS,
                &reading(100.0, NOW + 150),
            )
            .await
            .expect("sync");
        assert_eq!(
            client.usage_snapshot().await.unwrap().unwrap().at,
            NOW + 120 + USAGE_STATE_SETTLE_SECS
        );

        // A stale ClickHouse reading stays a floor under the host's lower
        // one until its window resets.
        let resp = client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 180, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 180,
                &reading(100.0, NOW + 180 - USAGE_FRESH_SECS - 1),
            )
            .await
            .expect("sync");
        assert_eq!(session_of(&resp), Some(100.0));
        // A stale lower reading: the leader's snapshot holds 100% of this
        // window until its reset, so neither it nor the host's 10% lowers
        // the ranking (third round: a local reading no longer hides it).
        let resp = client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 240, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 240,
                &reading(5.0, NOW + 240 - USAGE_FRESH_SECS - 1),
            )
            .await
            .expect("sync");
        assert_eq!(session_of(&resp), Some(100.0));

        // The gateway turned the account off: unavailable, whatever the
        // host reports.
        let mut off = reading(10.0, NOW + 300);
        off.get_mut("claude-david").unwrap().disabled = true;
        let resp = client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 300, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 300,
                &off,
            )
            .await
            .expect("sync");
        assert_eq!(resp.profiles[0].ranked[0].state, "unavailable");
        // Once it held for USAGE_STATE_SETTLE_SECS, the apps learn it.
        client
            .sync_placement_with_usage(
                "host-a".into(),
                request(10.0, NOW + 300, vec![thread("thr-1", "coding", DAVID)]),
                NOW + 300 + USAGE_STATE_SETTLE_SECS,
                &off,
            )
            .await
            .expect("sync");
        let snapshot = client.usage_snapshot().await.unwrap().unwrap();
        assert_eq!(
            snapshot.at,
            NOW + 300 + USAGE_STATE_SETTLE_SECS,
            "turning off replicates within a minute"
        );
        assert_eq!(
            snapshot.models[&key].blocked.as_deref(),
            Some(GATEWAY_DISABLED)
        );
        client.close().await.expect("close");
    }

    /// Re-review finding 3: the writer refreshes an idle report only every
    /// HOST_IDLE_REFRESH_SECS (6 h). The reader uses its catalog (here the
    /// reasoning optionId host-b's T3 lacks) all the time in between, and
    /// lets it go only PLACEMENT_IDLE_FRESH_REPORT_SECS after its T3 went
    /// away. (A reader older than this one drops it after 3 minutes, which
    /// is why the workers are updated before the hosts.)
    #[tokio::test]
    async fn an_idle_hosts_catalog_counts_between_its_six_hourly_refreshes() {
        let (_dir, client) = open().await;
        client
            .put_placement_profile(
                "coding".into(),
                PutPlacementProfileRequest {
                    label: "Coding".into(),
                    entries: vec![PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: DAVID.into(),
                        reasoning: "high".into(),
                        enabled: true,
                        session_share_of_weekly: None,
                    }],
                },
                NOW,
            )
            .await
            .expect("put profile");
        let mut with_option = request(10.0, NOW, Vec::new());
        with_option.models[0].session = None;
        with_option.models[0].reasoning = Some(crate::types::PlacementSyncReasoning {
            option_id: "effort".into(),
            levels: vec!["high".into()],
            default: "high".into(),
        });
        let mut without = request(10.0, NOW, Vec::new());
        without.models[0].session = None;
        let option_of = |resp: &PlacementSyncResponse| {
            resp.profiles[0].entries[0]
                .selection
                .options
                .first()
                .map(|o| o.id.clone())
        };
        let mut writes = BTreeSet::new();
        let mut last = NOW;
        // host-a's T3 syncs for a day; host-b's just before each of
        // host-a's syncs, when host-a's report is oldest.
        for i in 0..48 {
            last = NOW + i * 1800;
            client
                .sync_placement("host-a".into(), with_option.clone(), last)
                .await
                .expect("host-a");
            writes.insert(
                client
                    .stored_report("host-a")
                    .await
                    .unwrap()
                    .unwrap()
                    .seen_at,
            );
            let resp = client
                .sync_placement("host-b".into(), without.clone(), last + 1799)
                .await
                .expect("host-b");
            assert_eq!(
                option_of(&resp).as_deref(),
                Some("effort"),
                "at +{}s",
                last + 1799 - NOW
            );
        }
        assert!(
            writes.len() as i64 <= 1 + 24 * 3600 / HOST_IDLE_REFRESH_SECS,
            "host-a's report was written at {writes:?}"
        );
        // host-a's T3 went away: its catalog counts until its report is
        // PLACEMENT_IDLE_FRESH_REPORT_SECS old, then no longer.
        let seen = client
            .stored_report("host-a")
            .await
            .unwrap()
            .unwrap()
            .seen_at;
        assert!(seen <= last);
        let resp = client
            .sync_placement(
                "host-b".into(),
                without.clone(),
                seen + PLACEMENT_IDLE_FRESH_REPORT_SECS - 60,
            )
            .await
            .expect("host-b");
        assert_eq!(option_of(&resp).as_deref(), Some("effort"));
        let resp = client
            .sync_placement(
                "host-b".into(),
                without,
                seen + PLACEMENT_IDLE_FRESH_REPORT_SECS + 1,
            )
            .await
            .expect("host-b");
        assert_eq!(option_of(&resp), None);
        client.close().await.expect("close");
    }

    /// A request of an idle host with one pooled model whose session reads
    /// `used`, resetting at `resets_at`.
    fn pooled(used: f64, resets_at: &str) -> PlacementSyncRequest {
        PlacementSyncRequest {
            v: 1,
            environment_id: "env".into(),
            models: vec![PlacementSyncModel {
                instance_id: "agy-pooled".into(),
                model: "agy-pro/claude-opus-5-5".into(),
                label: "Claude Opus 5.5".into(),
                provider: "antigravity".into(),
                hidden: false,
                driver: "antigravity".into(),
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: used,
                    resets_at: resets_at.into(),
                }),
                weekly: None,
            }],
            threads: Vec::new(),
            moves: Vec::new(),
        }
    }

    fn rfc3339(at: i64) -> String {
        DateTime::from_timestamp(at, 0)
            .map(|t| t.to_rfc3339_opts(SecondsFormat::Secs, true))
            .unwrap_or_default()
    }

    /// Re-review finding 1: two idle T3s read one pooled account
    /// differently (99% and 100%) and report it every 30 seconds to the
    /// same server for an hour. Every sync reads it as the worst of both,
    /// so the snapshot is written once with the first reading and once when
    /// the worse one has settled, and never again.
    #[tokio::test]
    async fn two_hosts_reading_an_account_differently_never_flap_the_snapshot() {
        let (_dir, client) = open().await;
        let resets = rfc3339(NOW + 3 * 3600);
        let mut writes = Vec::new();
        let mut last = None;
        for i in 0..120 {
            let at = NOW + i * 30;
            let (machine, used) = if i % 2 == 0 {
                ("host-a", 99.0)
            } else {
                ("host-b", 100.0)
            };
            client
                .sync_placement(machine.into(), pooled(used, &resets), at)
                .await
                .expect("sync");
            let snapshot = client.usage_snapshot().await.unwrap().unwrap();
            if last != Some(snapshot.at) {
                writes.push(snapshot.at);
                last = Some(snapshot.at);
            }
        }
        assert_eq!(writes.len(), 2, "written at {writes:?}");
        let snapshot = client.usage_snapshot().await.unwrap().unwrap();
        let reading = &snapshot.models["agy-pooled/agy-pro/claude-opus-5-5"];
        assert_eq!(
            reading.session.as_ref().map(|w| w.used_percent),
            Some(100.0)
        );
        client.close().await.expect("close");
    }

    /// Re-review finding 1, across servers: another server's hosts read the
    /// account at 100% and wrote it; this server's only host reads 99%. The
    /// snapshot's reading is a floor until its window resets, so this server
    /// never writes it back down, and the two never take turns.
    #[tokio::test]
    async fn a_server_never_writes_another_servers_worse_reading_back_down() {
        let (_dir, client) = open().await;
        let resets = rfc3339(NOW + 3 * 3600);
        let theirs = PlacementUsageSnapshot {
            at: NOW,
            generation: 1,
            models: BTreeMap::from([(
                "agy-pooled/agy-pro/claude-opus-5-5".to_string(),
                PlacementUsageReading {
                    session: Some(PlacementWindow {
                        used_percent: 100.0,
                        resets_at: resets.clone(),
                    }),
                    ..PlacementUsageReading::default()
                },
            )]),
            burn: BTreeMap::new(),
        };
        client
            .set_setting(
                SETTING_PLACEMENT_USAGE,
                &serde_json::to_string(&theirs).unwrap(),
                NOW,
            )
            .await
            .unwrap();
        for i in 1..=120 {
            client
                .sync_placement("host-a".into(), pooled(99.0, &resets), NOW + i * 30)
                .await
                .expect("sync");
        }
        assert_eq!(client.usage_snapshot().await.unwrap().unwrap(), theirs);
        // Once the window reset, its new reading replaces it.
        let later = NOW + 3 * 3600 + 60;
        let next = rfc3339(later + 5 * 3600);
        for at in [later, later + USAGE_STATE_SETTLE_SECS] {
            client
                .sync_placement("host-a".into(), pooled(3.0, &next), at)
                .await
                .expect("sync");
        }
        let snapshot = client.usage_snapshot().await.unwrap().unwrap();
        let reading = &snapshot.models["agy-pooled/agy-pro/claude-opus-5-5"];
        assert_eq!(reading.session.as_ref().map(|w| w.used_percent), Some(3.0));
        client.close().await.expect("close");
    }

    /// Re-review finding 1: a reading that flips across 100% on every sync
    /// (here without a known reset, so nothing holds it) never skips the
    /// rate limit: at most one write per USAGE_SNAPSHOT_EVERY_SECS.
    #[tokio::test]
    async fn a_reading_flapping_across_full_waits_for_the_rate_limit() {
        let (_dir, client) = open().await;
        let mut writes = Vec::new();
        let mut last = None;
        for i in 0..120 {
            let used = if i % 2 == 0 { 99.0 } else { 100.0 };
            client
                .sync_placement("host-a".into(), pooled(used, ""), NOW + i * 30)
                .await
                .expect("sync");
            let at = client.usage_snapshot().await.unwrap().unwrap().at;
            if last != Some(at) {
                writes.push(at);
                last = Some(at);
            }
        }
        assert!(
            writes.len() as i64 <= 1 + 3600 / USAGE_SNAPSHOT_EVERY_SECS,
            "written at {writes:?}"
        );
        assert!(
            writes
                .windows(2)
                .all(|w| w[1] - w[0] >= USAGE_SNAPSHOT_EVERY_SECS),
            "written at {writes:?}"
        );
        client.close().await.expect("close");
    }

    /// The snapshot key of [`pooled`]'s model.
    const POOLED: &str = "agy-pooled/agy-pro/claude-opus-5-5";

    /// A "coding" profile of [`pooled`]'s model alone.
    async fn put_pooled_profile(client: &PrismClient) {
        client
            .put_placement_profile(
                "coding".into(),
                PutPlacementProfileRequest {
                    label: "Coding".into(),
                    entries: vec![PutPlacementEntryInput {
                        instance_id: "agy-pooled".into(),
                        model: "agy-pro/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    }],
                },
                NOW,
            )
            .await
            .expect("put profile");
    }

    /// A snapshot written at `at` whose pooled session reads `used`,
    /// resetting at `resets_at`.
    fn pooled_snapshot(at: i64, used: f64, resets_at: &str) -> PlacementUsageSnapshot {
        PlacementUsageSnapshot {
            at,
            generation: 1,
            models: BTreeMap::from([(
                POOLED.to_string(),
                PlacementUsageReading {
                    session: Some(PlacementWindow {
                        used_percent: used,
                        resets_at: resets_at.into(),
                    }),
                    session_at: Some(at),
                    ..PlacementUsageReading::default()
                },
            )]),
            burn: BTreeMap::new(),
        }
    }

    async fn put_snapshot(client: &PrismClient, snapshot: &PlacementUsageSnapshot) {
        client
            .set_setting(
                SETTING_PLACEMENT_USAGE,
                &serde_json::to_string(snapshot).unwrap(),
                snapshot.at,
            )
            .await
            .unwrap();
    }

    /// Re-review finding 2 (third round): only the leader writes the apps'
    /// snapshot. For an hour, the leader's host reads the pooled account at
    /// 100% and another replica's host at 99%, both without a reset (so no
    /// floor holds either), every 30 seconds; the other replica has the
    /// leader's snapshot (mirrored as Rocky would). The leader writes once,
    /// the other replica never, and both rank the account alike.
    #[tokio::test]
    async fn only_the_leader_writes_the_snapshot_even_without_resets() {
        let (_leader_dir, leader) = open().await;
        let (_other_dir, other) = open_reader().await;
        for c in [&leader, &other] {
            put_pooled_profile(c).await;
        }
        let mut writes = Vec::new();
        for i in 0..120 {
            let at = NOW + i * 30;
            let ours = leader
                .sync_placement("host-a".into(), pooled(100.0, ""), at)
                .await
                .expect("leader");
            let snapshot = leader.usage_snapshot().await.unwrap().expect("written");
            if writes.last() != Some(&snapshot.at) {
                writes.push(snapshot.at);
            }
            if other.usage_snapshot().await.unwrap().as_ref() != Some(&snapshot) {
                put_snapshot(&other, &snapshot).await;
            }
            let theirs = other
                .sync_placement("host-b".into(), pooled(99.0, ""), at)
                .await
                .expect("other");
            assert_eq!(
                other.usage_snapshot().await.unwrap().as_ref(),
                Some(&snapshot),
                "the other replica wrote the snapshot at +{}s",
                at - NOW
            );
            let rank = |r: &PlacementSyncResponse| {
                let e = &r.profiles[0].ranked[0];
                (e.state.clone(), e.session.as_ref().map(|w| w.used_percent))
            };
            assert_eq!(rank(&ours), rank(&theirs), "at +{}s", at - NOW);
            assert_eq!(rank(&ours), ("exhausted".to_string(), Some(100.0)));
        }
        assert_eq!(writes, vec![NOW], "the leader wrote at {writes:?}");
        client_close(leader, other).await;
    }

    async fn client_close(a: PrismClient, b: PrismClient) {
        a.close().await.expect("close");
        b.close().await.expect("close");
    }

    /// Re-review finding 3 (third round): replicas with the same snapshot
    /// rank an account alike, whatever their own hosts read. The snapshot
    /// says 100%; one replica's host reads 99%, one's 100%, one's nothing:
    /// a local reading no longer hides the snapshot.
    #[tokio::test]
    async fn replicas_with_the_same_snapshot_rank_an_account_alike() {
        let resets = rfc3339(NOW + 3 * 3600);
        let snapshot = pooled_snapshot(NOW, 100.0, &resets);
        let mut ranks = Vec::new();
        for reading in [Some(99.0), Some(100.0), None] {
            let (_dir, replica) = open_reader().await;
            put_pooled_profile(&replica).await;
            put_snapshot(&replica, &snapshot).await;
            let mut req = pooled(reading.unwrap_or(0.0), &resets);
            if reading.is_none() {
                req.models[0].session = None;
            }
            for at in [NOW + 30, NOW + 60] {
                let resp = replica
                    .sync_placement("host-a".into(), req.clone(), at)
                    .await
                    .expect("sync");
                let e = &resp.profiles[0].ranked[0];
                ranks.push((
                    reading,
                    e.state.clone(),
                    e.session.as_ref().map(|w| w.used_percent),
                ));
            }
            assert_eq!(
                replica.usage_snapshot().await.unwrap(),
                Some(snapshot.clone())
            );
            replica.close().await.expect("close");
        }
        assert!(
            ranks
                .iter()
                .all(|(_, state, used)| state == "exhausted" && *used == Some(100.0)),
            "{ranks:?}"
        );
    }

    /// Re-review finding 4 (third round): the account's window reset early
    /// and its host confirms a new window at 0% (reset 5 hours out) while the
    /// snapshot still holds the old window at 100% (its reset 3 hours out).
    /// The resets are compared before 0% drops its reset, so the later
    /// window wins: ranked at once, and in the snapshot within one write
    /// interval. A floor written longer ago than twice its window counts no
    /// more.
    #[tokio::test]
    async fn a_new_window_at_zero_replaces_an_exhausted_one() {
        let (_dir, client) = open().await;
        put_pooled_profile(&client).await;
        let old = rfc3339(NOW + 3 * 3600);
        put_snapshot(&client, &pooled_snapshot(NOW, 100.0, &old)).await;
        let start = NOW + 600;
        let new = rfc3339(start + 5 * 3600);
        let mut written = None;
        for i in 0..=(USAGE_SNAPSHOT_EVERY_SECS / 30) {
            let at = start + i * 30;
            let resp = client
                .sync_placement("host-a".into(), pooled(0.0, &new), at)
                .await
                .expect("sync");
            assert_eq!(
                resp.profiles[0].ranked[0].state,
                "ok",
                "at +{}s",
                at - start
            );
            let snapshot = client.usage_snapshot().await.unwrap().unwrap();
            if written.is_none() && snapshot.at != NOW {
                written = Some(snapshot.at);
            }
        }
        let written = written.expect("the new window replaced the old");
        assert!(
            written - start <= USAGE_STATE_SETTLE_SECS + 30,
            "written {}s after the new window",
            written - start
        );
        let snapshot = client.usage_snapshot().await.unwrap().unwrap();
        assert_eq!(
            snapshot.models[POOLED].session,
            Some(PlacementWindow {
                used_percent: 0.0,
                resets_at: new.clone(),
            })
        );
        client.close().await.expect("close");

        // Within one window, a reset a few minutes off is the same window:
        // the higher reading wins. A floor whose snapshot is older than
        // twice its window is ignored, even with its reset ahead.
        let now = DateTime::from_timestamp(NOW, 0).unwrap();
        let w = |used: f64, at: i64| PlacementWindow {
            used_percent: used,
            resets_at: rfc3339(at),
        };
        let (a, b) = (w(100.0, NOW + 3600), w(40.0, NOW + 3600 + 120));
        assert_eq!(merge_windows(&[&a, &b], &[], now).0.as_ref(), Some(&a));
        assert_eq!(merge_windows(&[&b, &a], &[], now).0.as_ref(), Some(&a));
        let (a, b) = (w(100.0, NOW + 3600), w(0.0, NOW + 5 * 3600));
        assert_eq!(merge_windows(&[&a, &b], &[], now).0.as_ref(), Some(&b));
        assert_eq!(merge_windows(&[&b, &a], &[], now).0.as_ref(), Some(&b));
        let expired = w(100.0, NOW - 1);
        let none = PlacementWindow {
            used_percent: 3.0,
            resets_at: String::new(),
        };
        assert_eq!(
            merge_windows(&[&expired, &none], &[], now).0.as_ref(),
            Some(&none)
        );
        assert!(floor_counts(&a, NOW - 3600, SESSION_WINDOW_SECS, now));
        assert!(!floor_counts(&a, NOW - 11 * 3600, SESSION_WINDOW_SECS, now));
        assert!(!floor_counts(&expired, NOW - 60, SESSION_WINDOW_SECS, now));
        let far = w(100.0, NOW + 20 * 3600);
        assert!(!floor_counts(&far, NOW, SESSION_WINDOW_SECS, now));
    }

    #[tokio::test]
    async fn pooled_host_usage_is_shared_with_hosts_that_report_none() {
        let (_dir, client) = open().await;
        const AGY_OPUS: &str = "agy-pro/claude-opus-5-5";
        client
            .put_placement_profile(
                "coding".into(),
                PutPlacementProfileRequest {
                    label: "Coding".into(),
                    entries: vec![PutPlacementEntryInput {
                        instance_id: "agy-pooled".into(),
                        model: AGY_OPUS.into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    }],
                },
                NOW,
            )
            .await
            .expect("put profile");

        // host-a reports agy-pro/claude-opus-5-5 as exhausted (100% weekly).
        let req_a = PlacementSyncRequest {
            v: 1,
            environment_id: "env-a".into(),
            models: vec![PlacementSyncModel {
                instance_id: "agy-pooled".into(),
                model: AGY_OPUS.into(),
                label: "Claude Opus 5.5".into(),
                provider: "antigravity".into(),
                hidden: false,
                driver: "antigravity".into(),
                reasoning: None,
                blocked: None,
                session: None,
                weekly: Some(PlacementWindow {
                    used_percent: 100.0,
                    resets_at: "2026-12-03T14:46:55Z".into(),
                }),
            }],
            threads: Vec::new(),
            moves: Vec::new(),
        };
        let resp_a = client
            .sync_placement("host-a".into(), req_a, NOW)
            .await
            .expect("sync host-a");
        assert_eq!(resp_a.profiles[0].ranked[0].state, "exhausted");

        // host-b reports no usage for agy-pro/claude-opus-5-5; it must inherit
        // host-a's exhausted reading instead of ranking it as "ok".
        let req_b = PlacementSyncRequest {
            v: 1,
            environment_id: "env-b".into(),
            models: vec![PlacementSyncModel {
                instance_id: "agy-pooled".into(),
                model: AGY_OPUS.into(),
                label: "Claude Opus 5.5".into(),
                provider: "antigravity".into(),
                hidden: false,
                driver: "antigravity".into(),
                reasoning: None,
                blocked: None,
                session: None,
                weekly: None,
            }],
            threads: Vec::new(),
            moves: Vec::new(),
        };
        let resp_b = client
            .sync_placement("host-b".into(), req_b, NOW + 60)
            .await
            .expect("sync host-b");
        assert_eq!(resp_b.profiles[0].ranked[0].state, "exhausted");
        assert_eq!(
            resp_b.profiles[0].ranked[0]
                .weekly
                .as_ref()
                .map(|w| w.used_percent),
            Some(100.0)
        );
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn the_move_slack_is_stored() {
        let (_dir, client) = open().await;
        let policy = PlacementPolicy {
            weekly_move_slack_sessions: Some(2.5),
            ..PlacementPolicy::default()
        };
        client
            .set_placement_policy(policy.clone())
            .await
            .expect("set");
        assert_eq!(client.placement_policy().await.expect("get"), policy);
        // Left out, it falls back to the default again.
        client
            .set_placement_policy(PlacementPolicy::default())
            .await
            .expect("clear");
        assert_eq!(
            client
                .placement_policy()
                .await
                .expect("get")
                .weekly_move_slack_sessions,
            None
        );
    }

    #[tokio::test]
    async fn a_move_that_lost_the_race_is_not_asked_after_the_winner_is_acknowledged() {
        let (_dir, client) = open().await;
        insert_move(&client, "early", "thr-1", NOW - 20).await;
        insert_move(&client, "late", "thr-1", NOW - 10).await;
        let mut req = request(50.0, NOW, vec![thread("thr-1", "none", DAVID)]);
        req.moves = vec![PlacementMoveAck {
            id: "early".into(),
            state: "continued".into(),
            detail: String::new(),
        }];
        let resp = client
            .sync_placement("host-a".into(), req, NOW)
            .await
            .expect("sync ack");
        assert!(resp.moves.is_empty(), "{:?}", resp.moves);
        let resp = client
            .sync_placement(
                "host-a".into(),
                request(50.0, NOW + 10, vec![thread("thr-1", "none", DAVID)]),
                NOW + 10,
            )
            .await
            .expect("sync after ack");
        assert!(resp.moves.is_empty(), "{:?}", resp.moves);
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn a_lost_race_stays_lost_after_the_winner_ages_out() {
        let (_dir, client) = open().await;
        let mut req = request(50.0, NOW - 100, vec![thread("thr-1", "none", DAVID)]);
        req.moves = vec![PlacementMoveAck {
            id: "early".into(),
            state: "continued".into(),
            detail: String::new(),
        }];
        client
            .sync_placement("host-a".into(), req, NOW - 100)
            .await
            .expect("sync ack");
        insert_move(&client, "early", "thr-1", NOW - 300).await;
        insert_move(&client, "late", "thr-1", NOW - 290).await;
        let resp = client
            .sync_placement(
                "host-a".into(),
                request(50.0, NOW, vec![thread("thr-1", "none", DAVID)]),
                NOW,
            )
            .await
            .expect("sync after the winner aged out");
        assert!(resp.moves.is_empty(), "{:?}", resp.moves);
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn ack_before_move_replicates_and_duplicate_moves_resolve_deterministically() {
        let (_dir, client) = open().await;
        // Threads in an unknown profile get no new moves, so only replicated ones show.
        let mut req = request(50.0, NOW, vec![thread("thr-1", "none", DAVID)]);
        req.moves = vec![PlacementMoveAck {
            id: "m1".into(),
            state: "failed".into(),
            detail: String::new(),
        }];
        let resp = client
            .sync_placement("host-a".into(), req, NOW)
            .await
            .expect("sync ack");
        assert!(resp.moves.is_empty());

        // The move row replicates only after its acknowledgement was stored.
        insert_move(&client, "m1", "thr-1", NOW - 30).await;
        // Two workers asked to move thr-2; one of the moves replicated twice.
        insert_move(&client, "b-late", "thr-2", NOW - 10).await;
        insert_move(&client, "b-early", "thr-2", NOW - 20).await;
        insert_move(&client, "b-early", "thr-2", NOW - 20).await;

        let threads = vec![
            thread("thr-1", "none", DAVID),
            thread("thr-2", "none", DAVID),
        ];
        let resp = client
            .sync_placement("host-a".into(), request(50.0, NOW + 10, threads), NOW + 10)
            .await
            .expect("sync after replication");
        let ids: Vec<&str> = resp.moves.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(ids, ["b-early"]);

        // The move that lost the race was dropped at once; the winner continues
        // once thr-2 runs on the target.
        let threads = vec![
            thread("thr-1", "none", DAVID),
            thread("thr-2", "none", "claude-1/claude-opus-5-5"),
        ];
        client
            .sync_placement("host-a".into(), request(50.0, NOW + 20, threads), NOW + 20)
            .await
            .expect("sync continued");
        let moves = client
            .machine_placement_moves("host-a".into(), 0)
            .await
            .expect("moves");
        let states: Vec<(&str, &str)> = moves
            .iter()
            .map(|m| (m.id.as_str(), m.state.as_str()))
            .collect();
        assert_eq!(
            states,
            [
                ("m1", "failed"),
                ("b-early", "continued"),
                ("b-late", "dropped")
            ]
        );
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn stale_lease_generation_cannot_overwrite_successors_snapshot() {
        let (_dir, client) = open().await;
        let successor = PlacementUsageSnapshot {
            at: NOW,
            generation: 2,
            models: BTreeMap::from([(
                POOLED.to_string(),
                PlacementUsageReading {
                    session: Some(PlacementWindow {
                        used_percent: 80.0,
                        resets_at: rfc3339(NOW + 3600),
                    }),
                    session_at: Some(NOW),
                    ..PlacementUsageReading::default()
                },
            )]),
            burn: BTreeMap::new(),
        };
        let raw_gen2 = serde_json::to_string(&successor).unwrap();
        client
            .set_setting_if_generation(SETTING_PLACEMENT_USAGE, &raw_gen2, 2, NOW)
            .await
            .unwrap();

        // A stale leader from generation 1 attempts to write with a newer timestamp.
        let stale = PlacementUsageSnapshot {
            at: NOW + 600,
            generation: 1,
            models: BTreeMap::from([(
                POOLED.to_string(),
                PlacementUsageReading {
                    session: Some(PlacementWindow {
                        used_percent: 10.0,
                        resets_at: rfc3339(NOW + 3600),
                    }),
                    session_at: Some(NOW + 600),
                    ..PlacementUsageReading::default()
                },
            )]),
            burn: BTreeMap::new(),
        };
        let raw_gen1 = serde_json::to_string(&stale).unwrap();
        client
            .set_setting_if_generation(SETTING_PLACEMENT_USAGE, &raw_gen1, 1, NOW + 600)
            .await
            .unwrap();

        let got = client.usage_snapshot().await.unwrap().unwrap();
        assert_eq!(got.generation, 2);
        assert_eq!(
            got.models[POOLED].session.as_ref().unwrap().used_percent,
            80.0
        );
    }

    #[tokio::test]
    async fn a_window_just_below_the_spent_threshold_does_not_exhaust_the_account() {
        let (_dir, client) = open().await;
        client.set_usage_writer_generation(Some(1));
        let resets = rfc3339(NOW + 3 * 3600);
        let at = |used_percent: f64| PlacementWindow {
            used_percent,
            resets_at: resets.clone(),
        };
        let (w993, w994, spent) = (at(99.3), at(99.4), at(crate::rank::PLACEMENT_SPENT_PERCENT));
        // Sub-percent jitter below the threshold is suppressed, but crossing it is not.
        assert!(windows_equivalent(Some(&w993), Some(&w994)));
        assert!(!windows_equivalent(Some(&w994), Some(&spent)));
        assert!(!windows_equivalent(Some(&w994), Some(&at(100.0))));

        let mut host_models = BTreeMap::new();
        host_models.insert(
            model_key("agy-pooled", "agy-pro/claude-opus-5-5"),
            PlacementHostModel {
                blocked: None,
                session: Some(w994.clone()),
                weekly: None,
            },
        );
        client
            .store_usage_snapshot(&host_models, &BTreeMap::new(), &BTreeMap::new(), NOW)
            .await
            .unwrap();
        let snap = client.usage_snapshot().await.unwrap().unwrap();
        let stored = snap.models[POOLED].session.as_ref().unwrap();
        // The stored reading keeps its exact percent, not one rounded up to spent.
        assert_eq!(stored.used_percent, 99.4);
        assert_eq!(
            usage_state(Some(&snap.models[POOLED])),
            ([false, false], false)
        );
        // At the threshold the window is spent.
        let mut reading = snap.models[POOLED].clone();
        reading.session = Some(spent);
        assert_eq!(usage_state(Some(&reading)), ([true, false], false));
    }

    #[test]
    fn three_overlapping_reset_times_converge_to_same_ranking() {
        let now = DateTime::from_timestamp(NOW, 0).unwrap();
        let w = |used: f64, mins: i64| PlacementWindow {
            used_percent: used,
            resets_at: rfc3339(NOW + 3600 + mins * 60),
        };
        // 8 minutes apart in sequence (RESET_JITTER_SECS = 10 min):
        // A is 16m before C (> 10m), while B is 8m from both A and C.
        let a = w(100.0, 0);
        let b = w(99.0, 8);
        let c = w(0.0, 16);

        let (leader_win, leader_anchor) = merge_windows(&[&a, &b, &c], &[], now);
        assert_eq!(leader_win.as_ref(), Some(&b));
        assert_eq!(leader_anchor.as_deref(), Some(c.resets_at.as_str()));

        let snap_reading = PlacementUsageReading {
            session: leader_win.clone(),
            session_at: Some(NOW),
            session_latest_reset: leader_anchor.clone(),
            ..PlacementUsageReading::default()
        };
        // Every follower holding any of A, B, or C converges to B (99%).
        for local_win in [&a, &b, &c] {
            let local = PlacementUsageReading {
                session: Some(local_win.clone()),
                ..PlacementUsageReading::default()
            };
            let merged = merged_usage(Some(&local), Some(snap_reading.clone()), now).unwrap();
            assert_eq!(
                merged.session.as_ref().map(|w| w.used_percent),
                Some(99.0),
                "follower with {}% should converge to 99%",
                local_win.used_percent
            );
        }
    }

    #[tokio::test]
    async fn unrelated_snapshot_write_does_not_revive_expired_window() {
        let (_dir, client) = open().await;
        client.set_usage_writer_generation(Some(1));
        let model_a = model_key("inst", "model-a");
        let model_b = model_key("inst", "model-b");
        let mut hm = BTreeMap::new();
        hm.insert(
            model_a.clone(),
            PlacementHostModel {
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 85.0,
                    // Reset is far ahead, but observation will be > 2*5h old at NOW + 11h.
                    resets_at: rfc3339(NOW + 12 * 3600),
                }),
                weekly: None,
            },
        );
        client
            .store_usage_snapshot(&hm, &BTreeMap::new(), &BTreeMap::new(), NOW)
            .await
            .unwrap();

        // 11 hours later, model B writes to the snapshot; model A is untouched.
        let later = NOW + 11 * 3600;
        let mut hm_b = BTreeMap::new();
        hm_b.insert(
            model_b.clone(),
            PlacementHostModel {
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 20.0,
                    resets_at: rfc3339(later + 3600),
                }),
                weekly: None,
            },
        );
        client
            .store_usage_snapshot(&hm_b, &BTreeMap::new(), &BTreeMap::new(), later)
            .await
            .unwrap();

        let snap = client.usage_snapshot().await.unwrap().unwrap();
        assert_eq!(snap.at, later);
        let now_later = DateTime::from_timestamp(later, 0).unwrap();
        let read_a = snapshot_reading(&snap.models["inst/model-a"], snap.at, false, now_later);
        assert!(
            read_a.session.is_none(),
            "model-a's window must stay expired by its own session_at despite model-b writing at `later`"
        );
        let read_b = snapshot_reading(&snap.models["inst/model-b"], snap.at, false, now_later);
        assert_eq!(read_b.session.as_ref().map(|w| w.used_percent), Some(20.0));
    }

    #[tokio::test]
    async fn idle_host_refreshes_seen_at_only_every_six_hours() {
        let (_dir, client) = open().await;
        let req = PlacementSyncRequest {
            v: 1,
            environment_id: "env-1".into(),
            models: vec![PlacementSyncModel {
                instance_id: "inst".into(),
                model: "m1".into(),
                label: "M1".into(),
                driver: "d".into(),
                provider: "p".into(),
                hidden: false,
                blocked: None,
                reasoning: None,
                session: None,
                weekly: None,
            }],
            threads: vec![],
            moves: vec![],
        };
        let seen = async |at: i64| {
            client
                .sync_placement("host-a".into(), req.clone(), at)
                .await
                .unwrap();
            client
                .stored_report("host-a")
                .await
                .unwrap()
                .unwrap()
                .seen_at
        };
        assert_eq!(seen(NOW).await, NOW);
        // An idle report does not refresh every HOST_SEEN_REFRESH_SECS.
        assert_eq!(seen(NOW + HOST_SEEN_REFRESH_SECS).await, NOW);
        assert_eq!(seen(NOW + HOST_IDLE_REFRESH_SECS - 1).await, NOW);
        assert_eq!(
            seen(NOW + HOST_IDLE_REFRESH_SECS).await,
            NOW + HOST_IDLE_REFRESH_SECS
        );
    }
}

#[cfg(test)]
mod retry_tests {
    use super::*;

    #[test]
    fn incomplete_is_told_apart_from_a_busy_database() {
        assert!(
            PrismError::Unavailable("hosts is not available: Incomplete".into()).is_incomplete()
        );
        assert!(PrismError::Storage("hosts is not available: Incomplete".into()).is_incomplete());
        assert!(
            !PrismError::Unavailable("transaction was rolled back: Preempted".into())
                .is_incomplete()
        );
        assert!(!PrismError::NotFound.is_incomplete());
    }

    #[tokio::test]
    async fn a_fresh_replica_is_leader_ready() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        client.leader_ready().await.expect("ready");
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn retry_unavailable_retries_until_the_write_succeeds() {
        let attempts = std::sync::atomic::AtomicU32::new(0);
        let result = retry_unavailable(|| async {
            if attempts.fetch_add(1, std::sync::atomic::Ordering::SeqCst) < 2 {
                Err(PrismError::Unavailable("Incomplete".into()))
            } else {
                Ok(7)
            }
        })
        .await;
        assert_eq!(result.unwrap(), 7);
        assert_eq!(attempts.load(std::sync::atomic::Ordering::SeqCst), 3);

        let result: Result<(), _> =
            retry_unavailable(|| async { Err(PrismError::Storage("broken".into())) }).await;
        assert!(matches!(result, Err(PrismError::Storage(_))));
    }

    #[tokio::test]
    async fn prune_done_instructions_never_reopens_legacy_acked_moves() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let now = 1_800_000_000_i64;
        let old = now - 10_000;
        let recent = now - 100;
        let from = r#"{"instanceId":"a","model":"m1"}"#;
        let to = r#"{"instanceId":"a","model":"m2"}"#;
        // Acknowledged before `done_at` existed: the instruction still reads
        // `asked` with `done_at IS NULL`; only `move_acks` knows the answer.
        client
            .db
            .write(async move |tx| {
                for (iid, at) in [("i-legacy-old", old), ("i-legacy-recent", recent)] {
                    let id = tx.next_id("instructions").await?;
                    tx.execute(
                        "INSERT INTO instructions (id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, state, created_at, done_at) VALUES (?, ?, 'mac', ?, 'move', ?, ?, 'full', 'asked', ?, NULL)",
                        params![id, iid, format!("t-{iid}"), from, to, at],
                    )
                    .await?;
                    let aid = tx.next_id("move_acks").await?;
                    tx.execute(
                        "INSERT INTO move_acks (id, instruction_id, host, state, at) VALUES (?, ?, 'mac', 'continued', ?)",
                        params![aid, iid, at],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await
            .expect("seed legacy rows");

        client
            .prune_done_instructions(now - 1_000)
            .await
            .expect("prune");

        let moves = client
            .machine_placement_moves("mac".into(), 0)
            .await
            .expect("moves");
        assert!(
            moves.iter().all(|m| m.state != "asked"),
            "no acknowledged move may come back as asked: {moves:?}"
        );
        let states: Vec<(String, String)> = moves
            .iter()
            .map(|m| (m.id.clone(), m.state.clone()))
            .collect();
        assert_eq!(states, [("i-legacy-recent".into(), "continued".into())]);

        let mut rows = client
            .db
            .query(
                "SELECT instruction_id, state, done_at FROM instructions",
                params![],
            )
            .await
            .expect("query instructions");
        let mut remaining = Vec::new();
        while let Some(r) = rows.next().await.expect("row") {
            remaining.push((
                r.get::<String>("instruction_id").expect("id"),
                r.get::<String>("state").expect("state"),
                r.get::<i64>("done_at").expect("done_at"),
            ));
        }
        drop(rows);
        assert_eq!(
            remaining,
            [("i-legacy-recent".into(), "continued".into(), recent)]
        );

        // A second pass has nothing left to backfill or prune.
        client
            .prune_done_instructions(now - 1_000)
            .await
            .expect("prune again");
        let moves = client
            .machine_placement_moves("mac".into(), 0)
            .await
            .expect("moves");
        assert_eq!(moves.len(), 1);
        assert_eq!(moves[0].state, "continued");

        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn prune_done_instructions_removes_old_acked_rows_and_keeps_pending_and_recent() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let now = 1_800_000_000_i64;
        let old = now - 10_000;
        let recent = now - 100;
        client
            .db
            .write(async move |tx| {
                for (iid, created_at) in [
                    ("i-old-done", old),
                    ("i-recent-done", recent),
                    ("i-pending", old),
                ] {
                    let id = tx.next_id("instructions").await?;
                    tx.execute(
                        "INSERT INTO instructions (id, instruction_id, host, thread_id, kind, from_selection_json, selection_json, reason, state, created_at, done_at) VALUES (?, ?, 'mac', 't1', 'move', '{}', '{}', 'full', 'asked', ?, NULL)",
                        params![id, iid, created_at],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await
            .expect("seed instructions");

        client
            .write_move_acks("mac", &[("i-old-done".into(), "applied".into())], old)
            .await
            .expect("ack old");
        client
            .write_move_acks("mac", &[("i-recent-done".into(), "applied".into())], recent)
            .await
            .expect("ack recent");

        client
            .prune_done_instructions(now - 1_000)
            .await
            .expect("prune");

        let mut remaining_instructions = Vec::new();
        let mut rows = client
            .db
            .query(
                "SELECT instruction_id FROM instructions ORDER BY instruction_id",
                params![],
            )
            .await
            .expect("query instructions");
        while let Some(r) = rows.next().await.expect("row") {
            remaining_instructions.push(r.get::<String>("instruction_id").expect("id"));
        }
        drop(rows);
        assert_eq!(remaining_instructions, ["i-pending", "i-recent-done"]);

        let mut remaining_acks = Vec::new();
        let mut rows = client
            .db
            .query(
                "SELECT instruction_id FROM move_acks ORDER BY instruction_id",
                params![],
            )
            .await
            .expect("query move_acks");
        while let Some(r) = rows.next().await.expect("row") {
            remaining_acks.push(r.get::<String>("instruction_id").expect("id"));
        }
        drop(rows);
        assert_eq!(remaining_acks, ["i-recent-done"]);

        client.close().await.expect("close");
    }
}
