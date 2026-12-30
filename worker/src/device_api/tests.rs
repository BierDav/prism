use super::*;
use crate::auth::device_upload_token;
use crate::config::Config;
use crate::testutil::{FakeT3, serve};
use axum::{Router, body::Body, http::Request};
use http_body_util::BodyExt;
use rocky_prism::PrismClient;
use tower::ServiceExt;

const NOW: i64 = 1_800_000_000;
const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

/// demo-server's `prism host` with its own T3, which links demo-mm.
struct Rig {
    state: AppState,
    router: Router,
    client: Arc<PrismClient>,
    t3: FakeT3,
    linked: FakeT3,
    origin: String,
    _dirs: (tempfile::TempDir, tempfile::TempDir),
}

async fn rig() -> Rig {
    let dirs = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    let client = PrismClient::open_or_create(dirs.0.path().display().to_string(), None);
    let client = Arc::new(client.await.unwrap());
    let (t3, linked) = (FakeT3::default(), FakeT3::default());
    t3.links.lock().unwrap().insert(
        "env-mini".into(),
        ("demo-mm".into(), "reachable".into(), linked.clone()),
    );
    let origin = serve(t3.router()).await;
    let state = state(&client, &origin, dirs.1.path());
    Rig {
        router: crate::http::router(state.clone()),
        state,
        client,
        t3,
        linked,
        origin,
        _dirs: dirs,
    }
}

fn state(client: &Arc<PrismClient>, origin: &str, data: &Path) -> AppState {
    let cfg = json!({
        "cluster_machine": "demo-server",
        "t3_workspace": "/srv/selfhosted-platform",
        "machines": {"demo-server": {"t3_url": "http://127.0.0.1:1"}, "demo-mm": {}},
        "devices": {"demo-pixel": {"key": "k"}},
    });
    let local = crate::host::HostT3 {
        origin: origin.into(),
        mcp_token: Some("t3-token".into()),
        ..Default::default()
    };
    let mut state = AppState::new(Arc::clone(client), Some(KEY.to_vec()))
        .with_node("demo-server")
        .with_config(Arc::new(Config::parse(&cfg.to_string()).unwrap()))
        .with_data_dir(data.into())
        .with_local_t3("demo-server", local);
    state.now_fn = Arc::new(|| NOW);
    state
}

impl Rig {
    async fn post(&self, path: &str, body: Value) -> (u16, Value) {
        let token = device_upload_token(KEY, "demo-pixel").unwrap();
        post_as(&self.router, &token, path, body).await
    }

    /// The host restarted: what it keeps on disk is all it has.
    fn restart(&mut self) {
        self.state = state(&self.client, &self.origin, &self.state.data_dir);
        self.router = crate::http::router(self.state.clone());
    }
}

async fn post_as(router: &Router, token: &str, path: &str, body: Value) -> (u16, Value) {
    let request = Request::post(path)
        .header("authorization", format!("Bearer {token}"))
        .header("content-type", "application/json")
        .body(Body::from(body.to_string()))
        .unwrap();
    let answer = router.clone().oneshot(request).await.unwrap();
    let status = answer.status().as_u16();
    let bytes = answer.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&bytes).unwrap_or_default())
}

fn work(id: &str) -> Value {
    json!({"task": "do", "target": "", "request": "Fix the build", "requestId": id, "projectId": ""})
}

fn thread(t3: &FakeT3, id: &str, read: Value) {
    t3.reads
        .lock()
        .unwrap()
        .insert(id.into(), json!({"thread": read, "items": []}));
}

#[tokio::test]
async fn a_thread_starts_once_however_often_it_is_asked_for() {
    let mut r = rig().await;
    let (status, first) = r.post("/v1/agents", work("r1")).await;
    assert_eq!(status, 201, "{first}");
    assert_eq!(first["agent"]["t3"]["host"], "demo-server");
    assert_eq!(first["agent"]["requestedBy"], "demo-pixel");
    assert_eq!(r.post("/v1/agents", work("r1")).await, (201, first.clone()));
    r.restart();
    assert_eq!(r.post("/v1/agents", work("r1")).await, (201, first.clone()));
    assert_eq!(r.t3.launch_calls(), 1);

    // The result is in Rocky, for every device.
    save_agents(&r.state).await;
    let id = first["agent"]["id"].as_str().unwrap();
    let saved = r.client.get_agent(id).await.unwrap().expect("the agent");
    assert_eq!(saved.request_text, "Fix the build");

    assert_eq!(r.post("/v1/agents", work("r2")).await.0, 201);
    assert_eq!(r.t3.distinct_threads(), 2);
}

