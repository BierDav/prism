use super::*;

async fn open() -> (tempfile::TempDir, PrismClient) {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    (dir, client)
}

fn watch(id: &str, thread: &str, announce: bool, at: i64) -> LiveWatchRow {
    LiveWatchRow {
        watch_id: id.into(),
        device: "pixel".into(),
        thread_id: thread.into(),
        title: "Fix the build".into(),
        host: "demo-mm".into(),
        condition: "tell me when the tests pass".into(),
        announce,
        mode: "auto".into(),
        created_at: at,
        expires_at: at + 3600,
        ..Default::default()
    }
}

fn report(watch: &str, thread: &str, kind: &str, key: &str, now: i64) -> LiveReport {
    LiveReport {
        watch_id: watch.into(),
        thread_id: thread.into(),
        source: "demo-mm".into(),
        kind: kind.into(),
        summary: format!("{kind} report {key}"),
        idempotency_key: key.into(),
        now,
    }
}

async fn unread(c: &PrismClient) -> Vec<(String, String, i64)> {
    c.live_inbox("pixel", "", 50)
        .await
        .unwrap()
        .items
        .into_iter()
        .map(|i| (i.key, i.kind, i.version))
        .collect()
}

#[tokio::test]
async fn a_watch_is_written_once_and_its_id_is_bound_to_its_thread() {
    let (_d, c) = open().await;
    let (w, new) = c
        .create_live_watch(&watch("w1", "t1", false, 100))
        .await
        .unwrap();
    assert!(new);
    assert_eq!(w.state, WATCH_PENDING);
    // The phone retrying with the same ID gets the same watch.
    let (again, new) = c
        .create_live_watch(&watch("w1", "t1", true, 200))
        .await
        .unwrap();
    assert!(!new);
    assert_eq!(again.created_at, 100);
    assert!(!again.announce);
    // The same ID for another thread is refused.
    assert!(matches!(
        c.create_live_watch(&watch("w1", "t2", false, 200)).await,
        Err(PrismError::Conflict(_))
    ));
    let mut long = watch("w2", "t1", false, 100);
    long.expires_at = 100 + LIVE_WATCH_MAX_SECS + 1;
    assert!(matches!(
        c.create_live_watch(&long).await,
        Err(PrismError::InvalidInput(_))
    ));
    c.mark_live_watch_dispatched("w1", "steered", "run-1", "T3 steered it", 110)
        .await
        .unwrap();
    let w = c.get_live_watch("w1").await.unwrap().unwrap();
    assert_eq!(
        (w.state.as_str(), w.delivery.as_str(), w.run_id.as_str()),
        (WATCH_ACTIVE, "steered", "run-1")
    );
}

