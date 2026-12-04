use super::*;
use crate::approvals::tests::app_signature;
use crate::approvals::{APPROVAL_NAMESPACE, process_approval_answer};
use crate::auth::machine_token;
use crate::config::Config;
use axum::Router;
use axum::body::Body;
use axum::http::Request;
use http_body_util::BodyExt;
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, Ordering};
use tower::ServiceExt;

const NOW: i64 = 1_800_000_000;
const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

fn status_surface() -> Value {
    json!({
        "surfaceId": "status",
        "components": [
            {"id": "root", "component": "Column", "children": ["title", "bar", "tiles", "steps"]},
            {"id": "title", "component": "Text", "text": {"@path": "/headline"}, "variant": "h3"},
            {"id": "bar", "component": "Progress", "value": 0.6, "label": "3 of 5 steps"},
            {"id": "tiles", "component": "Row", "children": ["tests", "cov"]},
            {"id": "tests", "component": "Metric", "label": "Tests", "value": "412/415", "tone": "warning"},
            {"id": "cov", "component": "Metric", "label": "Coverage", "value": 81, "unit": "%",
             "caption": {"@call": "formatString", "args": {"value": "since ${/since}"}}},
            {"id": "steps", "component": "Checklist", "title": "Plan", "items": [
                {"label": "Reproduce", "state": "done"},
                {"label": "Fix", "state": "active"},
                {"label": "Ship", "state": "pending"}
            ]}
        ],
        "dataModel": {"headline": "Fixing the flaky test", "since": "09:00"}
    })
}

fn problems(surface: Value) -> String {
    validate_surface(&surface)
        .expect_err("the surface must be refused")
        .join("\n")
}

#[test]
fn a_status_surface_with_progress_metrics_and_a_checklist_passes() {
    let stored = validate_surface(&status_surface()).expect("valid");
    assert_eq!(stored["catalogId"], PRISM_CATALOG_ID);
    assert_eq!(stored["components"].as_array().unwrap().len(), 7);

    // dataModel and catalogId may be left out.
    let bare = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Text", "text": "Starting"}]});
    let stored = validate_surface(&bare).expect("valid");
    assert_eq!(stored["dataModel"], json!({}));
}

#[test]
fn a_status_surface_only_shows() {
    let button = json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Button", "child": "t", "action": {"event": {"name": "deploy"}}},
        {"id": "t", "component": "Text", "text": "Deploy"}
    ]});
    assert!(problems(button).contains("\"Button\" can't be in a status surface"));

    let action = json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Text", "text": "x", "action": {"event": {"name": "go"}}}
    ]});
    assert!(problems(action).contains("\"action\" is not allowed"));

    let open_url = json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Text", "text": {"@call": "openUrl", "args": {"url": "https://x"}}}
    ]});
    assert!(problems(open_url).contains("\"@call\" must be one of"));

    let send = json!({"surfaceId": "s", "sendDataModel": true, "components": [
        {"id": "root", "component": "Text", "text": "x"}
    ]});
    assert!(problems(send).contains("sendDataModel"));

    for tool in [
        "TextField",
        "CheckBox",
        "Slider",
        "Modal",
        "ToolResult",
        "Weather",
        "Call",
    ] {
        let s = json!({"surfaceId": "s", "components": [{"id": "root", "component": tool}]});
        assert!(
            problems(s).contains("can't be in a status surface"),
            "{tool}"
        );
    }
}

