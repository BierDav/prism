use super::*;
use crate::auth::device_upload_token;
use crate::testutil::{FakeT3, serve};
use axum::Router;
use axum::body::Body;
use axum::http::Request;
use http_body_util::BodyExt;
use rocky_prism::{PrismClient, RunningThreadRow};
use std::sync::atomic::Ordering;
use tower::ServiceExt;

const NOW: i64 = 1_800_000_000;
const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

/// demo-server's `prism host`: a session with its own T3 only, which links
/// demo-mm (as in production, no row names a session with demo-mm).
struct Rig {
    router: Router,
    client: Arc<PrismClient>,
    own: FakeT3,
    mini: FakeT3,
    _dir: tempfile::TempDir,
}

async fn rig() -> Rig {
    let dir = tempfile::tempdir().unwrap();
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap(),
    );
    let (own, mini) = (FakeT3::default(), FakeT3::default());
    link(&own, "env-mini", "demo-mm", "reachable", &mini);
    let cfg = Config::parse(
        &json!({
            "cluster_machine": "demo-server",
            "machines": {"demo-server": {"t3_url": "http://127.0.0.1:1"}, "demo-mm": {"via": "demo-mb"}},
            "devices": {"demo-pixel": {"key": "k"}},
        })
        .to_string(),
    )
    .unwrap();
    let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
        .with_node("demo-server")
        .with_config(Arc::new(cfg))
        .with_local_t3(
            "demo-server",
            crate::host::HostT3 {
                origin: serve(own.router()).await,
                mcp_token: Some("t3-token".into()),
                ..Default::default()
            },
        );
    state.now_fn = Arc::new(|| NOW);
    Rig {
        router: crate::http::router(state),
        client,
        own,
        mini,
        _dir: dir,
    }
}

fn link(from: &FakeT3, env: &str, label: &str, status: &str, to: &FakeT3) {
    from.links
        .lock()
        .unwrap()
        .insert(env.into(), (label.into(), status.into(), to.clone()));
}

fn holds(t3: &FakeT3, thread: &str, text: &str) {
    t3.reads.lock().unwrap().insert(
        thread.into(),
        json!({"thread": {"title": thread, "status": "completed"},
               "items": [{"type": "assistant_message", "text": text, "position": 1}]}),
    );
}

fn finds(t3: &FakeT3, query: &str, threads: &[(&str, &str)]) {
    let matches = threads
        .iter()
        .map(|(id, source)| {
            json!({"threadId": id, "title": format!("Title {id}"), "source": source, "snippet": "…",
                   "link": format!("[t](t3-thread://v2/env-of-{id}/{id})")})
        })
        .collect();
    t3.searches.lock().unwrap().insert(query.into(), matches);
}

impl Rig {
    async fn call(&self, method: &str, uri: &str, body: Option<Value>) -> (StatusCode, Value) {
        let token = device_upload_token(KEY, "demo-pixel").unwrap();
        let req = Request::builder()
            .method(method)
            .uri(uri)
            .header("authorization", format!("Bearer {token}"))
            .header("content-type", "application/json")
            .body(body.map_or(Body::empty(), |b| Body::from(b.to_string())))
            .unwrap();
        let res = self.router.clone().oneshot(req).await.unwrap();
        let status = res.status();
        let bytes = res.into_body().collect().await.unwrap().to_bytes();
        (
            status,
            serde_json::from_slice(&bytes).unwrap_or(Value::Null),
        )
    }

    async fn read(&self, thread: &str) -> (StatusCode, Value) {
        self.call("GET", &format!("/v1/threads/{thread}/read"), None)
            .await
    }

    async fn search(&self, q: &str) -> (StatusCode, Value) {
        self.call("GET", &format!("/v1/threads/search?q={q}"), None)
            .await
    }

    async fn seen_on(&self, thread: &str, host: &str) {
        self.client
            .apply_running_threads(
                &[RunningThreadRow {
                    thread_id: thread.into(),
                    host: host.into(),
                    client: host.into(),
                    status: "running".into(),
                    seen_at: NOW,
                    ..Default::default()
                }],
                &[],
            )
            .await
            .unwrap();
    }
}

fn ids(out: &Value) -> Vec<&str> {
    out["threads"]
        .as_array()
        .unwrap()
        .iter()
        .map(|t| t["id"].as_str().unwrap())
        .collect()
}

