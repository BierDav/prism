//! The apps' Rocky peers, kept in step with the hosts' registrations (P10
//! step 10, "The apps sync with the hosts").
//!
//! A phone or a Mac dials the peers it lists. [`HostPeerSync`] adds every
//! registered host (`prism.host.<machine>` in `settings`) and the configured
//! contacts (`rocky_peers` / `rocky.peers`), one contact per node: a node's
//! current registration wins over a configured contact for the same node,
//! so a host that moved keeps its new address, also across restarts. When a
//! registration's contact changes, the sync adds it again, and Rocky replaces
//! the node's route of that scheme.
//!
//! It only adds. It never removes a peer: not the one the device joined
//! through (its invitation's issuer), not peers added by hand or learned by
//! Rocky, and not a host that retired or was forgotten either. A retired
//! host's peer only costs failed dials under Rocky's backoff; a later change
//! (or a manual removal) cleans those up.
//!
//! Peer changes are local to the replica (its settings), never in Rocky's
//! replicated history, and a reconciliation that changes nothing writes
//! nothing.

use crate::client::{PrismClient, storage_err};
use crate::hosts::HostEntry;
use crate::types::PrismError;
use std::collections::{BTreeMap, BTreeSet};
use std::time::Duration;

/// The first and the longest wait before a failed reconciliation runs again.
const RETRY_MIN: Duration = Duration::from_secs(1);
const RETRY_MAX: Duration = Duration::from_secs(60);

/// What one [`HostPeerSync::reconcile`] did.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct PeerSyncReport {
    /// Peers added: new registered hosts, changed contacts, configured
    /// contacts (all of them on the first pass after an open).
    pub added: usize,
    /// Contacts that can never be added (unreadable, or refused for good):
    /// skipped, and not tried again until they change. Retryable failures
    /// are not skipped: the reconciliation fails and runs again.
    pub skipped: Vec<String>,
}

/// What [`HostPeerSync`] needs from a replica: [`PrismClient`] in the apps, a
/// stand-in in the tests.
pub(crate) trait Peers {
    /// This replica's node, as [`node_key`] spells it.
    async fn own_node(&self) -> Result<String, PrismError>;
    /// The registered hosts.
    async fn hosts(&self) -> Result<Vec<HostEntry>, PrismError>;
    /// Adds (or refreshes) one peer. [`PrismError::InvalidInput`] means the
    /// contact can never be added; anything else may pass on a retry.
    async fn add_peer(&self, contact: &str) -> Result<u32, PrismError>;
}

impl Peers for PrismClient {
    async fn own_node(&self) -> Result<String, PrismError> {
        let me = self.db.me().await.map_err(storage_err)?;
        Ok(node_key(
            &serde_json::to_value(me.device.key()).map_err(storage_err)?,
        ))
    }

    async fn hosts(&self) -> Result<Vec<HostEntry>, PrismError> {
        PrismClient::hosts(self).await
    }

    async fn add_peer(&self, contact: &str) -> Result<u32, PrismError> {
        self.add_peers(vec![contact.to_owned()]).await
    }
}

/// Wakes [`HostPeerSync`] when `settings` changes: Rocky's table events in
/// the apps, a channel in the tests.
pub(crate) trait Changes {
    /// Waits for the next change; `false` once the replica closed.
    async fn changed(&mut self) -> bool;
}

impl Changes for rocky_sdk::TableEvents {
    async fn changed(&mut self) -> bool {
        self.next().await.is_ok()
    }
}

/// Keeps an app's Rocky peers in step with the configured contacts and the
/// registered hosts, adding only (see the module's documentation).
pub struct HostPeerSync {
    configured: Vec<String>,
    /// The contact this sync last added for each node (lowercase hex), in
    /// this process: what it doesn't add again.
    applied: BTreeMap<String, String>,
    /// Contacts refused for good, not tried again.
    refused: BTreeSet<String>,
}

impl HostPeerSync {
    /// The sync for a replica whose configuration names `configured`.
    pub fn new(configured: Vec<String>) -> Self {
        Self {
            configured: configured
                .into_iter()
                .map(|c| c.trim().to_owned())
                .filter(|c| !c.is_empty())
                .collect(),
            applied: BTreeMap::new(),
            refused: BTreeSet::new(),
        }
    }

    /// The contact each node (lowercase hex) gets: its registration's, or
    /// else the configured one. What [`HostPeerSync::reconcile`] has added so
    /// far in this process.
    pub fn applied(&self) -> &BTreeMap<String, String> {
        &self.applied
    }

