//! The agents' shared memory over HTTP (rocky-prism/src/memories.rs): what
//! one agent learned that the next should know, on any machine, in any
//! harness or thread. Only the dev hosts (`publish.machines`) may read or
//! change it, with their machine token: it is the owner's.
//!
//! - `GET /v1/memories[?q=…]`: the memories holding all of `q`'s words in
//!   their key, content or tags (all of them without `q`).
//! - `GET /v1/memories/{key}`: one memory.
//! - `PUT /v1/memories/{key}` `{content, tags?, expectedVersion?,
//!   sourceAgent?}`: writes it, verify-first. `expectedVersion` is the
//!   version the agent read and checked; without it the memory must not
//!   exist yet. A mismatch answers `409` with the current memory, which the
//!   agent verifies before writing again.
//! - `DELETE /v1/memories/{key}[?expectedVersion=N]`: deletes it (`409`
//!   when it is no longer at `N`).

use crate::http::{AppState, require_machine_token};
use axum::{
    Json,
    body::Bytes,
    extract::{Path, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
};
use rocky_prism::{MemoryRow, PrismError, retry_unavailable};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;

fn refuse(status: StatusCode, code: &str, msg: impl Into<String>) -> Response {
    (status, Json(json!({"error": msg.into(), "code": code}))).into_response()
}

fn memory_json(m: &MemoryRow) -> Value {
    json!({
        "key": m.key,
        "content": m.content,
        "tags": m.tags,
        "version": m.version,
        "verifiedAt": m.verified_at,
        "updatedAt": m.updated_at,
        "sourceAgent": m.source_agent,
    })
}

fn storage_response(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => refuse(StatusCode::BAD_REQUEST, "invalid", m),
        PrismError::Conflict(m) => refuse(StatusCode::CONFLICT, "conflict", m),
        PrismError::NotFound => refuse(StatusCode::NOT_FOUND, "not_found", "no such memory"),
        other => {
            eprintln!("prism-worker: memory storage failed: {other}");
            refuse(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "try again")
        }
    }
}

/// A `409` with the memory as it is now, so the agent can verify it.
async fn conflict(state: &AppState, key: &str, msg: String) -> Response {
    let current = state.client.get_memory(key).await.ok().flatten();
    (
        StatusCode::CONFLICT,
        Json(json!({
            "error": msg,
            "code": "conflict",
            "current": current.as_ref().map(memory_json),
        })),
    )
        .into_response()
}

/// The calling dev host, or why not.
#[allow(clippy::result_large_err)]
fn dev_host(state: &AppState, headers: &HeaderMap) -> Result<String, Response> {
    let machine = require_machine_token(state, headers)?;
    if !state.cfg.publish.machines.contains_key(&machine) {
        return Err(refuse(
            StatusCode::FORBIDDEN,
            "forbidden",
            format!(
                "{machine} may not use the owner's memory: only the dev hosts (publish.machines) may"
            ),
        ));
    }
    Ok(machine)
}

/// Who wrote it: the machine, then the agent it names.
fn source(machine: &str, agent: Option<&str>) -> String {
    match agent.map(str::trim).filter(|a| !a.is_empty()) {
        Some(a) => format!("{machine}/{a}"),
        None => machine.to_owned(),
    }
}

pub async fn list_memories(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<HashMap<String, String>>,
) -> Response {
    if let Err(r) = dev_host(&state, &headers) {
        return r;
    }
    let query = q.get("q").map(String::as_str).unwrap_or("");
    match state.client.search_memories(query).await {
        Ok(found) => Json(json!({"memories": found.iter().map(memory_json).collect::<Vec<_>>()}))
            .into_response(),
        Err(e) => storage_response(e),
    }
}