#[tokio::test]
async fn everything_works_while_rocky_refuses_every_read_and_write() {
    let r = rig().await;
    r.client.refuse_storage().await.unwrap();
    let (status, started) = r.post("/v1/agents", work("r1")).await;
    assert_eq!(status, 201, "{started}");
    save_agents(&r.state).await;
    assert!(
        !r.state.device_requests.saved.load(Ordering::SeqCst),
        "it is written once the replica takes it"
    );

    thread(&r.t3, "t1", json!({"status": "running", "title": "Docs"}));
    let (status, sent) = r
        .post(
            "/v1/agents/t1/messages",
            json!({"text": "Also the docs", "requestId": "m1"}),
        )
        .await;
    assert_eq!((status, &sent["agent"]["title"]), (200, &json!("Docs")));
    let (status, _) = r
        .post("/v1/agents/t1/stop", json!({"requestId": "s1"}))
        .await;
    assert_eq!((status, r.t3.interrupts.lock().unwrap().len()), (200, 1));

    let asks = json!({"requestId": "q-1", "questions": [
        {"id": "color", "question": "Which?", "options": [{"label": "Red"}, {"label": "Blue"}]}]});
    r.t3.pending
        .lock()
        .unwrap()
        .insert("t1".into(), vec![("q-1".into(), asks)]);
    let body = json!({"answers": {"color": "Blue"}, "threadId": "t1", "requestId": "a1"});
    let (status, answered) = r.post("/v1/questions/q-1/answer", body.clone()).await;
    assert_eq!(status, 200, "{answered}");
    assert_eq!(
        r.t3.responds.lock().unwrap()[0]["answers"],
        json!({"color": "Blue"})
    );
    assert_eq!(r.post("/v1/questions/q-1/answer", body).await.0, 404);
}

/// T3 started the thread and its answer got lost: the repeat finds it, also
/// after the host restarted.
#[tokio::test]
async fn a_launch_without_an_answer_is_found_again() {
    let mut r = rig().await;
    r.t3.lose_launch_reply.store(true, Ordering::SeqCst);
    let (status, lost) = r.post("/v1/agents", work("r1")).await;
    assert_eq!((status, &lost["code"]), (504, &json!(UNKNOWN)));
    r.t3.lose_launch_reply.store(false, Ordering::SeqCst);
    r.restart();
    let (status, found) = r.post("/v1/agents", work("r1")).await;
    assert_eq!(status, 201, "{found}");
    assert_eq!((r.t3.launch_calls(), r.t3.distinct_threads()), (1, 1));
}

/// While T3 can't say whether the thread runs, nothing is launched.
#[tokio::test]
async fn an_unknown_launch_waits_for_t3() {
    let r = rig().await;
    r.t3.lose_launch_reply.store(true, Ordering::SeqCst);
    r.post("/v1/agents", work("r1")).await;
    r.t3.lose_launch_reply.store(false, Ordering::SeqCst);
    r.t3.list_down.store(true, Ordering::SeqCst);
    let (status, said) = r.post("/v1/agents", work("r1")).await;
    assert_eq!((status, &said["code"]), (504, &json!(UNKNOWN)));
    assert_eq!(r.t3.launch_calls(), 1);
}

#[tokio::test]
async fn a_device_that_hangs_up_still_gets_its_thread() {
    let r = rig().await;
    let asked = r.post("/v1/agents", work("r1"));
    let _ = timeout(Duration::from_millis(1), asked).await;
    let (status, _) = r.post("/v1/agents", work("r1")).await;
    assert_eq!((status, r.t3.launch_calls()), (201, 1));
}

#[tokio::test]
async fn t3s_refusal_is_final_and_a_t3_that_is_away_is_not() {
    let r = rig().await;
    let fails = |code: &str| {
        let failure = (code.to_string(), "No such model.".to_string());
        r.t3.failing_tools
            .lock()
            .unwrap()
            .insert("t3_thread_launch".into(), failure);
    };
    fails("model_unavailable");
    let refused = (409, json!({"error": "No such model.", "code": "refused"}));
    assert_eq!(r.post("/v1/agents", work("r1")).await, refused);
    r.t3.failing_tools.lock().unwrap().clear();
    assert_eq!(r.post("/v1/agents", work("r1")).await, refused);
    assert_eq!(r.t3.launch_calls(), 0);

    let mut away = work("r2");
    away["target"] = "demo-mm".into();
    let set = |status: &str| {
        let link = ("demo-mm".into(), status.into(), r.linked.clone());
        r.t3.links.lock().unwrap().insert("env-mini".into(), link);
    };
    set("unreachable");
    let (status, said) = r.post("/v1/agents", away.clone()).await;
    assert_eq!((status, &said["code"]), (503, &json!(NOT_STARTED)));
    set("reachable");
    let (status, started) = r.post("/v1/agents", away).await;
    assert_eq!(status, 201, "{started}");
    assert_eq!(started["agent"]["t3"]["host"], "demo-mm");
    assert_eq!(r.linked.launch_calls(), 1);
}

