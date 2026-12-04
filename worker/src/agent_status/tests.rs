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

async fn app() -> (Router, Arc<PrismClient>, tempfile::TempDir) {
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
    let mut state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()));
    state.cfg = Arc::new(cfg);
    state.now_fn = Arc::new(|| NOW);
    (crate::http::router(state), client, dir)
}

async fn call(
    app: &Router,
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
    let res = app.clone().oneshot(req.body(body).unwrap()).await.unwrap();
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
async fn a_thread_publishes_replaces_and_clears_its_status() {
    let (app, client, _dir) = app().await;
    agent_on(&client, "thread-1", "david-mm").await;
    let path = "/v1/threads/thread-1/status";
    let body = json!({"surface": status_surface()});

    let (s, _) = call(&app, "PUT", path, None, Some(body.clone())).await;
    assert_eq!(s, StatusCode::UNAUTHORIZED);
    let (s, _) = call(&app, "PUT", path, Some("some-server"), Some(body.clone())).await;
    assert_eq!(s, StatusCode::FORBIDDEN);
    // Another dev host can't write the status of a thread it doesn't run.
    let (s, b) = call(&app, "PUT", path, Some("david-server"), Some(body.clone())).await;
    assert_eq!(s, StatusCode::FORBIDDEN, "{b}");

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

    let (s, b) = call(&app, "PUT", path, Some("david-mm"), Some(body)).await;
    assert_eq!(s, StatusCode::OK, "{b}");
    assert_eq!(b["status"]["surface"]["catalogId"], PRISM_CATALOG_ID);
    let stored = client.get_agent_status("thread-1").await.unwrap().unwrap();
    assert_eq!(stored.machine, "david-mm");

    let replaced = json!({"surface": {"surfaceId": "status", "components": [
        {"id": "root", "component": "Text", "text": "Steered: now updating the docs"}
    ]}});
    let (s, _) = call(&app, "PUT", path, Some("david-mm"), Some(replaced)).await;
    assert_eq!(s, StatusCode::OK);
    let (s, b) = call(&app, "GET", path, Some("david-server"), None).await;
    assert_eq!(s, StatusCode::OK);
    assert_eq!(
        b["status"]["surface"]["components"][0]["text"],
        "Steered: now updating the docs"
    );

    // A thread Prism hasn't seen may publish too (a status before the first scan).
    let (s, _) = call(
        &app,
        "PUT",
        "/v1/threads/thread%3Anew/status",
        Some("david-server"),
        Some(json!({"surface": status_surface()})),
    )
    .await;
    assert_eq!(s, StatusCode::OK);
    assert!(
        client
            .get_agent_status("thread:new")
            .await
            .unwrap()
            .is_some()
    );

    let (s, _) = call(&app, "DELETE", path, Some("david-server"), None).await;
    assert_eq!(s, StatusCode::FORBIDDEN);
    let (s, _) = call(&app, "DELETE", path, Some("david-mm"), None).await;
    assert_eq!(s, StatusCode::NO_CONTENT);
    let (s, _) = call(&app, "GET", path, Some("david-mm"), None).await;
    assert_eq!(s, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn a_message_waits_for_the_owners_signed_approval() {
    let (app, client, _dir) = app().await;
    agent_on(&client, "thread-1", "david-mm").await;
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
    let (s, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "Papa", "text": "  "})),
    )
    .await;
    assert_eq!(s, StatusCode::BAD_REQUEST, "{b}");
    let (s, _) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "Papa", "text": "x", "network": "sms"})),
    )
    .await;
    assert_eq!(s, StatusCode::BAD_REQUEST);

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
    assert_eq!(message["state"], "awaiting_approval");
    assert_eq!(message["to"], "Papa");
    let id = message["id"].as_str().unwrap().to_owned();

    // A retry is the same message, with one approval.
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
    let open = client.list_open_approvals(None).await.unwrap();
    assert_eq!(open.len(), 1);
    let approval = &open[0];
    assert_eq!(approval.approval_id, format!("message:{id}"));
    // Not a T3 machine: T3's approval scans of david-mm leave it alone.
    assert_eq!(approval.machine, "sdk:david-mm");
    assert!(
        client
            .list_open_approvals(Some("david-mm"))
            .await
            .unwrap()
            .is_empty()
    );
    let view: ApprovalView = serde_json::from_str(&approval.payload).unwrap();
    assert_eq!(view.title, "Send a Matrix message to Papa");
    assert_eq!(view.thread.as_ref().unwrap().environment_id, "env-1");
    assert!(
        client
            .pending_pushes()
            .await
            .unwrap()
            .iter()
            .any(|n| n.key == format!("approval.pending:{}", approval.approval_id))
    );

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

    // The phone can't send it before the owner approves.
    assert!(
        client
            .deliverable_outbound_messages(NOW)
            .await
            .unwrap()
            .is_empty()
    );

    // The owner approves on the phone: the answer is signed with its key.
    let key = p256::ecdsa::SigningKey::random(&mut rand_core::OsRng);
    let (line, _) = app_signature(&key, APPROVAL_NAMESPACE, b"");
    let mut cfg = Config::default();
    cfg.devices.insert(
        "david-pixel".into(),
        crate::config::DeviceConfig { key: line },
    );
    let pusher = Pusher::new("", "", Arc::new(|_: &str| None));
    let signed = serde_json::to_vec(&view).unwrap();
    let answer = |message: &[u8], signature: String| rocky_prism::ApprovalAnswerRow {
        request_id: "a1".into(),
        approval_id: approval.approval_id.clone(),
        message: data_encoding::BASE64.encode(message),
        signature,
        requested_by: "david-pixel".into(),
        requested_at: NOW,
        claimed_by: None,
        claimed_at: None,
        done_at: None,
        error: String::new(),
    };
    // Unsigned, or with the message changed, it is refused.
    assert!(
        process_approval_answer(
            &client,
            &cfg,
            &pusher,
            &answer(&signed, String::new()),
            &[],
            NOW
        )
        .await
        .is_err()
    );
    let mut changed = view.clone();
    changed.details[1].value = "Send me money".into();
    let changed = serde_json::to_vec(&changed).unwrap();
    let (_, sig) = app_signature(&key, APPROVAL_NAMESPACE, &changed);
    assert!(
        process_approval_answer(&client, &cfg, &pusher, &answer(&changed, sig), &[], NOW)
            .await
            .is_err()
    );
    let (_, sig) = app_signature(&key, APPROVAL_NAMESPACE, &signed);
    process_approval_answer(&client, &cfg, &pusher, &answer(&signed, sig), &[], NOW)
        .await
        .expect("signed approval");
    assert!(client.list_open_approvals(None).await.unwrap().is_empty());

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
    let ready = client.deliverable_outbound_messages(NOW).await.unwrap();
    assert_eq!(ready.len(), 1);
}

