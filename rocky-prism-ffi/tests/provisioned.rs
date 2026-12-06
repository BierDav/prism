//! What the apps do: open a provisioned replica that dials a worker, and see
//! another device's rows arrive through it.

use rocky_prism::PrismClient;
use rocky_prism_ffi::{ApiRequest, Replica, open_provisioned_replica};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    sync::Arc,
    time::{Duration, Instant},
};

/// The default model `replica` holds (`/v1/settings/model`), "" for none.
async fn default_model(replica: &Replica) -> String {
    let response = replica
        .call(ApiRequest {
            method: "GET".into(),
            path: "/v1/settings/model".into(),
            body: None,
            device: "david-mb".into(),
            cluster_machine: String::new(),
            wait_seconds: 0,
            prism_url: String::new(),
        })
        .await;
    let view: serde_json::Value = serde_json::from_str(&response.body).expect("JSON");
    view["model"]["model"]
        .as_str()
        .unwrap_or_default()
        .to_owned()
}

async fn wait_for(replica: &Arc<Replica>, id: &str) {
    let deadline = Instant::now() + Duration::from_secs(60);
    while default_model(replica).await != id {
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

    let put = on_phone
        .call(ApiRequest {
            method: "PUT".into(),
            path: "/v1/settings/model".into(),
            body: Some(r#"{"instanceId":"codex","model":"from-phone"}"#.into()),
            device: "david-pixel".into(),
            cluster_machine: String::new(),
            wait_seconds: 0,
            prism_url: String::new(),
        })
        .await;
    assert_eq!(put.status, 200, "{}", put.body);
    wait_for(&on_mac, "from-phone").await;

    on_phone.shutdown().await.expect("shutdown phone");
    on_mac.shutdown().await.expect("shutdown mac");
    worker.close().await.expect("close worker");
    attach_w.close().await;
}

async fn ws_worker_attachment() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment")
}

async fn tcp_attachment() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("host attachment")
}

async fn register(host: &PrismClient, machine: &str, at: i64) -> (String, String) {
    let contact = host.contact().await.expect("contact");
    let node = host.node().await.expect("node");
    host.register_host(
        &rocky_prism::HostEntry {
            machine: machine.into(),
            contact: contact.clone(),
            node: node.clone(),
            runs_requests: true,
            ..rocky_prism::HostEntry::default()
        },
        at,
    )
    .await
    .expect("register host");
    (contact, node.to_lowercase())
}

/// The tcp:// routes `replica` dials `node` at.
async fn tcp_routes(replica: &Replica, node: &str) -> Vec<String> {
    replica
        .peer_routes()
        .await
        .expect("peer routes")
        .remove(node)
        .unwrap_or_default()
        .into_iter()
        .filter(|r| r.starts_with("tcp://"))
        .collect()
}

/// The tcp:// route a contact names.
fn route_of(contact: &str) -> String {
    let encoded = contact.strip_prefix("rocky://peer/").expect("contact");
    let record: serde_json::Value = serde_json::from_slice(
        &data_encoding::BASE64URL_NOPAD
            .decode(encoded.as_bytes())
            .expect("base64"),
    )
    .expect("JSON");
    record["routes"]
        .as_array()
        .expect("routes")
        .iter()
        .filter_map(|r| r.as_str())
        .find(|r| r.starts_with("tcp://"))
        .expect("a tcp route")
        .to_owned()
}

