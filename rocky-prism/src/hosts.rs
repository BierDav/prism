//! The `prism host` mesh: the dev hosts' replicas and the requests
//! addressed to them.
//!
//! Every dev host runs `prism host` (`prism-worker host`): a Rocky replica
//! with a listener on its NetBird address, and a small HTTP `/health` beside
//! it (port 7412). Each host registers itself in the replicated `settings`
//! table as `prism.host.<machine>` ([`HostEntry`]): its Rocky contact, node,
//! aliases and health URL. The row is written only when one of those
//! changes, never as a heartbeat: every replicated write stays in Rocky's
//! history on every replica, phones included, until a compaction (see
//! [`PrismClient::register_host`]). Rocky syncs only with peers it lists, so
//! every host and every worker adds the contacts of every registered host
//! ([`PrismClient::mesh_contacts`]), and the replicas keep syncing with each
//! other while the cluster is unreachable.
//!
//! **Liveness is local.** Whoever needs to know whether a host is up probes
//! its `/health` and keeps the answer in memory ([`HostLiveness`],
//! [`PrismClient::note_host_probe`]): the workers and the hosts every
//! [`HOST_PROBE_EVERY_SECS`], a device on demand. Nothing about liveness is
//! written to the replica. A host registers its health URL with its NetBird
//! *address*, so no probe depends on NetBird's DNS; a probe that can't
//! resolve or route to it says nothing ([`Probe::Unknown`]), except a probe
//! that found no route to a NetBird address while the prober's own NetBird
//! works and another host answered it lately: NetBird drops a peer it
//! deleted from every map at once, so that is a failure
//! (`prism_worker::host::judge_no_route`). A host is
//! **live** to this process when it runs requests and answered a probe at
//! most [`HOST_STALE_SECS`] ago, and **down** to its probes once this
//! process has probed for that long, every probe since its last answer a
//! real failure ([`HostState`]). Rocky's own per-peer status can't stand in
//! for a probe on beta.16 (`PeerStatus::last_exchange` moves only when a
//! link opens or an inbound sync runs, and an idle link has no keepalive,
//! so a host that lost power can look connected for long), but it vetoes
//! one: the leader acts on a host only when its probes say down **and**
//! Rocky heard nothing from its node in that time, directly or through the
//! health reports other admins relay ([`RockyView`]).
//!
//! A request addressed to a live host is written already claimed as
//! `host:<machine>` ([`HOST_CLAIM_PREFIX`]), with `claimed_at` equal to
//! `requested_at`: [`PrismClient::request_agent`] for new agents, and
//! follow-ups and stops for an agent whose T3 is a registered host. A
//! writer that never probed the host (unknown) writes it unclaimed, as
//! before the mesh. The host acknowledges a row when it picks it up
//! ([`PrismClient::acknowledge_held`]: `claimed_at` moves past
//! `requested_at`). Then:
//!
//! - The leader's ordinary claims skip `host:%` as they skip `device:%`, but
//!   the leader takes back what a down host holds
//!   ([`PrismClient::release_host_claims`]) and runs it as before, except a
//!   request the host acknowledged less than the claim timeout ago.
//! - A device that can't reach the workers takes over a `host:` claim the
//!   host didn't acknowledge within [`HOST_ACK_GRACE_SECS`], or at once when
//!   the host doesn't answer its probe; one the host acknowledged only when
//!   the host is down to it (its probes reached it and failed, and Rocky
//!   heard nothing from its node lately), never on probes that said nothing
//!   ([`PrismClient::take_over_host_claim`]).
//!
//! Whoever runs it launches with the same request-keyed `clientRequestId`.
//! T3 scopes that key to the MCP session it arrives on (and a call
//! forwarded through a T3 link arrives re-keyed), so it deduplicates only
//! the retries of one runner; the claim rules above are what keep two
//! runners apart. A request whose project is "auto" is not pre-claimed:
//! picking the project takes the workers' text generation, which a host
//! doesn't have.

use crate::alerts::{DEVICE_CLAIM_PREFIX, HOST_CLAIM_PREFIX};
use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{SqlValue, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// The project an agent request leaves to the workers to pick
/// (`prism_worker::magic::AUTO_CHOICE`).
pub const AUTO_PROJECT: &str = "auto";

/// The `settings` key prefix of the registered hosts.
pub const HOST_SETTING_PREFIX: &str = "prism.host.";
/// The `settings` key prefix of the leader's marks for hosts that have been
/// down a while ([`PrismClient::mark_host_down`]).
pub const HOST_DOWN_PREFIX: &str = "prism.down.";
/// The `settings` key prefix of hosts the leader forgot whose Rocky identity
/// still waits to be demoted by the root holder
/// ([`PrismClient::retire_host`]): the value is the node key, hex.
pub const HOST_RETIRED_PREFIX: &str = "prism.retired.";
/// How often the workers and the hosts probe each registered host's
/// `/health`.
pub const HOST_PROBE_EVERY_SECS: i64 = 30;
/// A host that hasn't answered a probe for this long counts as down:
/// nothing is pre-claimed for it, and the leader takes back what it holds.
pub const HOST_STALE_SECS: i64 = 2 * 60;
/// How long a device waits for a host to acknowledge a request it holds
/// before the device runs it itself.
pub const HOST_ACK_GRACE_SECS: i64 = 60;
/// Requests a host has held this long unfinished raise its
/// `prism-host-requests` check.
pub const HOST_WAIT_ALERT_SECS: i64 = 10 * 60;
/// The port each `prism host` serves `/health` on, on its NetBird address
/// (P10 step 3 puts the host API there too).
pub const HOST_HEALTH_PORT: u16 = 7412;
/// Names no host may take as an alias: the runners' own targets.
pub const RESERVED_TARGETS: [&str; 2] = ["cluster", AUTO_PROJECT];
/// The `settings` key of the leader's mark ([`LeaderMark`]): which replica
/// took the leader role, written only when that changes.
pub const LEADER_SETTING: &str = "prism.leader";
/// The replicated switch naming who leads, one JSON record
/// ([`MeshLeader`]): `{"leader": "lease" | "<machine>", "epoch": N,
/// "previous": "..."}`. Missing, it is `"lease"` at epoch 0. Leader, epoch
/// and previous leader live in one setting so a replica never sees one
/// without the others.
pub const MESH_LEADER_SETTING: &str = "mesh.leader";
/// Fenced handoff acknowledgement written by the previous leader once it has
/// stopped all leader work for `epoch`: `{"epoch": N, "by": "..."}`.
pub const MESH_IDLE_SETTING: &str = "mesh.idle";
/// The `mesh.leader` value that delegates leadership to the Kubernetes Lease.
pub const MESH_LEADER_LEASE: &str = "lease";

/// Fenced handoff acknowledgement stored in `mesh.idle`.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshIdleAck {
    pub epoch: u64,
    pub by: String,
}

