//! `prism host` (`prism-worker host`): a dev host's resident part of the
//! Prism mesh, so threads, approvals and requests keep flowing while the
//! cluster (prism.quickme.at and the worker pods) is down.
//!
//! - **Replica**: a Rocky replica of Prism's database, joined once with an
//!   invitation (`PRISM_HOST_INVITATION(_FILE)`) like a worker pod, with a
//!   rocky-tcp listener on the host's NetBird address and on loopback by
//!   default. A wildcard requires an explicit `PRISM_HOST_BIND`.
//! - **Mesh**: the host registers its contact, node and health URL in the
//!   replica, written only when one of them changes (`rocky_prism::hosts`);
//!   every host and every worker adds every registered host's contact
//!   ([`keep_mesh`]), since Rocky syncs only with the peers it lists.
//!   `PRISM_HOST_PEERS(_FILE)` seeds the first peers.
//! - **Liveness**: the host answers `GET /health` on its NetBird address,
//!   port 7412 ([`crate::host_api::serve_api`], its own task, so nothing the host runs can
//!   hold it up). The workers and the hosts probe every registered host
//!   ([`watch_hosts`]), a device probes on demand, and each keeps what it
//!   found in memory. Nothing about liveness is written to the replica:
//!   every replicated write costs every replica, phones included. A probe
//!   that couldn't try (no DNS, no route) says nothing, except "no route" to
//!   a NetBird address while the prober's own NetBird works and another
//!   host answered it lately ([`judge_no_route`]: NetBird drops a deleted
//!   peer that way), and a host Rocky heard from recently is never down to
//!   the leader.
//! - **HTTP API**: the same listeners serve the worker's API beside
//!   `/health` (P10 step 3, [`crate::host_api`]): what machines, T3 and the
//!   devices call on prism.quickme.at, and the admin routes on loopback
//!   only.
//! - **Requests**: agent requests and follow-ups addressed to this machine
//!   are written already claimed as `host:<machine>` while it answers its
//!   probes; this host acknowledges each as it picks it up and runs it
//!   through its own T3 with the leader's code, cluster or not
//!   ([`HostWork::run_held`]). If it doesn't acknowledge within a minute, a
//!   device that can't reach the workers runs it; if it stops answering,
//!   the leader takes back what it hasn't acknowledged in the last claim
//!   timeout ([`lead_hosts`]). A device takes over one the host acknowledged
//!   only when the host is down to it, never on probes that said nothing
//!   ([`crate::direct`]). A request it acknowledged and didn't finish
//!   (it crashed, or the run failed) it runs again once the claim timeout
//!   has passed, as it does its own claims of answers.
//! - **Scans**: every 30 seconds the host scans its local T3 for approvals,
//!   questions, agents, finished threads and projects ([`HostWork::scan`]).
//! - **Pushes**: only the leader posts. The host's pusher leaves each push as
//!   a pending-push row ([`Pusher::deferred`]), which the leader posts once
//!   it sees it, if what it announces still holds.
//! - **History**: the host is a Rocky admin like every worker pod (the root
//!   holder promotes it: `prism-worker make-admins`, [`crate::admin`]), so it
//!   seals during an outage, unless `PRISM_HOST_ROUTINE_SEALS=off`. Prism
//!   never asks Rocky to compact on a host (Rocky beta.16's routine seal
//!   doesn't compact either), but Rocky itself compacts on every admin after
//!   member changes, such as a promotion or demotion; the host watches its
//!   replica against [`HostRetention`].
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
    AssistantConversation, HOST_HEALTH_PORT, HOST_PROBE_EVERY_SECS, HOST_STALE_SECS, HOST_TABLES,
    HOST_WAIT_ALERT_SECS, HostEntry, HostEventReport, HostLoad, HostState, PrismClient, PrismError,
    Probe, RequestTable, T3ClientSessionRow, host_claim,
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
/// How many times a host retries a request it holds before it finishes it
/// as failed ([`HostWork::run_held`]): with a retry every claim timeout,
/// about half an hour. It then stops writing for it, and the error is on
/// the request for the owner to see.
pub const HOST_RUN_RETRIES: u32 = 6;
/// How [`HostSettings::from_env`]'s error starts when it needs this
/// machine's NetBird address and there is none yet: `prism host` waits for
/// NetBird instead of failing.
pub const NO_NETBIRD: &str = "no NetBird address";
/// How often `prism host` looks for its NetBird address while it waits.
const NETBIRD_WAIT: Duration = Duration::from_secs(5);
/// How long a stopping host's replica gets to close, within systemd's 90 s.
/// The first clean close of a large one took 13 s. launchd kills a Mac's
/// host after 5 s unless its agent sets a longer `ExitTimeOut`.
const CLOSE_WAIT: Duration = Duration::from_secs(60);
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
    /// A client API session: approvals.
    pub client_token: Option<String>,
    /// The environment ID the client session's approvals carry.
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

/// When the host's replica counts as under retention pressure: its files
/// reach `percent` of `bytes`. Rocky beta.16 offers no production call to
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
    /// The Rocky mesh listener, on NetBird by default.
    pub bind: SocketAddr,
    /// The Rocky attachment's loopback listener for the default bind.
    pub rocky_loopback: Option<SocketAddr>,
    pub advertise: String,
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
    /// `PRISM_HOST_HISTORY_LIMIT_BYTES`: how much history Rocky keeps before
    /// it refuses writes; `None` leaves Rocky's 64 MiB.
    pub history_limit: Option<usize>,
    pub retention: HostRetention,
}

impl HostSettings {
    /// `PRISM_HOST_MACHINE` (required: fleet's host name), `PRISM_HOST_DATA`,
    /// `PRISM_HOST_BIND` (default the NetBird address and 127.0.0.1, port
    /// 7411; a single address when set, including an explicit wildcard),
    /// `PRISM_HOST_ADVERTISE`
    /// (default tcp://<NetBird address>:<port>), `PRISM_HOST_HEALTH_BIND`
    /// (comma-separated; default the NetBird address and 127.0.0.1, port
    /// 7412; a wildcard such as 0.0.0.0 only when set here),
    /// `PRISM_HOST_HEALTH_URL` (default http://<NetBird address>:<port>/health),
    /// `PRISM_HOST_ALIASES` (only aliases the workers' config lists for this
    /// machine register; `cluster` and `auto` are refused),
    /// `PRISM_HOST_T3_ORIGIN` (default http://127.0.0.1:3773),
    /// `PRISM_HOST_T3_TOKEN(_FILE)`, `PRISM_HOST_T3_CLIENT_TOKEN(_FILE)`,
    /// `PRISM_HOST_T3_ENVIRONMENT`, and [`HostRetention::from_env`].
    ///
    /// `netbird` is this machine's NetBird address as found
    /// ([`netbird_address`]); `PRISM_HOST_NETBIRD_ADDRESS` overrides it.
    /// Every default above that needs it fails without it, with an error
    /// that starts with [`NO_NETBIRD`]. Addresses rather than
    /// `<machine>.netbird.cloud`: nothing the mesh decides depends on
    /// NetBird's DNS; the name is registered for people to read only.
    pub fn from_env(
        env: impl Fn(&str) -> Option<String>,
        netbird: Option<Ipv4Addr>,
    ) -> Result<Self, String> {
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
        let (bind, rocky_loopback) = match get("PRISM_HOST_BIND") {
            Some(b) => (
                b.trim()
                    .parse::<SocketAddr>()
                    .map_err(|err| format!("PRISM_HOST_BIND: {err}"))?,
                None,
            ),
            None => {
                let ip = need("PRISM_HOST_BIND")?;
                let loopback = (ip != Ipv4Addr::LOCALHOST)
                    .then_some(SocketAddr::from((Ipv4Addr::LOCALHOST, HOST_ROCKY_PORT)));
                (SocketAddr::from((ip, HOST_ROCKY_PORT)), loopback)
            }
        };
        let advertise = match get("PRISM_HOST_ADVERTISE") {
            Some(a) => a,
            None => format!("tcp://{}:{}", need("PRISM_HOST_ADVERTISE")?, bind.port()),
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
                mcp_expires_at: expiry("PRISM_HOST_T3_TOKEN_EXPIRES_AT")?,
                client_expires_at: expiry("PRISM_HOST_T3_CLIENT_TOKEN_EXPIRES_AT")?,
            },
            history_limit: get("PRISM_HOST_HISTORY_LIMIT_BYTES")
                .map(|v| v.trim().parse().ok().filter(|n| *n > 0))
                .map(|n| n.ok_or("PRISM_HOST_HISTORY_LIMIT_BYTES must be a positive number"))
                .transpose()?,
            retention: HostRetention::from_env(get)?,
            dns_name: format!("{machine}.netbird.cloud"),
            machine,
            aliases,
            bind,
            rocky_loopback,
            advertise,
            health_binds,
            health_url,
        })
    }
}

/// The port of a host's rocky-tcp listener by default.
pub const HOST_ROCKY_PORT: u16 = 7411;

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
/// directory, to get ready for a binary from before launch records
/// ([`rocky_prism::RUNS_LAUNCHES`]): it gives back the recorded launches it
/// holds (agents and fixes) to the leader, launches nothing more, and its
/// `/health` stops saying it runs `launches` and `fixes`. It writes how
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

/// `prism host create`: creates a new Prism database in `data_dir`, which
/// must be absent or empty, for a Rocky format break that no peer can sync
/// across (docs/rocky-v74-migration.md). The host that runs it next opens it
/// in place as the database's owner. Never run while `prism host` runs on
/// `data_dir`. The root key phrase stays in `prism-root.key` beside the
/// replica until the operator moves it to fleet's sops.
pub async fn create_command(data_dir: &Path) -> Result<(), Failure> {
    if !is_empty_or_absent(data_dir)? {
        return Err(format!(
            "{} is not empty: set the old replica aside first; `prism host create` \
             never replaces a replica",
            data_dir.display()
        )
        .into());
    }
    let client = PrismClient::open_or_create(data_dir.display().to_string(), None).await?;
    let node = client.node().await?;
    client.close().await?;
    println!(
        "created a new Prism database in {} as owner node {node}; its root key phrase is in {}",
        data_dir.display(),
        data_dir.join("prism-root.key").display()
    );
    Ok(())
}

/// `prism host import-conversations <file>`: writes the phone's conversations
/// that `scripts/export-conversations.py` read from an old replica into the
/// one in `data_dir`, after a new database started without them
/// (docs/rocky-v78-migration.md). A conversation this database already has is
/// left as it is, so running it again is safe. Never run while `prism host`
/// runs on `data_dir`.
pub async fn import_conversations_command(data_dir: &Path, file: &Path) -> Result<(), Failure> {
    let conversations: Vec<AssistantConversation> = serde_json::from_slice(&std::fs::read(file)?)?;
    if is_empty_or_absent(data_dir)? {
        return Err(format!("{} holds no replica", data_dir.display()).into());
    }
    let client = PrismClient::open_or_create(data_dir.display().to_string(), None).await?;
    let (mut written, mut kept) = (0, 0);
    for old in conversations {
        let id = old.conversation.conversation_id.clone();
        let save = client
            .save_assistant_conversation(old.conversation, 0, "", old.entries, old.history)
            .await;
        match save {
            Ok(_) => written += 1,
            Err(PrismError::Conflict(_)) => kept += 1,
            Err(err) => return Err(format!("conversation {id}: {err}").into()),
        }
    }
    client.close().await?;
    println!("wrote {written} conversations; {kept} were there already");
    Ok(())
}

