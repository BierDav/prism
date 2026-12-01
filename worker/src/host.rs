//! `prism host` (`prism-worker host`): a dev host's resident part of the
//! Prism mesh, so threads, approvals and requests keep flowing while the
//! cluster (prism.quickme.at and the worker pods) is down.
//!
//! - **Replica**: a Rocky replica of Prism's database, joined once with an
//!   invitation (`PRISM_HOST_INVITATION(_FILE)`) like a worker pod, with a
//!   rocky-tcp listener on the host's NetBird address.
//! - **Mesh**: the host registers its contact in the replica and refreshes
//!   its heartbeat there about once a minute (`rocky_prism::hosts`); every
//!   host and every worker adds every registered host's contact
//!   ([`keep_mesh`]), since Rocky syncs only with the peers it lists.
//!   `PRISM_HOST_PEERS(_FILE)` seeds the first peers.
//! - **Requests**: agent requests and follow-ups addressed to this machine
//!   are written already claimed as `host:<machine>` while its heartbeat is
//!   fresh; this host acknowledges each as it picks it up and runs it
//!   through its own T3 with the leader's code, cluster or not
//!   ([`HostWork::run_held`]). If it doesn't acknowledge within a minute, a
//!   device that can't reach the workers runs it; if its heartbeat goes
//!   stale, the leader takes it back ([`lead_hosts`]). Either launches into
//!   the same T3 with the same request-keyed `clientRequestId`, so T3 starts
//!   one thread.
//! - **Scans**: while the cluster is unreachable ([`Handover`]) the host
//!   runs the leader's T3 scans for its own T3 only: approvals, agents'
//!   questions, its own agents, and the owner's answers to approvals and
//!   questions on its T3 ([`HostWork::scan`]). It hands them back once the
//!   cluster answers again and the leader's heartbeat is newer than the
//!   outage.
//! - **Pushes**: only the leader posts. The host's pusher leaves each push as
//!   a pending-push row ([`Pusher::deferred`]), which the leader posts once
//!   it sees it, if what it announces still holds.
//! - **History**: the host is a Rocky admin like every worker pod (the root
//!   holder promotes it: `prism-worker make-admins`, [`crate::admin`]), so it
//!   seals during an outage. It never asks Rocky to compact; it watches its
//!   replica against [`HostRetention`] instead.
//! - **Its check**: the host keeps its replica's trouble in a file in its
//!   data directory ([`CHECK_FILE`]), never in the replica it may be about.
//!   `prism-worker host check` (`prism host check`) prints it and fails
//!   while it is bad, for the machine check `prism run prism-host-replica --
//!   prism host check`.

use crate::agents::{process_agent_message, process_agent_request};
use crate::auth;
use crate::config::{Config, MachineConfig};
use crate::leader::{CLAIM_TIMEOUT_SECS, Clock};
use crate::push::Pusher;
use crate::t3::{Secrets, T3Hub};
use rocky_prism::{
    HOST_STALE_SECS, HOST_WAIT_ALERT_SECS, HostEntry, HostEventReport, PrismClient, RequestTable,
    T3ClientSessionRow, host_claim,
};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// How often the host runs the requests it holds.
const RUN_EVERY: Duration = Duration::from_secs(2);
/// How often it scans its T3 while the cluster is away (the leader's pace).
const SCAN_EVERY: Duration = Duration::from_secs(30);
/// How often it asks whether the cluster answers.
const PROBE_EVERY: Duration = Duration::from_secs(15);
/// How often it refreshes its heartbeat, its mesh peers and its check.
const MESH_EVERY: Duration = Duration::from_secs(60);
/// The cluster counts as away after this many failed probes in a row...
const AWAY_AFTER: u32 = 3;
/// ...and as back after this many answered probes in a row.
const BACK_AFTER: u32 = 3;
/// Where the host keeps its replica without `PRISM_HOST_DATA`.
pub const DEFAULT_DATA_DIR: &str = "./local/prism-host";
/// The machine check a host reports its replica's trouble as.
pub const REPLICA_CHECK: &str = "prism-host-replica";
/// The check the leader raises for a host while requests wait for it.
pub const REQUESTS_CHECK: &str = "prism-host-requests";
/// The file in the data directory the host keeps its check in.
pub const CHECK_FILE: &str = "prism-host-check.json";
/// A check file older than this means the host stopped reporting.
const CHECK_STALE_SECS: i64 = 5 * 60;
/// A dropped write stays in the check this long after it was reported.
const DROP_REPORTED_SECS: i64 = 60 * 60;
/// The leader forgets a host whose heartbeat is this old (retired, renamed,
/// or a new data directory): no more mesh peer, nothing addressed to it.
pub const HOST_FORGET_SECS: i64 = 7 * 24 * 60 * 60;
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

/// When the host's replica counts as under retention pressure: its files
/// reach `percent` of `bytes`. Rocky beta.15 offers no production call to
/// compact or to read its retention limits, so the host only watches and
/// reports; the same thresholds are what it hands Rocky once Rocky prunes
/// on every replica (`set_retention_limits`). Rocky's defaults: 64 MiB and
/// 65 536 handles.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct HostRetention {
    pub percent: u64,
    pub bytes: u64,
    pub handles: u64,
}

impl Default for HostRetention {
    fn default() -> Self {
        Self {
            percent: 75,
            bytes: 64 * 1024 * 1024,
            handles: 65_536,
        }
    }
}

impl HostRetention {
    /// `PRISM_HOST_COMPACT_PERCENT`, `PRISM_HOST_RETENTION_BYTES` and
    /// `PRISM_HOST_RETENTION_HANDLES`, each defaulting to Rocky's.
    pub fn from_env(get: impl Fn(&str) -> Option<String>) -> Result<Self, String> {
        let d = Self::default();
        let num = |k: &str, default: u64| match get(k) {
            None => Ok(default),
            Some(v) => v
                .trim()
                .parse::<u64>()
                .ok()
                .filter(|n| *n > 0)
                .ok_or_else(|| format!("{k} must be a positive number")),
        };
        let percent = num("PRISM_HOST_COMPACT_PERCENT", d.percent)?;
        if percent > 100 {
            return Err("PRISM_HOST_COMPACT_PERCENT is a percentage (1-100)".into());
        }
        Ok(Self {
            percent,
            bytes: num("PRISM_HOST_RETENTION_BYTES", d.bytes)?,
            handles: num("PRISM_HOST_RETENTION_HANDLES", d.handles)?,
        })
    }

