//! The owner's admin API: what `prism pair` and `machines` call. The Go
//! server ran these in its pod against PostgreSQL; the worker serves them
//! over HTTP to the admin token, which `prism` derives from the event key
//! (`auth::verify_admin_token`), so only where the key is (the worker pod)
//! can call them.
//!
//! - `POST /v1/t3/pair` `{machine, link, access?}` → `{paired, answer}`
//! - `POST /v1/t3/unpair` `{machine}` → `{unpaired, answer}`
//! - `GET /v1/machines` → the machines view (`machines.rs`)
use crate::http::AppState;
use axum::{
    Json,
    body::Bytes,
    extract::State,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use serde_json::json;

const MAX_ADMIN_BODY: usize = 64 << 10;

pub(crate) fn error(status: StatusCode, message: impl Into<String>, code: &str) -> Response {
    (
        status,
        Json(json!({ "error": message.into(), "code": code })),
    )
        .into_response()
}

pub(crate) fn unavailable(what: &str, err: impl std::fmt::Display) -> Response {
    eprintln!("prism-worker: {what} failed: {err}");
    error(
        StatusCode::SERVICE_UNAVAILABLE,
        "Something went wrong. Try again.",
        "unavailable",
    )
}

#[derive(Deserialize)]
struct PairBody {
    #[serde(default)]
    machine: String,
    #[serde(default)]
    link: String,
    #[serde(default)]
    access: String,
}

/// `POST /v1/t3/pair`: pairs the worker with a machine's T3. Refusals are
/// 200 with `paired: false`, so `prism pair` prints T3's answer as Go did.
pub async fn post_pair(State(state): State<AppState>, body: Bytes) -> Response {
    if body.len() > MAX_ADMIN_BODY {
        return error(
            StatusCode::PAYLOAD_TOO_LARGE,
            "The request body is too large.",
            "invalid",
        );
    }
    let Ok(req) = serde_json::from_slice::<PairBody>(&body) else {
        return error(
            StatusCode::BAD_REQUEST,
            "The request body is not valid JSON.",
            "invalid",
        );
    };
    // The argument Go's `prism pair` handed `PairArgument`.
    let mut argument = format!("@{} {}", req.machine, req.link);
    if !req.access.is_empty() {
        argument = format!("{argument} {}", req.access);
    }
    match crate::pairing::pair_argument(&state.client, &state.cfg, &argument, (state.now_fn)())
        .await
    {
        Ok(outcome) => (
            StatusCode::OK,
            Json(json!({ "paired": outcome.paired, "answer": outcome.answer })),
        )
            .into_response(),
        Err(err) => unavailable("pairing", err),
    }
}

#[derive(Deserialize)]
struct UnpairBody {
    machine: String,
}

/// `POST /v1/t3/unpair`: forgets a machine that is gone for good
/// ([`prism_state::PrismClient::forget_machine`]). One the config still
/// lists would register itself again, so it is refused, 200 with
/// `unpaired: false` as `post_pair`'s refusals.
pub async fn post_unpair(State(state): State<AppState>, body: Bytes) -> Response {
    let machine = match serde_json::from_slice::<UnpairBody>(&body) {
        Ok(req) if crate::auth::is_valid_machine_name(&req.machine) => req.machine,
        _ => {
            return error(
                StatusCode::BAD_REQUEST,
                "The request needs a machine's name.",
                "invalid",
            );
        }
    };
    let (unpaired, answer) = if state.cfg.machine_by_name(&machine).is_some() {
        (
            false,
            format!("{machine} is still in Prism's config. Remove it there first."),
        )
    } else {
        match state.client.forget_machine(&machine).await {
            Ok(true) => (
                true,
                format!("Prism forgot {machine}: its T3 session and its projects are gone."),
            ),
            Ok(false) => (false, format!("Prism knows no machine {machine}.")),
            Err(err) => return unavailable("unpairing", err),
        }
    };
    (
        StatusCode::OK,
        Json(json!({ "unpaired": unpaired, "answer": answer })),
    )
        .into_response()
}

/// `GET /v1/machines`: how the worker reaches each machine.
pub async fn get_machines(State(state): State<AppState>) -> Response {
    match crate::machines::list_machines(
        &state.client,
        &state.cfg,
        &state.secrets,
        (state.now_fn)(),
    )
    .await
    {
        Ok(view) => (StatusCode::OK, Json(view)).into_response(),
        Err(err) => unavailable("machine list", err),
    }
}

#[cfg(test)]
mod tests {
    use crate::auth::{admin_token, machine_token};
    use crate::config::Config;
    use crate::http::{AppState, router};
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use http_body_util::BodyExt;
    use prism_state::PrismClient;
    use serde_json::{Value, json};
    use std::sync::Arc;
    use tower::ServiceExt;

    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";
    const NOW: i64 = 1_800_000_000;

    async fn app(dir: &std::path::Path, cfg: &str) -> (axum::Router, Arc<PrismClient>) {
        let client = Arc::new(
            PrismClient::open_or_create(dir.join("db").display().to_string(), None)
                .await
                .expect("client"),
        );
        let state = AppState::new(Arc::clone(&client), Some(KEY.to_vec()))
            .with_config(Arc::new(Config::parse(cfg).expect("config")))
            .with_secrets(Arc::new(|_: &str| None));
        let state = AppState {
            now_fn: Arc::new(|| NOW),
            ..state
        };
        (router(state), client)
    }

    async fn call(
        app: &axum::Router,
        method: &str,
        uri: &str,
        token: &str,
        body: Value,
    ) -> (StatusCode, Value) {
        let mut req = Request::builder().method(method).uri(uri);
        if !token.is_empty() {
            req = req.header("authorization", format!("Bearer {token}"));
        }
        let body = if body.is_null() {
            Body::empty()
        } else {
            Body::from(body.to_string())
        };
        let res = app
            .clone()
            .oneshot(req.body(body).expect("request"))
            .await
            .expect("response");
        let status = res.status();
        let bytes = res.into_body().collect().await.expect("body").to_bytes();
        (status, serde_json::from_slice(&bytes).unwrap_or_default())
    }

    #[tokio::test]
    async fn admin_routes_need_the_admin_token() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let machine = machine_token(KEY, "demo-mb").expect("token");
        let wrong = admin_token(b"another-key-0123456789abcdef0123456789").expect("token");
        for token in ["", machine.as_str(), wrong.as_str()] {
            for (method, uri) in [("GET", "/v1/machines"), ("POST", "/v1/t3/pair")] {
                let (status, body) = call(&app, method, uri, token, json!({})).await;
                assert_eq!(status, StatusCode::UNAUTHORIZED, "{method} {uri}");
                assert_eq!(body["code"], "unauthorized");
            }
        }
    }

    #[tokio::test]
    async fn pair_answers_refusals_as_unpaired() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, client) = app(
            dir.path(),
            r#"{"machines": {"cloud-node-1": {"t3": false}}}"#,
        )
        .await;
        let admin = admin_token(KEY).expect("admin");
        let (status, body) = call(
            &app,
            "POST",
            "/v1/t3/pair",
            &admin,
            json!({"machine": "cloud-node-1", "link": "one-use-code"}),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body,
            json!({"paired": false, "answer": "cloud-node-1 has no T3, so there is nothing to pair: agents for it run on an SSH runner and use SSH."})
        );
        let (_, body) = call(
            &app,
            "POST",
            "/v1/t3/pair",
            &admin,
            json!({"machine": "new", "link": "one-use-code", "access": "admin"}),
        )
        .await;
        assert_eq!(body["paired"], false);
        assert!(
            body["answer"]
                .as_str()
                .unwrap()
                .starts_with("Access must be one of")
        );
        assert!(
            client
                .list_t3_sessions()
                .await
                .expect("sessions")
                .is_empty()
        );
    }

    #[tokio::test]
    async fn unpair_forgets_only_a_machine_the_config_dropped() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, client) = app(dir.path(), r#"{"machines": {"demo-mb": {}}}"#).await;
        for machine in ["demo-mb", "demo-old", "demo-older"] {
            client
                .upsert_t3_session(&prism_state::T3SessionRow {
                    machine: machine.into(),
                    origin: format!("http://{machine}:3773"),
                    token: "paired".into(),
                    ..Default::default()
                })
                .await
                .expect("session");
            client
                .upsert_t3_client_session(&prism_state::T3ClientSessionRow {
                    machine: machine.into(),
                    origin: format!("http://{machine}:3773"),
                    token: "client".into(),
                    environment_id: String::new(),
                    expires_at: NOW + 60,
                })
                .await
                .expect("client session");
            client
                .upsert_machine(&prism_state::MachineRow {
                    name: machine.into(),
                    status_json: "{}".into(),
                    metrics_json: String::new(),
                    updated_at: NOW,
                })
                .await
                .expect("machine");
            client
                .replace_machine_projects(
                    machine,
                    &[prism_state::ProjectRow {
                        project_id: format!("host:{machine}/p1"),
                        name: "fleet".into(),
                        icon_json: String::new(),
                        machines_json: json!([machine]).to_string(),
                        repository: false,
                        updated_at: NOW,
                    }],
                )
                .await
                .expect("projects");
        }
        let admin = admin_token(KEY).expect("admin");
        let unpair = async |machine: &str| {
            let body = json!({"machine": machine});
            let (status, body) = call(&app, "POST", "/v1/t3/unpair", &admin, body).await;
            assert_eq!(status, StatusCode::OK);
            body["unpaired"].as_bool().expect("unpaired")
        };
        assert!(!unpair("demo-mb").await, "still configured");
        assert!(unpair("demo-old").await);
        assert!(!unpair("demo-old").await, "gone already");

        let left = ["demo-mb", "demo-older"];
        let sessions = client.list_t3_sessions().await.expect("sessions");
        assert!(sessions.iter().map(|s| s.machine.as_str()).eq(left));
        let sessions = client.list_t3_client_sessions(NOW).await.expect("sessions");
        assert!(sessions.iter().map(|s| s.machine.as_str()).eq(left));
        let machines = client.list_machines().await.expect("machines");
        assert!(machines.iter().map(|m| m.name.as_str()).eq(left));
        let projects = client.list_projects().await.expect("projects");
        assert!(
            projects
                .iter()
                .map(|p| p.project_id.as_str())
                .eq(["host:demo-mb/p1", "host:demo-older/p1"])
        );
    }

    #[tokio::test]
    async fn machines_lists_the_configured_machines() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(
            dir.path(),
            r#"{"machines": {"cloud-node-1": {"t3": false}, "demo-mb": {}}}"#,
        )
        .await;
        let (status, body) = call(
            &app,
            "GET",
            "/v1/machines",
            &admin_token(KEY).unwrap(),
            Value::Null,
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body["cluster"],
            json!({"name": "cluster", "runsOn": "", "workspace": ""})
        );
        let routes: Vec<(&str, &str, &str)> = body["machines"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| {
                (
                    m["name"].as_str().unwrap(),
                    m["route"].as_str().unwrap(),
                    m["state"].as_str().unwrap(),
                )
            })
            .collect();
        assert_eq!(
            routes,
            vec![
                ("cloud-node-1", "none", "no SSH runner answers"),
                ("demo-mb", "none", "not paired"),
            ]
        );
    }

    #[tokio::test]
    async fn the_workers_session_routes_take_the_machine_token() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), r#"{"machines": {"demo-mb": {}}}"#).await;
        let admin = admin_token(KEY).expect("admin");
        for token in ["", admin.as_str()] {
            let (status, _) = call(&app, "GET", "/v1/t3/mcp-session", token, Value::Null).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED);
            let (status, _) = call(&app, "PUT", "/v1/t3/mcp-session", token, json!({})).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED);
        }
        let machine = machine_token(KEY, "demo-mb").expect("token");
        let (status, body) = call(&app, "GET", "/v1/t3/mcp-session", &machine, Value::Null).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(
            body,
            json!({"machine": "demo-mb", "wanted": true, "access": "full-access",
                   "paired": false, "expiresAt": 0})
        );
        let (status, body) = call(
            &app,
            "PUT",
            "/v1/t3/mcp-session",
            &machine,
            json!({"origin": "http://demo-mb.netbird.cloud:3773", "token": "t", "expiresAt": NOW}),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert_eq!(body, json!({"error": "An unexpired session is required."}));
    }

    #[tokio::test]
    async fn device_tokens_are_gone() {
        let dir = tempfile::tempdir().expect("tempdir");
        let (app, _) = app(dir.path(), "{}").await;
        let admin = admin_token(KEY).expect("admin");
        for method in ["POST", "DELETE"] {
            let (status, _) =
                call(&app, method, "/v1/devices/pixel/token", &admin, Value::Null).await;
            assert_eq!(status, StatusCode::NOT_FOUND, "{method}");
        }
        let (status, _) = call(&app, "GET", "/v1/android/settings", "prism_x", Value::Null).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);
    }
}