#[tokio::test]
async fn a_declined_message_is_never_sent() {
    let (app, client, _dir) = app().await;
    let (_, b) = call(
        &app,
        "POST",
        "/v1/outbound-messages",
        Some("david-mm"),
        Some(json!({"to": "!room:example.org", "text": "hi", "requestId": "r2"})),
    )
    .await;
    let id = b["message"]["id"].as_str().unwrap().to_owned();
    let approval = client.list_open_approvals(None).await.unwrap().remove(0);
    let mut view: ApprovalView = serde_json::from_str(&approval.payload).unwrap();
    // Without a known thread, no T3 link.
    assert!(view.thread.is_none());
    view.decision = "decline".into();
    let row = rocky_prism::ApprovalAnswerRow {
        request_id: "a2".into(),
        approval_id: approval.approval_id.clone(),
        message: data_encoding::BASE64.encode(&serde_json::to_vec(&view).unwrap()),
        requested_by: "keyless".into(),
        requested_at: NOW,
        ..Default::default()
    };
    let pusher = Pusher::new("", "", Arc::new(|_: &str| None));
    process_approval_answer(&client, &Config::default(), &pusher, &row, &[], NOW)
        .await
        .expect("a decline needs no signature");
    let m = client.get_outbound_message(&id).await.unwrap().unwrap();
    assert_eq!(m.state, "declined");
    assert!(
        client
            .deliverable_outbound_messages(NOW)
            .await
            .unwrap()
            .is_empty()
    );
}

#[test]
fn every_thread_prism_starts_hears_of_the_sdk() {
    assert!(SDK_PROMPT_NOTE.contains("@prism/sdk"));
    assert!(SDK_PROMPT_NOTE.contains("prism.status.set"));
    assert!(SDK_PROMPT_NOTE.contains("prism.messages.send"));
    assert!(SDK_PROMPT_NOTE.contains("prism.docs.search"));
}
