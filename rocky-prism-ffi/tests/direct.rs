//! The phone routes requests and never runs them (`api.rs`): while the
//! workers are unreachable it writes each request for a live `prism host`
//! or leaves it unclaimed for the leader, and T3 never hears from it. A
//! fake T3 (MCP and client API), a fake host `/health` and a fake workers'
//! health endpoint stand in for T3, a host and the workers.

use axum::{
    Json, Router,
    extract::{State, ws::Message, ws::WebSocketUpgrade},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use prism_worker::direct::{
    CONFIG_SETTING, DeviceSession, KIND_CLIENT, KIND_MCP, device_config, session_key,
};
use rocky_prism::{PrismClient, T3ClientSessionRow};
use rocky_prism_ffi::{ApiRequest, Replica, open_replica};
use serde_json::{Value, json};
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicBool, Ordering},
};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const DEVICE: &str = "david-pixel";
const TOKEN: &str = "device-token";

fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .expect("clock")
        .as_secs() as i64
}

async fn serve(app: Router) -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind");
    let addr = listener.local_addr().expect("addr");
    tokio::spawn(async move {
        let _ = axum::serve(listener, app).await;
    });
    format!("http://{addr}")
}

/// T3 on david-server: MCP launches and stops, and one pending approval
/// on its client API.
#[derive(Clone, Default)]
struct FakeT3 {
    launches: Arc<Mutex<Vec<Value>>>,
    interrupts: Arc<Mutex<Vec<Value>>>,
    decisions: Arc<Mutex<Vec<String>>>,
    answered: Arc<AtomicBool>,
}

fn authed(h: &HeaderMap) -> bool {
    h.get("authorization").and_then(|v| v.to_str().ok()) == Some(&format!("Bearer {TOKEN}"))
}

async fn mcp(State(t3): State<FakeT3>, h: HeaderMap, Json(req): Json<Value>) -> Response {
    if !authed(&h) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    match req["method"].as_str().unwrap_or("") {
        "initialize" => {
            return (
                [("Mcp-Session-Id", "s1")],
                Json(json!({"jsonrpc": "2.0", "id": 1, "result": {}})),
            )
                .into_response();
        }
        "notifications/initialized" => return StatusCode::ACCEPTED.into_response(),
        _ => {}
    }
    let args = req["params"]["arguments"].clone();
    let result = match req["params"]["name"].as_str().unwrap_or("") {
        "orchestrator_capabilities" => {
            json!({"providers": [], "placement": {"profiles": [{"id": "default", "label": "Default"}]}})
        }
        "t3_project_list" => json!({"projects": [{
            "id": "project-platform", "workspaceRoot": "/srv/selfhosted-platform",
            "repositoryIdentity": {"locator": {"source": "git-remote", "remoteName": "origin"}}
        }]}),
        "t3_environment_links" => json!({"links": []}),
        "t3_thread_launch" => {
            let mut launches = t3.launches.lock().expect("launches");
            launches.push(args);
            let thread = format!("thread-{}", launches.len());
            json!({"threadId": thread, "link": format!("t3-thread://v2/env/{thread}")})
        }
        "t3_thread_interrupt" => {
            t3.interrupts.lock().expect("interrupts").push(args);
            json!({"interrupted": true})
        }
        other => json!({"error": other}),
    };
    Json(json!({"jsonrpc": "2.0", "id": 1, "result": {"structuredContent": result}}))
        .into_response()
}

fn projection(t3: &FakeT3) -> String {
    let status = if t3.answered.load(Ordering::SeqCst) {
        "resolved"
    } else {
        "pending"
    };
    json!({"projection": {
        "runtimeRequests": [{"id": "request:1", "kind": "command", "status": status}],
        "turnItems": [{"type": "approval_request", "requestId": "request:1", "prompt": "printf hello",
            "options": [{"decision": "accept", "label": "Allow once"}, {"decision": "decline", "label": "Deny"}]}],
    }})
    .to_string()
}