fn is_empty_or_absent(path: &Path) -> std::io::Result<bool> {
    match std::fs::read_dir(path) {
        Ok(mut entries) => Ok(entries.next().transpose()?.is_none()),
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(true),
        Err(err) => Err(err),
    }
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

/// The key a held request's failed runs are counted under.
fn run_key(table: RequestTable, request_id: &str) -> String {
    match table {
        RequestTable::AgentRequests => format!("request:{request_id}"),
        _ => format!("message:{request_id}"),
    }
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
    /// Measures Rocky's retained history bytes for retention-pressure checks.
    /// Defaults to reading `secure_retained` read-only; overridable once Rocky
    /// exposes the metric directly (and in tests).
    pub retained_bytes: fn(&Path) -> Option<u64>,
    /// The URL others probe its `/health` at, as it registers it.
    pub health: String,
    /// Its NetBird name, registered for people to read only.
    pub dns_name: String,
    /// Aliases already said to be refused, so each is logged once.
    refused: std::sync::Mutex<BTreeSet<String>>,
    /// Failed runs per held request (`request:<id>`, `message:<id>`), in
    /// this process's memory: after [`HOST_RUN_RETRIES`] retries the request
    /// is finished as failed.
    failures: std::sync::Mutex<BTreeMap<String, u32>>,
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
    secrets: Secrets,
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
            retention: HostRetention::default(),
            retained_bytes: crate::rocky_status::retained_bytes,
            health: String::new(),
            dns_name: String::new(),
            refused: Default::default(),
            failures: Default::default(),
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

    /// One tick of measuring, every [`rocky_prism::HOST_LOAD_EVERY_SECS`]:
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
            .filter(|s| s.host == self.machine && s.status == rocky_prism::SPACE_RUNNING)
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
            pusher: Pusher::deferred(Arc::clone(&secrets)),
            cfg,
            secrets,
        })
    }

    /// Runs the fixes, answers, new agents, follow-ups and stops assigned
    /// to this host. Each is acknowledged first
    /// ([`PrismClient::acknowledge_held`]), so no device takes it over and
    /// the leader leaves it alone for a claim timeout. One it acknowledged
    /// earlier and never finished (it crashed, or the run failed) runs again
    /// once that was [`CLAIM_TIMEOUT_SECS`] ago; T3 takes the retry's launch
    /// with the same `clientRequestId` on the same session as the same
    /// thread. After [`HOST_RUN_RETRIES`] retries that failed (about half an
    /// hour), it finishes the request as failed with the last error, so the
    /// owner sees why, it stops being retried and written every claim
    /// timeout, and the leader's [`REQUESTS_CHECK`] stops counting it.
    /// Returns how many it ran. Approvals use the client API session. Other
    /// requests require the local MCP session.
    pub async fn run_held(&self) -> Result<usize, String> {
        let claim = self.claim();
        let draining = self.drain(&claim).await?;
        let mut requests = self
            .client
            .held_agent_requests(&claim)
            .await
            .map_err(|e| e.to_string())?;
        let messages = self
            .client
            .held_agent_messages(&claim)
            .await
            .map_err(|e| e.to_string())?;
        let mut fixes = self
            .client
            .held_alert_actions(&claim)
            .await
            .map_err(|e| e.to_string())?;
        if draining {
            // An older binary takes over: it launches nothing more.
            requests.clear();
            fixes.clear();
        }
        let approvals = self
            .client
            .held_requests(RequestTable::ApprovalAnswers, &claim)
            .await
            .map_err(|e| e.to_string())?;
        let questions = self
            .client
            .held_requests(RequestTable::QuestionAnswers, &claim)
            .await
            .map_err(|e| e.to_string())?;
        if requests.is_empty()
            && messages.is_empty()
            && fixes.is_empty()
            && approvals.is_empty()
            && questions.is_empty()
        {
            return Ok(0);
        }
        let r = self.requests_runner().await?;
        let mut ran = self.answer_approvals(&r, (self.now)()).await?;
        ran += self.answer_questions(&r, (self.now)()).await?;
        if self.t3.mcp_token.is_none() {
            return Ok(ran);
        }
        let mut failed = Vec::new();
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
        for req in &requests {
            let now = (self.now)();
            if !self
                .take_up(RequestTable::AgentRequests, &req.request_id, &claim, now)
                .await?
            {
                continue;
            }
            // One failing request doesn't hold up the others; it is tried
            // again after the claim timeout, up to HOST_RUN_RETRIES times.
            // One whose launch waits (for T3, or the owner) is no failure:
            // it is tried again after a backoff, however long it takes.
            let key = run_key(RequestTable::AgentRequests, &req.request_id);
            let wait_key = crate::launches::retry_key(RequestTable::AgentRequests, &req.request_id);
            match process_agent_request(
                &self.client,
                &r.cfg,
                &r.hub,
                &r.pusher,
                &r.secrets,
                &claim,
                now,
                req,
            )
            .await
            {
                Ok(crate::launches::Ran::Done) => {
                    self.ran(&key);
                    self.retries.done(&wait_key);
                    eprintln!(
                        "prism-worker: host {}: ran agent request {}",
                        self.machine, req.request_id
                    );
                    ran += 1;
                }
                Ok(crate::launches::Ran::Waiting(why)) => {
                    eprintln!(
                        "prism-worker: host {}: agent request {} waits: {why}",
                        self.machine, req.request_id
                    );
                    self.retries.wait(&wait_key, now);
                }
                Err(err) => failed.push(
                    self.run_failed(
                        RequestTable::AgentRequests,
                        &req.request_id,
                        &claim,
                        now,
                        &err,
                    )
                    .await,
                ),
            }
        }
        for msg in &messages {
            let now = (self.now)();
            if !self
                .acknowledge(RequestTable::AgentMessages, &msg.request_id, &claim, now)
                .await?
            {
                continue;
            }
            let key = run_key(RequestTable::AgentMessages, &msg.request_id);
            match process_agent_message(
                &self.client,
                &r.hub,
                &claim,
                now,
                msg,
                self.event_key.as_deref(),
            )
            .await
            {
                Ok(()) => {
                    self.ran(&key);
                    ran += 1;
                }
                Err(err) => failed.push(
                    self.run_failed(
                        RequestTable::AgentMessages,
                        &msg.request_id,
                        &claim,
                        now,
                        &err,
                    )
                    .await,
                ),
            }
        }
        if !failed.is_empty() {
            return Err(format!(
                "{}; each is tried again after {CLAIM_TIMEOUT_SECS} s, {HOST_RUN_RETRIES} times at most",
                failed.join("; ")
            ));
        }
        Ok(ran)
    }

    /// While `prism host drain` asks ([`DRAIN_FILE`]): gives back the
    /// recorded launches this host holds, says in its `/health` that it no
    /// longer runs `launches` or `fixes`, and writes how many it still
    /// holds. Otherwise keeps its `/health` saying everything it runs.
    /// True while draining.
    async fn drain(&self, claim: &str) -> Result<bool, String> {
        let path = self.data_dir.join(DRAIN_FILE);
        let state = std::fs::read_to_string(&path)
            .ok()
            .map(|t| serde_json::from_str::<DrainState>(&t).unwrap_or_default());
        let mut runs = HealthAnswer::new(&self.machine, &self.t3).runs;
        if state.is_some() {
            runs.retain(|r| r != "launches" && !r.starts_with("fixes"));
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
        let err = |e: rocky_prism::PrismError| e.to_string();
        // Whatever it acknowledged lately: nothing runs here any more.
        let agents = self
            .client
            .release_journaled_agents(&self.machine, i64::MAX)
            .await
            .map_err(err)?;
        let fixes = self
            .client
            .release_host_claims(&self.machine, i64::MAX, &[RequestTable::AlertActions], true)
            .await
            .map_err(err)?;
        if agents + fixes > 0 {
            eprintln!(
                "prism-worker: host {}: draining, gave back {agents} recorded agent launch(es) and {fixes} fix(es)",
                self.machine
            );
        }
        let mut left = 0;
        for held in self
            .client
            .held_requests(RequestTable::AgentRequests, claim)
            .await
            .map_err(err)?
        {
            if self
                .client
                .launch_record(RequestTable::AgentRequests, &held.request_id)
                .await
                .map_err(err)?
                .is_some()
            {
                left += 1;
            }
        }
        left += self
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

    /// Records a failed run of a held request or follow-up and, once it has
    /// failed more than [`HOST_RUN_RETRIES`] times, finishes it as failed
    /// with the error, so the host stops rewriting it every claim timeout.
    /// Returns the line to report.
    pub(crate) async fn run_failed(
        &self,
        table: RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
        err: &str,
    ) -> String {
        let key = run_key(table, request_id);
        let line = format!("{key}: {err}");
        let Some(tries) = self.failed(&key) else {
            return line;
        };
        let error = self.gave_up(err, tries);
        let finished = match table {
            RequestTable::AgentRequests => {
                self.client
                    .finish_agent_request(request_id, claim, now, "", "", &error)
                    .await
            }
            _ => {
                self.client
                    .finish_agent_message(request_id, claim, now, &error)
                    .await
            }
        };
        match finished {
            Ok(_) => {
                self.ran(&key);
                format!("{line}; gave up after {tries} tries")
            }
            Err(e) => format!("{line}; finishing it failed: {e}"),
        }
    }

    /// Records a failed run of `key`; `Some(tries)` once it has failed
    /// [`HOST_RUN_RETRIES`] retries after the first try, so it is given up.
    fn failed(&self, key: &str) -> Option<u32> {
        let mut failures = self
            .failures
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let tries = failures.entry(key.to_string()).or_insert(0);
        *tries += 1;
        (*tries > HOST_RUN_RETRIES).then_some(*tries)
    }

    /// Forgets `key`'s failures: it ran, or was given up.
    fn ran(&self, key: &str) {
        self.failures
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .remove(key);
    }

    /// The error a request given up after `tries` is finished with.
    fn gave_up(&self, err: &str, tries: u32) -> String {
        format!(
            "{err} (prism host on {} gave up after {tries} tries)",
            self.machine
        )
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
            Some(r) if r.state == rocky_prism::LaunchState::Uncertain => Ok(false),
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

    /// What this host scans itself: its T3 with an MCP session, its approvals
    /// with a client session. Every `prism host` owns its own local T3 scans.
    fn scans(&self) -> Vec<String> {
        let mut scans = Vec::new();
        if self.t3.mcp_token.is_some() {
            scans.push(rocky_prism::SCAN_T3.to_string());
        }
        if self.t3.client_token.is_some() {
            scans.push(rocky_prism::SCAN_APPROVALS.to_string());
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
        if let Some(session) = self.client_session()
            && let Err(err) =
                crate::approvals::scan_session(&self.client, &r.pusher, &session, now).await
        {
            eprintln!("prism-worker: host approval scan failed: {err}");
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
                let n = rocky_prism::Notification {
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

    /// Applies the approval answers assigned to this host.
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
            .claimable_approval_answers_for(now - CLAIM_TIMEOUT_SECS, &claim)
            .await
            .map_err(|e| e.to_string())?;
        for req in rows {
            if !self
                .acknowledge(RequestTable::ApprovalAnswers, &req.request_id, &claim, now)
                .await?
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
            .claimable_question_answers_for(now - CLAIM_TIMEOUT_SECS, &claim)
            .await
            .map_err(|e| e.to_string())?;
        for req in rows {
            if !self
                .acknowledge(RequestTable::QuestionAnswers, &req.request_id, &claim, now)
                .await?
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

    /// Registers this host's contact, node and health URL in the replica,
    /// so the others add it as a peer, probe it and address it requests.
    /// Written only when one of them changed; never a heartbeat.
    pub async fn register(&self) -> Result<(), String> {
        let now = (self.now)();
        let entry = HostEntry {
            machine: self.machine.clone(),
            aliases: self.registered_aliases().await,
            contact: self.client.contact().await.map_err(|e| e.to_string())?,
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

    /// Checks the replica and keeps the result in [`CHECK_FILE`] (never in
    /// the replica, which may be the one refusing writes): this replica's
    /// own dropped writes (reported for [`DROP_REPORTED_SECS`], then
    /// acknowledged in Rocky so its alert ends), a seal rebootstrap or lost
    /// compaction, a registration failing for [`REGISTRATION_STUCK_SECS`]
    /// (as when the replica waits on frames no peer fills in), and retention
    /// pressure ([`HostRetention`]). Each is a condition that ends by itself.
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
        // A blocking SQLite read (with a busy timeout): off the async runtime.
        // When `secure_retained` can't be read, the SQLite files' size is the
        // next best measure, so pressure is not silently reported as none.
        let measure = self.retained_bytes;
        let dir = self.data_dir.clone();
        let bytes = tokio::task::spawn_blocking(move || {
            measure(&dir).unwrap_or_else(|| crate::rocky_status::replica_bytes(&dir))
        })
        .await
        .map_err(|e| e.to_string())?;
        let pressure = self
            .retention
            .pressed(bytes)
            .then(|| {
                format!(
                    "the replica retains {} MiB of history, at least {}% of the {} MiB Rocky keeps; it shrinks only once Rocky compacts behind a seal",
                    bytes / (1024 * 1024),
                    self.retention.percent,
                    self.retention.bytes / (1024 * 1024)
                )
            })
            .or_else(|| crate::rocky_status::history_near_limit(status.alerts()));
        let mut blockers = crate::rocky_status::replica_blockers(&status);
        let registration = self
            .registration_failing
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        blockers.extend(registration_trouble(registration.as_ref(), now));
        let check = previous.next(
            own_drops.iter().map(|(_, line)| line.clone()).collect(),
            blockers,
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

/// The leader's duties for the hosts, every tick, decided from this
/// replica's own probes of their `/health` ([`watch_hosts`]), which write
/// nothing, with Rocky's own view as a veto ([`rocky_prism::RockyView`]).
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
///   [`rocky_prism::PEER_VIEW_SECS`]); and another registered host answers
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
pub async fn lead_hosts(client: &PrismClient, now: i64) {
    let hosts = match client.hosts().await {
        Ok(h) => h,
        Err(err) => {
            eprintln!("prism-worker: reading the mesh's hosts failed: {err}");
            return;
        }
    };
    // Read Rocky's view once per tick when a host may be down or due for
    // retirement.
    let mut view: Option<Option<rocky_prism::RockyView>> = None;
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
                // Unknown: its probes say nothing (or haven't for long). It
                // is never down for that, but one that hasn't answered for
                // an hour gets the down mark too, so a host gone for good
                // whose probes only ever say nothing is forgotten in time.
                let since = match state {
                    HostState::Down => client
                        .host_failing_since(&host.machine)
                        .unwrap_or(now - HOST_STALE_SECS),
                    _ => match client.host_silent_since(&host.machine) {
                        Some(since) if now - since >= HOST_DOWN_MARK_SECS => since,
                        _ => continue,
                    },
                };
                if view.is_none() {
                    view = Some(match client.rocky_view(now).await {
                        Ok(v) => Some(v),
                        Err(err) => {
                            eprintln!(
                                "prism-worker: reading Rocky's peers failed, so no host counts as down: {err}"
                            );
                            None
                        }
                    });
                }
                let Some(Some(view)) = &view else {
                    continue;
                };
                // Rocky heard from it lately: alive, whatever its /health says.
                if view.seen_since(&host.node, now - HOST_STALE_SECS) {
                    continue;
                }
                if state == HostState::Down {
                    down.insert(
                        host.machine.clone(),
                        format!(
                            "its health probes have failed for {} s and Rocky heard nothing from it",
                            now - since
                        ),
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
                    && !view.seen_since(&host.node, now - HOST_FORGET_SECS)
                    && !view.broken()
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
        // A host without an MCP session still answers approvals with its
        // client session: only what needs MCP is taken back for that.
        const NEEDS_MCP: [RequestTable; 4] = [
            RequestTable::AlertActions,
            RequestTable::AgentRequests,
            RequestTable::AgentMessages,
            RequestTable::QuestionAnswers,
        ];
        // What it holds that it can't run: a host rolled back to an older
        // binary says nothing in `runs` (it runs agents and follow-ups
        // only). Its started launches come too: the leader looks for their
        // threads itself, never launching one elsewhere (`crate::launches`).
        let cannot_run = |h: &HostEntry| -> Vec<RequestTable> {
            if client.host_state(&h.machine, now) != HostState::Live {
                return Vec::new();
            }
            [
                (RequestTable::AlertActions, rocky_prism::RUNS_FIXES),
                (RequestTable::QuestionAnswers, rocky_prism::RUNS_QUESTIONS),
                (RequestTable::ApprovalAnswers, rocky_prism::RUNS_APPROVALS),
            ]
            .into_iter()
            .filter(|(_, run)| !client.host_scans(&h.machine, run))
            .map(|(table, _)| table)
            .collect()
        };
        // A down host keeps the launches it started: it looks for their
        // threads itself when it is back.
        let take_back = match host {
            None => Some((
                "it isn't registered".to_string(),
                HOST_TABLES.to_vec(),
                true,
            )),
            Some(h) if down.contains_key(&h.machine) => {
                Some((down[&h.machine].clone(), HOST_TABLES.to_vec(), false))
            }
            Some(h) if !h.runs_requests => {
                Some(("it runs no requests".to_string(), NEEDS_MCP.to_vec(), true))
            }
            Some(h) => {
                let tables = cannot_run(h);
                (!tables.is_empty()).then(|| {
                    (
                        "its /health doesn't say it runs them (an older binary)".to_string(),
                        tables,
                        true,
                    )
                })
            }
        };
        // A live host on a binary that doesn't read launch records would
        // launch a recorded agent request again: the leader takes those
        // back and only looks for their threads (`crate::launches`).
        if let Some(h) = host
            && client.host_state(&h.machine, now) == HostState::Live
            && !client.host_scans(&h.machine, rocky_prism::RUNS_LAUNCHES)
        {
            match client
                .release_journaled_agents(&wait.machine, now - CLAIM_TIMEOUT_SECS)
                .await
            {
                Ok(n) if n > 0 => eprintln!(
                    "prism-worker: took back {n} recorded agent launch(es) from host {}: its /health doesn't say it runs launches (an older binary)",
                    wait.machine,
                ),
                Ok(_) => {}
                Err(err) => eprintln!(
                    "prism-worker: taking back host {}'s recorded launches failed: {err}",
                    wait.machine
                ),
            }
        }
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
const REQUESTS_WAIT_TEXT: &str = "The requests are still assigned to the host. Check `prism host`, its Rocky replica, and its T3.";

/// Forgets a host gone for [`HOST_FORGET_SECS`] ([`lead_hosts`] says when)
/// ([`PrismClient::retire_host`]): its registration and down mark go, so
/// nothing is addressed to it and no replica adds it as a peer again, and
/// its node is kept as retired. Rocky lets nobody unlink an admin's device
/// and only the root key demotes, so the root holder's next `make-admins`
/// run demotes it, which ends its identity and its devices with it (it stops
/// being a peer everywhere and frees its admin place), and clears the mark
/// ([`crate::admin::finish_retired_hosts`]). A host that never became an
/// admin is unlinked here at once.
async fn forget_host(client: &PrismClient, host: &HostEntry, now: i64) -> bool {
    if let Err(err) = client.retire_host(&host.machine, &host.node, now).await {
        eprintln!(
            "prism-worker: forgetting host {} failed: {err}",
            host.machine
        );
        return false;
    }
    let unlinked = !host.node.is_empty()
        && matches!(
            client.unlink_node(&host.node).await,
            Ok(rocky_prism::Unlink::Unlinked | rocky_prism::Unlink::UnknownDevice)
        );
    if unlinked {
        let _ = client.clear_retired(&host.machine).await;
    }
    eprintln!(
        "prism-worker: forgot host {} (node {}), gone for over {} days{}",
        host.machine,
        host.node,
        HOST_FORGET_SECS / 86_400,
        if unlinked {
            ": its device is unlinked"
        } else {
            ": the next make-admins run demotes it and unlinks its device"
        }
    );
    true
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

/// What a host's `/health` answers: its machine name, and what this binary
/// scans and answers itself ([`rocky_prism::SCAN_T3`],
/// [`rocky_prism::SCAN_APPROVALS`]; empty, and left out, on a binary from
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
    /// What this binary can run of what it holds, beside agents and
    /// follow-ups: `launches` (it reads launch records before it launches,
    /// always), `fixes` and `questions` with an MCP session, `approvals`
    /// with a client session. Whatever the published config says, so a
    /// leader can take back what a host rolled back to an older binary
    /// (which says nothing) can't run ([`lead_hosts`]).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub runs: Vec<String>,
    /// Whether it leads the mesh now ([`crate::mesh::Answer::leading`]);
    /// left out while it doesn't, so a host outside the election answers
    /// as before.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub leading: bool,
    /// Its live load ([`HostLoad`], sampled every
    /// [`rocky_prism::HOST_LOAD_EVERY_SECS`] by [`crate::host_load`]); left
    /// out before the first sample and by older binaries. Probers keep it
    /// in memory ([`PrismClient::note_host_load`]), so the leader knows
    /// every host's load without a replicated write.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub load: Option<HostLoad>,
}

impl HealthAnswer {
    /// The answer of a host with these sessions, before its first scan.
    pub fn new(machine: &str, t3: &HostT3) -> Self {
        // This binary reads launch records before it launches.
        let mut runs = vec!["launches".to_string()];
        if t3.mcp_token.is_some() {
            runs.extend(["fixes", "fixes-anywhere", "questions"].map(String::from));
        }
        if t3.client_token.is_some() {
            runs.push("approvals".to_string());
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
    /// scans, and the runs as [`rocky_prism::RUNS_FIXES`] and the like.
    fn capabilities(self) -> Vec<String> {
        let mut out = self.scans;
        out.extend(self.runs.into_iter().map(|r| format!("run:{r}")));
        out
    }
}

/// The answer `/health` gives, which the scan loop updates.
pub type SharedHealth = Arc<std::sync::Mutex<HealthAnswer>>;

/// The host's `/health`: who it is and what it scans. It holds no
/// reference to the replica or the request loop, so neither can hold it up.
pub fn health_router(answer: SharedHealth) -> axum::Router {
    host_health_router(answer, None)
}

/// [`health_router`] that also says whether this host leads the mesh now
/// (`mesh_health`, when it takes part in the election).
pub(crate) fn host_health_router(
    answer: SharedHealth,
    mesh_health: Option<crate::mesh::Health>,
) -> axum::Router {
    axum::Router::new().route(
        "/health",
        axum::routing::get(move || {
            let mut answer = answer
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .clone();
            if let Some(health) = &mesh_health {
                answer.leading = health.answer(answer.machine.clone()).leading;
            }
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

/// Probes, all at once (at most [`HOST_PROBE_TIMEOUT`]), each of `hosts`
/// this process has no live answer from: a device about to write a fix or
/// an answer that goes only to a host live to it and saying what it runs
/// (`rocky_prism::PrismClient::alert_action_host` and the like). With a cold
/// probe cache and the cluster down, the request would otherwise be written
/// unclaimed, and no host reads a request it doesn't hold. Writes nothing.
pub async fn probe_hosts_now(
    client: &PrismClient,
    http: &reqwest::Client,
    hosts: &[HostEntry],
    now: i64,
) {
    let probes = hosts
        .iter()
        .filter(|h| client.host_state(&h.machine, now) != HostState::Live)
        .map(|h| probe_judged(client, http, h, NetbirdRoute::Interface, now));
    futures_util::future::join_all(probes).await;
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
    row: &rocky_prism::AlertRow,
    now: i64,
) -> Result<(), rocky_prism::PrismError> {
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

/// Probes the host `target` names when this process can't tell whether it
/// is live yet (a device about to write a request for it, so the request is
/// pre-claimed for a live host). One probe, at most [`HOST_PROBE_TIMEOUT`];
/// nothing for a target that is no registered host running requests.
pub async fn probe_target(client: &PrismClient, http: &reqwest::Client, target: &str, now: i64) {
    let Ok(Some(host)) = client.host_for_target(target).await else {
        return;
    };
    if !host.runs_requests || client.host_state(&host.machine, now) == HostState::Live {
        return;
    }
    probe_judged(client, http, &host, NetbirdRoute::Interface, now).await;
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

/// The mesh as every worker and every host keeps it, in its own task:
/// every [`HOST_PROBE_EVERY_SECS`] it probes every registered host but its
/// `own` ([`probe_hosts`], reaching NetBird by `route`), whose `/health`
/// answer it notes as it is ([`PrismClient::note_own_host`]), and every
/// [`MESH_EVERY`] it adds their contacts as peers ([`keep_mesh`]). Neither
/// writes to the replica.
pub async fn watch_hosts(
    client: Arc<PrismClient>,
    own: Option<SharedHealth>,
    route: NetbirdRoute,
    now: Clock,
) {
    let http = probe_client().expect("reqwest client");
    let mut known = BTreeSet::new();
    let mut probes = tokio::time::interval(Duration::from_secs(HOST_PROBE_EVERY_SECS as u64));
    let mut mesh = tokio::time::interval(MESH_EVERY);
    for t in [&mut probes, &mut mesh] {
        t.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    }
    loop {
        tokio::select! {
            _ = probes.tick() => {
                let machine = own.as_ref().map(|own| note_own(&client, own, now()));
                probe_hosts(&client, &http, machine.as_deref().unwrap_or_default(), route, now()).await;
            }
            _ = mesh.tick() => {
                let added = keep_mesh(&client, &mut known).await;
                if added > 0 {
                    eprintln!("prism-worker: added {added} mesh host(s) as peers");
                }
            }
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

/// [`open_replica`], but Rocky keeps up to `bytes` of history before it
/// refuses writes. A joined replica gets that limit before it syncs: Rocky
/// seals once its history fills a quarter of the limit, so with its own
/// 64 MiB, the first passes over a long history would seal again and again.
async fn open_limited(
    data_dir: &str,
    network: rocky_sdk::Network,
    bytes: usize,
    env: impl Fn(&str) -> Option<String>,
) -> Result<PrismClient, Failure> {
    let limit = async |client: &PrismClient| {
        let before = client.limit_history(bytes).await?;
        eprintln!("prism-worker: host: Rocky keeps up to {bytes} bytes of history, not {before}");
        Ok::<(), Failure>(())
    };
    let directory = Path::new(data_dir);
    let joined = match auth::secret_from("PRISM_HOST_INVITATION", &env) {
        Some(code) => rocky_prism::enroll::matches_invitation(directory, code.trim())?,
        None => rocky_prism::enroll::joined_by_invitation(directory),
    };
    if joined {
        match PrismClient::open_or_create(data_dir.to_string(), None).await {
            Ok(client) => {
                limit(&client).await?;
                client.attach(network).await?;
                let peers = auth::secret_from("PRISM_HOST_PEERS", &env).unwrap_or_default();
                let peers = peers.split_whitespace().map(str::to_owned).collect();
                crate::provision::add_configured_peers(&client, peers).await;
                return Ok(client);
            }
            // Expired credentials, say: Rocky renews those over the network.
            Err(err) => eprintln!(
                "prism-worker: host: couldn't open the replica without a network, so its \
                 history limit follows the first sync: {err}"
            ),
        }
    }
    let client = open_replica(data_dir, network, env).await?;
    limit(&client).await?;
    Ok(client)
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
    if settings.bind.ip().is_unspecified() {
        eprintln!(
            "prism-worker: host: Rocky listens on every interface ({}), as PRISM_HOST_BIND says",
            settings.bind
        );
    }
    let rocky_bind = settings.rocky_loopback.unwrap_or(settings.bind);
    let attachment = rocky_tcp::Options::new(rocky_bind)
        .advertise(settings.advertise.clone())
        .start()
        .await
        .map_err(|err| format!("binding Rocky on {rocky_bind}: {err}"))?;
    let netbird_listener = if settings.rocky_loopback.is_some() {
        Some(
            tokio::net::TcpListener::bind(settings.bind)
                .await
                .map_err(|err| format!("binding Rocky on {}: {err}", settings.bind))?,
        )
    } else {
        None
    };
    let network = rocky_sdk::Network::Borrowed(attachment.transport());
    if env("PRISM_HOST_ROUTINE_SEALS").as_deref() == Some("off") {
        eprintln!("prism-worker: host: leaves routine seals to the other admins");
        rocky_prism::seal_routinely(false);
    }
    let client = Arc::new(match settings.history_limit {
        Some(bytes) => open_limited(&settings.data_dir, network, bytes, env).await?,
        None => open_replica(&settings.data_dir, network, env).await?,
    });
    let status = client.admin_status().await?;
    eprintln!(
        "prism-worker: host {} on Rocky node {} (advertised as {}, /health at {}), data at {}; {}",
        settings.machine,
        status.node,
        settings.advertise,
        settings.health_url,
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
    let advertised: SharedHealth = Arc::new(std::sync::Mutex::new(HealthAnswer::new(
        &settings.machine,
        &settings.t3,
    )));
    let leader = Config::load_host()?.map(|mut cfg| {
        if settings.t3.mcp_token.is_some() {
            let own = cfg.machines.entry(settings.machine.clone()).or_default();
            if own.has_t3() {
                own.t3_url = settings.t3.origin.clone();
                own.t3_token = "PRISM_HOST_T3_TOKEN".into();
            }
        }
        let cfg = Arc::new(cfg);
        let secrets = crate::auth::configured_secrets(&cfg, true);
        let mut work = crate::leader::LeaderWork::for_host(
            Arc::clone(&client),
            cfg,
            settings.machine.clone(),
            secrets,
        );
        work.event_key = crate::auth::secret_from("PRISM_EVENT_KEY", env).map(String::into_bytes);
        crate::leader::Leader::start(work)
    });
    // The host API (P10 step 3) on /health's listeners, `/health` included.
    let (cfg, source) = crate::host_api::host_config(env)?;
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
    let state = crate::host_api::host_state(
        Arc::clone(&client),
        &settings.machine,
        Path::new(&settings.data_dir),
        cfg,
        &settings.cluster_url,
        env,
    )
    .with_apk_store(apk_store)
    .with_local_t3(&settings.machine, settings.t3.clone());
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
    let (eligible_tx, eligible) = tokio::sync::watch::channel(crate::lease::Eligibility::Unknown);
    let mesh_health = leader.as_ref().map(|leader| leader.health.clone());
    let api_router = crate::host_api::host_router_with_mesh(
        state.with_eligibility(eligible),
        Arc::clone(&advertised),
        mesh_health.clone(),
    );
    let wildcard_router = host_health_router(Arc::clone(&advertised), mesh_health);
    let api =
        crate::host_api::serve_api(&settings.health_binds, api_router, wildcard_router).await?;
    let (stop_probe, probe_stop) = tokio::sync::watch::channel(false);
    let probe_client = Arc::clone(&client);
    let health_probe = tokio::spawn(crate::health::watch_replica(
        move || {
            let client = Arc::clone(&probe_client);
            async move { client.leader_ready().await }
        },
        eligible_tx,
        crate::health::PROBE_EVERY,
        probe_stop,
    ));
    let mut background = tokio::task::JoinSet::new();
    if let Some(every) = crate::rocky_status::interval(
        std::env::var(crate::rocky_status::EVERY_ENV)
            .ok()
            .as_deref(),
    ) {
        background.spawn(crate::rocky_status::watch(
            Arc::clone(&client),
            settings.data_dir.clone().into(),
            every,
        ));
    }
    let mut work = HostWork::new(Arc::clone(&client), &settings.machine, settings.t3.clone());
    work.aliases = settings.aliases.clone();
    work.data_dir = PathBuf::from(&settings.data_dir);
    work.retention = settings.retention;
    work.health = settings.health_url.clone();
    work.dns_name = settings.dns_name.clone();
    work.advertised = advertised;
    work.workload_log = workload_log;
    work.event_key = host_event_key;
    let netbird_task = netbird_listener.map(|listener| {
        tokio::spawn(async move {
            if let Err(err) = forward_rocky(listener, rocky_bind).await {
                eprintln!("prism-worker: host: Rocky NetBird listener stopped: {err}");
            }
        })
    });
    let stopped = run(Arc::new(work), stop).await;
    if let Some(task) = netbird_task {
        task.abort();
        let _ = task.await;
    }
    api.task.abort();
    let _ = api.task.await;
    stop_probe.send_replace(true);
    let _ = health_probe.await;
    if let Some(leader) = leader {
        leader.shutdown().await;
    }
    background.shutdown().await;
    crate::provision::close(&client, CLOSE_WAIT).await;
    attachment.close().await;
    stopped
}

/// Rocky accepts one TCP bind per attachment. Forward the NetBird listener
/// to loopback so both addresses serve the same replica and local clients
/// can still reach it when the NetBird route goes away.
async fn forward_rocky(
    listener: tokio::net::TcpListener,
    upstream: SocketAddr,
) -> std::io::Result<()> {
    let mut connections = tokio::task::JoinSet::new();
    loop {
        tokio::select! {
            accepted = listener.accept() => {
                // A failed accept (an aborted handshake, too many open
                // files) must not end the listener for good: log it and go
                // on, pausing briefly so a lasting error can't spin.
                let mut local = match accepted {
                    Ok((local, _)) => local,
                    Err(error) => {
                        eprintln!("prism-worker: host: Rocky NetBird listener: accept failed: {error}");
                        tokio::time::sleep(Duration::from_millis(200)).await;
                        continue;
                    }
                };
                connections.spawn(async move {
                    if let Ok(mut rocky) = tokio::net::TcpStream::connect(upstream).await {
                        let _ = tokio::io::copy_bidirectional(&mut local, &mut rocky).await;
                    }
                });
            }
            _ = connections.join_next(), if !connections.is_empty() => {}
        }
    }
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
    let every = Duration::from_secs(rocky_prism::HOST_LOAD_EVERY_SECS.unsigned_abs());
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
                ("PRISM_HOST_MACHINE", "David-MB"),
                ("PRISM_HOST_ALIASES", "mb, macbook"),
                ("PRISM_HOST_T3_TOKEN", "mcp"),
            ]),
            NB,
        )
        .expect("settings");
        assert_eq!(s.machine, "david-mb");
        assert_eq!(s.aliases, ["mb", "macbook"]);
        assert_eq!(s.bind.port(), 7411);
        assert_eq!(s.t3.origin, "http://127.0.0.1:3773");
        assert_eq!(s.t3.mcp_token.as_deref(), Some("mcp"));
        assert!(s.t3.client_token.is_none());
        assert_eq!(s.retention, HostRetention::default());
        // The workers' own targets and the machine's own name are no alias.
        for bad in ["cluster", "auto", "david-mb", "@Cluster"] {
            let err = HostSettings::from_env(
                env(&[
                    ("PRISM_HOST_MACHINE", "david-mb"),
                    ("PRISM_HOST_ALIASES", bad),
                ]),
                NB,
            )
            .expect_err(bad);
            assert!(err.contains("reserved"), "{bad}: {err}");
        }
        // Retention thresholds are settings.
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "david-mb"),
                ("PRISM_HOST_COMPACT_PERCENT", "50"),
                ("PRISM_HOST_RETENTION_BYTES", "1000"),
                ("PRISM_HOST_HISTORY_LIMIT_BYTES", "1073741824"),
            ]),
            NB,
        )
        .expect("settings");
        assert_eq!((s.retention.percent, s.retention.bytes), (50, 1000));
        assert!(s.retention.pressed(500) && !s.retention.pressed(499));
        assert_eq!(s.history_limit, Some(1 << 30));
        for (k, v) in [
            ("PRISM_HOST_COMPACT_PERCENT", "101"),
            ("PRISM_HOST_COMPACT_PERCENT", "0"),
            ("PRISM_HOST_RETENTION_BYTES", "lots"),
            ("PRISM_HOST_HISTORY_LIMIT_BYTES", "0"),
            ("PRISM_HOST_HISTORY_LIMIT_BYTES", "1 GiB"),
        ] {
            assert!(
                HostSettings::from_env(env(&[("PRISM_HOST_MACHINE", "david-mb"), (k, v)]), NB)
                    .is_err(),
                "{k}={v}"
            );
        }
    }

    /// Review 3, items 1 and 3: everything the host registers and listens
    /// on is its NetBird address, never a name that needs NetBird's DNS and
    /// never every interface unless that is set explicitly.
    #[test]
    fn a_host_registers_and_listens_on_its_netbird_address() {
        let machine = [("PRISM_HOST_MACHINE", "david-mb")];
        let s = HostSettings::from_env(env(&machine), NB).expect("settings");
        assert_eq!(s.health_url, "http://100.64.0.9:7412/health");
        assert_eq!(s.advertise, "tcp://100.64.0.9:7411");
        assert_eq!(s.bind.to_string(), "100.64.0.9:7411");
        assert_eq!(
            s.rocky_loopback.expect("loopback").to_string(),
            "127.0.0.1:7411"
        );
        assert_eq!(s.dns_name, "david-mb.netbird.cloud");
        let binds: Vec<String> = s.health_binds.iter().map(ToString::to_string).collect();
        assert_eq!(binds, ["100.64.0.9:7412", "127.0.0.1:7412"]);
        assert!(!s.health_binds.iter().any(|b| b.ip().is_unspecified()));
        // The override wins over what was found.
        let s = HostSettings::from_env(
            env(&[
                ("PRISM_HOST_MACHINE", "david-mb"),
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
                ("PRISM_HOST_MACHINE", "david-mb"),
                ("PRISM_HOST_BIND", "10.0.0.5:7411"),
                ("PRISM_HOST_ADVERTISE", "tcp://10.0.0.5:7411"),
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
                ("PRISM_HOST_MACHINE", "david-mb"),
                ("PRISM_HOST_BIND", "0.0.0.0:7411"),
                ("PRISM_HOST_HEALTH_BIND", "0.0.0.0:7412"),
            ]),
            NB,
        )
        .expect("wildcard");
        assert!(s.health_binds[0].ip().is_unspecified());
        assert!(s.bind.ip().is_unspecified());
        assert!(s.rocky_loopback.is_none());
        assert_eq!(s.health_url, "http://100.64.0.9:7412/health");
        assert!(
            HostSettings::from_env(
                env(&[
                    ("PRISM_HOST_MACHINE", "david-mb"),
                    ("PRISM_HOST_HEALTH_BIND", "everywhere"),
                ]),
                NB,
            )
            .is_err()
        );
    }

    #[tokio::test]
    async fn a_replica_joins_and_syncs_through_the_second_rocky_listener() {
        let dir = tempfile::tempdir().expect("tempdir");
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .expect("loopback bind");
        let contact = format!("tcp://{}", listener.local_addr().expect("loopback address"));
        let upstream = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .advertise(contact)
            .start()
            .await
            .expect("Rocky attachment");
        let relay = tokio::spawn(forward_rocky(
            listener,
            upstream.local_addr().expect("Rocky address"),
        ));
        let node = PrismClient::open_or_create(
            dir.path().join("owner").display().to_string(),
            rocky_sdk::Network::Borrowed(upstream.transport()).into(),
        )
        .await
        .expect("open owner");
        let other_link = loopback().await;
        let other = join_host(dir.path(), &node, "david-mb", &other_link).await;
        node.set_setting("test.loopback", "synced", 1)
            .await
            .expect("write");
        wait_until("loopback replica syncs", || async {
            other
                .get_setting("test.loopback")
                .await
                .ok()
                .flatten()
                .as_deref()
                == Some("synced")
        })
        .await;
        close_arc(other).await;
        other_link.close().await;
        node.close().await.expect("close");
        relay.abort();
        let _ = relay.await;
        upstream.close().await;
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
        let health = crate::testutil::FakeHealth::start("david-tp").await;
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
        assert_eq!(client.host_load("david-tp"), Some(load));
        assert_eq!(client.host_load("david-mb"), None);
        health.set_load(None);
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now + 30).await;
        assert_eq!(client.host_load("david-tp"), None);
        // `/health` says `load` in camelCase, and leaves it out before the first sample.
        let mut answer = HealthAnswer::new("david-tp", &HostT3::default());
        answer.load = Some(HostLoad::default());
        let json = serde_json::to_value(&answer).expect("json");
        assert_eq!(json["load"]["runningSpaces"], 0);
        assert!(
            serde_json::to_value(HealthAnswer::new("david-tp", &HostT3::default()))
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
                    machine: "david-mb".into(),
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
        assert_eq!(body, serde_json::json!({ "machine": "david-mb" }));
    }

    /// Review 3, item 1: what a probe found. A name that doesn't resolve is
    /// no evidence (Unknown); an address that refuses, an error status or
    /// another machine is (Failed).
    #[tokio::test]
    async fn a_probe_tells_failed_from_could_not_try() {
        let http = reqwest::Client::new();
        let up = crate::testutil::FakeHealth::start("david-mb").await;
        let host = |health: &str| HostEntry {
            machine: "david-mb".into(),
            health: health.into(),
            ..HostEntry::default()
        };
        assert_eq!(probe_host(&http, &host(&up.url)).await, Probe::Answered);
        let other = HostEntry {
            machine: "david-tp".into(),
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
            "http://david-mb.invalid:7412/health",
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
        assert!(!client.leader_synced_since(0).await.expect("no mark"));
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
        assert!(client.leader_synced_since(1000).await.expect("since"));
        // An outage that began after the mark, and Rocky has no exchange
        // with the leader's node to show: no proof.
        assert!(!client.leader_synced_since(2000).await.expect("no proof"));
        assert!(
            client
                .mark_leader("prism-worker-1", 3000)
                .await
                .expect("new leader")
        );
        let mark = client.leader_mark().await.expect("read").expect("mark");
        assert_eq!((mark.worker.as_str(), mark.since), ("prism-worker-1", 3000));
        // A new leader's mark, written after the outage, is the proof.
        assert!(client.leader_synced_since(2000).await.expect("new mark"));
        client.close().await.expect("close");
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

    /// `prism host create` makes the owner's replica for a format break: the
    /// host then opens it in place even with the invitation it joined the
    /// old database with still configured, and it issues invitations. A
    /// directory that holds anything is never replaced.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_created_database_opens_in_place_and_create_never_replaces_a_replica() {
        let dir = tempfile::tempdir().expect("tempdir");
        let replica = dir.path().join("replica");
        create_command(&replica).await.expect("create");
        assert!(replica.join("prism-root.key").is_file());

        let old_net = loopback().await;
        let old = PrismClient::open_or_create(
            dir.path().join("old").display().to_string(),
            Some(rocky_sdk::Network::Borrowed(old_net.transport())),
        )
        .await
        .expect("old database");
        let stale = old
            .invite(Some("prism-host-david-server"))
            .await
            .expect("invite");
        old.close().await.expect("close");
        old_net.close().await;

        let attachment = loopback().await;
        let host = open_replica(
            &replica.display().to_string(),
            rocky_sdk::Network::Borrowed(attachment.transport()),
            env(&[("PRISM_HOST_INVITATION", stale.as_str())]),
        )
        .await
        .expect("opened in place");
        host.invite(Some("prism-host-david-tp"))
            .await
            .expect("the owner invites");
        host.close().await.expect("close");
        attachment.close().await;
        assert!(!rocky_prism::enroll::joined_by_invitation(&replica));

        let err = create_command(&replica).await.expect_err("refused");
        assert!(err.to_string().contains("not empty"), "{err}");
    }

    /// Conversations from an old database arrive whole, and a second import
    /// changes nothing.
    #[tokio::test(flavor = "multi_thread")]
    async fn conversations_of_an_old_database_are_imported_once() {
        let dir = tempfile::tempdir().expect("tempdir");
        let replica = dir.path().join("replica");
        let file = dir.path().join("conversations.json");
        let old = AssistantConversation {
            conversation: rocky_prism::AssistantConversationRow {
                conversation_id: "c1".into(),
                device: "david-pixel".into(),
                title: "Trains".into(),
                created_at: 100,
                updated_at: 200,
                revision: 7,
            },
            entries: vec![rocky_prism::AssistantEntry {
                entry_id: "e1".into(),
                body: r#"{"text":"hi"}"#.into(),
            }],
            history: vec![r#"{"role":"user"}"#.into()],
        };
        std::fs::write(&file, serde_json::to_vec(&[&old]).unwrap()).unwrap();
        import_conversations_command(&replica, &file)
            .await
            .expect_err("never creates a database");

        create_command(&replica).await.expect("create");
        for _ in 0..2 {
            import_conversations_command(&replica, &file)
                .await
                .expect("import");
            let client = PrismClient::open_or_create(replica.display().to_string(), None)
                .await
                .expect("open");
            let mut expected = old.clone();
            expected.conversation.revision = 1;
            assert_eq!(client.assistant_conversation("c1").await.unwrap(), expected);
            client.close().await.expect("close");
        }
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

    /// A joined host has its history limit before it syncs: with one that is
    /// used up already, nothing arrives until the limit rises.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_joined_host_gets_its_history_limit_before_it_syncs() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (a, b, c) = (loopback().await, loopback().await, loopback().await);
        let pod0 = PrismClient::open_or_create(
            dir.path().join("pod0").display().to_string(),
            rocky_sdk::Network::Borrowed(a.transport()).into(),
        )
        .await
        .expect("create");
        let remember = async |key: &str| {
            pod0.upsert_memory(key, "text", &[], None, "test", 1_796_800_000)
                .await
                .expect("write");
        };
        let host = join_host(dir.path(), &pod0, "david-mb", &b).await;
        remember("before").await;
        wait_until("the host syncs", || async {
            matches!(host.get_memory("before").await, Ok(Some(_)))
        })
        .await;
        Arc::into_inner(host)
            .expect("one owner")
            .close()
            .await
            .expect("close");
        b.close().await;
        remember("while-away").await;

        let peers = pod0.contact().await.expect("contact");
        let directory = dir.path().join("david-mb").display().to_string();
        let host = open_limited(
            &directory,
            rocky_sdk::Network::Borrowed(c.transport()),
            1,
            env(&[("PRISM_HOST_PEERS", peers.as_str())]),
        )
        .await
        .expect("opens although its history is over the limit");
        tokio::time::sleep(Duration::from_secs(5)).await;
        assert!(matches!(host.get_memory("while-away").await, Ok(None)));
        assert_eq!(host.limit_history(1 << 30).await.expect("limit"), 1);
        remember("after").await;
        wait_until("the host gets all it missed", || async {
            matches!(host.get_memory("while-away").await, Ok(Some(_)))
                && matches!(host.get_memory("after").await, Ok(Some(_)))
        })
        .await;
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
        let tp_health = crate::testutil::FakeHealth::start("david-tp").await;
        let mut tp_work = HostWork::new(
            Arc::clone(&tp),
            "david-tp",
            HostT3 {
                origin: t3_url.clone(),
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        tp_work.health = tp_health.url.clone();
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
        // david-mb's mesh task probes david-tp's /health (nothing written).
        assert_eq!(
            probe_hosts(
                &mb,
                &reqwest::Client::new(),
                "david-mb",
                NetbirdRoute::Interface,
                now
            )
            .await,
            1
        );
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
                &Default::default(),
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
        t3.reads.lock().unwrap().insert(
            "t-own".into(),
            serde_json::json!({"thread": {"status": "running"}}),
        );
        let work = HostWork::new(
            Arc::clone(&client),
            "david-tp",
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

    /// A standalone replica with david-tp registered as a host whose
    /// `/health` is `health`.
    async fn replica_with_host(dir: &Path, health: &str, now: i64) -> Arc<PrismClient> {
        let client = Arc::new(
            PrismClient::open_or_create(dir.display().to_string(), None)
                .await
                .expect("open"),
        );
        let entry = HostEntry {
            machine: "david-tp".into(),
            contact: "rocky://peer/test".into(),
            health: health.into(),
            runs_requests: true,
            registered_at: now,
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
    }

    /// A request a device wrote pre-claimed for this host starts as soon as
    /// it reaches the host's replica (`crate::leader::Wake`), not at the
    /// next [`RUN_EVERY`] tick: the phone's switch to T3 waits for no poll.
    /// The loop here ticks once a minute, so only the change can start it.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_held_request_starts_as_soon_as_it_reaches_the_host() {
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("david-tp").await;
        health.set_scans(&[rocky_prism::SCAN_T3]);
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
            "david-tp",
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
        client
            .request_agent(
                "x1",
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
        let outcome = loop {
            let o = client
                .request_outcome(RequestTable::AgentRequests, "x1")
                .await
                .expect("read")
                .expect("x1");
            if o.done_at.is_some() || written.elapsed() > Duration::from_secs(30) {
                break o;
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        };
        let took = written.elapsed();
        running.abort();
        let _ = running.await;
        assert_eq!(outcome.claimed_by.as_deref(), Some("host:david-tp"));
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

    /// Review of PR #72, item 1: the leader fails over in the middle of a
    /// handoff. The new leader's replica never got the old leader's write,
    /// so it sees the request (from an app older than this version)
    /// unclaimed too. Before its first probe round it leaves it alone; then
    /// it routes it as the old leader did, to the same live host, and
    /// neither leader launches anything. The host runs it once.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_leader_that_missed_a_handoff_hands_the_request_to_the_same_host() {
        use crate::leader::LeaderWork;
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("david-tp").await;
        health.set_scans(&[rocky_prism::SCAN_T3]);
        let host_t3 = FakeT3::default();
        let host_origin = serve(host_t3.router()).await;
        let now = chrono::Utc::now().timestamp();
        let claim = |client: Arc<PrismClient>| async move {
            client
                .request_outcome(RequestTable::AgentRequests, "x1")
                .await
                .expect("read")
                .expect("x1")
                .claimed_by
        };
        let dir = tempfile::tempdir().expect("tempdir");
        let mut leaders = Vec::new();
        for worker in ["prism-worker-0", "prism-worker-1"] {
            let client = replica_with_host(&dir.path().join(worker), &health.url, now).await;
            // Written by an older app: unclaimed, on each replica.
            client
                .request_agent(
                    "x1",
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
            let t3 = FakeT3::default();
            let cfg = Arc::new(
                Config::parse(
                    &serde_json::json!({
                        "cluster_machine": "david-server",
                        "machines": {
                            "david-server": {
                                "t3_url": serve(t3.router()).await,
                                "t3_token": "T3_ACCESS_TOKEN"
                            },
                            "david-tp": {}
                        }
                    })
                    .to_string(),
                )
                .expect("config"),
            );
            let secrets: Secrets =
                Arc::new(|name: &str| (name == "T3_ACCESS_TOKEN").then(|| "t3-token".to_string()));
            let mut leader = LeaderWork::new(Arc::clone(&client), cfg, worker.into(), secrets);
            leader.now = Arc::new(move || now);
            leaders.push((leader, client, t3));
        }
        // The new leader before its first probe round: hands off of nothing,
        // runs nothing.
        leaders[1].0.tick().await.expect("tick");
        assert_eq!(claim(Arc::clone(&leaders[1].1)).await, None);
        assert_eq!(leaders[1].2.launch_calls(), 0);
        for (leader, client, t3) in &leaders {
            probe_hosts(client, &reqwest::Client::new(), "", NetbirdRoute::Node, now).await;
            leader.tick().await.expect("tick");
            assert_eq!(
                claim(Arc::clone(client)).await.as_deref(),
                Some("host:david-tp")
            );
            assert_eq!(
                t3.launch_calls(),
                0,
                "a leader never runs what it hands off"
            );
        }
        let work = HostWork::new(
            Arc::clone(&leaders[0].1),
            "david-tp",
            HostT3 {
                origin: host_origin,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        assert_eq!(work.run_held().await.expect("run"), 1);
        assert_eq!(work.run_held().await.expect("again"), 0);
        assert_eq!(host_t3.launch_calls(), 1);
        drop(work);
        for (leader, client, _) in leaders {
            drop(leader);
            close_arc(client).await;
        }
    }

    /// Review of PR #72, item 2: a fix is routed only to a live runner that
    /// scans its own T3, never to the first configured one when it is down,
    /// and the leader takes a down host's fixes back like its agents.
    #[tokio::test]
    async fn fixes_go_to_a_live_runner_and_come_back_from_a_down_one() {
        use rocky_prism::{ACTION_FIX, AlertActionRequest, AlertFilter};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let client = replica_with_host(dir.path(), "", now).await;
        let mb = HostEntry {
            machine: "david-mb".into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}david-mb", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "david-tp",
                "ssh_runners": ["david-mb", "david-tp"],
                "machines": {
                    "david-mb": {"t3_url": "http://mb"},
                    "david-tp": {"t3_url": "http://tp"},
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
            rocky_prism::SCAN_T3.to_string(),
            rocky_prism::RUNS_FIXES.to_string(),
        ];
        // david-mb, the first runner, answered once, then failed for 2 min.
        client.note_host_probe("david-mb", true, now - 600);
        client.note_host_scans("david-mb", &scans);
        client.note_host_probe("david-mb", false, now - HOST_STALE_SECS);
        client.note_host_probe("david-tp", true, now);
        client.note_host_scans("david-tp", &scans);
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
            requested_by: "david-pixel".into(),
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
        assert_eq!(claimed("f1").await.as_deref(), Some("host:david-tp"));
        // With david-tp down too, nothing is routed to a host.
        client.note_host_probe("david-tp", false, now + 10);
        let later = now + 10 + HOST_STALE_SECS;
        client
            .request_alert_action(fix("f2"), later)
            .await
            .expect("fix");
        assert_eq!(claimed("f2").await, None);
        // david-tp acknowledged f1 (at now + 1) and is down: once that is a
        // claim timeout old, the leader takes the fix back.
        assert!(
            client
                .acknowledge_held(RequestTable::AlertActions, "f1", "host:david-tp", now, 0)
                .await
                .expect("ack")
        );
        assert_eq!(
            client
                .release_host_claims("david-tp", now + 1, &HOST_TABLES, false)
                .await
                .expect("release"),
            0,
            "acknowledged less than the claim timeout ago"
        );
        assert_eq!(
            client
                .release_host_claims("david-tp", now + 2, &HOST_TABLES, false)
                .await
                .expect("release"),
            1
        );
        assert_eq!(claimed("f1").await, None);
        close_arc(client).await;
    }

    /// A fix routed to one of the SSH runners, its fix on the no-T3 machine,
    /// with david-mb registered next to david-tp.
    async fn ssh_runner_fix_rig(
        dir: &Path,
        now: i64,
        t3_url: &str,
    ) -> (Arc<PrismClient>, Config, rocky_prism::AlertView) {
        use rocky_prism::AlertFilter;
        let client = replica_with_host(dir, "", now).await;
        let mb = HostEntry {
            machine: "david-mb".into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}david-mb", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "david-tp",
                "ssh_runners": ["david-mb", "david-tp"],
                "machines": {
                    "david-mb": {"t3_url": t3_url, "t3_token": "T3_TOKEN"},
                    "david-tp": {"t3_url": t3_url, "t3_token": "T3_TOKEN"},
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
        [
            rocky_prism::SCAN_T3,
            rocky_prism::SCAN_APPROVALS,
            rocky_prism::RUNS_FIXES,
            rocky_prism::RUNS_QUESTIONS,
            rocky_prism::RUNS_APPROVALS,
            rocky_prism::RUNS_LAUNCHES,
        ]
        .map(String::from)
        .to_vec()
    }

    /// Re-review 2: a fix whose launch david-tp started keeps that
    /// assignment when david-tp goes down and david-mb, the other runner,
    /// is live: no release, no device takeover, and once the leader takes
    /// it (a host that can't run it) it looks for the thread on david-tp's
    /// T3 itself and never hands it to david-mb. A fix whose launch never
    /// started does go to david-mb.
    #[tokio::test]
    async fn a_started_fix_stays_on_its_runners_t3_whichever_host_is_live() {
        use rocky_prism::{ACTION_FIX, AlertActionRequest, LaunchRecord};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let (client, cfg, alert) = ssh_runner_fix_rig(dir.path(), now, "http://127.0.0.1:9").await;
        let caps = all_capabilities();
        client.note_host_probe("david-mb", false, now - HOST_STALE_SECS - 30);
        client.note_host_probe("david-mb", false, now);
        client.note_host_probe("david-tp", true, now);
        client.note_host_scans("david-tp", &caps);
        let fix = |id: &str| AlertActionRequest {
            request_id: id.into(),
            alert: alert.key.clone(),
            kind: ACTION_FIX.into(),
            requested_by: "david-pixel".into(),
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
        assert_eq!(claimed("f1").await.as_deref(), Some("host:david-tp"));
        // david-tp acknowledges it and records its launch, then dies.
        assert!(
            client
                .acknowledge_held(
                    RequestTable::AlertActions,
                    "f1",
                    "host:david-tp",
                    now + 1,
                    0
                )
                .await
                .expect("ack")
        );
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "alert_actions".into(),
                    request_id: "f1".into(),
                    runner: "host:david-tp".into(),
                    machine: "no-t3".into(),
                    client: "david-tp".into(),
                    host: "david-tp".into(),
                    started_at: now + 1,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                now + 1,
            )
            .await
            .expect("record");
        let later = now + 1000;
        client.note_host_probe("david-tp", false, later - HOST_STALE_SECS - 30);
        client.note_host_probe("david-tp", false, later);
        client.note_host_probe("david-mb", true, later);
        client.note_host_scans("david-mb", &caps);
        // Down: it keeps its started launch.
        assert_eq!(
            client
                .release_host_claims("david-tp", later, &HOST_TABLES, false)
                .await
                .expect("release"),
            0
        );
        assert!(
            !client
                .take_over_host_claim(
                    RequestTable::AlertActions,
                    "f1",
                    "device:david-pixel",
                    later,
                    later,
                    Some("host:david-tp"),
                )
                .await
                .expect("take over")
        );
        assert_eq!(claimed("f1").await.as_deref(), Some("host:david-tp"));
        // A new fix, never started, goes to the live runner.
        client
            .request_alert_action(fix("f2"), later)
            .await
            .expect("fix");
        assert_eq!(claimed("f2").await.as_deref(), Some("host:david-mb"));
        // Taken from a host that can't run it, the leader keeps the
        // assignment: it looks on david-tp's T3 (which doesn't answer) and
        // waits, never handing it to david-mb or launching anything.
        assert_eq!(
            client
                .release_host_claims("david-tp", later, &HOST_TABLES, true)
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
        use rocky_prism::{ACTION_FIX, AlertActionRequest, LaunchRecord};
        let now = chrono::Utc::now().timestamp();
        let dir = tempfile::tempdir().expect("tempdir");
        let (client, _cfg, alert) = ssh_runner_fix_rig(dir.path(), now, "http://127.0.0.1:9").await;
        // david-tp answers, as a binary from before P10 step 6.
        client.note_host_probe("david-tp", true, now);
        client.note_host_scans("david-tp", &[]);
        let old = now - 1000;
        for id in ["f1", "f2", "f3"] {
            client
                .request_alert_action(
                    AlertActionRequest {
                        request_id: id.into(),
                        alert: alert.key.clone(),
                        kind: ACTION_FIX.into(),
                        requested_by: "david-pixel".into(),
                        instruction: id.to_string(),
                    },
                    old,
                )
                .await
                .expect("fix");
            client
                .handoff_unclaimed(RequestTable::AlertActions, id, "david-tp")
                .await
                .expect("hand off");
        }
        // f2 acknowledged just now: it may be running.
        assert!(
            client
                .acknowledge_held(
                    RequestTable::AlertActions,
                    "f2",
                    "host:david-tp",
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
                    runner: "host:david-tp".into(),
                    client: "david-tp".into(),
                    host: "david-tp".into(),
                    started_at: old,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                old,
            )
            .await
            .expect("record");
        client
            .request_agent("a1", "do", "david-tp", "x", "", "", "david-pixel", old)
            .await
            .expect("agent");
        // a2's launch is recorded: the old binary would launch it again.
        client
            .request_agent("a2", "do", "david-tp", "y", "", "", "david-pixel", old)
            .await
            .expect("agent");
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "agent_requests".into(),
                    request_id: "a2".into(),
                    runner: "host:david-tp".into(),
                    client: "david-tp".into(),
                    host: "david-tp".into(),
                    started_at: old,
                    attempt: 1,
                    ..LaunchRecord::default()
                },
                old,
            )
            .await
            .expect("record");
        client
            .upsert_open_question(&rocky_prism::QuestionRow {
                question_id: "q1".into(),
                thread_id: "t1".into(),
                host: "david-tp".into(),
                client: "david-tp".into(),
                payload: "{}".into(),
                state: "open".into(),
                created_at: old,
                updated_at: old,
                ..rocky_prism::QuestionRow::default()
            })
            .await
            .expect("question");
        client
            .request_question_answer("qa1", "q1", "{}", "david-pixel", old)
            .await
            .expect("answer");
        client
            .handoff_unclaimed(RequestTable::QuestionAnswers, "qa1", "david-tp")
            .await
            .expect("hand off");
        let holds = |table: RequestTable| {
            let client = Arc::clone(&client);
            async move {
                client
                    .held_requests(table, "host:david-tp")
                    .await
                    .expect("held")
                    .into_iter()
                    .map(|h| h.request_id)
                    .collect::<Vec<_>>()
            }
        };
        assert_eq!(holds(RequestTable::AgentRequests).await, ["a1", "a2"]);
        lead_hosts(&client, now).await;
        assert_eq!(holds(RequestTable::AlertActions).await, ["f2"]);
        assert!(holds(RequestTable::QuestionAnswers).await.is_empty());
        assert_eq!(holds(RequestTable::AgentRequests).await, ["a1"]);
        let a2 = client
            .request_outcome(RequestTable::AgentRequests, "a2")
            .await
            .expect("read")
            .expect("a2");
        assert!(a2.done_at.is_none());
        assert_eq!(a2.claimed_by, None, "the leader runs a2 from its record");
        // Upgraded again: what it holds stays.
        client
            .handoff_unclaimed(RequestTable::AlertActions, "f1", "david-tp")
            .await
            .expect("hand off");
        client.note_host_scans("david-tp", &all_capabilities());
        lead_hosts(&client, now + 2).await;
        assert_eq!(holds(RequestTable::AlertActions).await, ["f1", "f2"]);
        close_arc(client).await;
    }

    /// Review of PR #72, item 4: what a host scans is read from its
    /// `/health`, never from the replica. Rolled back to a binary that
    /// doesn't scan its own T3 (its answer says nothing about scans), the
    /// leader scans that T3 again from its next probe, with nothing written.
    #[tokio::test]
    async fn a_host_rolled_back_to_an_older_binary_is_scanned_by_the_leader_again() {
        use crate::leader::LeaderWork;
        use crate::testutil::{FakeHealth, FakeT3, serve};
        let health = FakeHealth::start("david-tp").await;
        health.set_scans(&[rocky_prism::SCAN_T3, rocky_prism::SCAN_APPROVALS]);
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
                    "cluster_machine": "david-tp",
                    "machines": {"david-tp": {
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
        let mut leader = LeaderWork::new(Arc::clone(&client), cfg, "worker".into(), secrets);
        leader.now = Arc::new(move || now);
        let http = reqwest::Client::new();
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now).await;
        leader.tick_scans().await;
        assert!(
            client
                .get_open_question("q-tp")
                .await
                .expect("read")
                .is_none(),
            "the host scans its own T3"
        );
        let hosts = client.hosts().await.expect("hosts");
        // An older binary says nothing of what it scans or runs.
        health.set_scans(&[]);
        health.set_runs(&[]);
        probe_hosts(&client, &http, "", NetbirdRoute::Node, now + 30).await;
        assert!(!client.host_scans("david-tp", rocky_prism::RUNS_FIXES));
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
            scans: vec![rocky_prism::SCAN_T3.into()],
            ..HealthAnswer::new(
                "david-tp",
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
        assert!(client.host_runs_launches(&host, now));
        assert!(!client.other_host_answered_since("david-mb", 0));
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
        use rocky_prism::{ACTION_FIX, AlertActionRequest};
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let client = replica_with_host(dir.path(), "", now).await;
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "david-server",
                "t3_workspace": "/elsewhere/selfhosted-platform",
                "machines": {
                    "david-server": {},
                    "david-mb": {"workspace": "/Users/d/selfhosted-platform"},
                    "david-tp": {"workspace": "/home/d/fleet"},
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
                "david-tp",
                &[rocky_prism::ProjectRow {
                    project_id: "host:david-tp/project-platform".into(),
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
            "david-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                ..HostT3::default()
            },
        );
        let mut scans = HealthAnswer::new("david-tp", &work.t3).capabilities();
        scans.push(rocky_prism::SCAN_T3.into());
        client.note_host_probe("david-tp", true, now);
        client.note_host_scans("david-tp", &scans);
        let at = chrono::DateTime::from_timestamp(now, 0)
            .expect("time")
            .to_rfc3339();
        client
            .record_alert_webhook(
                serde_json::json!({"status": "firing", "alerts": [
                    {"labels": {"alertname": "DiskFull", "machine": "david-mb"}, "startsAt": at},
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
                        requested_by: "david-pixel".into(),
                        instruction: String::new(),
                    },
                    now,
                )
                .await
                .expect("fix");
            assert_eq!(written.claimed_by.as_deref(), Some("host:david-tp"));
            work.run_held().await.expect("run");
            let done = client.alert_action(&id).await.expect("read").expect("fix");
            assert_eq!((done.error.as_str(), done.done_at.is_some()), ("", true));
            let agent = client
                .get_agent(&done.thread_id)
                .await
                .expect("read")
                .expect("agent");
            assert_eq!(agent.host, "david-tp");
            let sent = t3.launches.lock().expect("launches").pop().expect("launch");
            assert_eq!(sent["projectId"], "project-platform");
            let message = sent["message"].as_str().expect("message");
            let (target, says) = if id == "DiskFull" {
                (
                    "david-mb",
                    "You do NOT run on david-mb: you run on david-tp and work on david-mb over SSH",
                )
            } else {
                ("cluster", "You run on david-tp, not on david-server")
            };
            assert_eq!(agent.target, target);
            assert!(message.contains(says), "{message}");
        }
        drop(work);
        close_arc(client).await;
    }

    /// david-tp and david-mb, each a host with a T3 of its own that has the
    /// project; david-mb's T3 says Auto starts a thread on david-tp.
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
            machine: "david-mb".into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            registered_at: now,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}david-mb", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&mb).expect("json"),
                now,
            )
            .await
            .expect("register");
        let cfg = Config::parse(
            &serde_json::json!({
                "cluster_machine": "david-server",
                "t3_workspace": "/srv/selfhosted-platform",
                "machines": {
                    "david-server": {},
                    "david-mb": {"workspace": "/Users/d/selfhosted-platform"},
                    "david-tp": {"workspace": "/home/d/selfhosted-platform"},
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
            "environmentId": "env-tp", "label": "david-tp",
            "projectId": "project-platform", "autoPlaced": true,
        }));
        let mut works = Vec::new();
        for (machine, t3) in ["david-mb", "david-tp"].into_iter().zip(&t3s) {
            client
                .replace_machine_projects(
                    machine,
                    &[rocky_prism::ProjectRow {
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

    /// An `auto` agent starts on the machine T3's Auto picks, by that
    /// machine's own host, marked so that Auto may move it on. Once T3 moved
    /// it, whoever knows it by its first thread reaches it where it is, and
    /// no push says it ended.
    #[tokio::test]
    async fn an_auto_agent_starts_and_goes_on_where_t3s_auto_puts_it() {
        let dir = tempfile::tempdir().expect("tempdir");
        let now = chrono::Utc::now().timestamp();
        let (client, [mut mb, tp], [mb_t3, tp_t3]) = auto_rig(dir.path(), now).await;
        client
            .request_agent(
                "r1",
                "do",
                "auto",
                "Fix the build",
                r#"{"instanceId":"placement","model":"coding"}"#,
                "host:david-mb/project-platform",
                "david-pixel",
                now,
            )
            .await
            .expect("request");
        mb.run_held().await.expect("ask");
        assert_eq!(mb_t3.launch_calls(), 0);
        assert_eq!(
            mb_t3.places.lock().expect("places")[..],
            [serde_json::json!({
                "message": "Fix the build", "projectId": "project-platform",
                "placementProfile": "coding",
            })]
        );
        tp.run_held().await.expect("launch");
        let sent = tp_t3.launches.lock().expect("launches").clone();
        assert_eq!(sent.len(), 1, "{sent:?}");
        assert_eq!(sent[0]["projectId"], "project-platform");
        assert_eq!(sent[0]["placementProfile"], "coding");
        assert_eq!(sent[0]["autoPlaced"], true);
        let done = client
            .request_outcome(RequestTable::AgentRequests, "r1")
            .await
            .expect("read")
            .expect("request");
        assert_eq!((done.error.as_str(), done.done_at.is_some()), ("", true));
        let first = done.thread_id;
        let agent = client.get_agent(&first).await.expect("read").expect("row");
        assert_eq!(agent.host, "david-tp");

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

        // A follow-up written before anyone saw where it went.
        reads(serde_json::json!({
            "status": "interrupted", "latestRunId": "run-1",
            "movedTo": {"environmentId": "env-mb", "label": "david-mb", "threadId": "moved-1"},
        }));
        client
            .request_agent_message("m1", &first, "Also the docs", "david-pixel", now)
            .await
            .expect("message");
        tp.run_held().await.expect("follow");
        assert!(tp_t3.sends.lock().expect("sends").is_empty());
        mb.run_held().await.expect("send");
        let sends = mb_t3.sends.lock().expect("sends").clone();
        assert_eq!(sends.len(), 1, "{sends:?}");
        assert_eq!(sends[0].1["threadId"], "moved-1");

        let agent = client.get_agent(&first).await.expect("read").expect("row");
        assert_eq!(
            (agent.thread_id.as_str(), agent.host.as_str()),
            ("moved-1", "david-mb")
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
            .save_thread_finish(&rocky_prism::ThreadFinishRow {
                thread_id: "moved-1".into(),
                host: "david-mb".into(),
                client: "david-mb".into(),
                run_id: "run-2".into(),
                state: rocky_prism::THREAD_ACTIVE.into(),
                updated_at: now,
                ..rocky_prism::ThreadFinishRow::default()
            })
            .await
            .expect("finish");
        mb_t3.reads.lock().expect("reads").insert(
            "moved-1".into(),
            serde_json::json!({
                "thread": {
                    "status": "completed", "latestRunId": "run-2",
                    "movedTo": {"environmentId": "env-tp", "label": "david-tp", "threadId": "moved-2"},
                },
                "items": [{
                    "itemId": "i1", "position": 1, "runId": "run-2",
                    "type": "assistant_message", "text": "Fixed.",
                }],
            }),
        );
        // The rows so far have the real time, which goes on during the test.
        let now = chrono::Utc::now().timestamp();
        for later in [0, 20, 400] {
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

    /// The writer gives a fix to a live host; that host's T3 says which of
    /// the machines that can take it starts it.
    #[tokio::test]
    async fn a_fix_starts_where_t3s_auto_puts_it() {
        use rocky_prism::{ACTION_FIX, AlertActionRequest};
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
                    requested_by: "david-pixel".into(),
                    instruction: String::new(),
                },
                now,
            )
            .await
            .expect("fix");
        let first = usize::from(written.claimed_by.as_deref() == Some("host:david-tp"));
        let other = ["david-tp", "david-mb"][first];
        *t3s[first].place.lock().expect("place") = Some(serde_json::json!({
            "environmentId": "env", "label": other,
            "projectId": "project-platform", "autoPlaced": true,
            "placementProfile": "default",
        }));
        works[first].run_held().await.expect("ask");
        assert_eq!(t3s[first].launch_calls(), 0);
        works[1 - first].run_held().await.expect("launch");
        let sent = t3s[1 - first].launches.lock().expect("launches").clone();
        assert_eq!(sent.len(), 1, "{sent:?}");
        assert_eq!(sent[0]["autoPlaced"], true);
        assert_eq!(sent[0]["placementProfile"], "default");
        let message = sent[0]["message"].as_str().expect("message");
        assert!(
            message.contains(&format!("You run on {other}, not on david-server")),
            "{message}"
        );
        let done = client.alert_action("f1").await.expect("read").expect("fix");
        assert_eq!((done.error.as_str(), done.done_at.is_some()), ("", true));
        let agent = client
            .get_agent(&done.thread_id)
            .await
            .expect("read")
            .expect("agent");
        assert_eq!(agent.host, other);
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
            "david-tp",
            HostT3 {
                origin: serve(t3.router()).await,
                mcp_token: Some("t3-token".into()),
                mcp_expires_at: Some(start + 86_400),
                ..HostT3::default()
            },
        );
        work.now = Arc::new(move || start);
        work.scan().await;
        let reminders = |pending: Vec<rocky_prism::Notification>| {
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
    /// stop saying it runs `launches` and `fixes`. It says "drained" once
    /// nothing recorded is left. Deleting the file ends the drain.
    #[tokio::test]
    async fn a_draining_host_gives_back_its_recorded_launches_and_launches_nothing() {
        use crate::testutil::{FakeT3, serve};
        use rocky_prism::LaunchRecord;
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().join("replica").display().to_string(), None)
                .await
                .expect("open"),
        );
        let t3 = FakeT3::default();
        let mut work = HostWork::new(
            Arc::clone(&client),
            "david-tp",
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
            machine: "david-tp".into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            registered_at: now,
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
        client.note_host_probe("david-tp", true, now);
        for id in ["a1", "a2"] {
            client
                .request_agent(id, "do", "david-tp", "build it", "", "", "david-pixel", now)
                .await
                .expect("request");
        }
        client
            .advance_launch(
                None,
                &LaunchRecord {
                    table: "agent_requests".into(),
                    request_id: "a1".into(),
                    runner: work.claim(),
                    client: "david-tp".into(),
                    host: "david-tp".into(),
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
                    .held_agent_requests(&claim)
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
        assert_eq!(held().await, ["a2"], "a1's launch is recorded: given back");
        assert_eq!(t3.launch_calls(), 0, "a draining host launches nothing");
        let runs = work.advertised.lock().expect("health").runs.clone();
        assert!(
            !runs.iter().any(|r| r == "launches" || r == "fixes"),
            "{runs:?}"
        );
        let (code, said) = drain(now + 2);
        assert_eq!(code, 0, "{said}");
        assert!(said.starts_with("Drained"), "{said}");

        // Draining ends: it says it runs launches again and runs a2.
        std::fs::remove_file(work.data_dir.join(DRAIN_FILE)).expect("undrain");
        work.run_held().await.expect("run");
        assert!(
            work.advertised
                .lock()
                .expect("health")
                .runs
                .iter()
                .any(|r| r == "launches")
        );
        assert_eq!(t3.launch_calls(), 1);
        assert_eq!(held().await, Vec::<String>::new());
        drop(work);
        close_arc(client).await;
    }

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
        // The writer's probe of its /health answered.
        client.note_host_probe("david-tp", true, now);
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
                .acknowledge_held(
                    RequestTable::AgentRequests,
                    "req-1",
                    &work.claim(),
                    now,
                    now - CLAIM_TIMEOUT_SECS
                )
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

        // It died before recording the launch: only its "started" row is
        // there.
        for row in client.list_settings().await.expect("settings") {
            if row.key.starts_with("prism.launch.agent_requests.req-1#")
                && row.key.contains(".launched.")
            {
                client.delete_setting(&row.key).await.expect("forget");
            }
        }
        let started = client
            .launch_record(RequestTable::AgentRequests, "req-1")
            .await
            .expect("read")
            .expect("record");
        assert_eq!(started.host, "david-tp");
        assert_eq!(started.state, rocky_prism::LaunchState::Started);
        // Restarted, it runs it again at once (its record keeps it with
        // this host, whatever its acknowledgement), on a new session, and
        // adopts the thread the first launch started.
        let sessions = t3.sessions.load(std::sync::atomic::Ordering::SeqCst);
        assert_eq!(work.run_held().await.expect("again"), 1);
        assert!(t3.sessions.load(std::sync::atomic::Ordering::SeqCst) > sessions);
        assert_eq!(t3.launch_calls(), 1);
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
        // A registration that keeps failing fails the check once it has
        // failed for REGISTRATION_STUCK_SECS, and the check recovers by
        // itself once it succeeds again.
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
        // Retention pressure, with a tiny limit.
        work.retention = HostRetention {
            percent: 75,
            bytes: 1024,
            handles: 1,
        };
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "failed");
        assert!(check.summary.contains("compacts"), "{}", check.summary);
        // `secure_retained` unreadable: the SQLite files' size stands in, so
        // the pressure still shows instead of reading as zero bytes.
        assert!(crate::rocky_status::replica_bytes(&work.data_dir) > 1024);
        work.retained_bytes = |_| None;
        let check = work.report_replica().await.expect("check");
        assert_eq!(check.status, "failed");
        assert!(check.summary.contains("compacts"), "{}", check.summary);
    }

    /// During an outage the host answers the owner's answers to its own
    /// T3's questions, once: claimed as the host, finished, and a second
    /// pass finds nothing. Another machine's question stays for others. An
    /// answer the host claimed and never finished (it crashed mid-answer)
    /// it retries once the claim timeout has passed, not before.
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
        let payload3 = serde_json::json!({"requestId": "q-3", "questions": [
            {"id": "note", "header": "Note", "question": "And this?"}
        ]});
        t3.pending
            .lock()
            .expect("pending")
            .insert("l3".into(), vec![("q-3".into(), payload3.clone())]);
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
        let entry = HostEntry {
            machine: work.machine.clone(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            ..Default::default()
        };
        client
            .set_setting(
                &format!("{}{}", rocky_prism::HOST_SETTING_PREFIX, work.machine),
                &serde_json::to_string(&entry).unwrap(),
                now,
            )
            .await
            .expect("host registration");
        // The writer's probe found it live, scanning its own T3.
        client.note_host_probe(&work.machine, true, now);
        client.note_host_scans(&work.machine, &[rocky_prism::SCAN_T3.into()]);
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
        // q-3: the host claimed its answer, then crashed before finishing.
        client
            .upsert_open_question(&rocky_prism::QuestionRow {
                question_id: "q-3".into(),
                thread_id: "l3".into(),
                host: "david-tp".into(),
                client: "david-tp".into(),
                payload: payload3.to_string(),
                state: "open".into(),
                created_at: now,
                updated_at: now,
                ..Default::default()
            })
            .await
            .expect("question");
        client
            .request_question_answer("a-q-3", "q-3", r#"{"note": "no"}"#, "david-pixel", now)
            .await
            .expect("answer");
        let crashed_at = now + 1;
        assert!(
            client
                .acknowledge_held(
                    RequestTable::QuestionAnswers,
                    "a-q-3",
                    &work.claim(),
                    crashed_at,
                    crashed_at
                )
                .await
                .expect("claim")
        );
        // Claimed a minute ago: it may still be answering; left alone.
        assert_eq!(work.answer_questions_now().await.expect("answers"), 1);
        assert_eq!(t3.responds.lock().expect("responds").len(), 1);
        let mut work = work;
        work.now = Arc::new(move || crashed_at + CLAIM_TIMEOUT_SECS + 1);
        assert_eq!(work.answer_questions_now().await.expect("retried"), 1);
        assert_eq!(t3.responds.lock().expect("responds").len(), 2);
        let retried = client
            .request_outcome(RequestTable::QuestionAnswers, "a-q-3")
            .await
            .expect("read")
            .expect("row");
        assert!(retried.done_at.is_some(), "{retried:?}");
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
        assert_eq!(t3.responds.lock().expect("responds").len(), 2);
        // Without a client session it answers no approvals.
        assert_eq!(work.answer_approvals_now().await.expect("approvals"), 0);
    }

    #[tokio::test(flavor = "multi_thread")]
    async fn hosts_scan_and_run_their_own_t3_while_the_worker_leads() {
        use crate::approvals::{
            APPROVAL_NAMESPACE,
            tests::{app_signature, mock_t3},
        };
        use crate::leader::LeaderWork;
        use crate::testutil::{FakeNtfy, FakeT3, serve};
        use rocky_prism::{ACTION_FIX, AgentRow, AlertActionRequest, AlertFilter};
        use serde_json::json;
        use std::sync::atomic::{AtomicI64, Ordering};

        let dir = tempfile::tempdir().unwrap();
        let link = loopback().await;
        let (worker, hosts, _) = admin_mesh(dir.path(), &link, &["david-mb", "david-tp"]).await;
        let worker = Arc::new(worker);
        let a_t3 = FakeT3::default();
        let b_t3 = FakeT3::default();
        let b_client_api = mock_t3::T3::default();
        let worker_t3 = FakeT3::default();
        let old_b_session = FakeT3::default();
        let ntfy = FakeNtfy::default();
        let a_origin = serve(a_t3.router()).await;
        let b_origin = serve(b_t3.router().merge(mock_t3::router(b_client_api.clone()))).await;
        let old_b_origin = serve(old_b_session.router()).await;
        let legacy_origin = serve(worker_t3.router()).await;
        let ntfy_origin = serve(ntfy.router()).await;
        let iso = |at| {
            chrono::DateTime::from_timestamp(at, 0)
                .unwrap()
                .to_rfc3339()
        };
        let start = chrono::Utc::now().timestamp();
        let clock = Arc::new(AtomicI64::new(start));
        let now: Clock = Arc::new(move || clock.load(Ordering::SeqCst));

        let mut a = HostWork::new(
            Arc::clone(&hosts[0].0),
            "david-mb",
            HostT3 {
                origin: a_origin,
                mcp_token: Some("t3-token".into()),
                ..Default::default()
            },
        );
        a.now = Arc::clone(&now);
        // The hosts' own /health: it says what they scan once they do.
        a.health = format!(
            "{}/health",
            serve(health_router(Arc::clone(&a.advertised))).await
        );
        let mut b = HostWork::new(
            Arc::clone(&hosts[1].0),
            "david-tp",
            HostT3 {
                origin: b_origin,
                mcp_token: Some("t3-token".into()),
                client_token: Some("client-token".into()),
                environment_id: "env".into(),
                ..Default::default()
            },
        );
        b.now = Arc::clone(&now);
        b.health = format!(
            "{}/health",
            serve(health_router(Arc::clone(&b.advertised))).await
        );
        a.register().await.unwrap();
        b.register().await.unwrap();
        wait_until("both registrations reach the worker", || async {
            worker.hosts().await.is_ok_and(|hosts| hosts.len() == 2)
        })
        .await;
        probe_hosts(
            &worker,
            &reqwest::Client::new(),
            "",
            NetbirdRoute::Node,
            start,
        )
        .await;

        let key = p256::ecdsa::SigningKey::random(&mut rand_core::OsRng);
        let (public_key, _) = app_signature(&key, APPROVAL_NAMESPACE, b"");
        let cfg = Arc::new(
            Config::parse(
                &json!({
                    "cluster_machine": "david-tp",
                    "ssh_runners": ["david-tp"],
                    "machines": {
                        "david-mb": {},
                        "david-tp": {"t3_url": old_b_origin, "aliases": ["tp"]},
                        "david-legacy": {"t3_url": legacy_origin, "t3_token": "T3_ACCESS_TOKEN"},
                        "no-t3": {"t3": false}
                    },
                    "devices": {"david-pixel": {"key": public_key}},
                    "push": {"url": ntfy_origin, "topic": "prism-test"}
                })
                .to_string(),
            )
            .unwrap(),
        );
        let secrets: Secrets = Arc::new(|name| match name {
            "PRISM_PUSH_TOKEN" => Some("push-token".into()),
            "T3_ACCESS_TOKEN" => Some("t3-token".into()),
            _ => None,
        });
        let mut leader = LeaderWork::new(Arc::clone(&worker), cfg, "worker".into(), secrets);
        leader.now = Arc::clone(&now);
        leader.tick().await.unwrap();
        for host in [&a, &b] {
            // The hosts scan once the config and the leader's mark that
            // hand them their scans have both arrived.
            wait_until("published config and leader mark", || async {
                host.published_config()
                    .await
                    .unwrap()
                    .is_some_and(|c| !c.host_scans_by.is_empty())
                    && host.client.leader_mark().await.unwrap().is_some()
            })
            .await;
        }

        for (t3, id) in [
            (&b_t3, "question-b"),
            (&worker_t3, "question-legacy"),
            (&old_b_session, "question-from-old-session"),
        ] {
            t3.pending.lock().unwrap().insert(
                format!("thread-{id}"),
                vec![(
                    id.into(),
                    json!({
                        "questions": [{"id": "reply", "header": "Reply", "question": "Continue?"}]
                    }),
                )],
            );
        }
        let ended = iso(start - 1);
        let finished = |thread: &str, run: &str| {
            json!({
                "thread": {"status": "completed", "latestRunId": run, "title": thread},
                "recentRuns": [{"runId": run, "completedAt": ended}],
                "items": [{"type": "assistant_message", "runId": run, "text": "Done."}]
            })
        };
        b_t3.listed.lock().unwrap().push(json!({
            "threadId": "plain-thread", "status": "completed", "latestRunId": "plain-run",
            "updatedAt": ended, "title": "Plain thread"
        }));
        b_t3.reads.lock().unwrap().extend([
            ("plain-thread".into(), finished("Plain thread", "plain-run")),
            ("agent-thread".into(), finished("Agent thread", "agent-run")),
        ]);
        b.client
            .save_agent(&AgentRow {
                thread_id: "agent-thread".into(),
                client: "david-legacy".into(),
                environment_id: "old-link".into(),
                host: b.machine.clone(),
                state: "active".into(),
                title: "Agent thread".into(),
                updated_at: start - 60,
                ..Default::default()
            })
            .await
            .unwrap();

        a.scan().await;
        b.scan().await;
        // The leader and the writer (david-mb) learn from the hosts'
        // /health what each scans itself.
        let http = reqwest::Client::new();
        probe_hosts(&worker, &http, "", NetbirdRoute::Node, start).await;
        probe_hosts(&a.client, &http, "david-mb", NetbirdRoute::Node, start).await;
        assert!(worker.host_scans("david-tp", rocky_prism::SCAN_APPROVALS));
        leader.tick_scans().await;
        assert!(
            worker
                .get_open_question("question-legacy")
                .await
                .unwrap()
                .is_some()
        );
        assert!(
            worker
                .get_open_question("question-from-old-session")
                .await
                .unwrap()
                .is_none()
        );
        let writer = &a.client;
        wait_until("approval and question on the writer replica", || async {
            !writer
                .list_open_approvals(Some(&b.machine))
                .await
                .unwrap()
                .is_empty()
                && writer
                    .get_open_question("question-b")
                    .await
                    .unwrap()
                    .is_some()
        })
        .await;
        let approval = writer
            .list_open_approvals(Some(&b.machine))
            .await
            .unwrap()
            .remove(0);
        let mut payload: serde_json::Value = serde_json::from_str(&approval.payload).unwrap();
        payload["decision"] = "accept".into();
        let message = serde_json::to_vec(&payload).unwrap();
        let (_, sig) = app_signature(&key, APPROVAL_NAMESPACE, &message);
        writer
            .request_approval_answer(
                "answer-b",
                &approval.approval_id,
                &data_encoding::BASE64.encode(&message),
                &sig,
                "david-pixel",
                start,
            )
            .await
            .unwrap();
        writer
            .request_question_answer(
                "reply-b",
                "question-b",
                r#"{"reply":"yes"}"#,
                "david-pixel",
                start,
            )
            .await
            .unwrap();

        let mut requests = vec![
            (RequestTable::ApprovalAnswers, "answer-b"),
            (RequestTable::QuestionAnswers, "reply-b"),
        ];
        for (request, machine) in [
            ("fix-cluster", ""),
            ("fix-alias", "tp"),
            ("fix-ssh", "no-t3"),
        ] {
            let mut labels = json!({"alertname": request, "severity": "critical"});
            if !machine.is_empty() {
                labels["machine"] = machine.into();
            }
            writer
                .record_alert_webhook(
                    json!({"status": "firing", "alerts": [{
                        "labels": labels, "startsAt": iso(start)
                    }]})
                    .to_string()
                    .as_bytes(),
                    start,
                )
                .await
                .unwrap();
            let alert = writer
                .list_alerts(AlertFilter::Open)
                .await
                .unwrap()
                .into_iter()
                .find(|a| a.name == request)
                .unwrap();
            writer
                .request_alert_action(
                    AlertActionRequest {
                        request_id: request.into(),
                        alert: alert.key,
                        kind: ACTION_FIX.into(),
                        requested_by: "david-pixel".into(),
                        instruction: "Inspect the test alert.".into(),
                    },
                    start,
                )
                .await
                .unwrap();
            requests.push((RequestTable::AlertActions, request));
        }

        for (table, id) in &requests {
            assert_eq!(
                writer
                    .request_outcome(*table, id)
                    .await
                    .unwrap()
                    .unwrap()
                    .claimed_by
                    .as_deref(),
                Some("host:david-tp")
            );
            for replica in [&*worker, &*b.client] {
                wait_until("host claim reaches the replica", || async {
                    replica
                        .held_requests(*table, "host:david-tp")
                        .await
                        .unwrap()
                        .iter()
                        .any(|r| r.request_id == *id)
                })
                .await;
            }
        }
        leader.tick().await.unwrap();
        assert_eq!(a.run_held().await.unwrap(), 0);
        assert!(b_client_api.decisions.lock().unwrap().is_empty());
        assert!(b_t3.responds.lock().unwrap().is_empty());
        assert_eq!(b.run_held().await.unwrap(), requests.len());
        assert_eq!(b.run_held().await.unwrap(), 0);
        assert_eq!(*b_client_api.decisions.lock().unwrap(), ["accept"]);
        assert_eq!(b_t3.responds.lock().unwrap().len(), 1);
        // Raw launch calls: one per fix, none anywhere else.
        assert_eq!(b_t3.launch_calls(), 3);
        assert_eq!(b_t3.distinct_threads(), 3);
        assert_eq!(old_b_session.launch_calls(), 0);
        assert_eq!(worker_t3.launch_calls(), 0);
        assert_eq!(a_t3.launch_calls(), 0);
        b_client_api.gone.store(true, Ordering::SeqCst);

        for (table, id) in requests {
            wait_until("outcome reaches the writer", || async {
                writer
                    .request_outcome(table, id)
                    .await
                    .unwrap()
                    .is_some_and(|row| row.done_at.is_some() && row.error.is_empty())
            })
            .await;
        }
        wait_until("the leader sees the plain thread", || async {
            worker
                .list_thread_finishes(&[])
                .await
                .unwrap()
                .iter()
                .any(|r| r.thread_id == "plain-thread")
        })
        .await;
        // The first scan recorded the agent's terminal observation.
        b.now = Arc::new(move || start + 30);
        b.scan().await;
        wait_until("host's agent push reaches the leader", || async {
            worker
                .pending_pushes()
                .await
                .unwrap()
                .iter()
                .any(|n| n.kind == "agent.finished")
        })
        .await;
        for _ in 0..2 {
            leader.tick_scans().await;
            leader.tick().await.unwrap();
            b.scan().await;
        }
        {
            let posts = ntfy.posts.lock().unwrap();
            for tag in ["agent-finished", "thread-finished"] {
                assert_eq!(
                    posts
                        .iter()
                        .filter(|(_, post)| post["tags"][1] == tag)
                        .count(),
                    1,
                    "{tag}"
                );
            }
        }
        let projects = worker.list_projects().await.unwrap();
        for machine in ["david-mb", "david-tp", "david-legacy"] {
            assert!(
                projects
                    .iter()
                    .any(|p| p.project_id == format!("host:{machine}/project-platform"))
            );
        }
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

        /// Strict: every write on both sides, nothing left to report, and
        /// the host's check healthy. Any lost write fails, reported or not.
        fn nothing_lost(&self) {
            eprintln!(
                "partition merge: pod 0 {:?} {:?}, host {:?} {:?}",
                self.pod0, self.pod0_trouble, self.host, self.host_trouble
            );
            assert!(
                self.complete(),
                "a write was lost: pod 0 has {:?}, the host {:?} (trouble: {:?} / {:?})",
                self.pod0,
                self.host,
                self.pod0_trouble,
                self.host_trouble
            );
            assert!(self.pod0_trouble.is_empty(), "{:?}", self.pod0_trouble);
            assert!(self.host_trouble.is_empty(), "{:?}", self.host_trouble);
            assert_eq!(self.host_check.status, "ok", "{:?}", self.host_check);
        }
    }

    /// Owner decision 5: a host and pod 0 seal apart during a partition,
    /// then reconnect. Neither compacts: the seals merge and every write is
    /// on both sides, with nothing to report.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_host_and_pod_0_seal_apart_and_merge_every_write() {
        partition_and_merge(false).await.nothing_lost();
    }

    /// The worst case: pod 0 also compacts behind its seal during the
    /// partition. Whatever Rocky does with the rival seals, every write
    /// must end on both sides: a passing SealRebootstrap or LostCompaction
    /// may show meanwhile, but must clear, and nothing may be lost.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_compacting_pod_0_and_a_sealing_host_merge_every_write() {
        partition_and_merge(true).await.nothing_lost();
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
        // clears once it syncs with an admin). After two minutes the strict
        // check below says what is missing.
        let start = std::time::Instant::now();
        loop {
            let merged = every_request(&pod0).await == all && every_request(&host).await == all;
            let reported = !trouble(&pod0).await.is_empty() || !trouble(&host).await.is_empty();
            if (merged && !reported) || start.elapsed() > Duration::from_secs(120) {
                break;
            }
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

    /// The requests among `ids` that `client` has.
    async fn requests_in(client: &PrismClient, ids: &[&str]) -> BTreeSet<String> {
        let mut out = BTreeSet::new();
        for id in ids {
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

    async fn close_arc(client: Arc<PrismClient>) {
        client.close().await.expect("close");
    }

    /// Pod 0 and two hosts, every replica promoted to admin: what the mesh
    /// tests start from. Returns pod 0, the hosts (by `machines`) with their
    /// attachments, and the root key.
    async fn admin_mesh(
        dir: &Path,
        pod0_attachment: &rocky_tcp::Attachment,
        machines: &[&str],
    ) -> (
        PrismClient,
        Vec<(Arc<PrismClient>, rocky_tcp::Attachment)>,
        String,
    ) {
        let pod0 = PrismClient::open_or_create(
            dir.join("pod0").display().to_string(),
            rocky_sdk::Network::Borrowed(pod0_attachment.transport()).into(),
        )
        .await
        .expect("create");
        let root =
            std::fs::read_to_string(dir.join("pod0").join("prism-root.key")).expect("root key");
        let mut hosts = Vec::new();
        for machine in machines {
            let attachment = loopback().await;
            let host = join_host(dir, &pod0, machine, &attachment).await;
            hosts.push((host, attachment));
        }
        let mut contacts = Vec::new();
        for (host, _) in &hosts {
            contacts.push(host.contact().await.expect("contact"));
        }
        pod0.add_peers(contacts.clone()).await.expect("peers");
        for (host, _) in &hosts {
            host.add_peers(contacts.clone()).await.expect("peers");
        }
        wait_until("pod 0 lists every host", || async {
            matches!(pod0.members().await, Ok(rocky_prism::Members::Listed(m))
                if crate::admin::admin_candidates(&m).len() == machines.len())
        })
        .await;
        let rocky_prism::Members::Listed(members) = pod0.members().await.expect("members") else {
            panic!("pod 0 is an admin");
        };
        pod0.make_admins(&crate::admin::admin_candidates(&members), &root)
            .await
            .expect("promote");
        for (host, _) in &hosts {
            wait_until("a host is an admin", || async {
                host.admin_status().await.is_ok_and(|s| s.admin)
            })
            .await;
        }
        // The promotions are member changes, after which Rocky compacts on
        // every admin; wait until every replica reads and reports nothing.
        wait_until("every replica settles after the promotions", || async {
            let mut settled = pod0.ping().await.is_ok() && trouble(&pod0).await.is_empty();
            for (host, _) in &hosts {
                settled &= host.ping().await.is_ok() && trouble(host).await.is_empty();
            }
            settled
        })
        .await;
        (pod0, hosts, root)
    }

    /// Owner decision 5 with two Trusted hosts: during a partition both
    /// write and seal against each other (the lowest seal id wins), then
    /// meet again without the cluster, and later with it. Every write ends
    /// on every replica and none reports trouble.
    #[tokio::test(flavor = "multi_thread")]
    async fn two_hosts_seal_against_each_other_apart_and_merge_every_write() {
        let dir = tempfile::tempdir().expect("tempdir");
        let a = loopback().await;
        let (pod0, mut hosts, _) = admin_mesh(dir.path(), &a, &["david-mb", "david-tp"]).await;
        let now = chrono::Utc::now().timestamp();
        pod0.request_agent("c1", "do", "", "before", "", "", "david-pixel", now)
            .await
            .expect("c1");
        for (host, _) in &hosts {
            wait_until("a host has c1", || async {
                requests_in(host, &["c1"]).await.len() == 1
            })
            .await;
        }

        // The partition: every replica alone.
        let (tp, tp_link) = hosts.pop().expect("tp");
        let (mb, mb_link) = hosts.pop().expect("mb");
        close_arc(mb).await;
        close_arc(tp).await;
        pod0.close().await.expect("close");
        for link in [a, mb_link, tp_link] {
            link.close().await;
        }
        let (mb_dir, tp_dir) = (dir.path().join("david-mb"), dir.path().join("david-tp"));
        for (dir, ids) in [(&mb_dir, ["m1", "m2", "m3"]), (&tp_dir, ["t1", "t2", "t3"])] {
            let host = PrismClient::open_or_create(dir.display().to_string(), None)
                .await
                .expect("offline");
            for id in &ids[..2] {
                host.request_agent(id, "do", "", "apart", "", "", "david-pixel", now + 1)
                    .await
                    .expect("write");
            }
            host.seal_now().await.expect("seal");
            host.request_agent(
                ids[2],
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
            host.close().await.expect("close");
        }

        // The two hosts meet again, the cluster still away.
        let all = ["c1", "m1", "m2", "m3", "t1", "t2", "t3"];
        let (b, c) = (loopback().await, loopback().await);
        let mb = Arc::new(
            open_replica(
                &mb_dir.display().to_string(),
                rocky_sdk::Network::Borrowed(b.transport()),
                env(&[]),
            )
            .await
            .expect("mb back"),
        );
        let tp = Arc::new(
            open_replica(
                &tp_dir.display().to_string(),
                rocky_sdk::Network::Borrowed(c.transport()),
                env(&[]),
            )
            .await
            .expect("tp back"),
        );
        mb.add_peers(vec![tp.contact().await.expect("contact")])
            .await
            .expect("peers");
        tp.add_peers(vec![mb.contact().await.expect("contact")])
            .await
            .expect("peers");
        let settled = |replicas: Vec<Arc<PrismClient>>| async move {
            let start = std::time::Instant::now();
            loop {
                let mut done = true;
                for r in &replicas {
                    done &= requests_in(r, &all).await.len() == all.len()
                        && trouble(r).await.is_empty();
                }
                if done || start.elapsed() > Duration::from_secs(120) {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
            for r in &replicas {
                assert_eq!(
                    requests_in(r, &all).await.len(),
                    all.len(),
                    "a write was lost: {:?}",
                    requests_in(r, &all).await
                );
                assert!(trouble(r).await.is_empty(), "{:?}", trouble(r).await);
            }
        };
        settled(vec![Arc::clone(&mb), Arc::clone(&tp)]).await;
        for (client, dir) in [(&mb, &mb_dir), (&tp, &tp_dir)] {
            let mut work = HostWork::new(Arc::clone(client), "david-x", HostT3::default());
            work.data_dir = dir.clone();
            let check = work.report_replica().await.expect("check");
            assert_eq!(check.status, "ok", "{check:?}");
        }

        // The cluster comes back and catches up.
        let a = loopback().await;
        let pod0 = Arc::new(
            PrismClient::open_or_create(
                dir.path().join("pod0").display().to_string(),
                rocky_sdk::Network::Borrowed(a.transport()).into(),
            )
            .await
            .expect("pod 0 back"),
        );
        pod0.add_peers(vec![
            mb.contact().await.expect("contact"),
            tp.contact().await.expect("contact"),
        ])
        .await
        .expect("peers");
        settled(vec![Arc::clone(&pod0), Arc::clone(&mb), Arc::clone(&tp)]).await;
        for client in [pod0, mb, tp] {
            close_arc(client).await;
        }
        for link in [a, b, c] {
            link.close().await;
        }
    }

    /// The bytes of history a replica keeps (`secure_retained`), what Rocky
    /// counts against its 64 MiB budget.
    fn retained_bytes(data_dir: &Path) -> i64 {
        let db = rusqlite::Connection::open_with_flags(
            data_dir.join("rocky.sqlite"),
            rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
        )
        .expect("open the replica's file");
        db.busy_timeout(Duration::from_secs(10)).expect("timeout");
        db.query_row("SELECT bytes FROM secure_retained", [], |r| r.get(0))
            .expect("retained bytes")
    }

    /// Every row of the replica's own tables (not Rocky's), as text, by
    /// table: what an idle window changed, for a failing budget's message.
    fn table_rows(data_dir: &Path) -> BTreeSet<String> {
        let db = rusqlite::Connection::open_with_flags(
            data_dir.join("rocky.sqlite"),
            rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
        )
        .expect("open the replica's file");
        db.busy_timeout(Duration::from_secs(10)).expect("timeout");
        let tables: Vec<String> = db
            .prepare(
                "SELECT name FROM sqlite_master WHERE type='table' \
                 AND name NOT LIKE 'secure_%' AND name NOT LIKE 'sqlite_%'",
            )
            .expect("tables")
            .query_map([], |r| r.get(0))
            .expect("tables")
            .collect::<Result<_, _>>()
            .expect("tables");
        let mut rows = BTreeSet::new();
        for table in tables {
            let mut stmt = db
                .prepare(&format!("SELECT * FROM \"{table}\""))
                .expect("select");
            let n = stmt.column_count();
            let mut q = stmt.query([]).expect("query");
            while let Some(row) = q.next().expect("row") {
                let cells: Vec<String> = (0..n)
                    .map(|i| match row.get_ref(i).expect("cell") {
                        rusqlite::types::ValueRef::Blob(b) => format!("<{} bytes>", b.len()),
                        v => format!("{v:?}"),
                    })
                    .collect();
                rows.insert(format!("{table}: {}", cells.join(", ")));
            }
        }
        rows
    }

    /// Blocker B1 of the second review: an idle mesh (pod 0 leading and
    /// three hosts, every replica an admin) runs for one simulated hour,
    /// every duty on its own pace: the leader's tick (its mark, the hosts'
    /// duties, pending pushes) and its probes every 30 s, each host's
    /// requests, registration, mesh, check, probes and handover check. The
    /// replicated history may grow by a few KB at most, not by heartbeats.
    #[tokio::test(flavor = "multi_thread")]
    async fn an_idle_mesh_adds_almost_nothing_to_the_replicated_history() {
        use crate::testutil::{FakeHealth, FakeT3, serve};
        use std::sync::atomic::{AtomicI64, Ordering};
        const BUDGET: i64 = 50 * 1024;
        let dir = tempfile::tempdir().expect("tempdir");
        let a = loopback().await;
        let machines = ["david-mb", "david-tp", "david-mm"];
        let (pod0, hosts, _) = admin_mesh(dir.path(), &a, &machines).await;
        let t3 = FakeT3::default();
        let t3_url = serve(t3.router()).await;
        let clock = Arc::new(AtomicI64::new(chrono::Utc::now().timestamp()));
        let now: Clock = {
            let clock = Arc::clone(&clock);
            Arc::new(move || clock.load(Ordering::SeqCst))
        };
        let mut works = Vec::new();
        let mut healths = Vec::new();
        for ((client, _), machine) in hosts.iter().zip(machines) {
            let health = FakeHealth::start(machine).await;
            let mut work = HostWork::new(
                Arc::clone(client),
                machine,
                HostT3 {
                    origin: t3_url.clone(),
                    mcp_token: Some("t3-token".into()),
                    ..HostT3::default()
                },
            );
            work.health = health.url.clone();
            work.data_dir = dir.path().join(machine);
            work.now = Arc::clone(&now);
            work.register().await.expect("register");
            let thread = format!("idle-agent-{machine}");
            t3.reads.lock().unwrap().insert(
                thread.clone(),
                serde_json::json!({
                    "thread": {"status": "idle", "latestRunId": "settled"}
                }),
            );
            client
                .save_agent(&rocky_prism::AgentRow {
                    thread_id: thread,
                    client: machine.into(),
                    host: machine.into(),
                    state: "idle".into(),
                    run_status: "idle".into(),
                    reported_run: "settled".into(),
                    updated_at: now(),
                    ..Default::default()
                })
                .await
                .expect("idle agent");
            works.push(work);
            healths.push(health);
        }
        let pod0 = Arc::new(pod0);
        let all_replicas: Vec<Arc<PrismClient>> = std::iter::once(Arc::clone(&pod0))
            .chain(hosts.iter().map(|(c, _)| Arc::clone(c)))
            .collect();
        pod0.mark_leader("prism-worker-0", now())
            .await
            .expect("mark");
        for r in &all_replicas {
            wait_until("every replica has the mesh", || async {
                r.hosts().await.is_ok_and(|h| h.len() == machines.len())
                    && r.leader_mark().await.ok().flatten().is_some()
            })
            .await;
        }
        let http = reqwest::Client::new();
        let secrets: Secrets = Arc::new(|_: &str| None);
        let pusher = Pusher::new("", "", secrets);
        let mut known: Vec<BTreeSet<String>> = vec![BTreeSet::new(); works.len()];
        let dirs: Vec<PathBuf> = std::iter::once(dir.path().join("pod0"))
            .chain(machines.iter().map(|m| dir.path().join(m)))
            .collect();
        let start = now();
        let (mut before, mut settings_before) = (Vec::new(), Vec::new());
        // A warm-up round (i = 0) of everything, then one hour, a step every
        // 30 s.
        for i in 0..=120 {
            let at = start + i * 30;
            clock.store(at, Ordering::SeqCst);
            // The leader, every tick.
            assert_eq!(
                probe_hosts(&pod0, &http, "", NetbirdRoute::Node, at).await,
                3
            );
            pod0.mark_leader("prism-worker-0", at).await.expect("mark");
            lead_hosts(&pod0, at).await;
            pusher.deliver_pending(&pod0, at).await.expect("pushes");
            // Each host.
            for (work, known) in works.iter().zip(known.iter_mut()) {
                assert_eq!(work.run_held().await.expect("requests"), 0);
                work.register().await.expect("register");
                keep_mesh(&work.client, known).await;
                work.report_replica().await.expect("check");
                probe_hosts(
                    &work.client,
                    &http,
                    &work.machine,
                    NetbirdRoute::Interface,
                    at,
                )
                .await;
                work.scan().await;
            }
            if i == 0 {
                // Let the warm-up's syncs settle, then measure from here.
                tokio::time::sleep(Duration::from_secs(3)).await;
                before = dirs.iter().map(|d| retained_bytes(d)).collect();
                settings_before = pod0.list_settings().await.expect("settings");
            }
        }
        tokio::time::sleep(Duration::from_secs(3)).await;
        let after: Vec<i64> = dirs.iter().map(|d| retained_bytes(d)).collect();
        let grown: Vec<i64> = before.iter().zip(&after).map(|(b, a)| a - b).collect();
        eprintln!(
            "idle mesh, one simulated hour: replicated history grew by {grown:?} bytes \
             (pod 0, {machines:?}); retained before {before:?}, after {after:?}"
        );
        for (replica, grew) in grown.iter().enumerate() {
            assert!(
                *grew < BUDGET,
                "replica {replica} grew by {grew} bytes in an idle hour (budget {BUDGET})"
            );
        }
        assert_eq!(
            pod0.list_settings().await.expect("settings"),
            settings_before,
            "an idle mesh writes no settings"
        );
        // The measure isn't blind: one registration change (a new health
        // URL) shows in pod 0's history.
        works[0].health = "http://100.64.0.9:7412/health".into();
        works[0].register().await.expect("register");
        wait_until("pod 0's history grows by the change", || async {
            retained_bytes(&dirs[0]) > after[0]
        })
        .await;
        eprintln!(
            "one registration change: {} bytes",
            retained_bytes(&dirs[0]) - after[0]
        );
        drop((works, healths));
        for r in all_replicas {
            drop(r);
        }
        drop(hosts);
        a.close().await;
    }

    /// Simulates one hour (120 × 30 s) of realistic traffic on a replica and
    /// asserts the replicated-history bytes/hour for each source:
    /// 1. a running thread listed over two flapping routes (direct + relayed),
    /// 2. a failing agent watcher backing off in memory,
    /// 3. a Mac sending presence updates every 30 s while present.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_realistic_hour_of_traffic_stays_within_the_replicated_write_budget() {
        use crate::agents::AgentWatchState;
        use crate::config::Config;
        use crate::t3::T3Hub;
        use crate::threads::{ListedThread, SourceThreads, track_thread_finishes};
        use rocky_prism::AgentRow;

        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let cfg = Config::default();
        let secrets: Secrets = Arc::new(|_: &str| None);
        let hub = T3Hub::new(Arc::new(cfg), secrets);
        let start = chrono::Utc::now().timestamp();

        // Seed a failing agent (client not reachable -> t3_thread_read fails).
        client
            .save_agent(&AgentRow {
                thread_id: "stale-agent-1".into(),
                kind: "custom".into(),
                client: "david-mb".into(),
                state: "active".into(),
                created_at: start - 60,
                updated_at: start - 60,
                next_check: 0,
                ..AgentRow::default()
            })
            .await
            .expect("seed agent");
        let watch_state = AgentWatchState::default();

        // Warm-up: initial thread_finish, initial presence.
        let direct_src = SourceThreads {
            host: "david-mb".into(),
            client: "david-mb".into(),
            via: String::new(),
            threads: Some(vec![ListedThread {
                thread_id: "thr-flapping".into(),
                title: "Flapping route thread".into(),
                latest_run_id: "run-1".into(),
                ..ListedThread::default()
            }]),
        };
        let relayed_src = SourceThreads {
            host: "david-mb".into(),
            client: "david-tp".into(),
            via: "link-mb".into(),
            threads: direct_src.threads.clone(),
        };
        track_thread_finishes(
            &client,
            &hub,
            &[direct_src.clone(), relayed_src.clone()],
            start,
        )
        .await
        .expect("warmup track");
        client
            .report_presence("david-mb", true, "input", start, start)
            .await
            .expect("warmup presence");

        let mut route_bytes: i64 = 0;
        let mut watcher_bytes: i64 = 0;
        let mut presence_bytes: i64 = 0;

        for i in 1..=120 {
            let at = start + i * 30;

            // 1. Flapping route on thread_finishes every 30 s.
            let listing = if i % 2 == 0 {
                vec![relayed_src.clone(), direct_src.clone()]
            } else {
                vec![relayed_src.clone()]
            };
            let b0 = retained_bytes(dir.path());
            track_thread_finishes(&client, &hub, &listing, at)
                .await
                .expect("track");
            route_bytes += retained_bytes(dir.path()) - b0;

            // 2. Failing agent watcher every 30 s.
            let b0 = retained_bytes(dir.path());
            watch_state
                .scan(&client, &hub, &[], at, |_| true)
                .await
                .expect("watch");
            watcher_bytes += retained_bytes(dir.path()) - b0;

            // 3. Presence updates every 30 s while present.
            let b0 = retained_bytes(dir.path());
            client
                .report_presence("david-mb", true, "input", at - 2, at)
                .await
                .expect("presence");
            presence_bytes += retained_bytes(dir.path()) - b0;
        }

        eprintln!(
            "realistic traffic (1 simulated hour): flapping_route={route_bytes} B/h, failing_watcher={watcher_bytes} B/h, \
             presence={presence_bytes} B/h"
        );
        assert!(
            route_bytes < 10 * 1024,
            "flapping route grew by {route_bytes} B/h (budget 10 KB/h)"
        );
        assert!(
            watcher_bytes < 10 * 1024,
            "failing watcher grew by {watcher_bytes} B/h (budget 10 KB/h)"
        );
        assert!(
            presence_bytes < 30 * 1024,
            "presence grew by {presence_bytes} B/h (budget 30 KB/h)"
        );
    }

    /// Review 3, item 8: the idle mesh with its real tasks, in real time.
    /// Pod 0 runs the complete elected leader runtime and probes the hosts
    /// with [`watch_hosts`]; david-mb and david-tp run `prism host`'s own
    /// tasks ([`run`]: requests, always-on T3 scans, registration, mesh) and
    /// follow in the election. david-ws answers its probes but its
    /// replica never gets the request written for it an hour ago (Rocky
    /// partitioned it, say; here it runs no replica at all), so the request
    /// waits unacknowledged, the leader rightly leaves it (the host is
    /// live), and [`REQUESTS_CHECK`] fires and stays firing. (A host that
    /// gets its request but whose T3 hangs finishes it with T3's error
    /// instead, so that alert ends.) david-mm stopped, and its probes have
    /// failed for two hours, so it is down past the down mark. After the
    /// one-off writes (the leader's mark, the devices' config, the alert
    /// and its push, the down mark), the
    /// replicated history is measured over [`IDLE_WINDOW`] and scaled to an
    /// hour; it must stay under 50 KB an hour on every replica.
    #[tokio::test(flavor = "multi_thread")]
    async fn an_idle_mesh_with_its_real_tasks_adds_almost_nothing_per_hour() {
        use crate::testutil::{FakeHealth, FakeNtfy, FakeT3, serve};
        use axum::{Json, Router, routing::get};
        use serde_json::json;
        use std::sync::atomic::{AtomicUsize, Ordering};
        const IDLE_WINDOW: Duration = Duration::from_secs(360);
        const BUDGET_PER_HOUR: i64 = 50 * 1024;
        let dir = tempfile::tempdir().expect("tempdir");
        let a = loopback().await;
        let machines = ["david-mb", "david-tp", "david-mm"];
        let (pod0, mut hosts, _) = admin_mesh(dir.path(), &a, &machines).await;
        let pod0 = Arc::new(pod0);
        let now: Clock = Arc::new(|| chrono::Utc::now().timestamp());
        let leader_t3 = FakeT3::default();
        let t3_url = serve(leader_t3.router()).await;
        let host_t3 = FakeT3::default();
        let host_t3_url = serve(host_t3.router()).await;
        let mut works = Vec::new();
        let mut healths = Vec::new();
        for ((client, _), machine) in hosts.iter().zip(machines) {
            let health = FakeHealth::start(machine).await;
            let mut work = HostWork::new(
                Arc::clone(client),
                machine,
                HostT3 {
                    origin: host_t3_url.clone(),
                    mcp_token: Some("t3-token".into()),
                    ..HostT3::default()
                },
            );
            work.health = health.url.clone();
            work.data_dir = dir.path().join(machine);
            work.now = Arc::clone(&now);
            work.register().await.expect("register");
            works.push(work);
            healths.push(health);
        }
        wait_until("pod 0 has the mesh", || async {
            pod0.hosts().await.is_ok_and(|h| h.len() == machines.len())
        })
        .await;
        // david-mm stops for good.
        let mm_node = hosts[2].0.node().await.expect("node");
        healths[2].set(false);
        drop(works.pop());
        let (mm, mm_link) = hosts.pop().expect("david-mm");
        close_arc(mm).await;
        mm_link.close().await;

        // david-ws: registered and answering, its replica out of reach.
        let ws_health = FakeHealth::start("david-ws").await;
        let contact = pod0.hosts().await.expect("hosts")[0].contact.clone();
        pod0.register_host(
            &rocky_prism::HostEntry {
                machine: "david-ws".into(),
                contact,
                health: ws_health.url.clone(),
                runs_requests: true,
                ..Default::default()
            },
            now(),
        )
        .await
        .expect("register david-ws");

        // What pod 0's probes found before this test's window: david-mm's
        // have failed for two hours; david-ws answered an hour ago, when a
        // request for it was written (claimed for it).
        let start = now();
        pod0.note_host_probe("david-mm", Probe::Failed, start - 7200);
        pod0.note_host_probe("david-ws", Probe::Answered, start - 3600);
        pod0.request_agent(
            "idle-1",
            "do",
            "david-ws",
            "x",
            "",
            "",
            "david-phone",
            start - 3600,
        )
        .await
        .expect("request");
        let ntfy = FakeNtfy::default();
        let ntfy_url = serve(ntfy.router()).await;
        let reconciles = Arc::new(AtomicUsize::new(0));
        let alertmanager_url = serve(
            Router::new()
                .route(
                    "/api/v2/status",
                    get(|| async { Json(json!({"uptime": "2020-01-01T00:00:00Z"})) }),
                )
                .route(
                    "/api/v2/alerts",
                    get({
                        let reconciles = Arc::clone(&reconciles);
                        move || {
                            let reconciles = Arc::clone(&reconciles);
                            async move {
                                reconciles.fetch_add(1, Ordering::Relaxed);
                                Json(json!([]))
                            }
                        }
                    }),
                ),
        )
        .await;
        let worker_health = FakeHealth::start("prism-worker-0").await;
        let cfg = Arc::new(
            crate::config::Config::parse(
                &serde_json::json!({
                    "push": {"url": ntfy_url, "topic": "prism-test"},
                    "alertmanager_url": alertmanager_url,
                    "cluster_machine": "david-server",
                    "machines": {"david-server": {"t3_url": t3_url}},
                })
                .to_string(),
            )
            .expect("config"),
        );
        let secrets: Secrets = Arc::new(|name: &str| match name {
            "PRISM_PUSH_TOKEN" => Some("push-token".into()),
            "T3_ACCESS_TOKEN" => Some("t3-token".into()),
            _ => None,
        });
        let leader = crate::leader::Leader::start_lease(
            crate::leader::LeaderWork::new(
                Arc::clone(&pod0),
                Arc::clone(&cfg),
                "prism-worker-0".into(),
                Arc::clone(&secrets),
            ),
            None,
        )
        .expect("lease leader");
        worker_health.publish(&leader);
        let followers: Vec<_> = hosts
            .iter()
            .zip(healths.iter())
            .zip(machines)
            .map(|(((client, _), health), name)| {
                let follower = crate::leader::Leader::start(crate::leader::LeaderWork::for_host(
                    Arc::clone(client),
                    Arc::clone(&cfg),
                    name.into(),
                    Arc::clone(&secrets),
                ));
                health.publish(&follower);
                follower
            })
            .collect();
        let mut tasks = vec![tokio::spawn(watch_hosts(
            Arc::clone(&pod0),
            None,
            NetbirdRoute::Node,
            Arc::clone(&now),
        ))];
        let mut stops = Vec::new();
        for work in works {
            let (stop, stopped) = tokio::sync::oneshot::channel::<()>();
            stops.push(stop);
            tasks.push(tokio::spawn(async move {
                run(Arc::new(work), async move {
                    let _ = stopped.await;
                })
                .await
                .expect("run");
            }));
        }

        assert_eq!(
            pod0.held_requests(RequestTable::AgentRequests, &host_claim("david-ws"))
                .await
                .expect("held")
                .len(),
            1
        );
        // The one-off writes: the alert opens and is pushed, and once Rocky
        // has heard nothing from david-mm for two minutes, the leader marks
        // it down.
        let alert = || async {
            pod0.list_alerts(rocky_prism::AlertFilter::Open)
                .await
                .expect("alerts")
                .into_iter()
                .find(|a| a.check == REQUESTS_CHECK && a.host == "david-ws")
        };
        // The down mark waits for two minutes of Rocky hearing nothing from
        // david-mm, so this takes longer than [`wait_until`]'s deadline.
        let deadline = std::time::Instant::now() + Duration::from_secs(200);
        loop {
            let alerted = alert().await.is_some_and(|a| a.id > 0);
            let pushed = !ntfy.posts.lock().expect("posts").is_empty();
            let marked = pod0.host_down_since("david-mm").await.ok().flatten();
            if alerted && pushed && marked == Some(start - 7200) {
                break;
            }
            assert!(
                std::time::Instant::now() < deadline,
                "timed out waiting for the one-off writes: alert {alerted}, pushed {pushed}, \
                 down mark {marked:?} (want {})",
                start - 7200
            );
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        assert!(
            !pod0
                .rocky_view(now())
                .await
                .expect("view")
                .seen_since(&mm_node, now() - HOST_STALE_SECS)
        );
        // A connected T3 on david-mb repeats its identical MCP and client
        // session registrations every 15 seconds: seed them once before
        // measuring so only repeats run during IDLE_WINDOW.
        let t3_host = Arc::clone(&hosts[0].0);
        let t3_mcp_origin = host_t3_url.clone();
        let t3_mcp_session = move |paired_at| rocky_prism::T3SessionRow {
            machine: "david-mb".into(),
            origin: t3_mcp_origin.clone(),
            token: "t3-mcp-token".into(),
            environment_id: "env-mb".into(),
            label: "david-mb".into(),
            access: "full".into(),
            paired_at,
            // Well past the leader's expiry reminder (5 days ahead), which
            // would push and write during the measured window.
            expires_at: start + 30 * 86_400,
        };
        let t3_client_session = rocky_prism::T3ClientSessionRow {
            machine: "david-mb".into(),
            origin: host_t3_url.clone(),
            token: "t3-client-token".into(),
            environment_id: "env-mb".into(),
            expires_at: start + 30 * 86_400,
        };
        t3_host
            .upsert_t3_session(&t3_mcp_session(now()))
            .await
            .expect("seed t3 session");
        t3_host
            .upsert_t3_client_session(&t3_client_session)
            .await
            .expect("seed t3 client session");
        let t3_repeats = Arc::new(AtomicUsize::new(0));
        tasks.push(tokio::spawn({
            let t3_host = Arc::clone(&t3_host);
            let now = Arc::clone(&now);
            let t3_repeats = Arc::clone(&t3_repeats);
            async move {
                let mut tick = tokio::time::interval(Duration::from_secs(15));
                tick.tick().await;
                loop {
                    tick.tick().await;
                    let at = now();
                    t3_host
                        .upsert_t3_session(&t3_mcp_session(at))
                        .await
                        .expect("repeat t3 session");
                    t3_host
                        .upsert_t3_client_session(&t3_client_session)
                        .await
                        .expect("repeat t3 client session");
                    t3_repeats.fetch_add(1, Ordering::Relaxed);
                }
            }
        }));
        // Let the replicas sync, then measure.
        tokio::time::sleep(Duration::from_secs(15)).await;
        let dirs: Vec<PathBuf> = ["pod0", "david-mb", "david-tp"]
            .iter()
            .map(|d| dir.path().join(d))
            .collect();
        let before: Vec<i64> = dirs.iter().map(|d| retained_bytes(d)).collect();
        let rows_before = table_rows(&dirs[0]);
        let settings_before = pod0.list_settings().await.expect("settings");
        let alert_before = alert().await.expect("alert");
        let posts_before = ntfy.posts.lock().expect("posts").len();
        let activity = || {
            (
                leader_t3.thread_lists.load(Ordering::Relaxed),
                host_t3.thread_lists.load(Ordering::Relaxed),
                reconciles.load(Ordering::Relaxed),
                t3_repeats.load(Ordering::Relaxed),
            )
        };
        let activity_before = activity();
        tokio::time::sleep(IDLE_WINDOW).await;
        let activity_after = activity();
        assert!(activity_after.0 > activity_before.0, "leader T3 scans");
        assert!(
            activity_after.1 > activity_before.1,
            "host T3 scans during outage"
        );
        assert!(
            activity_after.2 > activity_before.2,
            "Alertmanager reconciliations"
        );
        assert!(
            activity_after.3 > activity_before.3,
            "connected T3 repeated session registrations"
        );
        let after: Vec<i64> = dirs.iter().map(|d| retained_bytes(d)).collect();
        let grown: Vec<i64> = before.iter().zip(&after).map(|(b, a)| a - b).collect();
        let per_hour: Vec<i64> = grown
            .iter()
            .map(|g| g * 3600 / IDLE_WINDOW.as_secs() as i64)
            .collect();
        eprintln!(
            "idle mesh with its real tasks, {} s: replicated history grew by {grown:?} bytes \
             (pod 0, david-mb, david-tp), {per_hour:?} bytes an hour; retained before \
             {before:?}, after {after:?}",
            IDLE_WINDOW.as_secs()
        );
        let rows_after = table_rows(&dirs[0]);
        let changed: Vec<String> = rows_before
            .symmetric_difference(&rows_after)
            .map(|r| {
                let side = if rows_after.contains(r) { "+" } else { "-" };
                format!("{side} {r}")
            })
            .collect();
        eprintln!("idle mesh: rows changed on pod 0: {changed:#?}");
        for (replica, grew) in per_hour.iter().enumerate() {
            assert!(
                *grew < BUDGET_PER_HOUR,
                "replica {replica} grows by {grew} bytes an hour (budget {BUDGET_PER_HOUR})"
            );
        }
        // The alert stayed firing, unchanged and unrewritten; david-mm stays
        // down; no setting changed; nothing was pushed again.
        let alert_after = alert().await.expect("still firing");
        assert_eq!(
            (alert_after.key, alert_after.updated_at, alert_after.summary),
            (
                alert_before.key,
                alert_before.updated_at,
                alert_before.summary
            )
        );
        assert_eq!(
            pod0.list_settings().await.expect("settings"),
            settings_before
        );
        assert_eq!(ntfy.posts.lock().expect("posts").len(), posts_before);
        assert_eq!(pod0.hosts().await.expect("hosts").len(), machines.len() + 1);
        assert_eq!(
            pod0.held_requests(RequestTable::AgentRequests, &host_claim("david-ws"))
                .await
                .expect("held")
                .len(),
            1,
            "still waiting for david-ws"
        );

        for stop in stops {
            let _ = stop.send(());
        }
        for task in &tasks {
            task.abort();
        }
        for task in tasks {
            let _ = task.await;
        }
        assert!(leader.health.answer("prism-worker-0".into()).leading);
        for follower in followers {
            assert!(!follower.health.answer(String::new()).leading);
            follower.shutdown().await;
        }
        leader.shutdown().await;
        drop((healths, worker_health, ws_health));
        drop(hosts);
        a.close().await;
    }

    async fn listed_members(pod0: &PrismClient) -> Vec<rocky_prism::RockyMember> {
        match pod0.members().await.expect("members") {
            rocky_prism::Members::Listed(m) => m,
            rocky_prism::Members::NotAdmin => panic!("pod 0 is an admin"),
        }
    }

    /// Pod 0 with david-old forgotten by its leader: what the two tests
    /// below start from.
    struct Forgotten {
        pod0: PrismClient,
        root: String,
        pod0_link: rocky_tcp::Attachment,
        mb: Arc<PrismClient>,
        mb_link: rocky_tcp::Attachment,
        /// david-old's Rocky person and node.
        person: String,
        node: String,
        /// The leader's clock when it forgot david-old.
        later: i64,
    }

    /// Pod 0 and two admin hosts, david-old (running requests) and david-mb.
    /// While david-old syncs, its failing probes don't make it down: Rocky
    /// hears it. Then it stops for good; a month and two hours later, with
    /// a month of failed probes and no word in Rocky, and david-mb still
    /// answering, pod 0's leader forgets it.
    async fn forget_a_gone_host(dir: &Path) -> Forgotten {
        let pod0_link = loopback().await;
        let (pod0, mut hosts, root) = admin_mesh(dir, &pod0_link, &["david-old", "david-mb"]).await;
        let (mb, mb_link) = hosts.pop().expect("david-mb");
        let (old, old_link) = hosts.pop().expect("david-old");
        let t3 = HostT3 {
            mcp_token: Some("mcp".into()),
            ..HostT3::default()
        };
        for (client, machine) in [(&old, "david-old"), (&mb, "david-mb")] {
            HostWork::new(Arc::clone(client), machine, t3.clone())
                .register()
                .await
                .expect("register");
        }
        wait_until("pod 0 has both registrations", || async {
            pod0.hosts().await.is_ok_and(|h| h.len() == 2)
        })
        .await;
        let person = old.admin_status().await.expect("status").person;
        let node = old.node().await.expect("node");
        let real = chrono::Utc::now().timestamp();

        // Its /health fails for two hours, but its node syncs with pod 0:
        // not down, so nothing it holds is taken back and nothing is marked.
        pod0.note_host_probe("david-old", true, real - 7300);
        pod0.request_agent(
            "o1",
            "do",
            "david-old",
            "x",
            "",
            "",
            "david-phone",
            real - 7300,
        )
        .await
        .expect("request");
        let held = || async {
            pod0.request_outcome(RequestTable::AgentRequests, "o1")
                .await
                .expect("read")
                .expect("o1")
                .claimed_by
        };
        assert_eq!(held().await.as_deref(), Some("host:david-old"));
        pod0.note_host_probe("david-old", false, real - 7200);
        pod0.note_host_probe("david-old", false, real);
        assert_eq!(pod0.host_state("david-old", real), HostState::Down);
        assert!(
            pod0.rocky_view(real)
                .await
                .expect("view")
                .seen_since(&node, real - HOST_STALE_SECS)
        );
        lead_hosts(&pod0, real).await;
        assert_eq!(
            held().await.as_deref(),
            Some("host:david-old"),
            "taken back"
        );
        assert_eq!(pod0.host_down_since("david-old").await.expect("mark"), None);

        // It stops for good.
        close_arc(old).await;
        old_link.close().await;
        wait_until("pod 0's link to david-old is closed", || async {
            pod0.rocky_view(chrono::Utc::now().timestamp())
                .await
                .is_ok_and(|v| !v.seen_since(&node, i64::MAX))
        })
        .await;
        // Down, as pod 0 marked it an hour in; a month later, still down,
        // nothing heard from it in Rocky, and david-mb answers.
        assert!(
            pod0.mark_host_down("david-old", real + 3600)
                .await
                .expect("mark")
        );
        let later = real + 3600 + HOST_FORGET_SECS + 7200;
        pod0.note_host_probe("david-old", false, later);
        pod0.note_host_probe("david-mb", true, later);
        // A month on, pod 0's view counts only by its open links, which
        // Rocky opens and closes as it syncs: while none is open the view is
        // broken and the leader forgets no one, so tick as the leader does.
        wait_until("pod 0 forgets david-old", || async {
            lead_hosts(&pod0, later).await;
            !pod0
                .hosts()
                .await
                .expect("hosts")
                .iter()
                .any(|h| h.machine == "david-old")
        })
        .await;
        assert_ne!(
            held().await.as_deref(),
            Some("host:david-old"),
            "taken back"
        );
        Forgotten {
            pod0,
            root,
            pod0_link,
            mb,
            mb_link,
            person,
            node,
            later,
        }
    }

    /// Finding I3: the leader forgets a host gone for a month: its
    /// registration goes and its node is marked retired. Rocky lets nobody
    /// unlink an admin's device, so the root holder's `make-admins` demotes
    /// it first and then unlinks it: it frees its admin place and stops
    /// being a peer.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_forgotten_host_is_demoted_and_unlinked_by_make_admins() {
        let dir = tempfile::tempdir().expect("tempdir");
        let f = forget_a_gone_host(dir.path()).await;
        let pod0 = &f.pod0;
        assert_eq!(pod0.host_down_since("david-old").await.expect("mark"), None);
        assert_eq!(
            pod0.retired_hosts().await.expect("retired"),
            [("david-old".to_string(), f.node.clone())]
        );
        // Forgetting again writes nothing more.
        let settings = pod0.list_settings().await.expect("settings");
        pod0.note_host_probe("david-mb", true, f.later + 30);
        lead_hosts(pod0, f.later + 30).await;
        assert_eq!(pod0.list_settings().await.expect("settings"), settings);

        // make-admins: neither promoted again nor left an admin; demoted,
        // then its device unlinked.
        let (promote, demote) = crate::admin::promotions_and_demotions(
            &listed_members(pod0).await,
            std::slice::from_ref(&f.node),
        );
        assert!(promote.is_empty(), "{promote:?}");
        assert_eq!(demote, std::slice::from_ref(&f.person));
        let demoted = pod0.revoke_admins(&demote, &f.root).await.expect("demote");
        assert_eq!(demoted[0].outcome, rocky_prism::PromotionOutcome::Demoted);
        // Ending an admin ends its identity (Rocky: "an admin who should
        // stay a member is invited again"), devices and all: it is no
        // member and no peer any more, and its retired mark is cleared.
        wait_until("the demoted host is gone", || async {
            !listed_members(pod0)
                .await
                .iter()
                .any(|m| m.person == f.person)
        })
        .await;
        assert_eq!(
            crate::admin::finish_retired_hosts(pod0).await,
            ["david-old".to_string()]
        );
        assert!(pod0.retired_hosts().await.expect("retired").is_empty());
        close_arc(f.mb).await;
        f.mb_link.close().await;
        f.pod0.close().await.expect("close");
        f.pod0_link.close().await;
    }

    /// Review 3, item 2: a host forgotten after a month away that comes
    /// back (31 days off, the same data directory) registers again, and
    /// from then on `make-admins` keeps it: its node is no retired host any
    /// more, and once the leader sees it answer, its retired mark is gone.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_forgotten_host_that_comes_back_stays_an_admin() {
        let dir = tempfile::tempdir().expect("tempdir");
        let f = forget_a_gone_host(dir.path()).await;
        let pod0 = &f.pod0;
        assert_eq!(pod0.retired_hosts().await.expect("retired").len(), 1);

        let link = loopback().await;
        let peers = pod0.contact().await.expect("contact");
        let old = Arc::new(
            open_replica(
                &dir.path().join("david-old").display().to_string(),
                rocky_sdk::Network::Borrowed(link.transport()),
                env(&[("PRISM_HOST_PEERS", peers.as_str())]),
            )
            .await
            .expect("reopen"),
        );
        assert_eq!(old.node().await.expect("node"), f.node);
        HostWork::new(Arc::clone(&old), "david-old", HostT3::default())
            .register()
            .await
            .expect("register");
        wait_until("pod 0 has its registration again", || async {
            pod0.hosts()
                .await
                .is_ok_and(|h| h.iter().any(|h| h.machine == "david-old"))
        })
        .await;
        assert!(pod0.retired_hosts().await.expect("retired").is_empty());
        let (_, demote) = crate::admin::promotions_and_demotions(
            &listed_members(pod0).await,
            &pod0
                .retired_hosts()
                .await
                .expect("retired")
                .into_iter()
                .map(|(_, node)| node)
                .collect::<Vec<_>>(),
        );
        assert!(!demote.contains(&f.person), "{demote:?}");
        assert!(crate::admin::finish_retired_hosts(pod0).await.is_empty());
        // The leader sees it answer: its retired mark goes (if its own
        // registration didn't take it already).
        let later = f.later + 60;
        pod0.note_host_probe("david-old", true, later);
        pod0.note_host_probe("david-mb", true, later);
        lead_hosts(pod0, later).await;
        let retired = format!("{}david-old", rocky_prism::HOST_RETIRED_PREFIX);
        assert_eq!(pod0.get_setting(&retired).await.expect("read"), None);
        assert!(
            listed_members(pod0)
                .await
                .iter()
                .any(|m| m.person == f.person),
            "still a member"
        );
        close_arc(old).await;
        link.close().await;
        close_arc(f.mb).await;
        f.mb_link.close().await;
        f.pod0.close().await.expect("close");
        f.pod0_link.close().await;
    }
}
