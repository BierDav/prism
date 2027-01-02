//! The apps' Prism API answered via a Prism host (`POST /v1/device/api`) or
//! local SQLite store (`Client::call`): reads of what the host stores, and
//! actions the host runs and answers.

use prism_client::{ApiRequest, Client, open_client};
use prism_state::{
    AgentRow, AlertActionOutcome, MachineRow, PrismClient, ProjectIconRow, QuestionRow,
    RunningThreadRow,
};
use prism_worker::auth::device_upload_token;
use prism_worker::config::Config;
use prism_worker::http::{AppState, router};
use serde_json::{Value, json};
use std::{
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

const WORKER: &str = "prism-worker-0";
const EVENT_KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock")
        .as_secs() as i64
}

async fn call(client: &Client, method: &str, path: &str, body: Option<Value>) -> (i32, Value) {
    call_waiting(client, method, path, body, 30).await
}

async fn call_waiting(
    client: &Client,
    method: &str,
    path: &str,
    body: Option<Value>,
    wait_seconds: u32,
) -> (i32, Value) {
    let response = client
        .call(ApiRequest {
            method: method.into(),
            path: path.into(),
            body: body.map(|b| b.to_string()),
            device: "demo-pixel".into(),
            cluster_machine: "demo-mm".into(),
            wait_seconds,
            prism_url: String::new(),
        })
        .await;
    let body = serde_json::from_str(&response.body).expect("JSON body");
    (response.status, body)
}

