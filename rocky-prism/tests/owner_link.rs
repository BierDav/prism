//! Moving the owner's worker to a new replica: a new device links as the
//! owner, the old one approves it and is retired, and the other workers sync
//! with the new one. The old owner node is not unlinked: after the new owner
//! device unlinks it, a worker rejects replication data ("invalid or revoked
//! credential", Rocky beta.10 and beta.14, reported to Rocky), so it stays a
//! member until Rocky fixes that.

use rocky_prism::{Members, PrismClient, PutPlacementProfileRequest};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(60);

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

/// The placement profiles, or none while a read is refused for a moment
/// (credentials renewing after the link: Rocky asks to retry).
async fn profile_ids(client: &PrismClient) -> Vec<String> {
    let view = match client.placement_view("cluster".into(), 0).await {
        Ok(view) => view,
        Err(rocky_prism::PrismError::Unavailable(_)) => return Vec::new(),
        Err(err) => panic!("placement view: {err}"),
    };
    let mut ids: Vec<String> = view.profiles.into_iter().map(|p| p.id).collect();
    ids.sort();
    ids
}

async fn put_profile(client: &PrismClient, id: &str) {
    client
        .put_placement_profile(
            id.into(),
            PutPlacementProfileRequest {
                label: id.into(),
                entries: Vec::new(),
            },
            0,
        )
        .await
        .expect("put profile");
}

async fn wait_for(client: &PrismClient, id: &str) {
    let deadline = Instant::now() + WAIT;
    while !profile_ids(client).await.iter().any(|p| p == id) {
        assert!(Instant::now() < deadline, "{id} never synced");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn a_new_owner_device_takes_over_from_the_old_one() {
    let dir = tempfile::tempdir().expect("tempdir");
    let (attach_old, attach_new, attach_worker) =
        (loopback().await, loopback().await, loopback().await);
    let old_dir = dir.path().join("old");
    let old = PrismClient::open_or_create(
        old_dir.display().to_string(),
        Some(Network::Borrowed(attach_old.transport())),
    )
    .await
    .expect("open the owner");
    let worker = PrismClient::open_invited_with_peers(
        dir.path().join("worker").display().to_string(),
        old.invite(Some("prism-worker-1")).await.expect("invite"),
        Some(Network::Borrowed(attach_worker.transport())),
        vec![old.contact().await.expect("contact")],
    )
    .await
    .expect("join a worker")
    .0;
    put_profile(&old, "before").await;
    wait_for(&worker, "before").await;
    let old_node = old.node().await.expect("node");

    // The new owner device links to the old one with the owner's key.
    let new_dir = dir.path().join("new");
    let link = PrismClient::link_owner(
        new_dir.display().to_string(),
        &old_dir,
        &old.contact().await.expect("contact"),
        Network::Borrowed(attach_new.transport()),
    )
    .await
    .expect("start the link");
    let deadline = Instant::now() + WAIT;
    let request = loop {
        let requests = old.link_requests().await.expect("link requests");
        if let Some(r) = requests.into_iter().find(|r| r.device == link.device()) {
            break r;
        }
        assert!(Instant::now() < deadline, "the link request never arrived");
        tokio::time::sleep(Duration::from_millis(200)).await;
    };
    assert_eq!(request.code, link.code());
    assert!(
        old.approve_link(&request.device, "WRONG-CODE")
            .await
            .is_err(),
        "a wrong code is refused"
    );
    old.approve_link(&request.device, &request.code)
        .await
        .expect("approve");
    let new = link.confirm(WAIT).await.expect("confirm");
    new.add_peers(vec![worker.contact().await.expect("contact")])
        .await
        .expect("peer the worker");
    wait_for(&new, "before").await;

    // It is the owner and an admin: it lists the members, both owner devices
    // among them.
    let Members::Listed(members) = new.members().await.expect("members") else {
        panic!("the new owner device is no admin");
    };
    let owner = members.iter().find(|m| m.owner).expect("an owner");
    assert!(owner.admin);
    let devices: Vec<&str> = owner.devices.iter().map(|d| d.node.as_str()).collect();
    assert!(devices.contains(&old_node.as_str()), "{devices:?}");
    assert!(devices.contains(&link.device().as_str()), "{devices:?}");
    old.close().await.expect("close the old owner");
    attach_old.close().await;

    // The worker and the new owner keep syncing both ways.
    put_profile(&new, "from-new").await;
    wait_for(&worker, "from-new").await;
    put_profile(&worker, "from-worker").await;
    wait_for(&new, "from-worker").await;

    // It reopens from its directory as the owner.
    new.close().await.expect("close the new owner");
    let reopened = PrismClient::open_or_create(
        new_dir.display().to_string(),
        Some(Network::Borrowed(attach_new.transport())),
    )
    .await
    .expect("reopen the new owner");
    assert_eq!(reopened.node().await.expect("node"), link.device());
    assert!(matches!(
        reopened.members().await.expect("members"),
        Members::Listed(_)
    ));

    reopened.close().await.expect("close");
    worker.close().await.expect("close");
    attach_new.close().await;
    attach_worker.close().await;
}
