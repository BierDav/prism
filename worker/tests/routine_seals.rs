//! `seal_routinely` holds for every replica a process opens, so its test has
//! a process of its own.

use rocky_prism::{Members, PrismClient, seal_routinely};
use rocky_sdk::Network;
use std::{
    net::SocketAddr,
    path::Path,
    time::{Duration, Instant},
};

/// More than the 128 replayed transactions after which an admin seals, plus
/// the 32 Rocky adds for a linked admin.
const WRITES: usize = 200;
const NOW: i64 = 1_795_255_300;

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

async fn wait_until<F, Fut>(what: &str, mut done: F)
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    let deadline = Instant::now() + Duration::from_secs(90);
    while !done().await {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

/// The depth of the newest seal a replica followed.
fn depth(replica: &Path) -> i64 {
    let db = rusqlite::Connection::open_with_flags(
        replica.join("rocky.sqlite"),
        rusqlite::OpenFlags::SQLITE_OPEN_READ_ONLY,
    )
    .expect("open the replica's file");
    db.busy_timeout(Duration::from_secs(10)).expect("timeout");
    db.query_row(
        "SELECT coalesce(max(depth), 0) FROM secure_seal_bounds",
        [],
        |r| r.get(0),
    )
    .expect("depth")
}

async fn write(client: &PrismClient, other: &PrismClient, round: &str, writes: usize) {
    for i in 0..writes {
        if let Err(err) = client.set_setting(&format!("{round}.{i}"), "1", NOW).await {
            panic!("write {i} of {round}: {err}");
        }
    }
    let last = format!("{round}.{}", writes - 1);
    wait_until("the other admin has the writes", || async {
        matches!(other.get_setting(&last).await, Ok(Some(_)))
    })
    .await;
    // A few sync passes: routine seals are made there.
    tokio::time::sleep(Duration::from_secs(5)).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn an_admin_leaves_routine_seals_to_the_other() {
    let dir = tempfile::tempdir().expect("tempdir");
    let (one, two) = (dir.path().join("one"), dir.path().join("two"));
    let (a, b) = (loopback().await, loopback().await);
    let open = |path: &Path, link: &rocky_tcp::Attachment| {
        PrismClient::open_or_create(
            path.display().to_string(),
            Some(Network::Borrowed(link.transport())),
        )
    };

    seal_routinely(false);
    let first = open(&one, &a).await.expect("create");
    let (second, _) = PrismClient::open_invited_with_peers(
        two.display().to_string(),
        first.invite(Some("prism-host-two")).await.expect("invite"),
        Some(Network::Borrowed(b.transport())),
        vec![first.contact().await.expect("contact")],
    )
    .await
    .expect("join");
    let root = std::fs::read_to_string(one.join("prism-root.key")).expect("root key");
    let person = second.admin_status().await.expect("status").person;
    wait_until("the first lists the second", || async {
        matches!(first.members().await, Ok(Members::Listed(m)) if m.len() == 2)
    })
    .await;
    first.make_admins(&[person], &root).await.expect("promote");
    wait_until("the second is an admin", || async {
        second.admin_status().await.is_ok_and(|s| s.admin)
    })
    .await;
    // The promotion itself is a member change, which Rocky may seal for.
    write(&first, &second, "settle", 5).await;

    let before = depth(&one);
    write(&first, &second, "off", WRITES).await;
    assert_eq!(depth(&one), before, "neither admin seals routinely");

    first.close().await.expect("close");
    second.close().await.expect("close");
    // One seals, the other follows it. Two that seal can lose to each other.
    seal_routinely(true);
    let first = open(&one, &a).await.expect("reopen");
    seal_routinely(false);
    let second = open(&two, &b).await.expect("reopen");
    write(&first, &second, "on", WRITES).await;
    wait_until("the one that seals did", || async { depth(&one) > before }).await;
    wait_until("the other follows its seal", || async {
        depth(&two) >= depth(&one)
    })
    .await;
}
