//! Digest files a stop (or an older Prism writing them in place) left empty
//! or cut short: the invitation digest, the join intent, and a staged
//! re-enrollment's `joining` and `ready` markers. Each is unknown, never a
//! match or a valid marker, and the app takes the path that spends no
//! invitation and deletes no replica.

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

/// An empty and a cut-short copy of `digest`.
fn damaged(digest: &str) -> [(&'static str, String); 2] {
    [
        ("empty", String::new()),
        ("cut short", digest[..20].to_owned()),
    ]
}

async fn issuer(dir: &Path) -> PrismClient {
    PrismClient::open_or_create(
        dir.join("issuer").display().to_string(),
        Some(network().await),
    )
    .await
    .expect("issuer")
}

/// A device enrolled with a fresh invitation; its node.
async fn enrolled(issuer: &PrismClient, device: &Path) -> (String, String) {
    let invitation = issuer.invite(Some("david-pixel")).await.expect("invite");
    let client = PrismClient::open_invited(
        device.display().to_string(),
        invitation.clone(),
        Some(network().await),
    )
    .await
    .expect("enrolled");
    let node = client.node().await.expect("node");
    client.close().await.expect("close");
    (invitation, node)
}

async fn opens_as(device: &Path, invitation: &str, node: &str, what: &str) {
    let client = PrismClient::open_invited(
        device.display().to_string(),
        invitation.to_owned(),
        Some(network().await),
    )
    .await
    .unwrap_or_else(|err| panic!("{what}: {err}"));
    assert_eq!(client.node().await.expect("node"), node, "{what}");
    client.close().await.expect("close");
}

/// Review 7, finding 1: an installed replica with no invitation digest and
/// no join intent, as an older Prism left it when it stopped between Rocky's
/// join and writing the digest. Rocky opens it, so it opens in place with
/// its spent invitation (and with any other), never re-enrolled on a guess;
/// nothing is staged and nothing is guessed into a digest.
#[tokio::test(flavor = "multi_thread")]
async fn a_replica_without_any_digest_opens_in_place() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    let device = dir.path().join("phone");
    let (invitation, node) = enrolled(&issuer, &device).await;
    std::fs::remove_file(device.join("prism-invitation.sha256")).expect("no digest");
    assert!(!device.join("prism-joining").exists());
    let other = issuer.invite(Some("david-pixel")).await.expect("invite");
    for (what, presented) in [("its invitation", &invitation), ("another", &other)] {
        for open in 0..2 {
            opens_as(&device, presented, &node, &format!("{what}, open {open}")).await;
        }
        assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
        assert!(
            !rocky_prism::enroll::joined_by_invitation(&device),
            "{what}: nothing guessed"
        );
    }
    issuer.close().await.expect("close");
}

/// The installed replica's digest empty or cut short: the replica opens in
/// place with its spent invitation, never re-enrolled. With its whole join
/// intent still there (a stop while the digest was written), the digest is
/// restored from it.
#[tokio::test(flavor = "multi_thread")]
async fn a_damaged_invitation_digest_keeps_the_replica_opening() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    for with_intent in [false, true] {
        for case in 0..2 {
            let device = dir.path().join(format!("phone-{with_intent}-{case}"));
            let (invitation, node) = enrolled(&issuer, &device).await;
            let digest = rocky_prism::sha256_hex(&invitation);
            let (what, contents) = damaged(&digest)[case].clone();
            let what = format!("{what}, join intent {with_intent}");
            std::fs::write(device.join("prism-invitation.sha256"), contents).expect("damage");
            if with_intent {
                std::fs::write(device.join("prism-joining"), &digest).expect("intent");
            }
            for open in 0..2 {
                opens_as(&device, &invitation, &node, &format!("{what}, open {open}")).await;
            }
            assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
            assert_eq!(
                rocky_prism::enroll::matches_invitation(&device, &invitation).expect("digest"),
                with_intent,
                "{what}: restored only from a whole join intent"
            );
        }
    }
    issuer.close().await.expect("close");
}

/// The join intent's digest empty or cut short, the invitation digest never
/// written: the intent is never promoted as a digest, and the replica keeps
/// opening in place with its spent invitation.
#[tokio::test(flavor = "multi_thread")]
async fn a_damaged_join_intent_keeps_the_replica_opening() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    for case in 0..2 {
        let device = dir.path().join(format!("phone-{case}"));
        let (invitation, node) = enrolled(&issuer, &device).await;
        let (what, contents) = damaged(&rocky_prism::sha256_hex(&invitation))[case].clone();
        std::fs::remove_file(device.join("prism-invitation.sha256")).expect("no digest");
        std::fs::write(device.join("prism-joining"), contents).expect("damage");
        for open in 0..2 {
            opens_as(&device, &invitation, &node, &format!("{what}, open {open}")).await;
        }
        assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
        assert!(
            !rocky_prism::enroll::joined_by_invitation(&device),
            "{what}: nothing guessed"
        );
    }
    issuer.close().await.expect("close");
}

