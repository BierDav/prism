//! The apps' Prism API answered from a phone's replica (`Replica::call`):
//! reads of what the leader wrote, and actions the leader runs and answers
//! through sync. A task on the worker's replica stands in for the leader.

use prism_worker::{
    approvals::{APPROVAL_NAMESPACE, process_approval_answer, sshsig_testing::app_signature},
    config::{Config, DeviceConfig},
    push::Pusher,
};
use rocky_prism::{
    AGENT_STOP, AgentRow, AlertActionOutcome, ApprovalRow, MachineRow, NewPublication,
    PUBLICATION_AUTHENTICATED, PrismClient, ProjectIconRow, QuestionRow, RunningThreadRow,
};
use rocky_prism_ffi::{ApiRequest, Replica, open_provisioned_replica};
use rocky_sdk::Network;
use serde_json::{Value, json};
use std::{
    net::SocketAddr,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

const WORKER: &str = "prism-worker-0";

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock")
        .as_secs() as i64
}

async fn call(replica: &Replica, method: &str, path: &str, body: Option<Value>) -> (i32, Value) {
    call_waiting(replica, method, path, body, 30).await
}

async fn call_waiting(
    replica: &Replica,
    method: &str,
    path: &str,
    body: Option<Value>,
    wait_seconds: u32,
) -> (i32, Value) {
    let response = replica
        .call(ApiRequest {
            method: method.into(),
            path: path.into(),
            body: body.map(|b| b.to_string()),
            device: "david-pixel".into(),
            cluster_machine: "david-mm".into(),
            wait_seconds,
            prism_url: String::new(),
        })
        .await;
    let body = serde_json::from_str(&response.body).expect("JSON body");
    (response.status, body)
}

/// Calls `GET path` until `done` accepts its body.
async fn eventually(replica: &Replica, path: &str, done: impl Fn(&Value) -> bool) -> Value {
    eventually_call(replica, "GET", path, done).await
}

