//! The `prism host` mesh's replica side: every worker pod and every host
//! becomes a Rocky admin with the root key, and requests for a registered
//! host are written already claimed by it.

use rocky_prism::{
    HOST_TABLES, HostEntry, Members, PrismClient, PrismError, PromotionOutcome, RequestTable,
    host_claim,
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
    let (a, b, c, d, e) = (
        loopback().await,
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

    // Demotion, with the same root key: the owner and the asking device
    // stay, a member who isn't an admin is left alone, an admin is demoted.
    wait_until("pod 0 lists the next host as an admin", || async {
        matches!(pod0.members().await, Ok(Members::Listed(m))
            if m.iter().any(|m| m.person == next_person && m.admin))
    })
    .await;
    let other_root = rocky_sdk::RootKey::generate().phrase();
    let refused = pod0
        .revoke_admins(std::slice::from_ref(&next_person), &other_root)
        .await
        .expect("asked");
    assert!(
        matches!(refused[0].outcome, PromotionOutcome::Refused(_)),
        "{refused:?}"
    );
    let stranger_member = join(&dir.path().join("phone"), &pod0, "david-pixel", &e).await;
    let phone_person = stranger_member.admin_status().await.expect("status").person;
    wait_until("pod 0 lists the phone", || async {
        matches!(pod0.members().await, Ok(Members::Listed(m)) if m.iter().any(|m| m.person == phone_person))
    })
    .await;
    let demoted = pod0
        .revoke_admins(
            &[creator.person.clone(), phone_person, next_person.clone()],
            &root,
        )
        .await
        .expect("demote");
    let outcomes: Vec<_> = demoted.iter().map(|p| p.outcome.clone()).collect();
    assert!(
        matches!(outcomes[0], PromotionOutcome::Refused(_)),
        "{outcomes:?}"
    );
    assert_eq!(
        outcomes[1..],
        [PromotionOutcome::NotAdmin, PromotionOutcome::Demoted]
    );
    assert!(
        matches!(pod0.members().await.expect("members"), Members::Listed(m)
        if !m.iter().any(|m| m.person == next_person && m.admin))
    );

    for client in [stranger_member, next, host, pod1, pod0] {
        client.close().await.expect("close");
    }
    for attachment in [a, b, c, d, e] {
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
        health: "http://100.64.0.8:7412/health".into(),
        dns_name: "david-mb.netbird.cloud".into(),
        registered_at: NOW,
        runs_requests: true,
    };
    assert!(client.register_host(&entry, NOW).await.expect("register"));
    let bad = HostEntry {
        machine: "David MB".into(),
        ..entry.clone()
    };
    assert!(client.register_host(&bad, NOW).await.is_err());
    // Registered once, it never writes again while nothing changes: no
    // heartbeat, however much later, and the first registration time stays.
    let before = client.list_settings().await.expect("settings");
    let again = |at: i64| HostEntry {
        registered_at: at,
        ..entry.clone()
    };
    for later in [NOW + 30, NOW + 3600, NOW + 7 * 86_400] {
        assert!(
            !client
                .register_host(&again(later), later)
                .await
                .expect("again")
        );
    }
    assert_eq!(client.list_settings().await.expect("settings"), before);
    assert_eq!(
        client.hosts().await.expect("hosts"),
        std::slice::from_ref(&entry)
    );
    // A change (a new health URL) writes, keeping the registration time.
    let moved = HostEntry {
        health: "http://100.64.0.9:7412/health".into(),
        ..again(NOW + 60)
    };
    assert!(client.register_host(&moved, NOW + 60).await.expect("moved"));
    let now_registered = client.hosts().await.expect("hosts");
    assert_eq!(now_registered[0].registered_at, NOW);
    assert_eq!(now_registered[0].health, moved.health);
    // Registered but never probed by this process: unknown, so nothing is
    // pre-claimed for it yet. Once a probe answers, it is live.
    client
        .request_agent(
            "r00",
            "do",
            "david-mb",
            "x",
            "",
            "",
            "david-pixel",
            NOW + 60,
        )
        .await
        .expect("request");
    assert_eq!(
        client
            .request_outcome(RequestTable::AgentRequests, "r00")
            .await
            .expect("read")
            .expect("r00")
            .claimed_by,
        None
    );
    client.note_host_probe("david-mb", true, NOW + 60);
    // Its own contact is no peer of its own.
    assert!(client.mesh_contacts().await.expect("mesh").is_empty());

    for (id, target) in [("r1", "@David-MB"), ("r2", "mb")] {
        client
            .request_agent(id, "do", target, "x", "", "", "david-pixel", NOW + 60)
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
            .request_agent(id, "do", target, "x", "", project, "david-pixel", NOW + 60)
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
    assert_eq!(claimable, ["r0", "r00", "r3", "r4", "r5", "r6"]);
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
        .request_agent_message("m1", "t-mb", "go on", "david-pixel", NOW + 60)
        .await
        .expect("message");
    client
        .request_agent_stop("m2", "t-mb", "david-pixel", NOW + 60)
        .await
        .expect("stop");
    client
        .request_agent_message("m3", "t-cluster", "go on", "david-pixel", NOW + 60)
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

/// A host that stops (retired, crashed, its data directory replaced) stops
/// getting requests once it hasn't answered this process's probes for
/// [`HOST_STALE_SECS`]; what it holds is taken back for the leader (but not
/// what it acknowledged less than the claim timeout ago), and a device
/// takes over only what the host hasn't acknowledged within the grace, or
/// what a down host holds.
#[tokio::test(flavor = "multi_thread")]
async fn a_stale_host_gets_nothing_and_loses_what_it_holds() {
    use rocky_prism::{HOST_ACK_GRACE_SECS, HOST_STALE_SECS};
    let dir = tempfile::tempdir().expect("tempdir");
    let attachment = loopback().await;
    let client = PrismClient::open_or_create(
        dir.path().display().to_string(),
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open");
    let entry = HostEntry {
        machine: "david-tp".into(),
        contact: client.contact().await.expect("contact"),
        node: client.node().await.expect("node"),
        runs_requests: true,
        ..HostEntry::default()
    };
    client.register_host(&entry, NOW).await.expect("register");
    client.note_host_probe("david-tp", true, NOW);
    let claim = host_claim("david-tp");
    let held = |table| {
        let client = &client;
        let claim = claim.clone();
        async move {
            client
                .held_requests(table, &claim)
                .await
                .expect("held")
                .into_iter()
                .map(|h| (h.request_id.clone(), h.acknowledged()))
                .collect::<Vec<_>>()
        }
    };
    for id in ["r1", "r2", "r3"] {
        client
            .request_agent(id, "do", "david-tp", "x", "", "", "david-pixel", NOW)
            .await
            .expect("request");
    }
    // The host acknowledges r1 as it picks it up; nobody takes that over
    // while it answers its probes, however late. Acknowledged, it isn't
    // run again until the claim timeout has passed.
    assert!(
        client
            .acknowledge_held(
                RequestTable::AgentRequests,
                "r1",
                &claim,
                NOW + 1,
                NOW - 300
            )
            .await
            .expect("ack")
    );
    assert!(
        !client
            .acknowledge_held(
                RequestTable::AgentRequests,
                "r1",
                &claim,
                NOW + 2,
                NOW - 299
            )
            .await
            .expect("running")
    );
    assert_eq!(
        held(RequestTable::AgentRequests).await,
        [
            ("r1".to_string(), true),
            ("r2".to_string(), false),
            ("r3".to_string(), false)
        ]
    );
    let device = "device:david-pixel";
    let take = |id: &'static str, now: i64, down_holder: Option<&'static str>| {
        let client = &client;
        async move {
            client
                .take_over_host_claim(
                    RequestTable::AgentRequests,
                    id,
                    device,
                    now,
                    now - HOST_ACK_GRACE_SECS,
                    down_holder,
                )
                .await
                .expect("take over")
        }
    };
    // Within the grace: the host may yet pick r2 up.
    assert!(!take("r2", NOW + 10, None).await);
    // After it: an unacknowledged request is the device's; an acknowledged
    // one stays the host's.
    assert!(take("r2", NOW + HOST_ACK_GRACE_SECS + 1, None).await);
    assert!(!take("r1", NOW + 9_999, None).await);
    assert_eq!(
        held(RequestTable::AgentRequests).await,
        [("r1".to_string(), true), ("r3".to_string(), false)]
    );
    // Nothing waits long yet.
    let waits = client.host_waits().await.expect("waits");
    assert_eq!(waits.len(), 1);
    assert_eq!((waits[0].requests, waits[0].oldest), (2, NOW));

    // The host stops answering: once its probes have failed for
    // HOST_STALE_SECS, it is down and nothing new is claimed for it.
    let later = NOW + 30 + HOST_STALE_SECS;
    client.note_host_probe("david-tp", false, NOW + 30);
    assert_eq!(
        client.host_state("david-tp", later - 1),
        rocky_prism::HostState::Unknown
    );
    assert_eq!(
        client.host_state("david-tp", later),
        rocky_prism::HostState::Down
    );
    assert!(!client.host_live(&entry, later));
    client
        .request_agent("r4", "do", "david-tp", "x", "", "", "david-pixel", later)
        .await
        .expect("request");
    assert_eq!(
        client
            .request_outcome(RequestTable::AgentRequests, "r4")
            .await
            .expect("read")
            .expect("r4")
            .claimed_by,
        None
    );
    // The leader never takes back what the host acknowledged less than
    // the claim timeout ago: it may be launching it right now.
    assert_eq!(
        client
            .release_host_claims("david-tp", NOW, &HOST_TABLES, false)
            .await
            .expect("release"),
        1
    );
    assert_eq!(
        held(RequestTable::AgentRequests).await,
        [("r1".to_string(), true)]
    );
    // A device may take over even an acknowledged claim of a host that is
    // down to it (its probes failed and Rocky heard nothing from it).
    assert!(!take("r1", later, Some("host:another")).await);
    assert!(take("r1", later, Some("host:david-tp")).await);
    assert_eq!(
        client
            .release_host_claims("david-tp", NOW + 2, &HOST_TABLES, false)
            .await
            .expect("again"),
        0
    );
    assert!(client.host_waits().await.expect("waits").is_empty());
    let claimable: Vec<String> = client
        .claimable_agent_requests(later)
        .await
        .expect("claimable")
        .into_iter()
        .map(|r| r.request_id)
        .collect();
    // r2, which an older app's device took over, is claimed again once its
    // claim is stale: devices no longer run requests.
    assert_eq!(claimable, ["r2", "r3", "r4"]);

    // Back up: it answers its probe, so it is live again, with no write.
    let settings = client.list_settings().await.expect("settings");
    client.note_host_probe("david-tp", true, later);
    assert!(client.host_live(&entry, later));
    assert!(!client.register_host(&entry, later).await.expect("same"));
    assert_eq!(client.list_settings().await.expect("settings"), settings);
    // A host with no T3 MCP session is a mesh member only.
    let mesh_only = HostEntry {
        runs_requests: false,
        ..entry.clone()
    };
    client
        .register_host(&mesh_only, later + 1)
        .await
        .expect("register");
    client
        .request_agent(
            "r5",
            "do",
            "david-tp",
            "x",
            "",
            "",
            "david-pixel",
            later + 1,
        )
        .await
        .expect("request");
    assert_eq!(
        client
            .request_outcome(RequestTable::AgentRequests, "r5")
            .await
            .expect("read")
            .expect("r5")
            .claimed_by,
        None
    );

    client.close().await.expect("close");
    attachment.close().await;
}

#[test]
fn aliases_must_be_the_configs_and_never_the_workers_targets() {
    let known = vec!["tp".to_string(), "thinkpad".to_string()];
    assert_eq!(rocky_prism::alias_refusal("TP", &known), None);
    for bad in ["cluster", "auto", "david-mb", "not a label"] {
        assert!(rocky_prism::alias_refusal(bad, &known).is_some(), "{bad}");
    }
}

/// Round-3 finding 2: `prism host drain` stops a host saying it runs fixes
/// (and launches) while it still scans its T3. A fresh fix is then written
/// for the leader, not pre-claimed for the draining host, and no `auto`
/// agent's launch is handed to it.
#[tokio::test]
async fn a_draining_host_is_handed_no_new_fix() {
    let dir = tempfile::tempdir().expect("tempdir");
    let attachment = loopback().await;
    let client = PrismClient::open_or_create(
        dir.path().display().to_string(),
        Some(Network::Borrowed(attachment.transport())),
    )
    .await
    .expect("open");
    let host = HostEntry {
        machine: "david-mb".into(),
        contact: client.contact().await.expect("contact"),
        health: "http://100.64.0.8:7412/health".into(),
        registered_at: NOW,
        runs_requests: true,
        ..HostEntry::default()
    };
    client.register_host(&host, NOW).await.expect("register");
    client
        .set_setting(
            "t3.config",
            r#"{"cluster_machine": "david-server", "machines": {"david-mb": {}}}"#,
            NOW,
        )
        .await
        .expect("config");
    let firing = serde_json::json!({"status": "firing", "alerts": [{
        "labels": {"alertname": "DiskFull", "severity": "critical", "machine": "david-mb"},
        "annotations": {"summary": "DiskFull fired"},
        "startsAt": "2026-11-21T10:00:00Z",
        "endsAt": "0001-01-01T00:00:00Z",
    }]});
    client
        .record_alert_webhook(firing.to_string().as_bytes(), NOW)
        .await
        .expect("fire");
    let alert = client
        .list_alerts(rocky_prism::AlertFilter::Open)
        .await
        .expect("alerts")[0]
        .key
        .clone();
    let fix = |id: &str| rocky_prism::AlertActionRequest {
        request_id: id.into(),
        alert: alert.clone(),
        kind: "fix".into(),
        instruction: String::new(),
        requested_by: "david-phone".into(),
    };
    client.note_host_probe("david-mb", rocky_prism::Probe::Answered, NOW);

    // Draining: it scans its T3 and runs questions, not fixes or launches.
    client.note_host_scans(
        "david-mb",
        &[
            rocky_prism::SCAN_T3.into(),
            rocky_prism::RUNS_QUESTIONS.into(),
        ],
    );
    assert!(client.host_serves(&host, rocky_prism::SCAN_T3, NOW));
    assert!(!client.host_runs_fixes(&host, NOW));
    assert!(!client.host_runs_launches(&host, NOW));
    let row = client
        .alert_by_key(&alert)
        .await
        .expect("get")
        .expect("alert");
    assert_eq!(
        client.alert_action_host(&row, NOW).await.expect("host"),
        None
    );
    let written = client
        .request_alert_action(fix("f1"), NOW)
        .await
        .expect("fix");
    assert_eq!(written.claimed_by, None, "left to the leader");

    // Drained and back to running everything: fixes go to it again.
    client.note_host_scans(
        "david-mb",
        &[
            rocky_prism::SCAN_T3.into(),
            rocky_prism::RUNS_FIXES.into(),
            rocky_prism::RUNS_LAUNCHES.into(),
        ],
    );
    assert!(client.host_runs_fixes(&host, NOW));
    assert!(client.host_runs_launches(&host, NOW));
    let written = client
        .request_alert_action(fix("f2"), NOW)
        .await
        .expect("fix");
    assert_eq!(written.claimed_by, Some(host_claim("david-mb")));
    client.close().await.expect("close");
    attachment.close().await;
}

/// A fix goes to the least busy live host whose T3 has the project it works
/// in, not to the alert's own machine whatever its load; one whose binary
/// runs only its own machine's fixes gets no other.
#[tokio::test]
async fn a_fix_goes_to_the_least_busy_host_with_its_project() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open");
    client
        .set_setting(
            "t3.config",
            r#"{"cluster_machine": "david-server", "t3_workspace": "/home/d/platform",
                "ssh_runners": ["david-server"],
                "machines": {"david-mb": {"workspace": "/Users/d/fleet"}, "no-t3": {"t3": false}}}"#,
            NOW,
        )
        .await
        .expect("config");
    let anywhere = [
        rocky_prism::SCAN_T3,
        rocky_prism::RUNS_FIXES,
        rocky_prism::RUNS_FIXES_ANYWHERE,
    ];
    for (machine, busy, projects) in [
        ("david-mb", 0.99, &["fleet", "platform"][..]),
        ("david-server", 0.3, &["fleet", "platform"][..]),
        ("david-tp", 0.05, &["fleet"][..]),
    ] {
        let host = HostEntry {
            machine: machine.into(),
            contact: "rocky://peer/test".into(),
            runs_requests: true,
            ..HostEntry::default()
        };
        client
            .set_setting(
                &format!("{}{machine}", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&host).expect("json"),
                NOW,
            )
            .await
            .expect("register");
        let rows: Vec<_> = projects
            .iter()
            .map(|name| rocky_prism::ProjectRow {
                project_id: format!("host:{machine}/{name}-id"),
                name: (*name).into(),
                icon_json: String::new(),
                machines_json: "[]".into(),
                repository: false,
                updated_at: NOW,
            })
            .collect();
        client
            .replace_machine_projects(machine, &rows)
            .await
            .expect("projects");
        client.note_host_probe(machine, true, NOW);
        client.note_host_scans(machine, &anywhere.map(String::from));
        client.note_host_load(
            machine,
            Some(&rocky_prism::HostLoad {
                cpus: 8,
                cpu_busy: busy,
                memory_total_bytes: 16 << 30,
                memory_used_bytes: 4 << 30,
                ..rocky_prism::HostLoad::default()
            }),
        );
    }
    let firing = serde_json::json!({"status": "firing", "alerts": [
        {"labels": {"alertname": "Mb", "machine": "david-mb"}, "startsAt": "2026-11-21T10:00:00Z"},
        {"labels": {"alertname": "Cluster"}, "startsAt": "2026-11-21T10:00:00Z"},
        {"labels": {"alertname": "NoT3", "machine": "no-t3"}, "startsAt": "2026-11-21T10:00:00Z"},
    ]});
    client
        .record_alert_webhook(firing.to_string().as_bytes(), NOW)
        .await
        .expect("fire");
    let rows = client.alert_rows().await.expect("rows");
    let picked = async |name: &str| {
        let row = rows.iter().find(|r| r.alert().name() == name).expect(name);
        client
            .alert_action_host(row, NOW)
            .await
            .expect("host")
            .map(|h| h.machine)
    };
    assert_eq!(picked("Mb").await.as_deref(), Some("david-tp"));
    assert_eq!(
        picked("Cluster").await.as_deref(),
        Some("david-server"),
        "david-tp has no platform project"
    );
    assert_eq!(
        picked("NoT3").await.as_deref(),
        Some("david-server"),
        "only an SSH runner is known to reach it"
    );
    // Its own host, idle again but without the project, doesn't get it.
    client.note_host_load(
        "david-mb",
        Some(&rocky_prism::HostLoad {
            cpus: 64,
            memory_total_bytes: 64 << 30,
            ..rocky_prism::HostLoad::default()
        }),
    );
    assert_eq!(picked("Mb").await.as_deref(), Some("david-mb"));
    client
        .replace_machine_projects("david-mb", &[])
        .await
        .expect("projects");
    assert_eq!(picked("Mb").await.as_deref(), Some("david-tp"));
    // Older binaries: each runs only its own machine's fixes.
    for machine in ["david-server", "david-tp"] {
        client.note_host_scans(machine, &[anywhere[0].into(), anywhere[1].into()]);
    }
    assert_eq!(picked("Mb").await, None);
    assert_eq!(picked("Cluster").await.as_deref(), Some("david-server"));
    client.close().await.expect("close");
}