/// A replica that lost a compaction race refused every read for 39 minutes
/// (2026-12-24), and with it every thread read answered 503.
#[tokio::test]
async fn threads_are_found_and_read_while_the_replica_refuses_reads() {
    let r = rig().await;
    holds(&r.own, "thread-own", "from demo-server");
    holds(&r.mini, "thread-mini", "from demo-mm");
    finds(&r.mini, "garden", &[("thread-mini", "assistant")]);
    r.seen_on("thread-mini", "demo-mm").await;
    r.client.refuse_storage().await.unwrap();
    assert!(r.client.list_thread_finishes(&[]).await.is_err());

    for (thread, said) in [
        ("thread-own", "from demo-server"),
        ("thread-mini", "from demo-mm"),
    ] {
        let (status, page) = r.read(thread).await;
        assert_eq!(status, StatusCode::OK, "{thread}: {page}");
        assert_eq!(page["items"][0]["text"], said);
    }
    let (status, out) = r.search("garden").await;
    assert_eq!(
        (status, ids(&out)),
        (StatusCode::OK, vec!["thread-mini"]),
        "{out}"
    );
}

/// A machine's own scan records its threads as called through its own
/// session, which the serving host may not have ("Prism has no T3 session
/// with demo-mm-east"): the T3s that link the machine reach it.
#[tokio::test]
async fn a_machine_without_a_session_is_reached_through_a_t3_that_links_it() {
    let r = rig().await;
    holds(&r.mini, "thread-mini", "from demo-mm");
    r.seen_on("thread-mini", "demo-mm").await;
    let (status, page) = r.read("thread-mini").await;
    assert_eq!(
        (status, &page["items"][0]["text"]),
        (StatusCode::OK, &json!("from demo-mm")),
        "{page}"
    );

    let send = json!({"text": "go on", "requestId": "r1", "mode": "queue"});
    let (status, out) = r
        .call("POST", "/v1/threads/thread-mini/conversation", Some(send))
        .await;
    assert_eq!(status, StatusCode::OK, "{out}");
    let watch = json!({"watchId": "lw-1", "threadId": "thread-mini", "condition": "it is done"});
    let (status, out) = r.call("POST", "/v1/live/watches", Some(watch)).await;
    assert_eq!(
        (status, &out["watch"]["state"]),
        (StatusCode::OK, &json!("active")),
        "{out}"
    );
    assert_eq!(r.mini.sends.lock().unwrap().len(), 2);
    assert!(r.own.sends.lock().unwrap().is_empty());
}

/// The phone's assistant knows an agent by the thread it started as.
#[tokio::test]
async fn an_agent_t3_moved_is_read_and_written_to_where_it_is_now() {
    let r = rig().await;
    holds(&r.own, "thread-first", "stopped here");
    holds(&r.mini, "thread-mini", "from demo-mm");
    let row = |thread: &str, host: &str| rocky_prism::AgentRow {
        thread_id: thread.into(),
        host: host.into(),
        client: host.into(),
        link: format!("t3-thread://v2/env/{thread}"),
        state: "active".into(),
        ..Default::default()
    };
    let first = row("thread-first", "demo-server");
    r.client.save_agent(&first).await.unwrap();
    r.client
        .move_agent(&first, &row("thread-mini", "demo-mm"))
        .await
        .unwrap();
    let (status, page) = r.read("thread-first").await;
    assert_eq!(
        (status, &page["items"][0]["text"]),
        (StatusCode::OK, &json!("from demo-mm")),
        "{page}"
    );
    let send = json!({"text": "go on", "requestId": "r1", "mode": "queue"});
    let (status, out) = r
        .call("POST", "/v1/threads/thread-first/conversation", Some(send))
        .await;
    assert_eq!(status, StatusCode::OK, "{out}");
    let sends = r.mini.sends.lock().unwrap();
    assert_eq!(sends.len(), 1, "{sends:?}");
    assert_eq!(sends[0].1["threadId"], "thread-mini");
}

#[tokio::test]
async fn a_thread_prism_never_saw_opens_and_one_nobody_has_is_not_found() {
    let r = rig().await;
    holds(&r.mini, "thread-old", "from last month");
    let (status, page) = r.read("thread-old").await;
    assert_eq!(
        (status, &page["title"]),
        (StatusCode::OK, &json!("thread-old")),
        "{page}"
    );

    let (status, out) = r.read("thread-gone").await;
    assert_eq!(
        (status, &out["code"]),
        (StatusCode::NOT_FOUND, &json!("not_found")),
        "{out}"
    );

    // "Not found" would be wrong while a machine that may have it is away.
    link(&r.own, "env-mac", "demo-mb", "offline", &FakeT3::default());
    let (status, out) = r.read("thread-gone").await;
    assert_eq!(
        (status, &out["code"]),
        (StatusCode::BAD_GATEWAY, &json!("unavailable")),
        "{out}"
    );
    assert!(out["error"].as_str().unwrap().contains("demo-mb"), "{out}");
}

