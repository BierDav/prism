//! The replicated mesh-leader switch: one record names the leader, its epoch
//! and the one previous leader that must acknowledge the handoff.

use rocky_prism::{MESH_LEADER_LEASE, MESH_LEADER_SETTING, PrismClient};

async fn open(dir: &tempfile::TempDir) -> PrismClient {
    PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open")
}

#[tokio::test]
async fn only_the_previous_leader_acknowledges_a_switch() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = open(&dir).await;
    let start = client.mesh_leader_state().await.expect("state");
    assert_eq!(start.leader, MESH_LEADER_LEASE);
    assert_eq!(start.epoch, 0);
    assert!(start.epoch_acked());

    // lease -> host-a: the Lease holder acks, host-a doesn't.
    let s = client
        .set_mesh_leader("host-a", false, 1000)
        .await
        .expect("switch");
    assert_eq!((s.epoch, s.previous.as_deref()), (1, Some("lease")));
    assert!(!s.epoch_acked());
    assert!(s.should_ack(MESH_LEADER_LEASE));
    assert!(!s.should_ack("host-a"));
    client.ack_mesh_idle(1, "lease", 1001).await.expect("ack");

    // host-a -> host-b: only host-a acks; the Lease holder must not.
    let s = client
        .set_mesh_leader("host-b", false, 1002)
        .await
        .expect("switch");
    assert_eq!((s.epoch, s.previous.as_deref()), (2, Some("host-a")));
    assert!(!s.epoch_acked());
    assert!(!s.should_ack(MESH_LEADER_LEASE));
    assert!(!s.should_ack("host-b"));
    assert!(s.should_ack("host-a"));

    // host-b -> lease before host-a acked: host-b never started, so host-a
    // stays the one that may still work and must ack.
    let s = client
        .set_mesh_leader(MESH_LEADER_LEASE, false, 1003)
        .await
        .expect("switch");
    assert_eq!((s.epoch, s.previous.as_deref()), (3, Some("host-a")));
    assert!(s.should_ack("host-a"));
    assert!(!s.should_ack("host-b"));
    client.ack_mesh_idle(3, "host-a", 1004).await.expect("ack");
    assert!(
        client
            .mesh_leader_state()
            .await
            .expect("state")
            .epoch_acked()
    );
}

#[tokio::test]
async fn naming_the_current_leader_is_a_no_op_and_force_acks() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = open(&dir).await;
    let s = client
        .set_mesh_leader(MESH_LEADER_LEASE, false, 1000)
        .await
        .expect("same");
    assert_eq!((s.epoch, s.previous.as_deref()), (0, None));
    assert!(s.epoch_acked());

    let s = client
        .set_mesh_leader("host-a", false, 1001)
        .await
        .expect("switch");
    assert_eq!(s.epoch, 1);
    // Naming host-a again neither bumps the epoch nor names it previous
    // (which would leave nobody to ack).
    let again = client
        .set_mesh_leader("host-a", false, 1002)
        .await
        .expect("same");
    assert_eq!(again, s);
    // Force on the same leader acks the stuck epoch without a bump.
    let forced = client
        .set_mesh_leader("host-a", true, 1003)
        .await
        .expect("force");
    assert_eq!(forced.epoch, 1);
    assert!(forced.epoch_acked());

    // A switch back to the leader that may still be working needs no ack.
    let s = client
        .set_mesh_leader("host-b", false, 1004)
        .await
        .expect("switch");
    let back = client
        .set_mesh_leader("host-a", false, 1005)
        .await
        .expect("back");
    assert_eq!(back.epoch, s.epoch + 1);
    assert_eq!(back.previous.as_deref(), Some("host-a"));
    assert!(back.epoch_acked());
}

#[tokio::test]
async fn an_unreadable_switch_fails_closed() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = open(&dir).await;
    client
        .set_setting(MESH_LEADER_SETTING, "host-a", 1000)
        .await
        .expect("corrupt");
    assert!(client.mesh_leader_state().await.is_err());
    assert!(client.set_mesh_leader("host-b", true, 1001).await.is_err());
}
