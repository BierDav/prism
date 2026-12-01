//! `prism host` (`prism-worker host`): a dev host's resident part of the
//! Prism mesh, so threads, approvals and requests keep flowing while the
//! cluster (prism.quickme.at and the worker pods) is down.
//!
//! - **Replica**: a Rocky replica of Prism's database, joined once with an
//!   invitation (`PRISM_HOST_INVITATION(_FILE)`) like a worker pod, with a
//!   rocky-tcp listener on the host's NetBird address.
//! - **Mesh**: the host registers its contact in the replica
//!   (`rocky_prism::hosts`); every host and every worker adds every
//!   registered host's contact ([`keep_mesh`]), since Rocky syncs only with
//!   the peers it lists. `PRISM_HOST_PEERS(_FILE)` seeds the first peers
//!   (the workers' and other hosts' contacts).
//! - **Requests**: agent requests and follow-ups addressed to this machine
//!   are written already claimed as `host:<machine>`; this host runs them
//!   through its own T3 with the leader's code, cluster or not
//!   ([`HostWork::run_held`]). Nobody else ever takes them, so nothing runs
//!   twice; a launch run again (its finish lost in a merge) returns the same
//!   thread, as T3 keys launches by the request.
//! - **Scans**: while the cluster is unreachable ([`ClusterProbe`]) the host
//!   runs the leader's T3 scans for its own T3 only: approvals, agents'
//!   questions, and its own agents ([`HostWork::scan`]). With the cluster
//!   back, the leader scans again and the host stops.
//! - **Cluster-only duties pause**: alert numbering, reconciliation, the
//!   machines catalogue and ntfy pushes stay the leader's; the host's pusher
//!   posts and records nothing ([`Pusher::paused`]).
//!
//! The host should be a Rocky admin like every worker pod (the root holder
//! promotes it: `prism-worker make-admins`, [`crate::admin`]), so it seals
//! and compacts its own history during an outage.

use crate::agents::{process_agent_message, process_agent_request};
use crate::auth;
use crate::config::{Config, MachineConfig};
use crate::leader::Clock;
use crate::push::Pusher;
use crate::t3::{Secrets, T3Hub};
use rocky_prism::{HostEntry, HostEventReport, PrismClient, T3ClientSessionRow, host_claim};
use std::collections::{BTreeMap, BTreeSet};
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// How often the host runs the requests it holds.
const RUN_EVERY: Duration = Duration::from_secs(2);
/// How often it scans its T3 while the cluster is away (the leader's pace).
const SCAN_EVERY: Duration = Duration::from_secs(30);
/// How often it asks whether the cluster answers.
const PROBE_EVERY: Duration = Duration::from_secs(15);
/// How often it refreshes its registration, its mesh peers and its
/// replica's health report.
const MESH_EVERY: Duration = Duration::from_secs(60);
/// The cluster counts as away after this many failed probes in a row.
const AWAY_AFTER: u32 = 3;
/// The machine check a host reports its replica's trouble as.
pub const REPLICA_CHECK: &str = "prism-host-replica";
/// The secret name the host's T3 MCP token goes by in its runner config.
const MCP_SECRET: &str = "PRISM_HOST_T3_MCP";

/// The host's own T3: where it is and the sessions the host uses with it.
#[derive(Clone, Debug, Default)]
pub struct HostT3 {
    /// T3's origin, e.g. http://127.0.0.1:3773 (no /mcp).
    pub origin: String,
    /// A full-access MCP session: launches, follow-ups, stops, questions.
    pub mcp_token: Option<String>,
    /// A client API session: approvals.
    pub client_token: Option<String>,
    /// The environment ID the client session's approvals carry.
    pub environment_id: String,
}

/// What `prism host` reads from its environment.
#[derive(Clone, Debug)]
pub struct HostSettings {
    pub machine: String,
    pub aliases: Vec<String>,
    pub data_dir: String,
    pub bind: SocketAddr,
    pub advertise: String,
    pub cluster_url: String,
    pub t3: HostT3,
}