/// Prism's list matched titles only: a thread named after what it was asked
/// stayed hidden from a search for what it was about.
#[tokio::test]
async fn a_search_covers_every_machine_and_the_words_of_a_longer_query() {
    let r = rig().await;
    finds(&r.own, "garden robot", &[("thread-both", "assistant")]);
    // More threads have "garden" than "robot": it says less about them.
    finds(
        &r.own,
        "garden",
        &[
            ("thread-g1", "title"),
            ("thread-g2", "title"),
            ("thread-both", "assistant"),
        ],
    );
    finds(
        &r.mini,
        "robot",
        &[("thread-r1", "assistant"), ("thread-r2", "title")],
    );
    let (status, out) = r.search("garden%20robot").await;
    assert_eq!(status, StatusCode::OK, "{out}");
    // Every word, then the rarer word (a title first), then the common one.
    assert_eq!(
        ids(&out),
        [
            "thread-both",
            "thread-r2",
            "thread-r1",
            "thread-g1",
            "thread-g2"
        ],
        "{out}"
    );
    let (whole, some) = (&out["threads"][0], &out["threads"][1]);
    assert_eq!(whole["words"], Value::Null);
    assert_eq!(whole["host"], "demo-server");
    assert_eq!(whole["environmentId"], "env-of-thread-both");
    assert_eq!(some["words"], json!(["robot"]));
    assert_eq!(some["host"], "demo-mm");
    assert_eq!(out["unanswered"], json!([]));

    assert_eq!(out["more"], false);

    // One machine's many matches don't push out the others'.
    finds(
        &r.own,
        "soil",
        &[("a-1", "user"), ("a-2", "user"), ("a-3", "title")],
    );
    finds(&r.mini, "soil", &[("b-1", "user"), ("b-2", "user")]);
    let (_, out) = r.search("soil&limit=4").await;
    assert_eq!(ids(&out), ["a-3", "a-1", "b-1", "a-2"], "{out}");
    assert_eq!(out["more"], true);
    // Nor when they only have one of the words.
    let (_, out) = r.search("soil%20irrigation&limit=4").await;
    assert_eq!(ids(&out), ["a-3", "a-1", "b-1", "a-2"], "{out}");

    let (status, out) = r.search("nothing").await;
    assert_eq!((status, ids(&out).len()), (StatusCode::OK, 0));
    let (status, _) = r.search("x").await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
}

fn opens(t3: &FakeT3, id: &str, status: &str, updated: &str, more: Value) {
    let mut row = json!({"threadId": id, "title": format!("Title {id}"), "status": status,
        "waitingForInput": false, "updatedAt": format!("2027-01-15T{updated}:00.000Z"),
        "link": format!("[t](t3-thread://v2/env-of-{id}/{id})")});
    for (key, value) in more.as_object().unwrap() {
        row[key] = value.clone();
    }
    t3.listed.lock().unwrap().push(row);
}

/// To wake or reopen a thread the owner put away, it has to be found first.
#[tokio::test]
async fn threads_put_away_are_listed_by_how() {
    let r = rig().await;
    let away = json!({"snoozed": true, "snoozedUntil": "2027-01-18T09:00:00.000Z"});
    opens(&r.own, "open", "completed", "09:00", json!({}));
    opens(&r.own, "later", "completed", "07:00", away.clone());
    opens(&r.mini, "sooner", "completed", "08:00", away);
    opens(
        &r.own,
        "done",
        "completed",
        "08:30",
        json!({"settled": true}),
    );

    let (status, out) = r.search("&state=snoozed").await;
    assert_eq!(status, StatusCode::OK, "{out}");
    assert_eq!(ids(&out), ["sooner", "later"], "{out}");
    assert_eq!(out["threads"][0]["host"], "demo-mm");
    assert_eq!(
        out["threads"][0]["snoozedUntil"],
        "2027-01-18T09:00:00.000Z"
    );
    assert_eq!(ids(&r.search("&state=settled").await.1), ["done"]);
    assert_eq!(
        r.search("&state=lost").await.0,
        StatusCode::BAD_REQUEST,
        "nothing T3 lists"
    );
}

