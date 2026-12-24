//! Worker startup enrollment: opening an existing replica, creating a new
//! database, or joining an existing database via an online invitation code
//! (`PRISM_WORKER_INVITATION(_FILE)`) and adding peers (`PRISM_WORKER_PEERS(_FILE)`).

use crate::auth;
use rocky_prism::{PrismClient, PrismError};
use rocky_sdk::Network;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::Duration;

type Failure = Box<dyn std::error::Error + Send + Sync>;

const USAGE: &str = "usage: prism-worker [link-owner [--catch-up] <owner contact> [peer contact...] | host [check | drain | create] | make-admins <worker url> [person...] [--demote <person>...]]";

/// The marker `link-owner` leaves in [`next_dir`] once the owner approved the link.
const LINKED: &str = "prism-linked";
/// How long `link-owner` waits for the owner's approval: Rocky drops a link
/// request after 5 minutes.
const APPROVAL_WAIT: Duration = Duration::from_secs(5 * 60);
/// How long `link-owner` waits for the new device to import the members.
const IMPORT_WAIT: Duration = Duration::from_secs(2 * 60 * 60);
/// How long `link-owner` waits for the new device to catch up with pod 0's
/// old device and the other workers ([`catch_up`]). Bounded so that if old
/// pod 0 disappears mid-catch-up, the Job exits non-zero and releases
/// `/data/prism-next.lock`, letting a replacement pod 0 start.
const CATCH_UP_WAIT: Duration = Duration::from_secs(5 * 60);
/// The pause between [`catch_up`]'s sync passes.
const CATCH_UP_PAUSE: Duration = Duration::from_secs(2);
/// A replica of a pod other than pod 0 that breaks again within this long of
/// the pod's last automatic set-aside ([`rejoined_marker`]) stays in place:
/// the pod stops with the error instead of setting replicas aside over and
/// over.
const REJOIN_GUARD: Duration = Duration::from_secs(24 * 60 * 60);
/// A pod other than pod 0 sets no replica aside by itself while this many
/// are already set aside next to its data directory
/// (`<data_dir>-old-<unix seconds>`): it stops with an error naming them.
/// Nothing ever deletes a replica set aside; operators and the Rocky team
/// keep some for diagnostics, and clean up by hand.
const MAX_ASIDE: usize = 3;
/// How many times a pod with a broken replica asks pod 0 for an invitation
/// before it stops and leaves the replica in place for the next start.
const REJOIN_ATTEMPTS: u32 = 5;
/// Leave at least 128 MiB free, or a quarter of the current data directory
/// if larger, beyond the estimated size of the staged replica.
const REJOIN_MARGIN: u64 = 128 * 1024 * 1024;
const REJOIN_PREPARING: &str = "preparing";
const REJOIN_READY: &str = "ready";
const REJOIN_ROLLBACK: &str = "rollback";

/// How long a stopping worker or host waits for its replica to close: less
/// than systemd (90 s) and Kubernetes (30 s, with the drain before it) leave.
/// launchd kills a Mac's host after 5 s unless its agent sets `ExitTimeOut`.
const CLOSE_WAIT: Duration = Duration::from_secs(15);

/// Closes the replica of a stopping worker or host, even if a request still
/// holds it, and says so when that fails or takes too long.
pub async fn close(client: &PrismClient) {
    match tokio::time::timeout(CLOSE_WAIT, client.close()).await {
        Ok(Ok(())) => eprintln!("prism-worker: replica closed"),
        Ok(Err(err)) => eprintln!("prism-worker: closing the replica failed: {err}"),
        Err(_) => eprintln!("prism-worker: the replica didn't close within {CLOSE_WAIT:?}"),
    }
}

/// Runs the subcommand in `args` (as from `std::env::args`), if there is one.
pub async fn command(args: &[String]) -> Option<Result<(), Failure>> {
    let args: Vec<&str> = args.iter().skip(1).map(String::as_str).collect();
    let done = match args.as_slice() {
        [] => return None,
        ["help" | "-h" | "--help"] => print(USAGE.into()),
        ["link-owner", "--catch-up", owner, peers @ ..] => catch_up_command(owner, peers).await,
        ["link-owner", owner, peers @ ..] => link_owner_command(owner, peers).await,
        ["host"] => crate::host::main().await,
        ["host", "create"] => crate::host::create_command(&host_data_dir()).await,
        ["host", "check"] => std::process::exit(crate::host::check_command(
            &host_data_dir(),
            chrono::Utc::now().timestamp(),
            &mut std::io::stdout(),
        )),
        ["host", "drain"] => std::process::exit(crate::host::drain_command(
            &host_data_dir(),
            chrono::Utc::now().timestamp(),
            &mut std::io::stdout(),
        )),
        ["make-admins", worker, rest @ ..] => match crate::admin::make_admins_args(rest) {
            Ok((people, demote)) => {
                crate::admin::make_admins_command(worker, &people, &demote).await
            }
            Err(err) => Err(err.into()),
        },
        _ => Err(USAGE.into()),
    };
    Some(done)
}

/// A `prism host`'s data directory (`PRISM_HOST_DATA`).
fn host_data_dir() -> std::path::PathBuf {
    std::env::var("PRISM_HOST_DATA")
        .ok()
        .filter(|d| !d.trim().is_empty())
        .unwrap_or_else(|| crate::host::DEFAULT_DATA_DIR.into())
        .into()
}

/// Where `link-owner` prepares pod 0's next replica: next to the data
/// directory, on the same volume.
pub fn next_dir(data_dir: &str) -> PathBuf {
    PathBuf::from(format!("{}-next", data_dir.trim_end_matches('/')))
}

/// `prism-worker link-owner`: a new owner device for pod 0, linked to the
/// owner's running device at `owner` (its contact) with the person key in
/// `PRISM_WORKER_DATA`, kept in [`next_dir`] until pod 0's next start swaps
/// it in ([`open`]). Runs beside pod 0 (a Job on its volume) while the old
/// replica still serves: it prints the code that `POST /v1/rocky/approve-link`
/// on pod 0 approves, then waits for that approval and for the members
/// (`PRISM_LINK_PEOPLE`, see [`link_owner`]). The `peers` are added to the
/// new replica, so it finds the other workers after the swap, and it waits
/// until it has caught up with pod 0's old device and them ([`catch_up`]).
async fn link_owner_command(owner: &str, peers: &[&str]) -> Result<(), Failure> {
    let data_dir = std::env::var("PRISM_WORKER_DATA").unwrap_or_else(|_| "./local/prism".into());
    let people: Vec<String> = std::env::var("PRISM_LINK_PEOPLE")
        .unwrap_or_default()
        .split([',', ' ', '\n'])
        .filter(|p| !p.is_empty())
        .map(str::to_owned)
        .collect();
    if people.is_empty() {
        return Err("PRISM_LINK_PEOPLE must list every person pod 0's \
                    GET /v1/rocky/members lists"
            .into());
    }
    if peers.is_empty() || peers.iter().any(|p| p.trim().is_empty()) {
        return Err("link-owner needs the other workers' contacts, none of them empty".into());
    }
    let _lock = hold_next(&data_dir)?;
    let next = next_dir(&data_dir);
    if next.join(LINKED).exists() {
        return Err(format!(
            "{} already holds a linked owner device ({LINKED}); refusing to clear it. \
             Run `link-owner --catch-up` to catch up, or remove it by hand to start over.",
            next.display()
        )
        .into());
    }
    // A link cut short can't be resumed (its code is gone): start over.
    if next.exists() {
        std::fs::remove_dir_all(&next)?;
    }
    std::fs::create_dir_all(&next)?;
    let attachment = attach().await?;
    let linked = link_owner(
        &next,
        Path::new(&data_dir),
        owner,
        &people,
        peers,
        Network::Borrowed(attachment.transport()),
    )
    .await;
    attachment.close().await;
    linked?;
    print(format!(
        "linked: {} holds the new owner device, caught up with pod 0 and the other \
         workers; pod 0 swaps it in when it next starts on a Rocky that can't open its \
         old replica",
        next.display()
    ))
}

/// The lock file beside [`next_dir`]. `link-owner` holds it while it has the
/// new replica open, and pod 0 while it starts with one prepared: Rocky
/// doesn't lock a replica directory against a second process, so a pod 0
/// that starts meanwhile (an eviction) waits instead of moving the replica
/// from under it. On the same volume, so on the same node: `flock` holds
/// across the pods.
fn next_lock_path(data_dir: &str) -> PathBuf {
    PathBuf::from(format!("{}-next.lock", data_dir.trim_end_matches('/')))
}

fn open_lock(data_dir: &str) -> Result<std::fs::File, Failure> {
    let path = next_lock_path(data_dir);
    std::fs::create_dir_all(parent_dir(&path))?;
    Ok(std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(path)?)
}

/// `link-owner`'s hold on [`next_lock_path`]; fails at once if pod 0 or
/// another `link-owner` holds it.
fn hold_next(data_dir: &str) -> Result<std::fs::File, Failure> {
    let file = open_lock(data_dir)?;
    match file.try_lock() {
        Ok(()) => Ok(file),
        Err(std::fs::TryLockError::WouldBlock) => Err(format!(
            "{} is held: pod 0 is swapping its new replica in, or another link-owner runs",
            next_lock_path(data_dir).display()
        )
        .into()),
        Err(std::fs::TryLockError::Error(err)) => Err(err.into()),
    }
}

/// Serializes a worker's staged swap with another start or `link-owner`.
async fn wait_for_next(data_dir: &str) -> Result<std::fs::File, Failure> {
    let file = open_lock(data_dir)?;
    match file.try_lock() {
        Ok(()) => return Ok(file),
        Err(std::fs::TryLockError::WouldBlock) => eprintln!(
            "prism-worker: waiting for replica provisioning to release {}",
            next_lock_path(data_dir).display()
        ),
        Err(std::fs::TryLockError::Error(err)) => return Err(err.into()),
    }
    let file = tokio::task::spawn_blocking(move || file.lock().map(|()| file)).await??;
    Ok(file)
}

/// The network `link-owner` syncs over: `PRISM_WORKER_BIND`, advertised as
/// `PRISM_WORKER_ADVERTISE`, as a worker's own.
async fn attach() -> Result<rocky_tcp::Attachment, Failure> {
    let bind: std::net::SocketAddr = std::env::var("PRISM_WORKER_BIND")
        .unwrap_or_else(|_| "0.0.0.0:7411".into())
        .parse()?;
    let mut options = rocky_tcp::Options::new(bind);
    if let Ok(advertise) = std::env::var("PRISM_WORKER_ADVERTISE") {
        options = options.advertise(advertise);
    }
    options.start().await
}

/// `prism-worker link-owner --catch-up`: opens the owner device an earlier
/// `link-owner` prepared in [`next_dir`] (its [`LINKED`] marker there) and
/// runs [`catch_up`] again with pod 0's old device at `owner` and the other
/// workers at `peers`. Run right before pod 0's swap, so the new device also
/// holds what reached pod 0 since the link. It keeps the marker either way.
async fn catch_up_command(owner: &str, peers: &[&str]) -> Result<(), Failure> {
    let data_dir = std::env::var("PRISM_WORKER_DATA").unwrap_or_else(|_| "./local/prism".into());
    if peers.iter().any(|p| p.trim().is_empty()) {
        return Err("link-owner peer contacts must not be empty".into());
    }
    let _lock = hold_next(&data_dir)?;
    let next = next_dir(&data_dir);
    if !next.join(LINKED).exists() {
        return Err(format!(
            "{} holds no linked owner device ({LINKED} is missing): run link-owner first, \
             or pod 0 has swapped it in already",
            next.display()
        )
        .into());
    }
    let attachment = attach().await?;
    let caught_up = catch_up_staged(
        &next,
        owner,
        peers,
        Network::Borrowed(attachment.transport()),
    )
    .await;
    attachment.close().await;
    caught_up?;
    print(format!(
        "caught up: {} holds everything pod 0 holds, and the other workers hold everything \
         it holds",
        next.display()
    ))
}

async fn catch_up_staged(
    next: &Path,
    owner: &str,
    peers: &[&str],
    network: Network,
) -> Result<(), Failure> {
    let client = PrismClient::open_or_create(next.display().to_string(), Some(network)).await?;
    let caught_up = async {
        let nodes = add_workers(&client, owner, peers).await?;
        catch_up(&client, &nodes, CATCH_UP_WAIT).await
    }
    .await;
    client.close().await?;
    caught_up
}

/// Adds pod 0's old device (`owner`) and the other workers (`peers`) as
/// peers and returns their nodes (hex), owner first.
async fn add_workers(
    client: &PrismClient,
    owner: &str,
    peers: &[&str],
) -> Result<Vec<String>, Failure> {
    let mut nodes = Vec::with_capacity(peers.len() + 1);
    for contact in std::iter::once(owner).chain(peers.iter().copied()) {
        let node = client.add_peer(contact).await.map_err(|err| {
            format!("a worker contact was refused ({err}); pod 0 keeps its old replica")
        })?;
        nodes.push(node);
    }
    Ok(nodes)
}

/// Syncs until nothing is left only on pod 0's old device as far as the
/// sync reports show, and the new device has no blockers ([`CatchUp`]):
/// - an exchange with pod 0's old device (`nodes[0]`) that completed, synced
///   every scope and pulled nothing: the new device holds everything the old
///   one holds, its own rows and those other devices synced only to it;
/// - then, in a later pass, an exchange with each other worker (`nodes[1..]`)
///   that completed, synced every scope and pushed nothing: each holds
///   everything the new device holds, so everything pod 0's old device held
///   at its exchange.
///
/// Rows only accumulate, so the order is what makes the chain hold. What
/// reaches pod 0's old device after its exchange is not covered: run this
/// right before pod 0 stops. Fails after `wait` with what each node lacks.
async fn catch_up(client: &PrismClient, nodes: &[String], wait: Duration) -> Result<(), Failure> {
    let deadline = tokio::time::Instant::now() + wait;
    let mut said = tokio::time::Instant::now();
    let mut progress = CatchUp::new(nodes);
    loop {
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() {
            return Err(
                "the new owner device didn't catch up with pod 0 and the other workers before \
                 the deadline. Don't retire pod 0's old replica until you know why."
                    .into(),
            );
        }
        if let Err(err) = client.approve_member_checkpoints().await {
            eprintln!("prism-worker: approving members' checkpoints: {err}");
        }
        let last = match tokio::time::timeout(remaining, client.sync_pass()).await {
            Ok(Ok(pass)) => {
                let blockers = client.rocky_status().await?.blockers().len();
                if progress.record(&pass) && blockers == 0 {
                    eprintln!(
                        "prism-worker: caught up: pod 0's old device had nothing this device \
                         lacks, and the other {} worker(s) have everything it has",
                        nodes.len().saturating_sub(1)
                    );
                    return Ok(());
                }
                format!("{blockers} blocker(s); {}", progress.describe(&pass))
            }
            Ok(Err(err)) => format!("the sync pass failed: {err}"),
            Err(_) => "the sync pass timed out at the catch-up deadline".into(),
        };
        if tokio::time::Instant::now() >= deadline {
            return Err(format!(
                "the new owner device didn't catch up with pod 0 and the other workers: \
                 {last}. Don't retire pod 0's old replica until you know why."
            )
            .into());
        }
        if said.elapsed() >= Duration::from_secs(60) {
            eprintln!("prism-worker: catching up: {last}");
            said = tokio::time::Instant::now();
        }
        tokio::time::sleep(CATCH_UP_PAUSE).await;
    }
}

