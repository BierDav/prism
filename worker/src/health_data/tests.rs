//! Every record here is made up.

use super::*;
use crate::auth::{device_upload_token, machine_token};
use crate::config::Config;
use crate::{http::router, testutil::serve};
use axum::{
    Router,
    body::Body,
    http::{HeaderMap, Request, header},
    routing::post,
};
use http_body_util::BodyExt;
use prism_state::PrismClient;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tower::ServiceExt;

const KEY: &[u8] = b"prism-test-event-key-0123456789abcdef";
/// What the phone sends for its test's made-up records: android/test/HealthDataTest.kt writes the same.
const PHONE_BATCH: &str = include_str!("phone-batch.json");

struct App {
    router: Router,
    _dir: tempfile::TempDir,
}

async fn app(url: &str, write: &str, read: &str, query_hosts: &[&str]) -> App {
    let dir = tempfile::tempdir().unwrap();
    let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
        .await
        .unwrap();
    let cfg = json!({
        "devices": {"test-phone": {"key": "k"}, "test-tablet": {"key": "k"}},
        "dev_hosts": {"test-host": "100.64.0.10"},
        "health_data": {
            "clickhouse_url": url,
            "export_devices": ["test-phone"],
            "query_devices": ["test-phone"],
            "query_hosts": query_hosts,
        },
    });
    let (write, read) = (write.to_string(), read.to_string());
    let state = AppState::new(Arc::new(client), Some(KEY.to_vec()))
        .with_secrets(Arc::new(move |name| match name {
            WRITE_PASSWORD_SECRET => Some(write.clone()),
            READ_PASSWORD_SECRET => Some(read.clone()),
            _ => None,
        }))
        .with_config(Arc::new(Config::parse(&cfg.to_string()).unwrap()));
    App {
        router: router(state),
        _dir: dir,
    }
}

fn phone() -> String {
    device_upload_token(KEY, "test-phone").unwrap()
}