/// The record stored in `mesh.leader`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshLeader {
    pub leader: String,
    pub epoch: u64,
    /// The one leader that may still be doing leader work until `mesh.idle`
    /// acknowledges `epoch`, and so the only one that may acknowledge it.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub previous: Option<String>,
}

impl Default for MeshLeader {
    fn default() -> Self {
        Self {
            leader: MESH_LEADER_LEASE.into(),
            epoch: 0,
            previous: None,
        }
    }
}

/// Replicated mesh leadership state: `mesh.leader` with `mesh.idle`.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MeshLeaderState {
    pub leader: String,
    pub epoch: u64,
    #[serde(default)]
    pub previous: Option<String>,
    pub idle: Option<MeshIdleAck>,
}

impl MeshLeaderState {
    /// Whether the current epoch's leader may start: epoch 0 (the initial
    /// default), an ack for this epoch, or a handoff back to the very leader
    /// that may still be working (nobody else can be).
    pub fn epoch_acked(&self) -> bool {
        self.epoch == 0
            || self.previous.as_deref() == Some(self.leader.as_str())
            || self
                .idle
                .as_ref()
                .is_some_and(|ack| ack.epoch >= self.epoch)
    }

    /// Whether `me` (`"lease"` for the Lease holder, or a host's machine
    /// name) must acknowledge this epoch once it has stopped all leader work:
    /// it led the previous epoch, leads no longer, and no ack is in yet.
    pub fn should_ack(&self, me: &str) -> bool {
        self.leader != me && self.previous.as_deref() == Some(me) && !self.epoch_acked()
    }
}

/// Which worker leads, and since when: written by a replica as it takes the
/// role over from another (rare), never refreshed. A host hands the T3
/// scans back once the cluster answers again and it has synced with the
/// replica this names since the outage ([`PrismClient::leader_synced_since`]).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LeaderMark {
    #[serde(rename = "holder", alias = "worker")]
    pub worker: String,
    /// The leader's Rocky node key, hex.
    #[serde(default)]
    pub node: String,
    /// When it took the role (unix seconds).
    #[serde(default)]
    pub since: i64,
}

/// The request tables a host's claims can hold.
pub const HOST_TABLES: [crate::RequestTable; 4] = [
    crate::RequestTable::AgentRequests,
    crate::RequestTable::AgentMessages,
    crate::RequestTable::ApprovalAnswers,
    crate::RequestTable::QuestionAnswers,
];

/// One registered `prism host`, as `settings` keeps it. Written only when
/// it changes: no timestamps that move.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostEntry {
    /// The machine, a DNS label (fleet's host name).
    pub machine: String,
    /// The machine's other names, as the workers' config lists them.
    #[serde(default)]
    pub aliases: Vec<String>,
    /// Its Rocky contact on NetBird (`rocky://peer/...`).
    pub contact: String,
    /// Its Rocky node key, hex.
    #[serde(default)]
    pub node: String,
    /// Where it answers liveness probes, on its NetBird address, e.g.
    /// `http://100.64.0.9:7412/health`: an address, so no prober depends on
    /// NetBird's DNS.
    #[serde(default)]
    pub health: String,
    /// Its NetBird name (`<machine>.netbird.cloud`), for people to read
    /// only: nothing resolves it.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub dns_name: String,
    /// When it first registered (unix seconds).
    #[serde(default)]
    pub registered_at: i64,
    /// Whether it has a T3 MCP session to run requests with. A host without
    /// one is a mesh member only: nothing is pre-claimed for it.
    #[serde(default)]
    pub runs_requests: bool,
}

impl HostEntry {
    /// Whether `target` (as a request names it: any case, an optional `@`)
    /// is this host.
    pub fn answers_to(&self, target: &str) -> bool {
        let target = normalize_target(target);
        !target.is_empty() && (target == self.machine || self.aliases.iter().any(|a| a == &target))
    }

    /// The same host apart from its registration time.
    fn same_registration(&self, other: &HostEntry) -> bool {
        self.machine == other.machine
            && self.aliases == other.aliases
            && self.contact == other.contact
            && self.node == other.node
            && self.health == other.health
            && self.dns_name == other.dns_name
            && self.runs_requests == other.runs_requests
    }
}

/// A host's liveness as this process knows it from its own probes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HostState {
    /// It answered a probe at most [`HOST_STALE_SECS`] ago.
    Live,
    /// Its probes have failed for at least [`HOST_STALE_SECS`]: every probe
    /// in that time reached it and failed ([`Probe::Failed`]), none
    /// answered and none said nothing.
    Down,
    /// Not probed long enough to say (a replica that just started, or a
    /// device that never probed it), or a probe since its last answer said
    /// nothing ([`Probe::Unknown`]: its URL didn't resolve or route). The
    /// leader can forget one after a month without an answer or Rocky
    /// activity (`prism_worker::host::lead_hosts`).
    Unknown,
}

/// What one probe of a host's `/health` found.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Probe {
    /// It answered, as that machine.
    Answered,
    /// The prober reached it (or timed out connecting to its address) and
    /// it didn't answer as that machine: evidence it is down.
    Failed,
    /// The probe never got to try: the URL's name didn't resolve, this
    /// machine has no route to it (unless that counts as a failure, see the
    /// module docs), or there is no URL. No evidence either way, and it
    /// never counts toward down.
    Unknown,
}

