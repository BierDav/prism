//! Step 10 of P10 ("The apps sync with the hosts"):
//! - Apps take their peers from the hosts' registrations: they add new
//!   hosts, drop retired ones and keep the configured peers, the peer they
//!   joined through and peers added by hand. Peer changes add nothing to the
//!   replicated history.
//! - A contact removed from the configuration goes only once another peer is
//!   usable, so a device never drops its last way into the mesh.
//! - With the worker removed from the app's peers, an approval and an agent
//!   request make the round trip through two hosts. The app only dials
//!   (`Options::dialer()`), and no host lists it.

use rocky_prism::{ApprovalRow, HostEntry, HostPeerSync, PrismClient, RequestTable};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    path::{Path, PathBuf},
    time::{Duration, Instant},
};

/// One deadline for every wait in a test, well inside CI's per-test limit
/// (`.config/nextest.toml`).
const TEST_BUDGET: Duration = Duration::from_secs(120);

/// The waits of one test, sharing [`TEST_BUDGET`]; a stalled wait names its
/// step.
struct Deadline(Instant);

impl Deadline {
    fn start() -> Self {
        Self(Instant::now() + TEST_BUDGET)
    }

    async fn wait<F, Fut>(&self, step: &str, mut cond: F)
    where
        F: FnMut() -> Fut,
        Fut: std::future::Future<Output = bool>,
    {
        loop {
            if cond().await {
                return;
            }
            assert!(
                Instant::now() < self.0,
                "stalled at step {step:?}: the test's {}s were up",
                TEST_BUDGET.as_secs()
            );
            tokio::time::sleep(Duration::from_millis(150)).await;
        }
    }
}

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

/// An app's network: dials only, as `rocky-prism-ffi` opens it.
async fn dialer() -> rocky_tcp::Attachment {
    rocky_tcp::Options::dialer()
        .start()
        .await
        .expect("rocky-tcp dialer")
}

async fn open_invited(
    dir: &Path,
    invitation: &str,
    attachment: &rocky_tcp::Attachment,
) -> PrismClient {
    PrismClient::open_invited(
        dir.display().to_string(),
        invitation.to_owned(),
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open from invitation")
}

async fn peers_hex(client: &PrismClient) -> Vec<String> {
    client
        .peer_devices()
        .await
        .expect("peer_devices")
        .into_iter()
        .map(|d| d.key().to_hex().to_lowercase())
        .collect()
}

/// Whether `client` has a usable link to `node` now: open, or an exchange.
async fn connected_to(client: &PrismClient, node: &str) -> bool {
    client.rocky_status().await.is_ok_and(|status| {
        status.peers().iter().any(|p| {
            p.device.key().to_hex().eq_ignore_ascii_case(node)
                && (p.connected || p.last_exchange.is_some())
        })
    })
}

/// The bytes of history a replica keeps (`secure_retained`), what Rocky
/// counts against its budget.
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

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("clock")
        .as_secs() as i64
}

async fn register(client: &PrismClient, machine: &str, at: i64) -> (String, String) {
    let contact = client.contact().await.expect("contact");
    let node = client.node().await.expect("node");
    client
        .register_host(
            &HostEntry {
                machine: machine.into(),
                contact: contact.clone(),
                node: node.clone(),
                runs_requests: true,
                ..HostEntry::default()
            },
            at,
        )
        .await
        .expect("register host");
    (contact, node.to_lowercase())
}

async fn sees_host(client: &PrismClient, machine: &str) -> bool {
    client
        .hosts()
        .await
        .is_ok_and(|hosts| hosts.iter().any(|h| h.machine == machine))
}