pub async fn get_memory(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
) -> Response {
    if let Err(r) = dev_host(&state, &headers) {
        return r;
    }
    match state.client.get_memory(&key).await {
        Ok(Some(m)) => Json(json!({"memory": memory_json(&m)})).into_response(),
        Ok(None) => storage_response(PrismError::NotFound),
        Err(e) => storage_response(e),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct PutMemory {
    content: String,
    #[serde(default)]
    tags: Vec<String>,
    #[serde(default)]
    expected_version: Option<i64>,
    #[serde(default)]
    source_agent: Option<String>,
}

pub async fn put_memory(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
    body: Bytes,
) -> Response {
    let machine = match dev_host(&state, &headers) {
        Ok(m) => m,
        Err(r) => return r,
    };
    let req: PutMemory = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => {
            return refuse(
                StatusCode::BAD_REQUEST,
                "invalid",
                format!("invalid JSON: {e}"),
            );
        }
    };
    let by = source(&machine, req.source_agent.as_deref());
    let now = (state.now_fn)();
    let client = &state.client;
    let written = retry_unavailable(|| {
        client.upsert_memory(
            &key,
            &req.content,
            &req.tags,
            req.expected_version,
            &by,
            now,
        )
    })
    .await;
    match written {
        Ok(m) => {
            let status = if req.expected_version.unwrap_or(0) == 0 {
                StatusCode::CREATED
            } else {
                StatusCode::OK
            };
            (status, Json(json!({"memory": memory_json(&m)}))).into_response()
        }
        Err(PrismError::Conflict(msg)) => conflict(&state, &key, msg).await,
        Err(e) => storage_response(e),
    }
}

pub async fn delete_memory(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
    Query(q): Query<HashMap<String, String>>,
) -> Response {
    let machine = match dev_host(&state, &headers) {
        Ok(m) => m,
        Err(r) => return r,
    };
    let expected = match q.get("expectedVersion").map(|v| v.parse::<i64>()) {
        None => None,
        Some(Ok(v)) => Some(v),
        Some(Err(_)) => {
            return refuse(
                StatusCode::BAD_REQUEST,
                "invalid",
                "expectedVersion must be a number",
            );
        }
    };
    let by = source(
        &machine,
        headers.get("x-prism-agent").and_then(|v| v.to_str().ok()),
    );
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| client.delete_memory(&key, expected, &by, now)).await {
        Ok(_) => StatusCode::NO_CONTENT.into_response(),
        Err(PrismError::Conflict(msg)) => conflict(&state, &key, msg).await,
        Err(e) => storage_response(e),
    }
}

#[cfg(test)]
mod tests {
    use crate::auth::machine_token;
    use crate::config::Config;
    use crate::http::AppState;
    use axum::Router;
    use axum::body::Body;
    use axum::http::{Request, StatusCode};
    use http_body_util::BodyExt;
    use rocky_prism::PrismClient;
    use serde_json::{Value, json};
    use std::sync::Arc;
    use tower::ServiceExt;

    const NOW: i64 = 1_800_000_000;
    const KEY: &[u8] = b"test-event-key-0123456789abcdef0123456789";

