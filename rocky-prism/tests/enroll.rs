//! A creator invites devices; they join over rocky-tcp on loopback, sync both
//! ways, and reopen their directory.

use rocky_prism::PrismClient;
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
async fn marker_ids(client: &PrismClient) -> Vec<String> {
    let mut ids = Vec::new();
    for id in ["from-a", "from-b"] {
        match client.get_setting(&format!("sync-probe:{id}")).await {
            Ok(Some(_)) => ids.push(id.to_string()),
            Ok(None) => {}
            Err(err) => panic!("marker: {err}"),
        }
    }
    ids.sort();
    ids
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
        if ids == expected {
            return;
        }
        assert!(
            Instant::now() < deadline,
            "rows did not sync: have {ids:?}, want {expected:?}"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn invited_devices_sync_both_ways_and_reopen_their_directory() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_a = loopback().await;
    let attach_b = loopback().await;

    let client_a = PrismClient::open_or_create(
        dir.path().join("a").display().to_string(),
        Some(Network::Borrowed(attach_a.transport())),
    )
    .await
    .expect("open a");
    let inv_b = client_a
        .invite(Some("david-pixel"))
        .await
        .expect("invite b");
    let client_b = open(&dir.path().join("b"), &inv_b, &attach_b).await;
    assert_ne!(
        client_a.node().await.expect("node a"),
        client_b.node().await.expect("node b")
    );

    put_marker(&client_a, "from-a").await;
    wait_for(&client_b, &["from-a"]).await;

    put_marker(&client_b, "from-b").await;
    wait_for(&client_a, &["from-a", "from-b"]).await;

    let node_b = client_b.node().await.expect("node b");
    client_b.close().await.expect("close b");

    let client_b = open(&dir.path().join("b"), &inv_b, &attach_b).await;
    assert_eq!(client_b.node().await.expect("reopen node b"), node_b);
    wait_for(&client_b, &["from-a", "from-b"]).await;

    client_a.close().await.expect("close a");
    client_b.close().await.expect("close b");
    attach_a.close().await;
    attach_b.close().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn open_invited_with_unreachable_new_invitation_keeps_existing_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_a = loopback().await;
    let attach_b = loopback().await;
    let attach_c = loopback().await;

    let client_a = PrismClient::open_or_create(
        dir.path().join("a").display().to_string(),
        Some(Network::Borrowed(attach_a.transport())),
    )
    .await
    .expect("open a");
    let inv_b = client_a.invite(Some("worker-b")).await.expect("invite b");
    let dir_b = dir.path().join("b");
    let client_b = open(&dir_b, &inv_b, &attach_b).await;
    let node_b = client_b.node().await.expect("node b");
    client_b.close().await.expect("close b");

    // Mint a valid invitation from another issuer, then shut that issuer down
    // so the new invitation cannot be completed.
    let client_c = PrismClient::open_or_create(
        dir.path().join("c").display().to_string(),
        Some(Network::Borrowed(attach_c.transport())),
    )
    .await
    .expect("open c");
    let dead_inv = client_c
        .invite(Some("worker-b"))
        .await
        .expect("invite dead");
    client_c.close().await.expect("close c");
    attach_c.close().await;

    let err = PrismClient::open_invited(
        dir_b.display().to_string(),
        dead_inv,
        Some(Network::Borrowed(attach_b.transport())),
    )
    .await
    .err()
    .expect("unreachable invitation must fail");
    let _ = err;

    // The original replica must remain intact and openable.
    let reopened = PrismClient::open_or_create(
        dir_b.display().to_string(),
        Some(Network::Borrowed(attach_b.transport())),
    )
    .await
    .expect("original replica preserved");
    assert_eq!(reopened.node().await.expect("reopened node"), node_b);

    reopened.close().await.expect("close reopened");
    client_a.close().await.expect("close a");
    attach_a.close().await;
    attach_b.close().await;
}

#[tokio::test(flavor = "multi_thread")]
async fn an_interrupted_initial_join_with_bootstrap_sqlite_files_retries_in_place() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attach_a = loopback().await;
    let attach_b = loopback().await;

    let client_a = PrismClient::open_or_create(
        dir.path().join("a").display().to_string(),
        Some(Network::Borrowed(attach_a.transport())),
    )
    .await
    .expect("open a");
    let inv_b = client_a.invite(Some("worker-b")).await.expect("invite b");

    // Simulate a crash during initial join after Prism recorded join intent
    // and Rocky created bootstrap SQLite files, before identity.join.json.
    let dir_b = dir.path().join("b");
    std::fs::create_dir_all(&dir_b).expect("mkdir b");
    let key = rocky_sdk::IdentityKey::generate();
    std::fs::write(dir_b.join("prism-joining"), "1\n").expect("join intent");
    std::fs::write(
        dir_b.join("prism-identity.key"),
        format!("{}\n", key.phrase()),
    )
    .expect("identity key");
    let _conn = rusqlite::Connection::open(dir_b.join("rocky.sqlite")).expect("bootstrap sqlite");
    drop(_conn);

    let err = PrismClient::open_or_create(
        dir_b.display().to_string(),
        Some(Network::Borrowed(attach_b.transport())),
    )
    .await
    .err()
    .expect("open_or_create reports unfinished join");
    assert!(
        matches!(err, rocky_prism::PrismError::JoinUnfinished(_)),
        "expected JoinUnfinished, got {err:?}"
    );

    let joined = PrismClient::join_invited(
        &dir_b.display().to_string(),
        &inv_b,
        Some(Network::Borrowed(attach_b.transport())),
    )
    .await
    .expect("retry in place succeeds");
    assert!(rocky_prism::enroll::joined_by_invitation(&dir_b));
    assert!(!dir_b.join("prism-joining").exists());

    joined.close().await.expect("close joined");
    client_a.close().await.expect("close a");
    attach_a.close().await;
    attach_b.close().await;
}
