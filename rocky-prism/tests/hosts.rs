//! The `prism host` mesh's replica side: every worker pod and every host
//! becomes a Rocky admin with the root key, and requests for a registered
//! host are written already claimed by it.

use rocky_prism::{
    HostEntry, Members, PrismClient, PrismError, PromotionOutcome, RequestTable, host_claim,
};
use rocky_sdk::{IdentityProvider, Network};
use std::{
    net::SocketAddr,
    path::Path,
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(90);
const NOW: i64 = 1_795_255_300;

async fn loopback() -> rocky_tcp::Attachment {
    rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .start()
        .await
        .expect("rocky-tcp on loopback")
}

async fn join(
    dir: &Path,
    inviter: &PrismClient,
    label: &str,
    attachment: &rocky_tcp::Attachment,
) -> PrismClient {
    let invitation = inviter.invite(Some(label)).await.expect("invite");
    let contact = inviter.contact().await.expect("contact");
    let (client, _) = PrismClient::open_invited_with_peers(
        dir.display().to_string(),
        invitation,
        Some(Network::Borrowed(attachment.transport())),
        vec![contact],
    )
    .await
    .expect("join");
    client
}

async fn wait_until<F, Fut>(what: &str, mut done: F)
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = bool>,
{
    let deadline = Instant::now() + WAIT;
    while !done().await {
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn the_root_holder_makes_every_pod_and_host_an_admin() {
    let dir = tempfile::tempdir().expect("tempdir");
    let (a, b, c, d) = (
        loopback().await,
        loopback().await,
        loopback().await,
        loopback().await,
    );
    // Pod 0 created the database: its directory holds the root key.
    let pod0 = PrismClient::open_or_create(
        dir.path().join("pod0").display().to_string(),
        Some(Network::Borrowed(a.transport())),
    )
    .await
    .expect("create");
    let root = std::fs::read_to_string(dir.path().join("pod0").join("prism-root.key"))
        .expect("the creator keeps the root key");
    let pod1 = join(&dir.path().join("pod1"), &pod0, "prism-worker-1", &b).await;
    let host = join(&dir.path().join("host"), &pod0, "prism-host-david-mb", &c).await;
    pod0.add_peers(vec![
        pod1.contact().await.expect("contact"),
        host.contact().await.expect("contact"),
    ])
    .await
    .expect("peers");

    let creator = pod0.admin_status().await.expect("status");
    assert!(creator.admin && creator.owner, "{creator:?}");
    let host_status = host.admin_status().await.expect("status");
    assert!(!host_status.admin, "an invited device starts as no admin");
    assert_eq!(host.members().await.expect("members"), Members::NotAdmin);
    let pod1_person = pod1.admin_status().await.expect("status").person;

    // Only an admin asks, even with the root key.
    assert!(matches!(
        host.make_admins(std::slice::from_ref(&host_status.person), &root)
            .await,
        Err(PrismError::InvalidInput(_))
    ));
    // A text that is no root key is refused without being repeated.
    let err = pod0
        .make_admins(std::slice::from_ref(&pod1_person), "not a root key")
        .await
        .expect_err("refused");
    assert!(!err.to_string().contains("not a root key"), "{err}");

    // Wait until pod 0 lists both new members (they joined through it).
    wait_until("pod 0 lists the new members", || async {
        match pod0.members().await {
            Ok(Members::Listed(m)) => m.len() == 3,
            _ => false,
        }
    })
    .await;
    // Another database's root key signs nothing here.
    let wrong = rocky_sdk::RootKey::generate().phrase();
    let refused = pod0
        .make_admins(std::slice::from_ref(&pod1_person), &wrong)
        .await
        .expect("asked");
    assert!(
        matches!(refused[0].outcome, PromotionOutcome::Refused(_)),
        "{refused:?}"
    );

    let stranger = rocky_sdk::RootKey::generate()
        .identity()
        .public_key()
        .map(|k| k.to_hex())
        .unwrap_or_default();
    let done = pod0
        .make_admins(
            &[
                pod1_person.clone(),
                host_status.person.clone(),
                stranger,
                creator.person.clone(),
            ],
            &root,
        )
        .await
        .expect("promote");
    let outcomes: Vec<_> = done.iter().map(|p| p.outcome.clone()).collect();
    assert_eq!(
        outcomes,
        [
            PromotionOutcome::Promoted,
            PromotionOutcome::Promoted,
            PromotionOutcome::UnknownPerson,
            PromotionOutcome::AlreadyAdmin,
        ]
    );
    // Promoting again changes nothing.
    let again = pod0
        .make_admins(std::slice::from_ref(&pod1_person), &root)
        .await
        .expect("again");
    assert_eq!(again[0].outcome, PromotionOutcome::AlreadyAdmin);

    // The grant replicates: the host is an admin on its own replica, lists
    // the members, and can promote the next host itself with the root key.
    wait_until("the host learns it is an admin", || async {
        host.admin_status().await.is_ok_and(|s| s.admin)
    })
    .await;
    assert!(matches!(
        host.members().await.expect("members"),
        Members::Listed(_)
    ));
    let next = join(&dir.path().join("next"), &host, "prism-host-david-tp", &d).await;
    let next_person = next.admin_status().await.expect("status").person;
    wait_until("the host lists the next host", || async {
        matches!(host.members().await, Ok(Members::Listed(m)) if m.iter().any(|m| m.person == next_person))
    })
    .await;
    let by_host = host
        .make_admins(std::slice::from_ref(&next_person), &root)
        .await
        .expect("promote");
    assert_eq!(by_host[0].outcome, PromotionOutcome::Promoted);
    wait_until("the next host learns it is an admin", || async {
        next.admin_status().await.is_ok_and(|s| s.admin)
    })
    .await;

    for client in [next, host, pod1, pod0] {
        client.close().await.expect("close");
    }
    for attachment in [a, b, c, d] {
        attachment.close().await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn requests_for_a_registered_host_are_written_claimed_by_it() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attachment = loopback().await;
    let client = PrismClient::open_or_create(
        dir.path().display().to_string(),
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open");
    let contact = client.contact().await.expect("contact");
    let node = client.node().await.expect("node");

    // Before the host registers, a request for it is the leader's.
    client
        .request_agent("r0", "do", "david-mb", "x", "", "", "david-pixel", NOW)
        .await
        .expect("request");
    let unclaimed = client
        .request_outcome(RequestTable::AgentRequests, "r0")
        .await
        .expect("read")
        .expect("r0");
    assert_eq!(unclaimed.claimed_by, None);

    let entry = HostEntry {
        machine: "david-mb".into(),
        aliases: vec!["mb".into()],
        contact: contact.clone(),
        node: node.clone(),
        registered_at: NOW,
    };
    client.register_host(&entry, NOW).await.expect("register");
    let bad = HostEntry {
        machine: "David MB".into(),
        ..entry.clone()
    };
    assert!(client.register_host(&bad, NOW).await.is_err());
    // A restart with the same contact writes nothing.
    let before = client.list_settings().await.expect("settings");
    client
        .register_host(
            &HostEntry {
                registered_at: NOW + 60,
                ..entry.clone()
            },
            NOW + 60,
        )
        .await
        .expect("again");
    assert_eq!(client.list_settings().await.expect("settings"), before);
    assert_eq!(
        client.hosts().await.expect("hosts"),
        std::slice::from_ref(&entry)
    );
    // Its own contact is no peer of its own.
    assert!(client.mesh_contacts().await.expect("mesh").is_empty());

    for (id, target) in [("r1", "@David-MB"), ("r2", "mb")] {
        client
            .request_agent(id, "do", target, "x", "", "", "david-pixel", NOW)
            .await
            .expect("request");
        let row = client
            .request_outcome(RequestTable::AgentRequests, id)
            .await
            .expect("read")
            .expect("row");
        assert_eq!(row.claimed_by.as_deref(), Some("host:david-mb"), "{id}");
    }
    for (id, target, project) in [
        ("r3", "david-mm", ""),
        ("r4", "auto", ""),
        ("r5", "", ""),
        // The host can't pick a project: the leader does.
        ("r6", "david-mb", "auto"),
    ] {
        client
            .request_agent(id, "do", target, "x", "", project, "david-pixel", NOW)
            .await
            .expect("request");
    }
    // Neither the leader nor a device ever takes a host's request, however
    // old its claim.
    let claimable: Vec<String> = client
        .claimable_agent_requests(i64::MAX)
        .await
        .expect("claimable")
        .into_iter()
        .map(|r| r.request_id)
        .collect();
    assert_eq!(claimable, ["r0", "r3", "r4", "r5", "r6"]);
    for claimer in ["prism-worker-0", "device:david-pixel"] {
        assert!(
            !client
                .claim_agent_request("r1", claimer, NOW + 9_999, i64::MAX)
                .await
                .expect("claim"),
            "{claimer}"
        );
    }
    let held: Vec<String> = client
        .held_requests(RequestTable::AgentRequests, &host_claim("david-mb"))
        .await
        .expect("held")
        .into_iter()
        .map(|h| h.request_id)
        .collect();
    assert_eq!(held, ["r1", "r2"]);

    // Follow-ups and stops go to the host whose T3 runs the agent.
    client
        .save_agent(&rocky_prism::AgentRow {
            thread_id: "t-mb".into(),
            target: "david-mb".into(),
            client: "david-mb".into(),
            host: "david-mb".into(),
            state: "active".into(),
            ..Default::default()
        })
        .await
        .expect("agent");
    client
        .save_agent(&rocky_prism::AgentRow {
            thread_id: "t-cluster".into(),
            target: "cluster".into(),
            client: "david-server".into(),
            host: "david-server".into(),
            state: "active".into(),
            ..Default::default()
        })
        .await
        .expect("agent");
    client
        .request_agent_message("m1", "t-mb", "go on", "david-pixel", NOW)
        .await
        .expect("message");
    client
        .request_agent_stop("m2", "t-mb", "david-pixel", NOW)
        .await
        .expect("stop");
    client
        .request_agent_message("m3", "t-cluster", "go on", "david-pixel", NOW)
        .await
        .expect("message");
    let held: Vec<String> = client
        .held_requests(RequestTable::AgentMessages, &host_claim("david-mb"))
        .await
        .expect("held")
        .into_iter()
        .map(|h| h.request_id)
        .collect();
    assert_eq!(held, ["m1", "m2"]);
    let claimable: Vec<String> = client
        .claimable_agent_messages(i64::MAX)
        .await
        .expect("claimable")
        .into_iter()
        .map(|r| r.request_id)
        .collect();
    assert_eq!(claimable, ["m3"]);

    // The host finishes its own; the row is done everywhere.
    client
        .finish_agent_request("r1", "host:david-mb", NOW + 5, "t1", "link", "")
        .await
        .expect("finish");
    let done = client
        .request_outcome(RequestTable::AgentRequests, "r1")
        .await
        .expect("read")
        .expect("r1");
    assert_eq!(done.done_at, Some(NOW + 5));
    assert_eq!(done.thread_id, "t1");

    client.close().await.expect("close");
    attachment.close().await;
}
