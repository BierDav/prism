//! An app device (`open_invited`, as `open_provisioned_replica` on Android
//! and macOS calls it) re-enrolled with a different invitation: the new
//! join is staged in `<dir>-invite-stage/replica` and marked `ready` before
//! any rename, so a stop at any step is finished by the next open (the
//! invitation is spent by then), and an unverified attempt is cleared.

use rocky_prism::PrismClient;
use std::path::{Path, PathBuf};

/// One attachment per device, as each device has its own.
async fn network() -> rocky_sdk::Network {
    let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
        .start()
        .await
        .expect("rocky-tcp on loopback");
    rocky_sdk::Network::Borrowed(attachment.transport())
}

fn sibling(dir: &Path, suffix: &str) -> PathBuf {
    PathBuf::from(format!("{}{suffix}", dir.display()))
}

fn leftovers(dir: &Path) -> Vec<String> {
    let name = dir
        .file_name()
        .expect("name")
        .to_string_lossy()
        .into_owned();
    let mut names: Vec<String> = std::fs::read_dir(dir.parent().expect("parent"))
        .expect("ls")
        .filter_map(Result::ok)
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .filter(|n| n.starts_with(&format!("{name}-")))
        .collect();
    names.sort();
    names
}

async fn node_of(dir: &Path) -> String {
    let client = PrismClient::open_or_create(dir.display().to_string(), None)
        .await
        .expect("a replica");
    let node = client.node().await.expect("node");
    client.close().await.expect("close");
    node
}

#[tokio::test(flavor = "multi_thread")]
async fn a_reenrollment_stopped_at_any_step_finishes_from_the_staged_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer_dir = dir.path().join("issuer").display().to_string();
    // 0: staged and marked ready; 1: the old replica moved to the backup;
    // 2: the staged replica moved into place; 3: the backup removed.
    for stopped in 0..=3 {
        let device = dir.path().join(format!("phone-{stopped}"));
        let device_dir = device.display().to_string();
        let issuer = PrismClient::open_or_create(issuer_dir.clone(), Some(network().await))
            .await
            .expect("issuer");
        let first = issuer.invite(Some("david-pixel")).await.expect("invite");
        PrismClient::open_invited(device_dir.clone(), first, Some(network().await))
            .await
            .expect("first enrollment")
            .close()
            .await
            .expect("close");
        let old_node = node_of(&device).await;
        let second = issuer.invite(Some("david-pixel")).await.expect("invite");
        let stage = sibling(&device, "-invite-stage");
        let staged = PrismClient::join_invited(
            &stage.join("replica").display().to_string(),
            &second,
            Some(network().await),
        )
        .await
        .expect("staged join");
        let new_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        assert_ne!(new_node, old_node);
        std::fs::write(stage.join("ready"), "digest").expect("ready");
        let backup = sibling(&device, "-invite-backup");
        if stopped >= 1 {
            std::fs::rename(&device, &backup).expect("old replica to the backup");
        }
        if stopped >= 2 {
            std::fs::rename(stage.join("replica"), &device).expect("staged replica in place");
        }
        if stopped >= 3 {
            std::fs::remove_dir_all(&backup).expect("backup removed");
        }
        // The invitation is spent and the issuer gone: only the staged
        // replica can finish it.
        issuer.close().await.expect("close");

        let reopened = PrismClient::open_invited(device_dir, second, Some(network().await))
            .await
            .unwrap_or_else(|err| panic!("stopped at {stopped}: {err}"));
        assert_eq!(reopened.node().await.expect("node"), new_node);
        reopened.close().await.expect("close");
        assert_eq!(
            leftovers(&device),
            Vec::<String>::new(),
            "stopped at {stopped}"
        );
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn an_unverified_reenrollment_is_cleared_and_leaves_the_old_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer_dir = dir.path().join("issuer").display().to_string();
    let device = dir.path().join("phone");
    let device_dir = device.display().to_string();
    let issuer = PrismClient::open_or_create(issuer_dir.clone(), Some(network().await))
        .await
        .expect("issuer");
    let first = issuer.invite(Some("david-pixel")).await.expect("invite");
    PrismClient::open_invited(device_dir.clone(), first, Some(network().await))
        .await
        .expect("first enrollment")
        .close()
        .await
        .expect("close");
    let old_node = node_of(&device).await;

    // A re-enrollment whose issuer is gone fails, keeps the old replica and
    // leaves nothing behind.
    let unreachable = issuer.invite(Some("david-pixel")).await.expect("invite");
    issuer.close().await.expect("close");
    PrismClient::open_invited(device_dir.clone(), unreachable, Some(network().await))
        .await
        .err()
        .expect("the issuer is unreachable");
    assert_eq!(leftovers(&device), Vec::<String>::new());
    assert_eq!(node_of(&device).await, old_node);

    // What a killed attempt leaves (staging without its `ready` marker) is
    // cleared by the next open, which re-enrolls under the same fixed name.
    let stage = sibling(&device, "-invite-stage");
    std::fs::create_dir_all(stage.join("replica")).expect("stage");
    std::fs::write(stage.join("replica").join("rocky.sqlite"), "partial").expect("partial");
    let issuer = PrismClient::open_or_create(issuer_dir, Some(network().await))
        .await
        .expect("issuer back");
    let fresh = issuer.invite(Some("david-pixel")).await.expect("invite");
    let reenrolled = PrismClient::open_invited(device_dir, fresh.clone(), Some(network().await))
        .await
        .expect("re-enrolled");
    let new_node = reenrolled.node().await.expect("node");
    reenrolled.close().await.expect("close");
    assert_ne!(new_node, old_node);
    assert!(rocky_prism::enroll::matches_invitation(&device, &fresh).expect("digest"));
    assert_eq!(leftovers(&device), Vec::<String>::new());
    issuer.close().await.expect("close");
}
