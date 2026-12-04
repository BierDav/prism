//! A first join cut short after Rocky wrote its bootstrap SQLite files but
//! before it published its own join intent (`identity.join.json`): Rocky
//! then reports `NoDatabase`, and Prism must still recognise the directory
//! as a join to retry in place, not as a replica.

use rocky_prism::{PrismClient, PrismError};

fn entries(dir: &std::path::Path) -> Vec<String> {
    let mut names: Vec<String> = std::fs::read_dir(dir)
        .expect("ls")
        .filter_map(Result::ok)
        .map(|e| e.file_name().to_string_lossy().into_owned())
        .collect();
    names.sort();
    names
}

#[tokio::test(flavor = "multi_thread")]
async fn a_first_join_cut_short_before_rockys_join_intent_is_retried_in_place() {
    let dir = tempfile::tempdir().expect("tempdir");
    // One attachment per device, as each device has its own.
    async fn network() -> rocky_sdk::Network {
        let attachment = rocky_tcp::Options::new(([127, 0, 0, 1], 0).into())
            .start()
            .await
            .expect("rocky-tcp on loopback");
        rocky_sdk::Network::Borrowed(attachment.transport())
    }
    let issuer_dir = dir.path().join("issuer").display().to_string();
    let issuer = PrismClient::open_or_create(issuer_dir.clone(), Some(network().await))
        .await
        .expect("issuer");
    let unreachable = issuer.invite(Some("prism-worker-1")).await.expect("invite");
    issuer.close().await.expect("close");

    // The issuer is gone, so this join stops after Rocky bootstrapped the
    // directory. Without its join intent, that is what a stop right before
    // Rocky publishes it leaves.
    let joiner = dir.path().join("joiner");
    let joiner_dir = joiner.display().to_string();
    PrismClient::join_invited(&joiner_dir, &unreachable, Some(network().await))
        .await
        .err()
        .expect("the issuer is unreachable");
    std::fs::remove_file(joiner.join("identity.join.json")).expect("before Rocky's intent");
    let left = entries(&joiner);
    assert!(
        left.iter().any(|name| name == "rocky.sqlite"),
        "Rocky's bootstrap files: {left:?}"
    );
    assert!(!rocky_prism::enroll::joined_by_invitation(&joiner));

    // Opening it is no storage failure but an unfinished join...
    let opened = PrismClient::open_or_create(joiner_dir.clone(), None).await;
    assert!(
        matches!(opened, Err(PrismError::JoinUnfinished(_))),
        "{:?}",
        opened.err()
    );
    assert_eq!(entries(&joiner), left, "nothing is cleared");

    // ... which a new invitation finishes in place.
    let issuer = PrismClient::open_or_create(issuer_dir, Some(network().await))
        .await
        .expect("issuer back");
    let invitation = issuer.invite(Some("prism-worker-1")).await.expect("invite");
    let joined = PrismClient::join_invited(&joiner_dir, &invitation, Some(network().await))
        .await
        .expect("retried in place");
    assert!(rocky_prism::enroll::matches_invitation(&joiner, &invitation).expect("digest"));
    joined.close().await.expect("close");
    PrismClient::open_or_create(joiner_dir, None)
        .await
        .expect("reopens as a replica")
        .close()
        .await
        .expect("close");
    issuer.close().await.expect("close");
}
