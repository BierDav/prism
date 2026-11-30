//! The creator lists the members and ends the device of a replaced worker;
//! an invited device may do neither.

use rocky_prism::{Members, PrismClient, PrismError, Unlink};
use rocky_sdk::{IdentityProvider, Network};
use std::{
    net::SocketAddr,
    path::Path,
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(60);

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

async fn join(dir: &Path, invitation: String, attachment: &rocky_tcp::Attachment) -> PrismClient {
    PrismClient::open_invited(
        dir.display().to_string(),
        invitation,
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open from invitation")
}

fn listed(members: Members) -> Vec<rocky_prism::RockyMember> {
    match members {
        Members::Listed(members) => members,
        Members::NotAdmin => panic!("the creator is not listed as an admin"),
    }
}

fn nodes(members: &[rocky_prism::RockyMember]) -> Vec<String> {
    let mut nodes: Vec<String> = members
        .iter()
        .flat_map(|m| m.devices.iter().map(|d| d.node.clone()))
        .collect();
    nodes.sort();
    nodes
}

#[tokio::test(flavor = "multi_thread")]
async fn the_creator_ends_a_replaced_workers_device_and_others_may_not() {
    let dir = tempfile::tempdir().expect("tempdir");
    let (attach_a, attach_b, attach_c) = (loopback().await, loopback().await, loopback().await);
    let creator = PrismClient::open_or_create(
        dir.path().join("a").display().to_string(),
        Some(Network::Borrowed(attach_a.transport())),
    )
    .await
    .expect("open creator");
    let old = join(
        &dir.path().join("b"),
        creator
            .invite(Some("prism-worker-1"))
            .await
            .expect("invite"),
        &attach_b,
    )
    .await;
    let other = join(
        &dir.path().join("c"),
        creator
            .invite(Some("prism-worker-2"))
            .await
            .expect("invite"),
        &attach_c,
    )
    .await;
    let (own, old_node) = (
        creator.node().await.expect("node"),
        old.node().await.expect("node"),
    );
    let old_contact = old.contact().await.expect("contact");
    // The replaced worker's pod is gone.
    old.close().await.expect("close old");
    attach_b.close().await;

    let members = listed(creator.members().await.expect("members"));
    let me = members
        .iter()
        .find(|m| m.devices.iter().any(|d| d.this_device))
        .expect("the creator's own entry");
    assert!(me.owner && me.admin, "{me:?}");
    assert_eq!(me.devices[0].node, own);
    let deadline = Instant::now() + WAIT;
    while !nodes(&listed(creator.members().await.expect("members"))).contains(&old_node) {
        assert!(Instant::now() < deadline, "the old node never listed");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    // An invited device is no admin and no issuer.
    assert_eq!(other.members().await.expect("members"), Members::NotAdmin);
    assert_eq!(
        other.unlink_node(&old_node).await.expect("unlink"),
        Unlink::NotIssuer
    );

    assert!(matches!(
        creator.unlink_node(&own).await,
        Err(PrismError::InvalidInput(_))
    ));
    assert!(matches!(
        creator.unlink_node("not-a-key").await,
        Err(PrismError::InvalidInput(_))
    ));
    let stranger = rocky_sdk::IdentityKey::generate()
        .public_key()
        .expect("key")
        .to_hex();
    assert_eq!(
        creator.unlink_node(&stranger).await.expect("unlink"),
        Unlink::UnknownDevice
    );

    assert_eq!(
        creator.unlink_node(&old_node).await.expect("unlink"),
        Unlink::Unlinked
    );
    let after = nodes(&listed(creator.members().await.expect("members")));
    assert!(!after.contains(&old_node), "still a member: {after:?}");
    assert!(after.contains(&own), "{after:?}");

    // A peer list set before the unlink still names the old node: it is
    // skipped, and doesn't keep the list (or the replica's open) from working.
    assert_eq!(
        creator
            .add_peers(vec![old_contact])
            .await
            .expect("a revoked contact is skipped"),
        0
    );

    other.close().await.expect("close other");
    creator.close().await.expect("close creator");
    attach_a.close().await;
    attach_c.close().await;
}