impl HostSettings {
    /// `PRISM_HOST_MACHINE` (required: fleet's host name), `PRISM_HOST_DATA`,
    /// `PRISM_HOST_BIND` (default 0.0.0.0:7411), `PRISM_HOST_ADVERTISE`
    /// (default tcp://<machine>.netbird.cloud:<port>), `PRISM_HOST_ALIASES`,
    /// `PRISM_HOST_CLUSTER_URL` (default https://prism.quickme.at),
    /// `PRISM_HOST_T3_ORIGIN` (default http://127.0.0.1:3773),
    /// `PRISM_HOST_T3_TOKEN(_FILE)`, `PRISM_HOST_T3_CLIENT_TOKEN(_FILE)` and
    /// `PRISM_HOST_T3_ENVIRONMENT`.
    pub fn from_env(env: impl Fn(&str) -> Option<String>) -> Result<Self, String> {
        let get = |k: &str| env(k).filter(|v| !v.trim().is_empty());
        let machine = get("PRISM_HOST_MACHINE")
            .ok_or("PRISM_HOST_MACHINE must name this machine (fleet's host name)")?
            .trim()
            .to_lowercase();
        if !rocky_prism::is_valid_device_name(&machine) {
            return Err(format!("PRISM_HOST_MACHINE {machine:?} is not a DNS label"));
        }
        let aliases = get("PRISM_HOST_ALIASES")
            .unwrap_or_default()
            .split([',', ' '])
            .map(|a| a.trim().to_lowercase())
            .filter(|a| !a.is_empty())
            .collect::<Vec<_>>();
        if let Some(bad) = aliases
            .iter()
            .find(|a| !rocky_prism::is_valid_device_name(a))
        {
            return Err(format!("PRISM_HOST_ALIASES: {bad:?} is not a DNS label"));
        }
        let bind: SocketAddr = get("PRISM_HOST_BIND")
            .unwrap_or_else(|| "0.0.0.0:7411".into())
            .parse()
            .map_err(|err| format!("PRISM_HOST_BIND: {err}"))?;
        let advertise = get("PRISM_HOST_ADVERTISE")
            .unwrap_or_else(|| format!("tcp://{machine}.netbird.cloud:{}", bind.port()));
        let secret = |name: &str| auth::secret_from(name, |k| env(k));
        Ok(Self {
            data_dir: get("PRISM_HOST_DATA").unwrap_or_else(|| "./local/prism-host".into()),
            cluster_url: get("PRISM_HOST_CLUSTER_URL")
                .unwrap_or_else(|| "https://prism.quickme.at".into())
                .trim_end_matches('/')
                .to_string(),
            t3: HostT3 {
                origin: get("PRISM_HOST_T3_ORIGIN")
                    .unwrap_or_else(|| "http://127.0.0.1:3773".into())
                    .trim_end_matches('/')
                    .to_string(),
                mcp_token: secret("PRISM_HOST_T3_TOKEN"),
                client_token: secret("PRISM_HOST_T3_CLIENT_TOKEN"),
                environment_id: get("PRISM_HOST_T3_ENVIRONMENT").unwrap_or_default(),
            },
            machine,
            aliases,
            bind,
            advertise,
        })
    }
}

/// Whether the cluster answers, from probes of `<cluster>/health`: away
/// after [`AWAY_AFTER`] failures in a row, back at the first success.
#[derive(Clone, Debug, Default)]
pub struct ClusterProbe {
    failures: u32,
    away: bool,
}

impl ClusterProbe {
    pub fn away(&self) -> bool {
        self.away
    }

    /// Records one probe; `Some(away)` when that changed.
    pub fn observe(&mut self, answered: bool) -> Option<bool> {
        if answered {
            self.failures = 0;
        } else {
            self.failures = self.failures.saturating_add(1);
        }
        let away = self.failures >= AWAY_AFTER;
        (away != self.away).then(|| {
            self.away = away;
            away
        })
    }
}

/// One host's work on its replica.
pub struct HostWork {
    pub client: Arc<PrismClient>,
    pub machine: String,
    pub aliases: Vec<String>,
    pub t3: HostT3,
    pub now: Clock,
}

