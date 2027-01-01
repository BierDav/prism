//! A device's direct line to the Prism hosts (`Client::use_hosts`): what it
//! asks of which host, what waits, and what is never asked twice.

use axum::{
    Json, Router,
    body::Bytes,
    extract::State,
    http::{HeaderMap, StatusCode, Uri},
    response::{IntoResponse, Response},
    routing::get,
};
use prism_client::{ApiRequest, Client, open_client};
use prism_state::{AgentRow, PrismClient};
use serde_json::{Value, json};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// A host that gives its scripted answers in turn, the last one for good.
#[derive(Clone, Default)]
struct Host {
    answers: Arc<Mutex<Vec<(u16, Value)>>>,
    asked: Arc<Mutex<Vec<(String, Value)>>>,
    delay: Arc<Mutex<Duration>>,
    /// Its replica is: `/v1/health` says so.
    stuck: Arc<AtomicBool>,
}

impl Host {
    async fn start(answers: &[(u16, Value)]) -> (Self, String) {
        let host = Self::default();
        *host.answers.lock().unwrap() = answers.to_vec();
        let app = Router::new()
            .route("/v1/health", get(health))
            // It says nothing of what runs: only requests are scripted here.
            .route("/v1/threads/live", get(|| async { StatusCode::NOT_FOUND }))
            .route(
                "/v1/device/api",
                axum::routing::post(|| async { StatusCode::NOT_FOUND }),
            )
            .fallback(ask)
            .with_state(host.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin = format!("http://{}", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await });
        (host, origin)
    }

    fn asked(&self) -> Vec<(String, Value)> {
        self.asked.lock().unwrap().clone()
    }
}

async fn health(State(host): State<Host>) -> Response {
    if host.stuck.load(Ordering::SeqCst) {
        let stuck = Json(json!({"ok": false}));
        return (StatusCode::SERVICE_UNAVAILABLE, stuck).into_response();
    }
    Json(json!({"ok": true})).into_response()
}

async fn ask(State(host): State<Host>, headers: HeaderMap, uri: Uri, body: Bytes) -> Response {
    assert_eq!(headers["authorization"], "Bearer device-token");
    let body = serde_json::from_slice(&body).unwrap_or_default();
    host.asked.lock().unwrap().push((uri.to_string(), body));
    let delay = *host.delay.lock().unwrap();
    tokio::time::sleep(delay).await;
    let (status, body) = {
        let mut answers = host.answers.lock().unwrap();
        if answers.len() > 1 {
            answers.remove(0)
        } else {
            answers[0].clone()
        }
    };
    let status = StatusCode::from_u16(status).unwrap();
    match body {
        Value::Null => status.into_response(),
        body => (status, Json(body)).into_response(),
    }
}

async fn phone(dir: &tempfile::TempDir, hosts: &[&str]) -> Arc<Client> {
    let directory = dir.path().join("client").display().to_string();
    let client = open_client(directory).await.expect("open");
    let hosts = hosts.iter().map(|h| h.to_string()).collect();
    let token = "device-token".to_string();
    client
        .use_hosts(hosts, token, String::new())
        .await
        .expect("hosts");
    client
}

async fn post(client: &Client, path: &str, body: Value, wait: u32) -> (i32, Value) {
    let answer = client
        .call(ApiRequest {
            method: "POST".into(),
            path: path.into(),
            body: Some(body.to_string()),
            device: "demo-pixel".into(),
            cluster_machine: "demo-mm".into(),
            wait_seconds: wait,
            prism_url: String::new(),
        })
        .await;
    (answer.status, serde_json::from_str(&answer.body).unwrap())
}

fn work() -> Value {
    json!({"task": "do", "request": "Fix it", "requestId": "r1", "projectId": ""})
}

fn started() -> (u16, Value) {
    (201, json!({"agent": {"id": "t1", "state": "running"}}))
}

