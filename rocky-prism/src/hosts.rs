//! The `prism host` mesh: the dev hosts' replicas and the requests
//! addressed to them.
//!
//! Every dev host runs `prism host` (`prism-worker host`): a Rocky replica
//! with a listener on its NetBird address. Each host registers itself in the
//! replicated `settings` table as `prism.host.<machine>` ([`HostEntry`]):
//! its Rocky contact, node and aliases. Rocky syncs only with peers it lists,
//! so every host and every worker adds the contacts of every registered host
//! ([`PrismClient::mesh_contacts`]), and the replicas keep syncing with each
//! other while the cluster is unreachable.
//!
//! A request addressed to a registered host is written already claimed as
//! `host:<machine>` ([`HOST_CLAIM_PREFIX`]), with `claimed_at` set:
//! [`PrismClient::request_agent`] for new agents, and follow-ups and stops
//! for an agent whose T3 is a registered host. Neither the leader nor a
//! device ever reclaims such a row (they skip `host:%` as they skip
//! `device:%`), so only that host runs it, exactly once, whether or not the
//! cluster is reachable. A request for a host that is down waits for it.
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
    /// When it registered this entry (unix seconds).
    #[serde(default)]
    pub registered_at: i64,
}

impl HostEntry {
    /// Whether `target` (as a request names it: any case, an optional `@`)
    /// is this host.
    pub fn answers_to(&self, target: &str) -> bool {
        let target = normalize_target(target);
        !target.is_empty() && (target == self.machine || self.aliases.iter().any(|a| a == &target))
    }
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

/// A request one host holds: which table, and its ID.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HeldRequest {
    pub request_id: String,
    pub claimed_at: i64,
}

impl PrismClient {
    /// Registers (or refreshes) this host: written only when it changed, so a
    /// host that restarts with the same contact writes nothing.
    pub async fn register_host(&self, entry: &HostEntry, now: i64) -> Result<(), PrismError> {
        if !crate::enroll::is_valid_device_name(&entry.machine) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a machine name",
                entry.machine
            )));
        }
        crate::enroll::contact_node(&entry.contact)?;
        let key = format!("{HOST_SETTING_PREFIX}{}", entry.machine);
        if let Some(current) = self.get_setting(&key).await?
            && let Ok(mut current) = serde_json::from_str::<HostEntry>(&current)
        {
            current.registered_at = entry.registered_at;
            if &current == entry {
                return Ok(());
            }
        }
        let value = serde_json::to_string(entry).map_err(storage_err)?;
        self.set_setting(&key, &value, now).await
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
    /// when a registered host answers to it, else none.
    pub(crate) async fn claim_for_target(
        &self,
        target: &str,
    ) -> Result<Option<String>, PrismError> {
        Ok(self
            .host_for_target(target)
            .await?
            .map(|h| host_claim(&h.machine)))
    }

    /// The claim a follow-up or stop for `agent_id` is written with: the
    /// agent's T3 machine (`client`) when it is a registered host.
    pub(crate) async fn claim_for_agent(
        &self,
        agent_id: &str,
    ) -> Result<Option<String>, PrismError> {
        let Some(agent) = self.get_agent(agent_id).await? else {
            return Ok(None);
        };
        let machine = if agent.client.is_empty() {
            agent.target
        } else {
            agent.client
        };
        self.claim_for_target(&machine).await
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
                    "SELECT request_id, claimed_at FROM {} \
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
            out.push(HeldRequest {
                request_id,
                claimed_at: r
                    .get::<Option<i64>>("claimed_at")
                    .ok()
                    .flatten()
                    .unwrap_or(0),
            });
        }
        Ok(out)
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