impl FakeT3 {
    fn router(&self) -> Router {
        Router::new()
            .route("/mcp", post(mcp))
            .route(
                "/api/orchestration/shell",
                get(|h: HeaderMap| async move {
                    if !authed(&h) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    Json(json!({"threads": [{"id": "thread:1", "title": "Test",
                        "pendingRuntimeRequest": {"id": "request:1"}}]}))
                    .into_response()
                }),
            )
            .route(
                "/api/orchestration/threads/{id}",
                get(|State(t3): State<FakeT3>, h: HeaderMap| async move {
                    if !authed(&h) {
                        return StatusCode::UNAUTHORIZED.into_response();
                    }
                    projection(&t3).into_response()
                }),
            )
            .route(
                "/ws",
                get(
                    |State(t3): State<FakeT3>, h: HeaderMap, ws: WebSocketUpgrade| async move {
                        if !authed(&h) {
                            return StatusCode::UNAUTHORIZED.into_response();
                        }
                        ws.on_upgrade(move |mut socket| async move {
                            if let Some(Ok(Message::Text(raw))) = socket.recv().await {
                                let v: Value = serde_json::from_str(&raw).expect("frame");
                                let d = v["payload"]["decision"].as_str().unwrap_or("");
                                t3.decisions.lock().expect("decisions").push(d.into());
                                t3.answered.store(true, Ordering::SeqCst);
                                let _ = socket
                                    .send(Message::Text(
                                        r#"{"_tag":"Exit","requestId":"1","exit":{"_tag":"Success","value":{"sequence":1}}}"#.into(),
                                    ))
                                    .await;
                            }
                        })
                    },
                ),
            )
            .with_state(self.clone())
    }
}

/// The workers' health endpoint, up or down.
async fn workers(up: Arc<AtomicBool>) -> String {
    serve(Router::new().route(
        "/v1/health",
        get(move || {
            let up = up.load(Ordering::SeqCst);
            async move {
                if up {
                    (StatusCode::OK, Json(json!({"ok": true})))
                } else {
                    (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"ok": false})))
                }
            }
        }),
    ))
    .await
}

/// A URL nothing listens on.
async fn nobody() -> String {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind");
    let addr = listener.local_addr().expect("addr");
    drop(listener);
    format!("http://{addr}")
}

struct Phone {
    replica: Arc<Replica>,
    t3: FakeT3,
    dir: tempfile::TempDir,
}

/// The phone's replica as the workers left it: alert #1 open, an approval
/// pending on david-server, the published config and, with `sessions`, the
/// phone's own sessions with david-server's T3.
async fn phone(sessions: bool) -> Phone {
    phone_with_host(sessions, None).await
}

/// [`phone`], with `david-server` registered as a `prism host` that
/// answers its probes at `health`.
async fn phone_with_host(sessions: bool, health: Option<String>) -> Phone {
    let t3 = FakeT3::default();
    let origin = serve(t3.router()).await;
    let dir = tempfile::tempdir().expect("tempdir");
    let path = dir.path().display().to_string();
    let worker = PrismClient::open_or_create(path.clone(), None)
        .await
        .expect("open");
    let at = now();
    let body = json!({"status": "firing", "alerts": [{
        "labels": {"alertname": "NodeNotReady", "severity": "critical"},
        "annotations": {"summary": "NodeNotReady fired"},
        "startsAt": "2026-11-21T10:00:00Z",
    }]});
    worker
        .record_alert_webhook(body.to_string().as_bytes(), at)
        .await
        .expect("webhook");
    worker.assign_alert_numbers(at).await.expect("numbers");
    let cfg = prism_worker::config::Config::parse(
        &json!({
            "cluster_machine": "david-server",
            "machines": {"david-server": {"t3_url": "http://10.250.0.1:3773", "t3_token": "T3_ACCESS_TOKEN"}},
            "t3_workspace": "/srv/selfhosted-platform",
            "devices": {DEVICE: {"key": ""}},
        })
        .to_string(),
    )
    .expect("config");
    worker
        .set_setting(CONFIG_SETTING, &device_config(&cfg), at)
        .await
        .expect("config");
    // The workers' approval scan, with their own client session.
    worker
        .upsert_t3_client_session(&T3ClientSessionRow {
            machine: "david-server".into(),
            origin: origin.clone(),
            token: TOKEN.into(),
            environment_id: "env".into(),
            expires_at: at + 3600,
        })
        .await
        .expect("worker session");
    let pusher =
        prism_worker::push::Pusher::new("http://127.0.0.1:9", "t", Arc::new(|_: &str| None));
    prism_worker::approvals::scan_approvals(&worker, &pusher, at)
        .await
        .expect("scan");
    // The workers' session expires, so only the phone's own can answer.
    worker
        .upsert_t3_client_session(&T3ClientSessionRow {
            machine: "david-server".into(),
            origin: origin.clone(),
            token: "expired".into(),
            environment_id: "env".into(),
            expires_at: at - 1,
        })
        .await
        .expect("expire");
    if sessions {
        for kind in [KIND_CLIENT, KIND_MCP] {
            let s = DeviceSession {
                origin: origin.clone(),
                token: TOKEN.into(),
                environment_id: "env".into(),
                expires_at: at + 3600,
            };
            worker
                .set_setting(
                    &session_key(DEVICE, "david-server", kind),
                    &serde_json::to_string(&s).expect("json"),
                    at,
                )
                .await
                .expect("session");
        }
    }
    if let Some(health) = health {
        let entry = rocky_prism::HostEntry {
            machine: "david-server".into(),
            contact: "rocky://peer/test".into(),
            health,
            runs_requests: true,
            registered_at: at,
            ..rocky_prism::HostEntry::default()
        };
        worker
            .set_setting(
                &format!("{}david-server", rocky_prism::HOST_SETTING_PREFIX),
                &serde_json::to_string(&entry).expect("json"),
                at,
            )
            .await
            .expect("host");
        // An agent's question on david-server's T3.
        worker
            .upsert_open_question(&rocky_prism::QuestionRow {
                question_id: "q1".into(),
                thread_id: "thread-q".into(),
                host: "david-server".into(),
                client: "david-server".into(),
                title: "Which disk?".into(),
                payload:
                    json!({"questions": [{"id": "disk", "header": "Disk", "question": "Which disk?",
                    "options": [{"label": "sda"}, {"label": "sdb"}]}]})
                    .to_string(),
                state: "open".into(),
                created_at: at,
                updated_at: at,
                ..rocky_prism::QuestionRow::default()
            })
            .await
            .expect("question");
    }
    worker.close().await.expect("close");
    let replica = open_replica(path, false).await.expect("replica");
    Phone { replica, t3, dir }
}

