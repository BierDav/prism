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
//! written to the replica. A host is **live** to this process when it runs
//! requests and answered a probe at most [`HOST_STALE_SECS`] ago, and
//! **down** once this process has probed for that long without an answer
//! ([`HostState`]). Rocky's own per-peer status can't stand in for it on
//! beta.15: `PeerStatus::last_exchange` moves only when a link opens or an
//! inbound sync runs, and an idle link has no keepalive, so a host that
//! lost power can look connected for long.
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
//!   host didn't acknowledge within [`HOST_ACK_GRACE_SECS`], or whose host
//!   doesn't answer its probe ([`PrismClient::take_over_host_claim`]).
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

/// Which worker leads, and since when: written by a replica as it takes the
/// role over from another (rare), never refreshed. A host hands the T3
/// scans back once the cluster answers again and it has synced with the
/// replica this names since the outage ([`PrismClient::leader_synced_since`]).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LeaderMark {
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
    /// Where it answers liveness probes, e.g.
    /// `http://david-mb.netbird.cloud:7412/health`.
    #[serde(default)]
    pub health: String,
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
            && self.runs_requests == other.runs_requests
    }
}

/// A host's liveness as this process knows it from its own probes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum HostState {
    /// It answered a probe at most [`HOST_STALE_SECS`] ago.
    Live,
    /// This process has probed it for at least [`HOST_STALE_SECS`] and it
    /// hasn't answered in that time.
    Down,
    /// Not probed long enough to say (a replica that just started, or a
    /// device that never probed it).
    Unknown,
}

/// What this process's probes found, per machine: in memory only, so
/// liveness costs the replicated history nothing.
#[derive(Clone, Debug, Default)]
pub struct HostLiveness {
    /// The first probe this process made of each machine.
    first: BTreeMap<String, i64>,
    /// The last answered probe of each machine.
    answered: BTreeMap<String, i64>,
    /// Since when each machine hasn't answered (unset while it answers).
    failing: BTreeMap<String, i64>,
}

impl HostLiveness {
    fn note(&mut self, machine: &str, answered: bool, now: i64) {
        self.first.entry(machine.to_string()).or_insert(now);
        if answered {
            self.answered.insert(machine.to_string(), now);
            self.failing.remove(machine);
        } else {
            self.failing.entry(machine.to_string()).or_insert(now);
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
        match self.first.get(machine) {
            Some(first) if now - first >= HOST_STALE_SECS => HostState::Down,
            _ => HostState::Unknown,
        }
    }

    fn failing_since(&self, machine: &str) -> Option<i64> {
        self.failing.get(machine).copied()
    }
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
    /// never as a heartbeat, and keeps the first `registered_at`. Returns
    /// whether it wrote.
    pub async fn register_host(&self, entry: &HostEntry, now: i64) -> Result<bool, PrismError> {
        if !crate::enroll::is_valid_device_name(&entry.machine) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a machine name",
                entry.machine
            )));
        }
        crate::enroll::contact_node(&entry.contact)?;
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

    /// Records one probe of `machine`'s `/health` (in memory only).
    pub fn note_host_probe(&self, machine: &str, answered: bool, now: i64) {
        self.liveness
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .note(machine, answered, now);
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
        if let Some(mark) = self.leader_mark().await?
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
        Ok(self
            .get_setting(LEADER_SETTING)
            .await?
            .and_then(|v| serde_json::from_str(&v).ok()))
    }

    /// Whether this replica has synced with the leader since `since` (unix
    /// seconds), from Rocky's own peer status, without a write: the leader
    /// took the role after `since`, or this replica's link to the leader's
    /// node is open or exchanged since then. When this replica doesn't
    /// peer with the leader's node at all (it syncs through another
    /// replica), the mark alone counts. False without a mark.
    pub async fn leader_synced_since(&self, since: i64) -> Result<bool, PrismError> {
        let Some(mark) = self.leader_mark().await? else {
            return Ok(false);
        };
        if mark.since >= since {
            return Ok(true);
        }
        let status = self.rocky_status().await?;
        let peer = status
            .peers()
            .into_iter()
            .find(|p| p.device.key().to_hex().eq_ignore_ascii_case(&mark.node));
        Ok(match peer {
            None => true,
            Some(p) => {
                p.connected
                    || p.last_exchange
                        .is_some_and(|at| at.unix_micros() / 1_000_000 >= since)
            }
        })
    }

    /// The leader marks `machine` as down since `since`, once it has been
    /// down a while: what lets any later leader forget a host gone for a
    /// week. Written once per outage, never refreshed. Returns whether it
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
    /// `(machine, node)`.
    pub async fn retired_hosts(&self) -> Result<Vec<(String, String)>, PrismError> {
        Ok(self
            .list_settings()
            .await?
            .into_iter()
            .filter_map(|row| {
                row.key
                    .strip_prefix(HOST_RETIRED_PREFIX)
                    .map(|m| (m.to_string(), row.value.trim().to_string()))
            })
            .collect())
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
    /// only when the host hasn't acknowledged it and it was written before
    /// `unacknowledged_before`, or when `host_stale` (the holder doesn't
    /// answer the device's probe). True when `claim` now holds it.
    /// The device then launches into the same T3 with the same request-keyed
    /// `clientRequestId` the host would have, so it runs once.
    pub async fn take_over_host_claim(
        &self,
        table: crate::RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
        unacknowledged_before: i64,
        host_stale: bool,
    ) -> Result<bool, PrismError> {
        {
            let _guard = self.alerts_lock.lock().await;
            self.exec_one(
                &format!(
                    "UPDATE {} SET claimed_by = ?, claimed_at = ? \
                     WHERE request_id = ? AND done_at IS NULL AND claimed_by LIKE 'host:%' \
                     AND (? = 1 OR (claimed_at <= requested_at AND requested_at < ?))",
                    table.name()
                ),
                params![
                    claim,
                    now,
                    request_id,
                    i64::from(host_stale),
                    unacknowledged_before
                ],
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
        l.note("mb", false, 1000);
        assert_eq!(
            l.state("mb", 1000 + HOST_STALE_SECS - 1),
            HostState::Unknown
        );
        assert_eq!(l.state("mb", 1000 + HOST_STALE_SECS), HostState::Down);
        assert_eq!(l.failing_since("mb"), Some(1000));
        l.note("mb", true, 1200);
        assert_eq!(l.state("mb", 1200), HostState::Live);
        assert_eq!(l.failing_since("mb"), None);
        assert_eq!(l.state("mb", 1200 + HOST_STALE_SECS), HostState::Live);
        l.note("mb", false, 1230);
        assert_eq!(l.failing_since("mb"), Some(1230));
        assert_eq!(l.state("mb", 1200 + HOST_STALE_SECS + 1), HostState::Down);
        assert_eq!(l.state("tp", 5000), HostState::Unknown);
    }

    #[test]
    fn device_and_host_claims_are_held_elsewhere() {
        assert!(held_elsewhere("device:david-pixel"));
        assert!(held_elsewhere(&host_claim("david-mb")));
        assert!(!held_elsewhere("prism-worker-0"));
    }
}