/// The leader's code as this host runs it: the published config with only
/// this machine's T3 reachable, through the host's own session.
struct Runner {
    cfg: Arc<Config>,
    hub: T3Hub,
    pusher: Pusher,
    secrets: Secrets,
}

impl HostWork {
    pub fn new(client: Arc<PrismClient>, machine: &str, t3: HostT3) -> Self {
        Self {
            client,
            machine: machine.to_string(),
            aliases: Vec::new(),
            t3,
            now: Arc::new(|| chrono::Utc::now().timestamp()),
        }
    }

    /// The claim this host's requests carry.
    pub fn claim(&self) -> String {
        host_claim(&self.machine)
    }

    async fn runner(&self) -> Result<Runner, String> {
        let raw = self
            .client
            .get_setting(crate::direct::CONFIG_SETTING)
            .await
            .map_err(|e| e.to_string())?
            .unwrap_or_else(|| "{}".into());
        let mut cfg = Config::parse(&raw)?;
        cfg.t3_url.clear();
        for m in cfg.machines.values_mut() {
            m.t3_url.clear();
            m.t3_token.clear();
        }
        let own = cfg
            .machines
            .entry(self.machine.clone())
            .or_insert_with(MachineConfig::default);
        own.t3 = None;
        own.via.clear();
        if self.t3.mcp_token.is_some() {
            own.t3_url = self.t3.origin.clone();
            own.t3_token = MCP_SECRET.into();
        }
        let tokens: BTreeMap<String, String> = self
            .t3
            .mcp_token
            .iter()
            .map(|t| (MCP_SECRET.to_string(), t.clone()))
            .collect();
        let tokens = Arc::new(tokens);
        let secrets: Secrets = Arc::new(move |name: &str| tokens.get(name).cloned());
        let cfg = Arc::new(cfg);
        Ok(Runner {
            hub: T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets)),
            pusher: Pusher::paused(Arc::clone(&secrets)),
            cfg,
            secrets,
        })
    }

    /// Runs every request this host holds and hasn't finished: new agents,
    /// then follow-ups and stops. Returns how many it ran. Without an MCP
    /// session it runs none and leaves them held (they'd only fail).
    pub async fn run_held(&self) -> Result<usize, String> {
        let claim = self.claim();
        let requests = self
            .client
            .held_agent_requests(&claim)
            .await
            .map_err(|e| e.to_string())?;
        let messages = self
            .client
            .held_agent_messages(&claim)
            .await
            .map_err(|e| e.to_string())?;
        if requests.is_empty() && messages.is_empty() {
            return Ok(0);
        }
        if self.t3.mcp_token.is_none() {
            return Err(format!(
                "{} request(s) wait for this host, which has no T3 MCP session \
                 (PRISM_HOST_T3_TOKEN_FILE)",
                requests.len() + messages.len()
            ));
        }
        let r = self.runner().await?;
        let mut ran = 0;
        for req in &requests {
            let now = (self.now)();
            process_agent_request(
                &self.client,
                &r.cfg,
                &r.hub,
                &r.pusher,
                &r.secrets,
                &claim,
                now,
                req,
            )
            .await?;
            eprintln!(
                "prism-worker: host {}: ran agent request {}",
                self.machine, req.request_id
            );
            ran += 1;
        }
        for msg in &messages {
            process_agent_message(&self.client, &r.hub, &claim, (self.now)(), msg).await?;
            ran += 1;
        }
        Ok(ran)
    }

    /// The leader's T3 scans for this host's T3 only: its approvals (with
    /// the client session), its agents' questions, and its own agents.
    /// Run while the cluster is away.
    pub async fn scan(&self) {
        let now = (self.now)();
        let r = match self.runner().await {
            Ok(r) => r,
            Err(err) => {
                eprintln!("prism-worker: host scan: {err}");
                return;
            }
        };
        if let Some(token) = &self.t3.client_token {
            let session = T3ClientSessionRow {
                machine: self.machine.clone(),
                origin: self.t3.origin.clone(),
                token: token.clone(),
                environment_id: self.t3.environment_id.clone(),
                expires_at: i64::MAX,
            };
            if let Err(err) =
                crate::approvals::scan_session(&self.client, &r.pusher, &session, now).await
            {
                eprintln!("prism-worker: host approval scan failed: {err}");
            }
        }
        if self.t3.mcp_token.is_none() {
            return;
        }
        let listing = crate::threads::list_active(&r.hub).await;
        if let Err(err) =
            crate::questions::scan_listed_questions(&self.client, &r.hub, &r.pusher, &listing, now)
                .await
        {
            eprintln!("prism-worker: host question scan failed: {err}");
        }
        if let Err(err) =
            crate::agents::watch_agents_on(&self.client, &r.hub, &r.pusher, now, &self.machine)
                .await
        {
            eprintln!("prism-worker: host agent watcher failed: {err}");
        }
    }

    /// Registers this host's contact in the replica (written only when it
    /// changed), so the others add it as a peer and address it requests.
    pub async fn register(&self) -> Result<(), String> {
        let now = (self.now)();
        let entry = HostEntry {
            machine: self.machine.clone(),
            aliases: self.aliases.clone(),
            contact: self.client.contact().await.map_err(|e| e.to_string())?,
            node: self.client.node().await.map_err(|e| e.to_string())?,
            registered_at: now,
        };
        self.client
            .register_host(&entry, now)
            .await
            .map_err(|e| e.to_string())
    }

    /// Reports the replica's trouble ([`crate::rocky_status::replica_trouble`])
    /// as this machine's check [`REPLICA_CHECK`]: failing while Rocky holds a
    /// dropped write or a rebootstrap, resolved once it doesn't.
    pub async fn report_replica(&self) -> Result<(), String> {
        let status = self
            .client
            .rocky_status()
            .await
            .map_err(|e| e.to_string())?;
        let trouble = crate::rocky_status::replica_trouble(&status);
        let report = HostEventReport {
            check: REPLICA_CHECK.into(),
            status: if trouble.is_empty() { "ok" } else { "failed" }.into(),
            summary: trouble
                .first()
                .cloned()
                .unwrap_or_else(|| "Prism's replica is healthy".into()),
            output: trouble.join("\n"),
            severity: "warning".into(),
            ..HostEventReport::default()
        };
        self.client
            .record_host_event(&self.machine, report, (self.now)())
            .await
            .map(drop)
            .map_err(|e| e.to_string())
    }
}