/// Blocker 1 of the review: a fresh app with no configured peers and an
/// empty host registry keeps the peer it joined through and a peer added by
/// hand, then follows the registrations: h1 and h2 come, h1 retires and
/// goes. The configured worker stays throughout, and no peer change adds a
/// byte to the app's history.
#[tokio::test(flavor = "multi_thread")]
async fn apps_follow_the_registrations_and_keep_the_peers_they_did_not_add() {
    let deadline = Deadline::start();
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_m = loopback().await;
    let attach_h1 = loopback().await;
    let attach_h2 = loopback().await;
    let attach_app = dialer().await;

    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let worker_node = worker.node().await.expect("worker node").to_lowercase();
    let inv_app = worker.invite(Some("david-pixel")).await.expect("inv app");
    let inv_m = worker.invite(Some("manual")).await.expect("inv manual");
    let app_dir: PathBuf = dir.path().join("app");
    let app = open_invited(&app_dir, &inv_app, &attach_app).await;
    let manual = open_invited(&dir.path().join("m"), &inv_m, &attach_m).await;
    let manual_node = manual.node().await.expect("manual node").to_lowercase();
    app.add_peers(vec![manual.contact().await.expect("manual contact")])
        .await
        .expect("add manual peer");

    // Blank configuration, empty registry: nothing to add, nothing removed.
    let mut sync = HostPeerSync::new(&app_dir, Vec::new());
    let report = sync.reconcile(&app, now()).await.expect("fresh sync");
    assert_eq!((report.added, report.removed, report.deferred), (0, 0, 0));
    let peers = peers_hex(&app).await;
    assert!(
        peers.contains(&worker_node),
        "the invitation's peer stays: {peers:?}"
    );
    assert!(
        peers.contains(&manual_node),
        "the manual peer stays: {peers:?}"
    );

    // Now with the worker configured, as the phone's rocky_peers names it.
    let mut sync = HostPeerSync::new(&app_dir, vec![worker.contact().await.expect("contact")]);
    sync.reconcile(&app, now()).await.expect("configured sync");
    assert_eq!(sync.added_configured(), vec![worker_node.clone()]);

    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");
    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let (_, h1_node) = register(&h1, "h1", 100).await;
    deadline.wait("app sees h1", || sees_host(&app, "h1")).await;

    let before = retained_bytes(&app_dir);
    let report = sync.reconcile(&app, now()).await.expect("sync h1");
    assert_eq!((report.added, report.removed), (1, 0));
    assert!(peers_hex(&app).await.contains(&h1_node));
    assert_eq!(
        retained_bytes(&app_dir),
        before,
        "adding a peer writes no history"
    );

    let inv_h2 = worker.invite(Some("prism-host-h2")).await.expect("inv h2");
    let h2 = open_invited(&dir.path().join("h2"), &inv_h2, &attach_h2).await;
    let (_, h2_node) = register(&h2, "h2", 200).await;
    deadline.wait("app sees h2", || sees_host(&app, "h2")).await;
    let report = sync.reconcile(&app, now()).await.expect("sync h2");
    assert_eq!((report.added, report.removed), (1, 0));

    // Idle: nothing to do, and the record isn't rewritten.
    let record = app_dir.join(rocky_prism::HOST_PEERS_FILE);
    let written = std::fs::metadata(&record)
        .expect("record")
        .modified()
        .expect("mtime");
    let before = retained_bytes(&app_dir);
    for _ in 0..5 {
        let idle = sync.reconcile(&app, now()).await.expect("idle sync");
        assert_eq!((idle.added, idle.removed, idle.deferred), (0, 0, 0));
    }
    assert_eq!(
        retained_bytes(&app_dir),
        before,
        "an idle sync writes no history"
    );
    assert_eq!(
        std::fs::metadata(&record)
            .expect("record")
            .modified()
            .expect("mtime"),
        written
    );

    // The record survives a restart of the sync (an app restart).
    let mut sync = HostPeerSync::new(&app_dir, vec![worker.contact().await.expect("contact")]);
    let mut hosts = sync.added_hosts();
    hosts.sort();
    let mut want = vec![h1_node.clone(), h2_node.clone()];
    want.sort();
    assert_eq!(hosts, want);

    worker
        .retire_host("h1", &h1_node, 300)
        .await
        .expect("retire h1");
    deadline
        .wait("app sees h1 retired", || async {
            !sees_host(&app, "h1").await
        })
        .await;
    let before = retained_bytes(&app_dir);
    let report = sync.reconcile(&app, now()).await.expect("sync retired");
    assert_eq!((report.added, report.removed), (0, 1));
    assert_eq!(
        retained_bytes(&app_dir),
        before,
        "removing a peer writes no history"
    );

    let after = peers_hex(&app).await;
    assert!(!after.contains(&h1_node), "h1 removed: {after:?}");
    assert!(after.contains(&h2_node), "h2 kept: {after:?}");
    assert!(
        after.contains(&worker_node),
        "the configured worker kept: {after:?}"
    );
    assert!(
        after.contains(&manual_node),
        "the manual peer kept: {after:?}"
    );
    assert_eq!(sync.added_hosts(), vec![h2_node]);

    for c in [app, manual, h2, h1, worker] {
        c.close().await.expect("close");
    }
    for a in [attach_app, attach_m, attach_h2, attach_h1, attach_w] {
        a.close().await;
    }
}

