//! Step 10 of P10 ("The apps sync with the hosts"):
//! - Apps derive host peers from `prism.host.<machine>` registrations, add
//!   newly registered hosts, drop forgotten/retired ones, and keep configured
//!   worker peers alongside — with zero Rocky writes.
//! - With workers removed from the app's peers, an approval and an agent
//!   request make the round trip through two hosts.

use rocky_prism::{ApprovalRow, HostEntry, PrismClient, RequestTable};
use rocky_sdk::Network;
use std::{
    collections::BTreeMap,
    net::SocketAddr,
    path::Path,
    time::{Duration, Instant},
};

const SYNC_WAIT: Duration = Duration::from_secs(60);

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

async fn dial_only() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .advertise("tcp://127.0.0.1:9")
        .start()
        .await
        .expect("rocky-tcp dial-only")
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

async fn wait_until<F, Fut>(label: &str, mut cond: F)
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    let deadline = Instant::now() + SYNC_WAIT;
    loop {
        if cond().await {
            return;
        }
        assert!(Instant::now() < deadline, "timed out waiting for: {label}");
        tokio::time::sleep(Duration::from_millis(150)).await;
    }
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

#[tokio::test(flavor = "multi_thread")]
async fn sync_host_peers_adds_new_drops_forgotten_and_keeps_workers() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_h1 = loopback().await;
    let attach_h2 = loopback().await;
    let attach_app = dial_only().await;

    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let inv_h1 = worker.invite(Some("prism-host-h1")).await.expect("inv h1");
    let inv_app = worker.invite(Some("david-pixel")).await.expect("inv app");

    let h1 = open_invited(&dir.path().join("h1"), &inv_h1, &attach_h1).await;
    let app = open_invited(&dir.path().join("app"), &inv_app, &attach_app).await;

    let worker_contact = worker.contact().await.expect("worker contact");
    let worker_node = worker.node().await.expect("worker node");
    let h1_contact = h1.contact().await.expect("h1 contact");
    let h1_node = h1.node().await.expect("h1 node");

    let configured_peers = vec![worker_contact];
    let mut applied = BTreeMap::new();

    // Register h1.
    h1.register_host(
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

    wait_until("app sees h1", || async {
        app.hosts()
            .await
            .is_ok_and(|hosts| hosts.iter().any(|h| h.machine == "h1"))
    })
    .await;

    let r1 = app
        .sync_host_peers(&configured_peers, &mut applied)
        .await
        .expect("sync 1");
    assert_eq!(r1.added, 1);
    assert_eq!(r1.removed, 0);

    let current = peers_hex(&app).await;
    assert!(current.contains(&worker_node.to_lowercase()));
    assert!(current.contains(&h1_node.to_lowercase()));

    // Register a new host h2.
    let inv_h2 = worker.invite(Some("prism-host-h2")).await.expect("inv h2");
    let h2 = open_invited(&dir.path().join("h2"), &inv_h2, &attach_h2).await;
    let h2_contact = h2.contact().await.expect("h2 contact");
    let h2_node = h2.node().await.expect("h2 node");
    h2.register_host(
        &HostEntry {
            machine: "h2".into(),
            contact: h2_contact,
            node: h2_node.clone(),
            runs_requests: true,
            ..HostEntry::default()
        },
        200,
    )
    .await
    .expect("register h2");

    wait_until("app sees h2", || async {
        app.hosts()
            .await
            .is_ok_and(|hosts| hosts.iter().any(|h| h.machine == "h2"))
    })
    .await;

    let r2 = app
        .sync_host_peers(&configured_peers, &mut applied)
        .await
        .expect("sync 2");
    assert_eq!(r2.added, 1);
    assert_eq!(r2.removed, 0);

    // Idle re-sync: 0 added, 0 removed.
    let r_idle = app
        .sync_host_peers(&configured_peers, &mut applied)
        .await
        .expect("sync idle");
    assert_eq!(r_idle.added, 0);
    assert_eq!(r_idle.removed, 0);

    // Retire/forget h1.
    worker
        .retire_host("h1", &h1_node, 300)
        .await
        .expect("retire h1");
    wait_until("app sees h1 gone", || async {
        app.hosts()
            .await
            .is_ok_and(|hosts| !hosts.iter().any(|h| h.machine == "h1"))
    })
    .await;

    let r3 = app
        .sync_host_peers(&configured_peers, &mut applied)
        .await
        .expect("sync 3");
    assert_eq!(r3.added, 0);
    assert_eq!(r3.removed, 1);

    let after = peers_hex(&app).await;
    assert!(after.contains(&worker_node.to_lowercase()), "worker kept");
    assert!(after.contains(&h2_node.to_lowercase()), "h2 kept");
    assert!(
        !applied.contains_key(&h1_node.to_lowercase()),
        "h1 dropped from applied hosts"
    );
    assert!(
        applied.contains_key(&h2_node.to_lowercase()),
        "h2 kept in applied hosts"
    );

    for c in [app, h2, h1, worker] {
        c.close().await.expect("close");
    }
    for a in [attach_app, attach_h2, attach_h1, attach_w] {
        a.close().await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn app_round_trip_approval_and_agent_request_through_two_hosts_without_workers() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_h1 = loopback().await;
    let attach_h2 = loopback().await;
    let attach_app = dial_only().await;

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
    let app = open_invited(&dir.path().join("app"), &inv_app, &attach_app).await;

    let h1_contact = h1.contact().await.expect("h1 contact");
    let h1_node = h1.node().await.expect("h1 node");
    let h2_contact = h2.contact().await.expect("h2 contact");
    let h2_node = h2.node().await.expect("h2 node");
    let app_contact = app.contact().await.expect("app contact");

    // Hosts peer with each other and list the app's dial-only contact.
    h1.add_peers(vec![h2_contact.clone(), app_contact.clone()])
        .await
        .expect("h1 peers");
    h2.add_peers(vec![h1_contact.clone(), app_contact])
        .await
        .expect("h2 peers");

    h1.register_host(
        &HostEntry {
            machine: "h1".into(),
            contact: h1_contact,
            node: h1_node,
            runs_requests: true,
            ..HostEntry::default()
        },
        100,
    )
    .await
    .expect("reg h1");
    h2.register_host(
        &HostEntry {
            machine: "h2".into(),
            contact: h2_contact,
            node: h2_node,
            runs_requests: true,
            ..HostEntry::default()
        },
        100,
    )
    .await
    .expect("reg h2");

    // Wait until app has both host registrations.
    wait_until("app sees both hosts", || async {
        app.hosts().await.is_ok_and(|hosts| hosts.len() == 2)
    })
    .await;

    // Remove the worker from app's peers (configured_peers = []) and shut down the worker!
    let mut applied = BTreeMap::new();
    let report = app
        .sync_host_peers(&[], &mut applied)
        .await
        .expect("sync hosts without worker");
    assert_eq!(report.added, 2);
    assert_eq!(report.removed, 1, "worker peer removed");

    worker.close().await.expect("close worker");
    attach_w.close().await;

    // 1) Approval round trip through h1 (worker is gone).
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

    wait_until("app sees approval from h1", || async {
        app.list_open_approvals(None)
            .await
            .is_ok_and(|list| list.iter().any(|a| a.approval_id == "appr-1"))
    })
    .await;

    app.request_approval_answer("ans-1", "appr-1", "accept", "sig", "david-pixel", 201)
        .await
        .expect("answer approval");

    wait_until("h1 claims approval answer", || async {
        h1.claim_approval_answer("ans-1", "host:h1", 202, 0)
            .await
            .unwrap_or(false)
    })
    .await;

    h1.finish_approval_answer("ans-1", "host:h1", 203, "")
        .await
        .expect("finish answer");

    wait_until("app sees approval answer done", || async {
        app.request_outcome(RequestTable::ApprovalAnswers, "ans-1")
            .await
            .ok()
            .flatten()
            .is_some_and(|o| o.done_at == Some(203))
    })
    .await;

    // 2) Agent request round trip through h2 (worker is gone).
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

    wait_until("h2 claims agent request", || async {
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

    wait_until("app sees agent request done", || async {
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