/// Adds every registered host's contact this replica doesn't list yet
/// (`known`): run by every host and every worker, so the mesh needs no
/// list kept by hand. Returns how many it added.
pub async fn keep_mesh(client: &PrismClient, known: &mut BTreeSet<String>) -> usize {
    let contacts = match client.mesh_contacts().await {
        Ok(c) => c,
        Err(err) => {
            eprintln!("prism-worker: reading the mesh's hosts failed: {err}");
            return 0;
        }
    };
    let mut added = 0;
    for contact in contacts {
        if known.contains(&contact) {
            continue;
        }
        match client.add_peers(vec![contact.clone()]).await {
            Ok(n) => {
                added += n as usize;
                known.insert(contact);
            }
            Err(err) => eprintln!("prism-worker: adding a mesh host's contact failed: {err}"),
        }
    }
    added
}

/// The workers' part of the mesh: every [`MESH_EVERY`], add the hosts'
/// contacts.
pub async fn keep_mesh_forever(client: Arc<PrismClient>) {
    let mut known = BTreeSet::new();
    let mut ticker = tokio::time::interval(MESH_EVERY);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        ticker.tick().await;
        let added = keep_mesh(&client, &mut known).await;
        if added > 0 {
            eprintln!("prism-worker: added {added} mesh host(s) as peers");
        }
    }
}

/// Opens the host's replica: joins with `PRISM_HOST_INVITATION` the first
/// time, opens it after that, and adds `PRISM_HOST_PEERS` on every start.
/// Never creates a database of its own: one would sync with nobody.
pub async fn open_replica(
    data_dir: &str,
    network: rocky_sdk::Network,
    env: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    let secret = |name: &str| auth::secret_from(name, &env);
    let invitation = secret("PRISM_HOST_INVITATION");
    if invitation.is_none() && !rocky_prism::enroll::joined_by_invitation(Path::new(data_dir)) {
        return Err(format!(
            "{data_dir} holds no joined replica: give the first start an invitation \
             (PRISM_HOST_INVITATION_FILE, from POST /v1/rocky/invite on a worker)"
        )
        .into());
    }
    let peers = secret("PRISM_HOST_PEERS");
    crate::provision::open_from(data_dir.to_string(), network, move |name| match name {
        "PRISM_WORKER_INVITATION" => invitation.clone(),
        "PRISM_WORKER_PEERS" => peers.clone(),
        _ => None,
    })
    .await
}