/// What the open app does by itself (review blocker 3): it subscribes to
/// `settings` before it reads the registrations and adds a host that
/// registers while it is open. It removes nothing: after the host retires,
/// the host and the peer it joined through both stay.
#[tokio::test(flavor = "multi_thread")]
async fn an_open_app_adds_registered_hosts_and_removes_none() {
    let deadline = Instant::now() + Duration::from_secs(120);
    let dir = tempfile::tempdir().expect("temp dir");
    let attach_w = ws_worker_attachment().await;
    let attach_h1 = tcp_attachment().await;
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

    let h1 = PrismClient::open_invited(
        dir.path().join("h1").display().to_string(),
        h1_inv,
        Some(Network::Borrowed(attach_h1.transport())),
    )
    .await
    .expect("h1");
    let (_, h1_node) = register(&h1, "h1", 100).await;

    while !peers(phone.clone()).await.contains(&h1_node) {
        assert!(Instant::now() < deadline, "the app never added h1");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    worker
        .retire_host("h1", &h1_node, 300)
        .await
        .expect("retire h1");
    // Give the retirement time to reach the app, and the watcher time to act
    // on it, if it wrongly would (rocky-prism's app_host_sync tests the same
    // step by step).
    tokio::time::sleep(Duration::from_secs(3)).await;
    let left = peers(phone.clone()).await;
    assert!(left.contains(&h1_node), "the retired host stays: {left:?}");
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

/// Review finding 2: h1 is configured (the phone's `rocky_peers`) at its
/// first address, then moves and registers its new one. The open app takes
/// the new route, and keeps it after a restart with the same, now stale,
/// configuration.
#[tokio::test(flavor = "multi_thread")]
async fn a_moved_host_keeps_its_new_address_across_a_restart() {
    let deadline = Instant::now() + Duration::from_secs(120);
    let dir = tempfile::tempdir().expect("temp dir");
    let attach_w = ws_worker_attachment().await;
    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("worker");
    let phone_inv = worker.invite(Some("david-pixel")).await.expect("invite");
    let h1_inv = worker.invite(Some("prism-host-h1")).await.expect("invite");
    let h1_dir = dir.path().join("h1").display().to_string();

    let attach_old = tcp_attachment().await;
    let h1 = PrismClient::open_invited(
        h1_dir.clone(),
        h1_inv.clone(),
        Some(Network::Borrowed(attach_old.transport())),
    )
    .await
    .expect("h1");
    let (old_contact, h1_node) = register(&h1, "h1", 100).await;
    let old_route = route_of(&old_contact);

    let phone_dir = dir.path().join("phone").display().to_string();
    let configured = vec![old_contact.clone()];
    let phone = open_provisioned_replica(phone_dir.clone(), phone_inv.clone(), configured.clone())
        .await
        .expect("open provisioned");
    assert_eq!(tcp_routes(&phone, &h1_node).await, vec![old_route.clone()]);

    // h1 moves: same replica, a new address, a new registration.
    h1.close().await.expect("close h1");
    attach_old.close().await;
    let attach_new = tcp_attachment().await;
    let h1 = PrismClient::open_invited(
        h1_dir,
        h1_inv,
        Some(Network::Borrowed(attach_new.transport())),
    )
    .await
    .expect("h1 again");
    let (new_contact, _) = register(&h1, "h1", 200).await;
    let new_route = route_of(&new_contact);
    assert_ne!(new_route, old_route);

    while tcp_routes(&phone, &h1_node).await != vec![new_route.clone()] {
        assert!(
            Instant::now() < deadline,
            "the app never took h1's new route"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    // Restart with the stale configuration.
    phone.shutdown().await.expect("shutdown phone");
    drop(phone);
    let phone = open_provisioned_replica(phone_dir, phone_inv, configured)
        .await
        .expect("reopen provisioned");
    assert_eq!(
        tcp_routes(&phone, &h1_node).await,
        vec![new_route.clone()],
        "the reopened app dials h1 at its registered address"
    );
    tokio::time::sleep(Duration::from_secs(2)).await;
    assert_eq!(
        tcp_routes(&phone, &h1_node).await,
        vec![new_route],
        "and the watcher keeps it"
    );

    phone.shutdown().await.expect("shutdown phone");
    h1.close().await.expect("close h1");
    worker.close().await.expect("close worker");
    attach_new.close().await;
    attach_w.close().await;
}