    /// Whether a replica of `bytes` is under pressure.
    pub fn pressed(&self, bytes: u64) -> bool {
        bytes.saturating_mul(100) >= self.bytes.saturating_mul(self.percent)
    }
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
    pub retention: HostRetention,
}

impl HostSettings {
    /// `PRISM_HOST_MACHINE` (required: fleet's host name), `PRISM_HOST_DATA`,
    /// `PRISM_HOST_BIND` (default 0.0.0.0:7411), `PRISM_HOST_ADVERTISE`
    /// (default tcp://<machine>.netbird.cloud:<port>), `PRISM_HOST_ALIASES`
    /// (only aliases the workers' config lists for this machine register;
    /// `cluster` and `auto` are refused), `PRISM_HOST_CLUSTER_URL` (default
    /// https://prism.quickme.at), `PRISM_HOST_T3_ORIGIN` (default
    /// http://127.0.0.1:3773), `PRISM_HOST_T3_TOKEN(_FILE)`,
    /// `PRISM_HOST_T3_CLIENT_TOKEN(_FILE)`, `PRISM_HOST_T3_ENVIRONMENT`, and
    /// [`HostRetention::from_env`].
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
            .map(rocky_prism::normalize_target)
            .filter(|a| !a.is_empty())
            .collect::<Vec<_>>();
        if let Some(bad) = aliases
            .iter()
            .find(|a| !rocky_prism::is_valid_device_name(a))
        {
            return Err(format!("PRISM_HOST_ALIASES: {bad:?} is not a DNS label"));
        }
        if let Some(bad) = aliases
            .iter()
            .find(|a| rocky_prism::RESERVED_TARGETS.contains(&a.as_str()) || **a == machine)
        {
            return Err(format!(
                "PRISM_HOST_ALIASES: {bad:?} is reserved (the workers' own targets, or this machine's name)"
            ));
        }
        let bind: SocketAddr = get("PRISM_HOST_BIND")
            .unwrap_or_else(|| "0.0.0.0:7411".into())
            .parse()
            .map_err(|err| format!("PRISM_HOST_BIND: {err}"))?;
        let advertise = get("PRISM_HOST_ADVERTISE")
            .unwrap_or_else(|| format!("tcp://{machine}.netbird.cloud:{}", bind.port()));
        let secret = |name: &str| auth::secret_from(name, |k| env(k));
        Ok(Self {
            data_dir: get("PRISM_HOST_DATA").unwrap_or_else(|| DEFAULT_DATA_DIR.into()),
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
            retention: HostRetention::from_env(get)?,
            machine,
            aliases,
            bind,
            advertise,
        })
    }
}

/// Whether the cluster answers, from probes of `<cluster>/health`: away
/// after [`AWAY_AFTER`] failures in a row, back after [`BACK_AFTER`]
/// answers in a row, so a cluster that answers now and then never flaps.
#[derive(Clone, Debug, Default)]
pub struct ClusterProbe {
    failures: u32,
    answers: u32,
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
            self.answers = self.answers.saturating_add(1);
        } else {
            self.answers = 0;
            self.failures = self.failures.saturating_add(1);
        }
        let away = if self.away {
            self.answers < BACK_AFTER
        } else {
            self.failures >= AWAY_AFTER
        };
        (away != self.away).then(|| {
            self.away = away;
            away
        })
    }
}

/// Who scans this host's T3: the host from the moment the cluster counts
/// as away, until the cluster counts as back **and** the leader's heartbeat
/// in the replica is newer than the moment the host took over. So the
/// leader is scanning again (its config reaches this T3, its replica syncs)
/// before the host stops.
#[derive(Clone, Debug, Default)]
pub struct Handover {
    probe: ClusterProbe,
    /// Since when (unix seconds) the host scans; `None` while the leader does.
    scanning_since: Option<i64>,
}

impl Handover {
    pub fn scanning(&self) -> bool {
        self.scanning_since.is_some()
    }

    /// Records a probe and the leader's last beat (`leader_seen`, unix
    /// seconds); `Some(scanning)` when that changed.
    pub fn observe(&mut self, answered: bool, leader_seen: Option<i64>, now: i64) -> Option<bool> {
        self.probe.observe(answered);
        let scanning = match self.scanning_since {
            None => self.probe.away(),
            Some(since) => self.probe.away() || leader_seen.is_none_or(|seen| seen < since),
        };
        if scanning == self.scanning() {
            return None;
        }
        self.scanning_since = scanning.then_some(now);
        Some(scanning)
    }
}

