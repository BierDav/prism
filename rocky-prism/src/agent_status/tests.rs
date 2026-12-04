use super::*;

async fn open() -> (tempfile::TempDir, PrismClient) {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    (dir, client)
}

fn status(thread: &str, surface: &str, at: i64) -> AgentStatusRow {
    AgentStatusRow {
        thread_id: thread.into(),
        machine: "david-mm".into(),
        surface_json: surface.into(),
        updated_at: at,
    }
}

#[tokio::test]
async fn a_status_is_replaced_cleared_and_old_ones_dropped() {
    let (_dir, c) = open().await;
    c.set_agent_status(&status("t-old", "{\"a\":0}", 10))
        .await
        .unwrap();
    assert_eq!(
        c.set_agent_status(&status("t1", "{\"a\":1}", 100))
            .await
            .unwrap(),
        StatusWrite::Written
    );
    // The same status again writes nothing; a change within the interval waits.
    assert_eq!(
        c.set_agent_status(&status("t1", "{\"a\":1}", 101))
            .await
            .unwrap(),
        StatusWrite::Unchanged
    );
    assert_eq!(
        c.set_agent_status(&status("t1", "{\"a\":2}", 102))
            .await
            .unwrap(),
        StatusWrite::TooSoon(3)
    );
    assert_eq!(
        c.set_agent_status(&status("t1", "{\"a\":2}", 105))
            .await
            .unwrap(),
        StatusWrite::Written
    );
    let got = c.get_agent_status("t1").await.unwrap().unwrap();
    assert_eq!(got.surface_json, "{\"a\":2}");
    assert_eq!(got.updated_at, 105);

    // A write a week later drops the statuses nobody changed since.
    c.set_agent_status(&status("t2", "{}", 10 + AGENT_STATUS_KEEP_SECS + 1))
        .await
        .unwrap();
    assert!(c.get_agent_status("t-old").await.unwrap().is_none());

    assert!(c.clear_agent_status("t1").await.unwrap());
    assert!(!c.clear_agent_status("t1").await.unwrap());
    assert!(c.get_agent_status("t1").await.unwrap().is_none());

    let big = "x".repeat(AGENT_STATUS_MAX_BYTES + 1);
    assert!(matches!(
        c.set_agent_status(&status("t3", &big, 300)).await,
        Err(PrismError::InvalidInput(_))
    ));
}

const T0: i64 = 1_000_000;

fn message(id: &str, machine: &str, text: &str, at: i64) -> OutboundMessageRow {
    OutboundMessageRow {
        message_id: id.into(),
        machine: machine.into(),
        network: "matrix".into(),
        recipient: "Papa".into(),
        text: text.into(),
        approval_id: format!("message:{id}"),
        resolved_by: "david-pixel".into(),
        created_at: at,
        updated_at: at,
        expires_at: at + MESSAGE_APPROVAL_SECS,
        ..OutboundMessageRow::default()
    }
}

async fn create(c: &PrismClient, id: &str) -> OutboundMessageRow {
    match c
        .create_outbound_message(&message(id, "david-mm", "hi", T0))
        .await
        .unwrap()
    {
        MessageCreated::New(m) => m,
        other => panic!("not created: {other:?}"),
    }
}

fn room() -> Result<(String, String, String), String> {
    Ok((
        "!papa:example.org".into(),
        "Papa".into(),
        "@owner:example.org".into(),
    ))
}