/// A re-enrollment staged and joined (the invitation spent) whose `joining`
/// marker is empty or cut short: the staged replica's own digest names the
/// invitation, so it is resumed and swapped in, never cleared.
#[tokio::test(flavor = "multi_thread")]
async fn a_damaged_joining_marker_resumes_the_staged_join() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    for case in 0..2 {
        let device = dir.path().join(format!("phone-{case}"));
        enrolled(&issuer, &device).await;
        let second = issuer.invite(Some("david-pixel")).await.expect("invite");
        let stage = sibling(&device, "-invite-stage");
        let staged = PrismClient::join_invited(
            &stage.join("replica").display().to_string(),
            &second,
            Some(network().await),
        )
        .await
        .expect("staged join spends the invitation");
        let new_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        let (what, contents) = damaged(&rocky_prism::sha256_hex(&second))[case].clone();
        std::fs::write(stage.join("joining"), contents).expect("damage");
        opens_as(&device, &second, &new_node, what).await;
        assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
    }
    issuer.close().await.expect("close");
}

/// A staged re-enrollment whose `ready` marker is empty or cut short (its
/// `joining` marker whole): it is no other invitation's, so the staged join
/// is reopened, marked ready again and swapped in.
#[tokio::test(flavor = "multi_thread")]
async fn a_damaged_ready_marker_finishes_the_staged_join() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    for case in 0..2 {
        let device = dir.path().join(format!("phone-{case}"));
        enrolled(&issuer, &device).await;
        let second = issuer.invite(Some("david-pixel")).await.expect("invite");
        let digest = rocky_prism::sha256_hex(&second);
        let stage = sibling(&device, "-invite-stage");
        std::fs::create_dir_all(&stage).expect("stage");
        std::fs::write(stage.join("joining"), &digest).expect("joining");
        let staged = PrismClient::join_invited(
            &stage.join("replica").display().to_string(),
            &second,
            Some(network().await),
        )
        .await
        .expect("staged join spends the invitation");
        let new_node = staged.node().await.expect("node");
        staged.close().await.expect("close");
        let (what, contents) = damaged(&digest)[case].clone();
        std::fs::write(stage.join("ready"), contents).expect("damage");
        opens_as(&device, &second, &new_node, what).await;
        assert_eq!(leftovers(&device), Vec::<String>::new(), "{what}");
    }
    issuer.close().await.expect("close");
}

/// A backup whose digest is empty or cut short is never taken for the
/// presented invitation's: it isn't moved back, and nothing is deleted.
#[tokio::test(flavor = "multi_thread")]
async fn a_damaged_backup_digest_is_never_restored_or_deleted() {
    let dir = tempfile::tempdir().expect("tempdir");
    let issuer = issuer(dir.path()).await;
    for case in 0..2 {
        let device = dir.path().join(format!("phone-{case}"));
        let (first, _) = enrolled(&issuer, &device).await;
        let second = issuer.invite(Some("david-pixel")).await.expect("invite");
        let stage = sibling(&device, "-invite-stage");
        let staged = PrismClient::join_invited(
            &stage.join("replica").display().to_string(),
            &second,
            Some(network().await),
        )
        .await
        .expect("staged join");
        staged.close().await.expect("close");
        std::fs::write(stage.join("ready"), rocky_prism::sha256_hex(&second)).expect("ready");
        let backup = sibling(&device, "-invite-backup");
        std::fs::rename(&device, &backup).expect("old replica to the backup");
        let (what, contents) = damaged(&rocky_prism::sha256_hex(&first))[case].clone();
        std::fs::write(backup.join("prism-invitation.sha256"), contents).expect("damage");
        // The first invitation is spent: with its replica's digest unknown,
        // the backup can't be told to be its, and the open fails.
        let _ = PrismClient::open_invited(
            device.display().to_string(),
            first.clone(),
            Some(network().await),
        )
        .await
        .map(|_| ())
        .err()
        .unwrap_or_else(|| panic!("{what}: the backup is not restored"));
        assert!(backup.join("rocky.sqlite").is_file(), "{what}: backup kept");
        assert!(
            stage.join("replica").join("rocky.sqlite").is_file(),
            "{what}"
        );
    }
    issuer.close().await.expect("close");
}
