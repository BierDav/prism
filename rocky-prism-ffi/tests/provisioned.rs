//! What the apps do: open a provisioned replica that dials a worker, and see
//! another device's rows arrive through it.

use rocky_prism::PrismClient;
use rocky_prism_ffi::{Replica, open_provisioned_replica};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    sync::Arc,
    time::{Duration, Instant},
};

async fn profile_ids(replica: &Replica) -> Vec<String> {
    let view: serde_json::Value =
        serde_json::from_str(&replica.placement(String::new()).await.expect("view")).expect("JSON");
    let mut ids: Vec<String> = view["profiles"]
        .as_array()
        .expect("profiles")
        .iter()
        .filter_map(|p| p["id"].as_str().map(str::to_owned))
        .collect();
    ids.sort();
    ids
}

async fn wait_for(replica: &Arc<Replica>, id: &str) {
    let deadline = Instant::now() + Duration::from_secs(60);
    while !profile_ids(replica).await.iter().any(|have| have == id) {
        assert!(Instant::now() < deadline, "{id} did not arrive");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn provisioned_replicas_sync_through_a_worker() {
    let dir = tempfile::tempdir().expect("temp dir");

    let attach_w = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment");
    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let phone_inv = worker
        .invite(Some("david-pixel"))
        .await
        .expect("invite phone");
    let mac_inv = worker.invite(Some("david-mb")).await.expect("invite mac");

    let open = |name: &str, invitation: String| {
        let path = dir.path().join(name).display().to_string();
        async move {
            open_provisioned_replica(path, invitation, Vec::new())
                .await
                .expect("open provisioned")
        }
    };
    let on_phone = open("phone", phone_inv).await;
    let on_mac = open("mac", mac_inv).await;

    on_phone
        .put_placement_profile(
            "from-phone".into(),
            r#"{"label":"Phone","entries":[]}"#.into(),
        )
        .await
        .expect("put");
    wait_for(&on_mac, "from-phone").await;

    on_phone.shutdown().await.expect("shutdown phone");
    on_mac.shutdown().await.expect("shutdown mac");
    worker.close().await.expect("close worker");
    attach_w.close().await;
}

/// What the open app does by itself (review blocker 3): it subscribes to
/// `settings` before it reads the registrations, adds a host that registers
/// while it is open and removes it once the host retires. With no configured
/// peers, the peer it joined through stays throughout.
#[tokio::test(flavor = "multi_thread")]
async fn an_open_app_follows_the_hosts_registrations() {
    let deadline = Instant::now() + Duration::from_secs(120);
    let dir = tempfile::tempdir().expect("temp dir");
    let attach_w = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment");
    let attach_h1 = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("host attachment");
    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let worker_node = worker.node().await.expect("node").to_lowercase();
    let phone_inv = worker.invite(Some("david-pixel")).await.expect("invite");
    let h1_inv = worker.invite(Some("prism-host-h1")).await.expect("invite");

    let phone_dir = dir.path().join("phone");
    let phone = open_provisioned_replica(phone_dir.display().to_string(), phone_inv, Vec::new())
        .await
        .expect("open provisioned");
    let peers = |phone: Arc<Replica>| async move {
        phone
            .peer_nodes()
            .await
            .expect("peers")
            .into_iter()
            .map(|n| n.to_lowercase())
            .collect::<Vec<_>>()
    };
    let added = || rocky_prism::HostPeerSync::new(&phone_dir, Vec::new()).added_hosts();
    let wait = |step: &'static str, ok: bool| {
        assert!(Instant::now() < deadline, "stalled at step {step:?}");
        ok
    };

    let h1 = PrismClient::open_invited(
        dir.path().join("h1").display().to_string(),
        h1_inv,
        Some(Network::Borrowed(attach_h1.transport())),
    )
    .await
    .expect("h1");
    let h1_node = h1.node().await.expect("node");
    h1.register_host(
        &rocky_prism::HostEntry {
            machine: "h1".into(),
            contact: h1.contact().await.expect("contact"),
            node: h1_node.clone(),
            runs_requests: true,
            ..rocky_prism::HostEntry::default()
        },
        100,
    )
    .await
    .expect("register h1");
    let h1_node = h1_node.to_lowercase();

    while !wait(
        "the app adds h1",
        added() == vec![h1_node.clone()] && peers(phone.clone()).await.contains(&h1_node),
    ) {
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    worker
        .retire_host("h1", &h1_node, 300)
        .await
        .expect("retire h1");
    while !wait(
        "the app removes h1",
        added().is_empty() && !peers(phone.clone()).await.contains(&h1_node),
    ) {
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    let left = peers(phone.clone()).await;
    assert!(
        left.contains(&worker_node),
        "the invitation's peer stays: {left:?}"
    );

    phone.shutdown().await.expect("shutdown phone");
    h1.close().await.expect("close h1");
    worker.close().await.expect("close worker");
    attach_h1.close().await;
    attach_w.close().await;
}