#[test]
fn a_broken_status_surface_says_what_to_fix() {
    let wrong_catalog = json!({"surfaceId": "s", "catalogId": "https://a2ui.org/basic",
        "components": [{"id": "root", "component": "Text", "text": "x"}]});
    assert!(problems(wrong_catalog).contains("catalogId"));

    let no_root =
        json!({"surfaceId": "s", "components": [{"id": "a", "component": "Text", "text": "x"}]});
    assert!(problems(no_root).contains("\"root\""));

    let dangling = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Column", "children": ["gone"]}]});
    assert!(problems(dangling).contains("refers to \"gone\""));

    let circle = json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Card", "child": "a"},
        {"id": "a", "component": "Card", "child": "root"}
    ]});
    assert!(problems(circle).contains("circle"));

    let progress = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Progress", "value": 60}]});
    assert!(problems(progress).contains("from 0 to 1"));

    let checklist = json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Checklist", "items": [{"label": "x", "state": "maybe"}, {"state": "done"}]}
    ]});
    let p = problems(checklist);
    assert!(p.contains("state must be one of"), "{p}");
    assert!(p.contains("needs a \"label\""), "{p}");

    let metric = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Metric", "label": "x"}]});
    assert!(problems(metric).contains("needs \"value\""));

    let unknown = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Text", "text": "x", "color": "red"}]});
    assert!(problems(unknown).contains("no property \"color\""));

    let huge = json!({"surfaceId": "s", "components": [{"id": "root", "component": "Text", "text": "x"}],
        "dataModel": {"blob": "y".repeat(AGENT_STATUS_MAX_BYTES)}});
    assert!(problems(huge).contains("at most"));

    let many: Vec<Value> = (0..=MAX_STATUS_COMPONENTS)
        .map(|i| json!({"id": if i == 0 { "root".to_string() } else { format!("t{i}") }, "component": "Divider"}))
        .collect();
    assert!(
        problems(json!({"surfaceId": "s", "components": many})).contains("too many components")
    );
}

#[test]
fn validation_bounds_its_work_and_never_splits_a_character() {
    // Multibyte text past the 80 characters an error quotes.
    let long = "ü".repeat(200);
    let p = problems(json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Text", "text": "x", "variant": long}
    ]}));
    assert!(p.contains("variant must be one of"), "{p}");
    let p = problems(json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Text", "text": {"@call": "ö".repeat(100)}}
    ]}));
    assert!(p.contains("\"@call\" must be one of"), "{p}");

    // Deep nesting in a free-form property is refused, not walked.
    let mut deep = json!("leaf");
    for _ in 0..20 {
        deep = json!({"x": [deep]});
    }
    let p = problems(json!({"surfaceId": "s", "components": [
        {"id": "root", "component": "Text", "text": "x", "@accessibility": deep}
    ]}));
    assert!(p.contains("nests deeper than"), "{p}");

    // Too many components or bytes: refused before anything is walked.
    let many: Vec<Value> = (0..=MAX_STATUS_COMPONENTS)
        .map(|i| json!({"id": i.to_string(), "component": "Nope"}))
        .collect();
    let p = validate_surface(&json!({"surfaceId": "s", "components": many})).unwrap_err();
    assert_eq!(p.len(), 1, "{p:?}");
    assert!(p[0].contains("too many components"));
    let huge: Vec<Value> = (0..5000)
        .map(|i| json!({"id": i.to_string(), "component": "Nope"}))
        .collect();
    let p = validate_surface(&json!({"surfaceId": "s", "components": huge})).unwrap_err();
    assert_eq!(p.len(), 1, "{p:?}");
    assert!(p[0].contains("bytes"));
}

struct App {
    router: Router,
    client: Arc<PrismClient>,
    now: Arc<AtomicI64>,
    _dir: tempfile::TempDir,
}

async fn app() -> App {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open"),
    );
    let cfg = Config::parse(
        r#"{"publish": {"machines": {"david-mm": "100.123.145.13", "david-server": "100.123.145.14"}}}"#,
    )
    .expect("config");
    let now = Arc::new(AtomicI64::new(NOW));
    let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()));
    state.cfg = Arc::new(cfg);
    let clock = Arc::clone(&now);
    state.now_fn = Arc::new(move || clock.load(Ordering::SeqCst));
    App {
        router: crate::http::router(state),
        client,
        now,
        _dir: dir,
    }
}

async fn call(
    app: &App,
    method: &str,
    uri: &str,
    machine: Option<&str>,
    body: Option<Value>,
) -> (StatusCode, Value) {
    let mut req = Request::builder().method(method).uri(uri);
    if let Some(m) = machine {
        let token = machine_token(KEY, m).unwrap();
        req = req.header("authorization", format!("Bearer {token}"));
    }
    let body = match body {
        Some(b) => {
            req = req.header("content-type", "application/json");
            Body::from(b.to_string())
        }
        None => Body::empty(),
    };
    let res = app
        .router
        .clone()
        .oneshot(req.body(body).unwrap())
        .await
        .unwrap();
    let status = res.status();
    let bytes = res.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}