async fn probe(http: &reqwest::Client, cluster_url: &str) -> bool {
    http.get(format!("{cluster_url}/health"))
        .send()
        .await
        .is_ok_and(|r| r.status().is_success())
}

async fn stop_signal() {
    match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
        Ok(mut term) => {
            tokio::select! {
                _ = tokio::signal::ctrl_c() => {}
                _ = term.recv() => {}
            }
        }
        Err(_) => {
            let _ = tokio::signal::ctrl_c().await;
        }
    }
}

/// `prism-worker host` (`prism host`): runs until SIGTERM or Ctrl-C.
pub async fn main() -> Result<(), Failure> {
    let env = |k: &str| std::env::var(k).ok();
    let settings = HostSettings::from_env(env)?;
    let attachment = rocky_tcp::Options::new(settings.bind)
        .advertise(settings.advertise.clone())
        .start()
        .await?;
    let network = rocky_sdk::Network::Borrowed(attachment.transport());
    let client = Arc::new(open_replica(&settings.data_dir, network, env).await?);
    let status = client.admin_status().await?;
    eprintln!(
        "prism-worker: host {} on Rocky node {} (advertised as {}), data at {}; {}",
        settings.machine,
        status.node,
        settings.advertise,
        settings.data_dir,
        if status.admin {
            "a Rocky admin"
        } else {
            "NOT a Rocky admin yet: it can't seal or compact its history; promote it \
             (prism-worker make-admins)"
        },
    );
    if settings.t3.mcp_token.is_none() {
        eprintln!(
            "prism-worker: host: no T3 MCP session (PRISM_HOST_T3_TOKEN_FILE): requests \
             addressed to this machine wait"
        );
    }
    if let Some(every) = crate::rocky_status::interval(
        std::env::var(crate::rocky_status::EVERY_ENV)
            .ok()
            .as_deref(),
    ) {
        tokio::spawn(crate::rocky_status::watch(
            Arc::clone(&client),
            settings.data_dir.clone().into(),
            every,
        ));
    }
    let mut work = HostWork::new(Arc::clone(&client), &settings.machine, settings.t3.clone());
    work.aliases = settings.aliases.clone();
    let stopped = run(&work, &settings.cluster_url, stop_signal()).await;
    drop(work);
    if let Ok(client) = Arc::try_unwrap(client) {
        let _ = client.close().await;
    }
    attachment.close().await;
    stopped
}

