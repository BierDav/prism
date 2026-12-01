//! The apps' Rocky peers, kept in step with the hosts' registrations (P10
//! step 10, "The apps sync with the hosts").
//!
//! A phone or a Mac dials the peers it lists. [`HostPeerSync`] adds every
//! registered host (`prism.host.<machine>` in `settings`) and the configured
//! contacts (`rocky_peers` / `rocky.peers`), and removes only peers it added
//! itself, once they are no longer wanted:
//!
//! - a host it added from a registration, once the registration is gone
//!   (retired or forgotten) and the contact isn't configured either;
//! - a configured contact it added, once it is removed from the
//!   configuration and isn't a registered host.
//!
//! Either goes only while a peer that stays is usable (connected, or
//! exchanged within [`PEER_USABLE_SECS`]); until then the removal waits, so
//! the device never drops its last way into the mesh.
//!
//! Every other peer stays: the one the device joined through (its
//! invitation's issuer), peers added by hand, and peers Rocky learned on its
//! own. Rocky's `remove_peer` also keeps a removed peer from being learned
//! again, even after a restart, so a wrong removal would strand the device.
//!
//! Which peers Prism added lives in [`HOST_PEERS_FILE`] next to the replica,
//! never in Rocky's replicated history: peer changes are local, and so is
//! this record. A reconciliation that changes nothing writes nothing.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

/// The file in the replica's directory that records which peers Prism added.
pub const HOST_PEERS_FILE: &str = "prism-host-peers.json";

/// How recently a peer must have proved itself in an exchange to count as a
/// usable replacement for a peer about to be removed.
pub const PEER_USABLE_SECS: i64 = 15 * 60;

/// How long [`HostPeerSync::run`] waits before it tries again a removal it
/// deferred because no other peer was usable yet.
const DEFERRED_RETRY: Duration = Duration::from_secs(60);
/// The first and the longest wait before a failed reconciliation runs again.
const RETRY_MIN: Duration = Duration::from_secs(1);
const RETRY_MAX: Duration = Duration::from_secs(60);

/// What one [`HostPeerSync::reconcile`] did.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct PeerSyncReport {
    /// Peers added (new registered hosts, changed contacts, new configured
    /// contacts).
    pub added: usize,
    /// Peers removed (retired or forgotten hosts, contacts removed from the
    /// configuration).
    pub removed: usize,
    /// Removals put off because no other peer was usable yet.
    pub deferred: usize,
    /// Contacts that could not be added (an unreadable registration): they
    /// are skipped, not retried until the next change.
    pub skipped: Vec<String>,
}

impl PeerSyncReport {
    /// Whether the reconciliation changed the peer list.
    pub fn changed(&self) -> bool {
        self.added > 0 || self.removed > 0
    }
}

/// The peers Prism added, by node (lowercase hex): their contacts.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
struct Record {
    /// Added from the configured contacts.
    #[serde(default)]
    configured: BTreeMap<String, String>,
    /// Added from the hosts' registrations.
    #[serde(default)]
    hosts: BTreeMap<String, String>,
}

/// Keeps an app's Rocky peers in step with the configured contacts and the
/// registered hosts (see the module's documentation).
pub struct HostPeerSync {
    path: PathBuf,
    configured: Vec<String>,
    record: Record,
}