/// The host's check as it keeps it in [`CHECK_FILE`].
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostCheck {
    /// "ok" or "failed".
    pub status: String,
    pub summary: String,
    /// One line per trouble.
    #[serde(default)]
    pub trouble: Vec<String>,
    /// When the host wrote it (unix seconds).
    pub at: i64,
    /// Dropped writes already reported (and acknowledged in Rocky), each
    /// kept until `until`.
    #[serde(default)]
    pub drops: Vec<ReportedDrop>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReportedDrop {
    pub line: String,
    pub until: i64,
}

impl HostCheck {
    /// The check after this one at `now`: this replica's dropped writes
    /// (`drops`, each kept [`DROP_REPORTED_SECS`] from when it was first
    /// reported, as Rocky forgets it once acknowledged), its `blockers`, and
    /// retention `pressure`. Failed while any holds; every one ends by
    /// itself.
    pub fn next(
        self,
        drops: Vec<String>,
        blockers: Vec<String>,
        pressure: Option<String>,
        now: i64,
    ) -> HostCheck {
        let mut kept: Vec<ReportedDrop> =
            self.drops.into_iter().filter(|d| d.until > now).collect();
        for line in drops {
            if !kept.iter().any(|d| d.line == line) {
                kept.push(ReportedDrop {
                    line,
                    until: now + DROP_REPORTED_SECS,
                });
            }
        }
        let mut trouble: Vec<String> = kept.iter().map(|d| d.line.clone()).collect();
        trouble.extend(blockers);
        trouble.extend(pressure);
        HostCheck {
            status: if trouble.is_empty() { "ok" } else { "failed" }.into(),
            summary: trouble
                .first()
                .cloned()
                .unwrap_or_else(|| "Prism's replica is healthy".into()),
            trouble,
            at: now,
            drops: kept,
        }
    }

    /// The check `prism host check` reports at `now`: the file's, or failed
    /// when the host stopped writing it.
    pub fn at(&self, now: i64) -> HostCheck {
        if now - self.at > CHECK_STALE_SECS {
            return HostCheck {
                status: "failed".into(),
                summary: format!(
                    "prism host has not checked its replica for {} minutes: is it running?",
                    (now - self.at) / 60
                ),
                ..self.clone()
            };
        }
        self.clone()
    }
}

/// `prism-worker host check`: prints the host's check from
/// `<PRISM_HOST_DATA>/`[`CHECK_FILE`] and fails while it is bad or stale.
pub fn check_command(data_dir: &Path, now: i64, out: &mut impl std::io::Write) -> i32 {
    let check = match std::fs::read_to_string(data_dir.join(CHECK_FILE))
        .ok()
        .and_then(|t| serde_json::from_str::<HostCheck>(&t).ok())
    {
        Some(c) => c.at(now),
        None => HostCheck {
            status: "failed".into(),
            summary: format!(
                "prism host has written no check in {}: is it running?",
                data_dir.display()
            ),
            ..HostCheck::default()
        },
    };
    let _ = writeln!(out, "{}", check.summary);
    for line in &check.trouble {
        let _ = writeln!(out, "{line}");
    }
    i32::from(check.status != "ok")
}

/// One host's work on its replica.
pub struct HostWork {
    pub client: Arc<PrismClient>,
    pub machine: String,
    pub aliases: Vec<String>,
    pub t3: HostT3,
    pub now: Clock,
    pub data_dir: PathBuf,
    pub retention: HostRetention,
    /// Aliases already said to be refused, so each is logged once.
    refused: std::sync::Mutex<BTreeSet<String>>,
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
            data_dir: PathBuf::new(),
            retention: HostRetention::default(),
            refused: Default::default(),
        }
    }

    /// The claim this host's requests carry.
    pub fn claim(&self) -> String {
        host_claim(&self.machine)
    }

    async fn published_config(&self) -> Result<Option<Config>, String> {
        match self
            .client
            .get_setting(crate::direct::CONFIG_SETTING)
            .await
            .map_err(|e| e.to_string())?
        {
            Some(raw) => Config::parse(&raw).map(Some),
            None => Ok(None),
        }
    }

    async fn runner(&self) -> Result<Runner, String> {
        let mut cfg = self.published_config().await?.unwrap_or_default();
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
            pusher: Pusher::deferred(Arc::clone(&secrets)),
            cfg,
            secrets,
        })
    }

    /// Runs every request this host holds and hasn't finished: new agents,
    /// then follow-ups and stops. Each is acknowledged first
    /// ([`PrismClient::acknowledge_held`]), so no device takes it over.
    /// Returns how many it ran. Without an MCP session it runs none (they'd
    /// only fail); its registration then says it runs no requests, so none
    /// are addressed to it, and the leader takes back what it held.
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
            if !self
                .acknowledge(RequestTable::AgentRequests, &req.request_id, &claim, now)
                .await?
            {
                continue;
            }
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
            let now = (self.now)();
            if !self
                .acknowledge(RequestTable::AgentMessages, &msg.request_id, &claim, now)
                .await?
            {
                continue;
            }
            process_agent_message(&self.client, &r.hub, &claim, now, msg).await?;
            ran += 1;
        }
        Ok(ran)
    }

    async fn acknowledge(
        &self,
        table: RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
    ) -> Result<bool, String> {
        self.client
            .acknowledge_held(table, request_id, claim, now)
            .await
            .map_err(|e| e.to_string())
    }

    /// The leader's T3 scans for this host's T3 only: its approvals (with
    /// the client session), its agents' questions, its own agents, and the
    /// owner's answers to approvals and questions on its T3. Run while the
    /// cluster is away.
    pub async fn scan(&self) {
        let now = (self.now)();
        let r = match self.runner().await {
            Ok(r) => r,
            Err(err) => {
                eprintln!("prism-worker: host scan: {err}");
                return;
            }
        };
        if let Some(session) = self.client_session()
            && let Err(err) =
                crate::approvals::scan_session(&self.client, &r.pusher, &session, now).await
        {
            eprintln!("prism-worker: host approval scan failed: {err}");
        }
        if let Err(err) = self.answer_approvals(&r, now).await {
            eprintln!("prism-worker: host approval answers failed: {err}");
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
        if let Err(err) = self.answer_questions(&r, now).await {
            eprintln!("prism-worker: host question answers failed: {err}");
        }
        if let Err(err) =
            crate::agents::watch_agents_on(&self.client, &r.hub, &r.pusher, now, &self.machine)
                .await
        {
            eprintln!("prism-worker: host agent watcher failed: {err}");
        }
    }

    fn client_session(&self) -> Option<T3ClientSessionRow> {
        self.t3
            .client_token
            .as_ref()
            .map(|token| T3ClientSessionRow {
                machine: self.machine.clone(),
                origin: self.t3.origin.clone(),
                token: token.clone(),
                environment_id: self.t3.environment_id.clone(),
                expires_at: i64::MAX,
            })
    }

    /// The owner's answers to approvals on this host's T3, while the
    /// cluster is away: claimed as `host:<machine>` with the leader's guard
    /// (an unclaimed or stale row only), answered with the host's client
    /// session, and finished. T3 takes each decision once
    /// (`prism:approval:<id>`), so a device that answered too changes
    /// nothing. Returns how many it answered.
    pub async fn answer_approvals_now(&self) -> Result<usize, String> {
        let r = self.runner().await?;
        self.answer_approvals(&r, (self.now)()).await
    }

    async fn answer_approvals(&self, r: &Runner, now: i64) -> Result<usize, String> {
        let Some(session) = self.client_session() else {
            return Ok(0);
        };
        let claim = self.claim();
        let mut ran = 0;
        let rows = self
            .client
            .claimable_approval_answers(now - CLAIM_TIMEOUT_SECS)
            .await
            .map_err(|e| e.to_string())?;
        for req in rows {
            let mine = self
                .client
                .get_open_approval(&req.approval_id)
                .await
                .map_err(|e| e.to_string())?
                .is_some_and(|a| a.machine == self.machine);
            if !mine
                || !self
                    .client
                    .claim_approval_answer(&req.request_id, &claim, now, now - CLAIM_TIMEOUT_SECS)
                    .await
                    .map_err(|e| e.to_string())?
            {
                continue;
            }
            let error = crate::approvals::process_approval_answer(
                &self.client,
                &r.cfg,
                &r.pusher,
                &req,
                std::slice::from_ref(&session),
                now,
            )
            .await
            .err()
            .unwrap_or_default();
            self.client
                .finish_approval_answer(&req.request_id, &claim, (self.now)(), &error)
                .await
                .map_err(|e| e.to_string())?;
            ran += 1;
        }
        Ok(ran)
    }

    /// [`HostWork::answer_approvals_now`] for the agents' questions on this
    /// host's T3, through its MCP session.
    pub async fn answer_questions_now(&self) -> Result<usize, String> {
        let r = self.runner().await?;
        self.answer_questions(&r, (self.now)()).await
    }

    async fn answer_questions(&self, r: &Runner, now: i64) -> Result<usize, String> {
        if self.t3.mcp_token.is_none() {
            return Ok(0);
        }
        let claim = self.claim();
        let mut ran = 0;
        let rows = self
            .client
            .claimable_question_answers(now - CLAIM_TIMEOUT_SECS)
            .await
            .map_err(|e| e.to_string())?;
        for req in rows {
            let mine = self
                .client
                .get_open_question(&req.question_id)
                .await
                .map_err(|e| e.to_string())?
                .is_some_and(|q| q.client == self.machine);
            if !mine
                || !self
                    .client
                    .claim_question_answer(&req.request_id, &claim, now, now - CLAIM_TIMEOUT_SECS)
                    .await
                    .map_err(|e| e.to_string())?
            {
                continue;
            }
            let error = crate::questions::process_question_answer(
                &self.client,
                &r.hub,
                &r.pusher,
                &req,
                now,
            )
            .await
            .err()
            .unwrap_or_default();
            self.client
                .finish_question_answer(&req.request_id, &claim, (self.now)(), &error)
                .await
                .map_err(|e| e.to_string())?;
            ran += 1;
        }
        Ok(ran)
    }

    /// The aliases this host registers: those it was given that the
    /// workers' published config lists for this machine. Others are refused
    /// (said once each); none register before the config reached the host.
    async fn registered_aliases(&self) -> Vec<String> {
        if self.aliases.is_empty() {
            return Vec::new();
        }
        let known = match self.published_config().await {
            Ok(Some(cfg)) => cfg
                .machines
                .get(&self.machine)
                .map(|m| m.aliases.clone())
                .unwrap_or_default(),
            _ => return Vec::new(),
        };
        let mut out = Vec::new();
        for alias in &self.aliases {
            match rocky_prism::alias_refusal(alias, &known) {
                None => out.push(rocky_prism::normalize_target(alias)),
                Some(why) => {
                    let mut refused = self.refused.lock().expect("refused aliases");
                    if refused.insert(alias.clone()) {
                        eprintln!("prism-worker: host: alias refused: {why}");
                    }
                }
            }
        }
        out
    }

    /// Registers this host's contact in the replica and refreshes its
    /// heartbeat (written only when it changed, or about once a minute), so
    /// the others add it as a peer and address it requests.
    pub async fn register(&self) -> Result<(), String> {
        let now = (self.now)();
        let entry = HostEntry {
            machine: self.machine.clone(),
            aliases: self.registered_aliases().await,
            contact: self.client.contact().await.map_err(|e| e.to_string())?,
            node: self.client.node().await.map_err(|e| e.to_string())?,
            registered_at: now,
            seen_at: now,
            runs_requests: self.t3.mcp_token.is_some(),
        };
        self.client
            .register_host(&entry, now)
            .await
            .map(drop)
            .map_err(|e| e.to_string())
    }

    /// Checks the replica and keeps the result in [`CHECK_FILE`] (never in
    /// the replica, which may be the one refusing writes): this replica's
    /// own dropped writes (reported for [`DROP_REPORTED_SECS`], then
    /// acknowledged in Rocky so its alert ends), a seal rebootstrap or lost
    /// compaction, and retention pressure ([`HostRetention`]). Each is a
    /// condition that ends by itself.
    pub async fn report_replica(&self) -> Result<HostCheck, String> {
        let now = (self.now)();
        let path = self.data_dir.join(CHECK_FILE);
        let previous: HostCheck = std::fs::read_to_string(&path)
            .ok()
            .and_then(|t| serde_json::from_str(&t).ok())
            .unwrap_or_default();
        let status = self
            .client
            .rocky_status()
            .await
            .map_err(|e| e.to_string())?;
        let own = self.client.device_id().await.map_err(|e| e.to_string())?;
        let own_drops = crate::rocky_status::own_drops(status.alerts(), &own);
        let bytes = crate::rocky_status::replica_bytes(&self.data_dir);
        let pressure = self.retention.pressed(bytes).then(|| {
            format!(
                "the replica holds {} MiB, at least {}% of the {} MiB Rocky keeps; it shrinks only once Rocky compacts behind a seal",
                bytes / (1024 * 1024),
                self.retention.percent,
                self.retention.bytes / (1024 * 1024)
            )
        });
        let check = previous.next(
            own_drops.iter().map(|(_, line)| line.clone()).collect(),
            crate::rocky_status::replica_blockers(&status),
            pressure,
            now,
        );
        let text = serde_json::to_string_pretty(&check).map_err(|e| e.to_string())?;
        let tmp = path.with_extension("json.tmp");
        std::fs::write(&tmp, text)
            .and_then(|()| std::fs::rename(&tmp, &path))
            .map_err(|e| format!("writing {}: {e}", path.display()))?;
        // Reported in the file (each stays in the check for an hour): Rocky may end its
        // alert now, so it doesn't stay forever.
        for (token, _) in own_drops {
            if let Err(err) = self.client.acknowledge_drop(token).await {
                eprintln!("prism-worker: host: acknowledging a dropped write failed: {err}");
            }
        }
        Ok(check)
    }
}

