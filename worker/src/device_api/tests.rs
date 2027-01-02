use super::*;
use crate::auth::device_upload_token;
use crate::config::Config;
use crate::testutil::{FakeT3, serve};
use axum::{Router, body::Body, http::Request};
use http_body_util::BodyExt;
use prism_state::PrismClient;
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
    let (status, first) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!(status, 201, "{first}");
    assert_eq!(first["agent"]["t3"]["host"], "demo-server");
    assert_eq!(first["agent"]["requestedBy"], "demo-pixel");
    assert_eq!(
        r.post("/v1/threads/start", work("r1")).await,
        (201, first.clone())
    );
    r.restart();
    assert_eq!(
        r.post("/v1/threads/start", work("r1")).await,
        (201, first.clone())
    );
    assert_eq!(r.t3.launch_calls(), 1);

    // The host saves the result to its local database.
    save_agents(&r.state).await;
    let id = first["agent"]["id"].as_str().unwrap();
    let saved = r.client.get_agent(id).await.unwrap().expect("the agent");
    assert_eq!(saved.request_text, "Fix the build");

    assert_eq!(r.post("/v1/threads/start", work("r2")).await.0, 201);
    assert_eq!(r.t3.distinct_threads(), 2);
}

#[tokio::test]
async fn direct_requests_survive_unavailable_local_storage() {
    let mut r = rig().await;
    r.client.refuse_storage().await.unwrap();
    let (status, started) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!(status, 201, "{started}");
    save_agents(&r.state).await;
    assert!(
        !r.state.device_requests.saved.load(Ordering::SeqCst),
        "the journal must remain pending while SQLite is unavailable"
    );

    thread(&r.t3, "t1", json!({"status": "running", "title": "Docs"}));
    let (status, sent) = r
        .post(
            "/v1/threads/t1/messages",
            json!({"text": "Also the docs", "requestId": "m1"}),
        )
        .await;
    assert_eq!((status, &sent["agent"]["title"]), (200, &json!("Docs")));
    let (status, _) = r
        .post("/v1/threads/t1/stop", json!({"requestId": "s1"}))
        .await;
    assert_eq!((status, r.t3.interrupts.lock().unwrap().len()), (200, 1));

    let asks = json!({"requestId": "q-1", "questions": [
        {"id": "color", "question": "Which?", "options": [{"label": "Red"}, {"label": "Blue"}]}]});
    r.t3.pending
        .lock()
        .unwrap()
        .insert("t1".into(), vec![("q-1".into(), asks)]);
    let body = json!({"answers": {"color": "Blue"}, "requestId": "a1"});
    let (status, answered) = r
        .post("/v1/threads/t1/questions/q-1/answer", body.clone())
        .await;
    assert_eq!(status, 200, "{answered}");
    assert_eq!(
        r.t3.responds.lock().unwrap()[0]["answers"],
        json!({"color": "Blue"})
    );
    assert_eq!(
        r.post("/v1/threads/t1/questions/q-1/answer", body).await.0,
        404
    );
    // Restore storage and restart with only the persisted journal available.
    let file = file_of(&r.state, &agent_request_key("demo-pixel", "r1"));
    let pending = read_entry(&file).unwrap().unwrap();
    assert!(!pending.saved);
    let thread_id = pending.agent.unwrap().thread_id;
    r.client = Arc::new(
        PrismClient::open_or_create(r._dirs.0.path().display().to_string(), None)
            .await
            .unwrap(),
    );
    r.restart();
    save_agents(&r.state).await;
    assert!(read_entry(&file).unwrap().unwrap().saved);
    assert!(r.client.get_agent(&thread_id).await.unwrap().is_some());
    let (status, replay) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!(status, 201);
    assert_eq!(replay["agent"]["id"], thread_id);
    assert_eq!(r.t3.launch_calls(), 1);
}

/// T3 started the thread and its answer got lost: the repeat finds it, also
/// after the host restarted.
#[tokio::test]
async fn a_launch_without_an_answer_is_found_again() {
    let mut r = rig().await;
    r.t3.lose_launch_reply.store(true, Ordering::SeqCst);
    let (status, lost) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!((status, &lost["code"]), (504, &json!(UNKNOWN)));
    r.t3.lose_launch_reply.store(false, Ordering::SeqCst);
    r.restart();
    let (status, found) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!(status, 201, "{found}");
    assert_eq!((r.t3.launch_calls(), r.t3.distinct_threads()), (1, 1));
}