#[tokio::test]
async fn reports_coalesce_progress_keep_the_final_one_and_refuse_out_of_scope() {
    let (_d, c) = open().await;
    c.create_live_watch(&watch("w1", "t1", true, 100))
        .await
        .unwrap();
    c.mark_live_watch_dispatched("w1", "started", "run-1", "", 101)
        .await
        .unwrap();

    // Another thread can't report on it; an unknown watch is refused.
    assert!(matches!(
        c.record_live_report(&report("w1", "t-other", "progress", "k0", 102))
            .await
            .unwrap(),
        ReportOutcome::Refused {
            code: "forbidden",
            ..
        }
    ));
    assert!(matches!(
        c.record_live_report(&report("nope", "t1", "progress", "k0", 102))
            .await
            .unwrap(),
        ReportOutcome::Refused {
            code: "unknown_watch",
            ..
        }
    ));
    assert!(matches!(
        c.record_live_report(&report("w1", "t1", "urgent", "k0", 102))
            .await
            .unwrap(),
        ReportOutcome::Refused {
            code: "invalid",
            ..
        }
    ));

    let first = c
        .record_live_report(&report("w1", "t1", "progress", "k1", 110))
        .await
        .unwrap();
    assert_eq!(
        first,
        ReportOutcome::Recorded {
            key: "w1:progress".into(),
            ended: false
        }
    );
    // A retry with the same key is the same report.
    assert_eq!(
        c.record_live_report(&report("w1", "t1", "progress", "k1", 111))
            .await
            .unwrap(),
        ReportOutcome::Duplicate {
            key: "w1:progress".into()
        }
    );
    // Too soon for another progress report.
    assert_eq!(
        c.record_live_report(&report("w1", "t1", "progress", "k2", 115))
            .await
            .unwrap(),
        ReportOutcome::TooSoon(15)
    );
    // Later it replaces the first: one row, version 2, progress never announced.
    c.record_live_report(&report("w1", "t1", "progress", "k3", 140))
        .await
        .unwrap();
    let rows = c.live_inbox("pixel", "", 50).await.unwrap().items;
    assert_eq!(rows.len(), 1);
    assert_eq!((rows[0].version, rows[0].announce), (2, false));
    assert_eq!(rows[0].summary, "progress report k3");

    // The final report ends the watch and is announced (the watch opted in).
    assert_eq!(
        c.record_live_report(&report("w1", "t1", "done", "k4", 141))
            .await
            .unwrap(),
        ReportOutcome::Recorded {
            key: "w1:final".into(),
            ended: true
        }
    );
    let final_row = c.inbox_row("w1:final").await.unwrap().unwrap();
    assert!(final_row.announce);
    assert_eq!(final_row.source, "demo-mm");
    assert_eq!(
        c.get_live_watch("w1").await.unwrap().unwrap().state,
        WATCH_DONE
    );
    // A late report after it ended is refused; a replay of the final one is not.
    assert!(matches!(
        c.record_live_report(&report("w1", "t1", "failed", "k5", 150))
            .await
            .unwrap(),
        ReportOutcome::Refused { code: "closed", .. }
    ));
    assert_eq!(
        c.record_live_report(&report("w1", "t1", "done", "k4", 150))
            .await
            .unwrap(),
        ReportOutcome::Duplicate {
            key: "w1:final".into()
        }
    );
}

#[tokio::test]
async fn expired_and_cancelled_watches_take_no_reports_and_say_so_once() {
    let (_d, c) = open().await;
    c.create_live_watch(&watch("w1", "t1", false, 100))
        .await
        .unwrap();
    c.create_live_watch(&watch("w2", "t1", false, 100))
        .await
        .unwrap();
    assert!(matches!(
        c.record_live_report(&report("w1", "t1", "done", "k1", 100 + 3600))
            .await
            .unwrap(),
        ReportOutcome::Refused {
            code: "expired",
            ..
        }
    ));
    assert_eq!(c.expire_live_watches(100 + 3600).await.unwrap(), 2);
    assert_eq!(c.expire_live_watches(100 + 3700).await.unwrap(), 0);
    let kinds: Vec<_> = unread(&c).await.into_iter().map(|(_, k, _)| k).collect();
    assert_eq!(kinds, vec![INBOX_EXPIRED, INBOX_EXPIRED]);

    c.create_live_watch(&watch("w3", "t1", false, 5000))
        .await
        .unwrap();
    assert!(c.cancel_live_watch("w3", "pixel", 5001).await.unwrap());
    assert!(!c.cancel_live_watch("w3", "pixel", 5002).await.unwrap());
    assert!(matches!(
        c.cancel_live_watch("w3", "other-phone", 5002).await,
        Err(PrismError::NotFound)
    ));
    assert!(matches!(
        c.record_live_report(&report("w3", "t1", "progress", "k1", 5003))
            .await
            .unwrap(),
        ReportOutcome::Refused { code: "closed", .. }
    ));
}