/// [`catch_up`]'s tally over sync passes. `owner` is the pass whose exchange
/// with pod 0's old device pulled nothing (cleared when a later exchange
/// pulls something: the old device got rows since); `others` the other
/// workers whose exchange in a pass after that one pushed nothing.
struct CatchUp {
    nodes: Vec<String>,
    passes: usize,
    owner: Option<usize>,
    others: std::collections::BTreeSet<String>,
}

impl CatchUp {
    fn new(nodes: &[String]) -> Self {
        Self {
            nodes: nodes.iter().map(|n| n.to_ascii_lowercase()).collect(),
            passes: 0,
            owner: None,
            others: Default::default(),
        }
    }

    /// Records a pass; true once caught up.
    fn record(&mut self, pass: &[rocky_prism::PeerSync]) -> bool {
        self.passes += 1;
        let Some((owner, others)) = self.nodes.split_first() else {
            return true;
        };
        let find = |node: &str| pass.iter().find(|p| p.node.eq_ignore_ascii_case(node));
        // Pod 0's old device holds every scope (the owner's rights), so each
        // must sync. Another worker may refuse a scope it has no rights to
        // (a non-admin and the admins' registry): it never holds that one,
        // and the new owner device does.
        let clean =
            |p: &rocky_prism::PeerSync| p.reconciled && !p.retry_pending && p.unsynced_scopes == 0;
        if let Some(since) = self.owner
            && self.passes > since
        {
            for node in others {
                if find(node).is_some_and(|p| clean(p) && p.pushed == 0) {
                    self.others.insert(node.clone());
                }
            }
        }
        match find(owner) {
            Some(p) if clean(p) && p.pulled == 0 && p.refused_scopes == 0 => {
                if self.owner.is_none() {
                    self.owner = Some(self.passes);
                }
            }
            _ => {
                self.owner = None;
                self.others.clear();
            }
        }
        self.owner.is_some() && others.iter().all(|n| self.others.contains(n))
    }

    /// What the last pass did with each node not caught up yet.
    fn describe(&self, pass: &[rocky_prism::PeerSync]) -> String {
        let waiting: Vec<String> = self
            .nodes
            .iter()
            .enumerate()
            .filter(|(i, n)| {
                if *i == 0 {
                    self.owner.is_none()
                } else {
                    !self.others.contains(*n)
                }
            })
            .map(|(i, n)| {
                let who = if i == 0 {
                    "pod 0's old device"
                } else {
                    "worker"
                };
                let short = &n[..n.len().min(8)];
                match pass.iter().find(|p| p.node.eq_ignore_ascii_case(n)) {
                    None => format!("{who} {short}: not in the pass"),
                    Some(p) => format!(
                        "{who} {short}: reconciled {}, pulled {}, pushed {}, {} scope(s) refused, \
                         {} not synced",
                        p.reconciled, p.pulled, p.pushed, p.refused_scopes, p.unsynced_scopes
                    ),
                }
            })
            .collect();
        format!("waiting for {}", waiting.join("; "))
    }
}

/// Links the new owner device and keeps it until it holds what pod 0's old
/// replica alone holds: the members (Rocky's admin-only registry, written by
/// the admin that answered each invitation). It waits until the device has
/// no blockers and lists every person in `people`, before it learns the
/// other workers (Rocky #88 fixed taking a non-admin's empty answer for a
/// complete registry, and this wait still verifies the roster arrived before
/// the old owner device is retired). Then it learns the other workers and
/// waits until it has caught up with pod 0's old device and them
/// ([`catch_up`]). It leaves the [`LINKED`] marker once linked, whether or
/// not it caught up: a failed catch-up fails the command, and
/// `link-owner --catch-up` checks again.
async fn link_owner(
    next: &Path,
    identity: &Path,
    owner: &str,
    people: &[String],
    peers: &[&str],
    network: Network,
) -> Result<(), Failure> {
    let link =
        PrismClient::link_owner(next.display().to_string(), identity, owner, network).await?;
    print(format!(
        "new owner device {}, code {}: approve it on pod 0 within 5 minutes with\n  \
         POST /v1/rocky/approve-link {{\"device\": \"{}\", \"code\": \"{}\"}}",
        link.device(),
        link.code(),
        link.device(),
        link.code(),
    ))?;
    let client = link.confirm(APPROVAL_WAIT).await?;
    wait_for_members(&client, people).await?;
    let nodes = add_workers(&client, owner, peers).await?;
    eprintln!(
        "prism-worker: linked as node {}, {} peer(s)",
        client.node().await?,
        peers.len()
    );
    let caught_up = catch_up(&client, &nodes, CATCH_UP_WAIT).await;
    client.close().await?;
    // The link stands either way; `link-owner --catch-up` checks it again.
    std::fs::write(next.join(LINKED), "")?;
    caught_up
}

async fn wait_for_members(client: &PrismClient, people: &[String]) -> Result<(), Failure> {
    let deadline = tokio::time::Instant::now() + IMPORT_WAIT;
    let mut said = tokio::time::Instant::now();
    loop {
        // Rocky may refuse these reads while the registry still imports:
        // that counts as not there yet, until the deadline.
        if let Err(err) = client.approve_member_checkpoints().await {
            eprintln!("prism-worker: approving members' checkpoints: {err}");
        }
        let blockers = client.rocky_status().await?.blockers().len();
        let missing: Vec<&String> = match client.members().await {
            Ok(rocky_prism::Members::Listed(members)) => people
                .iter()
                .filter(|p| !members.iter().any(|m| m.person.eq_ignore_ascii_case(p)))
                .collect(),
            Ok(rocky_prism::Members::NotAdmin) | Err(_) => people.iter().collect(),
        };
        if blockers == 0 && missing.is_empty() {
            eprintln!(
                "prism-worker: the new owner device holds all {} members",
                people.len()
            );
            return Ok(());
        }
        if tokio::time::Instant::now() >= deadline {
            return Err(format!(
                "the new owner device still has {blockers} blocker(s) and misses \
                 members {missing:?}; pod 0 keeps its old replica"
            )
            .into());
        }
        if said.elapsed() >= Duration::from_secs(60) {
            eprintln!(
                "prism-worker: importing: {blockers} blocker(s), {} member(s) missing",
                missing.len()
            );
            said = tokio::time::Instant::now();
        }
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
}

fn print(text: String) -> Result<(), Failure> {
    let mut stdout = std::io::stdout().lock();
    writeln!(stdout, "{text}")?;
    stdout.flush()?;
    Ok(())
}

/// Opens the worker's database at `data_dir`: from `PRISM_WORKER_INVITATION`
/// on the first start if configured; otherwise, on a fresh non-zero StatefulSet
/// pod (`PRISM_WORKER_NODE` != `*-0`) with `PRISM_WORKER_PEER_DOMAIN` and
/// `PRISM_EVENT_KEY`, automatically requests an online invitation from pod 0
/// and registers its own contact back; otherwise opens or creates a database
/// in `data_dir`.
///
/// For an unopenable replica, pod 0 can install the owner device `link-owner`
/// prepared. Other pods without a configured invitation stage and verify a
/// replacement from pod 0 before setting the old replica aside. A swap cut
/// short is finished first, and app releases move back once a replica opens.
pub async fn open(data_dir: String, network: Network) -> Result<PrismClient, Failure> {
    open_with_pod_0(
        data_dir,
        network,
        enrollment_from(|key| std::env::var(key).ok()),
        auth::secret,
    )
    .await
}

async fn open_with_pod_0(
    data_dir: String,
    network: Network,
    enrollment: Enrollment,
    secret: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    let _lock = wait_for_next(&data_dir).await?;
    let invitation = secret("PRISM_WORKER_INVITATION");
    let secret = |name: &str| match name {
        "PRISM_WORKER_INVITATION" => invitation.clone(),
        _ => secret(name),
    };
    let data = Path::new(&data_dir);
    let stage = rejoin_stage(&data_dir);
    if let Some(configured) = invitation.as_deref() {
        let staged = invite_stage(&data_dir);
        let staged_replica = staged.join("replica");
        // The configured invitation's replica, or its join Prism started in
        // place and a stop cut short (Rocky may have spent the invitation):
        // opened or resumed in place. What a stop right after installing it
        // left is finished, a staged replica of another invitation and a
        // recovery it supersedes move aside intact, and a staged join Rocky
        // never finished (no replica) goes with the staging.
        if !holds_join_with(&staged_replica, configured)? && holds_join_with(data, configured)? {
            if rocky_prism::enroll::invitation_unknown(data) {
                eprintln!(
                    "prism-worker: replica: {} records no whole invitation digest (empty or cut \
                     short); opening it in place with the configured invitation instead of \
                     re-enrolling on a guess",
                    data.display()
                );
            }
            if staged.try_exists()? {
                set_aside_foreign_stage(data, &staged_replica).await?;
                remove_stage(&staged)?;
            }
            retire_rejoin(data)?;
        } else if staged.try_exists()? || stage.try_exists()? || !is_empty_dir(data)? {
            let client =
                install_configured_invitation(&data_dir, configured, &secret, network).await?;
            finish_swap(data)?;
            report_asides(data);
            restore_android(data)?;
            return Ok(client);
        }
    }
    let can_resume = matches!(enrollment, Enrollment::Follower(_)) && invitation.is_none();
    let resumed = finish_rejoin(&data_dir, network.clone(), can_resume).await?;
    finish_swap(data)?;
    report_asides(data);
    let client = if let Some(client) = resumed {
        client
    } else {
        match open_existing(data_dir.clone(), network.clone(), &enrollment, &secret).await {
            Err(err) if is_unopenable(&err) => {
                recover(data_dir.clone(), network, err, &enrollment, &secret).await
            }
            opened => opened,
        }?
    };
    restore_android(data)?;
    Ok(client)
}

fn configured_invitation_error(err: impl std::fmt::Display) -> Failure {
    format!(
        "{err} Keeping the replica in place because PRISM_WORKER_INVITATION(_FILE) is set. \
         Supply a fresh invitation to re-enroll this worker."
    )
    .into()
}

/// Finishes a swap a stop cut short: the old replica already set aside but
/// the linked one not yet in its place, or its marker still there.
fn finish_swap(data_dir: &Path) -> Result<(), Failure> {
    let next = next_dir(&data_dir.display().to_string());
    if !data_dir.exists() && next.join(LINKED).exists() {
        std::fs::rename(&next, data_dir)?;
    }
    if data_dir.join(LINKED).exists() {
        std::fs::remove_file(data_dir.join(LINKED))?;
    }
    Ok(())
}

/// A replica Rocky won't open and can't repair in place: from an older
/// Rocky, or broken for good (`rocky_prism::is_broken_replica`, typed by
/// Rocky's `ErrorKind`, never by its message).
fn is_unopenable(err: &Failure) -> bool {
    matches!(
        err.downcast_ref::<PrismError>(),
        Some(PrismError::OldReplica(_) | PrismError::BrokenReplica(_))
    )
}

async fn recover(
    data_dir: String,
    network: Network,
    err: Failure,
    enrollment: &Enrollment,
    secret: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    if secret("PRISM_WORKER_INVITATION").is_some() {
        let err = configured_invitation_error(err);
        eprintln!("prism-worker: replica: {err}");
        return Err(err);
    }
    let next = next_dir(&data_dir);
    if next.join(LINKED).exists() {
        // The marker moves along, so a stop in between resumes (finish_swap).
        let aside = set_aside(Path::new(&data_dir))?;
        std::fs::rename(&next, &data_dir)?;
        std::fs::remove_file(Path::new(&data_dir).join(LINKED))?;
        eprintln!(
            "prism-worker: {err}; set it aside in {} and opened the linked owner replica",
            aside.display()
        );
        return open_existing(data_dir, network, enrollment, secret).await;
    }
    let Enrollment::Follower(pod0) = enrollment else {
        eprintln!(
            "prism-worker: replica: keeping it in place, pod 0 never sets its replica aside \
             by itself: {err}"
        );
        return Err(format!(
            "{err} This worker never creates a database in place of it: prepare its new \
             replica in {} with `prism-worker link-owner`.",
            next.display()
        )
        .into());
    };
    let pod0 = pod0
        .as_ref()
        .ok_or_else(|| format!("{err} {}", missing_pod_0_config()))?;
    rejoin(data_dir, network, err, pod0, unix_now()?).await
}

fn unix_now() -> Result<u64, Failure> {
    Ok(std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)?
        .as_secs())
}

/// Where a pod other than pod 0 notes when it last set its replica aside by
/// itself ([`rejoin`]), unix seconds: next to the data directory, so the
/// fresh replica's join never clears it.
fn rejoined_marker(data_dir: &str) -> PathBuf {
    PathBuf::from(format!("{}-rejoined", data_dir.trim_end_matches('/')))
}

/// Stage a replacement only after pod 0 answers. The active replica stays
/// in place until the join completes and the staged replica can reopen.
async fn rejoin(
    data_dir: String,
    network: Network,
    err: Failure,
    pod0: &AutoJoin,
    now: u64,
) -> Result<PrismClient, Failure> {
    let marker = rejoined_marker(&data_dir);
    if let Some(at) = read_timestamp(&marker)?
        && now.saturating_sub(at) < REJOIN_GUARD.as_secs()
    {
        let ago = now.saturating_sub(at) / 60;
        eprintln!(
            "prism-worker: replica: keeping it in place after a recovery attempt {ago} min \
             ago ({}): {err}",
            marker.display()
        );
        return Err(format!(
            "{err} This pod attempted recovery {ago} min ago and is keeping this replica in \
             place. Investigate the failure before removing {} to allow another attempt.",
            marker.display()
        )
        .into());
    }
    let data = Path::new(&data_dir);
    let earlier = asides(data)?;
    if earlier.len() >= MAX_ASIDE {
        let names: Vec<String> = earlier.iter().map(|a| a.display().to_string()).collect();
        eprintln!(
            "prism-worker: replica: keeping it in place, {} replicas are set aside already \
             (at most {MAX_ASIDE}): {}: {err}",
            earlier.len(),
            names.join(", ")
        );
        return Err(format!(
            "{err} {} replicas are set aside already, at most {MAX_ASIDE}, so this one stays in \
             place: delete the ones nobody needs by hand ({}), and the next start sets this \
             one aside and joins again.",
            earlier.len(),
            names.join(", ")
        )
        .into());
    }
    let check_space = || {
        check_rejoin_space(data).map_err(|space| {
            eprintln!("prism-worker: replica: keeping it in place: {space}; {err}");
            format!("{err} {space}")
        })
    };
    check_space()?;
    let http = pod_0_http()?;
    let invited = match request_invitation(&http, pod0, REJOIN_ATTEMPTS).await {
        Ok(invited) => invited,
        Err(unanswered) => {
            eprintln!(
                "prism-worker: replica: keeping it in place, pod 0 isn't answering \
                 ({unanswered}); the next start tries again: {err}"
            );
            return Err(format!(
                "{err} Pod 0 isn't answering ({unanswered}), so the replica stays in place; \
                 the next start tries again."
            )
            .into());
        }
    };
    check_space()?;
    let stage = rejoin_stage(&data_dir);
    std::fs::create_dir(&stage)?;
    eprintln!(
        "prism-worker: replica: staging a replacement in {}: {err}",
        stage.display()
    );
    let prepared = async {
        write_synced(&stage.join(REJOIN_PREPARING), b"1")?;
        sync_directory(parent_dir(&stage))?;
        let replacement = stage.join("replica");
        let replacement_dir = replacement.display().to_string();
        join_pod_0(
            replacement_dir.clone(),
            network.clone(),
            pod0,
            &http,
            invited,
        )
        .await?
        .close()
        .await?;
        PrismClient::open_or_create(replacement_dir, None)
            .await?
            .close()
            .await?;
        sync_directory(&replacement)?;
        write_synced(
            &stage.join(REJOIN_READY),
            unix_now()?.to_string().as_bytes(),
        )?;
        Ok::<(), Failure>(())
    }
    .await;
    if let Err(join) = prepared {
        eprintln!("prism-worker: replica: keeping it in place, staging failed: {join}");
        remove_stage(&stage).map_err(|cleanup| {
            format!(
                "{err} Staging failed ({join}); could not remove {}: {cleanup}",
                stage.display()
            )
        })?;
        return Err(format!("{err} Could not stage a replacement from pod 0: {join}").into());
    }
    finish_rejoin(&data_dir, network, true)
        .await?
        .ok_or_else(|| "the staged replica disappeared before the swap".into())
}