/// While T3 can't say whether the thread runs, nothing is launched.
#[tokio::test]
async fn an_unknown_launch_waits_for_t3() {
    let r = rig().await;
    r.t3.lose_launch_reply.store(true, Ordering::SeqCst);
    r.post("/v1/threads/start", work("r1")).await;
    r.t3.lose_launch_reply.store(false, Ordering::SeqCst);
    r.t3.list_down.store(true, Ordering::SeqCst);
    let (status, said) = r.post("/v1/threads/start", work("r1")).await;
    assert_eq!((status, &said["code"]), (504, &json!(UNKNOWN)));
    assert_eq!(r.t3.launch_calls(), 1);
}

#[tokio::test]
async fn a_device_that_hangs_up_still_gets_its_thread() {
    let r = rig().await;
    let asked = r.post("/v1/threads/start", work("r1"));
    let _ = timeout(Duration::from_millis(1), asked).await;
    let (status, _) = r.post("/v1/threads/start", work("r1")).await;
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
    assert_eq!(r.post("/v1/threads/start", work("r1")).await, refused);
    r.t3.failing_tools.lock().unwrap().clear();
    assert_eq!(r.post("/v1/threads/start", work("r1")).await, refused);
    assert_eq!(r.t3.launch_calls(), 0);

    let mut away = work("r2");
    away["target"] = "demo-mm".into();
    let set = |status: &str| {
        let link = ("demo-mm".into(), status.into(), r.linked.clone());
        r.t3.links.lock().unwrap().insert("env-mini".into(), link);
    };
    set("unreachable");
    let (status, said) = r.post("/v1/threads/start", away.clone()).await;
    assert_eq!((status, &said["code"]), (503, &json!(NOT_STARTED)));
    set("reachable");
    let (status, started) = r.post("/v1/threads/start", away).await;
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
    let (status, sent) = r.post("/v1/threads/t1/messages", body).await;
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
        assert_eq!(r.post("/v1/threads/t1/messages", body.clone()).await.0, 200);
    }
    let sends = r.t3.sends.lock().unwrap().clone();
    assert_eq!(sends.len(), 1);
    assert_eq!(sends[0].0, "t3_thread_send_attachments");
    assert_eq!(sends[0].1["attachments"][0]["id"], "pending-1");

    // Another thread's reference is not used.
    thread(&r.t3, "t2", json!({"status": "idle"}));
    let mut other = body;
    other["requestId"] = "m2".into();
    assert_eq!(r.post("/v1/threads/t2/messages", other).await.0, 200);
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
    assert_eq!(r.post("/v1/threads/t1/stop", stop.clone()).await.0, 200);
    assert!(r.t3.interrupts.lock().unwrap().is_empty());
    let (status, said) = r.post("/v1/threads/nope/stop", stop).await;
    assert_eq!((status, &said["code"]), (404, &json!("not_found")));
}

/// Snoozing for three days, settling and the rest are T3's own commands, on
/// the machine that has the thread, and without the replica.
#[tokio::test]
async fn a_thread_is_organized_where_it_is() {
    let r = rig().await;
    thread(&r.t3, "t1", json!({"status": "completed", "title": "Fix"}));
    thread(&r.linked, "far", json!({"status": "running"}));
    r.client.refuse_storage().await.unwrap();
    let until = "2027-01-18T10:00:00+02:00";
    let snooze = json!({"action": "snooze", "snoozedUntil": until});
    let (status, said) = r.post("/v1/threads/t1/organize", snooze).await;
    assert_eq!((status, &said["title"]), (200, &json!("Fix")), "{said}");
    for body in [
        json!({"action": "snooze"}),
        json!({"action": "settle"}),
        json!({"action": "archive"}),
        json!({"action": "rename", "title": " Fix the build "}),
    ] {
        let (status, said) = r.post("/v1/threads/t1/organize", body).await;
        assert_eq!(status, 200, "{said}");
    }
    let organize = |args: Value| ("t3_thread_organize".to_string(), args);
    assert_eq!(
        *r.t3.organized.lock().unwrap(),
        [
            organize(json!({"action": "snooze", "threadId": "t1",
                "snoozedUntil": "2027-01-18T08:00:00.000Z"})),
            organize(json!({"action": "snooze", "threadId": "t1"})),
            organize(json!({"action": "settle", "threadId": "t1"})),
            organize(json!({"action": "archive", "threadId": "t1"})),
            (
                "t3_thread_update".to_string(),
                json!({"action": "rename", "threadId": "t1", "title": "Fix the build"})
            ),
        ]
    );
    let pin = json!({"action": "pin"});
    assert_eq!(r.post("/v1/threads/far/organize", pin).await.0, 200);
    assert_eq!(r.linked.organized.lock().unwrap().len(), 1);
}