/// Asked what needed the owner, the assistant saw the running threads and
/// some of Prism's own agents: the list ended there, and 13 of the 18
/// threads that waited for the owner weren't on it (2026-12-24).
#[tokio::test]
async fn without_words_every_open_thread_is_listed_those_that_need_the_owner_first() {
    let r = rig().await;
    for n in 0..25 {
        opens(&r.own, &format!("run-{n}"), "running", "09:00", json!({}));
    }
    opens(&r.own, "builds", "waiting", "09:30", json!({}));
    opens(&r.own, "older", "completed", "07:00", json!({}));
    opens(
        &r.own,
        "moved",
        "interrupted",
        "08:59",
        json!({"movedTo": {"threadId": "x"}}),
    );
    opens(
        &r.own,
        "settled",
        "completed",
        "08:58",
        json!({"settled": true}),
    );
    opens(
        &r.own,
        "later",
        "completed",
        "08:57",
        json!({"snoozed": true}),
    );
    opens(&r.mini, "broke", "failed", "08:00", json!({}));
    opens(
        &r.mini,
        "asks",
        "running",
        "06:00",
        json!({"waitingForInput": true}),
    );
    let long = format!("It is done.{}Shall I merge it?", " And so on.".repeat(200));
    holds(&r.own, "older", &long);
    holds(&r.mini, "asks", "Which colour?");
    r.client.refuse_storage().await.unwrap();

    let (status, out) = r.search("").await;
    assert_eq!(status, StatusCode::OK, "{out}");
    let listed = ids(&out);
    assert_eq!(listed[..4], ["asks", "broke", "older", "builds"], "{out}");
    assert_eq!(listed.len(), 29);
    let thread = |at: usize| &out["threads"][at];
    assert_eq!(
        (
            &thread(0)["state"],
            &thread(0)["starts"],
            &thread(0)["host"]
        ),
        (&json!("asks"), &json!("Which colour?"), &json!("demo-mm"))
    );
    // Its message couldn't be read: listed all the same.
    assert_eq!(
        (
            &thread(1)["state"],
            &thread(1)["status"],
            &thread(1)["ends"]
        ),
        (&json!("ended"), &json!("failed"), &json!(""))
    );
    let (starts, ends) = (&thread(2)["starts"], &thread(2)["ends"]);
    assert!(
        starts.as_str().unwrap().starts_with("It is done."),
        "{starts}"
    );
    assert!(
        ends.as_str().unwrap().ends_with("Shall I merge it?"),
        "{ends}"
    );
    assert_eq!(thread(2)["environmentId"], "env-of-older");
    assert_eq!(thread(3)["state"], "working");
    assert_eq!(out["unanswered"], json!([]));

    link(&r.own, "env-mac", "demo-mb", "offline", &FakeT3::default());
    let (_, out) = r.search("").await;
    assert_eq!(
        (ids(&out).len(), &out["unanswered"]),
        (29, &json!(["demo-mb"]))
    );
}

/// One machine that hangs costs its own answer, not those of the machines
/// linked by the same T3, and one wait however many ways lead to it. Waits
/// [`CALL_WAIT`] for real: with a paused clock the answers on the sockets
/// would lose to the timeout.
#[tokio::test]
async fn a_search_names_the_machines_that_did_not_answer() {
    let r = rig().await;
    finds(&r.own, "garden", &[("thread-garden", "title")]);
    opens(&r.own, "open", "completed", "09:00", json!({}));
    r.mini.stalled.store(true, Ordering::SeqCst);
    link(&r.own, "env-mini-2", "demo-mm", "reachable", &r.mini);
    link(&r.own, "env-mac", "demo-mb", "offline", &FakeT3::default());
    let began = std::time::Instant::now();
    let ((status, out), (_, open)) = tokio::join!(r.search("garden"), r.search(""));
    assert!(began.elapsed() < CALL_WAIT * 3 / 2, "{:?}", began.elapsed());
    assert_eq!(
        (ids(&open), &open["unanswered"]),
        (vec!["open"], &json!(["demo-mb", "demo-mm"])),
        "{open}"
    );
    assert_eq!(
        (status, ids(&out)),
        (StatusCode::OK, vec!["thread-garden"]),
        "{out}"
    );
    assert_eq!(out["unanswered"], json!(["demo-mb", "demo-mm"]));
}

/// The links say which machines there are. Without them a thread elsewhere is
/// not "not found", and a list of the rest isn't all of them.
#[tokio::test]
async fn machines_nobody_could_name_are_missed_not_forgotten() {
    let r = rig().await;
    opens(&r.own, "open", "completed", "09:00", json!({}));
    holds(&r.mini, "thread-mini", "from demo-mm");
    r.own.failing_tools.lock().unwrap().insert(
        "t3_environment_links".into(),
        ("orchestration_error".into(), "no".into()),
    );
    let (_, out) = r.search("").await;
    assert_eq!(
        (ids(&out), &out["unanswered"]),
        (vec!["open"], &json!(["the linked machines"])),
        "{out}"
    );
    let (status, out) = r.read("thread-mini").await;
    assert_eq!(status, StatusCode::BAD_GATEWAY, "{out}");
}