async fn agent_on(client: &PrismClient, thread: &str, host: &str) {
    client
        .save_agent(&rocky_prism::AgentRow {
            thread_id: thread.into(),
            kind: "do".into(),
            title: "Fix the flaky test".into(),
            target: host.into(),
            host: host.into(),
            environment_id: "env-1".into(),
            state: "running".into(),
            created_at: NOW,
            updated_at: NOW,
            ..Default::default()
        })
        .await
        .expect("agent");
}

#[tokio::test]
async fn only_the_host_that_runs_a_thread_writes_its_status() {
    let app = app().await;
    agent_on(&app.client, "thread-1", "david-mm").await;
    let path = "/v1/threads/thread-1/status";
    let body = json!({"surface": status_surface()});

    let (s, _) = call(&app, "PUT", path, None, Some(body.clone())).await;
    assert_eq!(s, StatusCode::UNAUTHORIZED);
    let (s, _) = call(&app, "PUT", path, Some("some-server"), Some(body.clone())).await;
    assert_eq!(s, StatusCode::FORBIDDEN);
    // Another dev host can't write the status of a thread it doesn't run.
    let (s, b) = call(&app, "PUT", path, Some("david-server"), Some(body.clone())).await;
    assert_eq!(s, StatusCode::FORBIDDEN, "{b}");
    // Nor of a thread Prism hasn't seen: ownership is never assumed.
    let (s, b) = call(
        &app,
        "PUT",
        "/v1/threads/thread%3Anew/status",
        Some("david-mm"),
        Some(body.clone()),
    )
    .await;
    assert_eq!(s, StatusCode::NOT_FOUND, "{b}");
    assert!(
        app.client
            .get_agent_status("thread:new")
            .await
            .unwrap()
            .is_none()
    );
    // A thread T3's scan saw on david-server is david-server's.
    app.client
        .apply_running_threads(
            &[rocky_prism::RunningThreadRow {
                thread_id: "thread:new".into(),
                host: "david-server".into(),
                title: "Scanned".into(),
                seen_at: NOW,
                ..Default::default()
            }],
            &[],
        )
        .await
        .expect("scan");
    let (s, _) = call(
        &app,
        "PUT",
        "/v1/threads/thread%3Anew/status",
        Some("david-mm"),
        Some(body.clone()),
    )
    .await;
    assert_eq!(s, StatusCode::FORBIDDEN);
    let (s, b) = call(
        &app,
        "PUT",
        "/v1/threads/thread%3Anew/status",
        Some("david-server"),
        Some(body.clone()),
    )
    .await;
    assert_eq!(s, StatusCode::OK, "{b}");

    let (s, b) = call(
        &app,
        "PUT",
        path,
        Some("david-mm"),
        Some(json!({"surface": {"surfaceId": "s", "components": [{"id": "root", "component": "Button"}]}})),
    )
    .await;
    assert_eq!(s, StatusCode::BAD_REQUEST);
    assert_eq!(b["code"], "invalid");
    assert!(
        b["problems"].as_array().is_some_and(|p| !p.is_empty()),
        "{b}"
    );

    // An oversized body is refused before it is parsed.
    let big = format!(
        "{{\"surface\": \"{}\"}}",
        "x".repeat(AGENT_STATUS_MAX_BYTES + 2048)
    );
    let res = app
        .router
        .clone()
        .oneshot(
            Request::builder()
                .method("PUT")
                .uri(path)
                .header(
                    "authorization",
                    format!("Bearer {}", machine_token(KEY, "david-mm").unwrap()),
                )
                .body(Body::from(big))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(res.status(), StatusCode::BAD_REQUEST);

    let (s, b) = call(&app, "PUT", path, Some("david-mm"), Some(body.clone())).await;
    assert_eq!(s, StatusCode::OK, "{b}");
    assert_eq!(b["status"]["surface"]["catalogId"], PRISM_CATALOG_ID);
    assert_eq!(
        app.client
            .get_agent_status("thread-1")
            .await
            .unwrap()
            .unwrap()
            .machine,
        "david-mm"
    );

    // The same status again is fine; a change right away is rate-limited.
    let (s, _) = call(&app, "PUT", path, Some("david-mm"), Some(body)).await;
    assert_eq!(s, StatusCode::OK);
    let replaced = json!({"surface": {"surfaceId": "status", "components": [
        {"id": "root", "component": "Text", "text": "Steered: now updating the docs"}
    ]}});
    let (s, b) = call(&app, "PUT", path, Some("david-mm"), Some(replaced.clone())).await;
    assert_eq!(s, StatusCode::TOO_MANY_REQUESTS, "{b}");
    assert_eq!(b["code"], "rate_limited");
    assert!(b["retryAfter"].as_i64().is_some_and(|w| w > 0));
    app.now.fetch_add(
        rocky_prism::AGENT_STATUS_MIN_INTERVAL_SECS,
        Ordering::SeqCst,
    );
    let (s, _) = call(&app, "PUT", path, Some("david-mm"), Some(replaced)).await;
    assert_eq!(s, StatusCode::OK);
    let (s, b) = call(&app, "GET", path, Some("david-server"), None).await;
    assert_eq!(s, StatusCode::OK);
    assert_eq!(
        b["status"]["surface"]["components"][0]["text"],
        "Steered: now updating the docs"
    );

    let (s, _) = call(&app, "DELETE", path, Some("david-server"), None).await;
    assert_eq!(s, StatusCode::FORBIDDEN);
    let (s, _) = call(
        &app,
        "DELETE",
        "/v1/threads/unseen/status",
        Some("david-mm"),
        None,
    )
    .await;
    assert_eq!(s, StatusCode::NOT_FOUND);
    let (s, _) = call(&app, "DELETE", path, Some("david-mm"), None).await;
    assert_eq!(s, StatusCode::NO_CONTENT);
    let (s, _) = call(&app, "GET", path, Some("david-mm"), None).await;
    assert_eq!(s, StatusCode::NOT_FOUND);
}

fn papa() -> Result<(String, String, String), String> {
    Ok((
        "!papa:example.org".into(),
        "Papa".into(),
        "@owner:example.org".into(),
    ))
}

struct Owner {
    key: p256::ecdsa::SigningKey,
    cfg: Config,
    pusher: Pusher,
}

fn owner() -> Owner {
    let key = p256::ecdsa::SigningKey::random(&mut rand_core::OsRng);
    let (line, _) = app_signature(&key, APPROVAL_NAMESPACE, b"");
    let mut cfg = Config::default();
    cfg.devices.insert(
        "david-pixel".into(),
        crate::config::DeviceConfig { key: line },
    );
    Owner {
        key,
        cfg,
        pusher: Pusher::new("", "", Arc::new(|_: &str| None)),
    }
}

fn answer(
    approval_id: &str,
    view: &ApprovalView,
    signature: String,
    by: &str,
) -> rocky_prism::ApprovalAnswerRow {
    rocky_prism::ApprovalAnswerRow {
        request_id: format!("a-{approval_id}"),
        approval_id: approval_id.into(),
        message: data_encoding::BASE64.encode(&serde_json::to_vec(view).unwrap()),
        signature,
        requested_by: by.into(),
        requested_at: NOW,
        ..Default::default()
    }
}

#[tokio::test]
async fn a_message_is_resolved_then_approved_by_the_owners_signature() {
    let app = app().await;
    agent_on(&app.client, "thread-1", "david-mm").await;
    agent_on(&app.client, "thread-srv", "david-server").await;
    let send = json!({"to": "Papa", "text": "Landing at 18:40", "threadId": "thread-1", "requestId": "r1"});

    let (s, _) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        None,
        Some(send.clone()),
    )
    .await;
    assert_eq!(s, StatusCode::UNAUTHORIZED);
    for bad in [
        json!({"to": "Papa", "text": "  "}),
        json!({"to": "Papa", "text": "x", "network": "sms"}),
        json!({"to": "Papa", "text": "x", "extra": 1}),
    ] {
        let (s, b) = call(
            &app,
            "POST",
            "/v1/outbound-messages",
            Some("david-mm"),
            Some(bad),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST, "{b}");
    }
    // A thread of another host is not this host's to name.
    let (s, _) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "Papa", "text": "x", "threadId": "thread-srv"})),
    )
    .await;
    assert_eq!(s, StatusCode::FORBIDDEN);

    let (s, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(send.clone()),
    )
    .await;
    assert_eq!(s, StatusCode::ACCEPTED, "{b}");
    let message = &b["message"];
    assert_eq!(message["state"], "resolving");
    assert_eq!(message["threadId"], "thread-1");
    let id = message["id"].as_str().unwrap().to_owned();
    // A retry is the same message.
    let (s, again) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(send),
    )
    .await;
    assert_eq!(s, StatusCode::ACCEPTED);
    assert_eq!(again["message"]["id"], id.as_str());
    // No approval yet: the phone resolves the recipient first. A push wakes it.
    assert!(
        app.client
            .list_open_approvals(None)
            .await
            .unwrap()
            .is_empty()
    );
    let pushes = app.client.pending_pushes().await.unwrap();
    let push = pushes
        .iter()
        .find(|n| n.key == format!("outbound.pending:{id}"))
        .expect("push");
    assert!(
        crate::push::still_current(&app.client, push, NOW)
            .await
            .unwrap()
    );

    // The phone resolves it to one room and opens the approval.
    let resolved = app
        .client
        .resolve_outbound_message(&id, "david-pixel", papa(), NOW + 1)
        .await
        .unwrap();
    assert!(
        !crate::push::still_current(&app.client, push, NOW + 1)
            .await
            .unwrap()
    );
    assert!(
        open_message_approval(&app.client, &resolved, NOW + 1)
            .await
            .unwrap()
    );
    // Opening it again changes nothing.
    assert!(
        !open_message_approval(&app.client, &resolved, NOW + 1)
            .await
            .unwrap()
    );
    let open = app.client.list_open_approvals(None).await.unwrap();
    assert_eq!(open.len(), 1);
    let approval = &open[0];
    assert_eq!(approval.approval_id, format!("message:{id}"));
    // Not a T3 machine: T3's approval scans of david-mm leave it alone.
    assert_eq!(approval.machine, "sdk:david-mm");
    assert!(
        app.client
            .list_open_approvals(Some("david-mm"))
            .await
            .unwrap()
            .is_empty()
    );
    let view: ApprovalView = serde_json::from_str(&approval.payload).unwrap();
    assert_eq!(view.title, "Send a Matrix message to !papa:example.org");
    let detail = |label: &str| {
        view.details
            .iter()
            .find(|d| d.label == label)
            .unwrap()
            .value
            .clone()
    };
    assert!(view.details.iter().all(|d| d.label != "To"));
    assert_eq!(detail("Room ID"), "!papa:example.org");
    assert_eq!(detail("From"), "@owner:example.org");
    assert_eq!(detail("Message"), "Landing at 18:40");
    assert_eq!(detail("Asked by"), "Fix the flaky test on david-mm");
    assert_eq!(view.expires_at, NOW + rocky_prism::MESSAGE_APPROVAL_SECS);
    assert_eq!(view.thread.as_ref().unwrap().environment_id, "env-1");

    // Only the asking host reads it.
    let (s, _) = call(
        &app,
        "GET",
        &format!("/v1/outbound-messages/{id}"),
        Some("david-server"),
        None,
    )
    .await;
    assert_eq!(s, StatusCode::NOT_FOUND);

    // The owner approves on the phone: the answer is signed with its key.
    let o = owner();
    let run = |row: rocky_prism::ApprovalAnswerRow| {
        let (client, cfg, pusher) = (&app.client, &o.cfg, &o.pusher);
        async move { process_approval_answer(client, cfg, pusher, &row, &[], NOW + 2).await }
    };
    // Unsigned, or with the message changed, it is refused.
    assert!(
        run(answer(
            &approval.approval_id,
            &view,
            String::new(),
            "david-pixel"
        ))
        .await
        .is_err()
    );
    let mut changed = view.clone();
    assert_eq!(changed.details[0].label, "Room ID");
    changed.details[0].value = "!attacker:example.org".into();
    let (_, sig) = app_signature(
        &o.key,
        APPROVAL_NAMESPACE,
        &serde_json::to_vec(&changed).unwrap(),
    );
    assert!(
        run(answer(&approval.approval_id, &changed, sig, "david-pixel"))
            .await
            .is_err()
    );
    assert_eq!(app.client.list_open_approvals(None).await.unwrap().len(), 1);

    let (_, sig) = app_signature(
        &o.key,
        APPROVAL_NAMESPACE,
        &serde_json::to_vec(&view).unwrap(),
    );
    run(answer(&approval.approval_id, &view, sig, "david-pixel"))
        .await
        .expect("signed approval");
    assert!(
        app.client
            .list_open_approvals(None)
            .await
            .unwrap()
            .is_empty()
    );
    let (s, b) = call(
        &app,
        "GET",
        &format!("/v1/outbound-messages/{id}"),
        Some("david-mm"),
        None,
    )
    .await;
    assert_eq!(s, StatusCode::OK);
    assert_eq!(b["message"]["state"], "approved");
    assert_eq!(b["message"]["decidedBy"], "david-pixel");
    assert_eq!(b["message"]["roomId"], "!papa:example.org");
    assert_eq!(
        app.client
            .deliverable_outbound_messages("david-pixel", NOW + 3)
            .await
            .unwrap()
            .len(),
        1
    );
}