fn rejoin_stage(data_dir: &str) -> PathBuf {
    PathBuf::from(format!("{}-rejoin", data_dir.trim_end_matches('/')))
}

fn invite_stage(data_dir: &str) -> PathBuf {
    PathBuf::from(format!("{}-invite", data_dir.trim_end_matches('/')))
}

/// The first `<data_dir>-old-<unix seconds>` from now on that nothing uses.
fn free_aside_path(data: &Path) -> Result<PathBuf, Failure> {
    let mut since = unix_now()?;
    loop {
        let aside = aside_path(data, since);
        match aside.symlink_metadata() {
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(aside),
            Err(err) => return Err(err.into()),
            Ok(_) => since = since.saturating_add(1),
        }
    }
}

/// A recovery a configured invitation supersedes moves aside intact: its
/// staging directory, journal and any replacement replica in it. Never
/// deleted, like every replica set aside. A rename of what is already on
/// the volume adds no disk, so it may pass [`MAX_ASIDE`]; that is logged.
fn retire_rejoin(data: &Path) -> Result<(), Failure> {
    let journal = rejoin_stage(&data.display().to_string());
    if !journal.try_exists()? {
        return Ok(());
    }
    let archive = free_aside_path(data)?;
    rename_synced(&journal, &archive)?;
    eprintln!(
        "prism-worker: replica: the configured invitation supersedes the recovery staged in {}; \
         moved it aside intact to {}",
        journal.display(),
        archive.display()
    );
    warn_past_max_aside(data);
    Ok(())
}

/// Logs when more than [`MAX_ASIDE`] replicas are set aside, after moving
/// aside what was already on the volume (no disk added).
fn warn_past_max_aside(data: &Path) {
    if let Ok(asides) = asides(data)
        && asides.len() > MAX_ASIDE
    {
        let names: Vec<String> = asides.iter().map(|a| a.display().to_string()).collect();
        eprintln!(
            "prism-worker: replica: {} replicas are set aside, more than {MAX_ASIDE}; delete the \
             ones nobody needs by hand: {}",
            asides.len(),
            names.join(", ")
        );
    }
}

/// Whether `replica` holds `invitation`'s join, finished or cut short, or
/// may hold it: a join whose invitation digest is empty or cut short
/// ([`rocky_prism::enroll::invitation_unknown`]) is opened or resumed in
/// place with it, never set aside or joined over on a guess.
fn holds_join_with(replica: &Path, invitation: &str) -> Result<bool, Failure> {
    Ok(!is_empty_dir(replica)?
        && (rocky_prism::enroll::matches_invitation(replica, invitation)?
            || rocky_prism::enroll::unfinished_join_with(replica, invitation)
            || rocky_prism::enroll::invitation_unknown(replica)))
}

/// Whether `replica` is only a join Rocky never finished, so it holds no
/// replica: Rocky's join intent (`identity.join.json`) is there and Rocky,
/// asked to open it, says `JoinUnfinished` (its error kind, never its
/// message). A join Rocky finished but whose intent a stop left behind
/// (between saving its settings and removing the intent) opens, and is a
/// replica; so is anything Rocky fails to open for another reason.
async fn only_unfinished_join(replica: &Path) -> Result<bool, Failure> {
    if !rocky_prism::enroll::rocky_join_unfinished(replica) {
        return Ok(false);
    }
    match PrismClient::open_or_create(replica.display().to_string(), None).await {
        Ok(client) => {
            client.close().await?;
            Ok(false)
        }
        Err(PrismError::JoinUnfinished(_)) => Ok(true),
        Err(err) => {
            eprintln!(
                "prism-worker: replica: {} holds Rocky's join intent but won't open ({err}); \
                 keeping it as a replica",
                replica.display()
            );
            Ok(false)
        }
    }
}

/// A join staged in [`invite_stage`] for another invitation than the
/// configured one, once the configured invitation's replica is in place:
/// a replica moves aside intact. A join Rocky never finished
/// ([`only_unfinished_join`]) is no replica; it stays for the caller to
/// remove with the staging.
async fn set_aside_foreign_stage(data: &Path, staged_replica: &Path) -> Result<(), Failure> {
    if is_empty_dir(staged_replica)? {
        return Ok(());
    }
    if only_unfinished_join(staged_replica).await? {
        eprintln!(
            "prism-worker: replica: {} holds only a join with another invitation that Rocky \
             never finished, no replica; removing it with the staging",
            staged_replica.display()
        );
        return Ok(());
    }
    move_stage_aside(data, staged_replica)
}

/// Moves a staged replica of another invitation to a free
/// `<data_dir>-old-<unix seconds>`, intact.
fn move_stage_aside(data: &Path, staged_replica: &Path) -> Result<(), Failure> {
    let aside = free_aside_path(data)?;
    rename_synced(staged_replica, &aside)?;
    eprintln!(
        "prism-worker: replica: {} holds a join with another invitation than the configured \
         one; moved it aside intact to {}",
        staged_replica.display(),
        aside.display()
    );
    warn_past_max_aside(data);
    Ok(())
}

/// Stages and verifies a configured invitation in a separate directory
/// ([`invite_stage`]) while the active replica and any recovery in progress
/// stay where they are. A staged replica of another invitation moves aside
/// first; one that only looked unfinished (Rocky's intent left behind) is
/// found when the join opens it, moved aside, and the join runs again. Only
/// once the staged join has reopened do the recovery (journal and
/// replacement included) and the active replica move aside, never deleted,
/// and the staged replica into place. Everything this sets aside is counted
/// against [`MAX_ASIDE`] before anything moves. A failed join keeps its
/// staging so the next start resumes it, and a stop at any point resumes
/// from the staged replica.
async fn install_configured_invitation(
    data_dir: &str,
    invitation: &str,
    secret: &impl Fn(&str) -> Option<String>,
    network: Network,
) -> Result<PrismClient, Failure> {
    let data = Path::new(data_dir);
    let stage = invite_stage(data_dir);
    let replacement = stage.join("replica");
    let replacement_dir = replacement.display().to_string();
    // A staged join that Rocky finished for another invitation looks like an
    // unfinished one while Rocky's join intent is still there (a stop
    // between saving its settings and removing the intent). Opening it there
    // records its invitation; it then moves aside and the configured join
    // runs again, in the same start.
    let mut retried = false;
    loop {
        // A join Rocky never finished holds no replica; the configured join
        // resumes over it in place, as Rocky replaces another invitation's
        // unfinished join itself. Any other staged join of another invitation
        // is a replica that moves aside, and counts against the limit.
        let foreign = !is_empty_dir(&replacement)?
            && !holds_join_with(&replacement, invitation)?
            && !rocky_prism::enroll::rocky_join_unfinished(&replacement);
        let recovering = rejoin_stage(data_dir).try_exists()?;
        let moving =
            usize::from(!is_empty_dir(data)?) + usize::from(recovering) + usize::from(foreign);
        let earlier = asides(data)?;
        if earlier.len() + moving > MAX_ASIDE {
            let names: Vec<String> = earlier.iter().map(|a| a.display().to_string()).collect();
            let why = format!(
                "{} replicas are set aside already and installing the configured invitation's \
                 replica would set {moving} more aside (at most {MAX_ASIDE}); keeping every \
                 replica in place: delete the ones nobody needs by hand ({})",
                earlier.len(),
                names.join(", ")
            );
            eprintln!("prism-worker: replica: {why}");
            return Err(why.into());
        }
        if foreign {
            move_stage_aside(data, &replacement)?;
        }
        std::fs::create_dir_all(&stage)?;
        sync_directory(parent_dir(&stage))?;
        eprintln!(
            "prism-worker: replica: joining with the configured invitation in {}; {} stays in \
             place until that join is verified",
            replacement.display(),
            data.display()
        );
        let prepared = async {
            PrismClient::join_invited(&replacement_dir, invitation, Some(network.clone()))
                .await?
                .close()
                .await?;
            sync_directory(&stage)?;
            match rocky_prism::enroll::invitation_recorded(&replacement) {
                recorded if recorded.is(invitation) => {}
                rocky_prism::enroll::Recorded::Digest(_) if !retried => return Ok(false),
                _ => {
                    return Err(format!(
                        "{} holds a join with another invitation; keeping every replica directory",
                        replacement.display()
                    )
                    .into());
                }
            }
            PrismClient::open_or_create(replacement_dir.clone(), None)
                .await?
                .close()
                .await?;
            sync_directory(&replacement)?;
            sync_directory(&stage)?;
            Ok::<bool, Failure>(true)
        }
        .await;
        match prepared {
            Ok(true) => break,
            Ok(false) => {
                eprintln!(
                    "prism-worker: replica: {} holds a finished join with another invitation; \
                     moving it aside and joining with the configured invitation again",
                    replacement.display()
                );
                retried = true;
            }
            Err(err) => {
                eprintln!(
                    "prism-worker: replica: keeping every replica in place, the configured \
                     invitation's join in {} isn't verified; the next start resumes it: {err}",
                    replacement.display()
                );
                return Err(err);
            }
        }
    }
    retire_rejoin(data)?;
    if data.try_exists()? {
        if is_empty_dir(data)? {
            std::fs::remove_dir(data)?;
        } else {
            let aside = free_aside_path(data)?;
            move_aside(data, &aside)?;
            eprintln!(
                "prism-worker: replica: set the replica the configured invitation replaces \
                 aside in {}",
                aside.display()
            );
        }
    }
    rename_synced(&replacement, data)?;
    remove_stage(&stage)?;
    eprintln!(
        "prism-worker: replica: installed the configured invitation's replica in {}",
        data.display()
    );
    let peers: Vec<String> = secret("PRISM_WORKER_PEERS")
        .map(|list| list.split_whitespace().map(str::to_owned).collect())
        .unwrap_or_default();
    let client = PrismClient::open_or_create(data_dir.to_owned(), Some(network)).await?;
    let added = add_configured_peers(&client, peers).await;
    eprintln!(
        "prism-worker: joined as node {}, {added} peer(s)",
        client.node().await?
    );
    Ok(client)
}

fn has_only_preparing_tmp(stage: &Path) -> std::io::Result<bool> {
    let tmp_name = format!("{REJOIN_PREPARING}.tmp");
    let mut entries = std::fs::read_dir(stage)?;
    let Some(first) = entries.next().transpose()? else {
        return Ok(false);
    };
    if entries.next().transpose()?.is_some() {
        return Ok(false);
    }
    Ok(first.file_name() == tmp_name.as_str() && first.file_type()?.is_file())
}

fn parent_dir(path: &Path) -> &Path {
    path.parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or(Path::new("."))
}

fn sync_directory(path: &Path) -> std::io::Result<()> {
    std::fs::File::open(path)?.sync_all()
}

/// Persist a rename's directory entries, including the source directory
/// when moving a replica between its staging container and the data volume.
fn rename_synced(from: &Path, to: &Path) -> std::io::Result<()> {
    std::fs::rename(from, to)?;
    let destination = parent_dir(to);
    sync_directory(destination)?;
    let source = parent_dir(from);
    if source != destination {
        sync_directory(source)?;
    }
    Ok(())
}

fn write_synced(path: &Path, contents: &[u8]) -> std::io::Result<()> {
    let mut temp = path.as_os_str().to_os_string();
    temp.push(".tmp");
    let temp = PathBuf::from(temp);
    let mut file = std::fs::File::create(&temp)?;
    file.write_all(contents)?;
    file.sync_all()?;
    rename_synced(&temp, path)
}

fn remove_stage(stage: &Path) -> std::io::Result<()> {
    std::fs::remove_dir_all(stage)?;
    sync_directory(parent_dir(stage))
}

fn read_timestamp(path: &Path) -> Result<Option<u64>, Failure> {
    match std::fs::read_to_string(path) {
        Ok(text) => text.trim().parse().map(Some).map_err(|_| {
            format!(
                "Invalid replica recovery timestamp at {}; keeping all replica directories",
                path.display()
            )
            .into()
        }),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(err) => Err(format!(
            "Could not read {}: {err}; keeping all replica directories",
            path.display()
        )
        .into()),
    }
}

fn aside_path(data_dir: &Path, since: u64) -> PathBuf {
    PathBuf::from(format!(
        "{}-old-{since}",
        data_dir.display().to_string().trim_end_matches('/')
    ))
}

fn move_aside(data: &Path, aside: &Path) -> Result<(), Failure> {
    match aside.symlink_metadata() {
        Ok(_) => {
            return Err(format!(
                "{} is already in use; keeping the replica in place",
                aside.display()
            )
            .into());
        }
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
        Err(err) => return Err(err.into()),
    }
    Ok(rename_synced(data, aside)?)
}

/// Moves the data directory to `<data_dir>-old-<unix seconds>` and returns it.
fn set_aside(data_dir: &Path) -> Result<PathBuf, Failure> {
    let aside = aside_path(data_dir, unix_now()?);
    move_aside(data_dir, &aside)?;
    Ok(aside)
}