/// Calls `GET path` until `done` accepts its body.
async fn eventually(client: &Client, path: &str, done: impl Fn(&Value) -> bool) -> Value {
    let deadline = Instant::now() + Duration::from_secs(30);
    loop {
        let (status, body) = call(client, "GET", path, None).await;
        if status == 200 && done(&body) {
            return body;
        }
        assert!(Instant::now() < deadline, "{path} never matched: {body}");
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

fn agent(thread: &str, alert_id: i64, state: &str) -> AgentRow {
    AgentRow {
        thread_id: thread.into(),
        kind: "do".into(),
        title: format!("Do: {thread}"),
        alert_id,
        target: "cluster".into(),
        client: "demo-mm".into(),
        host: "demo-mm".into(),
        link: format!("https://app.t3.codes/threads/env-1/{thread}"),
        state: state.into(),
        run_status: "running".into(),
        requested_by: "demo-pixel".into(),
        created_at: now(),
        updated_at: now(),
        ..AgentRow::default()
    }
}

/// What the stand-in owner saw: (table, request id, detail).
type Seen = Arc<Mutex<Vec<(String, String, String)>>>;

/// Runs every request the phone writes, as the owner host would.
async fn lead(worker: Arc<PrismClient>, running: Arc<AtomicBool>, seen: Seen) {
    let note = |table: &str, id: &str, detail: String| {
        seen.lock()
            .expect("seen")
            .push((table.into(), id.into(), detail));
    };
    while running.load(Ordering::SeqCst) {
        let t = now();
        for a in worker
            .claimable_alert_actions(t - 300)
            .await
            .expect("actions")
        {
            if !worker
                .claim_alert_action(&a.request_id, WORKER, t, t - 300)
                .await
                .expect("claim")
            {
                continue;
            }
            note("alert_actions", &a.request_id, a.kind.clone());
            let outcome = AlertActionOutcome {
                error: "#1 has already ended.".into(),
                ..AlertActionOutcome::default()
            };
            worker
                .finish_alert_action(&a.request_id, WORKER, t, outcome)
                .await
                .expect("finish");
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

async fn start_host(worker: Arc<PrismClient>) -> (String, String) {
    let cfg = Arc::new(
        Config::parse(
            &json!({
                "cluster_machine": "demo-mm",
                "machines": {"demo-mm": {}},
                "devices": {"demo-pixel": {}},
            })
            .to_string(),
        )
        .expect("config"),
    );
    let state = AppState::new(worker, Some(EVENT_KEY.to_vec()))
        .with_node("demo-mm")
        .with_config(cfg);
    let token = device_upload_token(EVENT_KEY, "demo-pixel").expect("device token");
    let app = router(state);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind host");
    let addr = listener.local_addr().expect("host addr");
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    (format!("http://{addr}"), token)
}

#[tokio::test(flavor = "multi_thread")]
async fn the_phone_reads_and_acts_through_a_host() {
    let dir = tempfile::tempdir().expect("temp dir");
    let worker = Arc::new(
        PrismClient::open_or_create(dir.path().join("host").display().to_string(), None)
            .await
            .expect("host store"),
    );

    // What the host keeps in its local SQLite store.
    let firing = json!({"status": "firing", "alerts": [{
        "labels": {"alertname": "DiskFull", "severity": "critical", "machine": "demo-mb"},
        "annotations": {"summary": "The disk is full"},
        "startsAt": "2026-11-21T10:00:00Z",
    }]});
    worker
        .record_alert_webhook(firing.to_string().as_bytes(), now())
        .await
        .expect("webhook");
    worker.assign_alert_numbers(now()).await.expect("numbers");
    worker
        .save_agent(&agent("t-1", 1, "active"))
        .await
        .expect("agent");
    worker
        .upsert_machine(&MachineRow {
            name: "demo-mb".into(),
            status_json: json!({"name": "demo-mb", "t3": true, "reachable": true}).to_string(),
            metrics_json: json!({"name": "demo-mb", "online": true, "cores": 8}).to_string(),
            updated_at: now(),
        })
        .await
        .expect("machine");
    let pending = json!({"requestId": "q-1", "questions": [{"id": "color", "header": "Color",
        "question": "Which color?", "options": [{"label": "Red", "description": "warm"}]}]});
    worker
        .upsert_open_question(&QuestionRow {
            question_id: "q-1".into(),
            thread_id: "t-1".into(),
            payload: pending.to_string(),
            state: "open".into(),
            created_at: now(),
            updated_at: now(),
            ..QuestionRow::default()
        })
        .await
        .expect("question");
    // Two threads running on demo-mb: Prism's agent t-1 and one the owner
    // started in T3, plus one no scan confirmed for an hour.
    let running =
        |id: &str, project: (&str, &str), created_at: i64, seen_at: i64| RunningThreadRow {
            thread_id: id.into(),
            environment_id: "env-mb".into(),
            host: "demo-mb".into(),
            client: "demo-mb".into(),
            project_id: project.0.into(),
            project_name: project.1.into(),
            title: format!("Title {id}"),
            status: "running".into(),
            created_at,
            updated_at: created_at,
            seen_at,
            ..RunningThreadRow::default()
        };
    worker
        .apply_running_threads(
            &[
                running("t-1", ("", ""), now() - 60, now()),
                running(
                    "owner",
                    ("repo:gitea.example.org/x/prism", "prism"),
                    now() - 30,
                    now(),
                ),
                running("gone", ("", ""), now() - 10, now() - 3600),
            ],
            &[],
        )
        .await
        .expect("running threads");
    worker
        .save_project_icon(&ProjectIconRow {
            project_id: "repo:gitea.example.org/x/prism".into(),
            revision: "rev-1".into(),
            mime: "image/png".into(),
            data: "iVBORw0KGgo=".into(),
            checked_at: now(),
        })
        .await
        .expect("favicon");
    let published = json!({"device": "demo-pixel", "settings": {"relay_token": "r", "t3_url": null},
        "updatedAt": now(), "updatedBy": "demo-mm"});
    worker
        .set_setting("android.settings.demo-pixel", &published.to_string(), now())
        .await
        .expect("phone settings");
    worker
        .set_setting("android.settings.demo-tv", "{}", now())
        .await
        .expect("tv settings");
    worker
        .save_agent(&agent("t-status", 0, "running"))
        .await
        .expect("status agent");
    let surface = json!({
        "surfaceId": "status",
        "catalogId": "https://prism.quickme.at/a2ui/catalog/v1",
        "components": [{"id": "root", "component": "Progress", "value": 0.5, "label": "Halfway"}],
        "dataModel": {}
    });
    worker
        .set_agent_status(&prism_state::AgentStatusRow {
            thread_id: "t-status".into(),
            machine: "demo-mm".into(),
            surface_json: surface.to_string(),
            updated_at: now(),
        })
        .await
        .expect("status");

    let (host_origin, device_token) = start_host(Arc::clone(&worker)).await;
    let on_phone = open_client(dir.path().join("phone").display().to_string())
        .await
        .expect("open phone client");
    on_phone
        .use_hosts(vec![host_origin], device_token, String::new())
        .await
        .expect("use_hosts");

    // Reads, in the server's shapes, served over POST /v1/device/api.
    let alerts = eventually(&on_phone, "/v1/alerts?state=open", |b| {
        b["alerts"][0]["agents"][0]["state"] == "running"
    })
    .await;
    let alert = &alerts["alerts"][0];
    assert_eq!(alert["id"], 1);
    assert_eq!(alert["host"], "demo-mb");
    assert_eq!(alert["agents"][0]["id"], "t-1");
    assert_eq!(alert["agents"][0]["state"], "running");
    assert_eq!(alert["agents"][0]["t3"]["environmentId"], "env-1");
    let agents = eventually(&on_phone, "/v1/agents?state=active", |b| {
        b["agents"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert!(
        agents["agents"]
            .as_array()
            .unwrap()
            .iter()
            .any(|a| a["id"] == "t-1"),
        "{agents}"
    );
    let machines = eventually(&on_phone, "/v1/machines", |b| {
        b["machines"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(machines["machines"][0]["openAlerts"], json!([1]));
    let (status, mesh) = call(&on_phone, "GET", "/v1/mesh/health", None).await;
    assert_eq!((status, mesh), (200, json!({"ok": true})));

    // A linked client uses the configured host even when a caller supplies another URL.
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let metrics_resp = tokio::time::timeout(
        Duration::from_secs(10),
        on_phone.call(ApiRequest {
            method: "GET".into(),
            path: "/v1/machines/metrics".into(),
            body: None,
            device: "demo-pixel".into(),
            cluster_machine: "demo-mm".into(),
            wait_seconds: 5,
            prism_url: format!("http://{}", listener.local_addr().unwrap()),
        }),
    )
    .await
    .expect("metrics request timed out");
    assert_eq!(metrics_resp.status, 503, "{}", metrics_resp.body);
    assert!(
        tokio::time::timeout(Duration::from_millis(100), listener.accept())
            .await
            .is_err()
    );

    let questions = eventually(&on_phone, "/v1/questions", |b| {
        b["questions"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(questions["questions"][0]["agentId"], "t-1");
    assert_eq!(questions["questions"][0]["host"], "demo-mm");
    assert_eq!(
        questions["questions"][0]["questions"][0]["options"][0]["description"],
        "warm"
    );
    let threads = eventually(&on_phone, "/v1/threads", |b| {
        b["threads"].as_array().is_some_and(|a| a.len() == 2)
    })
    .await;
    assert_eq!(threads["threads"][0]["id"], "owner");
    assert_eq!(threads["threads"][0]["project"], "prism");
    assert_eq!(
        threads["threads"][0]["projectId"],
        "repo:gitea.example.org/x/prism"
    );
    assert_eq!(threads["threads"][0]["environmentId"], "env-mb");
    assert_eq!(threads["threads"][0]["host"], "demo-mb");
    assert_eq!(threads["threads"][0]["status"], "running");
    assert_eq!(threads["threads"][0]["agentId"], "");
    assert_eq!(threads["threads"][1]["id"], "t-1");
    assert_eq!(threads["threads"][1]["agentId"], "t-1");
    assert_eq!(threads["threads"][0]["projectFavicon"], "rev-1");
    assert_eq!(threads["threads"][0]["projectIcon"], Value::Null);
    assert_eq!(threads["threads"][1]["projectFavicon"], "");
    let favicon = eventually(
        &on_phone,
        "/v1/projects/repo%3Agitea.example.org%2Fx%2Fprism/favicon",
        |b| b["revision"] == "rev-1",
    )
    .await;
    assert_eq!(favicon["mime"], "image/png");
    assert_eq!(favicon["data"], "iVBORw0KGgo=");
    let (status, _) = call(&on_phone, "GET", "/v1/projects/repo%3Anone/favicon", None).await;
    assert_eq!(status, 404);
    // Only the dedicated Fleet endpoint serves settings. Imported plaintext stays private.
    let (status, response) = call(&on_phone, "GET", "/v1/android/settings", None).await;
    assert_eq!(status, 404);
    assert!(response.get("settings").is_none());

    // Status surface reaches the phone via activity.
    let activity = eventually(&on_phone, "/v1/agents/t-status/activity", |b| {
        b["statusSurface"].is_object()
    })
    .await;
    assert_eq!(activity["statusSurface"], surface);
    assert_eq!(activity.get("putAway"), None);
    worker
        .save_agent(&agent("t-plain", 0, "running"))
        .await
        .expect("plain agent");
    let plain = eventually(&on_phone, "/v1/agents/t-plain/activity", |_| true).await;
    assert!(plain.get("statusSurface").is_none(), "{plain}");

    // Without a job loop, a fix stays queued and answers 202.
    let (status, body) = call_waiting(
        &on_phone,
        "POST",
        "/v1/alerts/1/fix",
        Some(json!({"requestId": "fix-1"})),
        0,
    )
    .await;
    assert_eq!(status, 202, "{body}");
    assert_eq!(body["pending"], true);

    let running = Arc::new(AtomicBool::new(true));
    let seen: Seen = Arc::default();
    let leader = tokio::spawn(lead(
        Arc::clone(&worker),
        Arc::clone(&running),
        Arc::clone(&seen),
    ));

    // The same request ID again: the queued fix, now answered.
    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/alerts/1/fix",
        Some(json!({"requestId": "fix-1"})),
    )
    .await;
    assert_eq!(
        (status, body["code"].as_str()),
        (409, Some("conflict")),
        "{body}"
    );

    // Alerts end only when their condition does: there is no dismiss or
    // resolve, and the alert stays open.
    for action in ["dismiss", "resolve"] {
        let (status, body) = call(
            &on_phone,
            "POST",
            &format!("/v1/alerts/1/{action}"),
            Some(json!({"requestId": format!("{action}-1")})),
        )
        .await;
        assert_eq!(
            (status, body["code"].as_str()),
            (404, Some("not_found")),
            "{body}"
        );
    }
    let (_, open) = call(&on_phone, "GET", "/v1/alerts?state=open", None).await;
    assert_eq!(open["alerts"].as_array().map(Vec::len), Some(1), "{open}");

    running.store(false, Ordering::SeqCst);
    leader.await.expect("leader");
    let seen = seen.lock().expect("seen").clone();
    assert_eq!(seen.len(), 1, "the fix, once: {seen:?}");
    assert_eq!(seen[0].1, "fix-1");

    on_phone.shutdown().await.expect("shutdown phone");
}

#[tokio::test(flavor = "multi_thread")]
async fn bad_requests_get_the_servers_errors() {
    let dir = tempfile::tempdir().expect("temp dir");
    let client = open_client(dir.path().display().to_string())
        .await
        .expect("open");
    let cases = [
        ("GET", "/v1/alerts/999", None, 404, "not_found"),
        ("GET", "/v1/alerts?state=soon", None, 400, "invalid"),
        ("GET", "/v1/nope", None, 404, "not_found"),
        ("GET", "/v1/android/settings", None, 404, "not_found"),
        (
            "POST",
            "/v1/agents",
            Some(json!({"task": "paint", "request": "x"})),
            400,
            "invalid",
        ),
        (
            "POST",
            "/v1/agents",
            Some(json!({"task": "do", "request": " "})),
            400,
            "invalid",
        ),
        (
            "POST",
            "/v1/questions/q-9/answer",
            Some(json!({"answers": {}})),
            400,
            "invalid",
        ),
        (
            "PUT",
            "/v1/settings/model",
            Some(json!({"instanceId": "x"})),
            400,
            "invalid",
        ),
    ];
    for (method, path, body, status, code) in cases {
        let (got, answer) = call(&client, method, path, body).await;
        assert_eq!(
            (got, answer["code"].as_str()),
            (status, Some(code)),
            "{method} {path}: {answer}"
        );
    }
    let response = client
        .call(ApiRequest {
            method: "POST".into(),
            path: "/v1/agents".into(),
            body: Some("{not json".into()),
            device: "demo-pixel".into(),
            cluster_machine: String::new(),
            wait_seconds: 0,
            prism_url: String::new(),
        })
        .await;
    assert_eq!(response.status, 400);
    let (status, body) = call(&client, "GET", "/v1/health", None).await;
    assert_eq!((status, body), (200, json!({"ok": true})));
    // Without configured hosts, /v1/mesh/health reports false.
    let (status, body) = call(&client, "GET", "/v1/mesh/health", None).await;
    assert_eq!((status, body), (200, json!({"ok": false})));
    // T3 owns placement profiles now: the phone's placement API is gone.
    let (status, _) = call(&client, "GET", "/v1/placement", None).await;
    assert_eq!(status, 404);
    let (status, body) = call(&client, "GET", "/v1/settings/model", None).await;
    assert_eq!((status, &body["reasoning"]), (200, &Value::Null), "{body}");
    assert_eq!(body["models"], json!([]), "{body}");
    // Any model T3 names can be the default: Prism has no catalog to check.
    let (status, body) = call(
        &client,
        "PUT",
        "/v1/settings/model",
        Some(json!({"instanceId": "codex", "provider": "Codex", "model": "gpt-6"})),
    )
    .await;
    assert_eq!(status, 200, "{body}");
    assert_eq!(
        body["model"],
        json!({"instanceId": "codex", "provider": "Codex", "model": "gpt-6"})
    );
    // Recording completion is the JSON object in S3.
    let (status, _) = call(&client, "PUT", "/v1/recordings/a", Some(json!({}))).await;
    assert_eq!(status, 404);
    client.shutdown().await.expect("shutdown");
}

#[tokio::test(flavor = "multi_thread")]
async fn the_owner_decides_what_subscriptions_propose_and_may_do() {
    let dir = tempfile::tempdir().expect("temp dir");
    let client = open_client(dir.path().display().to_string())
        .await
        .expect("open");
    let draft = json!({
        "title": "Lists", "script": "propose({})", "schedule": "0 8 * * *", "timezone": "Europe/Vienna",
        "config": {"list": "home"}, "access": [{"kind": "ring"}, {"kind": "read", "tool": "list__items"}],
    });
    let (status, body) = call(&client, "POST", "/v1/subscriptions", Some(draft.clone())).await;
    assert_eq!(status, 200, "{body}");
    let sub = &body["subscription"];
    let id = sub["id"].as_str().unwrap().to_string();
    assert_eq!(sub["config"], json!({"list": "home"}));
    let read = sub["access"][1]["id"].clone();
    let path = format!("/v1/subscriptions/{id}/access");
    let allow =
        |digest: Value, allowed: Value| Some(json!({"accessDigest": digest, "allowed": allowed}));

    let (status, body) = call(&client, "PUT", &path, allow(json!("older"), json!([read]))).await;
    assert_eq!(status, 409, "{body}");
    let digest = sub["accessDigest"].clone();
    let (status, body) = call(
        &client,
        "PUT",
        &path,
        allow(digest.clone(), json!(["other"])),
    )
    .await;
    assert_eq!(status, 400, "{body}");
    let (status, body) = call(&client, "PUT", &path, allow(digest, json!([read]))).await;
    assert_eq!(status, 200, "{body}");
    let allowed = |s: &Value| {
        [
            s["access"][0]["allowed"].clone(),
            s["access"][1]["allowed"].clone(),
        ]
    };
    assert_eq!(allowed(&body["subscription"]), [json!(false), json!(true)]);

    // An older app's save knows neither: they stay as they are.
    let mut old = draft.clone();
    old["id"] = json!(id);
    old["urgency"] = json!("silent");
    old.as_object_mut()
        .unwrap()
        .retain(|k, _| k != "config" && k != "access");
    let (_, body) = call(&client, "POST", "/v1/subscriptions", Some(old)).await;
    assert_eq!(
        allowed(&body["subscription"]),
        [json!(false), json!(true)],
        "{body}"
    );

    let (_, list) = call(&client, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["actions"], json!([]));
    let decide = "/v1/subscriptions/actions/decide";
    let (status, body) = call(&client, "POST", decide, Some(json!({}))).await;
    assert_eq!(status, 400, "{body}");
    let gone = json!({"approve": [{"id": "gone", "revision": "r"}], "dismiss": ["gone2"]});
    let (status, body) = call(&client, "POST", decide, Some(gone)).await;
    assert_eq!(status, 200, "{body}");
    assert_eq!(
        body["decision"],
        json!({"approved": [], "dismissed": [], "changed": ["gone", "gone2"]})
    );
}

#[tokio::test(flavor = "multi_thread")]
async fn subscriptions_are_saved_changed_tested_and_deleted() {
    let dir = tempfile::tempdir().expect("temp dir");
    let client = open_client(dir.path().display().to_string())
        .await
        .expect("open");
    let draft = json!({
        "title": "Theo's t3skills",
        "description": "Notify me when Theo updates his t3skills repo",
        "script": "notify('x')",
        "schedule": "*/30 * * * *",
        "timezone": "Europe/Vienna",
        "urgency": "urgent",
    });
    let (status, body) = call(&client, "POST", "/v1/subscriptions", Some(draft.clone())).await;
    assert_eq!(status, 200, "{body}");
    let sub = &body["subscription"];
    let id = sub["id"].as_str().expect("id").to_string();
    assert!(!id.is_empty());
    assert_eq!(sub["enabled"], true);
    assert_eq!(sub["createdBy"], "demo-pixel");
    assert!(sub["nextRunAt"].as_i64().unwrap() > now());
    // The same save again is the same subscription.
    let (_, again) = call(&client, "POST", "/v1/subscriptions", Some(draft.clone())).await;
    assert_eq!(again["subscription"]["id"], id.as_str());

    // Replaced by id: the urgency changes.
    let mut edit = draft.clone();
    edit["id"] = json!(id);
    edit["urgency"] = json!("ring");
    let (status, body) = call(&client, "POST", "/v1/subscriptions", Some(edit)).await;
    assert_eq!(
        (status, body["subscription"]["urgency"].clone()),
        (200, json!("ring"))
    );

    let (status, body) = call(
        &client,
        "PUT",
        &format!("/v1/subscriptions/{id}/enabled"),
        Some(json!({"enabled": false})),
    )
    .await;
    assert_eq!(status, 200, "{body}");
    assert_eq!(
        (
            body["subscription"]["enabled"].clone(),
            body["subscription"]["nextRunAt"].clone()
        ),
        (json!(false), json!(0))
    );
    let (status, _) = call(
        &client,
        "POST",
        &format!("/v1/subscriptions/{id}/run"),
        None,
    )
    .await;
    assert_eq!(status, 200);

    let (_, list) = call(&client, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"].as_array().unwrap().len(), 1);
    assert_eq!(list["events"], json!([]));
    // Dismissing notifications names them; one that isn't there is no error.
    let (status, body) = call(
        &client,
        "POST",
        "/v1/subscriptions/events/dismiss",
        Some(json!({"ids": ["e-gone"]})),
    )
    .await;
    assert_eq!((status, body), (200, json!({"dismissed": 0})));
    let (status, body) = call(
        &client,
        "POST",
        "/v1/subscriptions/events/dismiss",
        Some(json!({})),
    )
    .await;
    assert_eq!(status, 400, "{body}");

    // Bad drafts are refused with the reason.
    for (field, value, says) in [
        ("schedule", json!("every hour"), "five cron fields"),
        ("schedule", json!("0 0 8 * * *"), "five cron fields"),
        ("timezone", json!("Vienna"), "time zone"),
        ("urgency", json!("loud"), "Urgency"),
        ("title", json!(" "), "title"),
    ] {
        let mut bad = draft.clone();
        bad[field] = value;
        let (status, body) = call(&client, "POST", "/v1/subscriptions", Some(bad)).await;
        assert_eq!(status, 400, "{field}: {body}");
        assert!(
            body["error"].as_str().unwrap().contains(says),
            "{field}: {body}"
        );
    }

    // Without a job runner a dry run waits: 202, not done.
    let (status, body) = call_waiting(
        &client,
        "POST",
        "/v1/subscriptions/test",
        Some(json!({"script": "log(1)", "requestId": "t-1"})),
        1,
    )
    .await;
    assert_eq!(
        (status, body["test"]["done"].clone()),
        (202, json!(false)),
        "{body}"
    );

    let (status, _) = call(&client, "DELETE", &format!("/v1/subscriptions/{id}"), None).await;
    assert_eq!(status, 200);
    let (_, list) = call(&client, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"], json!([]));
    // Each create with its own request ID is a new subscription, also after
    // a delete; a retry with the same one is the same.
    let mut fresh = draft.clone();
    fresh["requestId"] = json!("5f1e3c2a-0b7d-4e8f-9a6b-1c2d3e4f5a6b");
    let (status, a) = call(&client, "POST", "/v1/subscriptions", Some(fresh.clone())).await;
    assert_eq!(status, 200, "{a}");
    let (_, again) = call(&client, "POST", "/v1/subscriptions", Some(fresh)).await;
    assert_eq!(again["subscription"]["id"], a["subscription"]["id"]);
    let mut other = draft.clone();
    other["requestId"] = json!("0a1b2c3d-4e5f-4061-8728-394a5b6c7d8e");
    let (_, b) = call(&client, "POST", "/v1/subscriptions", Some(other)).await;
    assert_ne!(a["subscription"]["id"], b["subscription"]["id"]);
    assert_ne!(a["subscription"]["id"], json!(id));
    let (_, list) = call(&client, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"].as_array().unwrap().len(), 2);
    // A deleted one stays deleted.
    let mut late = draft.clone();
    late["id"] = json!(id);
    let (status, _) = call(&client, "POST", "/v1/subscriptions", Some(late)).await;
    assert_eq!(status, 409);
    let (status, _) = call(
        &client,
        "PUT",
        &format!("/v1/subscriptions/{id}/enabled"),
        Some(json!({"enabled": true})),
    )
    .await;
    assert_eq!(status, 404);
}
