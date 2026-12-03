use crate::auth::{admin_token, machine_token};
use crate::config::Config;
use crate::http::{AppState, router};
use axum::{
    Router,
    body::Body,
    http::{Request, StatusCode},
    routing::post,
};
use http_body_util::BodyExt;
use rocky_prism::PrismClient;
use serde_json::{Value, json};
use std::sync::Arc;
use std::time::Duration;
use tokio::{net::TcpListener, sync::mpsc};
use tower::ServiceExt;

const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";
const NOW: i64 = 1_800_000_000;
const HOST: &str = "dev-host";
const TOOL: &str = "/v1/tools/openIssues";

async fn state() -> (AppState, tempfile::TempDir) {
    let dir = tempfile::tempdir().expect("replica directory");
    let client = Arc::new(
        PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("Rocky replica"),
    );
    let config = Config::parse(
        r#"{
          "publish": {"machines": {"dev-host": "100.64.0.2", "peer": "100.64.0.3"}},
          "tool_scopes": {"dev-host": ["proxy:issues", "proxy:other"]},
          "proxy_integrations": [
            {"name":"issues","allowed_hosts":["issues.example"],"auth_header_name":"authorization","secret_ref":"ISSUES_TOKEN"},
            {"name":"other","allowed_hosts":["other.example"],"auth_header_name":"authorization","secret_ref":"OTHER_TOKEN"}
          ]
        }"#,
    ).expect("config");
    let mut state = AppState::new(client, Some(KEY.to_vec()))
        .with_config(Arc::new(config))
        .with_node("runner");
    state.now_fn = Arc::new(|| NOW);
    (state, dir)
}

async fn request(
    app: &Router,
    method: &str,
    path: &str,
    body: Value,
    token: Option<&str>,
) -> (StatusCode, Value) {
    let mut request = Request::builder().method(method).uri(path);
    if let Some(token) = token {
        request = request.header("authorization", format!("Bearer {token}"));
    }
    let body = if body.is_null() {
        Body::empty()
    } else {
        request = request.header("content-type", "application/json");
        Body::from(body.to_string())
    };
    let response = app
        .clone()
        .oneshot(request.body(body).unwrap())
        .await
        .unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    let body = serde_json::from_slice(&bytes).unwrap_or_else(|_| {
        panic!(
            "expected JSON from {method} {path}, got {status}: {}",
            String::from_utf8_lossy(&bytes)
        )
    });
    (status, body)
}

async fn call(app: &Router, method: &str, path: &str, body: Value) -> (StatusCode, Value) {
    let token = machine_token(KEY, HOST).unwrap();
    request(app, method, path, body, Some(&token)).await
}

fn draft(source: &str) -> Value {
    json!({
        "name": "openIssues",
        "description": "Open issues for a repository",
        "source": source,
        "scopes": ["proxy:issues"],
        "tags": ["triage"]
    })
}

