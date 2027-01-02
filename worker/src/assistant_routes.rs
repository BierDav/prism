//! Android Assistant routing decisions sent to ClickHouse in the background.

use crate::authorize::TelemetryCredential;
use crate::config::Config;
use crate::http::AppState;
use axum::{
    Extension,
    body::Bytes,
    extract::State,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize, de::IgnoredAny};
use std::collections::BTreeMap;

pub(crate) const MAX_BODY: usize = 64 << 10;
const INSERT: &str = "INSERT INTO observability.prism_assistant_routes FORMAT JSONEachRow";

/// One Android Assistant routing decision.
#[derive(Deserialize, Serialize)]
pub(crate) struct AssistantRouteRecord {
    ts_ms: i64,
    device: String,
    source: String,
    utterance_len: u32,
    deictic_screen: bool,
    jev_call1_ms: u32,
    jev_call1_input_tokens: u32,
    jev_call1_output_tokens: u32,
    jev_call1_probs_json: String,
    jev_call2_branch: String,
    jev_call2_ms: u32,
    jev_call2_input_tokens: u32,
    jev_call2_output_tokens: u32,
    jev_call2_result_json: String,
    route_taken: String,
    fallback_reason: String,
    total_ms: u32,
    outcome: String,
}

impl AssistantRouteRecord {
    fn validate(&self) -> Result<(), &'static str> {
        if !matches!(self.source.as_str(), "overlay" | "watch" | "buds") {
            return Err("Invalid source.");
        }
        if !matches!(
            self.route_taken.as_str(),
            "local_call"
                | "local_message"
                | "local_smarthome"
                | "local_weather"
                | "local_open_app"
                | "local_setting"
                | "local_timer"
                | "local_live"
                | "local_multi"
                | "koog"
                | "t3_fallback"
        ) {
            return Err("Invalid route_taken.");
        }
        if !matches!(self.outcome.as_str(), "ok" | "error" | "disambiguation") {
            return Err("Invalid outcome.");
        }
        if !self.jev_call1_probs_json.is_empty()
            && !serde_json::from_str::<BTreeMap<String, f64>>(&self.jev_call1_probs_json)
                .is_ok_and(|probs| probs.values().all(|p| (0.0..=1.0).contains(p)))
        {
            return Err("jev_call1_probs_json must encode a map of probabilities.");
        }
        if !self.jev_call2_result_json.is_empty()
            && serde_json::from_str::<IgnoredAny>(&self.jev_call2_result_json).is_err()
        {
            return Err("jev_call2_result_json must encode a JSON value.");
        }
        Ok(())
    }
}

#[derive(Deserialize)]
struct RouteObject {
    // Require a JSON object, including for entries inside a batch.
    #[serde(flatten)]
    record: AssistantRouteRecord,
}

#[derive(Deserialize)]
#[serde(untagged)]
enum RouteBatch {
    One(Box<RouteObject>),
    Many(Vec<RouteObject>),
}

pub(crate) async fn post_routes(
    State(state): State<AppState>,
    Extension(credential): Extension<TelemetryCredential>,
    body: Bytes,
) -> Response {
    let bad_request =
        |message| crate::admin::error(StatusCode::BAD_REQUEST, message, "invalid_assistant_routes");
    let rows = match serde_json::from_slice::<RouteBatch>(&body) {
        Ok(RouteBatch::One(row)) => vec![*row],
        Ok(RouteBatch::Many(rows)) if !rows.is_empty() => rows,
        _ => {
            return bad_request(
                "Expected an assistant route record or a nonempty array of records.",
            );
        }
    };
    for row in &rows {
        if let Err(message) = row.record.validate() {
            return bad_request(message);
        }
    }
    let Ok(url) = clickhouse_url(&state.cfg) else {
        return crate::admin::error(
            StatusCode::SERVICE_UNAVAILABLE,
            "The assistant routes ClickHouse URL is invalid.",
            "unavailable",
        );
    };
    let user = state.cfg.telemetry_user.clone();
    tokio::spawn(write_rows(url, user, credential, rows));
    StatusCode::ACCEPTED.into_response()
}

fn clickhouse_url(cfg: &Config) -> Result<reqwest::Url, url::ParseError> {
    let mut url = reqwest::Url::parse(cfg.telemetry_url.trim())?;
    let path = url.path().trim_end_matches('/');
    if let Some(prefix) = path
        .strip_suffix("/api/v1/write")
        .or_else(|| path.strip_suffix("/write"))
    {
        // The cluster's remote-write and SQL listeners have different ports.
        let sql_url = cfg.placement_log_url.trim();
        if !sql_url.is_empty() {
            return reqwest::Url::parse(sql_url);
        }
        let sql_path = format!("{prefix}/");
        url.set_path(&sql_path);
    }
    Ok(url)
}

