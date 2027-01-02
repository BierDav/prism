//! `prism host` (`prism-worker host`): a dev host's resident Prism service.
//!
//! - **State**: a local SQLite database (`prism-state`) in `PRISM_HOST_DATA`.
//! - **Registration**: the host registers its machine name, aliases and health
//!   URL in local settings (`prism_state::hosts`).
//! - **Liveness**: the host answers `GET /health` on its NetBird address,
//!   port 7412 ([`crate::host_api::serve_api`], its own task, so nothing the host runs can
//!   hold it up). The workers and the hosts probe every registered host
//!   ([`watch_hosts`]) and keep what they found in memory.
//! - **HTTP API**: the same listeners serve the worker's API beside
//!   `/health` ([`crate::host_api`]): what machines, T3 and the devices call
//!   over NetBird, and the admin routes on loopback only.
//! - **Requests**: what a device asks of T3 arrives over that API
//!   ([`crate::device_api`]). Alert fixes for this machine are rows in local
//!   state; this host runs them through its own T3 ([`HostWork::run_held`]).
//! - **Scans**: every 30 seconds the host scans its local T3 for
//!   questions, agents, finished threads and projects ([`HostWork::scan`]).
//! - **Pushes**: only the configured job owner posts. Non-owner hosts leave
//!   pending pushes deferred.
//! - **Its check**: the host keeps its local store health in a file in its
//!   data directory ([`CHECK_FILE`]). `prism-worker host check` (`prism host check`)
//!   prints it and fails while it is bad.

use crate::auth;
use crate::config::{Config, MachineConfig};
use crate::leader::{CLAIM_TIMEOUT_SECS, Clock};
use crate::push::Pusher;
use crate::t3::{Secrets, T3Hub};
use prism_state::{
    HOST_HEALTH_PORT, HOST_PROBE_EVERY_SECS, HOST_STALE_SECS, HOST_TABLES, HOST_WAIT_ALERT_SECS,
    HostEntry, HostEventReport, HostLoad, HostState, PrismClient, Probe, RequestTable,
    T3ClientSessionRow, host_claim,
};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::net::{Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

type Failure = Box<dyn std::error::Error + Send + Sync>;

/// How often the host runs the requests it holds.
const RUN_EVERY: Duration = Duration::from_secs(2);
/// How often it scans its T3.
const SCAN_EVERY: Duration = Duration::from_secs(30);
/// How often it checks its registration, its mesh peers and its check.
const MESH_EVERY: Duration = Duration::from_secs(60);
/// How long one probe of a host's `/health` may take in all (name lookup,
/// connect and answer), whoever probes: the workers and the hosts every
/// [`HOST_PROBE_EVERY_SECS`], a device before it writes a request or takes
/// one over (its caller waits that long at most). Every prober's HTTP
/// client uses it too, so no client's own timeout differs. A probe that
/// times out connecting or waiting counts as failed, one lookup that does
/// as unknown.
pub const HOST_PROBE_TIMEOUT: Duration = Duration::from_secs(2);
/// How long the leader waits before it marks a host down in the replica
/// (once per outage), so the forget clock survives a change of leader.
const HOST_DOWN_MARK_SECS: i64 = 60 * 60;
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
/// The check fails once the host's registration has failed this long. A
/// replica that just started, or one waiting a few minutes for a peer to
/// fill in frames it depends on, registers again by itself; one that still
/// can't after 20 minutes (four check runs) is stuck, and the mesh no longer
/// sees this host as one it can address.
const REGISTRATION_STUCK_SECS: i64 = 20 * 60;
/// The leader forgets a host it has marked down this long ago (retired,
/// renamed, or a new data directory), and only when Rocky heard nothing from
/// its node in that time either ([`lead_hosts`]): its registration goes, so
/// nothing is addressed to it, and `make-admins` then demotes it, which ends
/// its Rocky identity and devices, so it is no peer and frees its admin
/// place. A month, so a laptop left in a drawer over the holidays stays.
pub const HOST_FORGET_SECS: i64 = 30 * 24 * 60 * 60;
/// How [`HostSettings::from_env`]'s error starts when it needs this
/// machine's NetBird address and there is none yet: `prism host` waits for
/// NetBird instead of failing.
pub const NO_NETBIRD: &str = "no NetBird address";
/// How often `prism host` looks for its NetBird address while it waits.
const NETBIRD_WAIT: Duration = Duration::from_secs(5);
/// NetBird's interface, whose address [`netbird_address`] prefers: `wt0` on
/// Linux, `utun100` on macOS (NetBird's defaults; Tailscale also hands out
/// addresses in 100.64.0.0/10, on `tailscale0` or another `utun`).
/// Where NetBird uses another interface (a phone, a custom `utun`),
/// [`NetbirdRoute::Interface`] never counts its route as up, so a no-route
/// probe stays `Unknown` there: the safe side, an acknowledged request is
/// then never taken over on it.
#[cfg(target_os = "macos")]
pub const NETBIRD_INTERFACE: &str = "utun100";
#[cfg(not(target_os = "macos"))]
pub const NETBIRD_INTERFACE: &str = "wt0";
/// The secret name the host's T3 MCP token goes by in its runner config.
const MCP_SECRET: &str = "PRISM_HOST_T3_MCP";

/// The host's own T3: where it is and the sessions the host uses with it.
#[derive(Clone, Debug, Default)]
pub struct HostT3 {
    /// T3's origin, e.g. http://127.0.0.1:3773 (no /mcp).
    pub origin: String,
    /// A full-access MCP session: launches, follow-ups, stops, questions.
    pub mcp_token: Option<String>,
    /// A client API session: favicons, retrying a run's preparation.
    pub client_token: Option<String>,
    /// The client session's environment ID.
    pub environment_id: String,
    /// Optional Unix expiry times supplied with the local credentials.
    pub mcp_expires_at: Option<i64>,
    pub client_expires_at: Option<i64>,
}

impl HostT3 {
    /// `machine`'s own T3 as a client API session, when it has one.
    pub(crate) fn client_session(&self, machine: &str) -> Option<T3ClientSessionRow> {
        self.client_token.as_ref().map(|token| T3ClientSessionRow {
            machine: machine.to_string(),
            origin: self.origin.clone(),
            token: token.clone(),
            environment_id: self.environment_id.clone(),
            expires_at: self.client_expires_at.unwrap_or(i64::MAX),
        })
    }
}

/// What `prism host` reads from its environment.
#[derive(Clone, Debug)]
pub struct HostSettings {
    pub machine: String,
    pub aliases: Vec<String>,
    pub data_dir: String,
    /// Where it serves `/health` ([`crate::host_api::serve_api`]): its NetBird address and
    /// loopback, unless `PRISM_HOST_HEALTH_BIND` says otherwise.
    pub health_binds: Vec<SocketAddr>,
    /// The URL others probe, as it registers it: on its NetBird address.
    pub health_url: String,
    /// Its NetBird name, registered for people to read only.
    pub dns_name: String,
    /// The cluster's URL, which the host API relays what only the cluster
    /// serves to (APKs, say).
    pub cluster_url: String,
    pub t3: HostT3,
}

impl HostSettings {
    /// `PRISM_HOST_MACHINE` (required: fleet's host name), `PRISM_HOST_DATA`,
    /// `PRISM_HOST_HEALTH_BIND` (comma-separated; default the NetBird address
    /// and 127.0.0.1, port 7412; a wildcard such as 0.0.0.0 only when set here),
    /// `PRISM_HOST_HEALTH_URL` (default http://<NetBird address>:<port>/health),
    /// `PRISM_HOST_ALIASES` (only aliases the workers' config lists for this
    /// machine register; `cluster` and `auto` are refused),
    /// `PRISM_HOST_T3_ORIGIN` (default http://127.0.0.1:3773),
    /// `PRISM_HOST_T3_TOKEN(_FILE)`, `PRISM_HOST_T3_CLIENT_TOKEN(_FILE)`, and
    /// `PRISM_HOST_T3_ENVIRONMENT`.
    ///
    /// `netbird` is this machine's NetBird address as found
    /// ([`netbird_address`]); `PRISM_HOST_NETBIRD_ADDRESS` overrides it.
    /// Every default above that needs it fails without it, with an error
    /// that starts with [`NO_NETBIRD`].
    pub fn from_env(
        env: impl Fn(&str) -> Option<String>,
        netbird: Option<Ipv4Addr>,
    ) -> Result<Self, String> {
        let get = |k: &str| env(k).filter(|v| !v.trim().is_empty());
        let machine = get("PRISM_HOST_MACHINE")
            .ok_or("PRISM_HOST_MACHINE must name this machine (fleet's host name)")?
            .trim()
            .to_lowercase();
        if !prism_state::is_valid_device_name(&machine) {
            return Err(format!("PRISM_HOST_MACHINE {machine:?} is not a DNS label"));
        }
        let aliases = get("PRISM_HOST_ALIASES")
            .unwrap_or_default()
            .split([',', ' '])
            .map(prism_state::normalize_target)
            .filter(|a| !a.is_empty())
            .collect::<Vec<_>>();
        if let Some(bad) = aliases
            .iter()
            .find(|a| !prism_state::is_valid_device_name(a))
        {
            return Err(format!("PRISM_HOST_ALIASES: {bad:?} is not a DNS label"));
        }
        if let Some(bad) = aliases
            .iter()
            .find(|a| prism_state::RESERVED_TARGETS.contains(&a.as_str()) || **a == machine)
        {
            return Err(format!(
                "PRISM_HOST_ALIASES: {bad:?} is reserved (the workers' own targets, or this machine's name)"
            ));
        }
        let netbird = match get("PRISM_HOST_NETBIRD_ADDRESS") {
            Some(a) => Some(
                a.trim()
                    .parse::<Ipv4Addr>()
                    .map_err(|err| format!("PRISM_HOST_NETBIRD_ADDRESS: {err}"))?,
            ),
            None => netbird,
        };
        let need = |what: &str| {
            netbird.ok_or_else(|| {
                format!(
                    "{NO_NETBIRD}: {what} defaults to this machine's NetBird address \
                     (100.64.0.0/10), and it has none; start NetBird, or set it"
                )
            })
        };
        let health_binds: Vec<SocketAddr> = match get("PRISM_HOST_HEALTH_BIND") {
            Some(list) => list
                .split(',')
                .map(str::trim)
                .filter(|b| !b.is_empty())
                .map(|b| {
                    b.parse()
                        .map_err(|err| format!("PRISM_HOST_HEALTH_BIND {b:?}: {err}"))
                })
                .collect::<Result<_, _>>()?,
            None => {
                let netbird = need("PRISM_HOST_HEALTH_BIND")?;
                vec![
                    SocketAddr::from((netbird, HOST_HEALTH_PORT)),
                    SocketAddr::from((Ipv4Addr::LOCALHOST, HOST_HEALTH_PORT)),
                ]
            }
        };
        if health_binds.is_empty() {
            return Err("PRISM_HOST_HEALTH_BIND names no address".into());
        }
        let health_url = match get("PRISM_HOST_HEALTH_URL") {
            Some(u) => u,
            None => format!(
                "http://{}:{}/health",
                need("PRISM_HOST_HEALTH_URL")?,
                health_binds[0].port()
            ),
        };
        let secret = |name: &str| auth::secret_from(name, |k| env(k));
        let expiry = |name| {
            get(name)
                .map(|raw| {
                    raw.trim()
                        .parse::<i64>()
                        .map_err(|_| format!("{name} must be a Unix timestamp"))
                })
                .transpose()
        };
        Ok(Self {
            data_dir: get("PRISM_HOST_DATA").unwrap_or_else(|| DEFAULT_DATA_DIR.into()),
            cluster_url: get("PRISM_HOST_CLUSTER_URL")
                .unwrap_or_default()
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
                mcp_expires_at: expiry("PRISM_HOST_T3_TOKEN_EXPIRES_AT")?,
                client_expires_at: expiry("PRISM_HOST_T3_CLIENT_TOKEN_EXPIRES_AT")?,
            },
            dns_name: format!("{machine}.netbird.cloud"),
            machine,
            aliases,
            health_binds,
            health_url,
        })
    }
}

/// Whether `ip` is in NetBird's range, 100.64.0.0/10 (which Tailscale's
/// CGNAT range shares).
pub fn in_netbird_range(ip: Ipv4Addr) -> bool {
    ip.octets()[0] == 100 && ip.octets()[1] & 0xc0 == 0x40
}

/// This machine's NetBird IPv4 address, or `None` while NetBird is down:
/// the address in 100.64.0.0/10 on NetBird's interface
/// ([`NETBIRD_INTERFACE`]), else the first in that range on any interface
/// (a NetBird with another interface name; Tailscale's would match too).
pub fn netbird_address() -> Option<Ipv4Addr> {
    let (preferred, fallback) = netbird_addresses();
    preferred.or(fallback)
}

fn netbird_addresses() -> (Option<Ipv4Addr>, Option<Ipv4Addr>) {
    let mut preferred = None;
    let mut fallback = None;
    // SAFETY: getifaddrs' list is read and freed here only.
    unsafe {
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut head) != 0 {
            return (None, None);
        }
        let mut cur = head;
        while !cur.is_null() {
            let ifa = &*cur;
            if !ifa.ifa_addr.is_null() && i32::from((*ifa.ifa_addr).sa_family) == libc::AF_INET {
                let sin = &*(ifa.ifa_addr as *const libc::sockaddr_in);
                let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                if in_netbird_range(ip) {
                    if !ifa.ifa_name.is_null()
                        && is_netbird_interface(std::ffi::CStr::from_ptr(ifa.ifa_name).to_bytes())
                    {
                        preferred = Some(ip);
                        break;
                    }
                    fallback.get_or_insert(ip);
                }
            }
            cur = ifa.ifa_next;
        }
        libc::freeifaddrs(head);
    }
    (preferred, fallback)
}