#[tokio::test]
async fn a_message_is_resolved_approved_claimed_once_and_sent() {
    let (_dir, c) = open().await;
    let m = create(&c, "m1").await;
    assert_eq!(m.state, MESSAGE_RESOLVING);
    // A retry is the same message; other content under its ID is refused.
    assert!(matches!(
        c.create_outbound_message(&message("m1", "david-mm", "hi", T0))
            .await
            .unwrap(),
        MessageCreated::Existing(_)
    ));
    assert!(matches!(
        c.create_outbound_message(&message("m1", "david-mm", "other", T0))
            .await,
        Err(PrismError::Conflict(_))
    ));
    assert_eq!(
        c.resolvable_outbound_messages("david-pixel", T0)
            .await
            .unwrap()
            .len(),
        1
    );

    // Resolving moves directly to approved for that phone.
    let resolved = c
        .resolve_outbound_message("m1", "david-pixel", room(), T0 + 2)
        .await
        .unwrap();
    assert_eq!(resolved.state, MESSAGE_APPROVED);
    assert_eq!(resolved.room_id, "!papa:example.org");
    // Resolved once only.
    assert!(
        c.resolve_outbound_message("m1", "david-pixel", room(), T0 + 3)
            .await
            .is_err()
    );
    // Only the device that resolved it may send it.
    assert!(
        c.deliverable_outbound_messages("other-phone", T0 + 5)
            .await
            .unwrap()
            .is_empty()
    );
    assert!(
        c.claim_outbound_message("m1", "other-phone", T0 + 5)
            .await
            .is_err()
    );
    assert_eq!(
        c.deliverable_outbound_messages("david-pixel", T0 + 5)
            .await
            .unwrap()
            .len(),
        1
    );
    let claimed = c
        .claim_outbound_message("m1", "david-pixel", T0 + 6)
        .await
        .unwrap();
    assert_eq!(claimed.state, MESSAGE_SENDING);
    assert_eq!(claimed.txn_id, "prism-m1");
    // Claimed once: a second claim, even by the same device, is refused.
    assert!(
        c.claim_outbound_message("m1", "david-pixel", T0 + 7)
            .await
            .is_err()
    );
    assert!(
        c.finish_outbound_message("m1", "other-phone", Ok("$e".into()), T0 + 8)
            .await
            .is_err()
    );
    let sent = c
        .finish_outbound_message("m1", "david-pixel", Ok("$e1".into()), T0 + 9)
        .await
        .unwrap();
    assert_eq!(sent.state, MESSAGE_SENT);
    assert_eq!(sent.event_id, "$e1");
    assert!(sent.finished_at(T0 + 10));
    assert_eq!(c.get_outbound_message("m1").await.unwrap().unwrap(), sent);

    // Repeating `/done` with the same outcome from the same device is
    // idempotent; a different outcome or another device is a conflict.
    let same = c
        .finish_outbound_message("m1", "david-pixel", Ok("$e1".into()), T0 + 11)
        .await
        .unwrap();
    assert_eq!(same, sent);
    assert!(matches!(
        c.finish_outbound_message("m1", "david-pixel", Ok("$other".into()), T0 + 11)
            .await,
        Err(PrismError::Conflict(_))
    ));
    assert!(matches!(
        c.finish_outbound_message("m1", "david-pixel", Err("late fail".into()), T0 + 11)
            .await,
        Err(PrismError::Conflict(_))
    ));
    assert!(matches!(
        c.finish_outbound_message("m1", "other-phone", Ok("$e1".into()), T0 + 11)
            .await,
        Err(PrismError::Conflict(_))
    ));

    // Failure outcomes are idempotent for the exact same error text too.
    create(&c, "m-fail").await;
    c.resolve_outbound_message("m-fail", "david-pixel", room(), T0 + 1)
        .await
        .unwrap();
    c.claim_outbound_message("m-fail", "david-pixel", T0 + 3)
        .await
        .unwrap();
    let failed = c
        .finish_outbound_message(
            "m-fail",
            "david-pixel",
            Err("homeserver 500".into()),
            T0 + 4,
        )
        .await
        .unwrap();
    assert_eq!(failed.state, MESSAGE_FAILED);
    let failed_again = c
        .finish_outbound_message(
            "m-fail",
            "david-pixel",
            Err("homeserver 500".into()),
            T0 + 5,
        )
        .await
        .unwrap();
    assert_eq!(failed_again, failed);
    assert!(matches!(
        c.finish_outbound_message(
            "m-fail",
            "david-pixel",
            Err("different error".into()),
            T0 + 5
        )
        .await,
        Err(PrismError::Conflict(_))
    ));
}

#[tokio::test]
async fn every_message_ends() {
    let (_dir, c) = open().await;
    let end = T0 + MESSAGE_APPROVAL_SECS;

    // Unresolvable: failed with why.
    create(&c, "m-none").await;
    let failed = c
        .resolve_outbound_message(
            "m-none",
            "david-pixel",
            Err("No room matches".into()),
            T0 + 1,
        )
        .await
        .unwrap();
    assert_eq!(failed.state, MESSAGE_FAILED);
    assert_eq!(failed.error, "No room matches");

    // Never resolved, or resolved but never sent: expired,
    // and nothing moves it on any more.
    create(&c, "m-quiet").await;
    create(&c, "m-unsent").await;
    c.resolve_outbound_message("m-unsent", "david-pixel", room(), T0 + 1)
        .await
        .unwrap();
    for id in ["m-quiet", "m-unsent"] {
        let m = c.get_outbound_message(id).await.unwrap().unwrap();
        assert_eq!(m.state_at(end), MESSAGE_EXPIRED, "{id}");
        assert!(m.finished_at(end));
    }
    assert!(
        c.resolvable_outbound_messages("david-pixel", end)
            .await
            .unwrap()
            .is_empty()
    );
    assert!(
        c.deliverable_outbound_messages("david-pixel", end)
            .await
            .unwrap()
            .is_empty()
    );
    assert!(
        c.resolve_outbound_message("m-quiet", "david-pixel", room(), end)
            .await
            .is_err()
    );
    // Expiry holds at claim time.
    assert!(
        c.claim_outbound_message("m-unsent", "david-pixel", end)
            .await
            .is_err()
    );

    // A claim the phone never confirms fails after the lease; a late
    // confirmation is still recorded, since it is the truth.
    create(&c, "m-lost").await;
    c.resolve_outbound_message("m-lost", "david-pixel", room(), T0 + 1)
        .await
        .unwrap();
    c.claim_outbound_message("m-lost", "david-pixel", T0 + 3)
        .await
        .unwrap();
    let lost = c.get_outbound_message("m-lost").await.unwrap().unwrap();
    let late = T0 + 3 + MESSAGE_SENDING_LEASE_SECS;
    assert_eq!(lost.state_at(late - 1), MESSAGE_SENDING);
    assert_eq!(lost.state_at(late), MESSAGE_FAILED);
    assert!(lost.error_at(late).contains("did not confirm"));
    let confirmed = c
        .finish_outbound_message("m-lost", "david-pixel", Ok("$late".into()), late + 60)
        .await
        .unwrap();
    assert_eq!(confirmed.state_at(late + 60), MESSAGE_SENT);
}