/// With `ready` present the replacement has been joined, reopened, and
/// closed. The ready timestamp names the archive so either rename can be
/// resumed. Moving `ready` to `rollback` records the opposite direction
/// before restoring the original. The caller holds the provisioning lock.
async fn finish_rejoin(
    data_dir: &str,
    network: Network,
    can_resume: bool,
) -> Result<Option<PrismClient>, Failure> {
    let stage = rejoin_stage(data_dir);
    if !stage.try_exists()? {
        return Ok(None);
    }
    let ready = stage.join(REJOIN_READY);
    let rollback = stage.join(REJOIN_ROLLBACK);
    let data = Path::new(data_dir);
    let replacement = stage.join("replica");
    let ready_at = read_timestamp(&ready)?;
    let rollback_at = read_timestamp(&rollback)?;
    if ready_at.is_some() && rollback_at.is_some() {
        return Err(format!(
            "Conflicting recovery markers at {}; keeping all replica directories",
            stage.display()
        )
        .into());
    }
    if let Some(at) = rollback_at {
        let aside = aside_path(data, at);
        rollback_rejoin(data, &aside, &replacement, &rollback)?;
        return Ok(None);
    }
    let preparing = stage.join(REJOIN_PREPARING);
    let preparing_exists = match std::fs::read(&preparing) {
        Ok(contents) if contents == b"1" => true,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => false,
        _ => {
            return Err(format!(
                "Invalid replica preparation marker at {}; keeping all replica directories",
                preparing.display()
            )
            .into());
        }
    };
    let Some(at) = ready_at else {
        if !data.is_dir()
            || (!preparing_exists && !is_empty_dir(&stage)? && !has_only_preparing_tmp(&stage)?)
        {
            return Err(format!(
                "Missing replica recovery journal at {}; keeping all replica directories",
                stage.display()
            )
            .into());
        }
        remove_stage(&stage)?;
        eprintln!(
            "prism-worker: replica: discarded interrupted staging in {}",
            stage.display()
        );
        return Ok(None);
    };

    // A restart may find the ready record just after publication. Ensure it
    // and its containing directory are durable before any replica moves.
    std::fs::File::open(&ready)?.sync_all()?;
    if preparing_exists {
        std::fs::remove_file(preparing)?;
    }
    sync_directory(&stage)?;
    sync_directory(parent_dir(&stage))?;
    let aside = aside_path(data, at);
    let has_replacement = replacement.try_exists()?;
    if !can_resume {
        rename_synced(&ready, &rollback)?;
        rollback_rejoin(data, &aside, &replacement, &rollback)?;
        return Ok(None);
    }
    if has_replacement && data.try_exists()? {
        move_aside(data, &aside)?;
    }
    if !aside.is_dir() {
        return Err(format!(
            "Replica swap has no original at {}; investigate before starting",
            aside.display()
        )
        .into());
    }
    let installed = async {
        if has_replacement {
            rename_synced(&replacement, data)?;
        }
        if !rocky_prism::enroll::joined_by_invitation(data) {
            return Err("The staged replica has no completed invitation".into());
        }
        let client = PrismClient::open_or_create(data_dir.into(), Some(network)).await?;
        let record_swap = || -> Result<(), Failure> {
            write_synced(
                &rejoined_marker(data_dir),
                unix_now()?.to_string().as_bytes(),
            )?;
            Ok(())
        };
        if let Err(err) = record_swap() {
            client.close().await?;
            return Err(err);
        }
        Ok(client)
    }
    .await;
    match installed {
        Ok(client) => {
            // The guard is durable before retiring the journal. Startup
            // can now recognize any empty staging directory left behind.
            std::fs::remove_file(&ready)?;
            sync_directory(&stage)?;
            if let Err(err) = remove_stage(&stage) {
                eprintln!(
                    "prism-worker: replica: could not remove {}: {err}",
                    stage.display()
                );
            }
            eprintln!(
                "prism-worker: replica: installed the replacement and kept the old replica in {}; \
                 run prism-worker make-admins if this worker should be an admin",
                aside.display()
            );
            Ok(Some(client))
        }
        Err(err) => {
            rename_synced(&ready, &rollback)?;
            rollback_rejoin(data, &aside, &replacement, &rollback)?;
            Err(err)
        }
    }
}

fn rollback_rejoin(
    data: &Path,
    aside: &Path,
    replacement: &Path,
    marker: &Path,
) -> Result<(), Failure> {
    if aside.try_exists()? {
        if data.try_exists()? {
            if replacement.try_exists()? {
                return Err(format!(
                    "Conflicting replica paths during rollback at {}",
                    data.display()
                )
                .into());
            }
            rename_synced(data, replacement)?;
        }
        rename_synced(aside, data)?;
    } else if !data.is_dir() {
        return Err(format!(
            "Cannot find the original replica at {} or {}; keeping all replica directories",
            data.display(),
            aside.display()
        )
        .into());
    }
    // Always fsync the volume directory before deleting the replacement or
    // retiring the rollback record, even when a previous run already moved
    // the original back into place.
    sync_directory(parent_dir(data))?;
    let stage = marker.parent().expect("marker is in staging directory");
    if replacement.try_exists()? {
        std::fs::remove_dir_all(replacement)?;
        sync_directory(stage)?;
    }
    std::fs::remove_file(marker)?;
    sync_directory(stage)?;
    remove_stage(stage)?;
    eprintln!(
        "prism-worker: replica: kept the original replica at {} after an interrupted or failed swap",
        data.display()
    );
    Ok(())
}

/// The replicas set aside next to `data_dir` ([`set_aside`]), newest first.
fn asides(data_dir: &Path) -> Result<Vec<PathBuf>, Failure> {
    let (Some(parent), Some(name)) = (data_dir.parent(), data_dir.file_name()) else {
        return Ok(Vec::new());
    };
    let parent = if parent.as_os_str().is_empty() {
        Path::new(".")
    } else {
        parent
    };
    if !parent.exists() {
        return Ok(Vec::new());
    }
    let prefix = format!("{}-old-", name.to_string_lossy());
    let mut found: Vec<(u64, PathBuf)> = std::fs::read_dir(parent)?
        .filter_map(Result::ok)
        .filter_map(|e| {
            let since: u64 = e
                .file_name()
                .to_str()?
                .strip_prefix(&prefix)?
                .parse()
                .ok()?;
            e.file_type().ok()?.is_dir().then_some((since, e.path()))
        })
        .collect();
    found.sort_by(|a, b| b.cmp(a));
    Ok(found.into_iter().map(|(_, path)| path).collect())
}

/// The app releases (`android/`) aren't part of the replica: without them,
/// they move back from the newest replica set aside that has them.
fn restore_android(data_dir: &Path) -> Result<(), Failure> {
    let to = data_dir.join("android");
    if to.exists() {
        return Ok(());
    }
    if let Some(aside) = asides(data_dir)?
        .into_iter()
        .find(|aside| aside.join("android").is_dir())
    {
        std::fs::rename(aside.join("android"), to)?;
    }
    Ok(())
}

/// Logical bytes under `path`. Counting sparse files at their full length
/// leaves room for the replacement even if Rocky writes them densely.
fn dir_size(path: &Path) -> std::io::Result<u64> {
    let mut bytes = 0u64;
    for entry in std::fs::read_dir(path)? {
        let entry = entry?;
        let kind = entry.file_type()?;
        let len = if kind.is_dir() {
            dir_size(&entry.path())?
        } else if kind.is_file() {
            entry.metadata()?.len()
        } else {
            0
        };
        bytes = bytes.saturating_add(len);
    }
    Ok(bytes)
}

fn available_bytes(dir: &Path) -> std::io::Result<u128> {
    use std::os::fd::AsRawFd;
    let dir = std::fs::File::open(dir)?;
    let mut stats = std::mem::MaybeUninit::<libc::statvfs>::uninit();
    // fstatvfs initializes the output on success. The descriptor stays open.
    let stats = unsafe {
        if libc::fstatvfs(dir.as_raw_fd(), stats.as_mut_ptr()) != 0 {
            return Err(std::io::Error::last_os_error());
        }
        stats.assume_init()
    };
    Ok(u128::from(stats.f_bavail) * u128::from(stats.f_frsize))
}

fn check_rejoin_space(data: &Path) -> Result<(), Failure> {
    let parent = parent_dir(data);
    let size = dir_size(data)?;
    let margin = REJOIN_MARGIN.max(size.div_ceil(4));
    let required = u128::from(size) + u128::from(margin);
    let available = available_bytes(parent)?;
    if available < required {
        return Err(format!(
            "Insufficient disk space to stage a replica at {} ({} MiB available, {} MiB required).",
            parent.display(),
            available / (1 << 20),
            required.div_ceil(1 << 20)
        )
        .into());
    }
    Ok(())
}

/// What [`report_asides`] logs: how many replicas are set aside next to
/// `data_dir`, how large they are together, and which; `None` for none.
fn asides_report(data_dir: &Path) -> Option<String> {
    let asides = asides(data_dir).ok().filter(|a| !a.is_empty())?;
    let bytes: u64 = asides.iter().filter_map(|a| dir_size(a).ok()).sum();
    let names: Vec<String> = asides.iter().map(|a| a.display().to_string()).collect();
    Some(format!(
        "prism-worker: replica: {} replica(s) set aside next to {}, {} MiB together (at most \
         {MAX_ASIDE} before a pod stops setting more aside; delete by hand): {}",
        asides.len(),
        data_dir.display(),
        bytes.div_ceil(1 << 20),
        names.join(", ")
    ))
}

/// Logs the replicas set aside on every start, so they are never forgotten.
fn report_asides(data_dir: &Path) {
    if let Some(report) = asides_report(data_dir) {
        eprintln!("{report}");
    }
}

async fn open_existing(
    data_dir: String,
    network: Network,
    enrollment: &Enrollment,
    secret: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    if let Enrollment::Follower(pod0) = enrollment
        && secret("PRISM_WORKER_INVITATION").is_none()
    {
        if !is_empty_dir(Path::new(&data_dir))? {
            match open_from(data_dir.clone(), network.clone(), &secret).await {
                Err(err)
                    if matches!(
                        err.downcast_ref::<PrismError>(),
                        Some(PrismError::JoinUnfinished(_))
                    ) => {}
                opened => return opened,
            }
        }
        return auto_join(
            data_dir,
            network,
            pod0.as_ref().ok_or_else(missing_pod_0_config)?,
        )
        .await;
    }
    open_from(data_dir, network, secret).await
}