#[tokio::test]
async fn a_settled_turn_waits_for_a_crossing_report_and_is_never_a_pass() {
    let (_d, c) = open().await;
    c.create_live_watch(&watch("w1", "t1", true, 100))
        .await
        .unwrap();
    c.mark_live_watch_dispatched("w1", "queued", "run-2", "", 101)
        .await
        .unwrap();
    // The run the queued instruction waited behind ends: not this watch's.
    assert!(
        !c.note_live_settled("w1", "run-1", false, 110)
            .await
            .unwrap()
    );
    assert!(
        c.note_live_settled("w1", "run-2", false, 120)
            .await
            .unwrap()
    );
    // A replayed milestone changes nothing.
    assert!(
        !c.note_live_settled("w1", "run-2", false, 121)
            .await
            .unwrap()
    );
    // Within the grace nothing is told.
    assert_eq!(
        c.finish_live_settlements(120 + LIVE_SETTLE_GRACE_SECS - 1)
            .await
            .unwrap(),
        0
    );
    assert_eq!(
        c.finish_live_settlements(120 + LIVE_SETTLE_GRACE_SECS)
            .await
            .unwrap(),
        1
    );
    let rows = c.live_inbox("pixel", "", 50).await.unwrap().items;
    assert_eq!(rows[0].kind, INBOX_SETTLED);
    assert!(rows[0].summary.contains("not proof"));
    // The watch stays open: a later run (a PR wake) may still report.
    assert_eq!(
        c.get_live_watch("w1").await.unwrap().unwrap().state,
        WATCH_ACTIVE
    );
    assert!(!c.note_live_settled("w1", "run-2", true, 300).await.unwrap());
    assert!(
        c.note_live_settled("w1", "run-3", false, 300)
            .await
            .unwrap()
    );
    // A report crossing the settlement wins: nothing about run-3 is told.
    c.record_live_report(&report("w1", "t1", "done", "k1", 310))
        .await
        .unwrap();
    assert_eq!(c.finish_live_settlements(1000).await.unwrap(), 0);
    let kinds: Vec<_> = unread(&c).await.into_iter().map(|(_, k, _)| k).collect();
    assert_eq!(kinds, vec![INBOX_SETTLED.to_string(), "done".to_string()]);
}

#[tokio::test]
async fn questions_are_told_once_and_resolve_quietly() {
    let (_d, c) = open().await;
    let (w, _) = c
        .create_live_watch(&watch("w1", "t1", true, 100))
        .await
        .unwrap();
    assert!(
        c.note_live_input(&w, "req-1", "user_input", false, 110)
            .await
            .unwrap()
    );
    assert!(
        !c.note_live_input(&w, "req-1", "user_input", true, 120)
            .await
            .unwrap()
    );
    assert!(
        c.note_live_input_resolved("w1", "req-1", "resolved", 130)
            .await
            .unwrap()
    );
    assert!(
        !c.note_live_input_resolved("w1", "req-1", "resolved", 131)
            .await
            .unwrap()
    );
    let row = c.inbox_row("w1:input:req-1").await.unwrap().unwrap();
    assert_eq!(
        (row.kind.as_str(), row.version, row.announce),
        (INBOX_INPUT_RESOLVED, 2, false)
    );
}

#[tokio::test]
async fn the_inbox_pages_by_cursor_and_acks_are_idempotent_per_version() {
    let (_d, c) = open().await;
    for (i, id) in ["w1", "w2", "w3"].iter().enumerate() {
        c.create_live_watch(&watch(id, "t1", false, 100))
            .await
            .unwrap();
        c.record_live_report(&report(id, "t1", "progress", "k", 200 + i as i64))
            .await
            .unwrap();
    }
    let first = c.live_inbox("pixel", "", 2).await.unwrap();
    assert_eq!((first.items.len(), first.unread), (2, 3));
    assert!(!first.next_cursor.is_empty());
    let rest = c.live_inbox("pixel", &first.next_cursor, 2).await.unwrap();
    assert_eq!(rest.items.len(), 1);
    assert!(rest.next_cursor.is_empty());
    assert!(
        c.live_inbox("other", "", 50)
            .await
            .unwrap()
            .items
            .is_empty()
    );

    let acks: Vec<_> = first
        .items
        .iter()
        .map(|i| (i.key.clone(), i.version))
        .collect();
    assert_eq!(c.ack_live_inbox("pixel", &acks, 300).await.unwrap(), 2);
    // A reconnect's repeat writes nothing and brings nothing back.
    assert_eq!(c.ack_live_inbox("pixel", &acks, 301).await.unwrap(), 0);
    assert_eq!(unread(&c).await.len(), 1);
    // A newer version of an acked row is unread again.
    c.record_live_report(&report("w1", "t1", "progress", "k9", 400))
        .await
        .unwrap();
    let keys: Vec<_> = unread(&c)
        .await
        .into_iter()
        .map(|(k, _, v)| (k, v))
        .collect();
    assert!(keys.contains(&("w1:progress".to_string(), 2)));

    c.prune_live(400 + LIVE_KEEP_SECS + 1).await.unwrap();
    assert!(unread(&c).await.is_empty());
}