#[tokio::test]
async fn a_host_may_not_flood_the_owner_with_approvals() {
    let (_dir, c) = open().await;
    for i in 0..MESSAGE_PENDING_MAX {
        assert!(matches!(
            c.create_outbound_message(&message(&format!("p{i}"), "david-mm", "hi", T0))
                .await
                .unwrap(),
            MessageCreated::New(_)
        ));
    }
    for now in [T0, T0 + 3700] {
        let limited = c
            .create_outbound_message(&message("p-more", "david-mm", "hi", now))
            .await
            .unwrap();
        assert!(matches!(limited, MessageCreated::Limited(ref why) if why.contains("waiting")));
    }
    // Another host has its own allowance.
    assert!(matches!(
        c.create_outbound_message(&message("other", "david-server", "hi", T0))
            .await
            .unwrap(),
        MessageCreated::New(_)
    ));
    // Finished ones free the pending slots, not the hourly allowance.
    for i in 0..MESSAGE_PENDING_MAX {
        c.resolve_outbound_message(&format!("p{i}"), "david-pixel", Err("x".into()), T0 + 1)
            .await
            .unwrap();
    }
    for i in MESSAGE_PENDING_MAX..MESSAGE_HOURLY_MAX {
        let id = format!("h{i}");
        assert!(matches!(
            c.create_outbound_message(&message(&id, "david-mm", "hi", T0 + 2))
                .await
                .unwrap(),
            MessageCreated::New(_)
        ));
        c.resolve_outbound_message(&id, "david-pixel", Err("x".into()), T0 + 2)
            .await
            .unwrap();
    }
    let hourly = c
        .create_outbound_message(&message("h-more", "david-mm", "hi", T0 + 3))
        .await
        .unwrap();
    assert!(matches!(hourly, MessageCreated::Limited(ref why) if why.contains("last hour")));
    // An hour later it may ask again.
    assert!(matches!(
        c.create_outbound_message(&message("h-later", "david-mm", "hi", T0 + 3700))
            .await
            .unwrap(),
        MessageCreated::New(_)
    ));
}

#[tokio::test]
async fn a_devices_answers_are_found_by_approval() {
    let (_dir, c) = open().await;
    c.request_approval_answer("a1", "message:m1", "bWVzc2FnZQ==", "sig", "david-pixel", T0)
        .await
        .unwrap();
    c.request_approval_answer("a2", "message:m1", "b3RoZXI=", "sig2", "david-watch", T0)
        .await
        .unwrap();
    let mine = c
        .approval_answers_by("message:m1", "david-pixel")
        .await
        .unwrap();
    assert_eq!(mine.len(), 1);
    assert_eq!(mine[0].message, "bWVzc2FnZQ==");
    assert!(
        c.approval_answers_by("message:m2", "david-pixel")
            .await
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn duplicate_message_id_rows_transition_cleanly() {
    let (_dir, c) = open().await;
    // Simulate two pods inserting the same (machine, requestId) -> message_id
    // concurrently before replication converges.
    c.db.write(async move |tx| {
        for ts in [T0, T0 + 5] {
            let row_id = tx.next_id("outbound_messages").await?;
            tx.execute(
                &format!(
                    "INSERT INTO outbound_messages (id, {MESSAGE_COLUMNS})
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                ),
                rocky_sdk::params![
                    row_id,
                    "m-dup",
                    "david-mm",
                    "t-1",
                    "",
                    "",
                    "matrix",
                    "Papa",
                    "Hi",
                    MESSAGE_RESOLVING,
                    "",
                    "",
                    "",
                    "",
                    "david-pixel",
                    "",
                    "",
                    0_i64,
                    "",
                    "",
                    "",
                    ts,
                    ts,
                    T0 + MESSAGE_APPROVAL_SECS,
                ],
            )
            .await?;
        }
        Ok::<(), rocky_sdk::Error>(())
    })
    .await
    .unwrap();

    let resolved = c
        .resolve_outbound_message("m-dup", "david-pixel", room(), T0 + 1)
        .await
        .expect("resolve duplicate rows");
    assert_eq!(resolved.state, MESSAGE_APPROVED);

    let claimed = c
        .claim_outbound_message("m-dup", "david-pixel", T0 + 2)
        .await
        .expect("claim duplicate rows");
    assert_eq!(claimed.state, MESSAGE_SENDING);

    let sent = c
        .finish_outbound_message("m-dup", "david-pixel", Ok("$ev-dup".into()), T0 + 3)
        .await
        .expect("finish duplicate rows");
    assert_eq!(sent.state, MESSAGE_SENT);
}