fn is_empty_dir(path: &Path) -> std::io::Result<bool> {
    match std::fs::read_dir(path) {
        Ok(mut entries) => Ok(entries.next().transpose()?.is_none()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(true),
        Err(err) => Err(err),
    }
}

/// How a pod other than pod 0 reaches pod 0 to join it.
struct AutoJoin {
    /// Pod 0's HTTP port: `/v1/rocky/invite` and `/v1/rocky/peers`.
    bootstrap_url: String,
    /// This pod's name (`prism-worker-<n>`), its invitation label.
    node_name: String,
    /// The admin token, from `PRISM_EVENT_KEY`.
    token: String,
}

enum Enrollment {
    Standalone,
    /// The ordinal identifies a follower even without credentials for a new join.
    Follower(Option<AutoJoin>),
}

fn enrollment_from(env: impl Fn(&str) -> Option<String>) -> Enrollment {
    let Some(node) = env("PRISM_WORKER_NODE") else {
        return Enrollment::Standalone;
    };
    let Some((prefix, ordinal)) = node.rsplit_once('-') else {
        return Enrollment::Standalone;
    };
    if !ordinal.parse::<u32>().is_ok_and(|ordinal| ordinal > 0) {
        return Enrollment::Standalone;
    }
    Enrollment::Follower(auto_join_config(&env, prefix, &node))
}

fn auto_join_config(
    env: impl Fn(&str) -> Option<String>,
    prefix: &str,
    node: &str,
) -> Option<AutoJoin> {
    let peer_domain = env("PRISM_WORKER_PEER_DOMAIN")?;
    if peer_domain.is_empty() {
        return None;
    }
    let key = auth::secret_from("PRISM_EVENT_KEY", &env)?;
    let token = auth::admin_token(key.as_bytes())?;
    Some(AutoJoin {
        bootstrap_url: format!("http://{prefix}-0.{peer_domain}:8080"),
        node_name: node.to_owned(),
        token,
    })
}

fn missing_pod_0_config() -> Failure {
    "A new follower join needs PRISM_WORKER_PEER_DOMAIN and a valid PRISM_EVENT_KEY(_FILE).".into()
}

fn pod_0_http() -> Result<reqwest::Client, Failure> {
    Ok(reqwest::Client::builder()
        .timeout(Duration::from_secs(15))
        .build()?)
}

/// Asks pod 0 for an invitation (`POST /v1/rocky/invite`), up to `attempts`
/// times 2 seconds apart. Returns the invitation and pod 0's contact.
async fn request_invitation(
    http: &reqwest::Client,
    pod0: &AutoJoin,
    attempts: u32,
) -> Result<(String, String), Failure> {
    let invite_url = format!("{}/v1/rocky/invite", pod0.bootstrap_url);
    let mut last_err = String::new();
    for attempt in 1..=attempts {
        match http
            .post(&invite_url)
            .bearer_auth(&pod0.token)
            .json(&serde_json::json!({ "name": pod0.node_name }))
            .send()
            .await
        {
            Ok(resp) if resp.status().is_success() => {
                let body: serde_json::Value = resp.json().await?;
                let invitation = body["invitation"]
                    .as_str()
                    .ok_or("missing invitation in /v1/rocky/invite response")?
                    .to_string();
                let contact = body["contact"]
                    .as_str()
                    .ok_or("missing contact in /v1/rocky/invite response")?
                    .to_string();
                return Ok((invitation, contact));
            }
            Ok(resp) => last_err = format!("HTTP {}", resp.status()),
            Err(err) => last_err = err.to_string(),
        }
        eprintln!(
            "prism-worker: waiting for {invite_url} (attempt {attempt}/{attempts}): {last_err}"
        );
        if attempt < attempts {
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    }
    Err(format!("could not obtain Rocky invitation from {invite_url}: {last_err}").into())
}

async fn auto_join(
    data_dir: String,
    network: Network,
    pod0: &AutoJoin,
) -> Result<PrismClient, Failure> {
    let http = pod_0_http()?;
    let invited = request_invitation(&http, pod0, 30).await?;
    join_pod_0(data_dir, network, pod0, &http, invited).await
}

/// Joins pod 0 with its invitation and registers this pod's contact.
async fn join_pod_0(
    data_dir: String,
    network: Network,
    pod0: &AutoJoin,
    http: &reqwest::Client,
    (invitation, bootstrap_contact): (String, String),
) -> Result<PrismClient, Failure> {
    let client = PrismClient::join_invited(&data_dir, &invitation, Some(network)).await?;
    let added = client.add_peers(vec![bootstrap_contact]).await?;
    let my_contact = client.contact().await?;
    let peers_url = format!("{}/v1/rocky/peers", pod0.bootstrap_url);
    if let Err(err) = http
        .post(&peers_url)
        .bearer_auth(&pod0.token)
        .json(&serde_json::json!({ "peers": [my_contact] }))
        .send()
        .await
    {
        eprintln!("prism-worker: could not register contact with {peers_url}: {err}");
    }
    eprintln!(
        "prism-worker: auto-joined {} as node {}, {added} peer(s)",
        pod0.bootstrap_url,
        client.node().await?
    );
    Ok(client)
}

/// Adds the configured peer contacts one by one, skipping (and logging) one
/// this Rocky can't read, so a stale entry in `PRISM_WORKER_PEERS` never
/// keeps a worker from starting. Rocky keeps the peers it already knows
/// across restarts. On 2026-11-27, `PEERS` still held contacts from before the
/// Rocky beta.4 upgrade (contact version 3), and every restarted worker
/// crash-looped on "unsupported contact version". An app's old contact
/// (route `tcp://127.0.0.1:9`) is skipped: the apps only dial.
pub(crate) async fn add_configured_peers(client: &PrismClient, peers: Vec<String>) -> u32 {
    let mut added = 0;
    for (i, contact) in peers.into_iter().enumerate() {
        // A phone's or a Mac's old contact: the apps dial the workers and
        // hosts, and need no entry here.
        if rocky_prism::enroll::is_legacy_app_contact(&contact) {
            eprintln!(
                "prism-worker: skipping configured peer {i}: an app's old dial-only contact \
                 ({}); the apps dial, drop it from PRISM_WORKER_PEERS",
                rocky_prism::enroll::LEGACY_APP_ROUTE
            );
            continue;
        }
        match client.add_peers(vec![contact]).await {
            Ok(n) => added += n,
            Err(err) => eprintln!("prism-worker: skipping configured peer {i}: {err}"),
        }
    }
    added
}

pub(crate) async fn open_from(
    data_dir: String,
    network: Network,
    secret: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    let peers: Vec<String> = secret("PRISM_WORKER_PEERS")
        .map(|list| list.split_whitespace().map(str::to_owned).collect())
        .unwrap_or_default();
    let Some(invitation) = secret("PRISM_WORKER_INVITATION") else {
        let client = PrismClient::open_or_create(data_dir, Some(network)).await?;
        if !peers.is_empty() {
            let added = add_configured_peers(&client, peers).await;
            eprintln!(
                "prism-worker: opened as node {}, {added} peer(s)",
                client.node().await?
            );
        }
        return Ok(client);
    };
    let (client, added) =
        PrismClient::open_invited_with_peers(data_dir, invitation, Some(network), peers).await?;
    eprintln!(
        "prism-worker: joined as node {}, {added} peer(s)",
        client.node().await?
    );
    Ok(client)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    fn env(vars: BTreeMap<&'static str, String>) -> impl Fn(&str) -> Option<String> {
        move |key| vars.get(key).cloned()
    }

    async fn loopback() -> Network {
        let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("rocky-tcp on loopback");
        Network::Borrowed(attachment.transport())
    }

    #[tokio::test]
    async fn a_replica_still_in_use_closes_and_opens_again() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().display().to_string();
        let client = std::sync::Arc::new(
            open_from(data.clone(), loopback().await, env(BTreeMap::new()))
                .await
                .expect("open"),
        );
        // The status check holds the replica until the process ends.
        let mut background = tokio::task::JoinSet::new();
        background.spawn(crate::rocky_status::watch(
            std::sync::Arc::clone(&client),
            data.clone().into(),
            Duration::from_millis(20),
        ));
        tokio::time::sleep(Duration::from_millis(100)).await;

        close(&client).await;

        client.ping().await.expect_err("closed for every holder");
        // The directory's lock is free only after a real close.
        let again = open_from(data, loopback().await, env(BTreeMap::new()))
            .await
            .expect("opens again");
        again.close().await.expect("close");
    }

    #[tokio::test]
    async fn invite_and_join_from_the_environment() {
        let dir = tempfile::tempdir().expect("tempdir");
        let creator_dir = dir.path().join("creator").display().to_string();
        let creator = open_from(creator_dir, loopback().await, env(BTreeMap::new()))
            .await
            .expect("creator");
        let invitation = creator
            .invite(Some("prism-worker-1"))
            .await
            .expect("invite");
        let contact = creator.contact().await.expect("contact");

        let joiner_dir = dir.path().join("joiner").display().to_string();
        assert!(is_empty_dir(Path::new(&joiner_dir)).expect("empty"));
        let start = |data: String| {
            let vars = BTreeMap::from([
                ("PRISM_WORKER_INVITATION", invitation.clone()),
                ("PRISM_WORKER_PEERS", contact.clone()),
            ]);
            async move { open_from(data, loopback().await, env(vars)).await }
        };
        let first = start(joiner_dir.clone()).await.expect("first start");
        let node = first.node().await.expect("node");
        first.close().await.expect("close");
        assert!(
            rocky_prism::enroll::joined_by_invitation(Path::new(&joiner_dir)),
            "a finished join keeps its replica"
        );
        let second = start(joiner_dir).await.expect("second start");
        assert_eq!(second.node().await.expect("node"), node);
        second.close().await.expect("close");
        creator.close().await.expect("close");
    }

    fn old_replica() -> Failure {
        Box::new(PrismError::OldReplica("an older Rocky's replica".into()))
    }

    #[tokio::test]
    async fn pod_0_never_replaces_an_old_replica_without_a_linked_one() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        std::fs::create_dir_all(&data).expect("mkdir");
        std::fs::write(data.join("rocky.sqlite"), "old").expect("write");
        let err = recover(
            data.display().to_string(),
            loopback().await,
            old_replica(),
            &Enrollment::Standalone,
            |_| None,
        )
        .await
        .err()
        .expect("refused");
        assert!(err.to_string().contains("link-owner"), "{err}");
        assert_eq!(
            std::fs::read(data.join("rocky.sqlite")).expect("kept"),
            b"old"
        );
        assert_eq!(std::fs::read_dir(dir.path()).expect("ls").count(), 1);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn pod_0_swaps_in_the_owner_device_link_owner_prepared() {
        let dir = tempfile::tempdir().expect("tempdir");
        let owner_dir = dir.path().join("owner");
        let owner = open_from(
            owner_dir.display().to_string(),
            loopback().await,
            env(BTreeMap::new()),
        )
        .await
        .expect("owner");
        let contact = owner.contact().await.expect("contact");
        // A worker that joined through the owner: only the owner's replica
        // holds its member row.
        let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let (worker, _) = PrismClient::open_invited_with_peers(
            dir.path().join("worker").display().to_string(),
            invitation,
            Some(loopback().await),
            vec![contact.clone()],
        )
        .await
        .expect("worker joins");
        let people = |members| match members {
            rocky_prism::Members::Listed(members) => {
                let mut people: Vec<String> = members.into_iter().map(|m| m.person).collect();
                people.sort();
                people
            }
            rocky_prism::Members::NotAdmin => panic!("not an admin"),
        };
        let expected = people(owner.members().await.expect("members"));
        assert_eq!(expected.len(), 2);
        // Pod 0's old replica, with the app releases beside it.
        let data = dir.path().join("prism");
        std::fs::create_dir_all(data.join("android")).expect("mkdir");
        std::fs::write(data.join("rocky.sqlite"), "old").expect("write");
        std::fs::write(data.join("android").join("1.apk"), "apk").expect("write");

        let next = next_dir(&data.display().to_string());
        std::fs::create_dir_all(&next).expect("mkdir");
        let worker_contact = worker.contact().await.expect("contact");
        let linking = {
            let (next, owner_dir, network) = (next.clone(), owner_dir.clone(), loopback().await);
            let (expected, contact, worker_contact) =
                (expected.clone(), contact.clone(), worker_contact.clone());
            tokio::spawn(async move {
                link_owner(
                    &next,
                    &owner_dir,
                    &contact,
                    &expected,
                    &[worker_contact.as_str()],
                    network,
                )
                .await
                .map_err(|e| e.to_string())
            })
        };
        let deadline = std::time::Instant::now() + Duration::from_secs(60);
        let request = loop {
            let requests = owner.link_requests().await.expect("link requests");
            if let Some(request) = requests.into_iter().next() {
                break request;
            }
            assert!(std::time::Instant::now() < deadline, "no link request");
            tokio::time::sleep(Duration::from_millis(200)).await;
        };
        owner
            .approve_link(&request.device, &request.code)
            .await
            .expect("approve");
        linking.await.expect("join").expect("linked");
        assert!(next.join(LINKED).exists());
        // A row that reaches the old owner device after the link (written
        // there here; in the incident, synced in from another device): the
        // catch-up right before the swap brings it to the new device.
        put_marker(&owner, "after-the-link").await;
        catch_up_staged(
            &next,
            &contact,
            &[worker_contact.as_str()],
            loopback().await,
        )
        .await
        .expect("caught up");
        assert!(next.join(LINKED).exists(), "the catch-up keeps the marker");
        // The old owner device is gone before pod 0 starts again.
        worker.close().await.expect("close");
        owner.close().await.expect("close");

        let pod0 = recover(
            data.display().to_string(),
            loopback().await,
            old_replica(),
            &Enrollment::Standalone,
            |_| None,
        )
        .await
        .expect("swapped in");
        restore_android(&data).expect("android back");
        assert_eq!(pod0.node().await.expect("node"), request.device);
        assert_eq!(people(pod0.members().await.expect("members")), expected);
        assert!(
            has_marker(&pod0, "after-the-link").await,
            "the swapped-in device holds what the old one got after the link"
        );
        assert!(!next.exists());
        assert!(!data.join(LINKED).exists());
        assert_eq!(
            std::fs::read(data.join("android").join("1.apk")).expect("kept"),
            b"apk"
        );
        let aside: Vec<_> = std::fs::read_dir(dir.path())
            .expect("ls")
            .filter_map(Result::ok)
            .filter(|e| e.file_name().to_string_lossy().starts_with("prism-old-"))
            .collect();
        assert_eq!(aside.len(), 1);
        assert_eq!(
            std::fs::read(aside[0].path().join("rocky.sqlite")).expect("old"),
            b"old"
        );
        pod0.close().await.expect("close");
    }

    /// A replicated row to watch for: a setting named after `id`.
    async fn put_marker(client: &PrismClient, id: &str) {
        client
            .set_setting(&format!("sync-probe:{id}"), id, 0)
            .await
            .expect("put marker");
    }

    /// Whether `client` holds the marker `id` within a minute (a read refused
    /// for a moment, as while credentials renew, counts as no).
    async fn has_marker(client: &PrismClient, id: &str) -> bool {
        let deadline = std::time::Instant::now() + Duration::from_secs(60);
        loop {
            match client.get_setting(&format!("sync-probe:{id}")).await {
                Ok(Some(_)) => return true,
                Ok(None) | Err(PrismError::Unavailable(_)) => {}
                Err(err) => panic!("marker: {err}"),
            }
            if std::time::Instant::now() >= deadline {
                return false;
            }
            tokio::time::sleep(Duration::from_millis(200)).await;
        }
    }

    fn peer(node: &str, reconciled: bool, pulled: u64, pushed: u64) -> rocky_prism::PeerSync {
        rocky_prism::PeerSync {
            node: node.into(),
            reconciled,
            retry_pending: false,
            pulled,
            pushed,
            refused_scopes: 0,
            unsynced_scopes: 0,
        }
    }

    #[test]
    fn catching_up_needs_pod_0_to_hold_nothing_new_and_then_the_others_to_lack_nothing() {
        let nodes = ["aa".to_string(), "bb".into(), "cc".into()];
        let mut tally = CatchUp::new(&nodes);
        // The others' clean exchanges count only after pod 0's.
        assert!(!tally.record(&[peer("bb", true, 0, 0), peer("cc", true, 0, 0)]));
        assert!(!tally.record(&[
            peer("aa", true, 0, 0),
            peer("bb", true, 0, 0),
            peer("cc", true, 0, 0)
        ]));
        // Pulling from the other workers is fine (they took writes); pushing
        // to one means it lacked something.
        assert!(!tally.record(&[
            peer("aa", true, 0, 3),
            peer("bb", true, 5, 0),
            peer("cc", true, 0, 1)
        ]));
        // Pod 0's old device got something new: start over.
        assert!(!tally.record(&[
            peer("aa", true, 2, 0),
            peer("bb", true, 0, 0),
            peer("cc", true, 0, 0)
        ]));
        assert!(!tally.record(&[peer("aa", true, 0, 0)]));
        // A missing or failed owner exchange clears the earlier owner result.
        assert!(!tally.record(&[peer("bb", true, 0, 0), peer("cc", true, 0, 0)]));
        assert!(!tally.record(&[peer("aa", true, 0, 0)]));
        // A skipped (not reconciled), retry_pending, or partly synced exchange proves nothing.
        assert!(!tally.record(&[
            peer("aa", true, 0, 0),
            peer("bb", false, 0, 0),
            peer("cc", true, 0, 0)
        ]));
        let mut retry = peer("bb", true, 0, 0);
        retry.retry_pending = true;
        assert!(!tally.record(&[peer("aa", true, 0, 0), retry]));
        let mut partial = peer("bb", true, 0, 0);
        partial.unsynced_scopes = 1;
        assert!(!tally.record(&[peer("aa", true, 0, 0), partial]));
        // A worker may refuse a scope it has no rights to; pod 0's old
        // device may not.
        let mut refusing = peer("BB", true, 0, 0);
        refusing.refused_scopes = 2;
        assert!(tally.record(&[peer("aa", true, 0, 0), refusing]));
        let mut owner_refusing = peer("aa", true, 0, 0);
        owner_refusing.refused_scopes = 1;
        let mut again = CatchUp::new(&nodes);
        again.record(&[owner_refusing]);
        assert!(!again.record(&[peer("bb", true, 0, 0), peer("cc", true, 0, 0)]));
        // Catch-up with no peers succeeds as soon as pod 0's old device is clean.
        let mut owner_only = CatchUp::new(&["aa".to_string()]);
        assert!(owner_only.record(&[peer("aa", true, 0, 0)]));
        assert!(tally.describe(&[]).ends_with("waiting for "));

        let mut fresh = CatchUp::new(&nodes);
        fresh.record(&[]);
        assert_eq!(
            fresh.describe(&[peer("bb", false, 0, 0)]),
            "waiting for pod 0's old device aa: not in the pass; \
             worker bb: reconciled false, pulled 0, pushed 0, 0 scope(s) refused, 0 not synced; \
             worker cc: not in the pass"
        );
    }

    #[tokio::test]
    async fn a_start_waits_for_the_provisioning_lock_even_when_all_replica_paths_are_absent() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("nested/prism");
        let data_dir = data.display().to_string();
        let held = hold_next(&data_dir).expect("another process starting, no replica paths yet");
        assert!(
            hold_next(&data_dir).is_err(),
            "a second link-owner is refused"
        );
        let (entered, started) = tokio::sync::oneshot::channel();
        let starting = {
            let data_dir = data_dir.clone();
            tokio::spawn(async move {
                entered.send(()).expect("signal");
                open_with_pod_0(data_dir, loopback().await, Enrollment::Standalone, |_| None).await
            })
        };
        started.await.expect("startup reached");
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert!(
            !starting.is_finished(),
            "startup waits before inspecting the volume"
        );
        assert!(!data.exists());
        assert!(!next_dir(&data_dir).exists());
        assert!(!rejoin_stage(&data_dir).exists());
        drop(held);
        starting
            .await
            .expect("join")
            .expect("opened")
            .close()
            .await
            .expect("close");
        assert!(
            hold_next(&data_dir).is_ok(),
            "released once the worker starts"
        );
    }

    #[test]
    fn a_swap_cut_short_is_finished_on_the_next_start() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let next = next_dir(&data.display().to_string());
        // Stopped after the old replica was set aside, before the rename.
        std::fs::create_dir_all(dir.path().join("prism-old-5").join("android")).expect("mkdir");
        std::fs::create_dir_all(&next).expect("mkdir");
        std::fs::write(next.join("rocky.sqlite"), "linked").expect("write");
        std::fs::write(next.join(LINKED), "").expect("write");
        finish_swap(&data).expect("finished");
        assert_eq!(
            std::fs::read(data.join("rocky.sqlite")).expect("read"),
            b"linked"
        );
        assert!(!data.join(LINKED).exists());
        assert!(!next.exists());
        // Stopped after the rename, before the marker went.
        std::fs::write(data.join(LINKED), "").expect("write");
        finish_swap(&data).expect("finished");
        assert!(!data.join(LINKED).exists());
        restore_android(&data).expect("android back");
        assert!(data.join("android").is_dir());
    }

    #[test]
    fn the_app_releases_come_back_from_the_newest_replica_set_aside() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        for (since, apk) in [(5, "older"), (12, "newer")] {
            let android = dir
                .path()
                .join(format!("prism-old-{since}"))
                .join("android");
            std::fs::create_dir_all(&android).expect("mkdir");
            std::fs::write(android.join("1.apk"), apk).expect("write");
        }
        // A join that failed after the set-aside leaves the directory empty;
        // the next start's join fills it, then the releases move back.
        std::fs::create_dir_all(&data).expect("mkdir");
        restore_android(&data).expect("android back");
        assert_eq!(
            std::fs::read(data.join("android").join("1.apk")).expect("read"),
            b"newer"
        );
        restore_android(&data).expect("nothing to do");
        assert!(dir.path().join("prism-old-5").join("android").is_dir());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_join_cut_short_asks_for_a_new_invitation() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        std::fs::create_dir(&data).expect("directory");
        // Startup was interrupted between persisting the joiner's identity
        // and recording a Rocky enrollment intent.
        let identity = rocky_sdk::IdentityKey::generate().phrase();
        std::fs::write(data.join("prism-identity.key"), &identity).expect("identity");
        let pod0 = serve_pod_0(&dir.path().join("pod0")).await;
        let joined = open_with_pod_0(
            data.display().to_string(),
            loopback().await,
            Enrollment::Follower(Some(pod0)),
            |_| None,
        )
        .await
        .expect("join resumed");
        assert_eq!(
            std::fs::read_to_string(data.join("prism-identity.key")).expect("identity"),
            identity
        );
        assert!(rocky_prism::enroll::joined_by_invitation(&data));
        joined.close().await.expect("close");
    }

    #[tokio::test]
    async fn a_stale_peer_contact_does_not_stop_the_worker() {
        let dir = tempfile::tempdir().expect("tempdir");
        let other = open_from(
            dir.path().join("other").display().to_string(),
            loopback().await,
            env(BTreeMap::new()),
        )
        .await
        .expect("other");
        let contact = other.contact().await.expect("contact");
        // A contact as minted before Rocky beta.4 (version 3).
        let stale = format!(
            "rocky://peer/{}",
            data_encoding::BASE64URL_NOPAD.encode(br#"{"v":3,"node":"00","routes":[]}"#)
        );
        let vars = BTreeMap::from([("PRISM_WORKER_PEERS", format!("{stale}\n{contact}"))]);
        let worker = open_from(
            dir.path().join("worker").display().to_string(),
            loopback().await,
            env(vars),
        )
        .await
        .expect("a stale contact is skipped");
        worker.close().await.expect("close");
        other.close().await.expect("close");
    }

    /// An app's contact from before the apps only dialed (route
    /// `tcp://127.0.0.1:9`) in `PRISM_WORKER_PEERS` is not added.
    #[tokio::test]
    async fn an_apps_old_dial_only_contact_is_not_added() {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0 = open_from(
            dir.path().join("pod0").display().to_string(),
            loopback().await,
            env(BTreeMap::new()),
        )
        .await
        .expect("pod0");
        let old_app = rocky_tcp::Options::new(std::net::SocketAddr::from(([127, 0, 0, 1], 0)))
            .advertise(rocky_prism::enroll::LEGACY_APP_ROUTE)
            .start()
            .await
            .expect("old app attachment");
        let app = PrismClient::open_invited(
            dir.path().join("app").display().to_string(),
            pod0.invite(Some("david-pixel")).await.expect("invite app"),
            Some(Network::Borrowed(old_app.transport())),
        )
        .await
        .expect("app");
        let app_contact = app.contact().await.expect("app contact");
        assert!(rocky_prism::enroll::is_legacy_app_contact(&app_contact));
        let vars = BTreeMap::from([(
            "PRISM_WORKER_INVITATION",
            pod0.invite(Some("prism-worker-1")).await.expect("invite"),
        )]);
        let worker = open_from(
            dir.path().join("worker").display().to_string(),
            loopback().await,
            env(vars),
        )
        .await
        .expect("worker");
        // (Rocky may still learn the app from pod 0 on its own: what it
        // learns is not the configuration's doing.)
        assert_eq!(
            add_configured_peers(&worker, vec![app_contact.clone()]).await,
            0,
            "the app's old contact is skipped"
        );
        assert_eq!(
            worker
                .add_peers(vec![app_contact])
                .await
                .expect("add_peers"),
            0,
            "add_peers skips it too"
        );
        assert_eq!(
            add_configured_peers(&worker, vec![pod0.contact().await.expect("contact")]).await,
            1,
            "a reachable contact is still added"
        );
        for client in [worker, app, pod0] {
            client.close().await.expect("close");
        }
        old_app.close().await;
    }

    /// The classification Rocky's coming kind gets
    /// (`rocky_prism::is_broken_replica`, Rocky's `ReplicaDiverged`),
    /// injected: these tests drive the rest of the path with it.
    fn broken_replica() -> Failure {
        Box::new(PrismError::BrokenReplica(
            "identity ledger or summary differs from its history".into(),
        ))
    }

    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    async fn serve_http(app: axum::Router) -> AutoJoin {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        AutoJoin {
            bootstrap_url: format!("http://{addr}"),
            node_name: "prism-worker-1".into(),
            token: crate::auth::admin_token(KEY).expect("token"),
        }
    }

    async fn serve_pod_0(dir: &Path) -> AutoJoin {
        let client = std::sync::Arc::new(
            open_from(dir.display().to_string(), loopback().await, |_| None)
                .await
                .expect("pod 0"),
        );
        let state = crate::http::AppState::new(client, Some(KEY.to_vec()))
            .with_node("prism-worker-0")
            .with_data_dir(dir.to_path_buf());
        serve_http(crate::http::router(state)).await
    }

    /// A pod 0 nobody answers for: a loopback port just closed.
    async fn unreachable_pod_0() -> AutoJoin {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind");
        let url = format!("http://{}", listener.local_addr().expect("addr"));
        drop(listener);
        AutoJoin {
            bootstrap_url: url,
            node_name: "prism-worker-1".into(),
            token: crate::auth::admin_token(KEY).expect("token"),
        }
    }

    /// A replica with these files in `data`, and nothing next to it.
    fn replica(data: &Path) {
        std::fs::create_dir_all(data).expect("mkdir");
        std::fs::write(data.join("rocky.sqlite"), "broken").expect("write");
    }

    fn untouched(data: &Path) {
        assert_eq!(
            std::fs::read(data.join("rocky.sqlite")).expect("kept"),
            b"broken"
        );
        assert!(
            asides(data).expect("asides").is_empty(),
            "nothing set aside"
        );
        assert!(
            !rejoined_marker(&data.display().to_string()).exists(),
            "no rejoin noted"
        );
        assert!(!rejoin_stage(&data.display().to_string()).exists());
    }

    #[test]
    fn only_a_pod_other_than_pod_0_joins_pod_0() {
        let vars = |node: &str| {
            BTreeMap::from([
                ("PRISM_WORKER_NODE", node.to_string()),
                (
                    "PRISM_WORKER_PEER_DOMAIN",
                    "prism-worker.ns.svc".to_string(),
                ),
                (
                    "PRISM_EVENT_KEY",
                    String::from_utf8(KEY.to_vec()).expect("utf-8"),
                ),
            ])
        };
        assert!(matches!(
            enrollment_from(env(vars("prism-worker-0"))),
            Enrollment::Standalone
        ));
        let Enrollment::Follower(Some(pod2)) = enrollment_from(env(vars("prism-worker-2"))) else {
            panic!("pod 2 joins");
        };
        let mut missing_key = vars("prism-worker-2");
        missing_key.remove("PRISM_EVENT_KEY");
        assert!(matches!(
            enrollment_from(env(missing_key)),
            Enrollment::Follower(None)
        ));
        assert_eq!(
            pod2.bootstrap_url,
            "http://prism-worker-0.prism-worker.ns.svc:8080"
        );
        assert_eq!(pod2.node_name, "prism-worker-2");
    }

    #[test]
    fn only_old_and_broken_replicas_are_set_aside() {
        assert!(is_unopenable(&old_replica()));
        assert!(is_unopenable(&broken_replica()));
        for other in [
            PrismError::Storage("I/O: disk full".into()),
            PrismError::Unavailable("busy".into()),
        ] {
            assert!(!is_unopenable(&(Box::new(other) as Failure)));
        }
    }

    #[tokio::test]
    async fn pod_0_never_sets_a_broken_replica_aside() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        let err = recover(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &Enrollment::Standalone,
            |_| None,
        )
        .await
        .err()
        .expect("refused");
        assert!(err.to_string().contains("link-owner"), "{err}");
        untouched(&data);
    }

    #[tokio::test]
    async fn a_broken_replica_stays_in_place_while_pod_0_does_not_answer() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        for unopenable in [broken_replica(), old_replica()] {
            let err = recover(
                data.display().to_string(),
                loopback().await,
                unopenable,
                &Enrollment::Follower(Some(unreachable_pod_0().await)),
                |_| None,
            )
            .await
            .err()
            .expect("refused");
            assert!(err.to_string().contains("Pod 0 isn't answering"), "{err}");
            untouched(&data);
        }
    }

    #[tokio::test]
    async fn a_replica_that_breaks_again_soon_after_a_rejoin_stays_in_place() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        let marker = rejoined_marker(&data.display().to_string());
        let now = 1_800_000_000;
        // The last automatic rejoin was an hour ago: kept in place, before
        // pod 0 is even asked.
        std::fs::write(&marker, (now - 60 * 60).to_string()).expect("write");
        let err = rejoin(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &unreachable_pod_0().await,
            now,
        )
        .await
        .err()
        .expect("refused");
        assert!(err.to_string().contains("60 min ago"), "{err}");
        assert!(
            err.to_string().contains(&marker.display().to_string()),
            "{err}"
        );
        assert_eq!(
            std::fs::read(data.join("rocky.sqlite")).expect("kept"),
            b"broken"
        );
        assert!(asides(&data).expect("asides").is_empty());
        assert_eq!(
            std::fs::read_to_string(&marker).expect("marker"),
            (now - 60 * 60).to_string(),
            "the marker is left as it was"
        );
        // A day later the guard has lapsed: it asks pod 0 again (which
        // doesn't answer here, so the replica still stays).
        std::fs::write(&marker, (now - REJOIN_GUARD.as_secs()).to_string()).expect("write");
        let err = rejoin(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &unreachable_pod_0().await,
            now,
        )
        .await
        .err()
        .expect("refused");
        assert!(err.to_string().contains("Pod 0 isn't answering"), "{err}");
        assert!(asides(&data).expect("asides").is_empty());
    }

    #[tokio::test]
    async fn no_replica_is_set_aside_past_the_limit_and_none_is_ever_deleted() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        assert_eq!(asides_report(&data), None, "nothing to report");
        for since in 1..=MAX_ASIDE {
            let aside = dir.path().join(format!("prism-old-{since}"));
            std::fs::create_dir_all(aside.join("android")).expect("mkdir");
            std::fs::write(aside.join("rocky.sqlite"), vec![0u8; 1 << 20]).expect("write");
        }
        // Not replicas set aside: not counted.
        std::fs::create_dir_all(dir.path().join("prism-next")).expect("mkdir");
        std::fs::create_dir_all(dir.path().join("prism-old-notes")).expect("mkdir");
        let report = asides_report(&data).expect("reported on start");
        assert!(
            report.contains(&format!("{MAX_ASIDE} replica(s) set aside")),
            "{report}"
        );
        assert!(
            report.contains(&format!("{MAX_ASIDE} MiB together")),
            "{report}"
        );
        assert!(report.contains("prism-old-1"), "{report}");

        // Checked before pod 0 is even asked.
        let err = rejoin(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &unreachable_pod_0().await,
            1_800_000_000,
        )
        .await
        .err()
        .expect("refused");
        for since in 1..=MAX_ASIDE {
            let aside = dir.path().join(format!("prism-old-{since}"));
            assert!(
                err.to_string().contains(&aside.display().to_string()),
                "names {}: {err}",
                aside.display()
            );
            assert!(aside.join("rocky.sqlite").is_file(), "never deleted");
        }
        untouched_but_for_asides(&data, MAX_ASIDE);
    }

    /// `data` as [`replica`] left it, nothing new set aside next to it.
    fn untouched_but_for_asides(data: &Path, earlier: usize) {
        assert_eq!(
            std::fs::read(data.join("rocky.sqlite")).expect("kept"),
            b"broken"
        );
        assert_eq!(asides(data).expect("asides").len(), earlier);
        assert!(!rejoined_marker(&data.display().to_string()).exists());
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_follower_installs_the_replacement_and_keeps_its_old_replica() {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0 = serve_pod_0(&dir.path().join("pod0")).await;
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let first = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Standalone,
            |_| None,
        )
        .await
        .expect("first replica");
        let old_node = first.node().await.expect("node");
        first.close().await.expect("close");
        std::fs::create_dir_all(data.join("android")).expect("mkdir");
        std::fs::write(data.join("android/1.apk"), "apk").expect("write");
        let kept = dir.path().join("prism-old-1");
        replica(&kept);

        let rejoined = recover(
            data_dir.clone(),
            loopback().await,
            broken_replica(),
            &Enrollment::Follower(Some(pod0)),
            |_| None,
        )
        .await
        .expect("joined again");
        let replacement_node = rejoined.node().await.expect("node");
        assert_ne!(replacement_node, old_node);
        assert!(!rejoined.admin_status().await.expect("standing").admin);
        rejoined.close().await.expect("close");

        let restarted = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |_| None,
        )
        .await
        .expect("restart");
        assert_eq!(restarted.node().await.expect("node"), replacement_node);
        assert!(rejoined_marker(&data_dir).is_file());
        assert!(!rejoin_stage(&data_dir).exists());
        let archives = asides(&data).expect("asides");
        assert_eq!(archives.len(), 2);
        let old = PrismClient::open_or_create(archives[0].display().to_string(), None)
            .await
            .expect("preserved replica");
        assert_eq!(old.node().await.expect("node"), old_node);
        assert_eq!(
            std::fs::read(kept.join("rocky.sqlite")).expect("kept"),
            b"broken"
        );
        assert_eq!(
            std::fs::read(data.join("android/1.apk")).expect("apk"),
            b"apk"
        );
        old.close().await.expect("close");
        restarted.close().await.expect("close");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn an_http_invitation_with_a_dead_rocky_route_leaves_the_replica_in_place() {
        let dir = tempfile::tempdir().expect("tempdir");
        let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("Rocky route");
        let pod0 = PrismClient::open_or_create(
            dir.path().join("pod0").display().to_string(),
            Some(Network::Borrowed(attachment.transport())),
        )
        .await
        .expect("pod 0");
        let invitation = pod0.invite(Some("prism-worker-1")).await.expect("invite");
        let contact = pod0.contact().await.expect("contact");
        pod0.close().await.expect("close");
        attachment.close().await;
        let app = axum::Router::new().route(
            "/v1/rocky/invite",
            axum::routing::post(move || async move {
                axum::Json(serde_json::json!({"invitation": invitation, "contact": contact}))
            }),
        );
        let pod0 = serve_http(app).await;
        let data = dir.path().join("prism");
        replica(&data);
        let err = recover(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &Enrollment::Follower(Some(pod0)),
            |_| None,
        )
        .await
        .err()
        .expect("Rocky join failed");
        assert!(
            err.to_string().contains("Could not stage a replacement"),
            "{err}"
        );
        untouched(&data);
    }

    #[tokio::test]
    async fn insufficient_disk_space_refuses_recovery_before_asking_pod_0() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        // Sparse, so this models a full-volume replica without filling the disk.
        let available = available_bytes(dir.path()).expect("available space");
        let sparse = std::fs::File::create(data.join("sparse")).expect("sparse file");
        sparse
            .set_len(available.try_into().expect("fits in u64"))
            .expect("length");
        let err = recover(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &Enrollment::Follower(Some(unreachable_pod_0().await)),
            |_| None,
        )
        .await
        .err()
        .expect("disk budget refusal");
        assert!(err.to_string().contains("Insufficient disk space"), "{err}");
        untouched(&data);
    }

    #[tokio::test]
    async fn recovery_rechecks_disk_space_after_receiving_an_invitation() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        replica(&data);
        check_rejoin_space(&data).expect("initial budget");
        let available = available_bytes(dir.path()).expect("available space");
        let footprint = data.join("grew-while-waiting");
        let app = axum::Router::new().route(
            "/v1/rocky/invite",
            axum::routing::post(move || async move {
                std::fs::File::create(footprint)
                    .expect("sparse file")
                    .set_len(available.try_into().expect("fits in u64"))
                    .expect("length");
                axum::Json(serde_json::json!({"invitation": "unused", "contact": "unused"}))
            }),
        );
        let err = recover(
            data.display().to_string(),
            loopback().await,
            broken_replica(),
            &Enrollment::Follower(Some(serve_http(app).await)),
            |_| None,
        )
        .await
        .err()
        .expect("disk budget refusal after receiving the invitation");
        assert!(data.join("grew-while-waiting").exists(), "pod 0 was called");
        assert!(err.to_string().contains("Insufficient disk space"), "{err}");
        untouched(&data);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_verified_replacement_finishes_installing_without_invitation_credentials() {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0 = serve_pod_0(&dir.path().join("pod0")).await;
        for step in 0..3 {
            let data = dir.path().join(format!("prism-{step}"));
            let data_dir = data.display().to_string();
            replica(&data);
            let stage = rejoin_stage(&data_dir);
            let replacement = stage.join("replica");
            let joined = auto_join(replacement.display().to_string(), loopback().await, &pod0)
                .await
                .expect("staged join");
            let node = joined.node().await.expect("replacement node");
            joined.close().await.expect("close");
            let at = 1_800_000_000u64;
            write_synced(&stage.join(REJOIN_READY), at.to_string().as_bytes()).expect("ready");
            let aside = aside_path(&data, at);
            if step >= 1 {
                move_aside(&data, &aside).expect("first rename");
            }
            if step >= 2 {
                rename_synced(&replacement, &data).expect("second rename");
            }
            let resumed_at = unix_now().expect("now");
            let restarted = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                enrollment_from(env(BTreeMap::from([(
                    "PRISM_WORKER_NODE",
                    "prism-worker-1".into(),
                )]))),
                |_| None,
            )
            .await
            .expect("resume the swap without a new invitation");
            assert_eq!(restarted.node().await.expect("node"), node);
            assert_eq!(
                std::fs::read(aside.join("rocky.sqlite")).expect("kept"),
                b"broken"
            );
            assert!(!stage.exists());
            let guarded_at = std::fs::read_to_string(rejoined_marker(&data_dir))
                .expect("guard")
                .parse::<u64>()
                .expect("timestamp");
            assert!(guarded_at >= resumed_at);
            restarted.close().await.expect("close");
        }
    }

    #[tokio::test]
    async fn a_missing_or_invalid_swap_journal_keeps_every_replica() {
        let dir = tempfile::tempdir().expect("tempdir");
        for (case, journal) in [None, Some(""), Some("corrupt")].into_iter().enumerate() {
            let data = dir.path().join(format!("prism-{case}"));
            let data_dir = data.display().to_string();
            let aside = aside_path(&data, 1_800_000_000);
            replica(&aside);
            let stage = rejoin_stage(&data_dir);
            let replacement = stage.join("replica");
            replica(&replacement);
            if let Some(journal) = journal {
                std::fs::write(stage.join(REJOIN_READY), journal).expect("damaged journal");
            }
            let err = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                Enrollment::Follower(None),
                |_| None,
            )
            .await
            .err()
            .expect("do not start ordinary provisioning");
            assert!(
                err.to_string().contains("keeping all replica directories"),
                "{err}"
            );
            assert!(!data.exists());
            assert_eq!(
                std::fs::read(aside.join("rocky.sqlite")).expect("original"),
                b"broken"
            );
            assert_eq!(
                std::fs::read(replacement.join("rocky.sqlite")).expect("replacement"),
                b"broken"
            );
            assert!(!rejoined_marker(&data_dir).exists());
        }
    }

    #[tokio::test]
    async fn an_install_that_cannot_reopen_puts_the_original_back() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        replica(&data);
        let stage = rejoin_stage(&data_dir);
        let replacement = stage.join("replica");
        std::fs::create_dir_all(&replacement).expect("stage");
        std::fs::write(replacement.join("prism-invitation.sha256"), "digest").expect("joined");
        std::fs::write(replacement.join("prism-identity.key"), "broken key").expect("broken");
        std::fs::write(stage.join(REJOIN_READY), "1800000000").expect("ready");
        let err = finish_rejoin(&data_dir, loopback().await, true)
            .await
            .err()
            .expect("reopen failed");
        assert!(err.to_string().contains("invalid identity key"), "{err}");
        untouched(&data);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn an_old_replica_with_a_configured_invitation_keeps_its_directory() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let invitation_file = dir.path().join("invitation");
        std::fs::write(&invitation_file, invitation).expect("write");
        let config = env(BTreeMap::from([(
            "PRISM_WORKER_INVITATION_FILE",
            invitation_file.display().to_string(),
        )]));
        let secret = |key: &str| auth::secret_from(key, &config);
        open_from(data_dir.clone(), loopback().await, secret)
            .await
            .expect("configured join")
            .close()
            .await
            .expect("close");
        let path = data.join("rocky.sqlite");
        // Rocky reports an unsupported on-disk format as UnsupportedGeneration.
        rusqlite::Connection::open(&path)
            .expect("SQLite")
            .pragma_update(None, "application_id", 1)
            .expect("change format");
        let before = std::fs::read(&path).expect("old replica");
        let err = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(Some(unreachable_pod_0().await)),
            secret,
        )
        .await
        .err()
        .expect("explicit invitation takes precedence");
        assert!(
            err.to_string().contains("Supply a fresh invitation"),
            "{err}"
        );
        assert!(std::fs::read(&path).expect("kept") == before);
        assert!(asides(&data).expect("asides").is_empty());
        assert!(!rejoin_stage(&data_dir).exists());
        owner.close().await.expect("close");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn an_unsupported_replica_without_an_invitation_hash_keeps_its_directory() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let enrollment = Enrollment::Follower(Some(serve_pod_0(&dir.path().join("pod0")).await));
        open_existing(data_dir.clone(), loopback().await, &enrollment, |_| None)
            .await
            .expect("initial join")
            .close()
            .await
            .expect("close");
        std::fs::remove_file(data.join("prism-invitation.sha256")).expect("missing hash");
        let path = data.join("rocky.sqlite");
        rusqlite::Connection::open(&path)
            .expect("SQLite")
            .pragma_update(None, "application_id", 1)
            .expect("unsupported format");
        let before = std::fs::read(&path).expect("original replica");
        for timestamp in 1..=MAX_ASIDE as u64 {
            replica(&aside_path(&data, timestamp));
        }
        std::fs::write(
            rejoined_marker(&data_dir),
            unix_now().expect("now").to_string(),
        )
        .expect("recent swap");
        let err = open_with_pod_0(data_dir.clone(), loopback().await, enrollment, |_| None)
            .await
            .err()
            .expect("original reaches the repeat guard");
        assert!(err.to_string().contains("attempted recovery"), "{err}");
        assert!(std::fs::read(&path).expect("original") == before);
        assert_eq!(asides(&data).expect("archives").len(), MAX_ASIDE);
        assert!(!rejoin_stage(&data_dir).exists());
        assert!(!rocky_prism::enroll::joined_by_invitation(&data));
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_failed_configured_invitation_after_swap_renames_keeps_both_replicas() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let aside = aside_path(&data, 1800000000);

        // Two real Rocky replicas: original at `aside`, verified replacement at `data`.
        let original = PrismClient::open_or_create(aside.display().to_string(), None)
            .await
            .expect("original");
        let original_node = original.node().await.expect("original node");
        original.close().await.expect("close original");

        let replacement = PrismClient::open_or_create(data_dir.clone(), None)
            .await
            .expect("replacement");
        let replacement_node = replacement.node().await.expect("replacement node");
        replacement.close().await.expect("close replacement");

        // Swap journal after both swap renames: `ready` points to `aside`.
        let stage = rejoin_stage(&data_dir);
        std::fs::create_dir_all(&stage).expect("stage");
        std::fs::write(stage.join(REJOIN_READY), "1800000000").expect("ready");

        // Valid invitation whose issuer is unreachable.
        let issuer_attach = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("issuer tcp");
        let issuer = PrismClient::open_or_create(
            dir.path().join("issuer").display().to_string(),
            Some(Network::Borrowed(issuer_attach.transport())),
        )
        .await
        .expect("issuer");
        let dead_invitation = issuer.invite(Some("prism-worker-1")).await.expect("invite");
        issuer.close().await.expect("close issuer");
        issuer_attach.close().await;

        let config = env(BTreeMap::from([(
            "PRISM_WORKER_INVITATION",
            dead_invitation,
        )]));
        let err = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(Some(unreachable_pod_0().await)),
            config,
        )
        .await
        .err()
        .expect("unreachable configured invitation must fail");
        let _ = err;

        // Both replicas and the swap journal must still be intact.
        assert!(stage.join(REJOIN_READY).is_file());
        let check_orig = PrismClient::open_or_create(aside.display().to_string(), None)
            .await
            .expect("original replica kept");
        assert_eq!(check_orig.node().await.expect("orig node"), original_node);
        check_orig.close().await.expect("close orig");

        let check_repl = PrismClient::open_or_create(data_dir.clone(), None)
            .await
            .expect("replacement replica kept");
        assert_eq!(
            check_repl.node().await.expect("repl node"),
            replacement_node
        );
        check_repl.close().await.expect("close repl");
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_resumed_rollback_with_original_already_in_place_retires_stage() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        replica(&data);
        let stage = rejoin_stage(&data_dir);
        let replacement = stage.join("replica");
        std::fs::create_dir_all(&replacement).expect("replacement");
        std::fs::write(stage.join(REJOIN_ROLLBACK), "1800000000").expect("rollback");

        let resumed = finish_rejoin(&data_dir, loopback().await, true)
            .await
            .expect("resumed rollback succeeds");
        assert!(resumed.is_none());
        assert!(!stage.exists());
        untouched(&data);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn a_crash_while_writing_preparing_tmp_discards_staging_and_opens_original() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let original = PrismClient::open_or_create(data_dir.clone(), None)
            .await
            .expect("original");
        let original_node = original.node().await.expect("node");
        original.close().await.expect("close");

        let stage = rejoin_stage(&data_dir);
        std::fs::create_dir_all(&stage).expect("stage");
        std::fs::write(stage.join(format!("{REJOIN_PREPARING}.tmp")), b"1").expect("tmp");

        let opened = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |_| None,
        )
        .await
        .expect("discards preparing.tmp and opens original");
        assert_eq!(opened.node().await.expect("node"), original_node);
        assert!(!stage.exists());
        opened.close().await.expect("close");
    }

    /// Every replica's node next to (and in) `data`: the data directory,
    /// each directory set aside, a replacement inside one, and a recovery's
    /// staged replacement.
    async fn replicas_kept(data: &Path) -> Vec<String> {
        let mut candidates = vec![data.to_path_buf()];
        for aside in asides(data).expect("asides") {
            candidates.push(aside.join("replica"));
            candidates.push(aside);
        }
        candidates.push(rejoin_stage(&data.display().to_string()).join("replica"));
        let mut nodes = Vec::new();
        for candidate in candidates {
            if !candidate.join("rocky.sqlite").is_file() {
                continue;
            }
            let client = PrismClient::open_or_create(candidate.display().to_string(), None)
                .await
                .expect("a replica kept");
            nodes.push(client.node().await.expect("node"));
            client.close().await.expect("close");
        }
        nodes.sort();
        nodes
    }

    /// Review 3, finding 1, in each state a recovery swap can stop in
    /// (before either rename, after the first, after both): a configured
    /// invitation that can't join yet moves nothing, and one that can
    /// installs its replica only once its own join is verified. Neither
    /// ever removes the original or the replacement.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_configured_invitation_keeps_both_replicas_in_every_swap_state() {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0 = serve_pod_0(&dir.path().join("pod0")).await;
        let owner_dir = dir.path().join("owner").display().to_string();
        let configured = |invitation: String| {
            move |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone())
        };
        let follower = || {
            enrollment_from(env(BTreeMap::from([(
                "PRISM_WORKER_NODE",
                "prism-worker-1".into(),
            )])))
        };
        for renamed in 0..=2 {
            let data = dir.path().join(format!("prism-{renamed}"));
            let data_dir = data.display().to_string();
            let original = auto_join(data_dir.clone(), loopback().await, &pod0)
                .await
                .expect("original");
            let original_node = original.node().await.expect("node");
            original.close().await.expect("close");
            let stage = rejoin_stage(&data_dir);
            let replacement = auto_join(
                stage.join("replica").display().to_string(),
                loopback().await,
                &pod0,
            )
            .await
            .expect("replacement");
            let replacement_node = replacement.node().await.expect("node");
            replacement.close().await.expect("close");
            let at = 1_800_000_000u64;
            write_synced(&stage.join(REJOIN_READY), at.to_string().as_bytes()).expect("ready");
            if renamed >= 1 {
                move_aside(&data, &aside_path(&data, at)).expect("first rename");
            }
            if renamed >= 2 {
                rename_synced(&stage.join("replica"), &data).expect("second rename");
            }
            let mut both = vec![original_node, replacement_node];
            both.sort();
            assert_eq!(replicas_kept(&data).await, both);

            let owner = PrismClient::open_or_create(owner_dir.clone(), Some(loopback().await))
                .await
                .expect("owner");
            let unreachable = owner.invite(Some("prism-worker-1")).await.expect("invite");
            owner.close().await.expect("close");
            open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                follower(),
                configured(unreachable),
            )
            .await
            .err()
            .expect("the issuer is unreachable");
            assert_eq!(
                replicas_kept(&data).await,
                both,
                "after {renamed} rename(s)"
            );
            assert!(stage.join(REJOIN_READY).is_file(), "the journal stays");

            // A fresh invitation, the issuer reachable again: the failed
            // join's staging is resumed with it.
            let owner = PrismClient::open_or_create(owner_dir.clone(), Some(loopback().await))
                .await
                .expect("owner back");
            let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
            let joined = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                follower(),
                configured(invitation.clone()),
            )
            .await
            .expect("the configured invitation's replica");
            let invited_node = joined.node().await.expect("node");
            joined.close().await.expect("close");
            assert!(rocky_prism::enroll::matches_invitation(&data, &invitation).expect("hash"));
            assert!(!invite_stage(&data_dir).exists());
            assert!(!stage.exists(), "the recovery moved aside");
            let mut all = both.clone();
            all.push(invited_node.clone());
            all.sort();
            assert_eq!(replicas_kept(&data).await, all, "after {renamed} rename(s)");
            let kept = asides(&data).expect("asides");

            // The next start opens it in place and moves nothing.
            let again = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                follower(),
                configured(invitation),
            )
            .await
            .expect("reopened");
            assert_eq!(again.node().await.expect("node"), invited_node);
            again.close().await.expect("close");
            assert_eq!(asides(&data).expect("asides"), kept);
            owner.close().await.expect("close");
        }
    }

    /// A stop at each point of installing the configured invitation's
    /// verified replica resumes on the next start, without asking the
    /// issuer again (the invitation is spent).
    #[tokio::test(flavor = "multi_thread")]
    async fn installing_the_configured_invitation_resumes_after_a_stop() {
        let dir = tempfile::tempdir().expect("tempdir");
        let owner_dir = dir.path().join("owner").display().to_string();
        let configured = |invitation: String| {
            move |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone())
        };
        for stopped in 0..=2 {
            let data = dir.path().join(format!("prism-{stopped}"));
            let data_dir = data.display().to_string();
            let original = PrismClient::open_or_create(data_dir.clone(), None)
                .await
                .expect("original replica");
            let original_node = original.node().await.expect("node");
            original.close().await.expect("close");
            let owner = PrismClient::open_or_create(owner_dir.clone(), Some(loopback().await))
                .await
                .expect("owner");
            let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
            let staged = invite_stage(&data_dir).join("replica");
            let joined = PrismClient::join_invited(
                &staged.display().to_string(),
                &invitation,
                Some(loopback().await),
            )
            .await
            .expect("staged join");
            let node = joined.node().await.expect("node");
            joined.close().await.expect("close");
            owner.close().await.expect("close");
            // 0: verified, nothing moved yet; 1: the old replica set aside;
            // 2: the staged replica installed, its staging left.
            if stopped >= 1 {
                move_aside(&data, &aside_path(&data, 1_800_000_000)).expect("set aside");
            }
            if stopped >= 2 {
                rename_synced(&staged, &data).expect("installed");
            }
            let opened = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                Enrollment::Follower(None),
                configured(invitation),
            )
            .await
            .expect("resumed with the owner gone");
            assert_eq!(
                opened.node().await.expect("node"),
                node,
                "stopped at {stopped}"
            );
            opened.close().await.expect("close");
            assert!(!invite_stage(&data_dir).exists());
            let kept = asides(&data).expect("asides");
            assert_eq!(kept.len(), 1, "{kept:?}");
            assert_eq!(
                node_of(&kept[0]).await,
                original_node,
                "stopped at {stopped}"
            );
        }
    }

    async fn node_of(dir: &Path) -> String {
        let client = PrismClient::open_or_create(dir.display().to_string(), None)
            .await
            .expect("a replica");
        let node = client.node().await.expect("node");
        client.close().await.expect("close");
        node
    }

    /// Review 4, finding 1: a stop after the configured invitation's replica
    /// was installed, with a recovery's staging still next to it, opens that
    /// replica with the spent invitation and the issuer gone; the recovery
    /// (a real replacement replica in it) moves aside intact.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_leftover_recovery_does_not_keep_the_configured_replica_from_opening() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let installed = PrismClient::join_invited(&data_dir, &invitation, Some(loopback().await))
            .await
            .expect("installed replica");
        let installed_node = installed.node().await.expect("node");
        installed.close().await.expect("close");
        owner.close().await.expect("close");
        let stage = rejoin_stage(&data_dir);
        let leftover =
            PrismClient::open_or_create(stage.join("replica").display().to_string(), None)
                .await
                .expect("recovery replacement");
        let leftover_node = leftover.node().await.expect("node");
        leftover.close().await.expect("close");
        write_synced(&stage.join(REJOIN_READY), b"1800000000").expect("ready");
        std::fs::create_dir_all(invite_stage(&data_dir)).expect("emptied invite stage");

        let opened = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(Some(unreachable_pod_0().await)),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone()),
        )
        .await
        .expect("opens the installed replica");
        assert_eq!(opened.node().await.expect("node"), installed_node);
        opened.close().await.expect("close");
        assert!(!stage.exists());
        assert!(!invite_stage(&data_dir).exists());
        let kept = asides(&data).expect("asides");
        assert_eq!(kept.len(), 1, "{kept:?}");
        assert_eq!(node_of(&kept[0].join("replica")).await, leftover_node);
    }

    /// Review 4, nit: an empty data directory is removed, never set aside
    /// (it would count against MAX_ASIDE) when the configured invitation's
    /// replica takes its place.
    #[tokio::test(flavor = "multi_thread")]
    async fn an_empty_data_directory_is_not_set_aside() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        std::fs::create_dir_all(&data).expect("empty data directory");
        let stage = rejoin_stage(&data_dir);
        let recovering =
            PrismClient::open_or_create(stage.join("replica").display().to_string(), None)
                .await
                .expect("recovery replacement");
        recovering.close().await.expect("close");
        write_synced(&stage.join(REJOIN_READY), b"1800000000").expect("ready");
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
        open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone()),
        )
        .await
        .expect("installed")
        .close()
        .await
        .expect("close");
        let kept = asides(&data).expect("asides");
        assert_eq!(kept.len(), 1, "only the recovery is set aside: {kept:?}");
        assert!(kept[0].join(REJOIN_READY).is_file());
        owner.close().await.expect("close");
    }

    /// Review 5, finding 2: a configured join Prism started in place and a
    /// stop cut short after Rocky spent the invitation (its digest never
    /// written) resumes in place, never staged again with the spent one.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_configured_join_cut_short_in_place_resumes_in_place() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let joined = PrismClient::join_invited(&data_dir, &invitation, Some(loopback().await))
            .await
            .expect("in-place join");
        let node = joined.node().await.expect("node");
        joined.close().await.expect("close");
        std::fs::remove_file(data.join("prism-invitation.sha256")).expect("no digest");
        std::fs::write(
            data.join("prism-joining"),
            rocky_prism::sha256_hex(&invitation),
        )
        .expect("intent");
        for start in 0..2 {
            let opened = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                Enrollment::Follower(None),
                |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone()),
            )
            .await
            .unwrap_or_else(|err| panic!("start {start}: {err}"));
            assert_eq!(opened.node().await.expect("node"), node);
            opened.close().await.expect("close");
        }
        assert!(rocky_prism::enroll::matches_invitation(&data, &invitation).expect("digest"));
        assert!(!invite_stage(&data_dir).exists());
        assert!(asides(&data).expect("asides").is_empty());
        owner.close().await.expect("close");
    }

    /// Review 5, nit 7: a replica staged for another invitation doesn't
    /// keep the configured invitation's replica from opening; it moves aside
    /// intact.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_staged_replica_of_another_invitation_moves_aside() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let configured = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let current = PrismClient::join_invited(&data_dir, &configured, Some(loopback().await))
            .await
            .expect("configured replica");
        let current_node = current.node().await.expect("node");
        current.close().await.expect("close");
        let other = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let staged_replica = invite_stage(&data_dir).join("replica");
        let staged = PrismClient::join_invited(
            &staged_replica.display().to_string(),
            &other,
            Some(loopback().await),
        )
        .await
        .expect("staged for another invitation");
        let staged_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        owner.close().await.expect("close");

        let opened = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| configured.clone()),
        )
        .await
        .expect("opens the configured replica");
        assert_eq!(opened.node().await.expect("node"), current_node);
        opened.close().await.expect("close");
        assert!(!invite_stage(&data_dir).exists());
        let kept = asides(&data).expect("asides");
        assert_eq!(kept.len(), 1, "{kept:?}");
        assert_eq!(node_of(&kept[0]).await, staged_node);
    }

    /// An empty and a cut-short copy of `digest`, as a stop in the middle
    /// of writing it in place would leave.
    fn damaged(digest: &str) -> [(&'static str, String); 2] {
        [
            ("empty", String::new()),
            ("cut short", digest[..20].to_owned()),
        ]
    }

    /// Round 5, late finding 1: the configured invitation's replica whose
    /// digest is empty or cut short opens in place; it is never taken for
    /// another invitation's and re-enrolled with the spent one.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_damaged_invitation_digest_opens_the_replica_in_place() {
        let dir = tempfile::tempdir().expect("tempdir");
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        for case in 0..2 {
            let data = dir.path().join(format!("prism-{case}"));
            let data_dir = data.display().to_string();
            let invitation = owner.invite(Some("prism-worker-1")).await.expect("invite");
            let joined = PrismClient::join_invited(&data_dir, &invitation, Some(loopback().await))
                .await
                .expect("joined");
            let node = joined.node().await.expect("node");
            joined.close().await.expect("close");
            let (what, contents) = damaged(&rocky_prism::sha256_hex(&invitation))[case].clone();
            std::fs::write(data.join("prism-invitation.sha256"), contents).expect("damage");
            for start in 0..2 {
                let opened = open_with_pod_0(
                    data_dir.clone(),
                    loopback().await,
                    Enrollment::Follower(None),
                    |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| invitation.clone()),
                )
                .await
                .unwrap_or_else(|err| panic!("{what}, start {start}: {err}"));
                assert_eq!(opened.node().await.expect("node"), node, "{what}");
                opened.close().await.expect("close");
            }
            assert!(!invite_stage(&data_dir).exists(), "{what}");
            assert!(asides(&data).expect("asides").is_empty(), "{what}");
        }
        owner.close().await.expect("close");
    }

    /// Round 5, late finding 1: the configured invitation's join staged in
    /// `<data>-invite/replica` whose digest a stop left empty or cut short
    /// (its whole join intent still there) is the configured one's: its
    /// digest is restored from the intent and it is installed, never set
    /// aside and joined again with the spent invitation.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_staged_join_with_a_damaged_digest_is_installed() {
        let dir = tempfile::tempdir().expect("tempdir");
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        for case in 0..2 {
            let data = dir.path().join(format!("prism-{case}"));
            let data_dir = data.display().to_string();
            let old = owner.invite(Some("prism-worker-1")).await.expect("invite");
            let current = PrismClient::join_invited(&data_dir, &old, Some(loopback().await))
                .await
                .expect("current replica");
            let old_node = current.node().await.expect("node");
            current.close().await.expect("close");
            let configured = owner.invite(Some("prism-worker-1")).await.expect("invite");
            let staged_replica = invite_stage(&data_dir).join("replica");
            let staged = PrismClient::join_invited(
                &staged_replica.display().to_string(),
                &configured,
                Some(loopback().await),
            )
            .await
            .expect("staged join spends the invitation");
            let new_node = staged.node().await.expect("node");
            staged.close().await.expect("close");
            let digest = rocky_prism::sha256_hex(&configured);
            let (what, contents) = damaged(&digest)[case].clone();
            std::fs::write(staged_replica.join("prism-invitation.sha256"), contents)
                .expect("damage");
            std::fs::write(staged_replica.join("prism-joining"), &digest).expect("intent");

            let opened = open_with_pod_0(
                data_dir.clone(),
                loopback().await,
                Enrollment::Follower(None),
                |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| configured.clone()),
            )
            .await
            .unwrap_or_else(|err| panic!("{what}: {err}"));
            assert_eq!(opened.node().await.expect("node"), new_node, "{what}");
            opened.close().await.expect("close");
            assert!(
                rocky_prism::enroll::matches_invitation(&data, &configured).expect("digest"),
                "{what}"
            );
            let kept = asides(&data).expect("asides");
            assert_eq!(kept.len(), 1, "{what}: {kept:?}");
            assert_eq!(node_of(&kept[0]).await, old_node, "{what}");
        }
        owner.close().await.expect("close");
    }

    /// Review 7, finding 2: a join staged for another invitation that Rocky
    /// finished, but whose join intent a stop left behind (between Rocky
    /// saving its settings and removing `identity.join.json`, before Prism's
    /// digest). It looks unfinished until opened; the configured invitation
    /// still installs in the same start, and that replica moves aside intact.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_finished_foreign_join_with_rockys_intent_left_installs_in_one_start() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let other = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let staged_replica = invite_stage(&data_dir).join("replica");
        let staged = PrismClient::join_invited(
            &staged_replica.display().to_string(),
            &other,
            Some(loopback().await),
        )
        .await
        .expect("staged for another invitation");
        let staged_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        std::fs::remove_file(staged_replica.join("prism-invitation.sha256")).expect("no digest");
        std::fs::write(
            staged_replica.join("prism-joining"),
            rocky_prism::sha256_hex(&other),
        )
        .expect("intent");
        std::fs::write(staged_replica.join("identity.join.json"), "{}").expect("Rocky's intent");
        assert!(rocky_prism::enroll::rocky_join_unfinished(&staged_replica));
        let configured = owner.invite(Some("prism-worker-1")).await.expect("invite");

        let opened = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| configured.clone()),
        )
        .await
        .expect("installs the configured invitation in one start");
        opened.close().await.expect("close");
        assert!(rocky_prism::enroll::matches_invitation(&data, &configured).expect("digest"));
        assert!(!invite_stage(&data_dir).exists());
        let kept = asides(&data).expect("asides");
        assert_eq!(kept.len(), 1, "{kept:?}");
        assert_eq!(node_of(&kept[0]).await, staged_node);
        owner.close().await.expect("close");
    }

    /// Review 7, finding 3: with the configured invitation's replica in
    /// place, a join staged for another invitation that Rocky never finished
    /// is no replica: it goes with the staging and takes no aside slot.
    #[tokio::test(flavor = "multi_thread")]
    async fn an_unfinished_foreign_stage_is_removed_without_an_aside() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let configured = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let current = PrismClient::join_invited(&data_dir, &configured, Some(loopback().await))
            .await
            .expect("configured replica");
        let current_node = current.node().await.expect("node");
        current.close().await.expect("close");
        let other = owner.invite(Some("prism-worker-1")).await.expect("invite");
        owner.close().await.expect("close");
        // The issuer is gone, so this join stops unfinished.
        let staged_replica = invite_stage(&data_dir).join("replica");
        PrismClient::join_invited(
            &staged_replica.display().to_string(),
            &other,
            Some(loopback().await),
        )
        .await
        .err()
        .expect("the issuer is unreachable");
        assert!(rocky_prism::enroll::rocky_join_unfinished(&staged_replica));

        let opened = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| configured.clone()),
        )
        .await
        .expect("opens the configured replica");
        assert_eq!(opened.node().await.expect("node"), current_node);
        opened.close().await.expect("close");
        assert!(!invite_stage(&data_dir).exists());
        assert!(asides(&data).expect("asides").is_empty());
    }

    /// Review 7, finding 4: a staged replica of another invitation counts
    /// against the limit before anything moves, so installing the configured
    /// invitation never sets more than three replicas aside.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_foreign_stage_counts_against_the_aside_limit() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism");
        let data_dir = data.display().to_string();
        let owner = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            Some(loopback().await),
        )
        .await
        .expect("owner");
        let old = owner.invite(Some("prism-worker-1")).await.expect("invite");
        PrismClient::join_invited(&data_dir, &old, Some(loopback().await))
            .await
            .expect("current replica")
            .close()
            .await
            .expect("close");
        let other = owner.invite(Some("prism-worker-1")).await.expect("invite");
        let staged_replica = invite_stage(&data_dir).join("replica");
        PrismClient::join_invited(
            &staged_replica.display().to_string(),
            &other,
            Some(loopback().await),
        )
        .await
        .expect("staged for another invitation")
        .close()
        .await
        .expect("close");
        for since in 1..=2 {
            std::fs::create_dir(aside_path(&data, since)).expect("earlier aside");
        }
        let configured = owner.invite(Some("prism-worker-1")).await.expect("invite");

        let err = open_with_pod_0(
            data_dir.clone(),
            loopback().await,
            Enrollment::Follower(None),
            |key: &str| (key == "PRISM_WORKER_INVITATION").then(|| configured.clone()),
        )
        .await
        .err()
        .expect("two more would pass the limit");
        assert!(err.to_string().contains("would set 2 more aside"), "{err}");
        assert_eq!(asides(&data).expect("asides").len(), 2);
        assert!(rocky_prism::enroll::matches_invitation(&staged_replica, &other).expect("digest"));
        assert!(rocky_prism::enroll::matches_invitation(&data, &old).expect("digest"));
        owner.close().await.expect("close");
    }
}
