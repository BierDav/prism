//! Every chat here is made up.

use super::*;
use crate::auth::{device_upload_token, machine_token};
use crate::config::Config;
use crate::{http::router, testutil::serve};
use axum::{
    Router,
    body::Body,
    http::{Method, Request, header},
    routing::post,
};
use http_body_util::BodyExt;
use prism_state::PrismClient;
use std::sync::Arc;
use tower::ServiceExt;

const KEY: &[u8] = b"prism-test-event-key-0123456789abcdef";

struct App {
    router: Router,
    _dir: tempfile::TempDir,
}

async fn app(url: &str, password: &str) -> App {
    let dir = tempfile::tempdir().unwrap();
    let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
        .await
        .unwrap();
    let cfg = json!({
        "devices": {"test-phone": {"key": "k"}, "test-tablet": {"key": "k"}},
        "dev_hosts": {"test-host": "100.64.0.10"},
        "chats": {"clickhouse_url": url, "devices": ["test-phone"]},
    });
    let password = password.to_string();
    let state = AppState::new(Arc::new(client), Some(KEY.to_vec()))
        .with_secrets(Arc::new(move |name| {
            (name == PASSWORD_SECRET).then(|| password.clone())
        }))
        .with_config(Arc::new(Config::parse(&cfg.to_string()).unwrap()));
    App {
        router: router(state),
        _dir: dir,
    }
}

async fn call_as(
    app: &App,
    token: Option<&str>,
    method: Method,
    path: &str,
    body: String,
) -> (StatusCode, Value) {
    let mut req = Request::builder().method(method).uri(path);
    if let Some(token) = token {
        req = req.header(header::AUTHORIZATION, format!("Bearer {token}"));
    }
    let res = app
        .router
        .clone()
        .oneshot(req.body(Body::from(body)).unwrap())
        .await
        .unwrap();
    let status = res.status();
    let bytes = res.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}

async fn call(app: &App, method: Method, path: &str, body: String) -> (StatusCode, Value) {
    let phone = device_upload_token(KEY, "test-phone").unwrap();
    call_as(app, Some(&phone), method, path, body).await
}

fn chat(id: &str, version: u64, said: &str) -> Value {
    json!({
        "id": id, "version": version, "title": said, "createdAt": 1_798_700_000, "updatedAt": 1_798_700_060,
        "entries": [{"id": "e-1", "body": format!("{{\"text\":\"{said}\"}}")}, {"id": "e-2", "body": "{}"}],
        "history": ["{\"role\":\"user\"}", "{\"role\":\"assistant\"}"],
    })
}

#[tokio::test]
async fn only_a_named_device_gets_to_the_chats() {
    let app = app("http://127.0.0.1:1/", "p").await;
    let tablet = device_upload_token(KEY, "test-tablet").unwrap();
    let host = machine_token(KEY, "test-host").unwrap();
    let body = chat("c-1", 1, "Hello").to_string();
    for (method, path) in [
        (Method::GET, "/v1/chats"),
        (Method::GET, "/v1/chats/c-1"),
        (Method::PUT, "/v1/chats/c-1"),
        (Method::DELETE, "/v1/chats/c-1?version=2"),
    ] {
        for (token, status) in [
            (None, StatusCode::UNAUTHORIZED),
            (Some(host.as_str()), StatusCode::UNAUTHORIZED),
            (Some(tablet.as_str()), StatusCode::FORBIDDEN),
        ] {
            let answer = call_as(&app, token, method.clone(), path, body.clone()).await;
            assert_eq!(answer.0, status, "{method} {path}");
        }
        // The named phone gets through, to a ClickHouse that isn't there.
        assert_eq!(
            call(&app, method, path, body.clone()).await.0,
            StatusCode::BAD_GATEWAY
        );
    }
}

#[test]
fn the_devices_are_not_told_where_chats_are_stored() {
    let cfg =
        json!({"chats": {"clickhouse_url": "https://clickhouse.test/", "devices": ["test-phone"]}});
    let published = crate::direct::device_config(&Config::parse(&cfg.to_string()).unwrap());
    assert!(!published.contains("clickhouse.test"), "{published}");
}

