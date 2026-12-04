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
        std::fs::write(stage.join("ready"), rocky_prism::sha256_hex(&second)).expect("ready");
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
async fn a_failed_reenrollment_keeps_its_staging_until_another_invitation_clears_it() {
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

    // A re-enrollment whose issuer is gone fails and keeps the old replica.
    // Its staging stays, recording its invitation: Rocky may have spent it.
    let unreachable = issuer.invite(Some("david-pixel")).await.expect("invite");
    issuer.close().await.expect("close");
    PrismClient::open_invited(
        device_dir.clone(),
        unreachable.clone(),
        Some(network().await),
    )
    .await
    .err()
    .expect("the issuer is unreachable");
    assert_eq!(leftovers(&device), ["phone-invite-stage"]);
    let stage = sibling(&device, "-invite-stage");
    assert_eq!(
        std::fs::read_to_string(stage.join("joining"))
            .expect("joining")
            .trim(),
        rocky_prism::sha256_hex(&unreachable)
    );
    assert_eq!(node_of(&device).await, old_node);

    // Another invitation spent nothing of that one: the next open clears it
    // (a killed attempt's partial files included) and re-enrolls under the
    // same fixed name.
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

/// Review 5, finding 3: a re-enrollment killed after Rocky spent the
/// invitation in the staged join (finished, or finished without its digest)
/// but before `ready` resumes that staged join on the next open; the issuer
/// is still there and would refuse the spent invitation.
#[tokio::test(flavor = "multi_thread")]
async fn a_reenrollment_cut_short_after_its_join_resumes_the_staged_join() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = PrismClient::open_or_create(
        dir.path().join("issuer").display().to_string(),
        Some(network().await),
    )
    .await
    .expect("issuer");
    for (case, digest_written) in [true, false].into_iter().enumerate() {
        let device = dir.path().join(format!("phone-{case}"));
        let device_dir = device.display().to_string();
        let first = issuer.invite(Some("david-pixel")).await.expect("invite");
        PrismClient::open_invited(device_dir.clone(), first, Some(network().await))
            .await
            .expect("first enrollment")
            .close()
            .await
            .expect("close");
        let second = issuer.invite(Some("david-pixel")).await.expect("invite");
        let stage = sibling(&device, "-invite-stage");
        std::fs::create_dir_all(&stage).expect("stage");
        std::fs::write(stage.join("joining"), rocky_prism::sha256_hex(&second)).expect("joining");
        let replica = stage.join("replica");
        let staged = PrismClient::join_invited(
            &replica.display().to_string(),
            &second,
            Some(network().await),
        )
        .await
        .expect("staged join spends the invitation");
        let new_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        if !digest_written {
            // Stopped right after Rocky's join, before Prism's digest.
            std::fs::remove_file(replica.join("prism-invitation.sha256")).expect("no digest");
            std::fs::write(
                replica.join("prism-joining"),
                rocky_prism::sha256_hex(&second),
            )
            .expect("intent");
        }
        let reopened = PrismClient::open_invited(device_dir, second, Some(network().await))
            .await
            .unwrap_or_else(|err| panic!("digest written {digest_written}: {err}"));
        assert_eq!(reopened.node().await.expect("node"), new_node);
        reopened.close().await.expect("close");
        assert_eq!(leftovers(&device), Vec::<String>::new());
    }
    issuer.close().await.expect("close");
}

/// Review 5, nit 6: going back to the old invitation while a swap to a new
/// one stopped halfway puts the old replica back and deletes nothing; the
/// new invitation still finishes its swap afterwards.
#[tokio::test(flavor = "multi_thread")]
async fn going_back_to_the_old_invitation_mid_swap_keeps_the_old_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let device = dir.path().join("phone");
    let device_dir = device.display().to_string();
    let issuer = PrismClient::open_or_create(
        dir.path().join("issuer").display().to_string(),
        Some(network().await),
    )
    .await
    .expect("issuer");
    let first = issuer.invite(Some("david-pixel")).await.expect("invite");
    PrismClient::open_invited(device_dir.clone(), first.clone(), Some(network().await))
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
    std::fs::write(stage.join("ready"), rocky_prism::sha256_hex(&second)).expect("ready");
    std::fs::rename(&device, sibling(&device, "-invite-backup"))
        .expect("old replica to the backup");
    issuer.close().await.expect("close");

    let old = PrismClient::open_invited(device_dir.clone(), first, Some(network().await))
        .await
        .expect("the old replica is back");
    assert_eq!(old.node().await.expect("node"), old_node);
    old.close().await.expect("close");
    assert_eq!(
        leftovers(&device),
        ["phone-invite-stage"],
        "nothing deleted"
    );
    assert_eq!(node_of(&stage.join("replica")).await, new_node);

    let new = PrismClient::open_invited(device_dir, second, Some(network().await))
        .await
        .expect("the new invitation finishes its swap");
    assert_eq!(new.node().await.expect("node"), new_node);
    new.close().await.expect("close");
    assert_eq!(leftovers(&device), Vec::<String>::new());
}

/// Round 5, late finding 2: the swap finished (the new replica in place)
/// and a stop cut its cleanup short, leaving the backup and part of the
/// staging. The installed replica is checked first: it opens with its spent
/// invitation and the issuer gone, and the leftovers go without a join.
#[tokio::test(flavor = "multi_thread")]
async fn a_cleanup_cut_short_after_the_swap_opens_the_installed_replica() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer_dir = dir.path().join("issuer").display().to_string();
    // What the staging still holds when the stop came: `remove_dir_all`
    // removes its entries in no set order.
    let cases: [(&str, bool, bool, bool); 5] = [
        ("joining only", true, false, false),
        ("ready only", false, true, false),
        ("both markers", true, true, false),
        ("nothing", false, false, false),
        ("joining and an empty replica directory", true, false, true),
    ];
    for (case, (what, joining, ready, empty_replica)) in cases.into_iter().enumerate() {
        let device = dir.path().join(format!("phone-{case}"));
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
        // The swap: the old replica to the backup, the staged one in place.
        let backup = sibling(&device, "-invite-backup");
        std::fs::rename(&device, &backup).expect("old replica to the backup");
        std::fs::rename(stage.join("replica"), &device).expect("staged replica in place");
        let digest = rocky_prism::sha256_hex(&second);
        if joining {
            std::fs::write(stage.join("joining"), &digest).expect("joining");
        }
        if ready {
            std::fs::write(stage.join("ready"), &digest).expect("ready");
        }
        if empty_replica {
            std::fs::create_dir(stage.join("replica")).expect("empty replica directory");
        }
        issuer.close().await.expect("close");

        let reopened = PrismClient::open_invited(device_dir, second, Some(network().await))
            .await
            .unwrap_or_else(|err| panic!("{what}: {err}"));
        assert_eq!(reopened.node().await.expect("node"), new_node, "{what}");
        reopened.close().await.expect("close");
        assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
    }
}
