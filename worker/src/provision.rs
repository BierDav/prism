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

const USAGE: &str = "usage: prism-worker [link-owner [--catch-up] <owner contact> [peer contact...] | host [check | drain] | make-admins <worker url> [person...] [--demote <person>...]]";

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

/// Runs the subcommand in `args` (as from `std::env::args`), if there is one.
pub async fn command(args: &[String]) -> Option<Result<(), Failure>> {
    let args: Vec<&str> = args.iter().skip(1).map(String::as_str).collect();
    let done = match args.as_slice() {
        [] => return None,
        ["help" | "-h" | "--help"] => print(USAGE.into()),
        ["link-owner", "--catch-up", owner, peers @ ..] => catch_up_command(owner, peers).await,
        ["link-owner", owner, peers @ ..] => link_owner_command(owner, peers).await,
        ["host"] => crate::host::main().await,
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
    Ok(std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(next_lock_path(data_dir))?)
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

/// Pod 0's hold on [`next_lock_path`] while it opens with a prepared
/// replica beside it: waits while `link-owner` holds it.
async fn wait_for_next(data_dir: &str) -> Result<Option<std::fs::File>, Failure> {
    if !next_dir(data_dir).exists() {
        return Ok(None);
    }
    let file = open_lock(data_dir)?;
    match file.try_lock() {
        Ok(()) => return Ok(Some(file)),
        Err(std::fs::TryLockError::WouldBlock) => eprintln!(
            "prism-worker: link-owner has {} open; waiting for it to finish",
            next_dir(data_dir).display()
        ),
        Err(std::fs::TryLockError::Error(err)) => return Err(err.into()),
    }
    let file = tokio::task::spawn_blocking(move || file.lock().map(|()| file)).await??;
    Ok(Some(file))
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
        let clean = |p: &rocky_prism::PeerSync| {
            p.reconciled && !p.retry_pending && p.unsynced_scopes == 0
        };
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
/// A replica from an older Rocky (its replica format, [`PrismError::OldReplica`])
/// is set aside next to the data directory, never deleted: pod 0 then swaps
/// in the owner device `link-owner` prepared, any other pod joins again from
/// pod 0. Pod 0 without a prepared replica stops with the error; it never
/// creates a new database in place of the old one. A swap cut short is
/// finished first, and the app releases move back once a replica opens.
pub async fn open(data_dir: String, network: Network) -> Result<PrismClient, Failure> {
    let _lock = wait_for_next(&data_dir).await?;
    finish_swap(Path::new(&data_dir))?;
    let client = match open_existing(data_dir.clone(), network.clone()).await {
        Err(err) if is_old_replica(&err) => {
            recover(data_dir.clone(), network, err, auto_join_config().is_some()).await
        }
        opened => opened,
    }?;
    restore_android(Path::new(&data_dir))?;
    Ok(client)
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

fn is_old_replica(err: &Failure) -> bool {
    matches!(
        err.downcast_ref::<PrismError>(),
        Some(PrismError::OldReplica(_))
    )
}

async fn recover(
    data_dir: String,
    network: Network,
    err: Failure,
    rejoins: bool,
) -> Result<PrismClient, Failure> {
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
        return open_existing(data_dir, network).await;
    }
    if !rejoins {
        return Err(format!(
            "{err} This worker never creates a database in place of it: prepare its new \
             replica in {} with `prism-worker link-owner`.",
            next.display()
        )
        .into());
    }
    let aside = set_aside(Path::new(&data_dir))?;
    std::fs::create_dir_all(&data_dir)?;
    eprintln!(
        "prism-worker: {err}; set it aside in {} and joining again",
        aside.display()
    );
    open_existing(data_dir, network).await
}

/// Moves the data directory to `<data_dir>-old-<unix seconds>` and returns it.
fn set_aside(data_dir: &Path) -> Result<PathBuf, Failure> {
    let since = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)?
        .as_secs();
    let aside = PathBuf::from(format!(
        "{}-old-{since}",
        data_dir.display().to_string().trim_end_matches('/')
    ));
    std::fs::rename(data_dir, &aside)?;
    Ok(aside)
}

/// The app releases (`android/`) aren't part of the replica: without them,
/// they move back from the newest replica set aside that has them.
fn restore_android(data_dir: &Path) -> Result<(), Failure> {
    let to = data_dir.join("android");
    let (Some(parent), Some(name)) = (data_dir.parent(), data_dir.file_name()) else {
        return Ok(());
    };
    let parent = if parent.as_os_str().is_empty() {
        Path::new(".")
    } else {
        parent
    };
    if to.exists() || !parent.exists() {
        return Ok(());
    }
    let prefix = format!("{}-old-", name.to_string_lossy());
    let newest = std::fs::read_dir(parent)?
        .filter_map(Result::ok)
        .filter_map(|e| {
            let since: u64 = e
                .file_name()
                .to_str()?
                .strip_prefix(&prefix)?
                .parse()
                .ok()?;
            e.path()
                .join("android")
                .is_dir()
                .then_some((since, e.path()))
        })
        .max();
    if let Some((_, aside)) = newest {
        std::fs::rename(aside.join("android"), to)?;
    }
    Ok(())
}

async fn open_existing(data_dir: String, network: Network) -> Result<PrismClient, Failure> {
    if auth::secret("PRISM_WORKER_INVITATION").is_none()
        && needs_auto_join(&data_dir)
        && let Some((bootstrap_url, node_name, token)) = auto_join_config()
    {
        return auto_join(data_dir, network, &bootstrap_url, &node_name, &token).await;
    }
    open_from(data_dir, network, auth::secret).await
}

/// An empty directory, or one whose auto-join never finished. The invitation
/// of a join cut short (pod 0 not reachable yet, a restart) is gone, so Rocky
/// can't resume it: ask for a new one, and joining with it clears the
/// directory first.
fn needs_auto_join(path: &str) -> bool {
    is_empty_dir(path) || !rocky_prism::enroll::joined_by_invitation(std::path::Path::new(path))
}

fn is_empty_dir(path: &str) -> bool {
    match std::fs::read_dir(path) {
        Ok(mut entries) => entries.next().is_none(),
        Err(_) => true,
    }
}

fn auto_join_config() -> Option<(String, String, String)> {
    let node = std::env::var("PRISM_WORKER_NODE").ok()?;
    let peer_domain = std::env::var("PRISM_WORKER_PEER_DOMAIN").ok()?;
    let (prefix, ordinal) = node.rsplit_once('-')?;
    if ordinal == "0" || peer_domain.is_empty() {
        return None;
    }
    let key = auth::secret("PRISM_EVENT_KEY")?;
    let token = auth::admin_token(key.as_bytes())?;
    let bootstrap_url = format!("http://{prefix}-0.{peer_domain}:8080");
    Some((bootstrap_url, node, token))
}

async fn auto_join(
    data_dir: String,
    network: Network,
    bootstrap_url: &str,
    node_name: &str,
    token: &str,
) -> Result<PrismClient, Failure> {
    let http = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(15))
        .build()?;
    let invite_url = format!("{bootstrap_url}/v1/rocky/invite");
    let mut last_err = String::new();
    let mut joined: Option<(String, String)> = None;
    for attempt in 1..=30 {
        match http
            .post(&invite_url)
            .bearer_auth(token)
            .json(&serde_json::json!({ "name": node_name }))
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
                joined = Some((invitation, contact));
                break;
            }
            Ok(resp) => {
                last_err = format!("HTTP {}", resp.status());
            }
            Err(err) => {
                last_err = err.to_string();
            }
        }
        eprintln!("prism-worker: waiting for {invite_url} (attempt {attempt}/30): {last_err}");
        tokio::time::sleep(std::time::Duration::from_secs(2)).await;
    }
    let (invitation, bootstrap_contact) = joined.ok_or_else(|| {
        format!("could not obtain Rocky invitation from {invite_url}: {last_err}")
    })?;
    let (client, added) = PrismClient::open_invited_with_peers(
        data_dir,
        invitation,
        Some(network),
        vec![bootstrap_contact],
    )
    .await?;
    let my_contact = client.contact().await?;
    let peers_url = format!("{bootstrap_url}/v1/rocky/peers");
    if let Err(err) = http
        .post(&peers_url)
        .bearer_auth(token)
        .json(&serde_json::json!({ "peers": [my_contact] }))
        .send()
        .await
    {
        eprintln!("prism-worker: could not register contact with {peers_url}: {err}");
    }
    eprintln!(
        "prism-worker: auto-joined {bootstrap_url} as node {}, {added} peer(s)",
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
        assert!(needs_auto_join(&joiner_dir));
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
            !needs_auto_join(&joiner_dir),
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
            false,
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
        put_profile(&owner, "after-the-link").await;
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
            false,
        )
        .await
        .expect("swapped in");
        restore_android(&data).expect("android back");
        assert_eq!(pod0.node().await.expect("node"), request.device);
        assert_eq!(people(pod0.members().await.expect("members")), expected);
        assert!(
            has_profile(&pod0, "after-the-link").await,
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

    async fn put_profile(client: &PrismClient, id: &str) {
        client
            .put_placement_profile(
                id.into(),
                rocky_prism::PutPlacementProfileRequest {
                    label: id.into(),
                    entries: Vec::new(),
                },
                0,
            )
            .await
            .expect("put profile");
    }

    /// Whether `client` lists the placement profile `id` within a minute (a
    /// read refused for a moment, as while credentials renew, counts as no).
    async fn has_profile(client: &PrismClient, id: &str) -> bool {
        let deadline = std::time::Instant::now() + Duration::from_secs(60);
        loop {
            match client.placement_view("cluster".into(), 0).await {
                Ok(view) if view.profiles.iter().any(|p| p.id == id) => return true,
                Ok(_) | Err(PrismError::Unavailable(_)) => {}
                Err(err) => panic!("placement view: {err}"),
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
    async fn pod_0_waits_while_link_owner_has_the_new_replica_open() {
        let dir = tempfile::tempdir().expect("tempdir");
        let data = dir.path().join("prism").display().to_string();
        // Nothing prepared: no lock to wait for, and no lock file made.
        assert!(wait_for_next(&data).await.expect("lock").is_none());
        assert!(!next_lock_path(&data).exists());

        std::fs::create_dir_all(next_dir(&data)).expect("mkdir");
        let held = hold_next(&data).expect("link-owner holds it");
        assert!(hold_next(&data).is_err(), "a second link-owner is refused");
        let starting = {
            let data = data.clone();
            tokio::spawn(async move {
                wait_for_next(&data)
                    .await
                    .map(|l| l.is_some())
                    .map_err(|e| e.to_string())
            })
        };
        tokio::time::sleep(Duration::from_millis(300)).await;
        assert!(!starting.is_finished(), "pod 0 waits");
        drop(held);
        assert_eq!(starting.await.expect("join"), Ok(true));
        assert!(hold_next(&data).is_ok(), "released once pod 0 has started");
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

    #[test]
    fn a_join_cut_short_asks_for_a_new_invitation() {
        let dir = tempfile::tempdir().expect("tempdir");
        // What a join leaves when pod 0 isn't reachable: the joiner's person
        // key and Rocky's unfinished-join state, but no invitation digest.
        std::fs::write(dir.path().join("prism-identity.key"), "words").expect("write");
        assert!(needs_auto_join(&dir.path().display().to_string()));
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
}
