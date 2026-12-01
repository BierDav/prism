//! The `prism host` mesh: the dev hosts' replicas and the requests
//! addressed to them.
//!
//! Every dev host runs `prism host` (`prism-worker host`): a Rocky replica
//! with a listener on its NetBird address. Each host registers itself in the
//! replicated `settings` table as `prism.host.<machine>` ([`HostEntry`]):
//! its Rocky contact, node and aliases, and a heartbeat (`seenAt`) it
//! refreshes about once a minute ([`HOST_HEARTBEAT_SECS`]). Rocky syncs only
//! with peers it lists, so every host and every worker adds the contacts of
//! every registered host ([`PrismClient::mesh_contacts`]), and the replicas
//! keep syncing with each other while the cluster is unreachable.
//!
//! A request addressed to a live host (one that runs requests and whose
//! heartbeat is at most [`HOST_STALE_SECS`] old) is written already claimed
//! as `host:<machine>` ([`HOST_CLAIM_PREFIX`]), with `claimed_at` equal to
//! `requested_at`: [`PrismClient::request_agent`] for new agents, and
//! follow-ups and stops for an agent whose T3 is a registered host. The
//! host acknowledges a row when it picks it up
//! ([`PrismClient::acknowledge_held`]: `claimed_at` moves past
//! `requested_at`). Then:
//!
//! - The leader's ordinary claims skip `host:%` as they skip `device:%`, but
//!   the leader takes back every claim of a host whose heartbeat went stale
//!   ([`PrismClient::release_host_claims`]) and runs it as before.
//! - A device that can't reach the workers takes over a `host:` claim the
//!   host didn't acknowledge within [`HOST_ACK_GRACE_SECS`], or whose host
//!   is stale ([`PrismClient::take_over_host_claim`]).
//!
//! Whoever runs it launches into the same T3 with the same request-keyed
//! `clientRequestId`, so T3 starts one thread even when two of them ran it.
//! A request whose project is "auto" is not pre-claimed: picking the project
//! takes the workers' text generation, which a host doesn't have.

use crate::alerts::{DEVICE_CLAIM_PREFIX, HOST_CLAIM_PREFIX};
use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{SqlValue, params};
use serde::{Deserialize, Serialize};

/// The project an agent request leaves to the workers to pick
/// (`prism_worker::magic::AUTO_CHOICE`).
pub const AUTO_PROJECT: &str = "auto";

/// The `settings` key prefix of the registered hosts.
pub const HOST_SETTING_PREFIX: &str = "prism.host.";
/// How often a host refreshes its heartbeat (`seenAt`): about once a
/// minute, not on every tick, as each write stays in the history.
pub const HOST_HEARTBEAT_SECS: i64 = 60;
/// A host whose heartbeat is older than this counts as gone: nothing is
/// pre-claimed for it, and the leader takes back what it holds.
pub const HOST_STALE_SECS: i64 = 5 * 60;
/// How long a device waits for a host to acknowledge a request it holds
/// before the device runs it itself.
pub const HOST_ACK_GRACE_SECS: i64 = 60;
/// Requests a host has held this long unfinished raise its
/// `prism-host-requests` check.
pub const HOST_WAIT_ALERT_SECS: i64 = 10 * 60;
/// Names no host may take as an alias: the runners' own targets.
pub const RESERVED_TARGETS: [&str; 2] = ["cluster", AUTO_PROJECT];
/// The `settings` key of the leader's heartbeat ([`LeaderBeat`]): a host
/// hands the T3 scans back only once it sees a beat newer than its outage.
pub const LEADER_SETTING: &str = "prism.leader";

/// The leader's heartbeat, refreshed about once a minute while it leads.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LeaderBeat {
    pub worker: String,
    pub seen_at: i64,
}

/// The request tables a host's claims can hold.
pub const HOST_TABLES: [crate::RequestTable; 4] = [
    crate::RequestTable::AgentRequests,
    crate::RequestTable::AgentMessages,
    crate::RequestTable::ApprovalAnswers,
    crate::RequestTable::QuestionAnswers,
];