#[tokio::test]
async fn a_message_follows_a_thread_t3_moved() {
    let r = rig().await;
    let moved = json!({"environmentId": "env-mini", "label": "demo-mm", "threadId": "t2"});
    thread(&r.t3, "t1", json!({"status": "idle", "movedTo": moved}));
    thread(
        &r.linked,
        "t2",
        json!({"status": "running", "title": "Docs"}),
    );
    let body = json!({"text": "Go on", "requestId": "m1"});
    let (status, sent) = r.post("/v1/agents/t1/messages", body).await;
    assert_eq!((status, &sent["agent"]["id"]), (200, &json!("t2")));
    let sends = r.linked.sends.lock().unwrap().clone();
    assert_eq!((sends.len(), &sends[0].1["threadId"]), (1, &json!("t2")));
    assert!(r.t3.sends.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_message_takes_its_attachments_once() {
    let r = rig().await;
    thread(&r.t3, "t1", json!({"status": "idle"}));
    let id = crate::auth::sign_attachment_ref(KEY, "t1", "pending-1").unwrap();
    let body = json!({"text": "Look", "requestId": "m1", "attachments": [
        {"id": id, "name": "a.png", "mimeType": "image/png", "sizeBytes": 3, "type": "image"}]});
    for _ in 0..2 {
        assert_eq!(r.post("/v1/agents/t1/messages", body.clone()).await.0, 200);
    }
    let sends = r.t3.sends.lock().unwrap().clone();
    assert_eq!(sends.len(), 1);
    assert_eq!(sends[0].0, "t3_thread_send_attachments");
    assert_eq!(sends[0].1["attachments"][0]["id"], "pending-1");

    // Another thread's reference is not used.
    thread(&r.t3, "t2", json!({"status": "idle"}));
    assert_eq!(r.post("/v1/agents/t2/messages", body).await.0, 200);
    let sends = r.t3.sends.lock().unwrap().clone();
    assert_eq!((sends.len(), sends[1].0.as_str()), (2, "t3_thread_send"));
    let text = sends[1].1["message"].as_str().unwrap();
    assert!(text.ends_with(agents::ATTACHMENTS_MISSING), "{text}");
}

#[tokio::test]
async fn an_ended_thread_is_not_stopped_and_an_unknown_one_is_not_found() {
    let r = rig().await;
    thread(&r.t3, "t1", json!({"status": "completed"}));
    let stop = json!({"requestId": "s1"});
    assert_eq!(r.post("/v1/agents/t1/stop", stop.clone()).await.0, 200);
    assert!(r.t3.interrupts.lock().unwrap().is_empty());
    let (status, said) = r.post("/v1/agents/nope/stop", stop).await;
    assert_eq!((status, &said["code"]), (404, &json!("not_found")));
}

#[tokio::test]
async fn only_the_owners_devices_and_dev_hosts_may_ask() {
    let r = rig().await;
    let stranger = device_upload_token(KEY, "stranger").unwrap();
    let machine = crate::auth::machine_token(KEY, "demo-web").unwrap();
    for token in ["", "x", &stranger, &machine] {
        for path in [
            "/v1/agents",
            "/v1/agents/t1/messages",
            "/v1/agents/t1/stop",
            "/v1/questions/q/answer",
        ] {
            let (status, _) = post_as(&r.router, token, path, work("r1")).await;
            assert!(matches!(status, 401 | 403), "{path}: {status}");
        }
    }
    assert_eq!(r.t3.launch_calls(), 0);
}

#[test]
fn the_files_are_the_users_own() {
    use std::os::unix::fs::PermissionsExt;
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("kept/x.json");
    write_private(&file, "one").unwrap();
    write_private(&file, "two").unwrap();
    assert_eq!(std::fs::read_to_string(&file).unwrap(), "two");
    let mode = |p: &Path| std::fs::metadata(p).unwrap().permissions().mode() & 0o777;
    assert_eq!(
        (mode(&file), mode(&dir.path().join("kept"))),
        (0o600, 0o700)
    );
    assert_eq!(
        std::fs::read_dir(dir.path().join("kept")).unwrap().count(),
        1
    );
}