impl From<bool> for Probe {
    fn from(answered: bool) -> Self {
        if answered {
            Probe::Answered
        } else {
            Probe::Failed
        }
    }
}

/// What this process's probes found, per machine: in memory only, so
/// liveness costs the replicated history nothing.
#[derive(Clone, Debug, Default)]
pub struct HostLiveness {
    /// The last answered probe of each machine.
    answered: BTreeMap<String, i64>,
    /// Since when each machine's probes fail, while every probe since its
    /// last answer failed (unset while it answers, and after a probe that
    /// said nothing).
    failing: BTreeMap<String, i64>,
    /// Since when each machine hasn't answered: the first probe after its
    /// last answer (or the first ever) that didn't, whatever it found.
    silent: BTreeMap<String, i64>,
}

impl HostLiveness {
    fn note(&mut self, machine: &str, probe: Probe, now: i64) {
        match probe {
            Probe::Answered => {
                self.answered.insert(machine.to_string(), now);
                self.failing.remove(machine);
                self.silent.remove(machine);
            }
            Probe::Failed => {
                self.failing.entry(machine.to_string()).or_insert(now);
                self.silent.entry(machine.to_string()).or_insert(now);
            }
            Probe::Unknown => {
                self.failing.remove(machine);
                self.silent.entry(machine.to_string()).or_insert(now);
            }
        }
    }

    fn state(&self, machine: &str, now: i64) -> HostState {
        if self
            .answered
            .get(machine)
            .is_some_and(|at| now - at <= HOST_STALE_SECS)
        {
            return HostState::Live;
        }
        match self.failing.get(machine) {
            Some(since) if now - since >= HOST_STALE_SECS => HostState::Down,
            _ => HostState::Unknown,
        }
    }

    fn failing_since(&self, machine: &str) -> Option<i64> {
        self.failing.get(machine).copied()
    }

    fn silent_since(&self, machine: &str) -> Option<i64> {
        self.silent.get(machine).copied()
    }

    /// Whether a machine other than `machine` answered at or after `since`.
    fn other_answered_since(&self, machine: &str, since: i64) -> bool {
        self.answered
            .iter()
            .any(|(m, at)| m != machine && *at >= since)
    }
}

/// How recently this replica must have exchanged with some peer for its own
/// view of the mesh to count as working ([`RockyView::broken`]).
pub const PEER_VIEW_SECS: i64 = 10 * 60;

/// What this replica's Rocky has heard from other nodes, from one status
/// read (nothing is written): its own peers' last authenticated exchange
/// and open links, and the health reports admins relay to each other (each
/// node's report every minute while it is linked to an admin, with the
/// time that admin received it). The leader's veto on its own probes: a
/// node Rocky heard from lately is alive, whatever its `/health` says.
#[derive(Clone, Debug, Default)]
pub struct RockyView {
    /// Node (hex, lower case) → when this replica last heard from it,
    /// directly or relayed (unix seconds).
    heard: BTreeMap<String, i64>,
    /// Nodes with an open link to this replica.
    linked: std::collections::BTreeSet<String>,
    /// How many peers this replica lists.
    peers: usize,
    /// Whether it exchanged with any of them in the last
    /// [`PEER_VIEW_SECS`].
    peers_recent: bool,
}

impl RockyView {
    /// The view in `status`, as of `now` (unix seconds).
    pub fn from_status(status: &rocky_sdk::DatabaseStatus, now: i64) -> Self {
        let mut view = RockyView::default();
        for peer in status.peers() {
            let node = peer.device.key().to_hex().to_lowercase();
            view.peers += 1;
            let at = peer.last_exchange.map(|t| t.unix_micros() / 1_000_000);
            view.peers_recent |= peer.connected || at.is_some_and(|at| now - at <= PEER_VIEW_SECS);
            if peer.connected {
                view.linked.insert(node.clone());
            }
            if let Some(at) = at {
                view.hear(&node, at);
            }
        }
        for device in mesh_reports(status) {
            let node = device.node.key().to_hex().to_lowercase();
            let at = i64::try_from(device.received_at_epoch_seconds).unwrap_or(0);
            view.peers_recent |= now - at <= PEER_VIEW_SECS;
            view.hear(&node, at);
        }
        view
    }

    /// Records that this replica heard from `node` at `at`: for tests, and
    /// for [`RockyView::from_status`].
    pub fn hear(&mut self, node: &str, at: i64) {
        let heard = self.heard.entry(node.to_lowercase()).or_insert(at);
        *heard = (*heard).max(at);
    }

    /// When this replica last heard from `node`, if ever.
    pub fn heard(&self, node: &str) -> Option<i64> {
        self.heard.get(&node.to_lowercase()).copied()
    }

    /// Whether this replica heard from any peer at or after `since`.
    pub fn any_heard_since(&self, since: i64) -> bool {
        self.heard.values().any(|&at| at >= since)
    }

    /// Whether it heard from `node` at or after `since`: an exchange, not
    /// merely an open link.
    pub fn heard_since(&self, node: &str, since: i64) -> bool {
        self.heard(node).is_some_and(|at| at >= since)
    }

    /// Whether `node` showed any sign of life since `since`: heard from, or
    /// linked to this replica now. What keeps the leader from forgetting it.
    pub fn seen_since(&self, node: &str, since: i64) -> bool {
        self.linked.contains(&node.to_lowercase()) || self.heard_since(node, since)
    }

    /// Whether this replica's own view of the mesh is clearly broken: it
    /// lists peers and exchanged with none of them for [`PEER_VIEW_SECS`].
    /// The leader forgets no host then. (A replica that lists no peer at
    /// all, a lone test replica, has nothing to judge by.)
    pub fn broken(&self) -> bool {
        self.peers > 0 && !self.peers_recent
    }
}

/// Of one health report an admin replica holds: whose it is and when it
/// arrived. Rocky (beta.16 and beta.17) exposes the reports as a method only to tests,
/// so they are read from the status's serialized form, which carries them.
#[derive(serde::Deserialize)]
struct MeshReport {
    node: rocky_sdk::DeviceId,
    received_at_epoch_seconds: u64,
}