/// What T3 refuses comes back in its words, and what its apps don't offer
/// isn't sent at all.
#[tokio::test]
async fn a_thread_that_cannot_be_organized_so_says_why() {
    let r = rig().await;
    thread(&r.t3, "t1", json!({"status": "running"}));
    for body in [
        json!({"action": "delete"}),
        json!({"action": "rename", "title": " "}),
        json!({"action": "snooze", "snoozedUntil": "in three days"}),
        json!({"action": "snooze", "snoozedUntil": "2027-01-01T00:00:00Z"}),
        json!({"action": "settle", "snoozedUntil": "2027-02-01T00:00:00Z"}),
    ] {
        let (status, said) = r.post("/v1/threads/t1/organize", body).await;
        assert_eq!((status, &said["code"]), (400, &json!("invalid")), "{said}");
    }
    let archive = json!({"action": "archive"});
    let (status, said) = r.post("/v1/threads/t1/organize", archive).await;
    assert_eq!((status, &said["code"]), (409, &json!("refused")), "{said}");
    assert!(r.t3.organized.lock().unwrap().is_empty());

    let why = "Thread t1 is still running. Stop it before settling.";
    let fail = |code: &str, message: &str| {
        let failure = (code.to_string(), message.to_string());
        let mut failing = r.t3.failing_tools.lock().unwrap();
        failing.insert("t3_thread_organize".into(), failure);
    };
    let settle = json!({"action": "settle"});
    fail("orchestration_error", why);
    let (status, said) = r.post("/v1/threads/t1/organize", settle.clone()).await;
    assert_eq!((status, &said["error"]), (409, &json!(why)));
    fail("unavailable", "Try later.");
    let (status, said) = r.post("/v1/threads/t1/organize", settle.clone()).await;
    assert_eq!((status, &said["code"]), (504, &json!("unknown")), "{said}");
    let (status, _) = r.post("/v1/threads/nope/organize", settle).await;
    assert_eq!(status, 404);
}

#[tokio::test]
async fn only_the_owners_devices_and_dev_hosts_may_ask() {
    let r = rig().await;
    let stranger = device_upload_token(KEY, "stranger").unwrap();
    let machine = crate::auth::machine_token(KEY, "demo-web").unwrap();
    for token in ["", "x", &stranger, &machine] {
        for path in [
            "/v1/threads/start",
            "/v1/threads/t1/messages",
            "/v1/threads/t1/stop",
            "/v1/threads/t1/organize",
            "/v1/threads/t1/questions/q/answer",
        ] {
            let (status, _) = post_as(&r.router, token, path, work("r1")).await;
            assert!(matches!(status, 401 | 403), "{path}: {status}");
        }
    }
    assert_eq!(r.t3.launch_calls(), 0);
}