/// A contact removed from the configuration stays while no other peer is
/// usable (the only registered host is down), so the app keeps its way in.
#[tokio::test(flavor = "multi_thread")]
async fn a_configured_peer_stays_until_another_peer_is_usable() {
    let deadline = Deadline::start();
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_h1 = loopback().await;
    let attach_app = dialer().await;

    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let worker_node = worker.node().await.expect("node").to_lowercase();
    let inv_app = worker.invite(Some("david-pixel")).await.expect("inv app");
    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");

    // h1 joins, then goes down before the app exists: the app can never
    // reach it. Its registration stays (the worker writes it for it).
    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let h1_contact = h1.contact().await.expect("h1 contact");
    let h1_node = h1.node().await.expect("h1 node");
    h1.close().await.expect("close h1");
    attach_h1.close().await;
    worker
        .register_host(
            &HostEntry {
                machine: "h1".into(),
                contact: h1_contact,
                node: h1_node.clone(),
                runs_requests: true,
                ..HostEntry::default()
            },
            100,
        )
        .await
        .expect("register h1");
    let h1_node = h1_node.to_lowercase();

    let app_dir = dir.path().join("app");
    let app = open_invited(&app_dir, &inv_app, &attach_app).await;
    deadline.wait("app sees h1", || sees_host(&app, "h1")).await;

    let mut sync = HostPeerSync::new(&app_dir, vec![worker.contact().await.expect("contact")]);
    let report = sync.reconcile(&app, now()).await.expect("configured sync");
    assert_eq!(report.added, 2, "the worker and h1");

    let mut sync = HostPeerSync::new(&app_dir, Vec::new());
    let report = sync
        .reconcile(&app, now())
        .await
        .expect("sync, worker unconfigured");
    assert_eq!((report.removed, report.deferred), (0, 1));
    assert!(
        peers_hex(&app).await.contains(&worker_node),
        "the worker stays"
    );
    assert!(!connected_to(&app, &h1_node).await);
    assert_eq!(
        sync.added_configured(),
        vec![worker_node],
        "still Prism's to remove later"
    );

    app.close().await.expect("close app");
    worker.close().await.expect("close worker");
    attach_app.close().await;
    attach_w.close().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn app_round_trip_approval_and_agent_request_through_two_hosts_without_workers() {
    let deadline = Deadline::start();
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_h1 = loopback().await;
    let attach_h2 = loopback().await;
    let attach_app = dialer().await;

    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let worker_node = worker.node().await.expect("node").to_lowercase();
    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");
    let inv_h2 = worker.invite(Some("prism-host-h2")).await.expect("inv h2");
    let inv_app = worker.invite(Some("david-pixel")).await.expect("inv app");

    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let h2 = open_invited(&dir.path().join("h2"), &inv_h2, &attach_h2).await;
    let app_dir = dir.path().join("app");
    let app = open_invited(&app_dir, &inv_app, &attach_app).await;

    // The hosts list each other (keep_mesh); none lists the app.
    let (h1_contact, h1_node) = register(&h1, "h1", 100).await;
    let (h2_contact, h2_node) = register(&h2, "h2", 100).await;
    h1.add_peers(vec![h2_contact]).await.expect("h1 peers");
    h2.add_peers(vec![h1_contact]).await.expect("h2 peers");
    deadline
        .wait("app sees both hosts", || async {
            app.hosts().await.is_ok_and(|hosts| hosts.len() == 2)
        })
        .await;

    let configured = vec![worker.contact().await.expect("contact")];
    let mut sync = HostPeerSync::new(&app_dir, configured);
    let report = sync
        .reconcile(&app, now())
        .await
        .expect("sync with the worker");
    assert_eq!(report.added, 3, "the worker and both hosts");

    // The owner removes the worker from rocky_peers: it goes once a host is
    // usable.
    deadline
        .wait("app reaches a host", || async {
            connected_to(&app, &h1_node).await || connected_to(&app, &h2_node).await
        })
        .await;
    let mut sync = HostPeerSync::new(&app_dir, Vec::new());
    let report = sync
        .reconcile(&app, now())
        .await
        .expect("sync without the worker");
    assert_eq!(
        (report.removed, report.deferred),
        (1, 0),
        "worker peer removed"
    );
    assert!(!peers_hex(&app).await.contains(&worker_node));

    worker.close().await.expect("close worker");
    attach_w.close().await;

    // 1) Approval round trip through h1 (the worker is gone).
    h1.upsert_open_approval(&ApprovalRow {
        approval_id: "appr-1".into(),
        machine: "h1".into(),
        thread_id: "thread-1".into(),
        request_id: "req-1".into(),
        payload: r#"{"command":"ls"}"#.into(),
        state: "open".into(),
        created_at: 200,
        updated_at: 200,
    })
    .await
    .expect("upsert approval");

    deadline
        .wait("app sees approval from h1", || async {
            app.list_open_approvals(None)
                .await
                .is_ok_and(|list| list.iter().any(|a| a.approval_id == "appr-1"))
        })
        .await;

    app.request_approval_answer("ans-1", "appr-1", "accept", "sig", "david-pixel", 201)
        .await
        .expect("answer approval");

    deadline
        .wait("h1 claims approval answer", || async {
            h1.claim_approval_answer("ans-1", "host:h1", 202, 0)
                .await
                .unwrap_or(false)
        })
        .await;

    h1.finish_approval_answer("ans-1", "host:h1", 203, "")
        .await
        .expect("finish answer");

    deadline
        .wait("app sees approval answer done", || async {
            app.request_outcome(RequestTable::ApprovalAnswers, "ans-1")
                .await
                .ok()
                .flatten()
                .is_some_and(|o| o.done_at == Some(203))
        })
        .await;

    // 2) Agent request round trip through h2 (the worker is gone).
    app.request_agent(
        "agent-req-1",
        "hello from phone",
        "h2",
        "hello from phone",
        "",
        "proj-1",
        "david-pixel",
        300,
    )
    .await
    .expect("request agent");

    deadline
        .wait("h2 claims agent request", || async {
            h2.claim_agent_request("agent-req-1", "host:h2", 301, 0)
                .await
                .unwrap_or(false)
        })
        .await;

    h2.finish_agent_request(
        "agent-req-1",
        "host:h2",
        302,
        "thread-2",
        "https://t3/thread-2",
        "",
    )
    .await
    .expect("finish agent request");

    deadline
        .wait("app sees agent request done", || async {
            app.request_outcome(RequestTable::AgentRequests, "agent-req-1")
                .await
                .ok()
                .flatten()
                .is_some_and(|o| o.done_at == Some(302) && o.thread_id == "thread-2")
        })
        .await;

    for c in [app, h2, h1] {
        c.close().await.expect("close");
    }
    for a in [attach_app, attach_h2, attach_h1] {
        a.close().await;
    }
}
