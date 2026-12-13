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