    /// Brings the peer list in step once: one contact per node, the current
    /// registration winning over the configuration. Reads Rocky, adds only
    /// what changed since the last pass, and never removes a peer.
    ///
    /// If the registrations can't be read, it adds the configured contacts
    /// (the device's way in) and fails, so the caller tries again.
    pub async fn reconcile(&mut self, client: &PrismClient) -> Result<PeerSyncReport, PrismError> {
        self.reconcile_with(client).await
    }

    pub(crate) async fn reconcile_with<P: Peers>(
        &mut self,
        peers: &P,
    ) -> Result<PeerSyncReport, PrismError> {
        let own = peers.own_node().await?;
        let mut report = PeerSyncReport::default();

        let mut wanted = BTreeMap::new();
        for contact in &self.configured {
            match crate::enroll::contact_node(contact) {
                Ok(node) => {
                    wanted.insert(node_key(&node), contact.clone());
                }
                Err(err) => {
                    if self.refused.insert(contact.clone()) {
                        report.skipped.push(format!("configured contact: {err}"));
                    }
                }
            }
        }
        let hosts = match peers.hosts().await {
            Ok(hosts) => hosts,
            Err(err) => {
                wanted.remove(&own);
                self.add(peers, &wanted, &mut report).await?;
                return Err(err);
            }
        };
        for host in hosts {
            match crate::enroll::contact_node(&host.contact) {
                // The registration wins over a configured contact.
                Ok(node) => {
                    wanted.insert(node_key(&node), host.contact);
                }
                Err(err) => {
                    if self.refused.insert(host.contact.clone()) {
                        report
                            .skipped
                            .push(format!("host {}'s contact: {err}", host.machine));
                    }
                }
            }
        }
        wanted.remove(&own);
        self.add(peers, &wanted, &mut report).await?;
        Ok(report)
    }

    /// Adds every `wanted` contact this sync hasn't added yet. A contact
    /// refused for good is skipped; a retryable failure stops the pass, and
    /// the contact stays unapplied, so the retry adds it.
    async fn add<P: Peers>(
        &mut self,
        peers: &P,
        wanted: &BTreeMap<String, String>,
        report: &mut PeerSyncReport,
    ) -> Result<(), PrismError> {
        for (node, contact) in wanted {
            if self.applied.get(node) == Some(contact) || self.refused.contains(contact) {
                continue;
            }
            match peers.add_peer(contact).await {
                Ok(n) => {
                    report.added += n as usize;
                    self.applied.insert(node.clone(), contact.clone());
                }
                Err(PrismError::InvalidInput(err)) => {
                    self.refused.insert(contact.clone());
                    report.skipped.push(err);
                }
                Err(err) => return Err(err),
            }
        }
        Ok(())
    }

    /// Keeps the peers in step until the replica closes: subscribes to
    /// `settings` first and only then reconciles, so a registration
    /// committed in between is never missed. A failed reconciliation (a busy
    /// Rocky, unreadable registrations) runs again after a backoff (1 s,
    /// doubling to a minute); otherwise it waits for the next change and,
    /// while idle, reads and writes nothing.
    pub async fn run(self, client: &PrismClient) {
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
        self.drive(client, &mut events).await;
    }