/// The health reports in `status` (none on a replica that isn't an
/// admin's); anything unreadable counts as none.
fn mesh_reports(status: &rocky_sdk::DatabaseStatus) -> Vec<MeshReport> {
    serde_json::to_value(status)
        .ok()
        .and_then(|mut v| v.get_mut("mesh").map(serde_json::Value::take))
        .and_then(|mesh| serde_json::from_value::<Option<Vec<MeshReport>>>(mesh).ok())
        .flatten()
        .unwrap_or_default()
}

/// Why an alias can't be a host's: it is a reserved target, not a DNS
/// label, or not one of the aliases `known` (the workers' config lists for
/// that machine). `None` when it is fine.
pub fn alias_refusal(alias: &str, known: &[String]) -> Option<String> {
    let alias = normalize_target(alias);
    if RESERVED_TARGETS.contains(&alias.as_str()) {
        return Some(format!("{alias:?} is reserved for the workers"));
    }
    if !crate::enroll::is_valid_device_name(&alias) {
        return Some(format!("{alias:?} is not a DNS label"));
    }
    if !known.iter().any(|k| normalize_target(k) == alias) {
        return Some(format!(
            "{alias:?} is not an alias the workers' config lists for this machine"
        ));
    }
    None
}

/// A request's target as the runners read it: trimmed, without `@`,
/// lower case.
pub fn normalize_target(target: &str) -> String {
    target.trim().trim_start_matches('@').to_lowercase()
}

/// The claim a host's requests carry.
pub fn host_claim(machine: &str) -> String {
    format!("{HOST_CLAIM_PREFIX}{machine}")
}

/// Whether a claim is one no worker reclaims once stale: a device's own, or
/// a host's.
pub fn held_elsewhere(claimed_by: &str) -> bool {
    claimed_by.starts_with(DEVICE_CLAIM_PREFIX) || claimed_by.starts_with(HOST_CLAIM_PREFIX)
}

/// A request one host holds.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeldRequest {
    pub request_id: String,
    pub requested_at: i64,
    pub claimed_at: i64,
}

impl HeldRequest {
    /// Whether the host acknowledged it ([`PrismClient::acknowledge_held`]).
    pub fn acknowledged(&self) -> bool {
        self.claimed_at > self.requested_at
    }
}

/// Requests a host holds, unfinished ([`PrismClient::host_waits`]).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HostWait {
    pub machine: String,
    pub requests: usize,
    /// When the oldest of them was written.
    pub oldest: i64,
}