/// The host's loop until `stop` resolves.
async fn run(
    work: &HostWork,
    cluster_url: &str,
    stop: impl std::future::Future<Output = ()>,
) -> Result<(), Failure> {
    let http = reqwest::Client::builder()
        .timeout(Duration::from_secs(10))
        .build()?;
    let mut probe_state = ClusterProbe::default();
    let mut known = BTreeSet::new();
    let (mut runs, mut scans, mut probes, mut mesh) = (
        tokio::time::interval(RUN_EVERY),
        tokio::time::interval(SCAN_EVERY),
        tokio::time::interval(PROBE_EVERY),
        tokio::time::interval(MESH_EVERY),
    );
    for t in [&mut runs, &mut scans, &mut probes, &mut mesh] {
        t.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    }
    let mut last_wait = String::new();
    tokio::pin!(stop);
    loop {
        tokio::select! {
            () = &mut stop => {
                eprintln!("prism-worker: host stopping");
                return Ok(());
            }
            _ = runs.tick() => match work.run_held().await {
                Ok(_) => last_wait.clear(),
                // Said once per change, not every two seconds.
                Err(err) if err != last_wait => {
                    eprintln!("prism-worker: host requests: {err}");
                    last_wait = err;
                }
                Err(_) => {}
            },
            _ = scans.tick() => if probe_state.away() {
                work.scan().await;
            },
            _ = probes.tick() => {
                if let Some(away) = probe_state.observe(probe(&http, cluster_url).await) {
                    eprintln!(
                        "prism-worker: host: {cluster_url} {}",
                        if away {
                            "is unreachable: scanning this host's T3 until it answers"
                        } else {
                            "answers again: its leader scans; this host stops"
                        }
                    );
                }
            }
            _ = mesh.tick() => {
                if let Err(err) = work.register().await {
                    eprintln!("prism-worker: host registration failed: {err}");
                }
                let added = keep_mesh(&work.client, &mut known).await;
                if added > 0 {
                    eprintln!("prism-worker: host added {added} mesh peer(s)");
                }
                if let Err(err) = work.report_replica().await {
                    eprintln!("prism-worker: host replica report failed: {err}");
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env(vars: &[(&str, &str)]) -> impl Fn(&str) -> Option<String> {
        let vars: BTreeMap<String, String> = vars
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect();
        move |k| vars.get(k).cloned()
    }

    #[test]
    fn settings_need_a_machine_and_have_defaults() {
        assert!(HostSettings::from_env(env(&[])).is_err());
        assert!(HostSettings::from_env(env(&[("PRISM_HOST_MACHINE", "a b")])).is_err());
        let s = HostSettings::from_env(env(&[
            ("PRISM_HOST_MACHINE", "David-MB"),
            ("PRISM_HOST_ALIASES", "mb, macbook"),
            ("PRISM_HOST_T3_TOKEN", "mcp"),
        ]))
        .expect("settings");
        assert_eq!(s.machine, "david-mb");
        assert_eq!(s.aliases, ["mb", "macbook"]);
        assert_eq!(s.bind.port(), 7411);
        assert_eq!(s.advertise, "tcp://david-mb.netbird.cloud:7411");
        assert_eq!(s.cluster_url, "https://prism.quickme.at");
        assert_eq!(s.t3.origin, "http://127.0.0.1:3773");
        assert_eq!(s.t3.mcp_token.as_deref(), Some("mcp"));
        assert!(s.t3.client_token.is_none());
    }

    #[test]
    fn the_cluster_is_away_after_three_failures_and_back_at_once() {
        let mut p = ClusterProbe::default();
        assert_eq!(p.observe(false), None);
        assert_eq!(p.observe(false), None);
        assert_eq!(p.observe(false), Some(true));
        assert!(p.away());
        assert_eq!(p.observe(false), None);
        assert_eq!(p.observe(true), Some(false));
        assert_eq!(p.observe(false), None);
        assert!(!p.away());
    }

    #[tokio::test]
    async fn a_host_never_creates_a_database_of_its_own() {
        let dir = tempfile::tempdir().expect("tempdir");
        let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("loopback");
        let err = open_replica(
            &dir.path().display().to_string(),
            rocky_sdk::Network::Borrowed(attachment.transport()),
            env(&[]),
        )
        .await
        .err()
        .expect("refused");
        assert!(err.to_string().contains("PRISM_HOST_INVITATION"), "{err}");
        assert_eq!(std::fs::read_dir(dir.path()).expect("ls").count(), 0);
        attachment.close().await;
    }

    async fn loopback() -> rocky_tcp::Attachment {
        rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("loopback")
    }

    async fn wait_until<F, Fut>(what: &str, mut done: F)
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = bool>,
    {
        let deadline = std::time::Instant::now() + Duration::from_secs(120);
        while !done().await {
            assert!(
                std::time::Instant::now() < deadline,
                "timed out waiting for {what}"
            );
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }

    async fn join_host(
        dir: &Path,
        pod0: &PrismClient,
        machine: &str,
        attachment: &rocky_tcp::Attachment,
    ) -> Arc<PrismClient> {
        let invitation = pod0
            .invite(Some(&format!("prism-host-{machine}")))
            .await
            .expect("invite");
        let peers = pod0.contact().await.expect("contact");
        let vars = [
            ("PRISM_HOST_INVITATION", invitation.as_str()),
            ("PRISM_HOST_PEERS", peers.as_str()),
        ];
        Arc::new(
            open_replica(
                &dir.join(machine).display().to_string(),
                rocky_sdk::Network::Borrowed(attachment.transport()),
                env(&vars),
            )
            .await
            .expect("join"),
        )
    }

    /// Slice 2's acceptance, on loopback: two hosts and the cluster's pod 0.
    /// Both hosts become admins with the root key and find each other
    /// through the replica. Then the cluster goes away; a request written on
    /// david-mb for david-tp runs on david-tp, exactly once, and its outcome
    /// reaches david-mb without the cluster. Neither the other host nor a
    /// leader ever runs it again.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_request_written_on_one_host_runs_once_on_the_other_without_the_cluster() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let (a, b, c) = (loopback().await, loopback().await, loopback().await);
        let pod0 = PrismClient::open_or_create(
            dir.path().join("pod0").display().to_string(),
            rocky_sdk::Network::Borrowed(a.transport()).into(),
        )
        .await
        .expect("create");
        let root = std::fs::read_to_string(dir.path().join("pod0").join("prism-root.key"))
            .expect("root key");
        let mb = join_host(dir.path(), &pod0, "david-mb", &b).await;
        let tp = join_host(dir.path(), &pod0, "david-tp", &c).await;
        pod0.add_peers(vec![
            mb.contact().await.expect("contact"),
            tp.contact().await.expect("contact"),
        ])
        .await
        .expect("peers");

        // The root holder makes both hosts admins (they are the candidates
        // by their invitations' labels).
        wait_until("pod 0 lists both hosts as candidates", || async {
            matches!(pod0.members().await, Ok(rocky_prism::Members::Listed(m))
                if crate::admin::admin_candidates(&m).len() == 2)
        })
        .await;
        let rocky_prism::Members::Listed(members) = pod0.members().await.expect("members") else {
            panic!("pod 0 is an admin");
        };
        let promoted = pod0
            .make_admins(&crate::admin::admin_candidates(&members), &root)
            .await
            .expect("promote");
        assert!(
            promoted
                .iter()
                .all(|p| p.outcome == rocky_prism::PromotionOutcome::Promoted),
            "{promoted:?}"
        );
        for host in [&mb, &tp] {
            wait_until("a host learns it is an admin", || async {
                host.admin_status().await.is_ok_and(|s| s.admin)
            })
            .await;
        }

        let t3 = FakeT3::default();
        let t3_url = serve(t3.router()).await;
        let mb_work = HostWork::new(Arc::clone(&mb), "david-mb", HostT3::default());
        let tp_work = HostWork::new(
            Arc::clone(&tp),
            "david-tp",
            HostT3 {
                origin: t3_url.clone(),
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        mb_work.register().await.expect("register");
        tp_work.register().await.expect("register");
        // Each learns the other's contact from the replica (through pod 0
        // this once) and adds it: the mesh needs no list by hand.
        for (client, other) in [(&mb, "david-tp"), (&tp, "david-mb")] {
            wait_until("a host learns the other", || async {
                client
                    .hosts()
                    .await
                    .is_ok_and(|h| h.iter().any(|h| h.machine == other))
            })
            .await;
            assert_eq!(keep_mesh(client, &mut BTreeSet::new()).await, 1);
        }

        // The cluster goes away.
        pod0.close().await.expect("close pod 0");
        a.close().await;

        let now = chrono::Utc::now().timestamp();
        mb.request_agent(
            "req-1",
            "do",
            "@david-tp",
            "build it",
            "",
            "",
            "david-mb",
            now,
        )
        .await
        .expect("request");
        let written = mb
            .request_outcome(rocky_prism::RequestTable::AgentRequests, "req-1")
            .await
            .expect("read")
            .expect("written");
        assert_eq!(written.claimed_by.as_deref(), Some("host:david-tp"));
        // david-mb holds nothing of its own, and doesn't touch david-tp's.
        assert_eq!(mb_work.run_held().await.expect("mb"), 0);

        wait_until("david-tp receives the request", || async {
            tp.held_agent_requests("host:david-tp")
                .await
                .is_ok_and(|r| r.len() == 1)
        })
        .await;
        assert_eq!(tp_work.run_held().await.expect("tp runs it"), 1);
        assert_eq!(t3.launches.lock().expect("launches").len(), 1);
        let done = tp
            .request_outcome(rocky_prism::RequestTable::AgentRequests, "req-1")
            .await
            .expect("read")
            .expect("done");
        assert!(done.error.is_empty(), "{}", done.error);
        assert!(done.done_at.is_some());
        assert!(!done.thread_id.is_empty());
        wait_until("david-mb sees it done", || async {
            mb.request_outcome(rocky_prism::RequestTable::AgentRequests, "req-1")
                .await
                .ok()
                .flatten()
                .is_some_and(|r| r.done_at.is_some() && r.thread_id == done.thread_id)
        })
        .await;
        // The agent's row replicates in its own scope, maybe after the request.
        wait_until("the agent reaches david-mb", || async {
            mb.get_agent(&done.thread_id).await.ok().flatten().is_some()
        })
        .await;
        let agent = mb
            .get_agent(&done.thread_id)
            .await
            .expect("read")
            .expect("the agent reached david-mb");
        assert_eq!(agent.client, "david-tp");

        // Nothing runs it again: not the host, not the other host, and not
        // a leader once the cluster is back, however stale the claim.
        assert_eq!(tp_work.run_held().await.expect("again"), 0);
        assert_eq!(mb_work.run_held().await.expect("mb"), 0);
        let cfg = Arc::new(
            Config::parse(
                &serde_json::json!({"machines": {"david-tp": {"t3_url": t3_url}}}).to_string(),
            )
            .expect("config"),
        );
        let secrets: Secrets = Arc::new(|_: &str| Some("t3-token".to_string()));
        let hub = T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets));
        for replica in [&mb, &tp] {
            crate::agents::run_agent_requests(
                replica,
                &cfg,
                &hub,
                &Pusher::paused(Arc::clone(&secrets)),
                &secrets,
                "prism-worker-0",
                now + 24 * 3600,
                crate::leader::CLAIM_TIMEOUT_SECS,
            )
            .await
            .expect("leader pass");
        }
        assert_eq!(t3.launches.lock().expect("launches").len(), 1);

        // A follow-up for the agent goes to david-tp as well, and only there.
        mb.request_agent_message("msg-1", &done.thread_id, "go on", "david-mb", now)
            .await
            .expect("message");
        wait_until("david-tp receives the follow-up", || async {
            tp.held_agent_messages("host:david-tp")
                .await
                .is_ok_and(|r| r.len() == 1)
        })
        .await;
        assert_eq!(mb_work.run_held().await.expect("mb"), 0);
        assert_eq!(tp_work.run_held().await.expect("tp"), 1);

        drop((mb_work, tp_work));
        for client in [mb, tp] {
            Arc::try_unwrap(client)
                .ok()
                .expect("one holder")
                .close()
                .await
                .expect("close");
        }
        b.close().await;
        c.close().await;
    }

    /// While the cluster is away a host watches its own agents only.
    #[tokio::test]
    async fn a_host_scans_only_its_own_agents() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        for (thread, machine) in [("t-own", "david-tp"), ("t-other", "david-mm")] {
            client
                .save_agent(&rocky_prism::AgentRow {
                    thread_id: thread.into(),
                    target: machine.into(),
                    client: machine.into(),
                    host: machine.into(),
                    state: "active".into(),
                    next_check: 0,
                    ..Default::default()
                })
                .await
                .expect("agent");
        }
        let t3 = FakeT3::default();
        let work = HostWork::new(
            Arc::clone(&client),
            "david-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        work.scan().await;
        let own = client.get_agent("t-own").await.expect("get").expect("own");
        let other = client
            .get_agent("t-other")
            .await
            .expect("get")
            .expect("other");
        assert!(own.next_check > 0, "its own agent was checked");
        assert_eq!(other.next_check, 0, "another machine's agent is left alone");
        // A pusher that records nothing: the leader still posts later.
        assert!(client.pushed_keys().await.expect("keys").is_empty());
    }
}
