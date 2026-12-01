//! Step 10 of P10 ("The apps sync with the hosts"):
//! - Apps add the hosts as they register and never remove a peer: not the
//!   one they joined through, not one added by hand, not a retired host.
//!   Peer changes add nothing to the replicated history.
//! - With the invitation's issuer (the worker) offline, an approval and an
//!   agent request make the round trip through two hosts, one of which the
//!   app found only through its registration. The app only dials
//!   (`Options::dialer()`), and no host has a route to it.

use rocky_prism::{ApprovalRow, HostEntry, HostPeerSync, PrismClient, RequestTable};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, Instant},
};

/// One deadline for every wait in a test, well inside CI's per-test limit
/// (`.config/nextest.toml`).
const TEST_BUDGET: Duration = Duration::from_secs(240);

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

/// Whether `client` has a route it could dial `node` at.
async fn has_route_to(client: &PrismClient, node: &str) -> bool {
    client
        .peer_routes()
        .await
        .expect("peer routes")
        .get(node)
        .is_some_and(|routes| !routes.is_empty())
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

/// A fresh app adds the configured worker and each host as it registers,
/// and removes nothing: when h1 retires, h1, the worker it joined through
/// and a peer added by hand all stay. No peer change and no idle pass adds a
/// byte to the app's history.
#[tokio::test(flavor = "multi_thread")]
async fn apps_add_registered_hosts_and_remove_no_peer() {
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

    let mut sync = HostPeerSync::new(vec![worker.contact().await.expect("contact")]);
    let report = sync.reconcile(&app).await.expect("configured sync");
    assert_eq!(report.added, 1, "the worker");

    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");
    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let (_, h1_node) = register(&h1, "h1", 100).await;
    deadline.wait("app sees h1", || sees_host(&app, "h1")).await;

    let before = retained_bytes(&app_dir);
    let report = sync.reconcile(&app).await.expect("sync h1");
    assert_eq!(report.added, 1);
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
    let report = sync.reconcile(&app).await.expect("sync h2");
    assert_eq!(report.added, 1);

    // Idle: nothing to add, nothing written.
    let before = retained_bytes(&app_dir);
    for _ in 0..5 {
        let idle = sync.reconcile(&app).await.expect("idle sync");
        assert_eq!(idle, Default::default());
    }
    assert_eq!(
        retained_bytes(&app_dir),
        before,
        "an idle sync writes no history"
    );

    worker
        .retire_host("h1", &h1_node, 300)
        .await
        .expect("retire h1");
    deadline
        .wait("app sees h1 retired", || async {
            !sees_host(&app, "h1").await
        })
        .await;
    let report = sync.reconcile(&app).await.expect("sync retired");
    assert_eq!(report, Default::default(), "a retirement changes nothing");

    let after = peers_hex(&app).await;
    for (what, node) in [
        ("retired h1", &h1_node),
        ("h2", &h2_node),
        ("the worker it joined through", &worker_node),
        ("the manual peer", &manual_node),
    ] {
        assert!(after.contains(node), "{what} stays: {after:?}");
    }

    for c in [app, manual, h2, h1, worker] {
        c.close().await.expect("close");
    }
    for a in [attach_app, attach_m, attach_h2, attach_h1, attach_w] {
        a.close().await;
    }
}

/// The phone's configuration names only h1; the worker that issued its
/// invitation goes offline right after it joins. The running sync adds h2
/// from its registration, and an approval (through h1) and an agent request
/// (through h2) make the round trip. Neither host has a route to the app.
#[tokio::test(flavor = "multi_thread")]
async fn app_round_trip_through_two_hosts_with_the_issuer_offline() {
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
    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");
    let inv_h2 = worker.invite(Some("prism-host-h2")).await.expect("inv h2");
    let inv_app = worker.invite(Some("david-pixel")).await.expect("inv app");

    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let h2 = open_invited(&dir.path().join("h2"), &inv_h2, &attach_h2).await;
    // The hosts list each other (keep_mesh); none lists the app.
    let (h1_contact, _) = register(&h1, "h1", 100).await;
    let (h2_contact, h2_node) = register(&h2, "h2", 100).await;
    h1.add_peers(vec![h2_contact]).await.expect("h1 peers");
    h2.add_peers(vec![h1_contact.clone()])
        .await
        .expect("h2 peers");

    let app_dir = dir.path().join("app");
    let app = Arc::new(open_invited(&app_dir, &inv_app, &attach_app).await);
    let app_node = app.node().await.expect("app node").to_lowercase();

    // The issuer goes offline before the app syncs anything else.
    worker.close().await.expect("close worker");
    attach_w.close().await;

    let watched = Arc::clone(&app);
    let sync = tokio::spawn(async move {
        HostPeerSync::new(vec![h1_contact]).run(&watched).await;
    });
    deadline
        .wait("the app adds h2 from its registration", || async {
            peers_hex(&app).await.contains(&h2_node)
        })
        .await;

    // 1) Approval round trip through h1.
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

    // 2) Agent request round trip through h2.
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

    for (name, host) in [("h1", &h1), ("h2", &h2)] {
        assert!(
            !has_route_to(host, &app_node).await,
            "{name} has a dialable route to the app"
        );
    }

    sync.abort();
    let _ = sync.await;
    let app = Arc::into_inner(app).expect("the sync let go of the app");
    for c in [app, h2, h1] {
        c.close().await.expect("close");
    }
    for a in [attach_app, attach_h2, attach_h1] {
        a.close().await;
    }
}