#[tokio::test]
async fn tools_save_search_info_and_rollback_match_wire_shapes() {
    let (state, _dir) = state().await;
    let app = router(state);
    let original = "export default (_args: unknown) => 1;";
    let update = "export default (_args: unknown) => 2;";
    for (source, version) in [(original, 1), (update, 2)] {
        let (status, saved) = call(&app, "PUT", TOOL, draft(source)).await;
        assert_eq!(status, StatusCode::OK, "{saved}");
        assert_eq!(saved, json!({"name": "openIssues", "version": version}));
    }
    let (status, found) = call(
        &app,
        "GET",
        "/v1/tools?q=triage+repository&limit=1",
        Value::Null,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{found}");
    assert_eq!(
        found,
        json!({"tools": [{
            "name": "openIssues", "version": 2, "description": "Open issues for a repository",
            "tags": ["triage"], "signature": super::DEFAULT_SIGNATURE,
        }]})
    );
    for (path, count) in [
        ("/v1/tools", 1),
        ("/v1/tools?limit=0", 0),
        ("/v1/tools?q=missing", 0),
    ] {
        let (status, found) = call(&app, "GET", path, Value::Null).await;
        assert_eq!(status, StatusCode::OK, "{found}");
        assert_eq!(found["tools"].as_array().unwrap().len(), count);
    }
    let (status, info) = call(&app, "GET", TOOL, Value::Null).await;
    assert_eq!(status, StatusCode::OK, "{info}");
    assert_eq!(info["version"], 2);
    assert_eq!(info["scopes"], json!(["proxy:issues"]));
    assert_eq!(info["source"], update);
    assert_eq!(info["updatedAt"], NOW);
    assert_eq!(info["updatedBy"], HOST);
    assert_eq!(
        info["revisions"],
        json!([
            {"version": 1, "updatedAt": NOW, "updatedBy": HOST},
            {"version": 2, "updatedAt": NOW, "updatedBy": HOST},
        ])
    );

    let rollback = format!("{TOOL}/rollback");
    let (status, refused) = call(&app, "POST", &rollback, json!({"version": 9})).await;
    assert_eq!(status, StatusCode::NOT_FOUND, "{refused}");
    assert_eq!(refused["code"], "not_found");
    let (status, saved) = call(&app, "POST", &rollback, json!({"version": 1})).await;
    assert_eq!(status, StatusCode::OK, "{saved}");
    assert_eq!(saved, json!({"name": "openIssues", "version": 3}));
    let (status, info) = call(&app, "GET", TOOL, Value::Null).await;
    assert_eq!(status, StatusCode::OK, "{info}");
    assert_eq!(info["source"], original);
    assert_eq!(info["revisions"][2]["version"], 3);
}

#[tokio::test]
async fn tools_check_authorization_before_parsing_the_request() {
    let (state, _dir) = state().await;
    let app = router(state);
    let outsider = machine_token(KEY, "phone").unwrap();
    let admin = admin_token(KEY).unwrap();
    for (method, path) in [
        ("GET", "/v1/tools"),
        ("GET", TOOL),
        ("PUT", TOOL),
        ("POST", "/v1/tools/openIssues/run"),
        ("POST", "/v1/tools/openIssues/rollback"),
    ] {
        for token in [None, Some(admin.as_str()), Some("invalid")] {
            let (status, body) = request(&app, method, path, Value::Null, token).await;
            assert_eq!(status, StatusCode::UNAUTHORIZED, "{body}");
            assert_eq!(body["code"], "unauthorized");
        }
        let (status, body) = request(&app, method, path, Value::Null, Some(&outsider)).await;
        assert_eq!(status, StatusCode::FORBIDDEN, "{body}");
        assert_eq!(body["code"], "forbidden");
    }
}

#[tokio::test]
async fn tools_reject_invalid_names_and_ungranted_run_scopes() {
    let (state, _dir) = state().await;
    let app = router(state);
    let data = draft("export default () => null;");
    let (status, error) = call(&app, "PUT", "/v1/tools/anotherTool", data.clone()).await;
    assert_eq!(status, StatusCode::BAD_REQUEST, "{error}");
    assert_eq!(error["code"], "invalid");
    let (status, body) = call(&app, "PUT", TOOL, data).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let peer = machine_token(KEY, "peer").unwrap();
    let (status, body) = request(
        &app,
        "POST",
        "/v1/tools/openIssues/run",
        json!({"args": null}),
        Some(&peer),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN, "{body}");
    assert_eq!(body["code"], "forbidden");
    assert!(body["error"].as_str().unwrap().contains("proxy:issues"));
}

#[tokio::test]
async fn tools_sdk_calls_the_worker_over_http() {
    let (state, _replica) = state().await;
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let server = tokio::spawn(async move { axum::serve(listener, router(state)).await.unwrap() });

    let script_dir = tempfile::tempdir().unwrap();
    super::write_sdk(script_dir.path()).await.unwrap();
    tokio::fs::write(
        script_dir.path().join("client.ts"),
        r#"
            import { prism } from "@prism/sdk";
            import { deepStrictEqual, match } from "node:assert";

            const name = "echoArgs";
            const source = "export default (arg: unknown) => arg";
            const description = "Echo the JSON arguments";
            deepStrictEqual(await prism.tools.save({ name, description, source }), { name, version: 1 });
            deepStrictEqual((await prism.tools.search("echo", { limit: 1 })).map(hit => hit.name), [name]);
            deepStrictEqual((await prism.tools.info(name)).source, source);
            const { runId, result } = await prism.tools.run(name, [42, null]);
            match(runId, /^[0-9a-f]{32}$/);
            deepStrictEqual(result, [42, null]);
        "#,
    )
    .await
    .unwrap();
    let output = tokio::process::Command::new("bun")
        .args(["run", "--no-install", "--no-env-file", "./client.ts"])
        .current_dir(script_dir.path())
        .env("PRISM_URL", url)
        .env("PRISM_TOKEN", machine_token(KEY, HOST).unwrap())
        .output()
        .await
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    server.abort();
}

#[test]
fn tools_track_proxy_writes_only_while_the_run_is_active() {
    use crate::run_records::{RunStatus, RunTracker};
    use axum::http::Method;
    use std::sync::Mutex;

    let run = super::ActiveRun {
        token: String::new(),
        scopes: Vec::new(),
        tracker: Mutex::new(Some(RunTracker::start("tool", "echoArgs", "runner"))),
    };
    assert!(run.begin_proxy_request(&Method::GET));
    assert!(run.begin_proxy_request(&Method::POST));
    let record = run
        .tracker
        .lock()
        .unwrap()
        .take()
        .unwrap()
        .finish_with_error("error");
    assert_eq!(record.external_write_count, 1);
    assert_eq!(record.status, RunStatus::FailedAfterSideEffect);
    assert!(!run.begin_proxy_request(&Method::POST));
}

async fn audit_receiver() -> (
    String,
    mpsc::UnboundedReceiver<Value>,
    tokio::task::JoinHandle<()>,
) {
    let (send, receive) = mpsc::unbounded_channel();
    let app = Router::new().route(
        "/",
        post(move |body: String| async move {
            send.send(serde_json::from_str::<Value>(&body).unwrap())
                .unwrap();
        }),
    );
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    (url, receive, server)
}

#[tokio::test]
async fn tools_execute_in_bun_with_a_scoped_sdk_and_record_the_outcome() {
    let (state, _dir) = state().await;
    let (log_url, mut rows, log_server) = audit_receiver().await;
    let mut config = (*state.cfg).clone();
    config.run_records_url = log_url;
    let app = router(state.with_config(Arc::new(config)));
    let source = r#"
        import { prism, PrismError } from "@prism/sdk";

        export default async (args: unknown) => {
            const denied = async (integration: string) => {
                try {
                    await prism.fetch(integration, "https://outside.example");
                } catch (error) {
                    if (error instanceof PrismError) return [error.status, error.code];
                    throw error;
                }
            };
            const { PRISM_URL, PRISM_TOKEN, PRISM_EVENT_KEY, PRISM_PROXY_TOKEN } = Bun.env;
            const publicApi = await fetch(PRISM_URL + "/v1/tools", {
                headers: { authorization: `Bearer ${PRISM_TOKEN}` },
            });
            console.log("script output is separate from the JSON result");
            return {
                args,
                scoped: PRISM_TOKEN?.length === 64 && PRISM_URL?.startsWith("http://127.0.0.1:"),
                inherited: Boolean(PRISM_EVENT_KEY || PRISM_PROXY_TOKEN),
                allowed: await denied("issues"),
                undeclared: await denied("other"),
                publicApi: publicApi.status,
            };
        };
    "#;
    let (status, body) = call(&app, "PUT", TOOL, draft(source)).await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let args = json!({"repo": "me/app", "numbers": [1, null]});
    let path = "/v1/tools/openIssues/run";
    let (status, run) = call(&app, "POST", path, json!({"args": args})).await;
    assert_eq!(status, StatusCode::OK, "{run}");
    assert_eq!(
        run["result"],
        json!({
            "args": args,
            "scoped": true,
            "inherited": false,
            "allowed": [403, "host_denied"],
            "undeclared": [403, "forbidden"],
            "publicApi": 404,
        })
    );
    assert_eq!(run["runId"].as_str().unwrap().len(), 32);

    let (status, body) = call(
        &app,
        "PUT",
        TOOL,
        draft("export default () => { throw Error('boom'); };"),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{body}");
    let (status, failure) = call(&app, "POST", path, json!({"args": null})).await;
    assert_eq!(status, StatusCode::INTERNAL_SERVER_ERROR, "{failure}");
    assert_eq!(failure["code"], "tool_failed");
    assert_ne!(failure["runId"], run["runId"]);

    let mut observed = Vec::new();
    for _ in 0..4 {
        observed.push(
            tokio::time::timeout(Duration::from_secs(5), rows.recv())
                .await
                .unwrap()
                .unwrap(),
        );
    }
    for (id, status) in [
        (&run["runId"], "running"),
        (&run["runId"], "succeeded"),
        (&failure["runId"], "running"),
        (&failure["runId"], "failed"),
    ] {
        assert!(
            observed.iter().any(|row| row["run_id"] == *id
                && row["status"] == status
                && row["kind"] == "tool"
                && row["name"] == "openIssues"
                && row["host"] == "runner"
                && row["external_write_count"] == 0),
            "{observed:?}"
        );
    }
    log_server.abort();
}