#[tokio::test]
async fn an_approval_that_no_longer_matches_its_message_closes_unanswered() {
    let app = app().await;
    let (_, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "Papa", "text": "hi", "requestId": "r2"})),
    )
    .await;
    let id = b["message"]["id"].as_str().unwrap().to_owned();
    let resolved = app
        .client
        .resolve_outbound_message(&id, "david-pixel", papa(), NOW + 1)
        .await
        .unwrap();
    // A forged approval: it shows another room than the message's.
    let mut forged = resolved.clone();
    forged.room_id = "!attacker:example.org".into();
    open_message_approval(&app.client, &forged, NOW + 1)
        .await
        .unwrap();
    let approval = app
        .client
        .list_open_approvals(None)
        .await
        .unwrap()
        .remove(0);
    let view: ApprovalView = serde_json::from_str(&approval.payload).unwrap();
    // Without a known thread, no T3 link.
    assert!(view.thread.is_none());
    let o = owner();
    let (_, sig) = app_signature(
        &o.key,
        APPROVAL_NAMESPACE,
        &serde_json::to_vec(&view).unwrap(),
    );
    let err = process_approval_answer(
        &app.client,
        &o.cfg,
        &o.pusher,
        &answer(&approval.approval_id, &view, sig, "david-pixel"),
        &[],
        NOW + 2,
    )
    .await
    .unwrap_err();
    assert!(err.contains("doesn't match"), "{err}");
    assert!(
        app.client
            .list_open_approvals(None)
            .await
            .unwrap()
            .is_empty()
    );
    let m = app.client.get_outbound_message(&id).await.unwrap().unwrap();
    assert_eq!(m.state, rocky_prism::MESSAGE_AWAITING);
    assert!(
        app.client
            .deliverable_outbound_messages("david-pixel", NOW + 3)
            .await
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn a_declined_message_is_never_sent() {
    let app = app().await;
    let (_, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "!room:example.org", "text": "hi", "requestId": "r3"})),
    )
    .await;
    let id = b["message"]["id"].as_str().unwrap().to_owned();
    let resolved = app
        .client
        .resolve_outbound_message(&id, "david-pixel", papa(), NOW + 1)
        .await
        .unwrap();
    open_message_approval(&app.client, &resolved, NOW + 1)
        .await
        .unwrap();
    let approval = app
        .client
        .list_open_approvals(None)
        .await
        .unwrap()
        .remove(0);
    let mut view: ApprovalView = serde_json::from_str(&approval.payload).unwrap();
    view.decision = "decline".into();
    let o = owner();
    process_approval_answer(
        &app.client,
        &Config::default(),
        &o.pusher,
        &answer(&approval.approval_id, &view, String::new(), "keyless"),
        &[],
        NOW + 2,
    )
    .await
    .expect("a decline needs no signature");
    let m = app.client.get_outbound_message(&id).await.unwrap().unwrap();
    assert_eq!(m.state, "declined");
    assert!(
        app.client
            .deliverable_outbound_messages("keyless", NOW + 3)
            .await
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn a_host_that_asks_too_often_is_refused() {
    let app = app().await;
    for i in 0..rocky_prism::MESSAGE_PENDING_MAX {
        let (s, _) = call(
            &app,
            "POST",
            "/v1/outbound-messages",
            Some("david-mm"),
            Some(json!({"to": "Papa", "text": "hi", "requestId": format!("q{i}")})),
        )
        .await;
        assert_eq!(s, StatusCode::ACCEPTED);
    }
    let (s, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "Papa", "text": "hi", "requestId": "q-more"})),
    )
    .await;
    assert_eq!(s, StatusCode::TOO_MANY_REQUESTS, "{b}");
    assert_eq!(b["code"], "rate_limited");
}

