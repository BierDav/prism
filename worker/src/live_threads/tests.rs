use super::*;
use crate::auth::device_upload_token;
use crate::config::Config;
use crate::testutil::{FakeT3, serve};
use axum::{body::Body, http::Request};
use http_body_util::BodyExt;
use prism_state::PrismClient;
use tower::ServiceExt;

const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

/// demo-server's `prism host`, whose replica refuses everything; its T3
/// links demo-mm.
async fn rig() -> (AppState, FakeT3, FakeT3, tempfile::TempDir) {
    let dir = tempfile::tempdir().unwrap();
    let replica = dir.path().join("rocky").display().to_string();
    let client = Arc::new(PrismClient::open_or_create(replica, None).await.unwrap());
    client.refuse_storage().await.unwrap();
    let (own, mini) = (FakeT3::default(), FakeT3::default());
    let link = ("demo-mm".into(), "reachable".into(), mini.clone());
    own.links.lock().unwrap().insert("env-mini".into(), link);
    let cfg = json!({"machines": {"demo-server": {"t3_url": "http://127.0.0.1:1"}, "demo-mm": {}},
                     "devices": {"demo-pixel": {"key": "k"}}});
    let local = crate::host::HostT3 {
        origin: serve(own.router()).await,
        mcp_token: Some("t3-token".into()),
        ..Default::default()
    };
    let state = AppState::new(client, Some(KEY.to_vec()))
        .with_node("demo-server")
        .with_config(Arc::new(Config::parse(&cfg.to_string()).unwrap()))
        .with_data_dir(dir.path().join("data"))
        .with_local_t3("demo-server", local);
    (state, own, mini, dir)
}

fn listed(id: &str, status: &str) -> Value {
    json!({"threadId": id, "title": format!("Title {id}"), "status": status,
           "projectId": "project-platform", "link": format!("t3-thread://v2/env/{id}"),
           "createdAt": "2026-12-31T00:00:00Z", "updatedAt": "2026-12-31T00:00:00Z"})
}

async fn get(state: &AppState, path: &str) -> (u16, Value) {
    let token = device_upload_token(KEY, "demo-pixel").unwrap();
    let request = Request::get(path)
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .unwrap();
    let router = crate::http::router(state.clone());
    let answer = router.oneshot(request).await.unwrap();
    let status = answer.status().as_u16();
    let bytes = answer.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&bytes).unwrap_or_default())
}

async fn live(state: &AppState, query: &str) -> Live {
    let (status, body) = get(state, &format!("/v1/threads/live{query}")).await;
    assert_eq!(status, 200, "{body}");
    serde_json::from_value(body).unwrap()
}

#[tokio::test]
async fn every_machines_threads_and_questions_are_there_without_rocky() {
    let (state, own, mini, _dir) = rig().await;
    let mut child = listed("sub", "running");
    child["parentThreadId"] = "t1".into();
    *own.listed.lock().unwrap() = vec![listed("t1", "running"), child, listed("t0", "failed")];
    let asks = json!({"requestId": "q-1", "questions": [{"id": "a", "question": "Which?"}]});
    let waits = vec![("q-1".to_string(), asks)];
    mini.pending.lock().unwrap().insert("t2".into(), waits);
    *mini.listed.lock().unwrap() = vec![listed("t2", "waiting")];

    let now = live(&state, "").await;
    let mut hosts: Vec<_> = now
        .threads
        .iter()
        .map(|t| (t.thread_id.as_str(), t.host.as_str()))
        .collect();
    hosts.sort();
    hosts.dedup();
    assert_eq!(hosts, [("t1", "demo-server"), ("t2", "demo-mm")]);
    let t1 = now.threads.iter().find(|t| t.thread_id == "t1").unwrap();
    assert_eq!(
        t1.project_id,
        "repo:gitea.example.org/x/selfhosted-platform"
    );
    assert_eq!(now.questions.len(), 1);
    assert_eq!(
        (
            now.questions[0].host.as_str(),
            now.questions[0].thread_id.as_str()
        ),
        ("demo-mm", "t2")
    );
    assert!(
        now.ended
            .iter()
            .any(|e| e.id == "t0" && e.status == "failed")
    );
    assert_eq!(now.answered, ["demo-mm", "demo-server"]);
    assert!(now.unanswered.is_empty());
}

#[tokio::test]
async fn a_device_waits_for_the_next_change() {
    let (state, own, _, _dir) = rig().await;
    *own.listed.lock().unwrap() = vec![listed("t1", "running")];
    let first = live(&state, "").await;
    let asked = Instant::now();
    let same = live(&state, &format!("?since={}&wait=1", first.revision)).await;
    assert_eq!(same.revision, first.revision);
    assert!(asked.elapsed() >= Duration::from_secs(1));

    let (waiting, since) = (state.clone(), first.revision.clone());
    let next =
        tokio::spawn(async move { live(&waiting, &format!("?since={since}&wait=20")).await });
    tokio::time::sleep(Duration::from_millis(200)).await;
    *own.listed.lock().unwrap() = vec![listed("t1", "completed")];
    let next = next.await.unwrap();
    assert_ne!(next.revision, first.revision);
    assert!(next.threads.is_empty());
}

#[tokio::test]
async fn a_machine_that_does_not_answer_is_named() {
    let (state, own, mini, _dir) = rig().await;
    *own.listed.lock().unwrap() = vec![listed("t1", "running")];
    mini.list_down
        .store(true, std::sync::atomic::Ordering::SeqCst);
    let link = ("demo-mm".into(), "unreachable".into(), mini.clone());
    own.links.lock().unwrap().insert("env-mini".into(), link);
    let now = live(&state, "").await;
    assert_eq!(
        (now.answered, now.unanswered),
        (vec!["demo-server".into()], vec!["demo-mm".into()])
    );
    assert_eq!(now.threads.len(), 1);
}

#[tokio::test]
async fn a_threads_steps_come_from_t3() {
    let (state, _, mini, _dir) = rig().await;
    let prompt = format!(
        "Prism, the owner's alert and operations app, started you.\n{}\n\nFix the build",
        crate::agent_status::MCP_PROMPT_NOTE
    );
    let items = json!([
        {"itemId": "2", "position": 2, "type": "assistant_message", "text": "Done"},
        {"itemId": "1", "position": 1, "type": "user_message", "text": prompt},
    ]);
    let read = json!({"thread": {"status": "completed", "settled": true, "snoozed": false}, "items": items});
    mini.reads.lock().unwrap().insert("t2".into(), read);
    let (status, body) = get(&state, "/v1/threads/t2/activity").await;
    assert_eq!(
        (status, &body["status"]),
        (200, &json!("completed")),
        "{body}"
    );
    assert_eq!(body["putAway"], "settled");
    let texts: Vec<_> = body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|i| &i["text"])
        .collect();
    assert_eq!(texts, ["Fix the build", "Done"]);
    assert_eq!(get(&state, "/v1/threads/nope/activity").await.0, 404);
}

/// T3 lists at most 100 threads a page: one on the second page runs too.
#[tokio::test]
async fn a_long_list_is_read_to_its_end() {
    let (state, own, _, _dir) = rig().await;
    *own.listed.lock().unwrap() = (0..130)
        .map(|n| listed(&format!("t{n}"), "running"))
        .collect();
    let now = live(&state, "").await;
    assert!(now.threads.iter().any(|t| t.thread_id == "t129"));
    assert_eq!(now.threads.len(), 130);
}