/// A `prism host`'s `/health` for `machine`, saying it scans and runs
/// everything (P10 step 6).
async fn host_health(machine: &'static str) -> String {
    let url = serve(Router::new().route(
        "/health",
        get(move || async move {
            Json(json!({"machine": machine, "scans": ["t3", "approvals"],
                "runs": ["fixes", "questions", "approvals"]}))
        }),
    ))
    .await;
    format!("{url}/health")
}

impl Phone {
    async fn call(
        &self,
        prism_url: &str,
        method: &str,
        path: &str,
        body: Value,
        wait: u32,
    ) -> (i32, Value) {
        let r = self
            .replica
            .call(ApiRequest {
                method: method.into(),
                path: path.into(),
                body: Some(body.to_string()),
                device: DEVICE.into(),
                cluster_machine: String::new(),
                wait_seconds: wait,
                prism_url: prism_url.into(),
            })
            .await;
        (r.status, serde_json::from_str(&r.body).expect("JSON"))
    }
}

/// Round 3, decision A: the phone never runs a request itself. With the
/// workers unreachable and no `prism host` for the machine, a fix, a new
/// agent, a stop, a question answer and an approval answer are each
/// written unclaimed for the leader and answered `202` at once; nothing
/// reaches T3 from the phone, sessions or not.
#[tokio::test(flavor = "multi_thread")]
async fn without_the_workers_the_phone_never_launches_and_leaves_it_to_the_leader() {
    let phone = phone(true).await;
    let down = nobody().await;
    let started = Instant::now();
    let (status, body) = phone
        .call(
            &down,
            "POST",
            "/v1/alerts/1/fix",
            json!({"requestId": "fix-1"}),
            20,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    assert_eq!(body["pending"], true);
    assert!(
        body["detail"]
            .as_str()
            .unwrap_or("")
            .contains("unreachable"),
        "{body}"
    );
    let (status, body) = phone
        .call(
            &down,
            "POST",
            "/v1/agents",
            json!({"task": "do", "request": "clean up", "requestId": "do-1"}),
            20,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    let (_, list) = phone.call("", "GET", "/v1/approvals", json!({}), 0).await;
    let mut view = list["approvals"][0].clone();
    let id = view["id"].as_str().expect("approval").to_string();
    view["decision"] = "decline".into();
    let message = data_encoding_base64(&serde_json::to_vec(&view).expect("json"));
    let (status, body) = phone
        .call(
            &down,
            "POST",
            &format!("/v1/approvals/{}/answer", encode(&id)),
            json!({"message": message}),
            20,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    assert!(
        started.elapsed() < Duration::from_secs(10),
        "no wait for the unreachable workers"
    );
    assert!(phone.t3.launches.lock().expect("launches").is_empty());
    assert!(phone.t3.decisions.lock().expect("decisions").is_empty());
    assert!(phone.t3.interrupts.lock().expect("interrupts").is_empty());

    phone.replica.shutdown().await.expect("shutdown");
    let client = PrismClient::open_or_create(phone.dir.path().display().to_string(), None)
        .await
        .expect("open");
    let fix = client
        .alert_action("fix-1")
        .await
        .expect("read")
        .expect("fix");
    assert_eq!(fix.claimed_by, None);
    let agent = client
        .request_outcome(rocky_prism::RequestTable::AgentRequests, "do-1")
        .await
        .expect("read")
        .expect("agent");
    assert_eq!(agent.claimed_by, None);
    assert!(
        client
            .claimable_approval_answers(i64::MAX)
            .await
            .expect("answers")
            .iter()
            .all(|a| a.claimed_by.is_none())
    );
    client.close().await.expect("close");
}

/// Reachable but slow workers: the phone only waits for them, whatever the
/// request, and runs nothing itself.
#[tokio::test(flavor = "multi_thread")]
async fn slow_workers_are_waited_for_and_never_replaced_by_the_phone() {
    let phone = phone(true).await;
    let up = Arc::new(AtomicBool::new(true));
    let workers = workers(Arc::clone(&up)).await;
    let (status, body) = phone
        .call(
            &workers,
            "POST",
            "/v1/alerts/1/fix",
            json!({"requestId": "fix-2"}),
            1,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    assert_eq!(body["pending"], true);
    let (_, list) = phone.call("", "GET", "/v1/approvals", json!({}), 0).await;
    let mut view = list["approvals"][0].clone();
    let id = view["id"].as_str().expect("approval").to_string();
    view["decision"] = "decline".into();
    let message = data_encoding_base64(&serde_json::to_vec(&view).expect("json"));
    let (status, body) = phone
        .call(
            &workers,
            "POST",
            &format!("/v1/approvals/{}/answer", encode(&id)),
            json!({"message": message}),
            2,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    assert!(phone.t3.launches.lock().expect("launches").is_empty());
    assert!(phone.t3.decisions.lock().expect("decisions").is_empty());
}

/// Re-review 4 (and nit 8): with the cluster down and nothing probed yet (a
/// cold cache, a fresh phone for each case), the phone probes the host a
/// fix, a question answer or an approval answer goes to before it writes
/// it, so each is written pre-claimed for that live host, which reads only
/// its own claims.
#[tokio::test(flavor = "multi_thread")]
async fn with_the_cluster_down_a_cold_phone_hands_fixes_and_answers_to_the_live_host() {
    let down = nobody().await;
    for case in ["fix", "question", "approval"] {
        let phone = phone_with_host(false, Some(host_health("david-server").await)).await;
        let (status, body) = match case {
            "fix" => {
                phone
                    .call(
                        &down,
                        "POST",
                        "/v1/alerts/1/fix",
                        json!({"requestId": "fix-cold"}),
                        0,
                    )
                    .await
            }
            "question" => {
                phone
                    .call(
                        &down,
                        "POST",
                        "/v1/questions/q1/answer",
                        json!({"answers": {"Disk": "sda"}, "requestId": "answer-cold"}),
                        0,
                    )
                    .await
            }
            _ => {
                let (_, list) = phone.call("", "GET", "/v1/approvals", json!({}), 0).await;
                let mut view = list["approvals"][0].clone();
                let id = view["id"].as_str().expect("approval").to_string();
                view["decision"] = "decline".into();
                let message = data_encoding_base64(&serde_json::to_vec(&view).expect("json"));
                phone
                    .call(
                        &down,
                        "POST",
                        &format!("/v1/approvals/{}/answer", encode(&id)),
                        json!({"message": message}),
                        0,
                    )
                    .await
            }
        };
        assert_eq!(status, 202, "{case}: {body}");
        assert!(phone.t3.launches.lock().expect("launches").is_empty());
        phone.replica.shutdown().await.expect("shutdown");
        let client = PrismClient::open_or_create(phone.dir.path().display().to_string(), None)
            .await
            .expect("open");
        let table = match case {
            "fix" => rocky_prism::RequestTable::AlertActions,
            "question" => rocky_prism::RequestTable::QuestionAnswers,
            _ => rocky_prism::RequestTable::ApprovalAnswers,
        };
        let held = client
            .held_requests(table, "host:david-server")
            .await
            .expect("held");
        assert_eq!(held.len(), 1, "{case}");
        client.close().await.expect("close");
    }
}

/// A server that takes connections and never answers.
async fn silent() -> String {
    serve(Router::new().fallback(|| std::future::pending::<StatusCode>())).await
}

/// The alert's own host doesn't answer (a closed laptop) and neither do the
/// workers: the fix goes to another live host, waiting out neither the dead
/// host's probe (two seconds) nor the workers' health check (five).
#[tokio::test(flavor = "multi_thread")]
async fn a_fix_waits_for_no_dead_host_when_another_can_take_it() {
    let phone = phone_with_host(false, Some(format!("{}/health", silent().await))).await;
    let asleep = Arc::new(AtomicBool::new(false));
    let tp = Arc::clone(&asleep);
    let health = serve(Router::new().route(
        "/health",
        get(move || async move {
            if tp.load(Ordering::SeqCst) {
                std::future::pending::<()>().await;
            }
            Json(json!({"machine": "david-tp", "scans": ["t3"],
                "runs": ["fixes", "fixes-anywhere"]}))
        }),
    ))
    .await;
    let health = format!("{health}/health");
    let workers = silent().await;
    phone.replica.shutdown().await.expect("shutdown");
    let path = phone.dir.path().display().to_string();
    let worker = PrismClient::open_or_create(path.clone(), None)
        .await
        .expect("open");
    let entry = rocky_prism::HostEntry {
        machine: "david-tp".into(),
        contact: "rocky://peer/test".into(),
        health,
        runs_requests: true,
        ..rocky_prism::HostEntry::default()
    };
    worker
        .set_setting(
            &format!("{}david-tp", rocky_prism::HOST_SETTING_PREFIX),
            &serde_json::to_string(&entry).expect("json"),
            now(),
        )
        .await
        .expect("host");
    for machine in ["david-server", "david-tp"] {
        worker
            .replace_machine_projects(
                machine,
                &[rocky_prism::ProjectRow {
                    project_id: format!("host:{machine}/p1"),
                    name: "selfhosted-platform".into(),
                    icon_json: String::new(),
                    machines_json: "[]".into(),
                    repository: false,
                    updated_at: now(),
                }],
            )
            .await
            .expect("project");
    }
    worker.close().await.expect("close");
    let phone = Phone {
        replica: open_replica(path, false).await.expect("replica"),
        ..phone
    };
    let started = Instant::now();
    let (status, body) = phone
        .call(
            &workers,
            "POST",
            "/v1/alerts/1/fix",
            json!({"requestId": "fix-any"}),
            0,
        )
        .await;
    let took = started.elapsed();
    assert_eq!(status, 202, "{body}");
    assert!(took < Duration::from_millis(1500), "took {took:?}");
    // It falls asleep: the next fix goes by its answer now, not the last.
    asleep.store(true, Ordering::SeqCst);
    let (status, body) = phone
        .call(
            &nobody().await,
            "POST",
            "/v1/alerts/1/fix",
            json!({"requestId": "fix-asleep"}),
            0,
        )
        .await;
    assert_eq!(status, 202, "{body}");
    phone.replica.shutdown().await.expect("shutdown");
    let client = PrismClient::open_or_create(phone.dir.path().display().to_string(), None)
        .await
        .expect("open");
    let fix = client.alert_action("fix-any").await.expect("read");
    assert_eq!(
        fix.expect("fix").claimed_by.as_deref(),
        Some("host:david-tp")
    );
    let fix = client.alert_action("fix-asleep").await.expect("read");
    assert_eq!(fix.expect("fix").claimed_by, None);
    client.close().await.expect("close");
}

fn encode(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

fn data_encoding_base64(data: &[u8]) -> String {
    const A: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::new();
    for chunk in data.chunks(3) {
        let n = chunk.iter().fold(0u32, |n, b| (n << 8) | u32::from(*b)) << (8 * (3 - chunk.len()));
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(A[((n >> (18 - 6 * i)) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}