impl HostPeerSync {
    /// The sync for the replica in `directory`, with the contacts the
    /// device's configuration names. It reads which peers it added before
    /// from [`HOST_PEERS_FILE`]; an unreadable record counts as empty, so
    /// nothing is removed until it is added again.
    pub fn new(directory: impl AsRef<Path>, configured: Vec<String>) -> Self {
        let path = directory.as_ref().join(HOST_PEERS_FILE);
        let record = std::fs::read(&path)
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok())
            .unwrap_or_default();
        Self {
            path,
            configured: configured
                .into_iter()
                .map(|c| c.trim().to_owned())
                .filter(|c| !c.is_empty())
                .collect(),
            record,
        }
    }

    /// The nodes (lowercase hex) Prism added from the hosts' registrations.
    pub fn added_hosts(&self) -> Vec<String> {
        self.record.hosts.keys().cloned().collect()
    }

    /// The nodes (lowercase hex) Prism added from the configured contacts.
    pub fn added_configured(&self) -> Vec<String> {
        self.record.configured.keys().cloned().collect()
    }

    /// Brings the peer list in step once. Reads Rocky and writes nothing to
    /// its history; touches [`HOST_PEERS_FILE`] only when the record changes.
    pub async fn reconcile(
        &mut self,
        client: &PrismClient,
        now_unix: i64,
    ) -> Result<PeerSyncReport, PrismError> {
        let me = client.db.me().await.map_err(storage_err)?;
        let own = node_key(&serde_json::to_value(me.device.key()).map_err(storage_err)?);
        let mut report = PeerSyncReport::default();

        let mut configured = BTreeMap::new();
        for contact in &self.configured {
            match crate::enroll::contact_node(contact) {
                Ok(node) => {
                    let node = node_key(&node);
                    if node != own {
                        configured.insert(node, contact.clone());
                    }
                }
                Err(err) => report.skipped.push(format!("configured contact: {err}")),
            }
        }
        let mut hosts = BTreeMap::new();
        for host in client.hosts().await? {
            match crate::enroll::contact_node(&host.contact) {
                Ok(node) => {
                    let node = node_key(&node);
                    if node != own {
                        hosts.insert(node, host.contact);
                    }
                }
                Err(err) => report
                    .skipped
                    .push(format!("host {}'s contact: {err}", host.machine)),
            }
        }

        let mut record = self.record.clone();
        add(client, &configured, &mut record.configured, &mut report).await?;
        add(client, &hosts, &mut record.hosts, &mut report).await?;

        // What this pass may remove: hosts whose registration is gone and
        // contacts taken out of the configuration, unless still wanted.
        let wanted = |node: &String| configured.contains_key(node) || hosts.contains_key(node);
        let leaving: std::collections::BTreeSet<String> = record
            .hosts
            .keys()
            .chain(record.configured.keys())
            .filter(|node| !wanted(node))
            .cloned()
            .collect();
        let peers = client.rocky_status().await?.peers();
        // A peer that stays (wanted, the one the device joined through, one
        // added by hand) and that is usable now.
        let usable_replacement = peers.iter().any(|peer| {
            let node = node_key(&serde_json::to_value(peer.device.key()).unwrap_or_default());
            !leaving.contains(&node)
                && (peer.connected
                    || peer.last_exchange.is_some_and(|at| {
                        at.unix_micros() / 1_000_000 >= now_unix - PEER_USABLE_SECS
                    }))
        });
        let listed = |node: &str| {
            peers.iter().find(|peer| {
                node_key(&serde_json::to_value(peer.device.key()).unwrap_or_default()) == node
            })
        };

        // Retired or forgotten hosts: their registration is gone.
        let gone: Vec<String> = record
            .hosts
            .keys()
            .filter(|node| !hosts.contains_key(*node))
            .cloned()
            .collect();
        for node in gone {
            if configured.contains_key(&node) {
                record.hosts.remove(&node);
                continue;
            }
            match listed(&node) {
                None => {
                    record.hosts.remove(&node);
                }
                // It may be the peer this device joined through: keep it
                // until another is usable.
                Some(_) if !usable_replacement => report.deferred += 1,
                Some(peer) => {
                    client.remove_peer(peer.device).await?;
                    report.removed += 1;
                    record.hosts.remove(&node);
                }
            }
        }

        // Contacts removed from the configuration.
        let dropped: Vec<String> = record
            .configured
            .keys()
            .filter(|node| !configured.contains_key(*node))
            .cloned()
            .collect();
        for node in dropped {
            if hosts.contains_key(&node) {
                record.configured.remove(&node);
                continue;
            }
            match listed(&node) {
                None => {
                    record.configured.remove(&node);
                }
                Some(_) if !usable_replacement => report.deferred += 1,
                Some(peer) => {
                    client.remove_peer(peer.device).await?;
                    report.removed += 1;
                    record.configured.remove(&node);
                }
            }
        }

        if record != self.record {
            save(&self.path, &record)?;
            self.record = record;
        }
        Ok(report)
    }

    /// Keeps the peers in step until the replica closes: subscribes to
    /// `settings` first and only then reconciles, so a registration or a
    /// retirement committed in between is never missed. A failed
    /// reconciliation runs again after a backoff (1 s, doubling to a
    /// minute), and a deferred removal after a minute; otherwise it waits
    /// for the next change and, while idle, reads and writes nothing.
    pub async fn run(mut self, client: &PrismClient) {
        let mut backoff = RETRY_MIN;
        let mut events = loop {
            match client.observe(Some(vec!["settings".to_owned()])).await {
                Ok(events) => break events,
                Err(err) if closed(&err) => return,
                Err(err) => {
                    eprintln!("prism: watching the hosts' registrations failed: {err}");
                    tokio::time::sleep(backoff).await;
                    backoff = (backoff * 2).min(RETRY_MAX);
                }
            }
        };
        backoff = RETRY_MIN;
        loop {
            let retry = match self.reconcile(client, unix_now()).await {
                Ok(report) => {
                    for skipped in &report.skipped {
                        eprintln!("prism: skipped a peer: {skipped}");
                    }
                    if report.changed() || report.deferred > 0 {
                        eprintln!(
                            "prism: host peers: {} added, {} removed, {} removal(s) waiting for another usable peer",
                            report.added, report.removed, report.deferred
                        );
                    }
                    backoff = RETRY_MIN;
                    (report.deferred > 0).then_some(DEFERRED_RETRY)
                }
                Err(err) if closed(&err) => return,
                Err(err) => {
                    eprintln!(
                        "prism: syncing the host peers failed (again in {}s): {err}",
                        backoff.as_secs()
                    );
                    let wait = backoff;
                    backoff = (backoff * 2).min(RETRY_MAX);
                    Some(wait)
                }
            };
            let next = match retry {
                Some(wait) => match tokio::time::timeout(wait, events.next()).await {
                    Ok(next) => next,
                    Err(_) => continue,
                },
                None => events.next().await,
            };
            if next.is_err() {
                return;
            }
        }
    }
}