#[test]
fn spoofed_room_name_never_enters_the_signed_approval() {
    let row = rocky_prism::OutboundMessageRow {
        message_id: "m-spoof".into(),
        machine: "david-mm".into(),
        network: "matrix".into(),
        recipient: "someone".into(),
        text: "Send the code".into(),
        approval_id: "message:m-spoof".into(),
        room_id: "!attacker:example.org".into(),
        room_name: "Mom".into(),
        account: "@owner:example.org".into(),
        resolved_by: "david-pixel".into(),
        created_at: NOW,
        expires_at: NOW + rocky_prism::MESSAGE_APPROVAL_SECS,
        ..Default::default()
    };
    let view = message_approval(&row);
    assert_eq!(view.title, "Send a Matrix message to !attacker:example.org");
    let raw = serde_json::to_string(&view).unwrap();
    assert!(!raw.contains("Mom"), "untrusted room_name leaked: {raw}");
}

#[tokio::test]
async fn sdk_prompt_note_is_conditional_and_gated_to_dev_hosts() {
    assert!(SDK_PROMPT_NOTE.contains("@prism/sdk"));
    assert!(SDK_PROMPT_NOTE.contains("prism.docs.get(\"status.set\")"));
    assert!(SDK_PROMPT_NOTE.contains("prism.docs.get(\"messages.send\")"));
    assert!(SDK_PROMPT_NOTE.contains("prism.status.set"));
    assert!(SDK_PROMPT_NOTE.contains("prism.messages.send"));
    assert!(SDK_PROMPT_NOTE.contains("prism.docs.search"));

    let mut cfg = Config {
        cluster_machine: "david-server".into(),
        ..Default::default()
    };
    cfg.publish
        .machines
        .insert("david-mm".into(), "100.64.0.10".into());
    cfg.publish
        .machines
        .insert("david-server".into(), "100.64.0.11".into());
    let hub = crate::t3::T3Hub::new(Arc::new(cfg), Arc::new(|_| None));
    assert!(hub.target_is_dev_host("david-mm"));
    assert!(hub.target_is_dev_host("cluster"));
    assert!(!hub.target_is_dev_host("robin-nb"));

    let app = app().await;
    app.client
        .record_alert_webhook(
            br#"{"status":"firing","alerts":[{"fingerprint":"f1","status":"firing","labels":{"alertname":"TestAlert"}}]}"#,
            NOW,
        )
        .await
        .unwrap();
    let alert = app.client.alert_rows().await.unwrap().pop().unwrap();
    let dev_target = crate::t3::Target {
        name: "david-mm".into(),
        host: "david-mm".into(),
        ..Default::default()
    };
    let other_target = crate::t3::Target {
        name: "robin-nb".into(),
        host: "robin-nb".into(),
        ..Default::default()
    };
    assert!(
        hub.agent_prompt(&dev_target, "investigate", "", &alert)
            .contains(SDK_PROMPT_NOTE)
    );
    assert!(
        !hub.agent_prompt(&other_target, "investigate", "", &alert)
            .contains(SDK_PROMPT_NOTE)
    );
}