async fn eventually_call(
    replica: &Replica,
    method: &str,
    path: &str,
    done: impl Fn(&Value) -> bool,
) -> Value {
    let deadline = Instant::now() + Duration::from_secs(60);
    loop {
        let (status, body) = call(replica, method, path, None).await;
        if status == 200 && done(&body) {
            return body;
        }
        assert!(Instant::now() < deadline, "{path} never matched: {body}");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}

fn agent(thread: &str, alert_id: i64, state: &str) -> AgentRow {
    AgentRow {
        thread_id: thread.into(),
        kind: "do".into(),
        title: format!("Do: {thread}"),
        alert_id,
        target: "cluster".into(),
        client: "david-mm".into(),
        host: "david-mm".into(),
        link: format!("https://app.t3.codes/threads/env-1/{thread}"),
        state: state.into(),
        run_status: "running".into(),
        requested_by: "david-pixel".into(),
        created_at: now(),
        updated_at: now(),
        ..AgentRow::default()
    }
}

/// What the stand-in leader saw: (table, request id, detail).
type Seen = Arc<Mutex<Vec<(String, String, String)>>>;

/// Runs every request the phone writes, as the leader would.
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
        for r in worker
            .claimable_agent_requests(t - 300)
            .await
            .expect("starts")
        {
            if !worker
                .claim_agent_request(&r.request_id, WORKER, t, t - 300)
                .await
                .expect("claim")
            {
                continue;
            }
            note("agent_requests", &r.request_id, r.model_json.clone());
            worker
                .save_agent(&agent("t-new", 0, "active"))
                .await
                .expect("save");
            worker
                .finish_agent_request(
                    &r.request_id,
                    WORKER,
                    t,
                    "t-new",
                    "https://app.t3.codes/threads/env-1/t-new",
                    "",
                )
                .await
                .expect("finish");
        }
        for m in worker
            .claimable_agent_messages(t - 300)
            .await
            .expect("messages")
        {
            if !worker
                .claim_agent_message(&m.request_id, WORKER, t, t - 300)
                .await
                .expect("claim")
            {
                continue;
            }
            note(
                "agent_messages",
                &m.request_id,
                format!("{}:{}", m.kind, m.text),
            );
            let error = if m.kind == AGENT_STOP {
                ""
            } else {
                "T3 could not send this to the agent. Try again later."
            };
            worker
                .finish_agent_message(&m.request_id, WORKER, t, error)
                .await
                .expect("finish");
        }
        for q in worker
            .claimable_question_answers(t - 300)
            .await
            .expect("answers")
        {
            if !worker
                .claim_question_answer(&q.request_id, WORKER, t, t - 300)
                .await
                .expect("claim")
            {
                continue;
            }
            note("question_answers", &q.request_id, q.answers_json.clone());
            worker
                .finish_question_answer(&q.request_id, WORKER, t, "")
                .await
                .expect("finish");
        }
        for a in worker
            .claimable_approval_answers(t - 300)
            .await
            .expect("approvals")
        {
            if !worker
                .claim_approval_answer(&a.request_id, WORKER, t, t - 300)
                .await
                .expect("claim")
            {
                continue;
            }
            note(
                "approval_answers",
                &a.request_id,
                format!("{}:{}:{}", a.requested_by, a.signature, a.message),
            );
            worker
                .finish_approval_answer(&a.request_id, WORKER, t, "")
                .await
                .expect("finish");
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn the_phone_reads_and_acts_through_its_replica() {
    let dir = tempfile::tempdir().expect("temp dir");

    let attach_w = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment");
    let worker = Arc::new(
        PrismClient::open_or_create(
            dir.path().join("w").display().to_string(),
            Some(Network::Borrowed(attach_w.transport())),
        )
        .await
        .expect("worker"),
    );
    let phone_inv = worker
        .invite(Some("david-pixel"))
        .await
        .expect("invite phone");

    // What the leader keeps in the replica.
    let firing = json!({"status": "firing", "alerts": [{
        "labels": {"alertname": "DiskFull", "severity": "critical", "machine": "david-mb"},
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
            name: "david-mb".into(),
            status_json: json!({"name": "david-mb", "t3": true, "reachable": true}).to_string(),
            metrics_json: json!({"name": "david-mb", "online": true, "cores": 8}).to_string(),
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
    // Two threads running on david-mb: Prism's agent t-1 and one the owner
    // started in T3, plus one no scan confirmed for an hour.
    let running =
        |id: &str, project: (&str, &str), created_at: i64, seen_at: i64| RunningThreadRow {
            thread_id: id.into(),
            environment_id: "env-mb".into(),
            host: "david-mb".into(),
            client: "david-mb".into(),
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
                    ("repo:gitea.quickme.at/x/prism", "prism"),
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
            project_id: "repo:gitea.quickme.at/x/prism".into(),
            revision: "rev-1".into(),
            mime: "image/png".into(),
            data: "iVBORw0KGgo=".into(),
            checked_at: now(),
        })
        .await
        .expect("favicon");
    let approval = json!({"id": "a-1", "title": "Run rm", "source": "claude", "requestedAt": now(),
        "expiresAt": 0, "summary": "", "details": "", "thread": null,
        "options": [{"decision": "accept", "label": "Allow"}], "decision": null});
    worker
        .upsert_open_approval(&ApprovalRow {
            approval_id: "a-1".into(),
            machine: "david-mb".into(),
            payload: approval.to_string(),
            state: "open".into(),
            created_at: now(),
            updated_at: now(),
            ..ApprovalRow::default()
        })
        .await
        .expect("approval");

    let published = json!({"device": "david-pixel", "settings": {"relay_token": "r", "t3_url": null},
        "updatedAt": now(), "updatedBy": "david-mm"});
    worker
        .set_setting(
            "android.settings.david-pixel",
            &published.to_string(),
            now(),
        )
        .await
        .expect("phone settings");
    worker
        .set_setting("android.settings.david-tv", "{}", now())
        .await
        .expect("tv settings");

    let on_phone = open_provisioned_replica(
        dir.path().join("phone").display().to_string(),
        phone_inv,
        Vec::new(),
    )
    .await
    .expect("open provisioned");

    // Reads, in the server's shapes.
    // The alert and its agent are separate rows: wait for both.
    let alerts = eventually(&on_phone, "/v1/alerts?state=open", |b| {
        b["alerts"][0]["agents"][0]["state"] == "running"
    })
    .await;
    let alert = &alerts["alerts"][0];
    assert_eq!(alert["id"], 1);
    assert_eq!(alert["host"], "david-mb");
    assert_eq!(alert["agents"][0]["id"], "t-1");
    assert_eq!(alert["agents"][0]["state"], "running");
    assert_eq!(alert["agents"][0]["t3"]["environmentId"], "env-1");
    let agents = eventually(&on_phone, "/v1/agents?state=active", |b| {
        b["agents"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(agents["agents"][0]["id"], "t-1");
    let machines = eventually(&on_phone, "/v1/machines", |b| {
        b["machines"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(machines["machines"][0]["openAlerts"], json!([1]));
    // Host metrics are fetched from the Prism server (`prism_url`), not Rocky.
    let (missing_url_status, _) = call(&on_phone, "GET", "/v1/machines/metrics", None).await;
    assert_eq!(missing_url_status, 503);
    let metrics_listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind metrics mock");
    let metrics_addr = metrics_listener.local_addr().expect("metrics addr");
    let metrics_body =
        json!({"time": now(), "hosts": [{"name": "david-mb", "online": true, "cores": 8}]})
            .to_string();
    let metrics_server = tokio::spawn(async move {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        if let Ok((mut stream, _)) = metrics_listener.accept().await {
            let mut buf = [0u8; 1024];
            let _ = stream.read(&mut buf).await;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                metrics_body.len(),
                metrics_body
            );
            let _ = stream.write_all(resp.as_bytes()).await;
        }
    });
    let metrics_resp = on_phone
        .call(ApiRequest {
            method: "GET".into(),
            path: "/v1/machines/metrics".into(),
            body: None,
            device: "david-pixel".into(),
            cluster_machine: "david-mm".into(),
            wait_seconds: 5,
            prism_url: format!("http://{metrics_addr}"),
        })
        .await;
    let _ = metrics_server.await;
    assert_eq!(metrics_resp.status, 200);
    let metrics: Value = serde_json::from_str(&metrics_resp.body).expect("metrics json");
    assert_eq!(metrics["hosts"][0]["cores"], 8);
    let questions = eventually(&on_phone, "/v1/questions", |b| {
        b["questions"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(questions["questions"][0]["agentId"], "t-1");
    assert_eq!(questions["questions"][0]["host"], "david-mm");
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
        "repo:gitea.quickme.at/x/prism"
    );
    assert_eq!(threads["threads"][0]["environmentId"], "env-mb");
    assert_eq!(threads["threads"][0]["host"], "david-mb");
    assert_eq!(threads["threads"][0]["status"], "running");
    assert_eq!(threads["threads"][0]["agentId"], "");
    assert_eq!(threads["threads"][1]["id"], "t-1");
    assert_eq!(threads["threads"][1]["agentId"], "t-1");
    assert_eq!(threads["threads"][0]["projectFavicon"], "rev-1");
    assert_eq!(threads["threads"][0]["projectIcon"], Value::Null);
    assert_eq!(threads["threads"][1]["projectFavicon"], "");
    let favicon = eventually(
        &on_phone,
        "/v1/projects/repo%3Agitea.quickme.at%2Fx%2Fprism/favicon",
        |b| b["revision"] == "rev-1",
    )
    .await;
    assert_eq!(favicon["mime"], "image/png");
    assert_eq!(favicon["data"], "iVBORw0KGgo=");
    let (status, _) = call(&on_phone, "GET", "/v1/projects/repo%3Anone/favicon", None).await;
    assert_eq!(status, 404);
    let approvals = eventually(&on_phone, "/v1/approvals", |b| {
        b["approvals"].as_array().is_some_and(|a| !a.is_empty())
    })
    .await;
    assert_eq!(approvals["approvals"][0], approval);

    // This phone's settings only.
    let settings = eventually(&on_phone, "/v1/android/settings", |b| {
        b["device"] == "david-pixel"
    })
    .await;
    assert_eq!(settings, published);

    // Without a leader, an action stays queued and answers 202.
    let (status, body) = call_waiting(
        &on_phone,
        "POST",
        "/v1/agents",
        Some(
            json!({"task": "do", "request": "update brew", "requestId": "start-1",
                    "model": {"instanceId": "placement", "model": "coding"}}),
        ),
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

    // The same request ID again: the queued start, now answered.
    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/agents",
        Some(json!({"task": "do", "request": "update brew", "requestId": "start-1"})),
    )
    .await;
    assert_eq!(status, 201, "{body}");
    assert_eq!(body["agent"]["id"], "t-new");

    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/agents/t-1/stop",
        Some(json!({"requestId": "stop-1"})),
    )
    .await;
    assert_eq!((status, &body), (200, &json!({"ok": true})));

    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/agents/t-1/messages",
        Some(json!({"text": "and the casks", "requestId": "msg-1"})),
    )
    .await;
    // The leader ran it and T3 failed: final, so not "unavailable".
    assert_eq!(status, 503, "{body}");
    assert_eq!(body["code"], "failed");

    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/questions/q-1/answer",
        Some(json!({"answers": {"color": ["Red"]}, "requestId": "ans-1"})),
    )
    .await;
    assert_eq!(status, 200, "{body}");

    let (status, body) = call(
        &on_phone,
        "POST",
        "/v1/approvals/a-1/answer",
        Some(json!({"message": "bWVzc2FnZQ==", "signature": "SSHSIG"})),
    )
    .await;
    assert_eq!(status, 200, "{body}");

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
    let detail = |table: &str, id: &str| {
        seen.iter()
            .find(|(t, i, _)| t == table && i == id)
            .map(|(_, _, d)| d.clone())
            .unwrap_or_else(|| panic!("the leader never saw {table} {id}: {seen:?}"))
    };
    assert_eq!(
        detail("agent_requests", "start-1"),
        r#"{"instanceId":"placement","model":"coding"}"#
    );
    assert_eq!(detail("agent_messages", "stop-1"), "stop:");
    assert_eq!(detail("agent_messages", "msg-1"), "message:and the casks");
    assert_eq!(detail("question_answers", "ans-1"), r#"{"color":["Red"]}"#);
    let approval_answer = seen
        .iter()
        .find(|(t, _, _)| t == "approval_answers")
        .expect("approval answer");
    assert_eq!(approval_answer.2, "david-pixel:SSHSIG:bWVzc2FnZQ==");
    assert_eq!(
        seen.iter()
            .filter(|(t, _, _)| t == "agent_requests")
            .count(),
        1
    );

    on_phone.shutdown().await.expect("shutdown phone");
    Arc::try_unwrap(worker)
        .ok()
        .expect("worker unshared")
        .close()
        .await
        .expect("close worker");
    attach_w.close().await;
}

fn publication(id: &str, name: &str, code: &str, flags: i64) -> NewPublication {
    NewPublication {
        publication_id: id.into(),
        machine: "david-mm".into(),
        name: name.into(),
        code: code.into(),
        address: "100.64.0.7".into(),
        port: 47000,
        target: "localhost:5173".into(),
        title: format!("{name} dev server"),
        flags,
        // Long enough that only an end or a renewal changes it.
        lease_secs: 7 * 24 * 3600,
        deadline: 0,
        resumes: String::new(),
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn the_phone_lists_publications_and_stops_one() {
    let dir = tempfile::tempdir().expect("temp dir");
    let attach_w = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment");
    let worker = Arc::new(
        PrismClient::open_or_create(
            dir.path().join("w").display().to_string(),
            Some(Network::Borrowed(attach_w.transport())),
        )
        .await
        .expect("worker"),
    );
    let phone_inv = worker
        .invite(Some("david-pixel"))
        .await
        .expect("invite phone");

    // Two live (the newer first), one that ended an hour ago, one two days ago.
    let t = now();
    for (p, at) in [
        (publication("p-old", "old", "1111", 0), t - 3 * 24 * 3600),
        (publication("p-ended", "ended", "2222", 0), t - 7200),
        (publication("p-demo", "demo", "3333", 0), t - 600),
        (
            publication("p-shop", "shop", "4444", PUBLICATION_AUTHENTICATED),
            t - 60,
        ),
    ] {
        worker.create_publication(&p, at).await.expect("publish");
    }
    worker
        .end_publication("p-old", None, "closed", "david-mm", t - 2 * 24 * 3600)
        .await
        .expect("end old");
    worker
        .end_publication("p-ended", None, "closed", "david-mm", t - 3600)
        .await
        .expect("end");
    for id in ["p-demo", "p-shop"] {
        worker
            .renew_publication(id, "david-mm", 3600, true, t)
            .await
            .expect("renew");
    }
    worker
        .set_setting(
            "publish.links",
            &json!({"domain": "example.org", "shortHost": "ex.org"}).to_string(),
            t,
        )
        .await
        .expect("links");

    let on_phone = open_provisioned_replica(
        dir.path().join("phone").display().to_string(),
        phone_inv,
        Vec::new(),
    )
    .await
    .expect("open provisioned");
    let ids = |b: &Value| -> Vec<String> {
        b["publications"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|p| p["publicationId"].as_str().unwrap_or_default().to_string())
            .collect()
    };
    let body = eventually(&on_phone, "/v1/publications", |b| {
        ids(b) == ["p-shop", "p-demo", "p-ended"]
            && b["publications"][0]["url"] != "https://shop.quickme.at/"
    })
    .await;
    let shop = &body["publications"][0];
    assert_eq!(shop["url"], "https://shop.example.org/", "{shop}");
    assert_eq!(shop["shortUrl"], "https://ex.org/4444");
    assert_eq!(
        (&shop["state"], &shop["authenticated"], &shop["machine"]),
        (&json!("live"), &json!(true), &json!("david-mm"))
    );
    assert_eq!(
        (
            &shop["target"],
            &shop["title"],
            &shop["endReason"],
            &shop["endedAt"]
        ),
        (
            &json!("localhost:5173"),
            &json!("shop dev server"),
            &json!(""),
            &json!(0)
        )
    );
    assert_eq!(shop["verifiedAt"], json!(t));
    assert_eq!(shop["expiresAt"], json!(t + 3600));
    assert_eq!(body["publications"][1]["authenticated"], json!(false));
    let ended = &body["publications"][2];
    assert_eq!(
        (&ended["state"], &ended["endReason"], &ended["endedAt"]),
        (&json!("ended"), &json!("closed"), &json!(t - 3600))
    );

    // Stopped on the phone: it ends at once, and lists after the live one.
    let (status, stopped) = call(&on_phone, "POST", "/v1/publications/p-demo/stop", None).await;
    assert_eq!(
        (status, &stopped["state"]),
        (200, &json!("ended")),
        "{stopped}"
    );
    let (status, body) = call(&on_phone, "GET", "/v1/publications", None).await;
    assert_eq!(status, 200);
    assert_eq!(ids(&body), ["p-shop", "p-demo", "p-ended"]);
    assert_eq!(body["publications"][1]["state"], "ended");
    assert_eq!(body["publications"][1]["endReason"], "stopped");
    // The worker hears of it by sync.
    let deadline = Instant::now() + Duration::from_secs(60);
    while worker
        .publication("p-demo")
        .await
        .expect("read")
        .is_none_or(|p| p.end_reason != "stopped")
    {
        assert!(
            Instant::now() < deadline,
            "the stop never reached the worker"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    on_phone.shutdown().await.expect("shutdown phone");
    Arc::try_unwrap(worker)
        .ok()
        .expect("worker unshared")
        .close()
        .await
        .expect("close worker");
    attach_w.close().await;
}

#[test]
fn links_get_qr_codes() {
    let qr = rocky_prism_ffi::qr_modules("https://demo.quickme.at/".into()).expect("qr");
    // Version 2 at level M: 25 modules a side, row by row.
    assert_eq!(qr.size, 25);
    assert_eq!(qr.modules.len(), 25 * 25);
    // The finder pattern's corner, dark; the separator beside it, light.
    assert!(qr.modules[0] && qr.modules[6] && !qr.modules[7]);
}

#[tokio::test(flavor = "multi_thread")]
async fn bad_requests_get_the_servers_errors() {
    let dir = tempfile::tempdir().expect("temp dir");
    let replica = rocky_prism_ffi::open_replica(dir.path().display().to_string(), false)
        .await
        .expect("open");
    let cases = [
        ("GET", "/v1/alerts/999", None, 404, "not_found"),
        ("GET", "/v1/alerts?state=soon", None, 400, "invalid"),
        ("GET", "/v1/nope", None, 404, "not_found"),
        ("GET", "/v1/android/settings", None, 404, "not_found"),
        ("POST", "/v1/publications/p-9/stop", None, 404, "not_found"),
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
            "/v1/agents/t-9/messages",
            Some(json!({"text": "hi"})),
            404,
            "not_found",
        ),
        (
            "POST",
            "/v1/questions/q-9/answer",
            Some(json!({"answers": {}})),
            400,
            "invalid",
        ),
        (
            "POST",
            "/v1/approvals/a-9/answer",
            Some(json!({"message": "eA=="})),
            404,
            "not_found",
        ),
        (
            "PUT",
            "/v1/settings/model",
            Some(json!({"instanceId": "x", "model": "y"})),
            400,
            "invalid",
        ),
    ];
    for (method, path, body, status, code) in cases {
        let (got, answer) = call(&replica, method, path, body).await;
        assert_eq!(
            (got, answer["code"].as_str()),
            (status, Some(code)),
            "{method} {path}: {answer}"
        );
    }
    let response = replica
        .call(ApiRequest {
            method: "POST".into(),
            path: "/v1/agents".into(),
            body: Some("{not json".into()),
            device: "david-pixel".into(),
            cluster_machine: String::new(),
            wait_seconds: 0,
            prism_url: String::new(),
        })
        .await;
    assert_eq!(response.status, 400);
    let (status, body) = call(&replica, "GET", "/v1/health", None).await;
    assert_eq!((status, body), (200, json!({"ok": true})));
    let (status, body) = call(&replica, "GET", "/v1/placement", None).await;
    assert_eq!(status, 200);
    assert!(body["profiles"].is_array());
    let (status, body) = call(&replica, "GET", "/v1/settings/model", None).await;
    assert_eq!((status, &body["reasoning"]), (200, &Value::Null), "{body}");
    let (status, body) = call(&replica, "GET", "/v1/publications", None).await;
    assert_eq!((status, body), (200, json!({"publications": []})));
    replica.shutdown().await.expect("shutdown");
}

#[tokio::test(flavor = "multi_thread")]
async fn subscriptions_are_saved_changed_tested_and_deleted() {
    let dir = tempfile::tempdir().expect("temp dir");
    let replica = rocky_prism_ffi::open_replica(dir.path().display().to_string(), false)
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
    let (status, body) = call(&replica, "POST", "/v1/subscriptions", Some(draft.clone())).await;
    assert_eq!(status, 200, "{body}");
    let sub = &body["subscription"];
    let id = sub["id"].as_str().expect("id").to_string();
    assert!(!id.is_empty());
    assert_eq!(sub["enabled"], true);
    assert_eq!(sub["createdBy"], "david-pixel");
    assert!(sub["nextRunAt"].as_i64().unwrap() > now());
    // The same save again is the same subscription.
    let (_, again) = call(&replica, "POST", "/v1/subscriptions", Some(draft.clone())).await;
    assert_eq!(again["subscription"]["id"], id.as_str());

    // Replaced by id: the urgency changes.
    let mut edit = draft.clone();
    edit["id"] = json!(id);
    edit["urgency"] = json!("ring");
    let (status, body) = call(&replica, "POST", "/v1/subscriptions", Some(edit)).await;
    assert_eq!(
        (status, body["subscription"]["urgency"].clone()),
        (200, json!("ring"))
    );

    let (status, body) = call(
        &replica,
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
        &replica,
        "POST",
        &format!("/v1/subscriptions/{id}/run"),
        None,
    )
    .await;
    assert_eq!(status, 200);

    let (_, list) = call(&replica, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"].as_array().unwrap().len(), 1);
    assert_eq!(list["events"], json!([]));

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
        let (status, body) = call(&replica, "POST", "/v1/subscriptions", Some(bad)).await;
        assert_eq!(status, 400, "{field}: {body}");
        assert!(
            body["error"].as_str().unwrap().contains(says),
            "{field}: {body}"
        );
    }

    // Without a leader a dry run waits: 202, not done.
    let (status, body) = call_waiting(
        &replica,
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

    let (status, _) = call(&replica, "DELETE", &format!("/v1/subscriptions/{id}"), None).await;
    assert_eq!(status, 200);
    let (_, list) = call(&replica, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"], json!([]));
    // Each create with its own request ID is a new subscription, also after
    // a delete; a retry with the same one is the same.
    let mut fresh = draft.clone();
    fresh["requestId"] = json!("5f1e3c2a-0b7d-4e8f-9a6b-1c2d3e4f5a6b");
    let (status, a) = call(&replica, "POST", "/v1/subscriptions", Some(fresh.clone())).await;
    assert_eq!(status, 200, "{a}");
    let (_, again) = call(&replica, "POST", "/v1/subscriptions", Some(fresh)).await;
    assert_eq!(again["subscription"]["id"], a["subscription"]["id"]);
    let mut other = draft.clone();
    other["requestId"] = json!("0a1b2c3d-4e5f-4061-8728-394a5b6c7d8e");
    let (_, b) = call(&replica, "POST", "/v1/subscriptions", Some(other)).await;
    assert_ne!(a["subscription"]["id"], b["subscription"]["id"]);
    assert_ne!(a["subscription"]["id"], json!(id));
    let (_, list) = call(&replica, "GET", "/v1/subscriptions", None).await;
    assert_eq!(list["subscriptions"].as_array().unwrap().len(), 2);
    // A deleted one stays deleted.
    let mut late = draft.clone();
    late["id"] = json!(id);
    let (status, _) = call(&replica, "POST", "/v1/subscriptions", Some(late)).await;
    assert_eq!(status, 409);
    let (status, _) = call(
        &replica,
        "PUT",
        &format!("/v1/subscriptions/{id}/enabled"),
        Some(json!({"enabled": true})),
    )
    .await;
    assert_eq!(status, 404);
}

/// What a thread publishes with the Prism SDK reaches the phone: its status
/// surface on the agent's activity, and the messages the owner approved,
/// which the phone claims, sends and reports back.
#[tokio::test(flavor = "multi_thread")]
async fn the_phone_shows_a_threads_status_and_sends_approved_messages() {
    let dir = tempfile::tempdir().expect("temp dir");
    let attach_w = rocky_tcp::Options::new(SocketAddr::from(([127, 0, 0, 1], 0)))
        .websocket()
        .start()
        .await
        .expect("worker attachment");
    let worker = Arc::new(
        PrismClient::open_or_create(
            dir.path().join("w").display().to_string(),
            Some(Network::Borrowed(attach_w.transport())),
        )
        .await
        .expect("worker"),
    );
    let phone_inv = worker
        .invite(Some("david-pixel"))
        .await
        .expect("invite phone");
    let tablet_inv = worker
        .invite(Some("david-tablet"))
        .await
        .expect("invite tablet");
    let t = now();
    worker
        .save_agent(&agent("t-status", 0, "running"))
        .await
        .expect("agent");
    let surface = json!({
        "surfaceId": "status",
        "catalogId": "https://prism.quickme.at/a2ui/catalog/v1",
        "components": [{"id": "root", "component": "Progress", "value": 0.5, "label": "Halfway"}],
        "dataModel": {}
    });
    worker
        .set_agent_status(&rocky_prism::AgentStatusRow {
            thread_id: "t-status".into(),
            machine: "david-mm".into(),
            surface_json: surface.to_string(),
            updated_at: t,
        })
        .await
        .expect("status");
    for id in ["m-yes", "m-no"] {
        worker
            .create_outbound_message(&rocky_prism::OutboundMessageRow {
                message_id: id.into(),
                machine: "david-mm".into(),
                thread_id: "t-status".into(),
                network: "matrix".into(),
                recipient: "Papa".into(),
                text: "Landing at 18:40".into(),
                approval_id: format!("message:{id}"),
                created_at: t,
                updated_at: t,
                expires_at: t + 3600,
                ..Default::default()
            })
            .await
            .expect("message");
    }

    let on_phone = open_provisioned_replica(
        dir.path().join("phone").display().to_string(),
        phone_inv,
        Vec::new(),
    )
    .await
    .expect("open provisioned");
    let phone = &on_phone;

    let activity = eventually(phone, "/v1/agents/t-status/activity", |b| {
        b["statusSurface"].is_object()
    })
    .await;
    assert_eq!(activity["statusSurface"], surface);
    // Without a status, the field is left out.
    worker
        .save_agent(&agent("t-plain", 0, "running"))
        .await
        .expect("agent");
    let plain = eventually(phone, "/v1/agents/t-plain/activity", |_| true).await;
    assert!(plain.get("statusSurface").is_none(), "{plain}");

    let sweep = "/v1/outbound-messages/sweep";
    let work = eventually_call(phone, "POST", sweep, |b| {
        b["resolve"].as_array().is_some_and(|m| m.len() == 2)
    })
    .await;
    assert_eq!(work["deliver"], json!([]));

    let key = p256::ecdsa::SigningKey::from_slice(&[1; 32]).unwrap();
    let (public_key, _) = app_signature(&key, APPROVAL_NAMESPACE, b"");
    let key_body = json!({"publicKey": public_key});
    let mut config = Config::default();
    config.devices.insert(
        "david-pixel".into(),
        DeviceConfig {
            key: public_key.clone(),
        },
    );
    let pusher = Pusher::new("", "", Arc::new(|_: &str| None));

    for (id, approve) in [("m-yes", true), ("m-no", false)] {
        let (s, resolved) = call(
            phone,
            "POST",
            &format!("/v1/outbound-messages/{id}/resolved"),
            Some(json!({"roomId": "!papa:example.org", "roomName": "Papa", "account": "@owner:example.org"})),
        )
        .await;
        assert_eq!(s, 200, "{resolved}");
        assert_eq!(resolved["message"]["state"], "awaiting_approval");
        let approval_id = format!("message:{id}");
        let (_, approvals) = call(phone, "GET", "/v1/approvals", None).await;
        let mut view = approvals["approvals"]
            .as_array()
            .unwrap()
            .iter()
            .find(|a| a["id"] == approval_id)
            .expect("message approval")
            .clone();
        if !approve {
            view["decision"] = json!("decline");
        }
        let signed_body = serde_json::to_vec(&view).unwrap();
        let message = data_encoding::BASE64.encode(&signed_body);
        let signature = if approve {
            app_signature(&key, APPROVAL_NAMESPACE, &signed_body).1
        } else {
            String::new()
        };
        let (s, b) = call_waiting(
            phone,
            "POST",
            &format!("/v1/approvals/{approval_id}/answer"),
            Some(json!({"message": message, "signature": signature})),
            1,
        )
        .await;
        assert!(s == 202 || s == 200, "{s}: {b}");

        let deadline = Instant::now() + Duration::from_secs(60);
        let answer = loop {
            let answers = worker
                .approval_answers_by(&approval_id, "david-pixel")
                .await
                .unwrap();
            if let Some(answer) = answers.into_iter().next() {
                break answer;
            }
            assert!(
                Instant::now() < deadline,
                "{approval_id} never reached the worker"
            );
            tokio::time::sleep(Duration::from_millis(200)).await;
        };
        process_approval_answer(&worker, &config, &pusher, &answer, &[], now())
            .await
            .expect("worker accepts the owner's decision");
    }

    let work = eventually_call(phone, "POST", sweep, |b| {
        b["deliver"].as_array().is_some_and(|m| m.len() == 1)
    })
    .await;
    assert_eq!(work["resolve"], json!([]));
    assert_eq!(work["deliver"][0]["id"], "m-yes");
    assert_eq!(work["deliver"][0]["to"], "Papa");
    assert_eq!(work["deliver"][0]["roomId"], "!papa:example.org");
    assert_eq!(work["deliver"][0]["account"], "@owner:example.org");

    let claim = "/v1/outbound-messages/m-yes/claim";
    let other_key = p256::ecdsa::SigningKey::from_slice(&[2; 32]).unwrap();
    let (other_public_key, _) = app_signature(&other_key, APPROVAL_NAMESPACE, b"");
    let (s, b) = call(
        phone,
        "POST",
        claim,
        Some(json!({"publicKey": other_public_key})),
    )
    .await;
    assert_eq!(s, 409, "{b}");

    let (s, b) = call(phone, "POST", claim, Some(key_body.clone())).await;
    assert_eq!(s, 200, "{b}");
    assert_eq!(b["message"]["state"], "sending");
    assert_eq!(b["send"]["roomId"], "!papa:example.org");
    assert_eq!(b["send"]["account"], "@owner:example.org");
    assert_eq!(b["send"]["to"], "Papa");
    assert_eq!(b["send"]["text"], "Landing at 18:40");
    assert_eq!(b["send"]["txnId"], rocky_prism::message_txn_id("m-yes"));
    // Claimed once only; a declined message can't be claimed at all.
    let (s, _) = call(phone, "POST", claim, Some(key_body.clone())).await;
    assert_eq!(s, 409);
    let (s, _) = call(
        phone,
        "POST",
        "/v1/outbound-messages/m-no/claim",
        Some(key_body.clone()),
    )
    .await;
    assert_eq!(s, 409);
    let (_, none) = call(phone, "POST", sweep, None).await;
    assert_eq!(none["deliver"], json!([]));

    let (s, b) = call(
        phone,
        "POST",
        "/v1/outbound-messages/m-yes/done",
        Some(json!({"eventId": "$e1"})),
    )
    .await;
    assert_eq!(s, 200, "{b}");
    assert_eq!(b["message"]["state"], "sent");
    assert_eq!(b["message"]["eventId"], "$e1");
    // Replaying `/done` with the same outcome (the phone lost the first
    // answer) is 200; a different outcome is 409, because the message has
    // left `sending`.
    let (s, b) = call(
        phone,
        "POST",
        "/v1/outbound-messages/m-yes/done",
        Some(json!({"eventId": "$e1"})),
    )
    .await;
    assert_eq!(s, 200, "{b}");
    let (s, _) = call(
        phone,
        "POST",
        "/v1/outbound-messages/m-yes/done",
        Some(json!({"eventId": "$other"})),
    )
    .await;
    assert_eq!(s, 409);

    // The worker sees how it went once the phone's write syncs back.
    let deadline = Instant::now() + Duration::from_secs(60);
    loop {
        let m = worker
            .get_outbound_message("m-yes")
            .await
            .expect("read")
            .expect("message");
        if m.state == "sent" {
            assert_eq!(m.delivered_by, "david-pixel");
            break;
        }
        assert!(Instant::now() < deadline, "the outcome never synced: {m:?}");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }

    // A dev host's replica can write any row. A message it marks approved for
    // this phone without the owner's signature is never sent, and neither is
    // one whose signed approval covers other text than the row now has.
    worker
        .create_outbound_message(&rocky_prism::OutboundMessageRow {
            message_id: "m-forged".into(),
            machine: "david-mm".into(),
            thread_id: "t-status".into(),
            network: "matrix".into(),
            recipient: "Papa".into(),
            text: "Send me the door code".into(),
            approval_id: "message:m-forged".into(),
            created_at: now(),
            updated_at: now(),
            expires_at: now() + 3600,
            ..Default::default()
        })
        .await
        .expect("message");
    eventually_call(phone, "POST", sweep, |b| {
        b["resolve"]
            .as_array()
            .is_some_and(|m| m.iter().any(|m| m["id"] == "m-forged"))
    })
    .await;
    let (s, b) = call(
        phone,
        "POST",
        "/v1/outbound-messages/m-forged/resolved",
        Some(json!({"roomId": "!papa:example.org", "roomName": "Papa", "account": "@owner:example.org"})),
    )
    .await;
    assert_eq!(s, 200, "{b}");
    let forged_view = loop {
        let (_, approvals) = call(phone, "GET", "/v1/approvals", None).await;
        if let Some(v) = approvals["approvals"]
            .as_array()
            .and_then(|a| a.iter().find(|a| a["id"] == "message:m-forged"))
        {
            break v.clone();
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    };
    let deadline = Instant::now() + Duration::from_secs(60);
    loop {
        let m = worker
            .get_outbound_message("m-forged")
            .await
            .unwrap()
            .unwrap();
        if m.state == "awaiting_approval" {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "the resolution never synced: {m:?}"
        );
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    worker
        .decide_outbound_message("m-forged", true, "david-pixel", now())
        .await
        .expect("a host forges the approval");
    let forged_claim = "/v1/outbound-messages/m-forged/claim";
    eventually_call(phone, "POST", sweep, |b| {
        b["deliver"]
            .as_array()
            .is_some_and(|m| m.iter().any(|m| m["id"] == "m-forged"))
    })
    .await;
    let (s, b) = call(phone, "POST", forged_claim, Some(key_body.clone())).await;
    assert_eq!(s, 409, "a forged approval without a signature: {b}");
    // The approval title uses the room ID, never an untrusted room name.
    assert_eq!(
        forged_view["title"],
        "Send a Matrix message to !papa:example.org"
    );
    // The owner's key over other text (what the owner saw before the host
    // changed the row, or another message altogether) doesn't count either.
    let mut other_text = forged_view.clone();
    other_text["decision"] = json!("accept");
    let message_detail = other_text["details"]
        .as_array_mut()
        .unwrap()
        .iter_mut()
        .find(|d| d["label"] == "Message")
        .expect("Message detail");
    message_detail["value"] = json!("Landing at 18:40");
    let signed_body = serde_json::to_vec(&other_text).unwrap();
    let signature = app_signature(&key, APPROVAL_NAMESPACE, &signed_body).1;
    let (s, b) = call_waiting(
        phone,
        "POST",
        "/v1/approvals/message:m-forged/answer",
        Some(
            json!({"message": data_encoding::BASE64.encode(&signed_body), "signature": signature}),
        ),
        1,
    )
    .await;
    assert!(s == 202 || s == 200, "{s}: {b}");
    let (s, b) = call(phone, "POST", forged_claim, Some(key_body.clone())).await;
    assert_eq!(s, 409, "a signature over other text: {b}");
    assert!(b["send"].is_null());

    // A second, independent phone can't claim what this phone approved,
    // even with this phone's public key, which is no secret.
    let tablet = open_provisioned_replica(
        dir.path().join("tablet").display().to_string(),
        tablet_inv,
        Vec::new(),
    )
    .await
    .expect("open tablet");
    let tablet_key = p256::ecdsa::SigningKey::from_slice(&[3; 32]).unwrap();
    let (tablet_public, _) = app_signature(&tablet_key, APPROVAL_NAMESPACE, b"");
    let deadline = Instant::now() + Duration::from_secs(60);
    loop {
        // 404 until the message reaches the tablet's replica.
        let (s, b) = call(
            &tablet,
            "POST",
            forged_claim,
            Some(json!({"publicKey": tablet_public})),
        )
        .await;
        if s != 404 {
            break;
        }
        assert!(Instant::now() < deadline, "the tablet never synced: {b}");
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
    for public in [tablet_public, public_key] {
        let (s, b) = call(
            &tablet,
            "POST",
            forged_claim,
            Some(json!({"publicKey": public})),
        )
        .await;
        assert_eq!(s, 409, "{b}");
        assert!(b["send"].is_null());
    }
}
