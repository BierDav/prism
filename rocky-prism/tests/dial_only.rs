//! Phones and Macs only dial (`Options::dialer()`): they advertise no route,
//! so nobody can reach them. Rows still flow from one such device to another
//! through a worker, and the worker lists no route for either.

use rocky_prism::{PrismClient, PrismError};
use rocky_sdk::Network;
use std::{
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

async fn open(dir: &Path, invitation: &str, attachment: &rocky_tcp::Attachment) -> PrismClient {
    PrismClient::open_invited(
        dir.display().to_string(),
        invitation.to_owned(),
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open from invitation")
}

/// The markers (`put_marker`) this replica holds, of the ones the tests write.
async fn marker_ids(client: &PrismClient) -> Option<Vec<String>> {
    let mut ids = Vec::new();
    for id in ["from-a", "from-b"] {
        match client.get_setting(&format!("sync-probe:{id}")).await {
            Ok(Some(_)) => ids.push(id.to_string()),
            Ok(None) => {}
            Err(PrismError::Unavailable(_)) => return None,
            Err(error) => panic!("marker: {error:?}"),
        }
    }
    ids.sort();
    Some(ids)
}

/// A replicated row to watch for: a setting named after `id`.
async fn put_marker(client: &PrismClient, id: &str) {
    client
        .set_setting(&format!("sync-probe:{id}"), id, 0)
        .await
        .expect("put marker");
}

async fn wait_for(client: &PrismClient, expected: &[&str]) {
    let deadline = Instant::now() + SYNC_WAIT;
    loop {
        let ids = marker_ids(client).await;
        if ids.as_deref().is_some_and(|ids| ids == expected) {
            return;
        }
        assert!(
            Instant::now() < deadline,
            "rows did not sync: have {ids:?}, want {expected:?}"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

/// An app's network, as `rocky-prism-ffi` opens it: it only dials and
/// advertises no route.
async fn dialer() -> rocky_tcp::Attachment {
    rocky_tcp::Options::dialer()
        .start()
        .await
        .expect("rocky-tcp dialer")
}

#[tokio::test(flavor = "multi_thread")]
async fn rows_flow_between_dial_only_devices_through_a_worker() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_w = loopback().await;
    let attach_a = dialer().await;
    let attach_b = dialer().await;
    let worker = PrismClient::open_or_create(
        dir.path().join("w").display().to_string(),
        Some(Network::Borrowed(attach_w.transport())),
    )
    .await
    .expect("open worker");
    let inv_a = worker.invite(Some("phone")).await.expect("invite a");
    let inv_b = worker.invite(Some("mac")).await.expect("invite b");
    let client_a = open(&dir.path().join("a"), &inv_a, &attach_a).await;
    let client_b = open(&dir.path().join("b"), &inv_b, &attach_b).await;

    put_marker(&client_a, "from-a").await;
    wait_for(&worker, &["from-a"]).await;
    wait_for(&client_b, &["from-a"]).await;
    put_marker(&client_b, "from-b").await;
    wait_for(&client_a, &["from-a", "from-b"]).await;

    let routes = worker.peer_routes().await.expect("worker's peer routes");
    for client in [&client_a, &client_b] {
        let node = client.node().await.expect("node").to_lowercase();
        let dialable = routes.get(&node).cloned().unwrap_or_default();
        assert!(
            dialable.is_empty(),
            "the worker has a route for a dial-only device: {dialable:?}"
        );
    }

    for client in [worker, client_a, client_b] {
        client.close().await.expect("close");
    }
    for attachment in [attach_w, attach_a, attach_b] {
        attachment.close().await;
    }
}
