use crate::enroll::{
    Recorded, clear_join_intent, contact_node, has_join_intent, has_only_join_identity,
    invitation_recorded, invitation_unknown, load_identity, matches_invitation,
    promote_join_intent, read_recorded, save_identity, save_invitation_hash, save_join_intent,
    save_root, sync_directory, unfinished_join_with, write_marker,
};
use crate::schema::prism_schema;
use crate::types::PrismError;
use rocky_sdk::{
    Access, Configuration, Database, IdentityKey, InvitationCode, Invite, Network, RoutineSealing,
    Schema, SqlValue, SyncMode, params,
};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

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

pub struct PrismClient {
    /// The database, noting what its writes found ([`crate::replica`]).
    pub(crate) db: Arc<crate::replica::Replica>,
    /// Serialises this process's alert writes (webhooks, reconciliation, actions).
    pub(crate) alerts_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's machine event reports (`record_host_event`).
    pub(crate) events_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's writes of assistant conversations.
    pub(crate) assistant_lock: tokio::sync::Mutex<()>,
    /// Serialises this process's memory writes (memories.rs), so the version
    /// a write checks is still the current one when it writes.
    pub(crate) memories_lock: tokio::sync::Mutex<()>,
    /// What this process's probes of the hosts' `/health` found
    /// ([`crate::hosts::HostLiveness`]): kept in memory only, since every
    /// replicated write costs every replica, phones included.
    pub(crate) liveness: std::sync::Mutex<crate::hosts::HostLiveness>,
    /// The requests a runner of this process is launching now
    /// ([`PrismClient::launch_guard`]).
    pub(crate) launching: std::sync::Mutex<std::collections::BTreeSet<String>>,
    /// The status this process's timers share ([`PrismClient::paced_status`]).
    pub(crate) status: crate::paced::Paced<Arc<rocky_sdk::DatabaseStatus>>,
}

/// [`seal_routinely`]'s setting.
static SEALS_ROUTINELY: AtomicBool = AtomicBool::new(true);

/// Whether the replicas this process opens from now on seal their history
/// routinely once they are admins (they do by default). When two admins seal
/// at the same time, one side's seals lose and its replica may have to start
/// again from a seal, so a host can leave them to another admin. Rocky still
/// seals for a schema change and for writes from an earlier key epoch.
pub fn seal_routinely(on: bool) {
    SEALS_ROUTINELY.store(on, Ordering::Relaxed);
}

/// What every replica in `directory` is opened with.
fn configuration(
    directory: &str,
    schema: &Schema,
    network: Option<Network>,
) -> Result<Configuration, PrismError> {
    let mut config = Configuration::new(directory, schema).map_err(storage_err)?;
    if let Some(network) = network {
        config = config.network(network);
    }
    if !SEALS_ROUTINELY.load(Ordering::Relaxed) {
        config = config.routine_sealing(RoutineSealing::Manual);
    }
    Ok(config)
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
        let mut config = configuration(directory, &schema, network)?;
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
        let mut config = configuration(directory, &schema, network)?;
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
            db: Arc::new(crate::replica::Replica::new(db)),
            alerts_lock: tokio::sync::Mutex::new(()),
            events_lock: tokio::sync::Mutex::new(()),
            assistant_lock: tokio::sync::Mutex::new(()),
            memories_lock: tokio::sync::Mutex::new(()),
            liveness: std::sync::Mutex::default(),
            launching: std::sync::Mutex::default(),
            status: crate::paced::Paced::default(),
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

    /// A replica that just joined can't answer `me` until its inviter's
    /// frames arrive (Rocky reads the issuer registry for the admin flag), so
    /// a blocked `me` falls back to this device's contact, which names the
    /// same key without reading any table. Without it, joining with peers
    /// failed whenever the first sync was slow.
    async fn own_node(&self) -> Result<rocky_sdk::PublicKey, PrismError> {
        match self.db.me().await {
            Ok(me) => Ok(me.device.key()),
            Err(err) if matches!(err.kind(), rocky_sdk::ErrorKind::Blocked { .. }) => self
                .db
                .contact()
                .await
                .map(|contact| contact.node)
                .map_err(|_| storage_err(err)),
            Err(err) => Err(storage_err(err)),
        }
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
        self.db.acknowledge_drop(token).await.map_err(storage_err)?;
        self.status.forget();
        Ok(())
    }

    /// Sets how many bytes of history Rocky keeps here before it refuses
    /// writes (64 MiB by default), and returns the limit before. Rocky doesn't
    /// store it: it holds until this client closes.
    #[cfg(any(feature = "history-limit", feature = "test-support"))]
    pub async fn limit_history(&self, bytes: usize) -> Result<usize, PrismError> {
        let before = self.db.retention_limits().await.map_err(storage_err)?;
        let limits = rocky_sdk::inspection::RetentionLimits {
            hard_bytes: bytes,
            ..before
        };
        let set = self.db.set_retention_limits(limits).await;
        set.map_err(storage_err)?;
        Ok(before.hard_bytes)
    }

    /// Gives a client opened without a network one: it syncs from here on.
    #[cfg(any(feature = "history-limit", feature = "test-support"))]
    pub async fn attach(&self, network: Network) -> Result<(), PrismError> {
        self.db.attach(network).await.map_err(storage_err)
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

    /// Closes the database under everyone who holds this client: reads and
    /// writes fail from then on, as they do while Rocky refuses them.
    #[cfg(feature = "test-support")]
    pub async fn refuse_storage(&self) -> Result<(), PrismError> {
        self.db.close().await.map_err(storage_err)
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
        let status = self.rocky_status().await?;
        self.approve_member_checkpoints_from_status(&status).await
    }

    /// Approves member checkpoints using a status snapshot the caller already read.
    pub async fn approve_member_checkpoints_from_status(
        &self,
        status: &rocky_sdk::DatabaseStatus,
    ) -> Result<Vec<String>, PrismError> {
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
        if !approved.is_empty() {
            self.status.forget();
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

    /// Closes the replica for everyone who holds it, once its pending writes
    /// are done; later calls fail.
    pub async fn close(&self) -> Result<(), PrismError> {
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

    /// Rocky's status for whoever asks on a timer, and how old it is. All of
    /// them share one read, and a slow read's result stays in use for a
    /// while ([`crate::paced`]), so watching a replica never keeps it busy.
    pub async fn paced_status(
        &self,
    ) -> Result<(Arc<rocky_sdk::DatabaseStatus>, std::time::Duration), PrismError> {
        self.status
            .get(async { self.rocky_status().await.map(Arc::new) })
            .await
    }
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

    /// `own_node` falls back to the contact while `me` is blocked; both
    /// have to name the same key.
    #[tokio::test(flavor = "multi_thread")]
    async fn the_contact_names_the_node_me_names() {
        let dir = tempfile::tempdir().expect("tempdir");
        let attachment = rocky_tcp::Options::new(std::net::SocketAddr::from(([127, 0, 0, 1], 0)))
            .start()
            .await
            .expect("rocky-tcp on loopback");
        let client = PrismClient::open_or_create(
            dir.path().display().to_string(),
            Some(rocky_sdk::Network::Borrowed(attachment.transport())),
        )
        .await
        .expect("open");
        let me = client.db.me().await.expect("me").device.key();
        let contact = client.db.contact().await.expect("contact").node;
        assert_eq!(me, contact);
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
}