async fn write_rows(
    url: reqwest::Url,
    user: String,
    TelemetryCredential(password): TelemetryCredential,
    rows: Vec<RouteObject>,
) {
    let mut body = Vec::new();
    for RouteObject { record } in rows {
        if let Err(err) = serde_json::to_writer(&mut body, &record) {
            eprintln!("prism-worker: serializing assistant route failed: {err}");
            return;
        }
        body.push(b'\n');
    }
    let result = crate::telemetry::upstream_client()
        .post(url)
        .query(&[("query", INSERT)])
        .basic_auth(user, Some(password))
        .body(body)
        .send()
        .await;
    match result {
        Ok(resp) if resp.status().is_success() => {}
        Ok(resp) => eprintln!(
            "prism-worker: writing assistant routes failed: HTTP {}",
            resp.status()
        ),
        Err(err) => eprintln!(
            "prism-worker: writing assistant routes failed: {}",
            err.without_url()
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{http::router, telemetry::PASSWORD_SECRET, testutil::serve};
    use axum::{
        Router,
        body::Body,
        extract::Query,
        http::{HeaderMap, Request, header},
        routing::post,
    };
    use data_encoding::BASE64;
    use prism_state::PrismClient;
    use serde_json::{Value, json};
    use std::{sync::Arc, time::Duration};
    use tokio::{
        sync::{mpsc, oneshot},
        time::timeout,
    };
    use tower::ServiceExt;

    const PASSWORD: &str = "phone-secret";

    fn basic(user: &str, password: &str) -> String {
        format!(
            "Basic {}",
            BASE64.encode(format!("{user}:{password}").as_bytes())
        )
    }

    fn record() -> Value {
        json!({
            "ts_ms": 1796284800000i64,
            "device": "pixel",
            "source": "overlay",
            "utterance_len": 16,
            "deictic_screen": true,
            "jev_call1_ms": 95,
            "jev_call1_input_tokens": 23,
            "jev_call1_output_tokens": 4,
            "jev_call1_probs_json": r#"{"weather":0.97}"#,
            "jev_call2_branch": "weather",
            "jev_call2_ms": 67,
            "jev_call2_input_tokens": 19,
            "jev_call2_output_tokens": 6,
            "jev_call2_result_json": "{\n  \"city\": \"Vienna\"\n}",
            "route_taken": "local_weather",
            "fallback_reason": "",
            "total_ms": 178,
            "outcome": "ok",
        })
    }

    async fn worker(telemetry_url: &str, placement_log_url: &str) -> (Router, tempfile::TempDir) {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
            .await
            .unwrap();
        let cfg = Config::parse(
            &json!({
                "telemetry_url": telemetry_url,
                "placement_log_url": placement_log_url,
            })
            .to_string(),
        )
        .unwrap();
        let state = AppState::new(Arc::new(client), None)
            .with_secrets(Arc::new(|name| {
                (name == PASSWORD_SECRET).then(|| PASSWORD.into())
            }))
            .with_config(Arc::new(cfg));
        (router(state), dir)
    }

    async fn submit(app: &Router, auth: Option<&str>, body: impl Into<Body>) -> StatusCode {
        let mut req = Request::post("/v1/telemetry/assistant-routes")
            .header(header::CONTENT_TYPE, "application/json");
        if let Some(auth) = auth {
            req = req.header(header::AUTHORIZATION, auth);
        }
        timeout(
            Duration::from_secs(3),
            app.clone().oneshot(req.body(body.into()).unwrap()),
        )
        .await
        .expect("worker response")
        .unwrap()
        .status()
    }

    #[test]
    fn accepts_a_timer_or_live_level_1_started() {
        for route in ["local_timer", "local_live"] {
            let mut started = record();
            started["route_taken"] = json!(route);
            let parsed: AssistantRouteRecord = serde_json::from_value(started).unwrap();
            assert_eq!(parsed.validate(), Ok(()), "{route}");
        }
        let mut unknown = record();
        unknown["route_taken"] = json!("local_alarm");
        let parsed: AssistantRouteRecord = serde_json::from_value(unknown).unwrap();
        assert!(parsed.validate().is_err());
    }

    #[tokio::test]
    async fn requires_the_phone_credential() {
        let (app, _dir) = worker("http://127.0.0.1:1/", "").await;
        let wrong_password = basic("prism_phone", "wrong");
        let wrong_user = basic("fleet_writer", PASSWORD);
        for auth in [None, Some(&wrong_password), Some(&wrong_user)] {
            assert_eq!(
                submit(&app, auth.map(String::as_str), record().to_string()).await,
                StatusCode::UNAUTHORIZED
            );
        }

        let (disabled, _dir) = worker("", "").await;
        let auth = basic("prism_phone", PASSWORD);
        assert_eq!(
            submit(&disabled, Some(&auth), record().to_string()).await,
            StatusCode::SERVICE_UNAVAILABLE
        );
    }

    #[tokio::test]
    async fn rejects_invalid_and_oversized_batches() {
        let (app, _dir) = worker("http://127.0.0.1:1/", "").await;
        let auth = basic("prism_phone", PASSWORD);
        for body in ["{", "{}", "[]", "true", "[{}, null]"] {
            assert_eq!(
                submit(&app, Some(&auth), body).await,
                StatusCode::BAD_REQUEST
            );
        }
        let positional = json!([
            1796284800000i64,
            "pixel",
            "overlay",
            16,
            true,
            95,
            23,
            4,
            "",
            "",
            0,
            0,
            0,
            "",
            "t3_fallback",
            "low_confidence",
            178,
            "ok",
        ]);
        for payload in [positional.clone(), json!([positional])] {
            assert_eq!(
                submit(&app, Some(&auth), payload.to_string()).await,
                StatusCode::BAD_REQUEST
            );
        }
        for (field, value) in [
            ("utterance_len", json!(-1)),
            ("source", json!("tablet")),
            ("route_taken", json!("remote")),
            ("outcome", json!("unknown")),
            ("jev_call1_probs_json", json!({"weather": 0.97})),
            ("jev_call1_probs_json", json!(r#"{"weather":1.2}"#)),
            ("jev_call2_result_json", json!("invalid JSON")),
        ] {
            let mut invalid = record();
            invalid[field] = value;
            assert_eq!(
                submit(&app, Some(&auth), json!([record(), invalid]).to_string()).await,
                StatusCode::BAD_REQUEST,
                "{field}"
            );
        }

        let mut oversized = record().to_string().into_bytes();
        oversized.resize(MAX_BODY + 1, b' ');
        assert_eq!(
            submit(&app, Some(&auth), oversized).await,
            StatusCode::PAYLOAD_TOO_LARGE
        );
    }

    #[tokio::test]
    async fn forwards_single_and_batched_rows_without_waiting_for_clickhouse() {
        let (sent, mut requests) = mpsc::channel(1);
        let sql_url = serve(Router::new().route(
            "/",
            post(
                move |Query(query): Query<BTreeMap<String, String>>,
                      headers: HeaderMap,
                      body: String| {
                    let sent = sent.clone();
                    async move {
                        let (reply, wait) = oneshot::channel();
                        sent.send((query, headers, body, reply)).await.unwrap();
                        wait.await.unwrap()
                    }
                },
            ),
        ))
        .await;
        let auth = basic("prism_phone", PASSWORD);
        let mut fallback = record();
        fallback["source"] = json!("buds");
        fallback["jev_call2_branch"] = json!("");
        fallback["jev_call2_ms"] = json!(0);
        fallback["jev_call2_input_tokens"] = json!(0);
        fallback["jev_call2_output_tokens"] = json!(0);
        fallback["jev_call2_result_json"] = json!("");
        fallback["route_taken"] = json!("t3_fallback");
        fallback["fallback_reason"] = json!("low_confidence");
        let mut koog = fallback.clone();
        koog["route_taken"] = json!("koog");
        koog["fallback_reason"] = json!("no_capability");

        for (telemetry_url, placement_log_url, payload, expected) in [
            (sql_url.as_str(), "", record(), vec![record()]),
            (
                "http://127.0.0.1:1/write",
                sql_url.as_str(),
                json!([record(), fallback, koog]),
                vec![record(), fallback, koog],
            ),
        ] {
            let (app, _dir) = worker(telemetry_url, placement_log_url).await;
            assert_eq!(
                submit(&app, Some(&auth), payload.to_string()).await,
                StatusCode::ACCEPTED
            );
            let (query, headers, body, reply) = timeout(Duration::from_secs(3), requests.recv())
                .await
                .expect("ClickHouse request")
                .unwrap();
            assert_eq!(
                query.get("query").map(String::as_str),
                Some("INSERT INTO observability.prism_assistant_routes FORMAT JSONEachRow")
            );
            assert_eq!(headers[header::AUTHORIZATION], auth.as_str());
            assert!(body.ends_with('\n'));
            let rows = body
                .lines()
                .map(|line| serde_json::from_str::<Value>(line).unwrap())
                .collect::<Vec<_>>();
            assert_eq!(rows, expected);
            reply.send(StatusCode::NO_CONTENT).unwrap();
        }
    }
}