#[test]
fn thread_text_is_plain_and_bounded() {
    let text = format!("ok\u{1b}[31m\u{0}{}", "x".repeat(1000));
    let clean = clean_text(&text, LIVE_SUMMARY_MAX_CHARS);
    assert!(!clean.contains('\u{1b}') && !clean.contains('\u{0}'));
    assert_eq!(clean.chars().count(), LIVE_SUMMARY_MAX_CHARS);
}

#[tokio::test]
async fn an_older_report_retried_after_coalescing_stays_a_duplicate_and_a_late_settlement_yields_to_the_final_report()
 {
    let (_d, c) = open().await;
    c.create_live_watch(&watch("w1", "t1", false, 100))
        .await
        .unwrap();
    c.mark_live_watch_dispatched("w1", "started", "run-1", "", 101)
        .await
        .unwrap();
    c.record_live_report(&report("w1", "t1", "progress", "a", 110))
        .await
        .unwrap();
    c.record_live_report(&report("w1", "t1", "progress", "b", 140))
        .await
        .unwrap();
    assert_eq!(
        c.record_live_report(&report("w1", "t1", "progress", "a", 200))
            .await
            .unwrap(),
        ReportOutcome::Duplicate {
            key: "w1:progress".into()
        }
    );
    assert_eq!(
        c.inbox_row("w1:progress").await.unwrap().unwrap().summary,
        "progress report b"
    );
    // The run settles, then the final report lands before the grace ends.
    assert!(
        c.note_live_settled("w1", "run-1", false, 210)
            .await
            .unwrap()
    );
    c.record_live_report(&report("w1", "t1", "done", "d", 215))
        .await
        .unwrap();
    assert_eq!(c.finish_live_settlements(1000).await.unwrap(), 0);
    assert!(c.inbox_row("w1:settled:run-1").await.unwrap().is_none());
    // An expiry after the final report says nothing either.
    assert_eq!(c.expire_live_watches(100 + 3600).await.unwrap(), 0);
    assert!(c.inbox_row("w1:expired").await.unwrap().is_none());
}

/// Two replicas each read "no row yet" and write a first progress report
/// with their own key: the replayed write, not the stale read, decides.
#[tokio::test]
async fn first_progress_reports_from_two_replicas_both_keep_their_keys_and_count_once_each() {
    let (_d, c) = open().await;
    c.create_live_watch(&watch("w1", "t1", false, 100))
        .await
        .unwrap();
    c.mark_live_watch_dispatched("w1", "started", "run-1", "", 101)
        .await
        .unwrap();
    let first = |key: &str, at: i64| LiveInboxRow {
        key: "w1:progress".into(),
        device: "pixel".into(),
        watch_id: "w1".into(),
        thread_id: "t1".into(),
        title: "Fix the build".into(),
        kind: "progress".into(),
        summary: format!("progress {key}"),
        source: "demo-mm".into(),
        report_key: key.into(),
        version: 1,
        created_at: at,
        updated_at: at,
        ..Default::default()
    };
    c.store_report(first("a", 110), None).await.unwrap();
    c.store_report(first("b", 111), None).await.unwrap();
    // The same write replayed again changes nothing.
    c.store_report(first("b", 111), None).await.unwrap();
    let row = c.inbox_row("w1:progress").await.unwrap().unwrap();
    assert_eq!((row.summary.as_str(), row.version), ("progress b", 2));
    for key in ["a", "b"] {
        assert_eq!(
            c.record_live_report(&report("w1", "t1", "progress", key, 300))
                .await
                .unwrap(),
            ReportOutcome::Duplicate {
                key: "w1:progress".into()
            },
            "{key}"
        );
    }
    assert_eq!(
        c.get_live_watch("w1").await.unwrap().unwrap().report_count,
        2
    );
    // A key another replica already stored under another kind is spent: no
    // second row, no count, and a final report with it closes nothing.
    let other = |kind: &str, key: &str| LiveInboxRow {
        key: format!("w1:{kind}"),
        kind: kind.into(),
        ..first(key, 120)
    };
    c.store_report(other("blocked", "a"), None).await.unwrap();
    c.store_report(other("final", "b"), Some(WATCH_DONE))
        .await
        .unwrap();
    assert!(c.inbox_row("w1:blocked").await.unwrap().is_none());
    assert!(c.inbox_row("w1:final").await.unwrap().is_none());
    let w = c.get_live_watch("w1").await.unwrap().unwrap();
    assert_eq!((w.state.as_str(), w.report_count), (WATCH_ACTIVE, 2));
}