/// The leader's duties for the hosts, every tick: takes back what a host
/// holds once its heartbeat is stale (or it runs no requests, or it isn't
/// registered at all), forgets hosts gone for [`HOST_FORGET_SECS`], and
/// raises a host's [`REQUESTS_CHECK`] while requests have waited for it
/// [`HOST_WAIT_ALERT_SECS`], resolving it once none do.
pub async fn lead_hosts(client: &PrismClient, now: i64) {
    let hosts = match client.hosts().await {
        Ok(h) => h,
        Err(err) => {
            eprintln!("prism-worker: reading the mesh's hosts failed: {err}");
            return;
        }
    };
    for host in hosts
        .iter()
        .filter(|h| now - h.last_seen() > HOST_FORGET_SECS)
    {
        let key = format!("{}{}", rocky_prism::HOST_SETTING_PREFIX, host.machine);
        match client.delete_setting(&key).await {
            Ok(_) => eprintln!(
                "prism-worker: forgot host {}, gone since {}",
                host.machine,
                host.last_seen()
            ),
            Err(err) => eprintln!(
                "prism-worker: forgetting host {} failed: {err}",
                host.machine
            ),
        }
    }
    let waits = match client.host_waits().await {
        Ok(w) => w,
        Err(err) => {
            eprintln!("prism-worker: reading the hosts' requests failed: {err}");
            return;
        }
    };
    let mut alerting = BTreeSet::new();
    for wait in &waits {
        let host = hosts.iter().find(|h| h.machine == wait.machine);
        if !host.is_some_and(|h| h.alive(now)) {
            match client.release_host_claims(&wait.machine).await {
                Ok(n) if n > 0 => eprintln!(
                    "prism-worker: took back {n} request(s) from host {}: {}",
                    wait.machine,
                    match host {
                        None => "it isn't registered".to_string(),
                        Some(h) if !h.runs_requests => "it runs no requests".to_string(),
                        Some(h) => format!("no heartbeat for {} s", now - h.last_seen()),
                    }
                ),
                Ok(_) => {}
                Err(err) => eprintln!(
                    "prism-worker: taking back host {}'s requests failed: {err}",
                    wait.machine
                ),
            }
            // Taken back: the leader runs them now.
            continue;
        }
        if now - wait.oldest >= HOST_WAIT_ALERT_SECS {
            alerting.insert(wait.machine.clone());
            let report = HostEventReport {
                check: REQUESTS_CHECK.into(),
                status: "failed".into(),
                summary: format!(
                    "{} request(s) have waited for prism host on {} for {} minutes",
                    wait.requests,
                    wait.machine,
                    (now - wait.oldest) / 60
                ),
                output: format!(
                    "Its heartbeat is fresh (stale after {HOST_STALE_SECS} s), but it hasn't finished them: check `prism host` and its T3 there."
                ),
                severity: "warning".into(),
                ..HostEventReport::default()
            };
            if let Err(err) = client.record_host_event(&wait.machine, report, now).await {
                eprintln!(
                    "prism-worker: reporting host {} failed: {err}",
                    wait.machine
                );
            }
        }
    }
    // Resolved once nothing waits that long (a no-op while none is open).
    let machines: BTreeSet<String> = hosts
        .iter()
        .map(|h| h.machine.clone())
        .chain(waits.iter().map(|w| w.machine.clone()))
        .collect();
    for machine in machines.difference(&alerting) {
        let report = HostEventReport {
            check: REQUESTS_CHECK.into(),
            status: "ok".into(),
            summary: "No request waits for this host".into(),
            ..HostEventReport::default()
        };
        if let Err(err) = client.record_host_event(machine, report, now).await {
            eprintln!("prism-worker: reporting host {machine} failed: {err}");
        }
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

/// `prism-worker host [check]` (`prism host [check]`): runs until SIGTERM
/// or Ctrl-C, or with `check`, prints the host's check and exits.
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
            "NOT a Rocky admin yet: it can't seal its history; promote it \
             (prism-worker make-admins)"
        },
    );
    if settings.t3.mcp_token.is_none() {
        eprintln!(
            "prism-worker: host: no T3 MCP session (PRISM_HOST_T3_TOKEN_FILE): it registers \
             as running no requests, so the workers keep running this machine's"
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
    work.data_dir = PathBuf::from(&settings.data_dir);
    work.retention = settings.retention;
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
    let mut handover = Handover::default();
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
    let mut last_check = String::new();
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
            _ = scans.tick() => if handover.scanning() {
                work.scan().await;
            },
            _ = probes.tick() => {
                let answered = probe(&http, cluster_url).await;
                let leader = work.client.leader_beat().await.ok().flatten().map(|b| b.seen_at);
                if let Some(scanning) = handover.observe(answered, leader, (work.now)()) {
                    eprintln!(
                        "prism-worker: host: {}",
                        if scanning {
                            format!("{cluster_url} is unreachable: scanning this host's T3 until it answers and its leader is back")
                        } else {
                            format!("{cluster_url} answers and its leader scans again; this host stops")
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
                match work.report_replica().await {
                    Ok(check) if check.summary != last_check => {
                        eprintln!("prism-worker: host check: {}: {}", check.status, check.summary);
                        last_check = check.summary;
                    }
                    Ok(_) => {}
                    Err(err) => eprintln!("prism-worker: host replica check failed: {err}"),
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
        assert_eq!(s.retention, HostRetention::default());
        // The workers' own targets and the machine's own name are no alias.
        for bad in ["cluster", "auto", "david-mb", "@Cluster"] {
            let err = HostSettings::from_env(env(&[
                ("PRISM_HOST_MACHINE", "david-mb"),
                ("PRISM_HOST_ALIASES", bad),
            ]))
            .expect_err(bad);
            assert!(err.contains("reserved"), "{bad}: {err}");
        }
        // Retention thresholds are settings.
        let s = HostSettings::from_env(env(&[
            ("PRISM_HOST_MACHINE", "david-mb"),
            ("PRISM_HOST_COMPACT_PERCENT", "50"),
            ("PRISM_HOST_RETENTION_BYTES", "1000"),
        ]))
        .expect("settings");
        assert_eq!((s.retention.percent, s.retention.bytes), (50, 1000));
        assert!(s.retention.pressed(500) && !s.retention.pressed(499));
        for (k, v) in [
            ("PRISM_HOST_COMPACT_PERCENT", "101"),
            ("PRISM_HOST_COMPACT_PERCENT", "0"),
            ("PRISM_HOST_RETENTION_BYTES", "lots"),
        ] {
            assert!(
                HostSettings::from_env(env(&[("PRISM_HOST_MACHINE", "david-mb"), (k, v)])).is_err(),
                "{k}={v}"
            );
        }
    }

    #[test]
    fn the_cluster_is_away_after_three_failures_and_back_after_three_answers() {
        let mut p = ClusterProbe::default();
        assert_eq!(p.observe(false), None);
        assert_eq!(p.observe(false), None);
        assert_eq!(p.observe(false), Some(true));
        assert!(p.away());
        // A cluster that answers now and then stays away.
        for _ in 0..3 {
            assert_eq!(p.observe(true), None);
            assert_eq!(p.observe(false), None);
        }
        assert_eq!(p.observe(true), None);
        assert_eq!(p.observe(true), None);
        assert_eq!(p.observe(true), Some(false));
        assert!(!p.away());
        // ...and one that fails now and then stays back.
        for _ in 0..3 {
            assert_eq!(p.observe(false), None);
            assert_eq!(p.observe(true), None);
        }
    }

    /// The host hands the scans back only when the cluster answers again
    /// and the leader has beaten since the host took over.
    #[test]
    fn the_host_hands_back_only_once_the_leader_beats_again() {
        let mut h = Handover::default();
        let old_beat = Some(100);
        for now in [1000, 1015] {
            assert_eq!(h.observe(false, old_beat, now), None);
        }
        assert_eq!(h.observe(false, old_beat, 1030), Some(true));
        assert!(h.scanning());
        // Back, but the leader hasn't beaten since: keep scanning.
        for now in [1045, 1060, 1075, 1090] {
            assert_eq!(h.observe(true, old_beat, now), None);
        }
        assert_eq!(h.observe(true, None, 1105), None);
        // A beat from before the outage isn't enough; one after it is.
        assert_eq!(h.observe(true, Some(1029), 1120), None);
        assert_eq!(h.observe(true, Some(1100), 1135), Some(false));
        assert!(!h.scanning());
        // The leader beating doesn't make the host stop while the cluster
        // still counts as away.
        let mut h = Handover::default();
        for now in [0, 15, 30] {
            h.observe(false, Some(now), now);
        }
        assert!(h.scanning());
        assert_eq!(h.observe(false, Some(45), 45), None);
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
        let secrets: Secrets =
            Arc::new(|name: &str| (name != "PRISM_PUSH_TOKEN").then(|| "t3-token".to_string()));
        let hub = T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets));
        for replica in [&mb, &tp] {
            crate::agents::run_agent_requests(
                replica,
                &cfg,
                &hub,
                &Pusher::new("", "", Arc::clone(&secrets)),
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
        // The host posts nothing itself: what it would push waits for the
        // leader as pending pushes, all about its own agent.
        assert!(client.pushed_keys().await.expect("keys").is_empty());
        for n in client.pending_pushes().await.expect("pending") {
            assert_ne!(n.agent_id, "t-other", "{n:?}");
        }
    }

    /// The host crashes after T3 launched the agent but before it recorded
    /// the finish. Restarted, it runs the request again: T3 keys the launch
    /// by the request, so the same thread comes back and there is one.
    #[tokio::test]
    async fn a_host_that_crashes_between_launch_and_finish_ends_with_one_thread() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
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
        let now = chrono::Utc::now().timestamp();
        // Registered as a host registers (this replica has no network, so
        // no contact of its own).
        let entry = HostEntry {
            machine: "david-tp".into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            registered_at: now,
            seen_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}david-tp", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                now,
            )
            .await
            .expect("register");
        client
            .request_agent(
                "req-1",
                "do",
                "david-tp",
                "build it",
                "",
                "",
                "david-pixel",
                now,
            )
            .await
            .expect("request");
        let held = client
            .held_agent_requests(&work.claim())
            .await
            .expect("held");
        assert_eq!(held.len(), 1);
        // The first run: acknowledged and launched, then the host died.
        assert!(
            client
                .acknowledge_held(RequestTable::AgentRequests, "req-1", &work.claim(), now)
                .await
                .expect("ack")
        );
        let r = work.runner().await.expect("runner");
        crate::agents::process_agent_request(
            &client,
            &r.cfg,
            &r.hub,
            &r.pusher,
            &r.secrets,
            "host:crashed-before-finishing",
            now,
            &held[0],
        )
        .await
        .expect("launched");
        assert_eq!(t3.launches.lock().expect("launches").len(), 1);
        let first_thread = t3
            .threads
            .lock()
            .expect("threads")
            .values()
            .next()
            .cloned()
            .expect("a thread");
        // Its finish never got recorded (claimed by another name above).
        assert!(
            client
                .request_outcome(RequestTable::AgentRequests, "req-1")
                .await
                .expect("read")
                .expect("row")
                .done_at
                .is_none()
        );

        // Restarted: it runs it again, and T3 hands back the same thread.
        assert_eq!(work.run_held().await.expect("again"), 1);
        assert_eq!(t3.launches.lock().expect("launches").len(), 2);
        assert_eq!(t3.distinct_threads(), 1);
        let done = client
            .request_outcome(RequestTable::AgentRequests, "req-1")
            .await
            .expect("read")
            .expect("row");
        assert!(done.done_at.is_some());
        assert_eq!(done.thread_id, first_thread);
        assert_eq!(work.run_held().await.expect("nothing left"), 0);
    }

    /// The host's check: only this replica's dropped writes count (an admin
    /// sees every node's), each stays failing for an hour after it was
    /// reported (Rocky forgets it once acknowledged) and then resolves by
    /// itself; a host that stops writing the check fails it.
    #[tokio::test]
    async fn the_host_check_reports_only_its_own_drops_and_resolves() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .expect("open"),
        );
        let own = client.device_id().await.expect("device");
        let other = {
            let other_dir = tempfile::tempdir().expect("tempdir");
            let c = PrismClient::open_or_create(other_dir.path().display().to_string(), None)
                .await
                .expect("open");
            let id = c.device_id().await.expect("device");
            c.close().await.expect("close");
            id
        };
        let drop_of = |node: &rocky_sdk::DeviceId, n: u8| -> rocky_sdk::Alert {
            let token = vec![n; 32];
            serde_json::from_value(serde_json::json!({
                "kind": {
                    "type": "write_dropped",
                    "token": token,
                    "node": node,
                    "reason": "constraint",
                },
                "since": null,
            }))
            .expect("alert")
        };
        let alerts = [drop_of(&other, 1), drop_of(&own, 2)];
        let mine = crate::rocky_status::own_drops(&alerts, &own);
        assert_eq!(
            mine.len(),
            1,
            "another node's drop is that node's to report"
        );
        assert!(mine[0].1.contains("this replica"));

        let lines: Vec<String> = mine.iter().map(|(_, l)| l.clone()).collect();
        let reported = HostCheck::default().next(lines.clone(), Vec::new(), None, 1000);
        assert_eq!(reported.status, "failed");
        // Acknowledged in Rocky, it's gone from the status, but the check
        // keeps it for an hour...
        let later = reported
            .clone()
            .next(Vec::new(), Vec::new(), None, 1000 + 60);
        assert_eq!(later.status, "failed");
        // ...and it doesn't extend itself when seen again.
        let again = later.next(lines, Vec::new(), None, 1000 + 120);
        assert_eq!(again.drops[0].until, 1000 + DROP_REPORTED_SECS);
        let resolved = again.next(Vec::new(), Vec::new(), None, 1000 + DROP_REPORTED_SECS);
        assert_eq!(resolved.status, "ok");
        assert!(resolved.drops.is_empty());
        let pressed = resolved.next(Vec::new(), Vec::new(), Some("full".into()), 5000);
        assert_eq!(
            (pressed.status.as_str(), pressed.summary.as_str()),
            ("failed", "full")
        );

        // The live replica: healthy, written to the file, never to the replica.
        let mut work = HostWork::new(Arc::clone(&client), "david-tp", HostT3::default());
        work.data_dir = dir.path().join("db");
        let alerts_before = client
            .list_alerts(rocky_prism::AlertFilter::All)
            .await
            .expect("alerts");
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "ok", "{check:?}");
        assert_eq!(
            client
                .list_alerts(rocky_prism::AlertFilter::All)
                .await
                .expect("alerts"),
            alerts_before
        );
        let mut out = Vec::new();
        let now = (work.now)();
        assert_eq!(check_command(&work.data_dir, now, &mut out), 0);
        assert!(String::from_utf8_lossy(&out).contains("healthy"));
        // The host stopped writing it: the check fails.
        let mut out = Vec::new();
        assert_eq!(
            check_command(&work.data_dir, now + CHECK_STALE_SECS + 60, &mut out),
            1
        );
        assert!(String::from_utf8_lossy(&out).contains("is it running"));
        assert_eq!(check_command(dir.path(), now, &mut Vec::new()), 1);
        // Retention pressure, with a tiny limit.
        work.retention = HostRetention {
            percent: 75,
            bytes: 1024,
            handles: 1,
        };
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "failed");
        assert!(check.summary.contains("compacts"), "{}", check.summary);
    }

    /// During an outage the host answers the owner's answers to its own
    /// T3's questions, once: claimed as the host, finished, and a second
    /// pass finds nothing. Another machine's question stays for others.
    #[tokio::test]
    async fn the_host_applies_answers_for_its_own_t3_once() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let t3 = FakeT3::default();
        let payload = serde_json::json!({"requestId": "q-1", "questions": [
            {"id": "note", "header": "Note", "question": "Anything else?"}
        ]});
        t3.pending
            .lock()
            .expect("pending")
            .insert("l1".into(), vec![("q-1".into(), payload.clone())]);
        let work = HostWork::new(
            Arc::clone(&client),
            "david-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        let now = chrono::Utc::now().timestamp();
        for (question, machine) in [("q-1", "david-tp"), ("q-2", "david-mm")] {
            client
                .upsert_open_question(&rocky_prism::QuestionRow {
                    question_id: question.into(),
                    thread_id: "l1".into(),
                    host: machine.into(),
                    client: machine.into(),
                    payload: payload.to_string(),
                    state: "open".into(),
                    created_at: now,
                    updated_at: now,
                    ..Default::default()
                })
                .await
                .expect("question");
            client
                .request_question_answer(
                    &format!("a-{question}"),
                    question,
                    r#"{"note": "yes"}"#,
                    "david-pixel",
                    now,
                )
                .await
                .expect("answer");
        }
        assert_eq!(work.answer_questions_now().await.expect("answers"), 1);
        assert_eq!(t3.responds.lock().expect("responds").len(), 1);
        let done = client
            .request_outcome(RequestTable::QuestionAnswers, "a-q-1")
            .await
            .expect("read")
            .expect("row");
        assert_eq!(done.claimed_by.as_deref(), Some("host:david-tp"));
        assert!(
            done.done_at.is_some() && done.error.is_empty(),
            "{}",
            done.error
        );
        let other = client
            .request_outcome(RequestTable::QuestionAnswers, "a-q-2")
            .await
            .expect("read")
            .expect("row");
        assert_eq!(other.claimed_by, None);
        assert_eq!(work.answer_questions_now().await.expect("again"), 0);
        assert_eq!(t3.responds.lock().expect("responds").len(), 1);
        // Without a client session it answers no approvals.
        assert_eq!(work.answer_approvals_now().await.expect("approvals"), 0);
    }

    async fn trouble(client: &PrismClient) -> Vec<String> {
        let status = client.rocky_status().await.expect("status");
        let own = client.device_id().await.expect("device");
        crate::rocky_status::replica_trouble(&status, &own)
    }

    async fn every_request(client: &PrismClient) -> BTreeSet<String> {
        let mut out = BTreeSet::new();
        for id in ["c1", "c2", "c3", "h1", "h2", "h3"] {
            if client
                .request_outcome(RequestTable::AgentRequests, id)
                .await
                .ok()
                .flatten()
                .is_some()
            {
                out.insert(id.to_string());
            }
        }
        out
    }

    /// What became of a partition: the requests each side has after the
    /// merge and the trouble each reports, and the host's check.
    struct Merge {
        pod0: BTreeSet<String>,
        host: BTreeSet<String>,
        pod0_trouble: Vec<String>,
        host_trouble: Vec<String>,
        host_check: HostCheck,
    }

    impl Merge {
        fn complete(&self) -> bool {
            let all: BTreeSet<String> = ["c1", "c2", "c3", "h1", "h2", "h3"]
                .map(String::from)
                .into();
            self.pod0 == all && self.host == all
        }

        /// No write lost silently: all of them on both sides and nothing to
        /// report, or the loss reported (by the host's check when the host
        /// is the one in trouble).
        fn nothing_lost_silently(&self) {
            eprintln!(
                "partition merge: pod 0 {:?} {:?}, host {:?} {:?}",
                self.pod0, self.pod0_trouble, self.host, self.host_trouble
            );
            if self.complete() {
                assert!(self.pod0_trouble.is_empty(), "{:?}", self.pod0_trouble);
                assert!(self.host_trouble.is_empty(), "{:?}", self.host_trouble);
                assert_eq!(self.host_check.status, "ok", "{:?}", self.host_check);
            } else {
                assert!(
                    !self.pod0_trouble.is_empty() || !self.host_trouble.is_empty(),
                    "a write was lost silently"
                );
                if !self.host_trouble.is_empty() {
                    assert_eq!(self.host_check.status, "failed", "{:?}", self.host_check);
                }
            }
        }
    }

    /// Owner decision 5: a host and pod 0 seal apart during a partition,
    /// then reconnect. Neither compacts (on Rocky beta.15 no Prism replica
    /// asks to, and the host never does on its own): the seals merge and
    /// every write is on both sides, with nothing to report.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_host_and_pod_0_seal_apart_and_merge_every_write() {
        let merge = partition_and_merge(false).await;
        merge.nothing_lost_silently();
        assert!(merge.complete(), "sealing alone loses nothing");
    }

    /// The worst case: pod 0 also compacts behind its seal during the
    /// partition. Whatever Rocky does with the rival seals, no write may be
    /// lost silently: a WriteDropped, SealRebootstrap or LostCompaction
    /// shows in the replicas' trouble and, for the host, in its check.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_compacting_pod_0_and_a_sealing_host_merge_without_losing_a_write_silently() {
        partition_and_merge(true).await.nothing_lost_silently();
    }

    async fn partition_and_merge(compact_pod0: bool) -> Merge {
        let dir = tempfile::tempdir().expect("tempdir");
        let pod0_dir = dir.path().join("pod0").display().to_string();
        let host_dir = dir.path().join("david-tp");
        let (a, b) = (loopback().await, loopback().await);
        let pod0 = PrismClient::open_or_create(
            pod0_dir.clone(),
            rocky_sdk::Network::Borrowed(a.transport()).into(),
        )
        .await
        .expect("create");
        let root = std::fs::read_to_string(dir.path().join("pod0").join("prism-root.key"))
            .expect("root key");
        let host = join_host(dir.path(), &pod0, "david-tp", &b).await;
        pod0.add_peers(vec![host.contact().await.expect("contact")])
            .await
            .expect("peers");
        wait_until("pod 0 lists the host", || async {
            matches!(pod0.members().await, Ok(rocky_prism::Members::Listed(m))
                if crate::admin::admin_candidates(&m).len() == 1)
        })
        .await;
        let rocky_prism::Members::Listed(members) = pod0.members().await.expect("members") else {
            panic!("pod 0 is an admin");
        };
        pod0.make_admins(&crate::admin::admin_candidates(&members), &root)
            .await
            .expect("promote");
        wait_until("the host is an admin", || async {
            host.admin_status().await.is_ok_and(|s| s.admin)
        })
        .await;
        let now = chrono::Utc::now().timestamp();
        pod0.request_agent("c1", "do", "", "before", "", "", "david-pixel", now)
            .await
            .expect("c1");
        wait_until("the host has c1", || async {
            every_request(&host).await.contains("c1")
        })
        .await;

        // The partition: both go offline and keep working apart.
        Arc::try_unwrap(host)
            .ok()
            .expect("one holder")
            .close()
            .await
            .expect("close");
        pod0.close().await.expect("close");
        a.close().await;
        b.close().await;
        let pod0 = PrismClient::open_or_create(pod0_dir.clone(), None)
            .await
            .expect("pod 0 offline");
        let host = PrismClient::open_or_create(host_dir.display().to_string(), None)
            .await
            .expect("host offline");
        for (client, ids) in [(&pod0, ["c2", "c3"]), (&host, ["h1", "h2"])] {
            for id in ids {
                client
                    .request_agent(id, "do", "", "apart", "", "", "david-pixel", now + 1)
                    .await
                    .expect("write");
            }
        }
        // Both seal what they wrote apart; pod 0 compacts too. The host
        // never compacts on its own (HostRetention only watches).
        pod0.seal_now().await.expect("pod 0 seals");
        host.seal_now().await.expect("the host seals");
        if compact_pod0 {
            pod0.compact_history().await.expect("pod 0 compacts");
        }
        host.request_agent(
            "h3",
            "do",
            "",
            "after its seal",
            "",
            "",
            "david-pixel",
            now + 2,
        )
        .await
        .expect("write");
        pod0.close().await.expect("close");
        host.close().await.expect("close");

        // They reconnect.
        let (a, b) = (loopback().await, loopback().await);
        let pod0 = PrismClient::open_or_create(
            pod0_dir,
            rocky_sdk::Network::Borrowed(a.transport()).into(),
        )
        .await
        .expect("pod 0 back");
        let host = Arc::new(
            open_replica(
                &host_dir.display().to_string(),
                rocky_sdk::Network::Borrowed(b.transport()),
                env(&[]),
            )
            .await
            .expect("host back"),
        );
        pod0.add_peers(vec![host.contact().await.expect("contact")])
            .await
            .expect("peers");
        host.add_peers(vec![pod0.contact().await.expect("contact")])
            .await
            .expect("peers");
        let all: BTreeSet<String> = ["c1", "c2", "c3", "h1", "h2", "h3"]
            .map(String::from)
            .into();
        // Wait for the merge; trouble may be passing (a rebootstrap that
        // clears once it syncs with an admin), so it ends the wait only once
        // it has lasted a minute.
        let start = std::time::Instant::now();
        loop {
            let merged = every_request(&pod0).await == all && every_request(&host).await == all;
            let reported = !trouble(&pod0).await.is_empty() || !trouble(&host).await.is_empty();
            if (merged && !reported) || (reported && start.elapsed() > Duration::from_secs(60)) {
                break;
            }
            assert!(
                start.elapsed() < Duration::from_secs(120),
                "neither merged nor reported: pod 0 has {:?}, the host {:?}",
                every_request(&pod0).await,
                every_request(&host).await
            );
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
        let mut work = HostWork::new(Arc::clone(&host), "david-tp", HostT3::default());
        work.data_dir = host_dir.clone();
        let merge = Merge {
            pod0: every_request(&pod0).await,
            host: every_request(&host).await,
            pod0_trouble: trouble(&pod0).await,
            host_trouble: trouble(&host).await,
            host_check: work.report_replica().await.expect("check"),
        };
        drop(work);
        Arc::try_unwrap(host)
            .ok()
            .expect("one holder")
            .close()
            .await
            .expect("close");
        pod0.close().await.expect("close");
        a.close().await;
        b.close().await;
        merge
    }
}