fn is_netbird_interface(name: &[u8]) -> bool {
    name == NETBIRD_INTERFACE.as_bytes() || cfg!(target_os = "linux") && name == b"nb-wt0"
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

/// The check's line while the host's registration has failed since `since`
/// for at least [`REGISTRATION_STUCK_SECS`] at `now`, with its last error.
fn registration_trouble(failing: Option<&(i64, String)>, now: i64) -> Option<String> {
    let (since, err) = failing?;
    (now - since >= REGISTRATION_STUCK_SECS).then(|| {
        format!(
            "the host could not register in the mesh for {} minutes, so no request reaches it: {err}",
            (now - since) / 60
        )
    })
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

/// `prism host drain` asks the running host, through this file in its data
/// directory, to get ready for a binary from before launch records: it gives
/// back the recorded fixes it holds to the leader, launches no more of them,
/// and its `/health` stops saying it runs `fixes`. It writes how
/// many recorded launches it still holds into the file. Deleting the file
/// ends the drain.
pub const DRAIN_FILE: &str = "prism-host-drain.json";

/// What the running host last wrote into [`DRAIN_FILE`].
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct DrainState {
    /// When `prism host drain` asked (unix seconds).
    pub asked_at: i64,
    /// When the running host last drained (0: not yet).
    pub seen_at: i64,
    /// The recorded launches it still holds.
    pub left: usize,
}

/// `prism host drain`: asks the running host to drain ([`DRAIN_FILE`]), or
/// says how far it got. Succeeds once the host holds no recorded launch:
/// only then may an older binary run on this machine.
pub fn drain_command(data_dir: &Path, now: i64, out: &mut impl std::io::Write) -> i32 {
    let path = data_dir.join(DRAIN_FILE);
    let state = std::fs::read_to_string(&path)
        .ok()
        .and_then(|t| serde_json::from_str::<DrainState>(&t).ok());
    let Some(state) = state else {
        let asked = DrainState {
            asked_at: now,
            ..DrainState::default()
        };
        let written = serde_json::to_string(&asked)
            .map_err(|e| e.to_string())
            .and_then(|t| std::fs::write(&path, t).map_err(|e| e.to_string()));
        if let Err(err) = written {
            let _ = writeln!(out, "writing {}: {err}", path.display());
            return 1;
        }
        let _ = writeln!(
            out,
            "Asked prism host to drain: it gives back its recorded launches and launches nothing more. Run `prism host drain` again until it says drained. Delete {} to stop draining.",
            path.display()
        );
        return 1;
    };
    if state.seen_at < state.asked_at {
        let _ = writeln!(
            out,
            "prism host hasn't drained yet (asked {} s ago): is it running?",
            now - state.asked_at
        );
        return 1;
    }
    if state.left > 0 {
        let _ = writeln!(
            out,
            "Draining: prism host still holds {} recorded launch(es); the leader takes them back.",
            state.left
        );
        return 1;
    }
    let _ = writeln!(
        out,
        "Drained: prism host holds no recorded launch. An older binary may run on this machine now."
    );
    0
}

/// One host's work on its replica.
pub struct HostWork {
    pub client: Arc<PrismClient>,
    pub machine: String,
    pub aliases: Vec<String>,
    pub t3: HostT3,
    pub now: Clock,
    pub data_dir: PathBuf,
    /// The URL others probe its `/health` at, as it registers it.
    pub health: String,
    /// Its NetBird name, registered for people to read only.
    pub dns_name: String,
    /// Aliases already said to be refused, so each is logged once.
    refused: std::sync::Mutex<BTreeSet<String>>,
    agent_watch: crate::agents::AgentWatchState,
    /// When each held request whose launch waits is tried again.
    retries: crate::launches::Retries,
    /// What its `/health` answers; [`HostWork::scan`] sets what it scans.
    pub advertised: SharedHealth,
    /// Lifecycle manager for Spaces hosted on this machine.
    pub space_lifecycle: crate::spaces::SpaceLifecycle,
    /// Where its workload records and load go (`run_records_url` in its
    /// local config); None: it only answers its load in `/health`.
    pub workload_log: Option<Arc<crate::workloads::WorkloadLog>>,
    /// Signing key (`PRISM_EVENT_KEY`) used to verify staged attachment references.
    pub event_key: Option<Vec<u8>>,
    /// [`HostWork::run_held`]'s runner, kept while the published config
    /// stays the same so its T3 MCP session is reused: a launch costs no
    /// new session handshake.
    requests_runner: tokio::sync::Mutex<Option<(Option<String>, Arc<Runner>)>>,
    /// Since when [`HostWork::register`] has failed, and its last error;
    /// `None` while it succeeds ([`HostWork::record_registration`]).
    registration_failing: std::sync::Mutex<Option<(i64, String)>>,
}

/// What [`HostWork::measure`] keeps between ticks.
#[derive(Default)]
pub struct Measuring {
    sampler: crate::host_load::Sampler,
    history: crate::host_load::LoadHistory,
    harvester: crate::workloads::Harvester,
    ticks: u64,
    running_threads: u32,
    running_spaces: u32,
    load_written_at: Option<i64>,
}

/// How often the host writes its load to ClickHouse.
const LOAD_WRITE_EVERY_SECS: i64 = 60;

/// The leader's code as this host runs it: the published config with only
/// this machine's T3 reachable, through the host's own session.
struct Runner {
    cfg: Arc<Config>,
    hub: T3Hub,
    pusher: Pusher,
}

impl HostWork {
    pub fn new(client: Arc<PrismClient>, machine: &str, t3: HostT3) -> Self {
        let advertised = Arc::new(std::sync::Mutex::new(HealthAnswer::new(machine, &t3)));
        Self {
            client,
            machine: machine.to_string(),
            aliases: Vec::new(),
            t3,
            now: Arc::new(|| chrono::Utc::now().timestamp()),
            data_dir: PathBuf::new(),
            health: String::new(),
            dns_name: String::new(),
            refused: Default::default(),
            agent_watch: Default::default(),
            retries: Default::default(),
            advertised,
            space_lifecycle: Default::default(),
            workload_log: None,
            event_key: None,
            requests_runner: Default::default(),
            registration_failing: Default::default(),
        }
    }

    /// Keeps how [`HostWork::register`] went at `now`, for the check
    /// ([`registration_trouble`]).
    pub fn record_registration(&self, result: &Result<(), String>, now: i64) {
        let mut failing = self
            .registration_failing
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *failing = match (result, failing.take()) {
            (Ok(()), _) => None,
            (Err(err), Some((since, _))) => Some((since, err.clone())),
            (Err(err), None) => Some((now, err.clone())),
        };
    }

    /// One tick of measuring, every [`prism_state::HOST_LOAD_EVERY_SECS`]:
    /// samples the host's load into `/health` and its history (written to
    /// ClickHouse once a minute), and every other tick reads its own T3's
    /// thread activity for the builds, tests and turns that ended
    /// ([`crate::workloads`]), each with the load while it ran. Runs
    /// whatever the leader hands this host: no other process reads this
    /// T3's activity.
    pub async fn measure(&self, m: &mut Measuring) {
        let now = (self.now)();
        if let Some(reading) = crate::host_load::read()
            && let Some(load) = m
                .sampler
                .sample(reading, m.running_threads, m.running_spaces, now)
        {
            m.history.push(load.clone());
            self.advertised
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .load = Some(load.clone());
            if let Some(log) = &self.workload_log
                && m.load_written_at
                    .is_none_or(|at| now - at >= LOAD_WRITE_EVERY_SECS)
            {
                log.load(&self.machine, &load);
                m.load_written_at = Some(now);
            }
        }
        m.ticks += 1;
        if m.ticks % 2 != 1 {
            return;
        }
        let spaces = self.client.list_spaces().await.unwrap_or_default();
        m.running_spaces = spaces
            .iter()
            .filter(|s| s.host == self.machine && s.status == prism_state::SPACE_RUNNING)
            .count() as u32;
        if self.t3.mcp_token.is_none() {
            return;
        }
        let r = match self.runner().await {
            Ok(r) => r,
            Err(err) => {
                eprintln!("prism-worker: host measuring: {err}");
                return;
            }
        };
        let round = m
            .harvester
            .round(&r.hub, &self.machine, &spaces, &m.history, now)
            .await;
        if let Some(n) = round.running_threads {
            m.running_threads = n;
        }
        if let Some(log) = &self.workload_log {
            log.workloads(&round.records);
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

    /// A T3 hub for Live's watches (`crate::live_watch::run_host`): its own
    /// T3 only, from the published config, as the scans use.
    pub(crate) async fn live_hub(&self) -> Result<T3Hub, String> {
        Ok(self.runner().await?.hub)
    }

    async fn runner(&self) -> Result<Runner, String> {
        let raw = self
            .client
            .get_setting(crate::direct::CONFIG_SETTING)
            .await
            .map_err(|e| e.to_string())?;
        self.runner_from(raw.as_deref())
    }

    /// [`Self::runner`] for [`Self::run_held`], kept across its runs while
    /// the published config is unchanged. The scans keep their own (an MCP
    /// session serves one call at a time, and a scan may take long).
    async fn requests_runner(&self) -> Result<Arc<Runner>, String> {
        let raw = self
            .client
            .get_setting(crate::direct::CONFIG_SETTING)
            .await
            .map_err(|e| e.to_string())?;
        let mut kept = self.requests_runner.lock().await;
        if let Some((seen, r)) = kept.as_ref()
            && *seen == raw
        {
            return Ok(Arc::clone(r));
        }
        let r = Arc::new(self.runner_from(raw.as_deref())?);
        *kept = Some((raw, Arc::clone(&r)));
        Ok(r)
    }

    fn runner_from(&self, raw: Option<&str>) -> Result<Runner, String> {
        let mut cfg = match raw {
            Some(raw) => Config::parse(raw)?,
            None => Config::default(),
        };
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
            hub: T3Hub::new(Arc::clone(&cfg), Arc::clone(&secrets))
                .local_only(self.machine.clone()),
            pusher: Pusher::deferred(secrets),
            cfg,
        })
    }

    /// Runs the fixes assigned to this host. Each is acknowledged first
    /// ([`PrismClient::acknowledge_held`]), so the leader leaves it alone
    /// for a claim timeout. One it acknowledged earlier and never finished
    /// (it crashed, or the run failed) runs again once that was
    /// [`CLAIM_TIMEOUT_SECS`] ago; T3 takes the retry's launch with the same
    /// `clientRequestId` on the same session as the same thread. Returns how
    /// many it ran. They require the local MCP session.
    pub async fn run_held(&self) -> Result<usize, String> {
        let claim = self.claim();
        let draining = self.drain(&claim).await?;
        let mut fixes = self
            .client
            .held_alert_actions(&claim)
            .await
            .map_err(|e| e.to_string())?;
        if draining {
            // An older binary takes over: it launches nothing more.
            fixes.clear();
        }
        if fixes.is_empty() || self.t3.mcp_token.is_none() {
            return Ok(0);
        }
        let r = self.requests_runner().await?;
        let mut ran = 0;
        for fix in &fixes {
            let now = (self.now)();
            if self
                .client
                .alert_by_key(&fix.alert)
                .await
                .map_err(|e| e.to_string())?
                .is_none()
                || !self
                    .take_up(RequestTable::AlertActions, &fix.request_id, &claim, now)
                    .await?
            {
                continue;
            }
            let key = crate::launches::retry_key(RequestTable::AlertActions, &fix.request_id);
            match crate::leader::run_alert_action(
                &self.client,
                &r.hub,
                &r.pusher,
                &self.now,
                &claim,
                fix,
            )
            .await
            {
                Ok(outcome) => {
                    self.retries.done(&key);
                    self.client
                        .finish_alert_action(&fix.request_id, &claim, (self.now)(), outcome)
                        .await
                        .map_err(|e| e.to_string())?;
                    ran += 1;
                }
                Err(why) => {
                    eprintln!(
                        "prism-worker: host {}: fix {} waits: {why}",
                        self.machine, fix.request_id
                    );
                    self.retries.wait(&key, now);
                }
            }
        }
        Ok(ran)
    }

    /// While `prism host drain` asks ([`DRAIN_FILE`]): gives back the
    /// recorded launches this host holds, says in its `/health` that it no
    /// longer runs `fixes`, and writes how many it still
    /// holds. Otherwise keeps its `/health` saying everything it runs.
    /// True while draining.
    async fn drain(&self, claim: &str) -> Result<bool, String> {
        let path = self.data_dir.join(DRAIN_FILE);
        let state = std::fs::read_to_string(&path)
            .ok()
            .map(|t| serde_json::from_str::<DrainState>(&t).unwrap_or_default());
        let mut runs = HealthAnswer::new(&self.machine, &self.t3).runs;
        if state.is_some() {
            runs.retain(|r| !r.starts_with("fixes"));
        }
        {
            let mut advertised = self
                .advertised
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if advertised.runs != runs {
                eprintln!("prism-worker: host: runs {}", runs.join(", "));
                advertised.runs = runs;
            }
        }
        let Some(mut state) = state else {
            return Ok(false);
        };
        let now = (self.now)();
        let err = |e: prism_state::PrismError| e.to_string();
        // Whatever it acknowledged lately: nothing runs here any more.
        let fixes = self
            .client
            .release_host_claims(&self.machine, i64::MAX, &[RequestTable::AlertActions], true)
            .await
            .map_err(err)?;
        if fixes > 0 {
            eprintln!(
                "prism-worker: host {}: draining, gave back {fixes} fix(es)",
                self.machine
            );
        }
        let left = self
            .client
            .held_requests(RequestTable::AlertActions, claim)
            .await
            .map_err(err)?
            .len();
        if state.seen_at == 0 || state.left != left || now - state.seen_at >= 60 {
            state.seen_at = now;
            state.left = left;
            let text = serde_json::to_string(&state).map_err(|e| e.to_string())?;
            std::fs::write(&path, text).map_err(|e| format!("writing {}: {e}", path.display()))?;
        }
        Ok(true)
    }

    /// Whether to run a held request that launches a thread now. One that
    /// waits in this process ([`crate::launches::Retries`]), or has a
    /// launch record (no leader takes over a launch it started), isn't
    /// acknowledged again: it runs when its backoff allows, writing nothing.
    /// One waiting for the owner's answer doesn't run. Others are
    /// acknowledged as before ([`HostWork::acknowledge`]).
    async fn take_up(
        &self,
        table: RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
    ) -> Result<bool, String> {
        let key = crate::launches::retry_key(table, request_id);
        if !self.retries.due(&key, now) {
            return Ok(false);
        }
        // It waited in this process: acknowledged when it first ran.
        if self.retries.waiting(&key) {
            return Ok(true);
        }
        match self
            .client
            .launch_record(table, request_id)
            .await
            .map_err(|e| e.to_string())?
        {
            Some(r) if r.state == prism_state::LaunchState::Uncertain => Ok(false),
            Some(_) => Ok(true),
            None => self.acknowledge(table, request_id, claim, now).await,
        }
    }

    async fn acknowledge(
        &self,
        table: RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
    ) -> Result<bool, String> {
        self.client
            .acknowledge_held(table, request_id, claim, now, now - CLAIM_TIMEOUT_SECS)
            .await
            .map_err(|e| e.to_string())
    }

    /// What this host scans itself: its T3 with an MCP session. Every `prism host` owns its own local T3 scans.
    fn scans(&self) -> Vec<String> {
        let mut scans = Vec::new();
        if self.t3.mcp_token.is_some() {
            scans.push(prism_state::SCAN_T3.to_string());
        }
        scans
    }

    /// Scans its own T3 every 30 seconds, whether the cluster is reachable
    /// or not, and says in `/health` what it scans ([`HostWork::scans`]),
    /// which is what the leader and the writers go by: the leader leaves
    /// those scans to it, and answers and fixes are routed to it.
    pub async fn scan(&self) {
        let now = (self.now)();
        let r = match self.runner().await {
            Ok(r) => r,
            Err(err) => {
                eprintln!("prism-worker: host scan: {err}");
                return;
            }
        };
        let scans = self.scans();
        {
            let mut advertised = self
                .advertised
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if advertised.scans != scans {
                eprintln!(
                    "prism-worker: host: scans {}",
                    if scans.is_empty() {
                        "nothing itself: the leader's published config leaves the scans to the leader".to_string()
                    } else {
                        scans.join(" and ")
                    }
                );
                advertised.scans = scans.clone();
            }
        }
        if scans.is_empty() {
            return;
        }
        if self.t3.mcp_token.is_some() {
            let listing = crate::threads::list_active_on(&r.hub, &self.machine).await;
            let sessions: Vec<_> = self.client_session().into_iter().collect();
            crate::leader::scan_threads(&self.client, &r.hub, &r.pusher, &listing, &sessions, now)
                .await;
            if let Err(err) = self
                .agent_watch
                .scan(&self.client, &r.hub, &sessions, now, |a| {
                    crate::agents::agent_host(a) == self.machine
                })
                .await
            {
                eprintln!("prism-worker: host agent watcher failed: {err}");
            }
            if let Err(err) =
                crate::agents::refresh_machine(&self.client, &r.cfg, &self.machine, now).await
            {
                eprintln!("prism-worker: host machine refresh failed: {err}");
            }
            if let Err(err) =
                crate::agents::refresh_machine_projects(&self.client, &r.hub, &self.machine, now)
                    .await
            {
                eprintln!("prism-worker: host project refresh failed: {err}");
            }
        }
        for (kind, expiry) in [
            ("MCP", self.t3.mcp_expires_at),
            ("client API", self.t3.client_expires_at),
        ] {
            if let Some(expiry) = expiry.filter(|at| *at > 0 && *at - now < 5 * 86_400) {
                let n = prism_state::Notification {
                    kind: "notice".into(),
                    key: format!(
                        "notice:host-t3-expiry:{}:{kind}:{expiry}:{}",
                        self.machine,
                        now / 86_400
                    ),
                    time: now,
                    title: format!("T3 {kind} credential on {} expires soon", self.machine),
                    body: format!("Check T3 {kind} credential renewal on {}.", self.machine),
                    ..Default::default()
                };
                if let Err(err) = r.pusher.deliver(&self.client, &[n], now).await {
                    eprintln!("prism-worker: host expiry reminder failed: {err}");
                }
            }
        }
        crate::leader::prune_scans(&self.client, now).await;
    }

    fn client_session(&self) -> Option<T3ClientSessionRow> {
        self.t3.client_session(&self.machine)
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
            match prism_state::alias_refusal(alias, &known) {
                None => out.push(prism_state::normalize_target(alias)),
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

    /// Registers this host's node and health URL in the local store.
    /// Written only when one of them changed; never a heartbeat.
    pub async fn register(&self) -> Result<(), String> {
        let now = (self.now)();
        let entry = HostEntry {
            machine: self.machine.clone(),
            aliases: self.registered_aliases().await,
            contact: String::new(),
            node: self.client.node().await.map_err(|e| e.to_string())?,
            health: self.health.clone(),
            dns_name: self.dns_name.clone(),
            registered_at: now,
            runs_requests: self.t3.mcp_token.is_some(),
        };
        self.client
            .register_host(&entry, now)
            .await
            .map(drop)
            .map_err(|e| e.to_string())
    }

    /// Checks the local SQLite store and registration status, keeping the result
    /// in [`CHECK_FILE`].
    pub async fn report_replica(&self) -> Result<HostCheck, String> {
        let now = (self.now)();
        let path = self.data_dir.join(CHECK_FILE);
        let previous: HostCheck = std::fs::read_to_string(&path)
            .ok()
            .and_then(|t| serde_json::from_str(&t).ok())
            .unwrap_or_default();
        let mut blockers = Vec::new();
        if let Err(err) = self.client.ping().await {
            blockers.push(format!("local SQLite store check failed: {err}"));
        }
        let registration = self
            .registration_failing
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        blockers.extend(registration_trouble(registration.as_ref(), now));
        let check = previous.next(Vec::new(), blockers, None, now);
        let text = serde_json::to_string_pretty(&check).map_err(|e| e.to_string())?;
        let tmp = path.with_extension("json.tmp");
        std::fs::write(&tmp, text)
            .and_then(|()| std::fs::rename(&tmp, &path))
            .map_err(|e| format!("writing {}: {e}", path.display()))?;
        Ok(check)
    }
}

/// The leader's duties for the hosts, every tick, decided from this
/// replica's own probes of their `/health` ([`watch_hosts`]), which write
/// nothing, with Rocky's own view as a veto ([`prism_state::RockyView`]).
/// A host counts as **down** only on positive evidence: its probes have
/// failed for [`HOST_STALE_SECS`] (each one reached its address and failed,
/// or found no route to its NetBird address while this prober's NetBird
/// worked and another host answered, see [`judge_no_route`]; a name that
/// didn't resolve or any other missing route says nothing, see
/// [`probe_host`]) **and** Rocky heard nothing from its node in that time,
/// directly or through a relayed health report, and has no link to it open.
/// While this replica can't read Rocky's status, nothing is down.
///
/// - It takes back what a host holds while it is down, runs no requests, or
///   isn't registered at all, except requests the host acknowledged less
///   than [`CLAIM_TIMEOUT_SECS`] ago: it may be launching them right now.
///   Until this replica has probed a host that long (a new leader), it takes
///   back nothing.
/// - It marks a host down in the replica once this replica has seen it down
///   for [`HOST_DOWN_MARK_SECS`] (one write per outage, cleared when it
///   answers again, which also takes back a retired mark naming its node).
///   A host whose probes say nothing ([`HostState::Unknown`]: no name, no
///   route from here) gets the same mark once it hasn't answered for
///   [`HOST_DOWN_MARK_SECS`] and Rocky heard nothing from it for
///   [`HOST_STALE_SECS`]; nothing it holds is taken back on that account,
///   but a host gone for good is forgotten in the end.
/// - It forgets a host ([`forget_host`]) only when all of these hold: it is
///   down now, or its probes have said nothing all along, and it hasn't
///   answered for [`HOST_DOWN_MARK_SECS`] in this replica's own probes; its
///   down mark is over [`HOST_FORGET_SECS`] old; Rocky has heard
///   nothing from its node for all of [`HOST_FORGET_SECS`]; this replica's
///   own view isn't broken (it exchanged with some peer in the last
///   [`prism_state::PEER_VIEW_SECS`]); and another registered host answers
///   right now, so an outage of everything (this replica's NetBird, say)
///   forgets nobody. A mesh with a single host therefore never forgets it
///   by itself. Its registration goes, and the root holder's next
///   `make-admins` run demotes it, ending its identity and devices.
/// - It raises a host's [`REQUESTS_CHECK`] while requests have waited for
///   it [`HOST_WAIT_ALERT_SECS`], and resolves it once none do. Its text
///   changes only when the requests do, and an unchanged alert is not
///   written again.
///
/// These duties need the leader, which until P10 step 5 is a cluster pod
/// holding the Kubernetes Lease: while no pod leads, nothing is taken back
/// from a down host (devices still take over), hosts' pending pushes wait,
/// and the check isn't raised.
pub async fn lead_hosts(client: &PrismClient, now: i64, owner: &str) {
    let hosts = match client.hosts().await {
        Ok(h) => h,
        Err(err) => {
            eprintln!("prism-worker: reading registered hosts failed: {err}");
            return;
        }
    };
    // Hosts whose claims can be released, with the reason.
    let mut down: BTreeMap<String, String> = BTreeMap::new();
    for host in &hosts {
        match client.host_state(&host.machine, now) {
            HostState::Live => {
                if let Err(err) = client.clear_host_down(&host.machine).await {
                    eprintln!(
                        "prism-worker: clearing host {}'s down mark failed: {err}",
                        host.machine
                    );
                }
                if let Err(err) = client.unretire(&host.machine, &host.node).await {
                    eprintln!(
                        "prism-worker: clearing host {}'s retired mark failed: {err}",
                        host.machine
                    );
                }
            }
            state @ (HostState::Unknown | HostState::Down) => {
                let since = match state {
                    HostState::Down => client
                        .host_failing_since(&host.machine)
                        .unwrap_or(now - HOST_STALE_SECS),
                    _ => match client.host_silent_since(&host.machine) {
                        Some(since) if now - since >= HOST_DOWN_MARK_SECS => since,
                        _ => continue,
                    },
                };
                if state == HostState::Down {
                    down.insert(
                        host.machine.clone(),
                        format!("its health probes have failed for {} s", now - since),
                    );
                }
                if now - since < HOST_DOWN_MARK_SECS {
                    continue;
                }
                if let Err(err) = client.mark_host_down(&host.machine, since).await {
                    eprintln!(
                        "prism-worker: marking host {} down failed: {err}",
                        host.machine
                    );
                }
                let marked = client.host_down_since(&host.machine).await.ok().flatten();
                if marked.is_some_and(|since| now - since >= HOST_FORGET_SECS)
                    && client.other_host_answered_since(&host.machine, now - HOST_STALE_SECS)
                    && forget_host(client, host, now).await
                {
                    down.insert(host.machine.clone(), "its registration was retired".into());
                }
            }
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
        // A host rolled back to an older binary, or draining, doesn't say it
        // runs fixes: the leader looks for their threads itself, never
        // launching one elsewhere (`crate::launches`).
        let cannot_run = |h: &HostEntry| {
            client.host_state(&h.machine, now) == HostState::Live
                && !client.host_scans(&h.machine, prism_state::RUNS_FIXES)
        };
        // A down host keeps the launches it started: it looks for their
        // threads itself when it is back.
        let take_back = match host {
            // Imported claims live only in the owner's database. Preserve the
            // launch record so recovery looks up the original thread first.
            _ if !wait.machine.eq_ignore_ascii_case(owner) => Some((
                "the remote host has independent storage".to_string(),
                HOST_TABLES.to_vec(),
                true,
            )),
            None => Some((
                "it isn't registered".to_string(),
                HOST_TABLES.to_vec(),
                true,
            )),
            Some(h) if down.contains_key(&h.machine) => {
                Some((down[&h.machine].clone(), HOST_TABLES.to_vec(), false))
            }
            Some(h) if !h.runs_requests => Some((
                "it runs no requests".to_string(),
                HOST_TABLES.to_vec(),
                true,
            )),
            Some(h) => cannot_run(h).then(|| {
                (
                    "its /health doesn't say it runs them".to_string(),
                    HOST_TABLES.to_vec(),
                    true,
                )
            }),
        };
        if let Some((why, tables, with_launches)) = take_back {
            match client
                .release_host_claims(
                    &wait.machine,
                    now - CLAIM_TIMEOUT_SECS,
                    &tables,
                    with_launches,
                )
                .await
            {
                Ok(n) if n > 0 => eprintln!(
                    "prism-worker: took back {n} request(s) from host {}: {why}",
                    wait.machine,
                ),
                Ok(_) => {}
                Err(err) => eprintln!(
                    "prism-worker: taking back host {}'s requests failed: {err}",
                    wait.machine
                ),
            }
            // Taken back: the leader runs them now (what the host
            // acknowledged lately stays the host's for its claim timeout).
            continue;
        }
        if now - wait.oldest >= HOST_WAIT_ALERT_SECS {
            alerting.insert(wait.machine.clone());
            let oldest = chrono::DateTime::from_timestamp(wait.oldest, 0)
                .map(|t| t.format("%Y-%m-%d %H:%M UTC").to_string())
                .unwrap_or_default();
            let report = HostEventReport {
                check: REQUESTS_CHECK.into(),
                status: "failed".into(),
                summary: format!(
                    "{} request(s) wait for prism host on {}, the oldest since {oldest}",
                    wait.requests, wait.machine,
                ),
                output: REQUESTS_WAIT_TEXT.into(),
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

/// Keep the text stable as probes change while requests are still waiting.
const REQUESTS_WAIT_TEXT: &str =
    "The requests are still assigned to the host. Check `prism host` and its T3.";

/// Forgets a host gone for [`HOST_FORGET_SECS`] ([`lead_hosts`] says when)
/// ([`PrismClient::retire_host`]): its registration and down mark go, so
/// nothing is addressed to it.
async fn forget_host(client: &PrismClient, host: &HostEntry, now: i64) -> bool {
    if let Err(err) = client.retire_host(&host.machine, &host.node, now).await {
        eprintln!(
            "prism-worker: forgetting host {} failed: {err}",
            host.machine
        );
        return false;
    }
    eprintln!(
        "prism-worker: forgot host {} (node {}), gone for over {} days",
        host.machine,
        host.node,
        HOST_FORGET_SECS / 86_400,
    );
    true
}

/// What a host's `/health` answers: its machine name, and what this binary
/// scans and answers itself ([`prism_state::SCAN_T3`];
/// empty, and left out, on a binary from
/// before P10 step 6 or while the leader's published config doesn't take
/// it yet, see [`HostWork::scan`]). Its Rocky node key and the rest are in
/// its registration, for the replica's members only. Probers keep `scans`
/// in memory with the answer, so a host rolled back to an older binary is
/// scanned by the leader again on the next probe, with nothing replicated
/// to change.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HealthAnswer {
    pub machine: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub scans: Vec<String>,
    /// What this binary can run of what it holds: `fixes` and
    /// `fixes-anywhere` with an MCP session. Whatever the published config
    /// says, so a leader can take back what a host rolled back to an older
    /// binary (which says nothing) can't run ([`lead_hosts`]).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub runs: Vec<String>,
    /// Whether it leads the mesh now ([`crate::mesh::Answer::leading`]);
    /// left out while it doesn't, so a host outside the election answers
    /// as before.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub leading: bool,
    /// Its live load ([`HostLoad`], sampled every
    /// [`prism_state::HOST_LOAD_EVERY_SECS`] by [`crate::host_load`]); left
    /// out before the first sample and by older binaries. Probers keep it
    /// in memory ([`PrismClient::note_host_load`]), so the leader knows
    /// every host's load without a replicated write.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub load: Option<HostLoad>,
}

impl HealthAnswer {
    /// The answer of a host with these sessions, before its first scan.
    pub fn new(machine: &str, t3: &HostT3) -> Self {
        let mut runs = Vec::new();
        if t3.mcp_token.is_some() {
            runs.extend(["fixes", "fixes-anywhere"].map(String::from));
        }
        Self {
            machine: machine.to_string(),
            scans: Vec::new(),
            runs,
            leading: false,
            load: None,
        }
    }

    /// A `/health` answer that says only who it is, shared.
    pub fn shared(machine: impl Into<String>) -> SharedHealth {
        Arc::new(std::sync::Mutex::new(Self {
            machine: machine.into(),
            ..Self::default()
        }))
    }

    /// What probers keep of it ([`PrismClient::note_host_scans`]): the
    /// scans, and the runs as [`prism_state::RUNS_FIXES`] and the like.
    fn capabilities(self) -> Vec<String> {
        let mut out = self.scans;
        out.extend(self.runs.into_iter().map(|r| format!("run:{r}")));
        out
    }
}

/// The answer `/health` gives, which the scan loop updates.
pub type SharedHealth = Arc<std::sync::Mutex<HealthAnswer>>;

/// The host's `/health`: who it is and what it scans. It holds no
/// reference to the database or the request loop, so neither can hold it up.
pub fn health_router(answer: SharedHealth) -> axum::Router {
    axum::Router::new().route(
        "/health",
        axum::routing::get(move || {
            let answer = answer
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .clone();
            async move { axum::Json(answer) }
        }),
    )
}

/// One probe of `host`'s `/health`:
///
/// - [`Probe::Answered`]: it answered as that machine.
/// - [`Probe::Failed`]: the probe reached it, or timed out trying, and got
///   no such answer (refused, an error status, another machine).
/// - [`Probe::Unknown`]: the probe never got to try: no URL, a name that
///   didn't resolve (NetBird's DNS, say, or a registration from before
///   hosts registered addresses), or no route from here. Never evidence of
///   down.
///
/// "No route" is always Unknown here; [`probe_hosts`] and [`probe_judged`]
/// judge it ([`judge_no_route`]). At most [`HOST_PROBE_TIMEOUT`] in all.
pub async fn probe_host(http: &reqwest::Client, host: &HostEntry) -> Probe {
    match reach_host(http, host).await.0 {
        Reach::Probe(probe) => probe,
        Reach::NoRoute { .. } => Probe::Unknown,
    }
}

/// What one probe found, before a missing route is judged
/// ([`judge_no_route`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Reach {
    Probe(Probe),
    /// This machine had no route to the host's address: `EHOSTUNREACH` or
    /// `ENETUNREACH` (113 and 101 on Linux, 65 and 51 on macOS; Rust's
    /// `HostUnreachable` and `NetworkUnreachable`). `netbird` when that
    /// address is in NetBird's range.
    NoRoute {
        netbird: bool,
    },
}

/// One probe of `host`'s `/health`, at most [`HOST_PROBE_TIMEOUT`] in all
/// whatever `http`'s own timeout ([`probe_host`] says what each outcome
/// means), with the answer when it answered as that machine.
async fn reach_host(http: &reqwest::Client, host: &HostEntry) -> (Reach, Option<HealthAnswer>) {
    let deadline = tokio::time::Instant::now() + HOST_PROBE_TIMEOUT;
    let Ok(url) = url::Url::parse(&host.health) else {
        return (Reach::Probe(Probe::Unknown), None);
    };
    if !matches!(url.scheme(), "http" | "https") || !url.has_host() {
        return (Reach::Probe(Probe::Unknown), None);
    }
    let url = if cfg!(target_os = "macos") {
        own_over_loopback(url, netbird_address())
    } else {
        url
    };
    let netbird = matches!(url.host(), Some(url::Host::Ipv4(ip)) if in_netbird_range(ip));
    if let Some(url::Host::Domain(name)) = url.host() {
        let port = url.port_or_known_default().unwrap_or(80);
        let Ok(Ok(mut addrs)) =
            tokio::time::timeout_at(deadline, tokio::net::lookup_host((name, port))).await
        else {
            return (Reach::Probe(Probe::Unknown), None);
        };
        if addrs.next().is_none() {
            return (Reach::Probe(Probe::Unknown), None);
        }
    }
    let left = deadline.saturating_duration_since(tokio::time::Instant::now());
    // The request's timeout covers the body too, and overrides the
    // client's: the probe's deadline is the one that counts.
    let resp = match http.get(url).timeout(left).send().await {
        Ok(resp) => resp,
        Err(err) if no_route(&err) => return (Reach::NoRoute { netbird }, None),
        Err(_) => return (Reach::Probe(Probe::Failed), None),
    };
    if !resp.status().is_success() {
        return (Reach::Probe(Probe::Failed), None);
    }
    match resp.json::<HealthAnswer>().await {
        Ok(a) if a.machine.eq_ignore_ascii_case(&host.machine) => {
            (Reach::Probe(Probe::Answered), Some(a))
        }
        _ => (Reach::Probe(Probe::Failed), None),
    }
}

/// `url` over loopback when it names this machine's `own` NetBird address: a
/// Mac can't reach its own (the connection times out), so the app beside a
/// `prism host` would never find that host live. Hosts serve `/health` on
/// loopback too.
fn own_over_loopback(mut url: url::Url, own: Option<Ipv4Addr>) -> url::Url {
    if let (Some(url::Host::Ipv4(ip)), Some(own)) = (url.host(), own)
        && ip == own
    {
        let _ = url.set_ip_host(Ipv4Addr::LOCALHOST.into());
    }
    url
}

/// Keeps what an answered probe of `machine` said, in memory: what it
/// scans and runs, and its live load.
fn note_answer(client: &PrismClient, machine: &str, answer: HealthAnswer) {
    client.note_host_load(machine, answer.load.as_ref());
    client.note_host_scans(machine, &answer.capabilities());
}

/// Whether a request failed because this machine has no route to the
/// address (its network or NetBird is down, or NetBird no longer has a peer
/// there), rather than at the host.
pub(crate) fn no_route(err: &(dyn std::error::Error + 'static)) -> bool {
    let mut source = Some(err);
    while let Some(e) = source {
        if let Some(io) = e.downcast_ref::<std::io::Error>() {
            return matches!(
                io.kind(),
                std::io::ErrorKind::NetworkUnreachable | std::io::ErrorKind::HostUnreachable
            );
        }
        source = e.source();
    }
    false
}

/// What a probe that found no route to a host says. A failure
/// ([`Probe::Failed`]) only when all of these hold, else nothing
/// ([`Probe::Unknown`]):
///
/// - the address is NetBird's (`netbird`);
/// - this prober's own way into NetBird is up (`route_up`,
///   [`NetbirdRoute::up`]);
/// - another host answered this prober within the last probe round
///   (`others_answered`), so its NetBird reaches peers.
///
/// NetBird answers "no route" at once for a peer it deleted, or one the
/// prober's network map no longer lists; without this, such a host would
/// never be down and what it holds never taken back. A live host is still
/// safe: the leader also needs Rocky to have heard nothing from it.
pub(crate) fn judge_no_route(netbird: bool, route_up: bool, others_answered: bool) -> Probe {
    if netbird && route_up && others_answered {
        Probe::Failed
    } else {
        Probe::Unknown
    }
}

/// How a prober reaches NetBird, for [`judge_no_route`].
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum NetbirdRoute {
    /// Through its own NetBird interface (a `prism host`, a device): up
    /// while that interface has an address.
    Interface,
    /// Through the machine it runs on: a worker pod has no NetBird interface
    /// of its own, its node routes NetBird's range. Up as far as the pod can
    /// tell; another host answering is what shows it works.
    Node,
}

impl NetbirdRoute {
    pub(crate) fn up(self) -> bool {
        match self {
            NetbirdRoute::Interface => netbird_addresses().0.is_some(),
            NetbirdRoute::Node => true,
        }
    }
}

/// Probes every registered host but `own` at once and records each answer
/// in this process's memory ([`note_round`]). Writes nothing to the
/// replica. Returns how many answered.
pub async fn probe_hosts(
    client: &PrismClient,
    http: &reqwest::Client,
    own: &str,
    route: NetbirdRoute,
    now: i64,
) -> usize {
    let hosts = match client.hosts().await {
        Ok(h) => h,
        Err(err) => {
            eprintln!("prism-worker: reading the mesh's hosts failed: {err}");
            return 0;
        }
    };
    let probes = hosts
        .iter()
        .filter(|h| h.machine != own)
        .map(|h| async move { (h.machine.clone(), reach_host(http, h).await) });
    let round: Vec<(String, Reach)> = futures_util::future::join_all(probes)
        .await
        .into_iter()
        .map(|(machine, (reach, answer))| {
            if let Some(answer) = answer {
                note_answer(client, &machine, answer);
            }
            (machine, reach)
        })
        .collect();
    // Looks for the interface only when a probe found no route.
    let route_up = round
        .iter()
        .any(|(_, r)| matches!(r, Reach::NoRoute { netbird: true }))
        && route.up();
    note_round(client, &round, route_up, now)
}

/// Records one round of probes at `now` ([`PrismClient::note_host_probe`]):
/// the answers and failures first, then each missing route as
/// [`judge_no_route`] says, another host's answer in this round or the
/// last ([`HOST_PROBE_EVERY_SECS`]) counting. Returns how many answered.
pub(crate) fn note_round(
    client: &PrismClient,
    round: &[(String, Reach)],
    route_up: bool,
    now: i64,
) -> usize {
    let mut answered = 0;
    for (machine, reach) in round {
        if let Reach::Probe(probe) = reach {
            client.note_host_probe(machine, *probe, now);
            answered += usize::from(*probe == Probe::Answered);
        }
    }
    for (machine, reach) in round {
        if let Reach::NoRoute { netbird } = reach {
            let others = client.other_host_answered_since(machine, now - HOST_PROBE_EVERY_SECS);
            client.note_host_probe(machine, judge_no_route(*netbird, route_up, others), now);
        }
    }
    answered
}

/// One probe of `host` by a process that probes on demand (a device),
/// judged like a round's ([`judge_no_route`], another host's answer within
/// [`HOST_PROBE_EVERY_SECS`] counting), and recorded. At most
/// [`HOST_PROBE_TIMEOUT`].
pub(crate) async fn probe_judged(
    client: &PrismClient,
    http: &reqwest::Client,
    host: &HostEntry,
    route: NetbirdRoute,
    now: i64,
) -> Probe {
    let (reach, answer) = reach_host(http, host).await;
    if let Some(answer) = answer {
        note_answer(client, &host.machine, answer);
    }
    let probe = match reach {
        Reach::Probe(probe) => probe,
        Reach::NoRoute { netbird } => judge_no_route(
            netbird,
            netbird && route.up(),
            client.other_host_answered_since(&host.machine, now - HOST_PROBE_EVERY_SECS),
        ),
    };
    client.note_host_probe(&host.machine, probe, now);
    probe
}

/// An HTTP client for probing hosts: its timeouts are the probe's own
/// ([`HOST_PROBE_TIMEOUT`]).
pub fn probe_client() -> Result<reqwest::Client, reqwest::Error> {
    reqwest::Client::builder()
        .no_proxy()
        .connect_timeout(HOST_PROBE_TIMEOUT)
        .timeout(HOST_PROBE_TIMEOUT)
        .build()
}

/// How long the probes of a fix's hosts go on once one of them can take it:
/// enough for the others that are up to answer with their load, not for one
/// that is off to time out ([`HOST_PROBE_TIMEOUT`]).
const FIX_PROBE_GRACE: Duration = Duration::from_millis(300);

/// Probes, all at once, the hosts a fix of `row` may run on, before a
/// device writes the fix for the best of those that answer now
/// ([`PrismClient::forget_host_answer`]). Any of them will do, so it ends
/// [`FIX_PROBE_GRACE`] after one can take it. Writes nothing.
pub async fn probe_fix_hosts(
    client: &PrismClient,
    http: &reqwest::Client,
    row: &prism_state::AlertRow,
    now: i64,
) -> Result<(), prism_state::PrismError> {
    use futures_util::StreamExt;
    let hosts = client.alert_action_candidates(row).await?;
    for host in &hosts {
        client.forget_host_answer(&host.machine);
    }
    let mut probes: futures_util::stream::FuturesUnordered<_> = hosts
        .iter()
        .map(|h| probe_judged(client, http, h, NetbirdRoute::Interface, now))
        .collect();
    let mut ends = None;
    loop {
        if ends.is_none() && client.alert_action_host(row, now).await?.is_some() {
            ends = Some(tokio::time::Instant::now() + FIX_PROBE_GRACE);
        }
        let next = probes.next();
        let probed = match ends {
            Some(at) => tokio::time::timeout_at(at, next).await.unwrap_or(None),
            None => next.await,
        };
        if probed.is_none() {
            return Ok(());
        }
    }
}

/// Notes this host's own `/health` answer ([`PrismClient::note_own_host`]);
/// returns its machine.
fn note_own(client: &PrismClient, own: &SharedHealth, now: i64) -> String {
    let answer = own
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .clone();
    let (machine, load) = (answer.machine.clone(), answer.load.clone());
    client.note_own_host(&machine, &answer.capabilities(), load.as_ref(), now);
    machine
}

/// Probes every registered host but its `own` every [`HOST_PROBE_EVERY_SECS`]
/// ([`probe_hosts`], reaching NetBird by `route`), and notes its own `/health`
/// answer in memory ([`PrismClient::note_own_host`]).
pub async fn watch_hosts(
    client: Arc<PrismClient>,
    own: Option<SharedHealth>,
    route: NetbirdRoute,
    now: Clock,
) {
    let http = probe_client().expect("reqwest client");
    let mut probes = tokio::time::interval(Duration::from_secs(HOST_PROBE_EVERY_SECS as u64));
    probes.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        probes.tick().await;
        let machine = own.as_ref().map(|own| note_own(&client, own, now()));
        probe_hosts(
            &client,
            &http,
            machine.as_deref().unwrap_or_default(),
            route,
            now(),
        )
        .await;
    }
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
    let stop = stop_signal();
    tokio::pin!(stop);
    // Its addresses are NetBird's: without NetBird yet (a host that boots
    // before it connects), it waits rather than registering anything else.
    let mut waiting = false;
    let settings = loop {
        match HostSettings::from_env(env, netbird_address()) {
            Ok(s) => break s,
            Err(err) if err.starts_with(NO_NETBIRD) => {
                if !waiting {
                    eprintln!("prism-worker: host: {err}; waiting for NetBird");
                    waiting = true;
                }
                tokio::select! {
                    _ = tokio::time::sleep(NETBIRD_WAIT) => {}
                    _ = &mut stop => return Ok(()),
                }
            }
            Err(err) => return Err(err.into()),
        }
    };
    for bind in settings
        .health_binds
        .iter()
        .filter(|b| b.ip().is_unspecified())
    {
        eprintln!(
            "prism-worker: host: HTTP listens on every interface ({bind}), as PRISM_HOST_HEALTH_BIND says"
        );
    }
    let client = Arc::new(PrismClient::open_or_create(settings.data_dir.clone(), None).await?);
    let node = client.node().await?;
    eprintln!(
        "prism-worker: host {} on local SQLite store (node {}, /health at {}), data at {}",
        settings.machine, node, settings.health_url, settings.data_dir,
    );
    if settings.t3.mcp_token.is_none() {
        eprintln!(
            "prism-worker: host: no T3 MCP session (PRISM_HOST_T3_TOKEN_FILE): it registers \
             as running no requests"
        );
    }
    let (cfg, source) = crate::host_api::host_config(env)?;
    let owner = crate::owner::Owner::from_config(&settings.machine, &cfg, env);
    // Stop before publishing health, accepting requests or starting scans.
    // Any of those writers could populate the empty import destination.
    if owner.is_local() && !owner.ready_for_jobs(&client).await? {
        return Err(
            "Prism owner state import is incomplete. Run prism-state-import before startup.".into(),
        );
    }
    if owner.is_local() {
        let closed = client
            .recover_imported_fixes(chrono::Utc::now().timestamp())
            .await?;
        if closed > 0 {
            eprintln!(
                "prism-worker: closed {closed} unsent fixes for resolved alerts after import"
            );
        }
    }
    let advertised: SharedHealth = Arc::new(std::sync::Mutex::new({
        let mut answer = HealthAnswer::new(&settings.machine, &settings.t3);
        answer.leading = owner.is_local();
        answer
    }));
    let leader = if owner.is_local() {
        let mut leader_cfg = cfg.clone();
        if settings.t3.mcp_token.is_some() {
            let own = leader_cfg
                .machines
                .entry(settings.machine.clone())
                .or_default();
            if own.has_t3() {
                own.t3_url = settings.t3.origin.clone();
                own.t3_token = "PRISM_HOST_T3_TOKEN".into();
            }
        }
        let leader_cfg = Arc::new(leader_cfg);
        let secrets = crate::auth::configured_secrets(&leader_cfg, true);
        let mut work = crate::leader::LeaderWork::for_host(
            Arc::clone(&client),
            leader_cfg,
            settings.machine.clone(),
            secrets,
        );
        work.event_key = crate::auth::secret_from("PRISM_EVENT_KEY", env).map(String::into_bytes);
        Some(crate::leader::Leader::start(work))
    } else {
        eprintln!(
            "prism-worker: host: non-owner mode; forwarding /v1/device/api to {}",
            owner.remote_url().unwrap_or("<unconfigured>")
        );
        None
    };
    let workload_log = crate::workloads::WorkloadLog::from_config(
        &cfg,
        &crate::auth::configured_secrets(&cfg, true),
    );
    if workload_log.is_none() {
        eprintln!(
            "prism-worker: host: no run_records_url: workloads and load are measured but not written"
        );
    }
    let apk_store = crate::android::ApkStore::from_env(env)?;
    let mut state = crate::host_api::host_state(
        Arc::clone(&client),
        &settings.machine,
        Path::new(&settings.data_dir),
        cfg,
        &settings.cluster_url,
        env,
    )
    .with_apk_store(apk_store)
    .with_local_t3(&settings.machine, settings.t3.clone());
    state.owner = owner;
    eprintln!(
        "prism-worker: host API on {:?} (admin routes on loopback only), {source}{}{}; {}",
        settings.health_binds,
        match (&state.event_key, &state.host_token) {
            (None, None) => {
                "; no PRISM_EVENT_KEY(_FILE) or PRISM_HOST_MACHINE_TOKEN(_FILE): machine-token routes answer 503"
            }
            (None, Some(_)) => "; machine-token routes take this host's own token only",
            _ => "",
        },
        if settings
            .health_binds
            .iter()
            .any(|b| b.ip().is_unspecified())
        {
            "; the wildcard bind serves /health only"
        } else {
            ""
        },
        apk_store,
    );
    let host_event_key = state.event_key.clone();
    let device_requests = crate::device_api::keep_saving(state.clone());
    let api_router = crate::host_api::host_router(state, Arc::clone(&advertised));
    let wildcard_router = health_router(Arc::clone(&advertised));
    let api =
        crate::host_api::serve_api(&settings.health_binds, api_router, wildcard_router).await?;
    let mut background = tokio::task::JoinSet::new();
    background.spawn(device_requests);
    let mut work = HostWork::new(Arc::clone(&client), &settings.machine, settings.t3.clone());
    work.aliases = settings.aliases.clone();
    work.data_dir = PathBuf::from(&settings.data_dir);
    work.health = settings.health_url.clone();
    work.dns_name = settings.dns_name.clone();
    work.advertised = advertised;
    work.workload_log = workload_log;
    work.event_key = host_event_key;
    let stopped = run(Arc::new(work), stop).await;
    api.task.abort();
    let _ = api.task.await;
    if let Some(leader) = leader {
        leader.shutdown().await;
    }
    background.shutdown().await;
    let _ = client.close().await;
    stopped
}

/// The host's loops until `stop` resolves, each in its own task so a slow
/// one never holds up another: the requests it holds (each launch may wait
/// on T3 for minutes), its own T3 scans, its registration and check, and
/// the mesh (probes of the other hosts, their contacts as peers). `/health`
/// runs apart ([`crate::host_api::serve_api`]).
async fn run(
    work: Arc<HostWork>,
    stop: impl std::future::Future<Output = ()>,
) -> Result<(), Failure> {
    let tasks = [
        tokio::spawn(run_requests(Arc::clone(&work))),
        tokio::spawn(run_scans(Arc::clone(&work))),
        tokio::spawn(run_registration(Arc::clone(&work))),
        tokio::spawn(run_measuring(Arc::clone(&work))),
        tokio::spawn(crate::shizuku::run(Arc::clone(&work))),
        tokio::spawn(crate::live_watch::run_host(Arc::clone(&work))),
        tokio::spawn(watch_hosts(
            Arc::clone(&work.client),
            Some(Arc::clone(&work.advertised)),
            NetbirdRoute::Interface,
            Arc::clone(&work.now),
        )),
    ];
    stop.await;
    eprintln!("prism-worker: host stopping");
    for task in &tasks {
        task.abort();
    }
    for task in tasks {
        let _ = task.await;
    }
    Ok(())
}

/// Runs what this host holds every [`RUN_EVERY`], and at once when a
/// request reaches its replica (`crate::leader::Wake`): a device's
/// pre-claimed agent, or one the leader handed it, starts within moments.
async fn run_requests(work: Arc<HostWork>) {
    run_requests_every(work, RUN_EVERY).await
}

async fn run_requests_every(work: Arc<HostWork>, every: Duration) {
    let mut wake =
        crate::leader::Wake::new(&work.client, &crate::leader::REQUEST_TABLES, every).await;
    let mut last_wait = String::new();
    loop {
        wake.wait().await;
        match work.run_held().await {
            Ok(_) => last_wait.clear(),
            // Said once per change, not every two seconds.
            Err(err) if err != last_wait => {
                eprintln!("prism-worker: host requests: {err}");
                last_wait = err;
            }
            Err(_) => {}
        }
    }
}

async fn run_scans(work: Arc<HostWork>) {
    let mut scans = tokio::time::interval(SCAN_EVERY);
    scans.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        scans.tick().await;
        work.scan().await;
    }
}

async fn run_measuring(work: Arc<HostWork>) {
    let every = Duration::from_secs(prism_state::HOST_LOAD_EVERY_SECS.unsigned_abs());
    let mut ticks = tokio::time::interval(every);
    ticks.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut m = Measuring::default();
    loop {
        ticks.tick().await;
        work.measure(&mut m).await;
    }
}

async fn run_registration(work: Arc<HostWork>) {
    let mut mesh = tokio::time::interval(MESH_EVERY);
    mesh.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut last_check = String::new();
    loop {
        mesh.tick().await;
        let registered = work.register().await;
        if let Err(err) = &registered {
            eprintln!("prism-worker: host registration failed: {err}");
        }
        work.record_registration(&registered, (work.now)());
        match work.report_replica().await {
            Ok(check) if check.summary != last_check => {
                eprintln!(
                    "prism-worker: host check: {}: {}",
                    check.status, check.summary
                );
                last_check = check.summary;
            }
            Ok(_) => {}
            Err(err) => eprintln!("prism-worker: host replica check failed: {err}"),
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

    const NB: Option<Ipv4Addr> = Some(Ipv4Addr::new(100, 64, 0, 9));

    #[test]
    fn settings_need_a_machine_and_have_defaults() {
        assert!(HostSettings::from_env(env(&[]), NB).is_err());
        assert!(HostSettings::from_env(env(&[("PRISM_HOST_MACHINE", "a b")]), NB).is_err());
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "Demo-MB"),
                ("PRISM_HOST_ALIASES", "mb, macbook"),
                ("PRISM_HOST_T3_TOKEN", "mcp"),
            ]),
            NB,
        )
        .expect("settings");
        assert_eq!(s.machine, "demo-mb");
        assert_eq!(s.aliases, ["mb", "macbook"]);
        assert_eq!(s.t3.origin, "http://127.0.0.1:3773");
        assert_eq!(s.t3.mcp_token.as_deref(), Some("mcp"));
        assert!(s.t3.client_token.is_none());
        // The workers' own targets and the machine's own name are no alias.
        for bad in ["cluster", "auto", "demo-mb", "@Cluster"] {
            let err = HostSettings::from_env(
                env(&[
                    ("PRISM_HOST_MACHINE", "demo-mb"),
                    ("PRISM_HOST_ALIASES", bad),
                ]),
                NB,
            )
            .expect_err(bad);
            assert!(err.contains("reserved"), "{bad}: {err}");
        }
    }

    /// Review 3, items 1 and 3: everything the host registers and listens
    /// on is its NetBird address, never a name that needs NetBird's DNS and
    /// never every interface unless that is set explicitly.
    #[test]
    fn a_host_registers_and_listens_on_its_netbird_address() {
        let machine = [("PRISM_HOST_MACHINE", "demo-mb")];
        let s = HostSettings::from_env(env(&machine), NB).expect("settings");
        assert_eq!(s.health_url, "http://100.64.0.9:7412/health");
        assert!(s.cluster_url.is_empty());
        assert!(
            crate::android::ApkStore::from_env(env(&[("PRISM_HOST_APK_STORE", "relay")])).is_err()
        );
        assert_eq!(
            crate::android::ApkStore::from_env(env(&machine)).unwrap(),
            crate::android::ApkStore::Local
        );
        assert_eq!(s.dns_name, "demo-mb.netbird.cloud");
        let binds: Vec<String> = s.health_binds.iter().map(ToString::to_string).collect();
        assert_eq!(binds, ["100.64.0.9:7412", "127.0.0.1:7412"]);
        assert!(!s.health_binds.iter().any(|b| b.ip().is_unspecified()));
        // The override wins over what was found.
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "demo-mb"),
                ("PRISM_HOST_NETBIRD_ADDRESS", "100.70.1.2"),
            ]),
            NB,
        )
        .expect("override");
        assert_eq!(s.health_url, "http://100.70.1.2:7412/health");
        // No NetBird: an error `prism host` waits on, unless everything
        // that needs the address is set.
        let err = HostSettings::from_env(env(&machine), None).expect_err("no NetBird");
        assert!(err.starts_with(NO_NETBIRD) && !err.contains("  "), "{err}");
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "demo-mb"),
                ("PRISM_HOST_HEALTH_BIND", "10.0.0.5:7412, 127.0.0.1:7412"),
                ("PRISM_HOST_HEALTH_URL", "http://10.0.0.5:7412/health"),
            ]),
            None,
        )
        .expect("all set");
        assert_eq!(s.health_binds.len(), 2);
        // A wildcard only when it is asked for.
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "demo-mb"),
                ("PRISM_HOST_HEALTH_BIND", "0.0.0.0:7412"),
            ]),
            NB,
        )
        .expect("wildcard");
        assert!(s.health_binds[0].ip().is_unspecified());
        assert_eq!(s.health_url, "http://100.64.0.9:7412/health");
        assert!(
            HostSettings::from_env(
                env(&[
                    ("PRISM_HOST_MACHINE", "demo-mb"),
                    ("PRISM_HOST_HEALTH_BIND", "everywhere"),
                ]),
                NB,
            )
            .is_err()
        );
    }

    #[test]
    fn only_a_netbird_address_with_a_working_route_and_another_answer_fails_on_no_route() {
        for errno in [libc::EHOSTUNREACH, libc::ENETUNREACH] {
            assert!(no_route(&std::io::Error::from_raw_os_error(errno)));
        }
        assert!(!no_route(&std::io::Error::from_raw_os_error(
            libc::ECONNREFUSED
        )));
        assert_eq!(judge_no_route(true, true, true), Probe::Failed);
        assert_eq!(judge_no_route(false, true, true), Probe::Unknown);
        assert_eq!(judge_no_route(true, false, true), Probe::Unknown);
        assert_eq!(judge_no_route(true, true, false), Probe::Unknown);
        assert!(is_netbird_interface(NETBIRD_INTERFACE.as_bytes()));
        assert!(!is_netbird_interface(b"tailscale0"));
        #[cfg(target_os = "linux")]
        assert!(is_netbird_interface(b"nb-wt0"));
    }

    /// Slice 3: a host's live load reaches every prober's memory with its
    /// answer, and an answer without it (an older binary) forgets it.
    #[tokio::test]
    async fn probers_keep_the_load_a_host_answers() {
        let health = crate::testutil::FakeHealth::start("demo-tp").await;
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let client = replica_with_host(dir.path(), &health.url, now).await;
        let http = reqwest::Client::new();
        let load = HostLoad {
            at: now,
            cpus: 16,
            cpu_busy: 0.42,
            load_avg1: 6.5,
            memory_total_bytes: 64 << 30,
            memory_used_bytes: 20 << 30,
            running_threads: 3,
            running_spaces: 2,
        };
        health.set_load(Some(load.clone()));
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now).await;
        assert_eq!(client.host_load("demo-tp"), Some(load));
        assert_eq!(client.host_load("demo-mb"), None);
        health.set_load(None);
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now + 30).await;
        assert_eq!(client.host_load("demo-tp"), None);
        // `/health` says `load` in camelCase, and leaves it out before the first sample.
        let mut answer = HealthAnswer::new("demo-tp", &HostT3::default());
        answer.load = Some(HostLoad::default());
        let json = serde_json::to_value(&answer).expect("json");
        assert_eq!(json["load"]["runningSpaces"], 0);
        assert!(
            serde_json::to_value(HealthAnswer::new("demo-tp", &HostT3::default()))
                .expect("json")
                .get("load")
                .is_none()
        );
    }

    /// `/health` answers the machine name and nothing else: no node key.
    #[tokio::test]
    async fn health_answers_only_the_machine_name() {
        let url = format!(
            "{}/health",
            crate::testutil::serve(health_router(Arc::new(std::sync::Mutex::new(
                HealthAnswer {
                    machine: "demo-mb".into(),
                    ..HealthAnswer::default()
                }
            ))))
            .await
        );
        let body: serde_json::Value = reqwest::get(&url)
            .await
            .expect("get")
            .json()
            .await
            .expect("json");
        assert_eq!(body, serde_json::json!({ "machine": "demo-mb" }));
    }

    /// Review 3, item 1: what a probe found. A name that doesn't resolve is
    /// no evidence (Unknown); an address that refuses, an error status or
    /// another machine is (Failed).
    #[tokio::test]
    async fn a_probe_tells_failed_from_could_not_try() {
        let http = reqwest::Client::new();
        let up = crate::testutil::FakeHealth::start("demo-mb").await;
        let host = |health: &str| HostEntry {
            machine: "demo-mb".into(),
            health: health.into(),
            ..HostEntry::default()
        };
        assert_eq!(probe_host(&http, &host(&up.url)).await, Probe::Answered);
        let other = HostEntry {
            machine: "demo-tp".into(),
            ..host(&up.url)
        };
        assert_eq!(probe_host(&http, &other).await, Probe::Failed);
        up.up.store(false, std::sync::atomic::Ordering::SeqCst);
        assert_eq!(probe_host(&http, &host(&up.url)).await, Probe::Failed);
        // Nothing listens there: refused, a real failure.
        let closed = {
            let l = std::net::TcpListener::bind("127.0.0.1:0").expect("bind");
            l.local_addr().expect("addr")
        };
        assert_eq!(
            probe_host(&http, &host(&format!("http://{closed}/health"))).await,
            Probe::Failed
        );
        for unknown in [
            "",
            "not a url",
            "tcp://127.0.0.1:7412",
            "http://demo-mb.invalid:7412/health",
        ] {
            assert_eq!(
                probe_host(&http, &host(unknown)).await,
                Probe::Unknown,
                "{unknown}"
            );
        }
    }

    #[tokio::test]
    async fn the_leader_mark_is_written_once_per_leader() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        assert!(client.leader_mark().await.expect("no mark").is_none());
        assert!(
            client
                .mark_leader("prism-worker-0", 1000)
                .await
                .expect("mark")
        );
        let settings = client.list_settings().await.expect("settings");
        for at in [1030, 5000, 86_400 * 30] {
            assert!(
                !client
                    .mark_leader("prism-worker-0", at)
                    .await
                    .expect("same")
            );
        }
        assert_eq!(client.list_settings().await.expect("settings"), settings);
        assert!(
            client
                .mark_leader("prism-worker-1", 3000)
                .await
                .expect("new leader")
        );
        let mark = client.leader_mark().await.expect("read").expect("mark");
        assert_eq!((mark.worker.as_str(), mark.since), ("prism-worker-1", 3000));
        client.close().await.expect("close");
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

    async fn close_arc(client: Arc<PrismClient>) {
        client.close().await.expect("close");
    }

    /// The config a leader of this version publishes, and its leader mark:
    /// it leaves each host's T3 to the host ([`Config::host_scans_by`]).
    async fn publish_host_scans(client: &PrismClient) {
        let now = chrono::Utc::now().timestamp();
        let node = client.node().await.expect("node");
        client
            .set_setting(
                crate::direct::CONFIG_SETTING,
                &crate::direct::leader_config(&Config::default(), "prism-worker-0", &node),
                now,
            )
            .await
            .expect("published config");
        client
            .mark_leader("prism-worker-0", now)
            .await
            .expect("leader mark");
    }

    /// A host watches its own agents only.
    #[tokio::test]
    async fn a_host_scans_only_its_own_agents() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        for (thread, machine) in [("t-own", "demo-tp"), ("t-other", "demo-mm")] {
            client
                .save_agent(&prism_state::AgentRow {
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
        t3.reads.lock().unwrap().insert(
            "t-own".into(),
            serde_json::json!({"thread": {"status": "running"}}),
        );
        let work = HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        publish_host_scans(&client).await;
        work.scan().await;
        let own = client.get_agent("t-own").await.expect("get").expect("own");
        let other = client
            .get_agent("t-other")
            .await
            .expect("get")
            .expect("other");
        assert_eq!(own.run_status, "running", "its own agent was checked");
        assert!(
            work.agent_watch.next_check("t-own") > 0,
            "its own agent's next check is scheduled in memory"
        );
        assert_eq!(
            work.agent_watch.next_check("t-other"),
            0,
            "another machine's agent is left alone"
        );
        assert_eq!(own.next_check, 0, "the schedule is not written to the row");
        assert_eq!(other.next_check, 0, "another machine's agent is left alone");
        // The host posts nothing itself: what it would push waits for the
        // leader as pending pushes, all about its own agent.
        assert!(client.pushed_keys().await.expect("keys").is_empty());
        for n in client.pending_pushes().await.expect("pending") {
            assert_ne!(n.agent_id, "t-other", "{n:?}");
        }
    }

    /// A standalone replica with demo-tp registered as a host whose
    /// `/health` is `health`.
    async fn replica_with_host(dir: &Path, health: &str, now: i64) -> Arc<PrismClient> {
        let client = Arc::new(
            PrismClient::open_or_create(dir.display().to_string(), None)
                .await
                .expect("open"),
        );
        let entry = HostEntry {
            machine: "demo-tp".into(),
            contact: String::new(),
            health: health.into(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}demo-tp", prism_state::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                now,
            )
            .await
            .expect("register");
        client
    }

    /// A request a device wrote pre-claimed for this host starts as soon as
    /// it reaches the host's replica (`crate::leader::Wake`), not at the
    /// next [`RUN_EVERY`] tick: the phone's switch to T3 waits for no poll.
    /// The loop here ticks once a minute, so only the change can start it.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_held_request_starts_as_soon_as_it_reaches_the_host() {
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("demo-tp").await;
        health.set_scans(&[prism_state::SCAN_T3]);
        let host_t3 = FakeT3::default();
        let host_origin = serve(host_t3.router()).await;
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let client = replica_with_host(dir.path(), &health.url, now).await;
        probe_hosts(
            &client,
            &reqwest::Client::new(),
            "",
            NetbirdRoute::Node,
            now,
        )
        .await;
        let work = Arc::new(HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: host_origin,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        ));
        const TICK: Duration = Duration::from_secs(60);
        let running = tokio::spawn(run_requests_every(Arc::clone(&work), TICK));
        // Its first run, at once, found nothing: the next tick is a minute away.
        tokio::time::sleep(Duration::from_millis(300)).await;
        let written = std::time::Instant::now();
        crate::testutil::held_fix(&client, "x1", "demo-tp", now).await;
        let outcome = loop {
            let o = client.alert_action("x1").await.expect("read").expect("x1");
            if o.done_at.is_some() || written.elapsed() > Duration::from_secs(30) {
                break o;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        };
        let took = written.elapsed();
        running.abort();
        let _ = running.await;
        assert_eq!(outcome.claimed_by.as_deref(), Some("host:demo-tp"));
        assert!(
            outcome.done_at.is_some() && outcome.error.is_empty(),
            "{outcome:?}"
        );
        assert_eq!(host_t3.launch_calls(), 1);
        assert!(
            took < TICK / 2,
            "launched {took:?} after it was written; the loop ticks every {TICK:?}"
        );
        eprintln!("held request: written to done in {took:?}");
        drop(work);
        close_arc(client).await;
    }

    /// A registration in the local database cannot transfer ownership to a peer.
    #[tokio::test]
    async fn an_unclaimed_fix_stays_with_the_configured_owner() {
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("demo-tp").await;
        health.set_scans(&[prism_state::SCAN_T3]);
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().unwrap();
        let client = replica_with_host(dir.path(), &health.url, now).await;
        crate::testutil::unheld_fix(&client, "x1", "demo-tp", now).await;
        let t3 = FakeT3::default();
        let work = HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        probe_hosts(
            &client,
            &reqwest::Client::new(),
            "",
            NetbirdRoute::Node,
            now,
        )
        .await;
        assert_eq!(work.run_held().await.unwrap(), 0);
        assert_eq!(t3.launch_calls(), 0);
        assert_eq!(
            client.alert_action("x1").await.unwrap().unwrap().claimed_by,
            None
        );
        assert!(
            client
                .claim_alert_action("x1", "owner", now, now - 300)
                .await
                .unwrap()
        );
        assert!(
            !client
                .claim_alert_action("x1", "other", now, now - 300)
                .await
                .unwrap()
        );
        assert_eq!(work.run_held().await.unwrap(), 0);
        assert_eq!(t3.launch_calls(), 0);
        drop(work);
        close_arc(client).await;
    }

    /// Imported host claims retain their acknowledgement and expiry rules.
    #[tokio::test]
    async fn imported_claims_are_released_only_after_the_acknowledgement_timeout() {
        use prism_state::{ACTION_FIX, AlertActionRequest, AlertFilter};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let client = replica_with_host(dir.path(), "", now).await;
        let mb = HostEntry {
            machine: "demo-mb".into(),
            contact: String::new(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}demo-mb", prism_state::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "demo-tp",
                "ssh_runners": ["demo-mb", "demo-tp"],
                "machines": {
                    "demo-mb": {"t3_url": "http://mb"},
                    "demo-tp": {"t3_url": "http://tp"},
                    "no-t3": {"t3": false}
                }
            })
            .to_string(),
        )
        .expect("config");
        client
            .set_setting(
                crate::direct::CONFIG_SETTING,
                &crate::direct::device_config(&cfg),
                now,
            )
            .await
            .expect("config");
        // What a current host's /health says: it scans its T3 and runs fixes.
        let scans = [
            prism_state::SCAN_T3.to_string(),
            prism_state::RUNS_FIXES.to_string(),
        ];
        // demo-mb, the first runner, answered once, then failed for 2 min.
        client.note_host_probe("demo-mb", true, now - 600);
        client.note_host_scans("demo-mb", &scans);
        client.note_host_probe("demo-mb", false, now - HOST_STALE_SECS);
        client.note_host_probe("demo-tp", true, now);
        client.note_host_scans("demo-tp", &scans);
        client
            .record_alert_webhook(
                serde_json::json!({"status": "firing", "alerts": [{
                    "labels": {"alertname": "DiskFull", "machine": "no-t3"},
                    "startsAt": chrono::DateTime::from_timestamp(now, 0).expect("t").to_rfc3339()
                }]})
                .to_string()
                .as_bytes(),
                now,
            )
            .await
            .expect("alert");
        let alert = client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("alerts")
            .remove(0);
        let fix = |id: &str| AlertActionRequest {
            request_id: id.into(),
            alert: alert.key.clone(),
            kind: ACTION_FIX.into(),
            requested_by: "demo-pixel".into(),
            instruction: "Free some space.".into(),
        };
        client
            .request_alert_action(fix("f1"), now)
            .await
            .expect("fix");
        let claimed = |id: &'static str| {
            let client = Arc::clone(&client);
            async move {
                client
                    .alert_action(id)
                    .await
                    .expect("read")
                    .expect("fix")
                    .claimed_by
            }
        };
        assert_eq!(claimed("f1").await, None);
        // Reconstruct a claim created before the cutover.
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f1", "demo-tp")
            .await
            .unwrap();
        assert_eq!(claimed("f1").await.as_deref(), Some("host:demo-tp"));
        // With demo-tp down too, nothing is routed to a host.
        client.note_host_probe("demo-tp", false, now + 10);
        let later = now + 10 + HOST_STALE_SECS;
        client
            .request_alert_action(fix("f2"), later)
            .await
            .expect("fix");
        assert_eq!(claimed("f2").await, None);
        // demo-tp acknowledged f1 (at now + 1) and is down: once that is a
        // claim timeout old, the leader takes the fix back.
        assert!(
            client
                .acknowledge_held(RequestTable::AlertActions, "f1", "host:demo-tp", now, 0)
                .await
                .expect("ack")
        );
        assert_eq!(
            client
                .release_host_claims("demo-tp", now + 1, &HOST_TABLES, false)
                .await
                .expect("release"),
            0,
            "acknowledged less than the claim timeout ago"
        );
        assert_eq!(
            client
                .release_host_claims("demo-tp", now + 2, &HOST_TABLES, false)
                .await
                .expect("release"),
            1
        );
        assert_eq!(claimed("f1").await, None);
        close_arc(client).await;
    }

    /// A fix routed to one of the SSH runners, its fix on the no-T3 machine,
    /// with demo-mb registered next to demo-tp.
    async fn ssh_runner_fix_rig(
        dir: &Path,
        now: i64,
        t3_url: &str,
    ) -> (Arc<PrismClient>, Config, prism_state::AlertView) {
        use prism_state::AlertFilter;
        let client = replica_with_host(dir, "", now).await;
        let mb = HostEntry {
            machine: "demo-mb".into(),
            contact: String::new(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}demo-mb", prism_state::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "demo-tp",
                "ssh_runners": ["demo-mb", "demo-tp"],
                "machines": {
                    "demo-mb": {"t3_url": t3_url, "t3_token": "T3_TOKEN"},
                    "demo-tp": {"t3_url": t3_url, "t3_token": "T3_TOKEN"},
                    "no-t3": {"t3": false}
                }
            })
            .to_string(),
        )
        .expect("config");
        client
            .set_setting(
                crate::direct::CONFIG_SETTING,
                &crate::direct::device_config(&cfg),
                now,
            )
            .await
            .expect("config");
        client
            .record_alert_webhook(
                serde_json::json!({"status": "firing", "alerts": [{
                    "labels": {"alertname": "DiskFull", "machine": "no-t3"},
                    "startsAt": chrono::DateTime::from_timestamp(now, 0).expect("t").to_rfc3339()
                }]})
                .to_string()
                .as_bytes(),
                now,
            )
            .await
            .expect("alert");
        let alert = client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("alerts")
            .remove(0);
        (client, cfg, alert)
    }

    fn all_capabilities() -> Vec<String> {
        [prism_state::SCAN_T3, prism_state::RUNS_FIXES]
            .map(String::from)
            .to_vec()
    }

    /// Re-review 2: a fix whose launch demo-tp started keeps that
    /// assignment when demo-tp goes down and demo-mb, the other runner,
    /// is live: no release, no device takeover, and once the leader takes
    /// it (a host that can't run it) it looks for the thread on demo-tp's
    /// T3 itself and never hands it to demo-mb. A fix whose launch never
    /// started does go to demo-mb.
    #[tokio::test]
    async fn a_started_fix_stays_on_its_runners_t3_whichever_host_is_live() {
        use prism_state::{ACTION_FIX, AlertActionRequest, LaunchRecord};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let (client, cfg, alert) = ssh_runner_fix_rig(dir.path(), now, "http://127.0.0.1:9").await;
        let caps = all_capabilities();
        client.note_host_probe("demo-mb", false, now - HOST_STALE_SECS - 30);
        client.note_host_probe("demo-mb", false, now);
        client.note_host_probe("demo-tp", true, now);
        client.note_host_scans("demo-tp", &caps);
        let fix = |id: &str| AlertActionRequest {
            request_id: id.into(),
            alert: alert.key.clone(),
            kind: ACTION_FIX.into(),
            requested_by: "demo-pixel".into(),
            instruction: "Free some space.".into(),
        };
        client
            .request_alert_action(fix("f1"), now)
            .await
            .expect("fix");
        let claimed = |id: &'static str| {
            let client = Arc::clone(&client);
            async move {
                client
                    .alert_action(id)
                    .await
                    .expect("read")
                    .expect("fix")
                    .claimed_by
            }
        };
        assert_eq!(claimed("f1").await, None);
        // Reconstruct a claim created before the cutover.
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f1", "demo-tp")
            .await
            .unwrap();
        assert_eq!(claimed("f1").await.as_deref(), Some("host:demo-tp"));
        // demo-tp acknowledges it and records its launch, then dies.
        assert!(
            client
                .acknowledge_held(RequestTable::AlertActions, "f1", "host:demo-tp", now + 1, 0)
                .await
                .expect("ack")
        );
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "alert_actions".into(),
                    request_id: "f1".into(),
                    runner: "host:demo-tp".into(),
                    machine: "no-t3".into(),
                    client: "demo-tp".into(),
                    host: "demo-tp".into(),
                    started_at: now + 1,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                now + 1,
            )
            .await
            .expect("record");
        let later = now + 1000;
        client.note_host_probe("demo-tp", false, later - HOST_STALE_SECS - 30);
        client.note_host_probe("demo-tp", false, later);
        client.note_host_probe("demo-mb", true, later);
        client.note_host_scans("demo-mb", &caps);
        // Down: it keeps its started launch.
        assert_eq!(
            client
                .release_host_claims("demo-tp", later, &HOST_TABLES, false)
                .await
                .expect("release"),
            0
        );
        assert!(
            !client
                .take_over_host_claim(
                    RequestTable::AlertActions,
                    "f1",
                    "device:demo-pixel",
                    later,
                    later,
                    Some("host:demo-tp"),
                )
                .await
                .expect("take over")
        );
        assert_eq!(claimed("f1").await.as_deref(), Some("host:demo-tp"));
        // New fixes remain available to the configured owner.
        client
            .request_alert_action(fix("f2"), later)
            .await
            .expect("fix");
        assert_eq!(claimed("f2").await, None);
        // Taken from a host that can't run it, the leader keeps the
        // assignment: it looks on demo-tp's T3 (which doesn't answer) and
        // waits, never handing it to demo-mb or launching anything.
        assert_eq!(
            client
                .release_host_claims("demo-tp", later, &HOST_TABLES, true)
                .await
                .expect("release"),
            1
        );
        let secrets: crate::t3::Secrets = Arc::new(|_| Some("t3-token".into()));
        let mut leader = crate::leader::LeaderWork::new(
            Arc::clone(&client),
            Arc::new(cfg),
            "prism-worker-0".into(),
            secrets,
        );
        leader.now = Arc::new(move || later);
        leader.run_requests().await.expect("requests");
        assert_eq!(claimed("f1").await.as_deref(), Some("prism-worker-0"));
        let f1 = client.alert_action("f1").await.expect("read").expect("fix");
        assert!(f1.done_at.is_none() && f1.error.is_empty(), "{f1:?}");
        assert!(client.list_open_questions().await.expect("q").is_empty());
        drop(leader);
        close_arc(client).await;
    }

    /// Re-review 5 and round 3's D: a host rolled back to a binary that
    /// runs only agents and follow-ups (its `/health` says nothing in
    /// `runs`) gives back the fixes and answers it holds, started launches
    /// included (the leader looks for those itself), and the agent requests
    /// whose launch is recorded (that binary reads no record and would
    /// launch them again), but not what it acknowledged within the claim
    /// timeout, nor its other agents. Once it says it runs them again,
    /// nothing more is taken.
    #[tokio::test]
    async fn a_host_rolled_back_gives_back_what_it_cannot_run() {
        use prism_state::{ACTION_FIX, AlertActionRequest, LaunchRecord};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let (client, _cfg, alert) = ssh_runner_fix_rig(dir.path(), now, "http://127.0.0.1:9").await;
        // demo-tp answers, as a binary from before P10 step 6.
        client.note_host_probe("demo-tp", true, now);
        client.note_host_scans("demo-tp", &[]);
        let old = now - 1000;
        for id in ["f1", "f2", "f3"] {
            client
                .request_alert_action(
                    AlertActionRequest {
                        request_id: id.into(),
                        alert: alert.key.clone(),
                        kind: ACTION_FIX.into(),
                        requested_by: "demo-pixel".into(),
                        instruction: id.to_string(),
                    },
                    old,
                )
                .await
                .expect("fix");
            client
                .handoff_unclaimed(RequestTable::AlertActions, id, "demo-tp")
                .await
                .expect("hand off");
        }
        // f2 acknowledged just now: it may be running.
        assert!(
            client
                .acknowledge_held(
                    RequestTable::AlertActions,
                    "f2",
                    "host:demo-tp",
                    now - 10,
                    0
                )
                .await
                .expect("ack")
        );
        // f3's launch started (long ago).
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "alert_actions".into(),
                    request_id: "f3".into(),
                    runner: "host:demo-tp".into(),
                    client: "demo-tp".into(),
                    host: "demo-tp".into(),
                    started_at: old,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                old,
            )
            .await
            .expect("record");
        let holds = |table: RequestTable| {
            let client = Arc::clone(&client);
            async move {
                client
                    .held_requests(table, "host:demo-tp")
                    .await
                    .expect("held")
                    .into_iter()
                    .map(|h| h.request_id)
                    .collect::<Vec<_>>()
            }
        };
        lead_hosts(&client, now, "demo-tp").await;
        assert_eq!(holds(RequestTable::AlertActions).await, ["f2"]);
        // Upgraded again: what it holds stays.
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f1", "demo-tp")
            .await
            .expect("hand off");
        client.note_host_scans("demo-tp", &all_capabilities());
        lead_hosts(&client, now + 2, "demo-tp").await;
        assert_eq!(holds(RequestTable::AlertActions).await, ["f1", "f2"]);
        // A healthy remote host cannot see these claims in its own store.
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f3", "demo-tp")
            .await
            .unwrap();
        assert!(
            holds(RequestTable::AlertActions)
                .await
                .iter()
                .any(|id| id == "f3")
        );
        lead_hosts(&client, now + 3, "demo-owner").await;
        assert_eq!(holds(RequestTable::AlertActions).await, ["f2"]);
        lead_hosts(&client, now + CLAIM_TIMEOUT_SECS + 4, "demo-owner").await;
        assert!(holds(RequestTable::AlertActions).await.is_empty());
        assert!(
            client
                .launch_record(RequestTable::AlertActions, "f3")
                .await
                .unwrap()
                .is_some()
        );
        close_arc(client).await;
    }

    #[tokio::test]
    async fn owner_scans_remote_t3_even_when_the_peer_advertises_local_scanning() {
        use crate::leader::LeaderWork;
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("demo-tp").await;
        health.set_scans(&[prism_state::SCAN_T3]);
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let client = replica_with_host(dir.path(), &health.url, now).await;
        let t3 = FakeT3::default();
        t3.pending.lock().expect("pending").insert(
            "thread-q".into(),
            vec![(
                "q-tp".into(),
                serde_json::json!({
                    "questions": [{"id": "reply", "header": "Reply", "question": "Continue?"}]
                }),
            )],
        );
        let cfg = Arc::new(
            Config::parse(
                &serde_json::json!({
                    "cluster_machine": "demo-tp",
                    "machines": {"demo-tp": {
                        "t3_url": serve(t3.router()).await,
                        "t3_token": "T3_ACCESS_TOKEN"
                    }}
                })
                .to_string(),
            )
            .expect("config"),
        );
        let secrets: Secrets =
            Arc::new(|name: &str| (name == "T3_ACCESS_TOKEN").then(|| "t3-token".to_string()));
        let mut leader =
            LeaderWork::for_host(Arc::clone(&client), cfg, "demo-owner".into(), secrets);
        leader.now = Arc::new(move || now);
        let http = reqwest::Client::new();
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now).await;
        assert!(client.host_scans("demo-tp", prism_state::SCAN_T3));
        assert!(!leader.hosts_scanning_t3(now).await.contains("demo-tp"));
        let peer_dir = tempfile::tempdir().unwrap();
        let peer = replica_with_host(peer_dir.path(), &health.url, now).await;
        leader.tick_scans().await;
        assert!(client.get_open_question("q-tp").await.unwrap().is_some());
        assert!(peer.get_open_question("q-tp").await.unwrap().is_none());
        close_arc(peer).await;
        let hosts = client.hosts().await.expect("hosts");
        // An older binary says nothing of what it scans or runs.
        health.set_scans(&[]);
        health.set_runs(&[]);
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now + 30).await;
        assert!(!client.host_scans("demo-tp", prism_state::RUNS_FIXES));
        leader.tick_scans().await;
        assert!(
            client
                .get_open_question("q-tp")
                .await
                .expect("read")
                .is_some(),
            "rolled back, its T3 is the leader's again"
        );
        assert_eq!(client.hosts().await.expect("hosts"), hosts);
        drop(leader);
        close_arc(client).await;
    }

    /// A host that leads the mesh notes its own health, so once the others
    /// are probed it routes unclaimed requests; it waited forever for a
    /// probe of itself, and a fix written unclaimed was never run. Its own
    /// answer says nothing about NetBird.
    #[tokio::test]
    async fn a_leading_host_judges_itself_and_routes_unclaimed_requests() {
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let client = replica_with_host(dir.path(), "http://127.0.0.1:9/health", now).await;
        assert!(client.hosts_unjudged().await.expect("hosts"));
        let own = Arc::new(std::sync::Mutex::new(HealthAnswer {
            scans: vec![prism_state::SCAN_T3.into()],
            ..HealthAnswer::new(
                "demo-tp",
                &HostT3 {
                    mcp_token: Some("t".into()),
                    ..HostT3::default()
                },
            )
        }));
        let watching = tokio::spawn(watch_hosts(
            Arc::clone(&client),
            Some(own),
            NetbirdRoute::Interface,
            Arc::new(move || now),
        ));
        wait_until("the host judges itself", || async {
            !client.hosts_unjudged().await.expect("hosts")
        })
        .await;
        watching.abort();
        let host = client.hosts().await.expect("hosts").remove(0);
        assert!(client.host_runs_fixes(&host, now));
        assert!(!client.other_host_answered_since("demo-mb", 0));
        close_arc(client).await;
    }

    #[test]
    fn a_machines_own_netbird_address_is_probed_over_loopback() {
        let own = Some(Ipv4Addr::new(100, 64, 0, 9));
        let probed = |url: &str| own_over_loopback(url.parse().expect("url"), own).to_string();
        assert_eq!(
            probed("http://100.64.0.9:7412/health"),
            "http://127.0.0.1:7412/health"
        );
        for other in [
            "http://100.64.0.8:7412/health",
            "http://mb.example:7412/health",
        ] {
            assert_eq!(probed(other), other);
        }
    }

    /// A host runs a fix for another machine, or for the cluster, on its own
    /// T3: in the project of the same name, wherever that lies here, and the
    /// agent is told where it runs and how to reach the machine. It is two
    /// calls to T3, with no lookup of the T3 links.
    #[tokio::test]
    async fn a_host_runs_other_machines_fixes_on_its_own_t3() {
        use crate::testutil::{FakeT3, serve};
        use prism_state::{ACTION_FIX, AlertActionRequest};
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let client = replica_with_host(dir.path(), "", now).await;
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "demo-server",
                "t3_workspace": "/elsewhere/selfhosted-platform",
                "machines": {
                    "demo-server": {},
                    "demo-mb": {"workspace": "/Users/d/selfhosted-platform"},
                    "demo-tp": {"workspace": "/home/d/fleet"},
                }
            })
            .to_string(),
        )
        .expect("config");
        client
            .set_setting(
                crate::direct::CONFIG_SETTING,
                &crate::direct::device_config(&cfg),
                now,
            )
            .await
            .expect("config");
        client
            .replace_machine_projects(
                "demo-tp",
                &[prism_state::ProjectRow {
                    project_id: "host:demo-tp/project-platform".into(),
                    name: "selfhosted-platform".into(),
                    icon_json: String::new(),
                    machines_json: "[]".into(),
                    repository: false,
                    updated_at: now,
                }],
            )
            .await
            .expect("projects");
        let t3 = FakeT3::default();
        t3.failing_tools.lock().expect("tools").insert(
            "t3_environment_links".into(),
            ("orchestration_error".into(), "not asked".into()),
        );
        let work = HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        let mut scans = HealthAnswer::new("demo-tp", &work.t3).capabilities();
        scans.push(prism_state::SCAN_T3.into());
        client.note_host_probe("demo-tp", true, now);
        client.note_host_scans("demo-tp", &scans);
        let at = chrono::DateTime::from_timestamp(now, 0)
            .expect("time")
            .to_rfc3339();
        client
            .record_alert_webhook(
                serde_json::json!({"status": "firing", "alerts": [
                    {"labels": {"alertname": "DiskFull", "machine": "demo-mb"}, "startsAt": at},
                    {"labels": {"alertname": "NodeNotReady"}, "startsAt": at},
                ]})
                .to_string()
                .as_bytes(),
                now,
            )
            .await
            .expect("alert");
        for row in client.alert_rows().await.expect("rows") {
            let id = row.alert().name().to_string();
            let written = client
                .request_alert_action(
                    AlertActionRequest {
                        request_id: id.clone(),
                        alert: row.key.clone(),
                        kind: ACTION_FIX.into(),
                        requested_by: "demo-pixel".into(),
                        instruction: String::new(),
                    },
                    now,
                )
                .await
                .expect("fix");
            assert_eq!(written.claimed_by, None);
            // Exercise recovery of an existing host assignment.
            client
                .handoff_unclaimed(RequestTable::AlertActions, &id, "demo-tp")
                .await
                .unwrap();
            work.run_held().await.expect("run");
            let done = client.alert_action(&id).await.expect("read").expect("fix");
            assert_eq!((done.error.as_str(), done.done_at.is_some()), ("", true));
            let agent = client
                .get_agent(&done.thread_id)
                .await
                .expect("read")
                .expect("agent");
            assert_eq!(agent.host, "demo-tp");
            let sent = t3.launches.lock().expect("launches").pop().expect("launch");
            assert_eq!(sent["projectId"], "project-platform");
            let message = sent["message"].as_str().expect("message");
            let (target, says) = if id == "DiskFull" {
                (
                    "demo-mb",
                    "You do NOT run on demo-mb: you run on demo-tp and work on demo-mb over SSH",
                )
            } else {
                ("cluster", "You run on demo-tp, not on demo-server")
            };
            assert_eq!(agent.target, target);
            assert!(message.contains(says), "{message}");
        }
        drop(work);
        close_arc(client).await;
    }

    /// demo-tp and demo-mb, each a host with a T3 of its own that has the
    /// project; demo-mb's T3 says Auto starts a thread on demo-tp.
    async fn auto_rig(
        dir: &Path,
        now: i64,
    ) -> (
        Arc<PrismClient>,
        [HostWork; 2],
        [crate::testutil::FakeT3; 2],
    ) {
        use crate::testutil::{FakeT3, serve};
        let client = replica_with_host(dir, "", now).await;
        let mb = HostEntry {
            machine: "demo-mb".into(),
            contact: String::new(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}demo-mb", prism_state::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "demo-server",
                "t3_workspace": "/srv/selfhosted-platform",
                "machines": {
                    "demo-server": {},
                    "demo-mb": {"workspace": "/Users/d/selfhosted-platform"},
                    "demo-tp": {"workspace": "/home/d/selfhosted-platform"},
                }
            })
            .to_string(),
        )
        .expect("config");
        client
            .set_setting(
                crate::direct::CONFIG_SETTING,
                &crate::direct::device_config(&cfg),
                now,
            )
            .await
            .expect("config");
        let t3s = [FakeT3::default(), FakeT3::default()];
        *t3s[0].place.lock().expect("place") = Some(serde_json::json!({
            "environmentId": "env-tp", "label": "demo-tp",
            "projectId": "project-platform", "autoPlaced": true,
        }));
        let mut works = Vec::new();
        for (machine, t3) in ["demo-mb", "demo-tp"].into_iter().zip(&t3s) {
            client
                .replace_machine_projects(
                    machine,
                    &[prism_state::ProjectRow {
                        project_id: format!("host:{machine}/project-platform"),
                        name: "selfhosted-platform".into(),
                        icon_json: String::new(),
                        machines_json: "[]".into(),
                        repository: false,
                        updated_at: now,
                    }],
                )
                .await
                .expect("projects");
            let work = HostWork::new(
                Arc::clone(&client),
                machine,
                HostT3 {
                    origin: serve(t3.router()).await,
                    mcp_token: Some("t3-token".into()),
                    ..HostT3::default()
                },
            );
            let mut scans = HealthAnswer::new(machine, &work.t3).capabilities();
            scans.extend(all_capabilities());
            client.note_host_probe(machine, true, now);
            client.note_host_scans(machine, &scans);
            works.push(work);
        }
        let works = works.try_into().ok().expect("two hosts");
        (client, works, t3s)
    }

    /// Once T3's Auto moved an agent, whoever knows it by its first thread reaches it where it is, and
    /// no push says it ended.
    #[tokio::test]
    async fn an_agent_is_watched_where_t3s_auto_moves_it() {
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let (client, [mut mb, mut tp], [mb_t3, tp_t3]) = auto_rig(dir.path(), now).await;
        let first = "thread-1".to_string();
        let started = prism_state::AgentRow {
            thread_id: first.clone(),
            target: "demo-tp".into(),
            client: "demo-tp".into(),
            host: "demo-tp".into(),
            state: "active".into(),
            run_status: "running".into(),
            request_text: "Fix the build".into(),
            created_at: now,
            updated_at: now,
            ..prism_state::AgentRow::default()
        };
        client.save_agent(&started).await.expect("agent");

        // T3 stops its turn to move it: nothing ended.
        publish_host_scans(&client).await;
        let reads = |thread: serde_json::Value| {
            tp_t3
                .reads
                .lock()
                .expect("reads")
                .insert(first.clone(), serde_json::json!({"thread": thread}));
        };
        reads(serde_json::json!({
            "status": "interrupted", "latestRunId": "run-1", "moving": true,
        }));
        tp.scan().await;
        let agent = client.get_agent(&first).await.expect("read").expect("row");
        assert_eq!(agent.state, "active");

        // Its machine's scan sees where it went.
        reads(serde_json::json!({
            "status": "interrupted", "latestRunId": "run-1",
            "movedTo": {"environmentId": "env-mb", "label": "demo-mb", "threadId": "moved-1"},
        }));
        tp.now = Arc::new(|| chrono::Utc::now().timestamp() + 20);
        tp.scan().await;
        let agent = client.get_agent(&first).await.expect("read").expect("row");
        assert_eq!(
            (agent.thread_id.as_str(), agent.host.as_str()),
            ("moved-1", "demo-mb")
        );
        assert_eq!(agent.request_text, "Fix the build");
        let listed = client.list_agents().await.expect("agents");
        assert_eq!(listed.len(), 1, "{listed:?}");
        tp.scan().await;
        let finished = || async {
            let mut pushes = client.pending_pushes().await.expect("pending");
            pushes.retain(|p| p.kind == "agent.finished" || p.kind == "thread.finished");
            pushes
        };
        assert!(finished().await.is_empty());

        // Its next turn ends by itself while T3 waits to move it again: told
        // once, by the agent, also where a scan saw the thread before its row.
        client
            .save_thread_finish(&prism_state::ThreadFinishRow {
                thread_id: "moved-1".into(),
                host: "demo-mb".into(),
                client: "demo-mb".into(),
                run_id: "run-2".into(),
                state: prism_state::THREAD_ACTIVE.into(),
                updated_at: now,
                ..prism_state::ThreadFinishRow::default()
            })
            .await
            .expect("finish");
        mb_t3.reads.lock().expect("reads").insert(
            "moved-1".into(),
            serde_json::json!({
                "thread": {
                    "status": "completed", "latestRunId": "run-2",
                    "movedTo": {"environmentId": "env-tp", "label": "demo-tp", "threadId": "moved-2"},
                },
                "items": [{
                    "itemId": "i1", "position": 1, "runId": "run-2",
                    "type": "assistant_message", "text": "Fixed.",
                }],
            }),
        );
        // The rows so far have at most the time of the last scan above.
        let now = (tp.now)();
        for later in [20, 40, 420] {
            mb.now = Arc::new(move || now + later);
            mb.scan().await;
        }
        let pushes = finished().await;
        assert_eq!(pushes.len(), 1, "{pushes:?}");
        assert_eq!(pushes[0].body, "Fixed.");
        let agent = client.get_agent(&first).await.expect("read").expect("row");
        assert_eq!(agent.thread_id, "moved-2");
        drop((mb, tp));
        close_arc(client).await;
    }

    /// A local runner must never leave a request in another host's private database.
    #[tokio::test]
    async fn unreachable_auto_placement_keeps_the_fix_on_the_original_runner() {
        use prism_state::{ACTION_FIX, AlertActionRequest};
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let (client, works, t3s) = auto_rig(dir.path(), now).await;
        let at = chrono::DateTime::from_timestamp(now, 0)
            .expect("time")
            .to_rfc3339();
        client
            .record_alert_webhook(
                serde_json::json!({"status": "firing", "alerts": [
                    {"labels": {"alertname": "NodeNotReady"}, "startsAt": at},
                ]})
                .to_string()
                .as_bytes(),
                now,
            )
            .await
            .expect("alert");
        let alert = client.alert_rows().await.expect("rows").remove(0);
        let written = client
            .request_alert_action(
                AlertActionRequest {
                    request_id: "f1".into(),
                    alert: alert.key.clone(),
                    kind: ACTION_FIX.into(),
                    requested_by: "demo-pixel".into(),
                    instruction: String::new(),
                },
                now,
            )
            .await
            .expect("fix");
        assert_eq!(written.claimed_by, None);
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f1", "demo-mb")
            .await
            .unwrap();
        *t3s[0].place.lock().unwrap() = Some(serde_json::json!({
            "environmentId": "env-tp", "label": "demo-tp", "projectId": "project-platform",
            "autoPlaced": true, "placementProfile": "default",
        }));
        works[0].run_held().await.unwrap();
        works[1].run_held().await.unwrap();
        works[0].run_held().await.unwrap();
        assert_eq!(t3s[0].launch_calls(), 1);
        assert_eq!(t3s[1].launch_calls(), 0);
        let done = client.alert_action("f1").await.unwrap().unwrap();
        assert!(done.done_at.is_some() && done.error.is_empty(), "{done:?}");
        let agent = client.get_agent(&done.thread_id).await.unwrap().unwrap();
        assert_eq!(agent.host, "demo-mb");
        drop(works);
        close_arc(client).await;
    }

    /// Review of PR #72, item 6: a host makes its credential's expiry
    /// reminder on every scan while the leader is away. The pending push is
    /// written once, with its first time; the scans after it write nothing.
    #[tokio::test]
    async fn an_expiry_reminder_during_an_outage_is_written_once() {
        use crate::testutil::{FakeT3, serve};
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        publish_host_scans(&client).await;
        let t3 = FakeT3::default();
        let start = chrono::Utc::now().timestamp() / 86_400 * 86_400 + 3600;
        let mut work = HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                mcp_expires_at: Some(start + 86_400),
                ..HostT3::default()
            },
        );
        work.now = Arc::new(move || start);
        work.scan().await;
        let reminders = |pending: Vec<prism_state::Notification>| {
            pending
                .into_iter()
                .filter(|n| n.key.contains("host-t3-expiry"))
                .map(|n| n.time)
                .collect::<Vec<_>>()
        };
        assert_eq!(
            reminders(client.pending_pushes().await.expect("pending")),
            [start]
        );
        let settings = client.list_settings().await.expect("settings");
        for at in [start + 30, start + 60, start + 90] {
            work.now = Arc::new(move || at);
            work.scan().await;
        }
        assert_eq!(client.list_settings().await.expect("settings"), settings);
        drop(work);
        close_arc(client).await;
    }

    /// The host crashes after T3 launched the agent but before it recorded
    /// the launch ("started" is in its launch record, "launched" isn't) or
    /// the finish. Restarted, it runs the request again at once, on a new
    /// MCP session, where T3's `clientRequestId` dedupes nothing: it finds
    /// the first launch's thread by the request's marker and adopts it, so
    /// T3 takes one launch call and there is one thread.
    /// Round 3's D: before an older binary runs on a machine, `prism host
    /// drain` has the running host give back the recorded launches it holds
    /// (the older binary would launch them again), launch nothing more and
    /// stop saying it runs `fixes`. It says "drained" once
    /// nothing recorded is left. Deleting the file ends the drain.
    #[tokio::test]
    async fn a_draining_host_gives_back_its_recorded_launches_and_launches_nothing() {
        use crate::testutil::{FakeT3, serve};
        use prism_state::LaunchRecord;
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("replica").display().to_string(), None)
                .await
                .expect("open"),
        );
        let t3 = FakeT3::default();
        let mut work = HostWork::new(
            Arc::clone(&client),
            "demo-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        work.data_dir = dir.path().join("host");
        std::fs::create_dir_all(&work.data_dir).expect("data dir");
        let now = chrono::Utc::now().timestamp();
        let entry = HostEntry {
            machine: "demo-tp".into(),
            contact: String::new(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}demo-tp", prism_state::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                now,
            )
            .await
            .expect("register");
        client.note_host_probe("demo-tp", true, now);
        for id in ["a1", "a2"] {
            crate::testutil::held_fix(&client, id, "demo-tp", now).await;
        }
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "alert_actions".into(),
                    request_id: "a1".into(),
                    runner: work.claim(),
                    client: "demo-tp".into(),
                    host: "demo-tp".into(),
                    started_at: now,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                now,
            )
            .await
            .expect("record");
        let held = || {
            let client = Arc::clone(&client);
            let claim = work.claim();
            async move {
                client
                    .held_alert_actions(&claim)
                    .await
                    .expect("held")
                    .into_iter()
                    .map(|r| r.request_id)
                    .collect::<Vec<_>>()
            }
        };
        assert_eq!(held().await, ["a1", "a2"]);
        let drain = |at: i64| {
            let mut out = Vec::new();
            let code = drain_command(&work.data_dir, at, &mut out);
            (code, String::from_utf8(out).expect("utf8"))
        };
        let (code, said) = drain(now);
        assert_eq!(code, 1, "{said}");
        assert!(said.starts_with("Asked prism host to drain"), "{said}");
        assert!(drain(now + 1).1.contains("hasn't drained yet"));

        work.run_held().await.expect("drain");
        assert!(held().await.is_empty(), "the leader runs them");
        assert_eq!(t3.launch_calls(), 0, "a draining host launches nothing");
        let runs = work.advertised.lock().expect("health").runs.clone();
        assert!(!runs.iter().any(|r| r.starts_with("fixes")), "{runs:?}");
        let (code, said) = drain(now + 2);
        assert_eq!(code, 0, "{said}");
        assert!(said.starts_with("Drained"), "{said}");

        // Draining ends: it says it runs fixes again, and runs one.
        std::fs::remove_file(work.data_dir.join(DRAIN_FILE)).expect("undrain");
        let again = client.handoff_unclaimed(RequestTable::AlertActions, "a2", "demo-tp");
        again.await.expect("hand off");
        work.run_held().await.expect("run");
        assert!(
            work.advertised
                .lock()
                .expect("health")
                .runs
                .iter()
                .any(|r| r == "fixes")
        );
        assert_eq!(t3.launch_calls(), 1);
        assert_eq!(held().await, Vec::<String>::new());
        drop(work);
        close_arc(client).await;
    }

    /// The host's check reports local SQLite store health and registration trouble,
    /// and fails if the host stops updating the check file.
    #[tokio::test]
    async fn the_host_check_reports_health_and_registration_trouble() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
                .await
                .expect("open"),
        );

        let lines = vec!["this replica dropped a write".to_string()];
        let reported = HostCheck::default().next(lines.clone(), Vec::new(), None, 1000);
        assert_eq!(reported.status, "failed");
        let later = reported
            .clone()
            .next(Vec::new(), Vec::new(), None, 1000 + 60);
        assert_eq!(later.status, "failed");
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

        let mut work = HostWork::new(Arc::clone(&client), "demo-tp", HostT3::default());
        work.data_dir = dir.path().join("db");
        let alerts_before = client
            .list_alerts(prism_state::AlertFilter::All)
            .await
            .expect("alerts");
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "ok", "{check:?}");
        assert_eq!(
            client
                .list_alerts(prism_state::AlertFilter::All)
                .await
                .expect("alerts"),
            alerts_before
        );
        let mut out = Vec::new();
        let now = (work.now)();
        assert_eq!(check_command(&work.data_dir, now, &mut out), 0);
        assert!(String::from_utf8_lossy(&out).contains("healthy"));
        let mut out = Vec::new();
        assert_eq!(
            check_command(&work.data_dir, now + CHECK_STALE_SECS + 60, &mut out),
            1
        );
        assert!(String::from_utf8_lossy(&out).contains("is it running"));
        assert_eq!(check_command(dir.path(), now, &mut Vec::new()), 1);
        let busy: Result<(), String> = Err("storage busy: settings is not available".into());
        work.record_registration(&busy, now - REGISTRATION_STUCK_SECS + 120);
        work.record_registration(&busy, now);
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "ok", "still within the grace: {check:?}");
        work.record_registration(&Ok(()), now);
        work.record_registration(&busy, now - REGISTRATION_STUCK_SECS);
        work.record_registration(&busy, now);
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "failed");
        assert!(
            check
                .summary
                .contains("could not register in the mesh for 20 minutes")
                && check.summary.contains("storage busy"),
            "{}",
            check.summary
        );
        let mut out = Vec::new();
        assert_eq!(check_command(&work.data_dir, now, &mut out), 1);
        work.record_registration(&Ok(()), now);
        assert_eq!(work.report_replica().await.expect("check").status, "ok");
    }
}