    /// [`HostPeerSync::run`] once subscribed.
    pub(crate) async fn drive<P: Peers, C: Changes>(mut self, peers: &P, changes: &mut C) {
        let mut backoff = RETRY_MIN;
        loop {
            let retry = match self.reconcile_with(peers).await {
                Ok(report) => {
                    for skipped in &report.skipped {
                        eprintln!("prism: skipped a peer: {skipped}");
                    }
                    if report.added > 0 {
                        eprintln!("prism: host peers: {} added", report.added);
                    }
                    backoff = RETRY_MIN;
                    None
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
            let open = match retry {
                Some(wait) => match tokio::time::timeout(wait, changes.changed()).await {
                    Ok(open) => open,
                    Err(_) => continue,
                },
                None => changes.changed().await,
            };
            if !open {
                return;
            }
        }
    }
}

/// A node in Rocky's JSON form, as a map key: its lowercase hex.
fn node_key(node: &serde_json::Value) -> String {
    match node.as_str() {
        Some(hex) => hex.to_ascii_lowercase(),
        None => node.to_string(),
    }
}

fn closed(err: &PrismError) -> bool {
    let text = err.to_string().to_ascii_lowercase();
    text.contains("closed")
}

#[cfg(test)]
mod tests {
    use super::*;
    use data_encoding::BASE64URL_NOPAD;
    use std::sync::Mutex;

    /// A contact as `contact_node` reads it: only the node matters here.
    fn contact(node: &str, addr: &str) -> String {
        let record = serde_json::json!({ "node": node, "routes": [addr] });
        format!(
            "rocky://peer/{}",
            BASE64URL_NOPAD.encode(record.to_string().as_bytes())
        )
    }

    /// A replica whose `add_peer` fails `Busy` (retryable) `busy` times.
    #[derive(Default)]
    struct Fake {
        hosts: Mutex<Vec<HostEntry>>,
        busy: Mutex<u32>,
        added: Mutex<Vec<String>>,
    }

    impl Peers for Fake {
        async fn own_node(&self) -> Result<String, PrismError> {
            Ok("00".into())
        }
        async fn hosts(&self) -> Result<Vec<HostEntry>, PrismError> {
            Ok(self.hosts.lock().unwrap().clone())
        }
        async fn add_peer(&self, contact: &str) -> Result<u32, PrismError> {
            let mut busy = self.busy.lock().unwrap();
            if *busy > 0 {
                *busy -= 1;
                return Err(PrismError::Unavailable("busy: retry".into()));
            }
            self.added.lock().unwrap().push(contact.to_owned());
            Ok(1)
        }
    }

    /// A channel standing in for `settings` events; never fires here.
    struct Quiet(tokio::sync::mpsc::Receiver<()>);

    impl Changes for Quiet {
        async fn changed(&mut self) -> bool {
            self.0.recv().await.is_some()
        }
    }

    fn host(machine: &str, contact: String) -> HostEntry {
        HostEntry {
            machine: machine.into(),
            contact,
            ..HostEntry::default()
        }
    }

    #[tokio::test]
    async fn the_registration_wins_over_the_configured_contact() {
        let old = contact("aa", "tcp://10.0.0.1:7411");
        let new = contact("aa", "tcp://10.0.0.2:7411");
        let fake = Fake::default();
        *fake.hosts.lock().unwrap() = vec![host("h1", new.clone())];
        let mut sync = HostPeerSync::new(vec![old.clone()]);
        let report = sync.reconcile_with(&fake).await.expect("reconcile");
        assert_eq!(report.added, 1);
        assert_eq!(*fake.added.lock().unwrap(), vec![new.clone()]);

        // Idle: nothing added again.
        let report = sync.reconcile_with(&fake).await.expect("idle");
        assert_eq!(report, PeerSyncReport::default());
        assert_eq!(fake.added.lock().unwrap().len(), 1);
    }

    #[tokio::test]
    async fn a_retryable_add_failure_fails_the_pass_and_is_added_on_retry() {
        let c = contact("aa", "tcp://10.0.0.1:7411");
        let fake = Fake::default();
        *fake.hosts.lock().unwrap() = vec![host("h1", c.clone())];
        *fake.busy.lock().unwrap() = 1;
        let mut sync = HostPeerSync::new(Vec::new());
        let err = sync.reconcile_with(&fake).await.expect_err("busy");
        assert!(matches!(err, PrismError::Unavailable(_)), "{err:?}");
        assert!(sync.applied().is_empty());
        let report = sync.reconcile_with(&fake).await.expect("retry");
        assert_eq!((report.added, report.skipped.len()), (1, 0));
    }

    /// The watcher retries a `Busy` add after its backoff, with no change
    /// in `settings` to wake it.
    #[tokio::test]
    async fn the_watcher_retries_a_busy_add_without_a_change() {
        let c = contact("aa", "tcp://10.0.0.1:7411");
        let fake = std::sync::Arc::new(Fake::default());
        *fake.hosts.lock().unwrap() = vec![host("h1", c.clone())];
        *fake.busy.lock().unwrap() = 1;
        let (_tx, rx) = tokio::sync::mpsc::channel(1);
        let watched = std::sync::Arc::clone(&fake);
        let task = tokio::spawn(async move {
            HostPeerSync::new(Vec::new())
                .drive(&*watched, &mut Quiet(rx))
                .await;
        });
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        while fake.added.lock().unwrap().is_empty() {
            assert!(std::time::Instant::now() < deadline, "never retried");
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert_eq!(*fake.added.lock().unwrap(), vec![c]);
        task.abort();
    }

    #[tokio::test]
    async fn an_invalid_contact_is_skipped_once() {
        struct Refusing;
        impl Peers for Refusing {
            async fn own_node(&self) -> Result<String, PrismError> {
                Ok("00".into())
            }
            async fn hosts(&self) -> Result<Vec<HostEntry>, PrismError> {
                Ok(Vec::new())
            }
            async fn add_peer(&self, _: &str) -> Result<u32, PrismError> {
                Err(PrismError::InvalidInput("refused".into()))
            }
        }
        let mut sync = HostPeerSync::new(vec![contact("aa", "tcp://10.0.0.1:7411")]);
        let report = sync.reconcile_with(&Refusing).await.expect("reconcile");
        assert_eq!(report.skipped, vec!["refused".to_owned()]);
        let report = sync.reconcile_with(&Refusing).await.expect("again");
        assert!(report.skipped.is_empty());
    }
}