#[tokio::test]
async fn a_chat_that_is_not_stored_is_never_quoted() {
    let off = app("", "p").await;
    let body = chat("c-1", 1, "Secret words").to_string();
    let (status, _) = call(&off, Method::PUT, "/v1/chats/c-1", body.clone()).await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);

    let refuses = post(|| async {
        (
            StatusCode::INTERNAL_SERVER_ERROR,
            "Cannot parse Secret words",
        )
    });
    let broken = app(&serve(Router::new().route("/", refuses)).await, "p").await;
    let (status, answer) = call(&broken, Method::PUT, "/v1/chats/c-1", body).await;
    assert_eq!(status, StatusCode::BAD_GATEWAY);
    assert!(!answer.to_string().contains("Secret"), "{answer}");

    let mut no_history = chat("c-1", 1, "Secret words");
    no_history["history"] = json!("Secret words");
    for wrong in [
        chat("c-2", 1, "Secret words"),
        chat("c-1", 0, "Secret words"),
        no_history,
    ] {
        let (status, answer) = call(&broken, Method::PUT, "/v1/chats/c-1", wrong.to_string()).await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert!(!answer.to_string().contains("Secret"), "{answer}");
    }
}

/// `python3 scripts/health_clickhouse.py -- cargo test -p prism-worker chats`
/// runs it with the schema and the user the cluster uses.
#[tokio::test]
async fn end_to_end_with_clickhouse() {
    let var = |name: &str| std::env::var(format!("PRISM_TEST_{name}")).ok();
    let (Some(url), Some(password)) = (var("HEALTH_CLICKHOUSE"), var("CHATS_PASSWORD")) else {
        eprintln!("skipped: PRISM_TEST_HEALTH_CLICKHOUSE is not set");
        return;
    };
    let app = app(&url, &password).await;
    let put = async |c: &Value| {
        let path = format!("/v1/chats/{}", c["id"].as_str().unwrap());
        call(&app, Method::PUT, &path, c.to_string()).await.0
    };
    let list =
        async || call(&app, Method::GET, "/v1/chats", String::new()).await.1["chats"].clone();
    let read =
        async |id: &str| call(&app, Method::GET, &format!("/v1/chats/{id}"), String::new()).await;

    let (first, second) = (
        chat("c-1", 1_000, "Grüß \"dich\"\n😀"),
        chat("c-1", 2_000, "Later"),
    );
    let other = chat("c:2", 1_500, "Another");
    for c in [&second, &first, &second, &other] {
        assert_eq!(put(c).await, StatusCode::OK);
    }
    // The newest version counts, in whatever order they came.
    assert_eq!(read("c-1").await, (StatusCode::OK, second));
    assert_eq!(read("c:2").await, (StatusCode::OK, other));
    assert_eq!(
        list().await,
        json!([{"id": "c-1", "version": 2_000}, {"id": "c:2", "version": 1_500}])
    );
    let unicode = chat("c-3", 1, "Grüß \"dich\"\n😀");
    assert_eq!(put(&unicode).await, StatusCode::OK);
    assert_eq!(read("c-3").await.1, unicode);

    let phone: Value = serde_json::from_str(include_str!("phone-chat.json")).unwrap();
    assert_eq!(put(&phone).await, StatusCode::OK);
    assert_eq!(read("c:phone-1").await.1, phone);
    let gone = call(
        &app,
        Method::DELETE,
        "/v1/chats/c:phone-1?version=1798700060124",
        String::new(),
    );
    assert_eq!(gone.await.0, StatusCode::OK);

    let deleted = call(
        &app,
        Method::DELETE,
        "/v1/chats/c-1?version=3000",
        String::new(),
    )
    .await;
    assert_eq!(deleted.0, StatusCode::OK);
    assert_eq!(put(&first).await, StatusCode::OK);
    assert_eq!(read("c-1").await.0, StatusCode::NOT_FOUND, "stays deleted");
    assert_eq!(
        list().await,
        json!([{"id": "c:2", "version": 1_500}, {"id": "c-3", "version": 1}])
    );

    // The user sees the chats and nothing else.
    for sql in [
        "SELECT count() FROM health.records",
        "ALTER TABLE chats.chats DELETE WHERE 1",
        "DROP TABLE chats.chats",
    ] {
        let resp = clickhouse::request(&url, "chats", &password)
            .body(sql)
            .send()
            .await
            .unwrap();
        assert_eq!(exception_code(&resp), "497", "{sql}");
    }
}