impl PrismClient {
    /// Registers this host. Writes only when the registration changed
    /// (contact, node, aliases, health URL, or whether it runs requests),
    /// never as a heartbeat, and keeps the first `registered_at`. A host the
    /// leader forgot that registers again with the same node takes back its
    /// retired mark ([`PrismClient::retire_host`]), so `make-admins` doesn't
    /// demote it: one delete, only while the mark is there. Returns whether
    /// it wrote the registration.
    pub async fn register_host(&self, entry: &HostEntry, now: i64) -> Result<bool, PrismError> {
        if !crate::enroll::is_valid_device_name(&entry.machine) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a machine name",
                entry.machine
            )));
        }
        crate::enroll::contact_node(&entry.contact)?;
        self.unretire(&entry.machine, &entry.node).await?;
        let key = format!("{HOST_SETTING_PREFIX}{}", entry.machine);
        let current = self
            .get_setting(&key)
            .await?
            .and_then(|v| serde_json::from_str::<HostEntry>(&v).ok());
        if let Some(c) = &current
            && c.same_registration(entry)
            && c.registered_at > 0
        {
            return Ok(false);
        }
        let mut wanted = entry.clone();
        wanted.registered_at = match &current {
            Some(c) if c.registered_at > 0 => c.registered_at,
            _ if entry.registered_at > 0 => entry.registered_at,
            _ => now,
        };
        let value = serde_json::to_string(&wanted).map_err(storage_err)?;
        self.set_setting(&key, &value, now).await?;
        Ok(true)
    }

    /// Every registered host, by machine.
    pub async fn hosts(&self) -> Result<Vec<HostEntry>, PrismError> {
        let mut out: Vec<HostEntry> = self
            .list_settings()
            .await?
            .into_iter()
            .filter(|row| row.key.starts_with(HOST_SETTING_PREFIX))
            .filter_map(|row| serde_json::from_str::<HostEntry>(&row.value).ok())
            .filter(|h| crate::enroll::is_valid_device_name(&h.machine))
            .collect();
        out.sort_by(|a, b| a.machine.cmp(&b.machine));
        out.dedup_by(|a, b| a.machine == b.machine);
        Ok(out)
    }

    /// The registered host `target` names, if any.
    pub async fn host_for_target(&self, target: &str) -> Result<Option<HostEntry>, PrismError> {
        Ok(self
            .hosts()
            .await?
            .into_iter()
            .find(|h| h.answers_to(target)))
    }

    /// The contacts of every registered host but this replica's own, for
    /// [`PrismClient::add_peers`]: the mesh's members.
    pub async fn mesh_contacts(&self) -> Result<Vec<String>, PrismError> {
        let own = self.node().await?;
        Ok(self
            .hosts()
            .await?
            .into_iter()
            .filter(|h| !h.node.eq_ignore_ascii_case(&own))
            .map(|h| h.contact)
            .collect())
    }

    /// Records one probe of `machine`'s `/health` (in memory only): a
    /// [`Probe`], or whether it answered.
    pub fn note_host_probe(&self, machine: &str, probe: impl Into<Probe>, now: i64) {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .note(machine, probe.into(), now);
    }

    /// What this replica's Rocky has heard from the other nodes as of
    /// `now` ([`RockyView`]). Reads Rocky's status; writes nothing.
    pub async fn rocky_view(&self, now: i64) -> Result<RockyView, PrismError> {
        Ok(RockyView::from_status(&self.rocky_status().await?, now))
    }

    /// `machine`'s liveness as this process's probes found it.
    pub fn host_state(&self, machine: &str, now: i64) -> HostState {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .state(machine, now)
    }

    /// Since when `machine` hasn't answered this process's probes, if it
    /// doesn't now.
    pub fn host_failing_since(&self, machine: &str) -> Option<i64> {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .failing_since(machine)
    }

    /// Since when `machine` hasn't answered this process's probes, whatever
    /// they found (failed or said nothing), if it doesn't now.
    pub fn host_silent_since(&self, machine: &str) -> Option<i64> {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .silent_since(machine)
    }

    /// Whether this process's probes found a host other than `machine`
    /// answering at or after `since`: proof its own way into NetBird works.
    pub fn other_host_answered_since(&self, machine: &str, since: i64) -> bool {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .other_answered_since(machine, since)
    }

    /// Whether requests may be left to `host`: it runs requests and is live.
    pub fn host_live(&self, host: &HostEntry, now: i64) -> bool {
        host.runs_requests && self.host_state(&host.machine, now) == HostState::Live
    }

    /// The claim a new request for `target` is written with: `host:<machine>`
    /// when a live registered host answers to it ([`PrismClient::host_live`]),
    /// else none.
    pub(crate) async fn claim_for_target(
        &self,
        target: &str,
        now: i64,
    ) -> Result<Option<String>, PrismError> {
        Ok(self
            .host_for_target(target)
            .await?
            .filter(|h| self.host_live(h, now))
            .map(|h| host_claim(&h.machine)))
    }

    /// The claim a follow-up or stop for `agent_id` is written with: the
    /// agent's T3 machine (`client`) when it is a live registered host.
    pub(crate) async fn claim_for_agent(
        &self,
        agent_id: &str,
        now: i64,
    ) -> Result<Option<String>, PrismError> {
        let Some(agent) = self.get_agent(agent_id).await? else {
            return Ok(None);
        };
        let machine = if agent.client.is_empty() {
            agent.target
        } else {
            agent.client
        };
        self.claim_for_target(&machine, now).await
    }

    /// The leader marks that `worker` (this replica) leads: written only when
    /// the mark names another worker or node, so once per change of
    /// leader, never as a heartbeat. Returns whether it wrote.
    pub async fn mark_leader(&self, worker: &str, now: i64) -> Result<bool, PrismError> {
        let node = self.node().await?;
        if let Some(mark) = self.read_leader_mark(LEADER_SETTING).await?
            && mark.worker == worker
            && mark.node.eq_ignore_ascii_case(&node)
        {
            return Ok(false);
        }
        let mark = LeaderMark {
            worker: worker.to_string(),
            node,
            since: now,
        };
        let value = serde_json::to_string(&mark).map_err(storage_err)?;
        self.set_setting(LEADER_SETTING, &value, now).await?;
        Ok(true)
    }

    /// The leader's mark as this replica has it.
    pub async fn leader_mark(&self) -> Result<Option<LeaderMark>, PrismError> {
        self.read_leader_mark(LEADER_SETTING).await
    }

    /// Reads the replicated mesh leadership switch (`mesh.leader` and
    /// `mesh.idle`). Any storage or parse error fails closed.
    pub async fn mesh_leader_state(&self) -> Result<MeshLeaderState, PrismError> {
        let record = match self.get_setting(MESH_LEADER_SETTING).await? {
            Some(raw) if !raw.trim().is_empty() => serde_json::from_str::<MeshLeader>(&raw)
                .map_err(|err| storage_err(format!("invalid {MESH_LEADER_SETTING}: {err}")))?,
            _ => MeshLeader::default(),
        };
        let idle = match self.get_setting(MESH_IDLE_SETTING).await? {
            Some(raw) if !raw.trim().is_empty() => Some(
                serde_json::from_str::<MeshIdleAck>(&raw)
                    .map_err(|err| storage_err(format!("invalid {MESH_IDLE_SETTING}: {err}")))?,
            ),
            _ => None,
        };
        Ok(MeshLeaderState {
            leader: record.leader,
            epoch: record.epoch,
            previous: record.previous,
            idle,
        })
    }

    /// Switches the named mesh leader (`"lease"` or a host machine name),
    /// bumping the epoch and recording who led before, the one that must
    /// acknowledge the handoff. While the current epoch is not acknowledged
    /// its leader never started, so its own previous leader carries over.
    /// Naming the current leader changes nothing. When `force` is true, also
    /// writes `mesh.idle` for the (new) epoch so the new leader starts
    /// without waiting for a dead previous leader.
    pub async fn set_mesh_leader(
        &self,
        leader: &str,
        force: bool,
        now: i64,
    ) -> Result<MeshLeaderState, PrismError> {
        let mut state = self.mesh_leader_state().await?;
        if state.leader != leader {
            let previous = if state.epoch_acked() {
                state.leader.clone()
            } else {
                state
                    .previous
                    .clone()
                    .unwrap_or_else(|| state.leader.clone())
            };
            let record = MeshLeader {
                leader: leader.to_string(),
                epoch: state.epoch.saturating_add(1),
                previous: Some(previous),
            };
            let raw = serde_json::to_string(&record).map_err(storage_err)?;
            self.set_setting(MESH_LEADER_SETTING, &raw, now).await?;
            state.leader = record.leader;
            state.epoch = record.epoch;
            state.previous = record.previous;
        }
        if force && !state.epoch_acked() {
            let ack = MeshIdleAck {
                epoch: state.epoch,
                by: "force".into(),
            };
            let raw = serde_json::to_string(&ack).map_err(storage_err)?;
            self.set_setting(MESH_IDLE_SETTING, &raw, now).await?;
            state.idle = Some(ack);
        }
        Ok(state)
    }

    /// Writes `mesh.idle = {epoch, by}` once the previous leader has stopped
    /// all leader work for `epoch`. Idempotent: no-ops if an ack for `>= epoch`
    /// is already stored.
    pub async fn ack_mesh_idle(&self, epoch: u64, by: &str, now: i64) -> Result<bool, PrismError> {
        if epoch == 0 {
            return Ok(false);
        }
        let current = self.mesh_leader_state().await?;
        if current.idle.as_ref().is_some_and(|ack| ack.epoch >= epoch) {
            return Ok(false);
        }
        let ack = MeshIdleAck {
            epoch,
            by: by.to_string(),
        };
        let raw = serde_json::to_string(&ack).map_err(storage_err)?;
        self.set_setting(MESH_IDLE_SETTING, &raw, now).await?;
        Ok(true)
    }

    /// Whether `machine` has a current, non-retired registration matching this
    /// replica's local Rocky node identity.
    pub async fn is_registered_local_host(&self, machine: &str) -> Result<bool, PrismError> {
        let own_node = self.node().await?;
        if self
            .get_setting(&format!("{HOST_RETIRED_PREFIX}{machine}"))
            .await?
            .is_some()
        {
            return Ok(false);
        }
        let hosts = self.hosts().await?;
        Ok(hosts
            .iter()
            .any(|h| h.machine == machine && h.node.eq_ignore_ascii_case(&own_node)))
    }

    async fn read_leader_mark(&self, key: &str) -> Result<Option<LeaderMark>, PrismError> {
        Ok(self
            .get_setting(key)
            .await?
            .and_then(|v| serde_json::from_str(&v).ok()))
    }

    /// Whether this replica has proof it received data from the leader's
    /// node at or after `since` (unix seconds), without a write: the leader's
    /// mark was written at or after `since` (it reached this replica), or
    /// Rocky heard from the leader's node since then, directly (an
    /// authenticated exchange) or through the health reports other admins
    /// relay ([`RockyView::heard_since`]). An open link alone is no proof,
    /// and neither is a leader this replica doesn't peer with: without
    /// proof it waits for a newer mark or a relayed report. False without a
    /// mark.
    pub async fn leader_synced_since(&self, since: i64) -> Result<bool, PrismError> {
        let Some(mark) = self.leader_mark().await? else {
            return Ok(false);
        };
        if mark.since >= since {
            return Ok(true);
        }
        let now = chrono::Utc::now().timestamp();
        Ok(self.rocky_view(now).await?.heard_since(&mark.node, since))
    }

    /// The leader records when `machine` stopped answering so any later
    /// leader can forget a host gone for a month. Written once per outage, never refreshed. Returns whether it
    /// wrote.
    pub async fn mark_host_down(&self, machine: &str, since: i64) -> Result<bool, PrismError> {
        if self.host_down_since(machine).await?.is_some() {
            return Ok(false);
        }
        self.set_setting(
            &format!("{HOST_DOWN_PREFIX}{machine}"),
            &since.to_string(),
            since,
        )
        .await?;
        Ok(true)
    }

    /// Since when the leader marked `machine` down, if it did.
    pub async fn host_down_since(&self, machine: &str) -> Result<Option<i64>, PrismError> {
        Ok(self
            .get_setting(&format!("{HOST_DOWN_PREFIX}{machine}"))
            .await?
            .and_then(|v| v.trim().parse().ok()))
    }

    /// The leader forgets `machine`: its registration and down mark go, so
    /// nothing is addressed to it and nobody adds it as a peer any more, and
    /// its node is kept as retired until the root holder's `make-admins`
    /// demotes it, which ends its identity and devices
    /// ([`PrismClient::retired_hosts`]). Rocky lets nobody unlink an admin's
    /// device, and only the root key demotes. A few writes, once per
    /// retired host.
    pub async fn retire_host(&self, machine: &str, node: &str, now: i64) -> Result<(), PrismError> {
        if !node.is_empty() {
            self.set_setting(&format!("{HOST_RETIRED_PREFIX}{machine}"), node, now)
                .await?;
        }
        self.delete_setting(&format!("{HOST_SETTING_PREFIX}{machine}"))
            .await?;
        self.clear_host_down(machine).await?;
        Ok(())
    }

    /// The retired hosts whose devices wait to be demoted and unlinked:
    /// `(machine, node)`. A node that is registered again (the host came
    /// back) is none of them, whether or not its mark is cleared yet, so
    /// `make-admins` never demotes a registered host.
    pub async fn retired_hosts(&self) -> Result<Vec<(String, String)>, PrismError> {
        let registered: Vec<String> = self.hosts().await?.into_iter().map(|h| h.node).collect();
        Ok(self
            .list_settings()
            .await?
            .into_iter()
            .filter_map(|row| {
                row.key
                    .strip_prefix(HOST_RETIRED_PREFIX)
                    .map(|m| (m.to_string(), row.value.trim().to_string()))
            })
            .filter(|(_, node)| !registered.iter().any(|r| r.eq_ignore_ascii_case(node)))
            .collect())
    }

    /// Takes back `machine`'s retired mark when it names `node`: the host
    /// came back (it registers again, or answers the leader). Writes only
    /// while such a mark is there. Returns whether it cleared one.
    pub async fn unretire(&self, machine: &str, node: &str) -> Result<bool, PrismError> {
        let key = format!("{HOST_RETIRED_PREFIX}{machine}");
        match self.get_setting(&key).await? {
            Some(retired) if !node.is_empty() && retired.trim().eq_ignore_ascii_case(node) => {
                self.delete_setting(&key).await
            }
            _ => Ok(false),
        }
    }

    /// Done with a retired host: its device is unlinked.
    pub async fn clear_retired(&self, machine: &str) -> Result<bool, PrismError> {
        self.delete_setting(&format!("{HOST_RETIRED_PREFIX}{machine}"))
            .await
    }

    /// Clears `machine`'s down mark (it answers again, or it is forgotten).
    /// Writes nothing when there is none.
    pub async fn clear_host_down(&self, machine: &str) -> Result<bool, PrismError> {
        if self.host_down_since(machine).await?.is_none() {
            return Ok(false);
        }
        self.delete_setting(&format!("{HOST_DOWN_PREFIX}{machine}"))
            .await?;
        Ok(true)
    }

    /// The unfinished requests of `table` that `claim` holds, oldest first.
    pub async fn held_requests(
        &self,
        table: crate::RequestTable,
        claim: &str,
    ) -> Result<Vec<HeldRequest>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT request_id, requested_at, claimed_at FROM {} \
                     WHERE claimed_by = ? AND done_at IS NULL ORDER BY requested_at ASC",
                    table.name()
                ),
                params![claim],
            )
            .await
            .map_err(storage_err)?;
        let mut out: Vec<HeldRequest> = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let request_id = r.get::<String>("request_id").unwrap_or_default();
            if request_id.is_empty() || out.iter().any(|h| h.request_id == request_id) {
                continue;
            }
            let int = |col: &str| r.get::<Option<i64>>(col).ok().flatten().unwrap_or(0);
            out.push(HeldRequest {
                request_id,
                requested_at: int("requested_at"),
                claimed_at: int("claimed_at"),
            });
        }
        Ok(out)
    }

    /// The host acknowledges a request it holds as it picks it up: its
    /// `claimed_at` moves past `requested_at` (to `now`, or one second past
    /// `requested_at` on a host whose clock is behind). Unacknowledged after
    /// [`HOST_ACK_GRACE_SECS`], a device may take it over. A request it
    /// acknowledged before `retry_before` (the claim timeout ago: it crashed
    /// or failed mid-run) is acknowledged afresh, so the host runs it again
    /// and the leader keeps its hands off for another claim timeout.
    ///
    /// True when the host should run it now: it still holds it, unfinished,
    /// and it was unacknowledged or acknowledged before `retry_before`.
    /// False for one it acknowledged since (running, or tried recently).
    pub async fn acknowledge_held(
        &self,
        table: crate::RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
        retry_before: i64,
    ) -> Result<bool, PrismError> {
        let Some(held) = self
            .held_requests(table, claim)
            .await?
            .into_iter()
            .find(|h| h.request_id == request_id)
        else {
            return Ok(false);
        };
        if held.acknowledged() && held.claimed_at >= retry_before {
            return Ok(false);
        }
        let at = now.max(held.requested_at + 1);
        {
            let _guard = self.alerts_lock.lock().await;
            self.exec_one(
                &format!(
                    "UPDATE {} SET claimed_at = ? \
                     WHERE request_id = ? AND claimed_by = ? AND done_at IS NULL",
                    table.name()
                ),
                params![at, request_id, claim],
            )
            .await?;
        }
        Ok(true)
    }

    /// A device that can't reach the workers takes over a `host:` claim:
    /// when the host hasn't acknowledged it and it was written before
    /// `unacknowledged_before` (the grace has passed, or the host doesn't
    /// answer the device's probe), or, acknowledged or not, when
    /// the current holder matches `down_holder`: the device's probes failed
    /// and Rocky saw no activity from the node lately. A host that acknowledged a
    /// request may be launching it right now (a launch can wait on T3 for
    /// minutes), so a probe that said nothing never lets a device take an
    /// acknowledged one. True when `claim` now holds it. The device then
    /// launches into the same T3 with the same request-keyed
    /// `clientRequestId` the host would have.
    pub async fn take_over_host_claim(
        &self,
        table: crate::RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
        unacknowledged_before: i64,
        down_holder: Option<&str>,
    ) -> Result<bool, PrismError> {
        {
            let _guard = self.alerts_lock.lock().await;
            self.exec_one(
                &format!(
                    "UPDATE {} SET claimed_by = ?, claimed_at = ? \
                     WHERE request_id = ? AND done_at IS NULL AND claimed_by LIKE 'host:%' \
                     AND (claimed_by = ? OR (claimed_at <= requested_at AND requested_at < ?))",
                    table.name()
                ),
                params![claim, now, request_id, down_holder, unacknowledged_before],
            )
            .await?;
        }
        Ok(self
            .held_requests(table, claim)
            .await?
            .iter()
            .any(|h| h.request_id == request_id))
    }

    /// The leader takes back the unfinished requests `host:<machine>`
    /// holds: they become unclaimed, and the leader's ordinary pass claims
    /// and runs them. For a host that is down, runs no requests, or isn't
    /// registered. A request the host acknowledged at or after
    /// `acknowledged_since` (less than the claim timeout ago) stays with
    /// it: it may be launching it right now. Returns how many it released;
    /// writes nothing when there are none.
    pub async fn release_host_claims(
        &self,
        machine: &str,
        acknowledged_since: i64,
    ) -> Result<usize, PrismError> {
        let claim = host_claim(machine);
        let mut released = 0;
        for table in HOST_TABLES {
            let held = self
                .held_requests(table, &claim)
                .await?
                .iter()
                .filter(|h| !(h.acknowledged() && h.claimed_at >= acknowledged_since))
                .count();
            if held == 0 {
                continue;
            }
            let _guard = self.alerts_lock.lock().await;
            self.exec_one(
                &format!(
                    "UPDATE {} SET claimed_by = NULL, claimed_at = NULL \
                     WHERE claimed_by = ? AND done_at IS NULL \
                     AND NOT (claimed_at > requested_at AND claimed_at >= ?)",
                    table.name()
                ),
                params![claim.clone(), acknowledged_since],
            )
            .await?;
            released += held;
        }
        Ok(released)
    }

    /// Per machine, the unfinished requests a `host:` claim holds.
    pub async fn host_waits(&self) -> Result<Vec<HostWait>, PrismError> {
        let mut by_machine: std::collections::BTreeMap<String, HostWait> = Default::default();
        for table in HOST_TABLES {
            let mut rows = self
                .db
                .query(
                    &format!(
                        "SELECT claimed_by, requested_at FROM {} \
                         WHERE claimed_by LIKE 'host:%' AND done_at IS NULL",
                        table.name()
                    ),
                    params![],
                )
                .await
                .map_err(storage_err)?;
            while let Some(r) = rows.next().await.map_err(storage_err)? {
                let by = r.get::<String>("claimed_by").unwrap_or_default();
                let Some(machine) = by.strip_prefix(HOST_CLAIM_PREFIX) else {
                    continue;
                };
                let at = r
                    .get::<Option<i64>>("requested_at")
                    .ok()
                    .flatten()
                    .unwrap_or(0);
                let wait = by_machine
                    .entry(machine.to_string())
                    .or_insert_with(|| HostWait {
                        machine: machine.to_string(),
                        requests: 0,
                        oldest: at,
                    });
                wait.requests += 1;
                wait.oldest = wait.oldest.min(at);
            }
        }
        Ok(by_machine.into_values().collect())
    }
}