async fn until(what: &str, done: impl Fn() -> bool) {
    for _ in 0..200 {
        if done() {
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("timed out: {what}");
}

#[tokio::test(flavor = "multi_thread")]
async fn requests_go_to_the_first_host_and_keep_their_answer() {
    let dir = tempfile::tempdir().unwrap();
    let (first, a) = Host::start(&[started()]).await;
    let (second, b) = Host::start(&[started()]).await;
    let phone = phone(&dir, &["http://127.0.0.1:1", &a, &b]).await;
    for _ in 0..2 {
        let (status, body) = post(&phone, "/v1/agents", work(), 20).await;
        assert_eq!((status, &body["agent"]["id"]), (201, &json!("t1")));
    }
    let asked = first.asked();
    assert_eq!(asked.len(), 1, "the kept answer is given again: {asked:?}");
    assert_eq!(asked[0].0, "/v1/threads/start");
    assert_eq!(asked[0].1["requestId"], "r1");
    assert!(second.asked().is_empty());

    let path = "/v1/agents/mcp%3Alaunch%3A1/messages";
    let body = json!({"text": " go on ", "requestId": "m1"});
    assert_eq!(post(&phone, path, body, 20).await.0, 201);
    let asked = first.asked();
    assert_eq!(
        (asked[1].0.as_str(), &asked[1].1["text"]),
        ("/v1/threads/mcp%3Alaunch%3A1/messages", &json!("go on"))
    );
}

#[tokio::test(flavor = "multi_thread")]
async fn a_request_made_offline_goes_out_once_a_host_is_back() {
    let dir = tempfile::tempdir().unwrap();
    let away = phone(&dir, &["http://127.0.0.1:1"]).await;
    let (status, body) = post(&away, "/v1/agents", work(), 20).await;
    assert_eq!((status, &body["pending"]), (202, &json!(true)), "{body}");
    away.shutdown().await.unwrap();

    // Another start of the app, with a host in reach.
    let (host, origin) = Host::start(&[started()]).await;
    let back = phone(&dir, &[&origin]).await;
    until("the queue sends it", || host.asked().len() == 1).await;
    let (status, _) = post(&back, "/v1/agents", work(), 20).await;
    assert_eq!((status, host.asked().len()), (201, 1));
}

#[tokio::test(flavor = "multi_thread")]
async fn only_the_host_that_may_have_acted_is_asked_again() {
    let dir = tempfile::tempdir().unwrap();
    let unknown = (
        504,
        json!({"error": "T3 didn't confirm.", "code": "unknown"}),
    );
    let not_started = (503, json!({"error": "T3 is away.", "code": "not_started"}));
    let (first, a) = Host::start(&[unknown, not_started, started()]).await;
    let (second, b) = Host::start(&[started()]).await;
    let phone = phone(&dir, &[&a, &b]).await;
    let (status, body) = post(&phone, "/v1/agents", work(), 20).await;
    assert_eq!(
        (status, &body["detail"]),
        (202, &json!("T3 didn't confirm."))
    );
    until("the same host is asked again", || first.asked().len() == 3).await;
    assert_eq!(post(&phone, "/v1/agents", work(), 20).await.0, 201);
    assert!(
        second.asked().is_empty(),
        "another host would start another"
    );
}

#[tokio::test(flavor = "multi_thread")]
async fn a_host_that_did_nothing_leaves_it_to_the_next() {
    let dir = tempfile::tempdir().unwrap();
    let not_started = (503, json!({"error": "T3 is away.", "code": "not_started"}));
    let (_, a) = Host::start(&[not_started]).await;
    let (second, b) = Host::start(&[started()]).await;
    let phone = phone(&dir, &[&a, &b]).await;
    assert_eq!(post(&phone, "/v1/agents", work(), 20).await.0, 201);
    assert_eq!(second.asked().len(), 1);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_slow_answer_is_followed_with_the_same_request() {
    let dir = tempfile::tempdir().unwrap();
    let (host, origin) = Host::start(&[started()]).await;
    *host.delay.lock().unwrap() = Duration::from_secs(3);
    let phone = phone(&dir, &[&origin]).await;
    assert_eq!(post(&phone, "/v1/agents", work(), 1).await.0, 202);
    assert_eq!(post(&phone, "/v1/agents", work(), 20).await.0, 201);
    assert_eq!(host.asked().len(), 1);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_final_error_is_the_apps_to_show() {
    let dir = tempfile::tempdir().unwrap();
    let refused = (409, json!({"error": "No such model.", "code": "refused"}));
    let (host, origin) = Host::start(&[refused]).await;
    let phone = phone(&dir, &[&origin]).await;
    for _ in 0..2 {
        let (status, body) = post(&phone, "/v1/agents", work(), 20).await;
        assert_eq!((status, &body["error"]), (409, &json!("No such model.")));
    }
    assert_eq!(host.asked().len(), 1);
}

#[tokio::test(flavor = "multi_thread")]
async fn a_host_without_the_routes_leaves_the_request_waiting() {
    let dir = tempfile::tempdir().unwrap();
    let (old, a) = Host::start(&[(404, Value::Null)]).await;
    let first = phone(&dir, &[&a]).await;
    let (status, body) = post(&first, "/v1/agents", work(), 20).await;
    assert_eq!((status, &body["pending"]), (202, &json!(true)));
    assert_eq!(old.asked().len(), 1);
    first.shutdown().await.unwrap();

    let (new, b) = Host::start(&[started()]).await;
    let _second = phone(&dir, &[&a, &b]).await;
    until("a host that takes it gets it", || new.asked().len() == 1).await;
}

/// The app before this one gave a request to the replica: a host never gets
/// it as well.
#[tokio::test(flavor = "multi_thread")]
async fn a_request_an_older_app_gave_to_the_replica_stays_there() {
    let dir = tempfile::tempdir().unwrap();
    let phone = phone(&dir, &["http://127.0.0.1:1"]).await;
    assert_eq!(post(&phone, "/v1/agents", work(), 5).await.0, 202);
    phone.shutdown().await.unwrap();
    let mut files = std::fs::read_dir(dir.path().join("client.outbox")).unwrap();
    let file = files.next().unwrap().unwrap().path();
    let mut kept: Value = serde_json::from_str(&std::fs::read_to_string(&file).unwrap()).unwrap();
    kept["in_replica"] = true.into();
    std::fs::write(&file, kept.to_string()).unwrap();

    let (host, origin) = Host::start(&[started()]).await;
    let updated = self::phone(&dir, &[&origin]).await;
    assert_eq!(post(&updated, "/v1/agents", work(), 5).await.0, 409);
    tokio::time::sleep(Duration::from_secs(4)).await;
    assert!(host.asked().is_empty());
}

/// A host's stuck replica is no reason to wait: T3 does the work.
#[tokio::test(flavor = "multi_thread")]
async fn a_host_whose_replica_is_stuck_takes_requests() {
    let dir = tempfile::tempdir().unwrap();
    let (stuck, a) = Host::start(&[started()]).await;
    stuck.stuck.store(true, Ordering::SeqCst);
    let first = phone(&dir, &[&a]).await;
    assert_eq!(post(&first, "/v1/agents", work(), 20).await.0, 201);
    assert_eq!(stuck.asked().len(), 1);

    // One that is well goes first.
    let (well, b) = Host::start(&[started()]).await;
    let other = tempfile::tempdir().unwrap();
    let second = phone(&other, &[&a, &b]).await;
    assert_eq!(post(&second, "/v1/agents", work(), 20).await.0, 201);
    assert_eq!((stuck.asked().len(), well.asked().len()), (1, 1));
}

/// The app stops while a host starts the thread: the next start of the app
/// asks that host again, also when it prefers another by then.
#[tokio::test(flavor = "multi_thread")]
async fn a_request_cut_off_by_the_apps_end_stays_with_its_host() {
    let dir = tempfile::tempdir().unwrap();
    let (first, a) = Host::start(&[started()]).await;
    let (second, b) = Host::start(&[started()]).await;
    *first.delay.lock().unwrap() = Duration::from_secs(60);
    let before = phone(&dir, &[&a, &b]).await;
    assert_eq!(post(&before, "/v1/agents", work(), 1).await.0, 202);
    until("it is out", || first.asked().len() == 1).await;
    // As the file is when the app is killed now.
    let outbox = dir.path().join("client.outbox");
    let after = tempfile::tempdir().unwrap();
    // Simulate an upgrade with an outstanding request pinned to the original host.
    let copy = after.path().join("rocky.outbox");
    std::fs::create_dir_all(&copy).unwrap();
    for file in std::fs::read_dir(outbox).unwrap().flatten() {
        std::fs::copy(file.path(), copy.join(file.file_name())).unwrap();
    }

    *first.delay.lock().unwrap() = Duration::ZERO;
    let again = phone(&after, &[&b, &a]).await;
    assert_eq!(post(&again, "/v1/agents", work(), 20).await.0, 201);
    assert_eq!((first.asked().len(), second.asked().len()), (2, 0));
}

/// T3 moved a thread this device started: the list has it once, by its new
/// ID.
#[tokio::test(flavor = "multi_thread")]
async fn a_started_thread_that_moved_is_listed_once() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("client").display().to_string();
    let store = PrismClient::open_or_create(path, None).await.unwrap();
    let agent = |id: &str| AgentRow {
        thread_id: id.into(),
        kind: "do".into(),
        link: format!("t3-thread://v2/env/{id}"),
        state: "active".into(),
        created_at: 4_000_000_000,
        updated_at: 4_000_000_000,
        ..AgentRow::default()
    };
    store.save_agent(&agent("t1")).await.unwrap();
    store.move_agent(&agent("t1"), &agent("t2")).await.unwrap();
    store.close().await.unwrap();
    drop(store);

    let (_, origin) = Host::start(&[started()]).await;
    let phone = phone(&dir, &[&origin]).await;
    assert_eq!(post(&phone, "/v1/agents", work(), 20).await.0, 201);
    let agents = get_json(&phone, "/v1/agents?state=active").await;
    let ids = agents["agents"].as_array().unwrap().iter();
    let ids: Vec<_> = ids.map(|a| a["id"].as_str().unwrap()).collect();
    assert_eq!(ids, ["t2"]);
}

#[tokio::test(flavor = "multi_thread")]
async fn the_token_never_goes_to_a_public_host() {
    let dir = tempfile::tempdir().unwrap();
    let directory = dir.path().join("client").display().to_string();
    let client = open_client(directory).await.unwrap();
    let hosts = vec!["https://prism.example.org".to_string()];
    let refused = client.use_hosts(hosts, "t".into(), String::new()).await;
    assert!(refused.is_err());
}

// --- Live threads -----------------------------------------------------------

/// A host that says `live` runs, and answers a wait once that changes.
async fn live_host(live: &Arc<Mutex<Value>>) -> String {
    let live = Arc::clone(live);
    let app = Router::new()
        .route("/v1/health", get(|| async { Json(json!({"ok": true})) }))
        .route(
            "/v1/threads/live",
            get(move |uri: Uri| async move {
                for _ in 0..100 {
                    let now = live.lock().unwrap().clone();
                    let revision = now["revision"].as_str().unwrap().to_string();
                    if !uri
                        .query()
                        .unwrap_or("")
                        .contains(&format!("since={revision}&"))
                    {
                        return Json(now);
                    }
                    tokio::time::sleep(Duration::from_millis(50)).await;
                }
                Json(live.lock().unwrap().clone())
            }),
        )
        .route(
            "/v1/threads/{id}/activity",
            get(|| async {
                Json(json!({"status": "running", "putAway": "snoozed", "items": [{"id": "1", "text": "Reading"}]}))
            }),
        )
        .route(
            "/v1/threads/{id}/questions/{question}/answer",
            axum::routing::post(|| async { Json(json!({"ok": true})) }),
        )
        .route(
            "/v1/threads/start",
            axum::routing::post(|| async {
                let agent = json!({"id": "t1", "title": "Fix it", "state": "running",
                               "createdAt": 4_000_000_000_i64, "updatedAt": 4_000_000_000_i64});
                (StatusCode::CREATED, Json(json!({"agent": agent})))
            }),
        );
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let origin = format!("http://{}", listener.local_addr().unwrap());
    tokio::spawn(async move { axum::serve(listener, app).await });
    origin
}

async fn get_json(client: &Client, path: &str) -> Value {
    let answer = client
        .call(ApiRequest {
            method: "GET".into(),
            path: path.into(),
            body: None,
            device: "demo-pixel".into(),
            cluster_machine: "demo-mm".into(),
            wait_seconds: 5,
            prism_url: String::new(),
        })
        .await;
    assert_eq!(answer.status, 200, "{path}: {}", answer.body);
    serde_json::from_str(&answer.body).unwrap()
}

/// Nothing of this ever reaches the replica: the host alone says it.
#[tokio::test(flavor = "multi_thread")]
async fn the_screens_show_what_t3_runs_now() {
    let dir = tempfile::tempdir().unwrap();
    let question = json!({"questions": [{"id": "a", "question": "Which?"}]}).to_string();
    let live = Arc::new(Mutex::new(json!({
        "revision": "one",
        "threads": [{"thread_id": "t1", "environment_id": "env", "host": "demo-server",
                     "client": "demo-server", "via": "", "project_id": "", "project_name": "",
                     "project_icon": "", "title": "Fix it", "status": "waiting",
                     "created_at": 1, "updated_at": 1, "seen_at": 1}],
        "questions": [{"question_id": "q1", "thread_id": "t1", "environment_id": "env",
                       "host": "demo-server", "client": "demo-server", "via": "",
                       "title": "Fix it", "payload": question, "state": "open",
                       "created_at": 1, "updated_at": 1}],
        "answered": ["demo-server"],
    })));
    let origin = live_host(&live).await;
    let phone = phone(&dir, &[&origin]).await;

    let threads = get_json(&phone, "/v1/threads").await;
    assert_eq!(threads["threads"][0]["id"], "t1");
    let questions = get_json(&phone, "/v1/questions").await;
    assert_eq!(
        questions["questions"][0]["questions"][0]["question"],
        "Which?"
    );

    // An agent just started is listed before the replica hears of it.
    assert_eq!(post(&phone, "/v1/agents", work(), 20).await.0, 201);
    let agents = get_json(&phone, "/v1/agents?state=active").await;
    assert_eq!(
        (&agents["agents"][0]["id"], &agents["agents"][0]["state"]),
        (&json!("t1"), &json!("waiting"))
    );
    let activity = get_json(&phone, "/v1/agents/t1/activity").await;
    assert_eq!(activity["items"][0]["text"], "Reading");
    assert_eq!(activity["agent"]["title"], "Fix it");
    assert_eq!(activity["putAway"], "snoozed");

    let changes = phone
        .changes(Some(vec!["questions".into(), "alerts".into()]))
        .await
        .unwrap();
    *live.lock().unwrap() = json!({"revision": "two", "answered": ["demo-server"],
                                   "ended": [{"id": "t1", "status": "failed"}]});
    let told = tokio::time::timeout(Duration::from_secs(10), changes.next()).await;
    assert_eq!(told.expect("a change").unwrap(), ["questions"]);
    assert_eq!(
        get_json(&phone, "/v1/questions").await["questions"],
        json!([])
    );
    let agents = get_json(&phone, "/v1/agents?state=recent").await;
    assert_eq!(agents["agents"][0]["state"], "failed");
}

/// The host's word may be some seconds old: a question answered here doesn't
/// come back with it.
#[tokio::test(flavor = "multi_thread")]
async fn an_answered_question_leaves_the_screen_at_once() {
    let dir = tempfile::tempdir().unwrap();
    let question = json!({"questions": [{"id": "a", "question": "Which?"}]}).to_string();
    let row = |id: &str| {
        json!({"question_id": id, "thread_id": "t1", "environment_id": "env",
               "host": "demo-server", "client": "demo-server", "via": "",
               "title": "Fix it", "payload": question, "state": "open",
               "created_at": 1, "updated_at": 1})
    };
    let live = Arc::new(Mutex::new(json!({
        "revision": "one", "questions": [row("q:1"), row("q2")], "answered": ["demo-server"],
    })));
    let phone = phone(&dir, &[&live_host(&live).await]).await;
    let open = async || {
        let body = get_json(&phone, "/v1/questions").await;
        body["questions"].as_array().unwrap().len()
    };
    assert_eq!(open().await, 2);
    let changes = phone.changes(Some(vec!["questions".into()])).await.unwrap();
    let body = json!({"answers": {"a": "x"}, "threadId": "t1", "requestId": "a1"});
    let path = "/v1/questions/q%3A1/answer";
    assert_eq!(post(&phone, path, body, 20).await.0, 200);
    assert_eq!(open().await, 1);
    let told = tokio::time::timeout(Duration::from_secs(5), changes.next()).await;
    assert_eq!(told.expect("a change").unwrap(), ["questions"]);

    // The next snapshot still has it.
    live.lock().unwrap()["revision"] = "two".into();
    let told = tokio::time::timeout(Duration::from_secs(10), changes.next()).await;
    assert_eq!(told.expect("a change").unwrap(), ["questions"]);
    assert_eq!(open().await, 1);
}

/// A host that can't say what runs leaves the replica's rows on the screens.
#[tokio::test(flavor = "multi_thread")]
async fn without_a_host_the_replica_is_shown() {
    let dir = tempfile::tempdir().unwrap();
    let phone = phone(&dir, &["http://127.0.0.1:1"]).await;
    assert_eq!(
        get_json(&phone, "/v1/threads").await,
        json!({"threads": []})
    );
    assert_eq!(
        get_json(&phone, "/v1/questions").await,
        json!({"questions": []})
    );
}

/// A real host's HTTPS listener, as the phone meets it (opt-in): the
/// certificate holds, and the proxy passes the request to the host, which
/// refuses a token that is none.
///
/// ```sh
/// LIVE_HOST=https://demo-server.netbird.cloud:7414 LIVE_CA=…/ca.crt \
///   cargo test -p prism-client --test link a_real_host -- --ignored
/// ```
#[tokio::test(flavor = "multi_thread")]
#[ignore = "needs a real host"]
async fn a_real_host_is_reached_over_https() {
    let env = |k: &str| std::env::var(k).unwrap_or_else(|_| panic!("{k} is not set"));
    let ca = std::fs::read_to_string(env("LIVE_CA")).unwrap();
    let dir = tempfile::tempdir().unwrap();
    let directory = dir.path().join("client").display().to_string();
    let client = open_client(directory).await.unwrap();
    let hosts = vec![env("LIVE_HOST")];
    client
        .use_hosts(hosts, "no-token".into(), ca)
        .await
        .unwrap();
    let (_, said) = post(&client, "/v1/agents", work(), 5).await;
    let why = said["detail"].as_str().unwrap_or_default();
    assert!(!why.contains("No Prism host is reachable"), "{said}");
}