    async fn app() -> (Router, tempfile::TempDir) {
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
        let mut state = AppState::new(client, Some(KEY.to_vec()));
        state.cfg = Arc::new(cfg);
        state.now_fn = Arc::new(|| NOW);
        (crate::http::router(state), dir)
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

    #[tokio::test]
    async fn only_dev_hosts_with_their_token() {
        let (app, _dir) = app().await;
        let (s, _) = call(&app, "GET", "/v1/memories", None, None).await;
        assert_eq!(s, StatusCode::UNAUTHORIZED);
        let (s, b) = call(&app, "GET", "/v1/memories", Some("some-server"), None).await;
        assert_eq!(s, StatusCode::FORBIDDEN, "{b}");
        let (s, _) = call(
            &app,
            "PUT",
            "/v1/memories/k",
            Some("some-server"),
            Some(json!({"content": "x"})),
        )
        .await;
        assert_eq!(s, StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn search_verify_first_update_and_delete() {
        let (app, _dir) = app().await;
        let mm = Some("david-mm");
        let server = Some("david-server");

        // Create two memories.
        let (s, b) = call(
            &app,
            "PUT",
            "/v1/memories/host.david-mm",
            mm,
            Some(json!({"content": "The GPU is an M4 Max", "tags": ["Hardware"], "sourceAgent": "claude:t1"})),
        )
        .await;
        assert_eq!(s, StatusCode::CREATED, "{b}");
        assert_eq!(b["memory"]["version"], 1);
        assert_eq!(b["memory"]["tags"], json!(["hardware"]));
        assert_eq!(b["memory"]["sourceAgent"], "david-mm/claude:t1");
        assert_eq!(b["memory"]["verifiedAt"], NOW);
        let (s, _) = call(
            &app,
            "PUT",
            "/v1/memories/prefs.editor",
            server,
            Some(json!({"content": "The owner edits in Zed"})),
        )
        .await;
        assert_eq!(s, StatusCode::CREATED);

        // Search.
        let (s, b) = call(&app, "GET", "/v1/memories?q=gpu%20max", server, None).await;
        assert_eq!(s, StatusCode::OK);
        let keys: Vec<&str> = b["memories"]
            .as_array()
            .unwrap()
            .iter()
            .map(|m| m["key"].as_str().unwrap())
            .collect();
        assert_eq!(keys, ["host.david-mm"]);
        let (_, b) = call(&app, "GET", "/v1/memories", server, None).await;
        assert_eq!(b["memories"].as_array().unwrap().len(), 2);

        // A blind overwrite is refused with the current memory to verify.
        let (s, b) = call(
            &app,
            "PUT",
            "/v1/memories/host.david-mm",
            server,
            Some(json!({"content": "blind"})),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT, "{b}");
        assert_eq!(b["code"], "conflict");
        assert_eq!(b["current"]["version"], 1);
        assert_eq!(b["current"]["content"], "The GPU is an M4 Max");
        // So is a stale version.
        let (s, b) = call(
            &app,
            "PUT",
            "/v1/memories/host.david-mm",
            server,
            Some(json!({"content": "stale", "expectedVersion": 7})),
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);
        assert_eq!(b["current"]["version"], 1);

        // Read, verify, then write with the version read.
        let (s, b) = call(&app, "GET", "/v1/memories/host.david-mm", server, None).await;
        assert_eq!(s, StatusCode::OK);
        let version = b["memory"]["version"].as_i64().unwrap();
        let (s, b) = call(
            &app,
            "PUT",
            "/v1/memories/host.david-mm",
            server,
            Some(json!({"content": "The GPU is an M4 Max, 40 cores", "tags": ["hardware"], "expectedVersion": version})),
        )
        .await;
        assert_eq!(s, StatusCode::OK, "{b}");
        assert_eq!(b["memory"]["version"], 2);
        assert_eq!(b["memory"]["sourceAgent"], "david-server");

        // Bad input.
        let (s, _) = call(
            &app,
            "PUT",
            "/v1/memories/k",
            mm,
            Some(json!({"content": "x", "tags": ["two words"]})),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST);
        let (s, _) = call(
            &app,
            "PUT",
            "/v1/memories/k",
            mm,
            Some(json!({"text": "x"})),
        )
        .await;
        assert_eq!(s, StatusCode::BAD_REQUEST);

        // Delete: a stale version is refused, then it goes.
        let (s, b) = call(
            &app,
            "DELETE",
            "/v1/memories/host.david-mm?expectedVersion=1",
            mm,
            None,
        )
        .await;
        assert_eq!(s, StatusCode::CONFLICT);
        assert_eq!(b["current"]["version"], 2);
        let (s, _) = call(
            &app,
            "DELETE",
            "/v1/memories/host.david-mm?expectedVersion=2",
            mm,
            None,
        )
        .await;
        assert_eq!(s, StatusCode::NO_CONTENT);
        let (s, b) = call(&app, "GET", "/v1/memories/host.david-mm", mm, None).await;
        assert_eq!(
            (s, b["code"].as_str()),
            (StatusCode::NOT_FOUND, Some("not_found"))
        );
        let (s, _) = call(&app, "DELETE", "/v1/memories/host.david-mm", mm, None).await;
        assert_eq!(s, StatusCode::NOT_FOUND);
        let (_, b) = call(&app, "GET", "/v1/memories?q=gpu", mm, None).await;
        assert_eq!(b["memories"], json!([]));
    }
}