#[tokio::test]
async fn a_search_needs_a_configured_device() {
    let r = rig().await;
    let token = crate::auth::machine_token(KEY, "demo-server").unwrap();
    let req = Request::builder()
        .uri("/v1/threads/search?q=garden")
        .header("authorization", format!("Bearer {token}"))
        .body(Body::empty())
        .unwrap();
    let status = r.router.clone().oneshot(req).await.unwrap().status();
    assert_eq!(status, StatusCode::FORBIDDEN);
}

/// The real wire, against a real T3 and the machines it links (opt-in, reads
/// only), with a replica that refuses reads:
///
/// ```sh
/// LIVE_T3_URL=http://127.0.0.1:3773 LIVE_T3_TOKEN_FILE=… LIVE_T3_HOST=demo-server \
/// LIVE_T3_CONFIG=/etc/prism/config.json \
/// LIVE_T3_FINDS='<query>=<thread>;<query>=<thread>' LIVE_T3_READS='<thread>;<thread>' \
///   cargo test -p prism-worker --lib thread_reach::tests::real_t3 -- --ignored --nocapture
/// ```
///
/// Each query must find its thread, each thread must open, and the open
/// threads must be listed. It prints IDs,
/// machines, counts and times, never what a thread says.
#[tokio::test]
#[ignore = "needs a real T3"]
async fn real_t3_threads_are_found_and_opened_without_the_replica() {
    let env = |k: &str| std::env::var(k).unwrap_or_else(|_| panic!("{k} is not set"));
    let host = env("LIVE_T3_HOST");
    let token = std::fs::read_to_string(env("LIVE_T3_TOKEN_FILE")).unwrap();
    let dir = tempfile::tempdir().unwrap();
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap(),
    );
    client.refuse_storage().await.unwrap();
    let cfg = std::fs::read_to_string(env("LIVE_T3_CONFIG")).unwrap();
    let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
        .with_node(&host)
        .with_config(Arc::new(Config::parse(&cfg).unwrap()))
        .with_local_t3(
            &host,
            crate::host::HostT3 {
                origin: env("LIVE_T3_URL"),
                mcp_token: Some(token.trim().into()),
                ..Default::default()
            },
        );
    let r = Rig {
        router: crate::http::router(state),
        client,
        own: FakeT3::default(),
        mini: FakeT3::default(),
        _dir: dir,
    };
    let mut missed = Vec::new();
    for find in env("LIVE_T3_FINDS").split(';') {
        let (query, thread) = find.split_once('=').expect("<query>=<thread>");
        let q: String = url::form_urlencoded::byte_serialize(query.as_bytes()).collect();
        let began = std::time::Instant::now();
        let (status, out) = r.search(&q).await;
        let found = if status == StatusCode::OK {
            ids(&out)
        } else {
            Vec::new()
        };
        let at = found.iter().position(|id| *id == thread);
        eprintln!(
            "search {query:?}: {status} in {:?}, {} threads, ours at {at:?}, unanswered {}",
            began.elapsed(),
            found.len(),
            out["unanswered"]
        );
        if at.is_none() {
            missed.push(find.to_string());
        }
    }
    let began = std::time::Instant::now();
    let (status, out) = r.search("").await;
    let count = |state: &str| {
        let of = |t: &&Value| t["state"] == state;
        out["threads"]
            .as_array()
            .map_or(0, |a| a.iter().filter(of).count())
    };
    eprintln!(
        "open: {status} in {:?}, {} ask, {} ended, {} working, {} without words, unanswered {}",
        began.elapsed(),
        count("asks"),
        count("ended"),
        count("working"),
        out["threads"].as_array().map_or(0, |a| a
            .iter()
            .filter(|t| t["state"] != "working" && t["starts"] == "")
            .count()),
        out["unanswered"]
    );
    if status != StatusCode::OK || ids(&out).is_empty() {
        missed.push("the open threads".into());
    }
    for thread in env("LIVE_T3_READS").split(';') {
        let began = std::time::Instant::now();
        let (status, page) = r.read(thread).await;
        let items = page["items"].as_array().map_or(0, Vec::len);
        eprintln!(
            "read {thread}: {status} in {:?}, {items} items",
            began.elapsed()
        );
        if status != StatusCode::OK || items == 0 {
            missed.push(thread.to_string());
        }
    }
    assert!(missed.is_empty(), "not found or opened: {missed:?}");
}