/// One registered `prism host`, as `settings` keeps it.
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
    /// When it first registered (unix seconds); kept across heartbeats.
    #[serde(default)]
    pub registered_at: i64,
    /// Its heartbeat: when it last said it is up (unix seconds).
    #[serde(default)]
    pub seen_at: i64,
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

    /// When it last said it is up: its heartbeat, or its registration.
    pub fn last_seen(&self) -> i64 {
        self.seen_at.max(self.registered_at)
    }

    /// Whether its heartbeat is at most [`HOST_STALE_SECS`] old at `now`.
    pub fn fresh(&self, now: i64) -> bool {
        now - self.last_seen() <= HOST_STALE_SECS
    }

    /// Whether requests may be left to it: it runs requests and is fresh.
    pub fn alive(&self, now: i64) -> bool {
        self.runs_requests && self.fresh(now)
    }

    /// The same host apart from its timestamps.
    fn same_registration(&self, other: &HostEntry) -> bool {
        self.machine == other.machine
            && self.aliases == other.aliases
            && self.contact == other.contact
            && self.node == other.node
            && self.runs_requests == other.runs_requests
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
    /// Registers this host and refreshes its heartbeat. Writes only when
    /// the registration changed or the heartbeat is [`HOST_HEARTBEAT_SECS`]
    /// old, and keeps the first `registered_at`. Returns whether it wrote.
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
        let mut wanted = entry.clone();
        wanted.seen_at = now;
        wanted.registered_at = match &current {
            Some(c) if c.registered_at > 0 => c.registered_at,
            _ if entry.registered_at > 0 => entry.registered_at,
            _ => now,
        };
        if let Some(c) = &current
            && c.same_registration(&wanted)
            && now - c.seen_at < HOST_HEARTBEAT_SECS
            && c.seen_at <= now
        {
            return Ok(false);
        }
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

    /// The claim a new request for `target` is written with: `host:<machine>`
    /// when a live registered host answers to it ([`HostEntry::alive`]),
    /// else none.
    pub(crate) async fn claim_for_target(
        &self,
        target: &str,
        now: i64,
    ) -> Result<Option<String>, PrismError> {
        Ok(self
            .host_for_target(target)
            .await?
            .filter(|h| h.alive(now))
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

    /// The leader says it leads: written when the worker changed or the
    /// last beat is [`HOST_HEARTBEAT_SECS`] old. Returns whether it wrote.
    pub async fn beat_leader(&self, worker: &str, now: i64) -> Result<bool, PrismError> {
        if let Some(beat) = self.leader_beat().await?
            && beat.worker == worker
            && (0..HOST_HEARTBEAT_SECS).contains(&(now - beat.seen_at))
        {
            return Ok(false);
        }
        let beat = LeaderBeat {
            worker: worker.to_string(),
            seen_at: now,
        };
        let value = serde_json::to_string(&beat).map_err(storage_err)?;
        self.set_setting(LEADER_SETTING, &value, now).await?;
        Ok(true)
    }

    /// The leader's last heartbeat this replica has.
    pub async fn leader_beat(&self) -> Result<Option<LeaderBeat>, PrismError> {
        Ok(self
            .get_setting(LEADER_SETTING)
            .await?
            .and_then(|v| serde_json::from_str(&v).ok()))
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
    /// [`HOST_ACK_GRACE_SECS`], a device may take it over. True while the
    /// host still holds it, unfinished.
    pub async fn acknowledge_held(
        &self,
        table: crate::RequestTable,
        request_id: &str,
        claim: &str,
        now: i64,
    ) -> Result<bool, PrismError> {
        let Some(held) = self
            .held_requests(table, claim)
            .await?
            .into_iter()
            .find(|h| h.request_id == request_id)
        else {
            return Ok(false);
        };
        if !held.acknowledged() {
            let at = now.max(held.requested_at + 1);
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
    /// `unacknowledged_before`, or when `host_stale` (the holder's heartbeat
    /// is older than [`HOST_STALE_SECS`]). True when `claim` now holds it.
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

    /// The leader takes back every unfinished request `host:<machine>`
    /// holds: they become unclaimed, and the leader's ordinary pass claims
    /// and runs them. For a host whose heartbeat went stale. Returns how
    /// many it released; writes nothing when there are none.
    pub async fn release_host_claims(&self, machine: &str) -> Result<usize, PrismError> {
        let claim = host_claim(machine);
        let mut released = 0;
        for table in HOST_TABLES {
            let held = self.held_requests(table, &claim).await?.len();
            if held == 0 {
                continue;
            }
            let _guard = self.alerts_lock.lock().await;
            self.exec_one(
                &format!(
                    "UPDATE {} SET claimed_by = NULL, claimed_at = NULL \
                     WHERE claimed_by = ? AND done_at IS NULL",
                    table.name()
                ),
                params![claim.clone()],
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

    #[test]
    fn device_and_host_claims_are_held_elsewhere() {
        assert!(held_elsewhere("device:david-pixel"));
        assert!(held_elsewhere(&host_claim("david-mb")));
        assert!(!held_elsewhere("prism-worker-0"));
    }
}