/// The result of an answer is in Rocky: the question closes on every device,
/// also when T3 says it is no longer asked.
#[tokio::test]
async fn an_answer_closes_the_questions_row() {
    let r = rig().await;
    thread(&r.t3, "t1", json!({"status": "running"}));
    let asks = json!({"requestId": "q-1", "questions": [{"id": "color", "question": "Which?"}]});
    let pending = vec![("q-1".to_string(), asks.clone())];
    r.t3.pending.lock().unwrap().insert("t1".into(), pending);
    for id in ["q-1", "q-gone", "q-other"] {
        let row = prism_state::QuestionRow {
            question_id: id.into(),
            thread_id: "t1".into(),
            payload: asks.to_string(),
            state: "open".into(),
            ..Default::default()
        };
        r.client.upsert_open_question(&row).await.unwrap();
    }
    for (id, status) in [("q-1", 200), ("q-gone", 404)] {
        let path = format!("/v1/threads/t1/questions/{id}/answer");
        let body = json!({"answers": {"color": "Blue"}, "requestId": id});
        assert_eq!(r.post(&path, body).await.0, status);
    }
    for _ in 0..100 {
        let open = r.client.list_open_questions().await.unwrap();
        if open.len() == 1 {
            assert_eq!(open[0].question_id, "q-other");
            return;
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    panic!("the questions stay open");
}

/// An `auto` thread starts where T3's Auto puts it, here a machine only this
/// host's T3 links, marked so that Auto may move it on.
#[tokio::test]
async fn an_auto_thread_starts_where_t3_puts_it() {
    let r = rig().await;
    *r.t3.place.lock().unwrap() = Some(json!({
        "environmentId": "env-mini", "label": "demo-mm",
        "projectId": "project-platform", "autoPlaced": true,
    }));
    let mut auto = work("r1");
    auto["target"] = AUTO_CHOICE.into();
    auto["projectId"] = "repo:gitea.example.org/x/selfhosted-platform".into();
    let (status, body) = r.post("/v1/threads/start", auto).await;
    assert_eq!(status, 201, "{body}");
    assert_eq!(body["agent"]["t3"]["host"], "demo-mm");
    let sent = r.linked.launches.lock().unwrap().clone();
    assert_eq!((sent.len(), r.t3.launch_calls()), (1, 0), "{sent:?}");
    assert_eq!(sent[0]["projectId"], "project-platform");
    assert_eq!(sent[0]["autoPlaced"], true);
}

/// The owner's default model and the projects count also while the replica
/// is stuck. Without them only `auto` waits: a launch must not guess.
#[tokio::test]
async fn a_stuck_replica_leaves_the_choices_it_last_had() {
    let mut r = rig().await;
    let model = json!({"instanceId": "codex", "model": "demo-model"});
    let setting = model.to_string();
    let set = r.client.set_setting(agents::MODEL_SETTING, &setting, NOW);
    set.await.unwrap();
    choices(&r.state).await;
    r.client.refuse_storage().await.unwrap();
    r.restart();
    assert_eq!(r.post("/v1/threads/start", work("r1")).await.0, 201);
    let launched = r.t3.launches.lock().unwrap()[0].clone();
    assert_eq!(launched["modelSelection"], model, "{launched}");

    std::fs::remove_file(r.state.data_dir.join(PROJECTS_FILE)).unwrap();
    let mut auto = work("r2");
    auto["projectId"] = AUTO_CHOICE.into();
    let (status, body) = r.post("/v1/threads/start", auto).await;
    assert_eq!((status, &body["code"]), (503, &json!("not_started")));
    assert_eq!(r.t3.launch_calls(), 1);
}

/// Nothing starts that a repeat couldn't find again, and another host may
/// take the request.
#[tokio::test]
async fn a_host_that_cannot_write_starts_nothing() {
    use std::os::unix::fs::PermissionsExt;
    let r = rig().await;
    let dir = r.state.data_dir.join(DIR);
    std::fs::create_dir_all(&dir).unwrap();
    let mode = |mode| std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(mode));
    mode(0o500).unwrap();
    let (status, body) = r.post("/v1/threads/start", work("r1")).await;
    mode(0o700).unwrap();
    assert_eq!((status, &body["code"]), (503, &json!("not_started")));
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

/// A real T3 behind a replica that refuses every read and write.
struct RealT3 {
    host: String,
    client: Arc<PrismClient>,
    cfg: Value,
    data: tempfile::TempDir,
    _dir: tempfile::TempDir,
}

impl RealT3 {
    fn env(k: &str) -> String {
        std::env::var(k).unwrap_or_else(|_| panic!("{k} is not set"))
    }

    async fn new() -> Self {
        let (dir, data) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None);
        let client = Arc::new(client.await.unwrap());
        client.refuse_storage().await.unwrap();
        // The test's own device, and nothing else of the machine's config.
        let cfg = std::fs::read_to_string(Self::env("LIVE_T3_CONFIG")).unwrap();
        let mut cfg: Value = serde_json::from_str(&cfg).unwrap();
        cfg["devices"] = json!({"demo-pixel": {"key": "k"}});
        Self {
            host: Self::env("LIVE_T3_HOST"),
            client,
            cfg,
            data,
            _dir: dir,
        }
    }

    /// A host that just started.
    fn router(&self) -> Router {
        let token = std::fs::read_to_string(Self::env("LIVE_T3_TOKEN_FILE")).unwrap();
        let local = crate::host::HostT3 {
            origin: Self::env("LIVE_T3_URL"),
            mcp_token: Some(token.trim().into()),
            ..Default::default()
        };
        crate::http::router(
            AppState::new(Arc::clone(&self.client), Some(KEY.to_vec()))
                .with_node(&self.host)
                .with_config(Arc::new(Config::parse(&self.cfg.to_string()).unwrap()))
                .with_data_dir(self.data.path().into())
                .with_local_t3(&self.host, local),
        )
    }
}

/// As `real_t3_starts_…` below: starts one small thread, does everything
/// `organize` can do to it, and leaves it archived.
#[tokio::test]
#[ignore = "needs a real T3"]
async fn real_t3_organizes_a_thread_without_the_replica() {
    let t3 = RealT3::new().await;
    let device = device_upload_token(KEY, "demo-pixel").unwrap();
    let ask = async |path: &str, body: Value| {
        let (status, said) = post_as(&t3.router(), &device, path, body.clone()).await;
        eprintln!("{path} {body}: {status} {}", said["error"]);
        (status, said)
    };
    let work = json!({"task": "do", "target": t3.host, "projectId": "",
        "request": "This is a test of Prism's direct requests. Change nothing. Run `sleep 15`, then say done.",
        "requestId": format!("live-o-{}", chrono::Utc::now().timestamp())});
    let (status, started) = ask("/v1/threads/start", work).await;
    assert_eq!(status, 201, "{started}");
    let id = started["agent"]["id"].as_str().unwrap();
    let path = format!("/v1/threads/{id}/organize");
    let settle = json!({"action": "settle"});
    // T3 refuses while it runs, and says so; then its turn ends.
    let (status, said) = ask(&path, settle.clone()).await;
    assert_eq!((status, &said["code"]), (409, &json!("refused")), "{said}");
    let archive = json!({"action": "archive"});
    assert_eq!(ask(&path, archive.clone()).await.0, 409);
    let mut settled = false;
    for _ in 0..30 {
        tokio::time::sleep(Duration::from_secs(2)).await;
        settled = ask(&path, settle.clone()).await.0 == 200;
        if settled {
            break;
        }
    }
    assert!(settled, "it was never settled");
    let in_days = |n| (chrono::Utc::now() + chrono::Duration::days(n)).to_rfc3339();
    for body in [
        json!({"action": "unsettle"}),
        json!({"action": "regenerate_title"}),
        json!({"action": "rename", "title": "Prism organize test"}),
        json!({"action": "pin"}),
        json!({"action": "unpin"}),
        json!({"action": "snooze", "snoozedUntil": in_days(3)}),
        json!({"action": "unsnooze"}),
        json!({"action": "mark_unread"}),
        archive.clone(),
        json!({"action": "unarchive"}),
        archive,
    ] {
        assert_eq!(ask(&path, body).await.0, 200);
    }
}

/// The real wire, against a real T3 with a replica that refuses every read
/// and write (opt-in; it starts one small thread and stops it):
///
/// ```sh
/// LIVE_T3_URL=http://127.0.0.1:3773 LIVE_T3_TOKEN_FILE=… LIVE_T3_HOST=demo-server \
/// LIVE_T3_CONFIG=/etc/prism/config.json \
///   cargo test -p prism-worker --lib device_api::tests::real_t3 -- --ignored --nocapture
/// ```
#[tokio::test]
#[ignore = "needs a real T3"]
async fn real_t3_starts_messages_and_stops_a_thread_without_the_replica() {
    let t3 = RealT3::new().await;
    let (host, data) = (t3.host.clone(), &t3.data);
    let router = || t3.router();
    let device = device_upload_token(KEY, "demo-pixel").unwrap();
    let run = chrono::Utc::now().timestamp();
    let ask = async |what: &str, path: &str, body: Value| {
        let began = std::time::Instant::now();
        let (status, said) = post_as(&router(), &device, path, body).await;
        eprintln!(
            "{what}: {status} in {:?} {}",
            began.elapsed(),
            said["error"]
        );
        (status, said)
    };
    let work = json!({"task": "do", "target": host, "projectId": "",
        "request": "This is a test of Prism's direct requests. Change nothing. Run `sleep 60`, then say done.",
        "requestId": format!("live-{run}")});
    let (status, first) = ask("start", "/v1/threads/start", work.clone()).await;
    assert_eq!(status, 201, "{first}");
    let id = first["agent"]["id"].as_str().unwrap().to_string();
    eprintln!("thread {id}");
    // Every call here is a host that just restarted. This one also lost its answer.
    for file in std::fs::read_dir(data.path().join(DIR)).unwrap().flatten() {
        let mut entry = read_entry(&file.path()).unwrap().unwrap();
        entry.agent = None;
        write_entry(&file.path(), &entry).unwrap();
    }
    let (_, again) = ask("start again", "/v1/threads/start", work).await;
    assert_eq!(again["agent"]["id"], *id, "the same thread");
    let message = json!({"text": "Say done now.", "requestId": format!("live-m-{run}")});
    let path = format!("/v1/threads/{id}/messages");
    for what in ["message", "message again"] {
        assert_eq!(ask(what, &path, message.clone()).await.0, 200);
    }
    let live = |id: String| {
        let request = Request::get("/v1/threads/live")
            .header("authorization", format!("Bearer {device}"))
            .body(Body::empty())
            .unwrap();
        let router = router();
        async move {
            let answer = router.oneshot(request).await.unwrap();
            let bytes = answer.into_body().collect().await.unwrap().to_bytes();
            let live: Value = serde_json::from_slice(&bytes).unwrap();
            live["threads"].to_string().contains(&id)
        }
    };
    assert!(live(id.clone()).await, "it runs, live");
    let stop = json!({"requestId": format!("live-s-{run}")});
    assert_eq!(
        ask("stop", &format!("/v1/threads/{id}/stop"), stop).await.0,
        200
    );
    for _ in 0..20 {
        if !live(id.clone()).await {
            return;
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    panic!("it still runs");
}

#[tokio::test]
async fn remote_launch_survives_owner_outage_and_replay_preserves_progress() {
    let mut peer = rig().await;
    let owner = rig().await;
    let cfg = Config::parse(
        &json!({
            "dev_hosts": {"demo-server":"100.64.0.3"},
            "machines": {"demo-server":{}, "demo-owner":{}}
        })
        .to_string(),
    )
    .unwrap();
    let mut primary = owner
        .state
        .clone()
        .with_node("demo-owner")
        .with_config(Arc::new(cfg));
    primary.owner = crate::owner::Owner::from_config("demo-owner", &primary.cfg, |k| {
        (k == "PRISM_REQUIRE_IMPORT").then(|| "1".into())
    });
    let router = crate::http::api_routes(primary);
    let url = serve(router.clone()).await;
    let configure = |state: &mut AppState| {
        state.owner = crate::owner::Owner::from_config(&state.node, &state.cfg, |k| match k {
            "PRISM_JOB_OWNER" => Some("demo-owner".into()),
            "PRISM_OWNER_URL" => Some(url.clone()),
            _ => None,
        });
    };
    configure(&mut peer.state);
    peer.router = crate::http::router(peer.state.clone());
    let (status, result) = peer.post("/v1/threads/start", work("remote1")).await;
    assert_eq!(status, 201, "{result}");
    save_agents(&peer.state).await;
    let file = file_of(&peer.state, &agent_request_key("demo-pixel", "remote1"));
    let pending = read_entry(&file).unwrap().unwrap();
    assert!(!pending.saved);
    let agent = pending.agent.as_ref().unwrap();
    assert!(
        owner
            .client
            .get_agent(&agent.thread_id)
            .await
            .unwrap()
            .is_none()
    );
    owner.client.mark_import_complete().await.unwrap();
    for token in [
        crate::auth::machine_token(KEY, "demo-server").unwrap(),
        device_upload_token(KEY, "demo-pixel").unwrap(),
        crate::auth::host_sync_token(KEY, "unconfigured").unwrap(),
    ] {
        assert_eq!(
            post_as(&router, &token, STARTED_ROUTE, json!(agent))
                .await
                .0,
            401
        );
    }
    peer.restart();
    configure(&mut peer.state);
    save_agents(&peer.state).await;
    assert!(read_entry(&file).unwrap().unwrap().saved);
    assert_eq!(
        owner
            .client
            .get_agent(&agent.thread_id)
            .await
            .unwrap()
            .as_ref(),
        Some(agent)
    );
    let pushes = owner.client.pending_pushes().await.unwrap();
    assert_eq!(pushes.len(), 1);
    assert_eq!(pushes[0].kind, "agent.started");
    owner.client.settle_push(&pushes[0].key, NOW).await.unwrap();
    let mut finished = agent.clone();
    finished.state = "done".into();
    owner.client.save_agent(&finished).await.unwrap();
    // A lost acknowledgement can leave the same journal entry on disk.
    write_entry(&file, &pending).unwrap();
    peer.restart();
    configure(&mut peer.state);
    save_agents(&peer.state).await;
    assert!(read_entry(&file).unwrap().unwrap().saved);
    assert_eq!(
        owner.client.get_agent(&agent.thread_id).await.unwrap(),
        Some(finished)
    );
    assert!(owner.client.pending_pushes().await.unwrap().is_empty());
    assert!(peer.client.pending_pushes().await.unwrap().is_empty());
    assert_eq!(peer.t3.launch_calls(), 1);
}

#[tokio::test]
async fn peer_preserves_launch_context_across_owner_outages_and_restart() {
    use std::os::unix::fs::PermissionsExt;
    let mut peer = rig().await;
    let owner = rig().await;
    let cfg = Config::parse(
        &json!({
            "dev_hosts": {"demo-server":"100.64.0.3"},
            "machines": {"demo-server":{}, "demo-owner":{}}
        })
        .to_string(),
    )
    .unwrap();
    let primary = owner
        .state
        .clone()
        .with_node("demo-owner")
        .with_config(Arc::new(cfg));
    let router = crate::http::api_routes(primary);
    let url = serve(router.clone()).await;
    let configure = |state: &mut AppState, url: &str| {
        state.owner = crate::owner::Owner::from_config(&state.node, &state.cfg, |key| match key {
            "PRISM_JOB_OWNER" => Some("demo-owner".into()),
            "PRISM_OWNER_URL" => Some(url.to_owned()),
            _ => None,
        });
    };
    let session = prism_state::T3SessionRow {
        machine: "demo-mm".into(),
        origin: "http://127.0.0.1:3773".into(),
        token: "fixture-only".into(),
        expires_at: NOW + 3600,
        ..Default::default()
    };
    let project = ProjectRow {
        project_id: "host:demo-mm/project".into(),
        name: "Remote".into(),
        ..Default::default()
    };
    let model = json!({"model":"demo-model"}).to_string();
    owner.client.upsert_t3_session(&session).await.unwrap();
    owner
        .client
        .replace_projects(std::slice::from_ref(&project))
        .await
        .unwrap();
    owner
        .client
        .set_setting(agents::MODEL_SETTING, &model, NOW)
        .await
        .unwrap();
    for token in [
        crate::auth::machine_token(KEY, "demo-server").unwrap(),
        device_upload_token(KEY, "demo-pixel").unwrap(),
    ] {
        let req = Request::get(CACHE_ROUTE)
            .header("authorization", format!("Bearer {token}"))
            .body(Body::empty())
            .unwrap();
        assert_eq!(
            router.clone().oneshot(req).await.unwrap().status(),
            StatusCode::UNAUTHORIZED
        );
    }
    configure(&mut peer.state, &url);
    refresh_launch_context(&peer.state).await.unwrap();
    assert!(peer.client.list_t3_sessions().await.unwrap().is_empty());
    assert!(peer.client.list_projects().await.unwrap().is_empty());
    let files = [thread_reach::SESSIONS_FILE, PROJECTS_FILE, MODEL_FILE];
    let snapshot = |state: &AppState| {
        files.map(|name| {
            let path = state.data_dir.join(name);
            assert_eq!(
                std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
                0o600
            );
            std::fs::read(path).unwrap()
        })
    };
    let initial = snapshot(&peer.state);
    peer.restart();
    configure(&mut peer.state, "http://127.0.0.1:1");
    assert!(refresh_launch_context(&peer.state).await.is_err());
    assert_eq!(
        thread_reach::paired_sessions(&peer.state).await,
        vec![session]
    );
    assert_eq!(choices(&peer.state).await, (Some(vec![project]), model));
    assert_eq!(snapshot(&peer.state), initial);
    owner
        .client
        .set_setting(agents::MODEL_SETTING, "updated", NOW + 1)
        .await
        .unwrap();
    configure(&mut peer.state, &url);
    refresh_launch_context(&peer.state).await.unwrap();
    assert_eq!(choices(&peer.state).await.1, "updated");
}