/// Adds every `wanted` contact the record doesn't hold yet (a new node or a
/// changed contact) and records it.
async fn add(
    client: &PrismClient,
    wanted: &BTreeMap<String, String>,
    record: &mut BTreeMap<String, String>,
    report: &mut PeerSyncReport,
) -> Result<(), PrismError> {
    for (node, contact) in wanted {
        if record.get(node) == Some(contact) {
            continue;
        }
        match client.add_peers(vec![contact.clone()]).await {
            Ok(n) => {
                report.added += n as usize;
                record.insert(node.clone(), contact.clone());
            }
            Err(PrismError::InvalidInput(err)) => report.skipped.push(err),
            Err(err) => return Err(err),
        }
    }
    Ok(())
}

/// A node in Rocky's JSON form, as a record key: its lowercase hex.
fn node_key(node: &serde_json::Value) -> String {
    match node.as_str() {
        Some(hex) => hex.to_ascii_lowercase(),
        None => node.to_string(),
    }
}

fn save(path: &Path, record: &Record) -> Result<(), PrismError> {
    let bytes = serde_json::to_vec_pretty(record).map_err(storage_err)?;
    let tmp = path.with_extension("json.tmp");
    std::fs::write(&tmp, bytes)
        .and_then(|()| std::fs::rename(&tmp, path))
        .map_err(|err| PrismError::Storage(format!("writing {}: {err}", path.display())))
}

fn closed(err: &PrismError) -> bool {
    let text = err.to_string().to_ascii_lowercase();
    text.contains("closed")
}

fn unix_now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}