async fn call(app: &App, path: &str, token: Option<&str>, body: String) -> (StatusCode, Value) {
    let mut req = Request::post(path).header(header::CONTENT_TYPE, "application/json");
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

async fn store(app: &App, records: Value) -> (StatusCode, Value) {
    call(
        app,
        "/v1/health-data/records",
        Some(&phone()),
        json!({ "records": records }).to_string(),
    )
    .await
}

/// An MCP request's result, and a tool's text parsed.
async fn mcp(app: &App, token: &str, method: &str, params: Value) -> Value {
    let body = json!({"jsonrpc": "2.0", "id": 1, "method": method, "params": params});
    call(app, "/mcp", Some(token), body.to_string()).await.1["result"].clone()
}

async fn tool(app: &App, name: &str, args: Value) -> Result<Value, String> {
    let result = mcp(
        app,
        &phone(),
        "tools/call",
        json!({"name": name, "arguments": args}),
    )
    .await;
    let text = result["content"][0]["text"].as_str().unwrap().to_string();
    if result["isError"] == true {
        Err(text)
    } else {
        Ok(serde_json::from_str(&text).unwrap())
    }
}

async fn sql(app: &App, sql: &str) -> Value {
    tool(app, "health_query", json!({ "sql": sql }))
        .await
        .expect(sql)["rows"]
        .clone()
}

fn tools(list: &Value) -> Vec<String> {
    let all = list["tools"].as_array().unwrap().iter();
    all.map(|t| t["name"].as_str().unwrap().to_string())
        .filter(|n| n.starts_with("health_"))
        .collect()
}

fn resting(id: &str, version: u64, day: &str, bpm: f64) -> Value {
    let start = format!("{day}T06:00:00Z")
        .parse::<chrono::DateTime<chrono::Utc>>()
        .unwrap()
        .timestamp_millis();
    json!({
        "record_type": "resting_heart_rate", "source": "synthetic", "record_id": id, "version": version,
        "start_ms": start, "end_ms": start, "start_offset_s": 3600, "end_offset_s": 3600, "local_offset_s": 3600,
        "day": day, "value": bpm, "unit": "bpm", "origin": "test.synthetic",
    })
}

/// A ClickHouse that answers `status` and keeps what it got.
type Seen = Arc<Mutex<Vec<(HeaderMap, String, String)>>>;

async fn fake_clickhouse(status: StatusCode) -> (String, Seen) {
    let seen = Seen::default();
    let log = Arc::clone(&seen);
    let handler = move |headers: HeaderMap, uri: axum::http::Uri, body: String| {
        log.lock().unwrap().push((headers, uri.to_string(), body));
        async move { (status, "Cannot parse 61.25") }
    };
    (serve(Router::new().route("/", post(handler))).await, seen)
}

#[tokio::test]
async fn only_a_named_device_stores_records() {
    let (url, seen) = fake_clickhouse(StatusCode::OK).await;
    let app = app(&url, "w", "r", &[]).await;
    let body = json!({"records": [resting("a", 1, "2026-01-05", 61.25)]}).to_string();
    let tablet = device_upload_token(KEY, "test-tablet").unwrap();
    let host = machine_token(KEY, "test-host").unwrap();
    for (token, status) in [
        (None, StatusCode::UNAUTHORIZED),
        (Some(host.as_str()), StatusCode::UNAUTHORIZED),
        (Some(tablet.as_str()), StatusCode::FORBIDDEN),
    ] {
        assert_eq!(
            call(&app, "/v1/health-data/records", token, body.clone())
                .await
                .0,
            status
        );
    }
    assert!(seen.lock().unwrap().is_empty());
    assert_eq!(
        call(&app, "/v1/health-data/records", Some(&phone()), body)
            .await
            .0,
        StatusCode::OK
    );
    let seen = seen.lock().unwrap();
    let (headers, uri, _) = &seen[0];
    assert_eq!(headers["x-clickhouse-user"], "health_writer");
    assert_eq!(headers["x-clickhouse-key"], "w");
    // Neither the password nor a value is in the address, which proxies log.
    assert_eq!(uri, "/?query=INSERT+INTO+health.records+FORMAT+JSONEachRow");
}

#[tokio::test]
async fn off_without_an_address_or_a_failure_upstream_stores_nothing() {
    let off = app("", "w", "r", &[]).await;
    let record = || json!([resting("a", 1, "2026-01-05", 61.25)]);
    assert_eq!(
        store(&off, record()).await.0,
        StatusCode::SERVICE_UNAVAILABLE
    );
    assert!(tools(&mcp(&off, &phone(), "tools/list", json!({})).await).is_empty());

    let (url, _) = fake_clickhouse(StatusCode::INTERNAL_SERVER_ERROR).await;
    let broken = app(&url, "w", "r", &[]).await;
    let (status, answer) = store(&broken, record()).await;
    assert_eq!(status, StatusCode::BAD_GATEWAY);
    // ClickHouse's error quotes values; the answer (which the phone shows) doesn't.
    assert!(!answer.to_string().contains("61.25"));
}

#[tokio::test]
async fn a_wrong_record_refuses_the_batch_without_quoting_it() {
    let (url, seen) = fake_clickhouse(StatusCode::OK).await;
    let app = app(&url, "w", "r", &[]).await;
    let good = resting("a", 1, "2026-01-05", 61.25);
    for (field, value) in [
        ("record_type", json!("mood")),
        ("source", json!("Not A Slug")),
        ("record_id", json!("")),
        ("version", json!(0)),
        ("unit", json!("beats")),
        ("value", Value::Null),
        ("value", json!("61.25")),
        ("day", json!("2026-13-40")),
        ("start_ms", json!(1_767_592_800)),
        ("end_ms", json!(1_000_000_000_000i64)),
        ("local_offset_s", json!(90_000)),
        ("seg_value", json!([61.25])),
        ("surprise", json!(61.25)),
    ] {
        let mut wrong = good.clone();
        wrong[field] = value;
        let (status, answer) = store(&app, json!([good, wrong])).await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{field}");
        assert!(!answer.to_string().contains("61.25"), "{answer}");
    }
    assert_eq!(store(&app, json!([])).await.0, StatusCode::BAD_REQUEST);
    assert!(seen.lock().unwrap().is_empty());
}

#[tokio::test]
async fn only_named_callers_see_and_run_the_health_tools() {
    let app = app("http://127.0.0.1:1/", "w", "r", &[]).await;
    let both = ["health_overview", "health_query"];
    assert_eq!(
        tools(&mcp(&app, &phone(), "tools/list", json!({})).await),
        both
    );
    for token in [
        device_upload_token(KEY, "test-tablet").unwrap(),
        machine_token(KEY, "test-host").unwrap(),
    ] {
        assert!(tools(&mcp(&app, &token, "tools/list", json!({})).await).is_empty());
        let answer = mcp(
            &app,
            &token,
            "tools/call",
            json!({"name": "health_overview"}),
        )
        .await;
        assert_eq!(
            answer["content"][0]["text"],
            "Unknown tool: health_overview"
        );
    }
    for refused in [
        "",
        "INSERT INTO health.records VALUES (1)",
        "DROP TABLE health.records",
        "SHOW TABLES",
    ] {
        assert!(
            tool(&app, "health_query", json!({ "sql": refused }))
                .await
                .is_err()
        );
    }

    let open = self::app("http://127.0.0.1:1/", "w", "r", &["test-host"]).await;
    let host = machine_token(KEY, "test-host").unwrap();
    assert_eq!(
        tools(&mcp(&open, &host, "tools/list", json!({})).await),
        both
    );
}

#[test]
fn heart_rate_is_rolled_up_by_minute() {
    let record = HealthRecord {
        start_ms: Some(1_767_592_830_000), // …:30
        seg_start_ms: vec![0, 10_000, 30_000, 45_000],
        seg_value: vec![60.0, 70.0, 80.0, 100.0],
        ..Default::default()
    };
    let minutes: Vec<_> = record.minutes().into_values().collect();
    assert_eq!(minutes, [(2, 130.0, 60.0, 70.0), (2, 180.0, 80.0, 100.0)]);
}

/// From the phone's batch through the route into a real ClickHouse and back
/// out through the MCP tools. `python3 scripts/health_clickhouse.py -- cargo
/// test -p prism-worker health_data` gives it a throwaway server; without
/// one it has nothing to run against.
#[tokio::test]
async fn end_to_end_with_clickhouse() {
    let var = |name: &str| std::env::var(format!("PRISM_TEST_HEALTH_{name}")).ok();
    let Some(url) = var("CLICKHOUSE") else {
        eprintln!("skipped: PRISM_TEST_HEALTH_CLICKHOUSE is not set");
        return;
    };
    let app = app(&url, &var("WRITER").unwrap(), &var("READER").unwrap(), &[]).await;
    assert!(
        tool(&app, "health_overview", json!({})).await.unwrap()["status"]
            .as_str()
            .unwrap()
            .starts_with("No health data")
    );

    // The phone's own batch, twice: a retry must not count anything twice.
    let batch: Value = serde_json::from_str(PHONE_BATCH).unwrap();
    for _ in 0..2 {
        let (status, answer) = store(&app, batch["records"].clone()).await;
        assert_eq!(
            (status, &answer["stored"]),
            (
                StatusCode::OK,
                &json!(batch["records"].as_array().unwrap().len())
            )
        );
    }
    let daily = sql(&app, "SELECT metric, value, unit, readings FROM health.daily WHERE day = '2026-01-05' ORDER BY metric").await;
    let metric = |name: &str| {
        daily
            .as_array()
            .unwrap()
            .iter()
            .find(|r| r[0] == name)
            .cloned()
            .unwrap_or(Value::Null)
    };
    // The store's total, not the sum of the watch's and the phone's overlapping steps.
    assert_eq!(metric("steps"), json!(["steps", 5200, "count", 1]));
    assert_eq!(
        metric("resting_heart_rate"),
        json!(["resting_heart_rate", 57, "bpm", 1])
    );
    assert_eq!(metric("sleep"), json!(["sleep", 420, "min", 1]));
    assert_eq!(metric("sleep_deep")[1], 60);
    assert_eq!(metric("sleep_awake")[1], 60);
    assert_eq!(metric("exercise"), json!(["exercise", 30, "min", 1]));
    assert_eq!(metric("heart_rate_covered_minutes")[1], 2);
    // Two minutes of 60 and 120 bpm, although the second has three times the samples.
    assert_eq!(metric("heart_rate_avg")[1], 90);
    // SpO2 was never recorded: no row, not a zero.
    assert_eq!(metric("oxygen_saturation"), Value::Null);
    // Local time as recorded, the sleep on the day it ended.
    assert_eq!(
        sql(
            &app,
            "SELECT day, start_local, end_local, awakenings FROM health.sleep"
        )
        .await,
        json!([[
            "2026-01-05",
            "2026-01-04 23:00:00",
            "2026-01-05 07:00:00",
            1
        ]])
    );
    assert_eq!(
        sql(
            &app,
            "SELECT activity, heart_rate_max, heart_rate_covered_minutes FROM health.workouts"
        )
        .await,
        json!([["running", 120, 2]])
    );
    // Where it came from, and which records had no time zone of their own.
    assert_eq!(
        sql(&app, "SELECT written_by, device_model, records, records_without_time_zone FROM health.sources WHERE record_type = 'steps' ORDER BY written_by").await,
        json!([["test.phone", "Test Phone", 1, 1], ["test.watch", "Test Watch", 1, 0]])
    );

    // A newer version replaces, an older one arriving late doesn't, and a deletion removes.
    let versions = |v: &[(u64, f64)]| -> Value {
        v.iter()
            .map(|(v, bpm)| resting("edited", *v, "2026-02-01", *bpm))
            .collect()
    };
    let february =
        "SELECT value FROM health.daily WHERE metric = 'resting_heart_rate' AND day = '2026-02-01'";
    store(&app, versions(&[(10, 50.0)])).await;
    store(&app, versions(&[(20, 52.0)])).await;
    store(&app, versions(&[(15, 99.0)])).await;
    assert_eq!(sql(&app, february).await, json!([[52]]));
    let deleted = json!([{"record_type": "resting_heart_rate", "source": "synthetic", "record_id": "edited", "version": 30, "deleted": true}]);
    assert_eq!(store(&app, deleted).await.0, StatusCode::OK);
    let gone = tool(&app, "health_query", json!({ "sql": february }))
        .await
        .unwrap();
    assert_eq!(gone["rows"], json!([]));
    assert!(gone["note"].as_str().unwrap().contains("doesn't mean zero"));
    assert_eq!(gone["privacy"], PRIVATE_MARK);

    // A day whose total the store leaves out: the app with the most, not both added up.
    let steps = |id: &str, origin: &str, count: u32| {
        let mut row = resting(id, 1, "2026-02-10", count.into());
        (row["record_type"], row["unit"], row["origin"]) =
            (json!("steps"), json!("count"), json!(origin));
        row
    };
    store(
        &app,
        json!([
            steps("w1", "test.watch", 3000),
            steps("w2", "test.watch", 1500),
            steps("p1", "test.phone", 4000)
        ]),
    )
    .await;
    assert_eq!(
        sql(
            &app,
            "SELECT value FROM health.daily WHERE metric = 'steps' AND day = '2026-02-10'"
        )
        .await,
        json!([[4500]])
    );

    // Ten days with a gap of three: the gap is reported, and too short a history has no z-score.
    let march: Value = (1..=10)
        .filter(|d| !(4..=6).contains(d))
        .map(|d| {
            resting(
                &format!("m{d}"),
                1,
                &format!("2026-03-{d:02}"),
                50.0 + d as f64,
            )
        })
        .collect();
    store(&app, march).await;
    assert_eq!(
        sql(&app, "SELECT baseline_days, baseline_28d, z_score FROM health.trends WHERE metric = 'resting_heart_rate' AND day = '2026-03-10'").await,
        json!([[6, Value::Null, Value::Null]])
    );
    let overview = tool(&app, "health_overview", json!({})).await.unwrap();
    assert_eq!(
        (&overview["status"], &overview["privacy"]),
        (&json!("ok"), &json!(PRIVATE_MARK))
    );

    // Every example the AI is given runs.
    for (question, example) in EXAMPLES {
        assert!(
            tool(&app, "health_query", json!({ "sql": example }))
                .await
                .is_ok(),
            "{question}"
        );
    }

    // The AI's user reads no single record and changes nothing, whatever it is asked to run.
    for denied in [
        "SELECT * FROM health.records",
        "SELECT * FROM health.heart_rate_minutes",
        "SELECT * FROM system.processes",
        "SELECT * FROM url('http://127.0.0.1:1/', 'CSV', 'a String')",
        "SELECT * FROM file('/etc/passwd', 'LineAsString')",
        "SELECT 1; DROP TABLE health.records",
        "WITH 1 AS x SELECT x SETTINGS readonly = 0",
    ] {
        assert!(
            tool(&app, "health_query", json!({ "sql": denied }))
                .await
                .is_err(),
            "{denied}"
        );
    }
    // An error that quotes a value is marked as private, like an answer.
    let quoting = "SELECT parseDateTimeBestEffort(concat('day ', toString(assumeNotNull(value)))) FROM health.daily";
    let error = tool(&app, "health_query", json!({ "sql": quoting })).await;
    let error = error.unwrap_err();
    assert!(
        error.contains("day ") && error.contains(PRIVATE_MARK),
        "{error}"
    );

    // Nothing of a record in the server's log: not even of one ClickHouse itself refuses.
    let log = std::fs::read_to_string(var("LOG").unwrap()).unwrap_or_default();
    for made_up in ["test.watch", "Test Watch", "synthetic-sleep", "5200"] {
        assert!(!log.contains(made_up), "the ClickHouse log has {made_up}");
    }
}

/// For a phone or an emulator with made-up records (docs/health-data.md, "Tests"):
/// serves the route and the tools until the file it names is removed.
#[tokio::test]
#[ignore = "serves until PRISM_TEST_HEALTH_SERVE is removed"]
async fn serve_for_a_phone() {
    let var = |name: &str| std::env::var(format!("PRISM_TEST_HEALTH_{name}")).unwrap();
    let app = app(&var("CLICKHOUSE"), &var("WRITER"), &var("READER"), &[]).await;
    let file = std::path::PathBuf::from(var("SERVE"));
    let url = serve(app.router.clone()).await;
    std::fs::write(&file, json!({"url": url, "token": phone()}).to_string()).unwrap();
    while file.exists() {
        tokio::time::sleep(Duration::from_millis(500)).await;
    }
}