/// `claimed_by` and `claimed_at` for a new request row.
pub(crate) fn claim_columns(claim: Option<String>, now: i64) -> (SqlValue, SqlValue) {
    match claim {
        Some(claim) => (SqlValue::Text(claim), SqlValue::Integer(now)),
        None => (SqlValue::Null, SqlValue::Null),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_host_answers_to_its_name_and_aliases() {
        let h = HostEntry {
            machine: "david-mb".into(),
            aliases: vec!["mb".into()],
            ..HostEntry::default()
        };
        for t in ["david-mb", "@david-mb", " David-MB ", "mb", "@MB"] {
            assert!(h.answers_to(t), "{t}");
        }
        for t in ["", "auto", "cluster", "david-mm", "@"] {
            assert!(!h.answers_to(t), "{t}");
        }
    }

    /// Live after an answer, until it is [`HOST_STALE_SECS`] old; down only
    /// once this process has probed that long without one; unknown before.
    #[test]
    fn liveness_comes_from_this_process_probes_alone() {
        let mut l = HostLiveness::default();
        assert_eq!(l.state("mb", 1000), HostState::Unknown);
        l.note("mb", Probe::Failed, 1000);
        assert_eq!(
            l.state("mb", 1000 + HOST_STALE_SECS - 1),
            HostState::Unknown
        );
        assert_eq!(l.state("mb", 1000 + HOST_STALE_SECS), HostState::Down);
        assert_eq!(l.failing_since("mb"), Some(1000));
        l.note("mb", Probe::Answered, 1200);
        assert_eq!(l.state("mb", 1200), HostState::Live);
        assert_eq!(l.failing_since("mb"), None);
        assert_eq!(l.state("mb", 1200 + HOST_STALE_SECS), HostState::Live);
        // Down counts from the first failure after the last answer: the
        // streak has to last HOST_STALE_SECS on its own.
        l.note("mb", Probe::Failed, 1230);
        assert_eq!(l.failing_since("mb"), Some(1230));
        assert_eq!(
            l.state("mb", 1200 + HOST_STALE_SECS + 1),
            HostState::Unknown
        );
        assert_eq!(l.state("mb", 1230 + HOST_STALE_SECS), HostState::Down);
        assert_eq!(l.state("tp", 5000), HostState::Unknown);
    }

    /// A probe that never got to try (its name didn't resolve, no route)
    /// is no evidence: it breaks a failing streak, and a host whose probes
    /// only ever say nothing is never down.
    #[test]
    fn a_probe_that_says_nothing_never_counts_toward_down() {
        let mut l = HostLiveness::default();
        for t in (0..10_000).step_by(30) {
            l.note("mb", Probe::Unknown, t);
            assert_eq!(l.state("mb", t), HostState::Unknown);
        }
        l.note("mb", Probe::Failed, 10_000);
        l.note("mb", Probe::Failed, 10_100);
        l.note("mb", Probe::Unknown, 10_110);
        assert_eq!(l.failing_since("mb"), None);
        l.note("mb", Probe::Failed, 10_200);
        assert_eq!(
            l.state("mb", 10_200 + HOST_STALE_SECS - 1),
            HostState::Unknown
        );
        assert_eq!(l.state("mb", 10_200 + HOST_STALE_SECS), HostState::Down);
        assert_eq!(Probe::from(true), Probe::Answered);
        assert_eq!(Probe::from(false), Probe::Failed);
    }

    /// What lets the leader forget a host whose probes never say anything,
    /// and what tells a prober its own way into NetBird works.
    #[test]
    fn liveness_keeps_since_when_a_host_is_silent_and_who_else_answered() {
        let mut l = HostLiveness::default();
        assert_eq!(l.silent_since("mb"), None);
        l.note("mb", Probe::Unknown, 100);
        l.note("mb", Probe::Failed, 130);
        l.note("mb", Probe::Unknown, 160);
        assert_eq!(l.silent_since("mb"), Some(100), "whatever the probes found");
        assert_eq!(l.failing_since("mb"), None);
        assert!(!l.other_answered_since("mb", 0), "nobody answered");
        l.note("tp", Probe::Answered, 150);
        assert!(l.other_answered_since("mb", 150));
        assert!(!l.other_answered_since("mb", 151));
        assert!(!l.other_answered_since("tp", 0), "only others count");
        l.note("mb", Probe::Answered, 200);
        assert_eq!(l.silent_since("mb"), None);
        l.note("mb", Probe::Failed, 230);
        assert_eq!(l.silent_since("mb"), Some(230));
    }

    #[test]
    fn rocky_view_tells_heard_from_linked_and_a_broken_view() {
        let mut view = RockyView::default();
        assert!(!view.broken(), "no peers: nothing to judge by");
        view.hear("ABCD", 100);
        view.hear("abcd", 50);
        assert_eq!(view.heard("abcd"), Some(100));
        assert!(view.heard_since("AbCd", 100));
        assert!(!view.heard_since("abcd", 101));
        assert!(!view.seen_since("abcd", 101));
        view.linked.insert("abcd".into());
        assert!(view.seen_since("abcd", 101));
        assert!(
            !view.heard_since("abcd", 101),
            "a link alone is no exchange"
        );
        view.peers = 2;
        assert!(view.broken());
        view.peers_recent = true;
        assert!(!view.broken());
    }

    #[test]
    fn device_and_host_claims_are_held_elsewhere() {
        assert!(held_elsewhere("device:david-pixel"));
        assert!(held_elsewhere(&host_claim("david-mb")));
        assert!(!held_elsewhere("prism-worker-0"));
    }
}
