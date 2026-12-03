//! Automation Layer runner and HTTP API (`worker/src/automations.rs`).
//!
//! `AutomationManager` runs background Bun/TypeScript scripts on `prism host`,
//! injecting `PRISM_URL` and a scoped `PRISM_TOKEN` so scripts can use
//! `@prism/sdk`. Each automation may also expose optional [`MicroAppCard`]
//! metadata (`title`, `subtitle`, `url`, `status`) so Prism clients can list
//! all automations with their micro-app cards.
//!
//! Routes (authenticated via dev-host machine token):
//! - `GET /v1/automations` — list all automations with micro-app cards and live status
//! - `GET /v1/automations/{id}` — get one automation
//! - `PUT /v1/automations` — create or update an automation
//! - `PUT /v1/automations/{id}` — create or update an automation by path id
//! - `DELETE /v1/automations/{id}` — stop (if running) and delete an automation
//! - `POST /v1/automations/{id}/start` — start the automation script
//! - `POST /v1/automations/{id}/stop` — stop the automation script

use crate::auth::machine_token;
use crate::authorize::MachineIdentity;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::{
    AUTOMATION_ERROR, AUTOMATION_RUNNING, AUTOMATION_STOPPED, AutomationRow, MicroAppCard,
    PrismError, UpsertAutomation, retry_unavailable,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::path::PathBuf;
use std::process::{Child, Command};
use std::sync::{Arc, Mutex};

struct RunningAutomation {
    child: Child,
    #[allow(dead_code)]
    started_at: i64,
    #[allow(dead_code)]
    script_path: PathBuf,
}

impl Drop for RunningAutomation {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

/// Manages running background Bun/TS automation scripts on `prism host`.
pub struct AutomationManager {
    data_dir: PathBuf,
    prism_url: String,
    runtime_bin: String,
    runtime_args: Vec<String>,
    running: Arc<Mutex<HashMap<String, RunningAutomation>>>,
}

impl AutomationManager {
    pub fn new(data_dir: PathBuf, prism_url: impl Into<String>) -> Self {
        Self {
            data_dir,
            prism_url: prism_url.into(),
            runtime_bin: "bun".into(),
            runtime_args: vec!["run".into()],
            running: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    /// Overrides the script runner binary and leading args (used in tests).
    pub fn with_runtime(
        mut self,
        bin: impl Into<String>,
        args: impl IntoIterator<Item = impl Into<String>>,
    ) -> Self {
        self.runtime_bin = bin.into();
        self.runtime_args = args.into_iter().map(Into::into).collect();
        self
    }

    /// Derives a scoped token for an automation script from the host's event key.
    pub fn scoped_token(event_key: Option<&[u8]>, automation_id: &str) -> Option<String> {
        event_key.and_then(|key| machine_token(key, &format!("automation:{automation_id}")).ok())
    }

    /// Writes the automation's TypeScript source to disk and spawns it with
    /// `PRISM_URL`, `PRISM_AUTOMATION_ID`, and (when available) `PRISM_TOKEN`.
    pub fn start(
        &self,
        automation: &AutomationRow,
        scoped_token: Option<&str>,
        now: i64,
    ) -> Result<(), String> {
        self.stop(&automation.id);

        let dir = self.data_dir.join("automations");
        std::fs::create_dir_all(&dir)
            .map_err(|e| format!("failed to create automations dir: {e}"))?;
        let script_path = dir.join(format!("{}.ts", automation.id));
        std::fs::write(&script_path, &automation.source)
            .map_err(|e| format!("failed to write automation script: {e}"))?;

        let mut cmd = Command::new(&self.runtime_bin);
        for arg in &self.runtime_args {
            cmd.arg(arg);
        }
        cmd.arg(&script_path)
            .env("PRISM_URL", &self.prism_url)
            .env("PRISM_AUTOMATION_ID", &automation.id);
        if let Some(tok) = scoped_token {
            cmd.env("PRISM_TOKEN", tok);
        }

        let child = cmd
            .spawn()
            .map_err(|e| format!("failed to spawn {}: {e}", self.runtime_bin))?;

        let mut guard = self.running.lock().unwrap_or_else(|e| e.into_inner());
        guard.insert(
            automation.id.clone(),
            RunningAutomation {
                child,
                started_at: now,
                script_path,
            },
        );
        Ok(())
    }

    /// Stops a running automation if present. Returns `true` if it was running.
    pub fn stop(&self, id: &str) -> bool {
        let mut guard = self.running.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(mut entry) = guard.remove(id) {
            let _ = entry.child.kill();
            let _ = entry.child.wait();
            true
        } else {
            false
        }
    }

    /// Returns whether `id` has a live child process on this host, pruning
    /// exited processes.
    pub fn is_running(&self, id: &str) -> bool {
        let mut guard = self.running.lock().unwrap_or_else(|e| e.into_inner());
        let Some(entry) = guard.get_mut(id) else {
            return false;
        };
        match entry.child.try_wait() {
            Ok(None) => true,
            _ => {
                guard.remove(id);
                false
            }
        }
    }

    /// Returns the IDs of all currently running automations on this host.
    pub fn running_ids(&self) -> Vec<String> {
        let mut guard = self.running.lock().unwrap_or_else(|e| e.into_inner());
        guard.retain(|_, entry| matches!(entry.child.try_wait(), Ok(None)));
        let mut ids: Vec<String> = guard.keys().cloned().collect();
        ids.sort();
        ids
    }
}

fn refuse(status: StatusCode, code: &str, msg: impl Into<String>) -> Response {
    (status, Json(json!({"error": msg.into(), "code": code}))).into_response()
}

fn storage_response(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => refuse(StatusCode::BAD_REQUEST, "invalid", m),
        PrismError::Conflict(m) => refuse(StatusCode::CONFLICT, "conflict", m),
        PrismError::NotFound => refuse(StatusCode::NOT_FOUND, "not_found", "no such automation"),
        other => {
            eprintln!("prism-worker: automation storage failed: {other}");
            refuse(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "try again")
        }
    }
}

fn automation_json(row: &AutomationRow, running: bool) -> Value {
    let micro_app = row.micro_app().map(|mut card| {
        if card.status.is_empty() {
            card.status = if running {
                AUTOMATION_RUNNING.to_owned()
            } else {
                row.status.clone()
            };
        }
        card
    });
    json!({
        "id": row.id,
        "name": row.name,
        "description": row.description,
        "source": row.source,
        "triggerKind": row.trigger_kind,
        "intervalSecs": row.interval_secs,
        "microApp": micro_app,
        "enabled": row.enabled,
        "host": row.host,
        "status": if running { AUTOMATION_RUNNING } else { row.status.as_str() },
        "running": running,
        "lastError": row.last_error,
        "updatedAt": row.updated_at,
    })
}

pub(crate) async fn list_automations(State(state): State<AppState>) -> Response {
    match state.client.list_automations().await {
        Ok(rows) => {
            let items: Vec<Value> = rows
                .iter()
                .map(|row| {
                    let running = state.automations.is_running(&row.id);
                    automation_json(row, running)
                })
                .collect();
            Json(json!({"automations": items})).into_response()
        }
        Err(e) => storage_response(e),
    }
}

pub(crate) async fn get_automation(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    match state.client.get_automation(&id).await {
        Ok(Some(row)) => {
            let running = state.automations.is_running(&row.id);
            Json(json!({"automation": automation_json(&row, running)})).into_response()
        }
        Ok(None) => storage_response(PrismError::NotFound),
        Err(e) => storage_response(e),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct PutAutomationBody {
    #[serde(default)]
    id: String,
    name: String,
    #[serde(default)]
    description: String,
    #[serde(default)]
    source: String,
    #[serde(default)]
    trigger_kind: String,
    #[serde(default)]
    interval_secs: i64,
    #[serde(default)]
    micro_app: Option<MicroAppCard>,
    #[serde(default = "default_true")]
    enabled: bool,
    #[serde(default)]
    host: String,
}

fn default_true() -> bool {
    true
}

async fn do_upsert(
    state: &AppState,
    machine: String,
    path_id: Option<String>,
    body: Bytes,
) -> Response {
    let req: PutAutomationBody = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => {
            return refuse(
                StatusCode::BAD_REQUEST,
                "invalid",
                format!("invalid JSON: {e}"),
            );
        }
    };
    let id = path_id.unwrap_or(req.id);
    let host = if req.host.trim().is_empty() {
        machine
    } else {
        req.host
    };
    let input = UpsertAutomation {
        id,
        name: req.name,
        description: req.description,
        source: req.source,
        trigger_kind: req.trigger_kind,
        interval_secs: req.interval_secs,
        micro_app: req.micro_app,
        enabled: req.enabled,
        host,
    };
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| client.upsert_automation(&input, now)).await {
        Ok(row) => {
            let running = state.automations.is_running(&row.id);
            (
                StatusCode::OK,
                Json(json!({"automation": automation_json(&row, running)})),
            )
                .into_response()
        }
        Err(e) => storage_response(e),
    }
}

pub(crate) async fn upsert_automation(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    do_upsert(&state, machine, None, body).await
}

pub(crate) async fn put_automation(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(id): Path<String>,
    body: Bytes,
) -> Response {
    do_upsert(&state, machine, Some(id), body).await
}

pub(crate) async fn delete_automation(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    state.automations.stop(&id);
    let client = &state.client;
    match retry_unavailable(|| client.delete_automation(&id)).await {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => storage_response(PrismError::NotFound),
        Err(e) => storage_response(e),
    }
}

pub(crate) async fn start_automation(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    let row = match state.client.get_automation(&id).await {
        Ok(Some(r)) => r,
        Ok(None) => return storage_response(PrismError::NotFound),
        Err(e) => return storage_response(e),
    };
    let now = (state.now_fn)();
    let token = AutomationManager::scoped_token(state.event_key.as_deref(), &row.id);
    match state.automations.start(&row, token.as_deref(), now) {
        Ok(()) => {
            let client = &state.client;
            match retry_unavailable(|| {
                client.set_automation_status(&row.id, AUTOMATION_RUNNING, "", now)
            })
            .await
            {
                Ok(updated) => {
                    Json(json!({"automation": automation_json(&updated, true)})).into_response()
                }
                Err(e) => storage_response(e),
            }
        }
        Err(err) => {
            let client = &state.client;
            let _ = retry_unavailable(|| {
                client.set_automation_status(&row.id, AUTOMATION_ERROR, &err, now)
            })
            .await;
            refuse(StatusCode::INTERNAL_SERVER_ERROR, "start_failed", err)
        }
    }
}

pub(crate) async fn stop_automation(State(state): State<AppState>, Path(id): Path<String>) -> Response {
    let _was_running = state.automations.stop(&id);
    let now = (state.now_fn)();
    let client = &state.client;
    match retry_unavailable(|| client.set_automation_status(&id, AUTOMATION_STOPPED, "", now)).await
    {
        Ok(updated) => {
            Json(json!({"automation": automation_json(&updated, false)})).into_response()
        }
        Err(e) => storage_response(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use crate::config::Config;
    use crate::http::{AppState, router};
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

    async fn app_with_runtime(bin: &str, args: &[&str]) -> (Router, tempfile::TempDir) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let cfg = Config::parse(r#"{"publish": {"machines": {"david-mb": "100.123.145.13"}}}"#)
            .expect("config");
        let mut state = AppState::new(client, Some(KEY.to_vec()));
        state.cfg = Arc::new(cfg);
        state.now_fn = Arc::new(|| NOW);
        state.automations = Arc::new(
            AutomationManager::new(dir.path().to_path_buf(), "http://127.0.0.1:7412")
                .with_runtime(bin, args.iter().copied()),
        );
        (router(state), dir)
    }

    async fn send(app: &Router, req: Request<Body>) -> (StatusCode, Value) {
        let resp = app.clone().oneshot(req).await.expect("response");
        let status = resp.status();
        let bytes = resp.into_body().collect().await.unwrap().to_bytes();
        let body = if bytes.is_empty() {
            Value::Null
        } else {
            serde_json::from_slice(&bytes).unwrap_or(Value::Null)
        };
        (status, body)
    }

    #[tokio::test]
    async fn requires_dev_host_auth() {
        let (app, _dir) = app_with_runtime("bun", &["run"]).await;
        let (status, _) = send(
            &app,
            Request::builder()
                .uri("/v1/automations")
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::UNAUTHORIZED);

        let outsider = machine_token(KEY, "other-host").unwrap();
        let (status, _) = send(
            &app,
            Request::builder()
                .uri("/v1/automations")
                .header("authorization", format!("Bearer {outsider}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::FORBIDDEN);
    }

    #[tokio::test]
    async fn crud_and_start_stop_routes() {
        // Use `/bin/sh -c 'sleep 30'` style? Passing script path as $0 works with `sh -c 'sleep 30'`.
        let (app, _dir) = app_with_runtime("/bin/sh", &["-c", "sleep 30"]).await;
        let token = machine_token(KEY, "david-mb").unwrap();

        // Upsert via PUT /v1/automations
        let payload = json!({
            "id": "status-card",
            "name": "Status Card",
            "description": "Exposes a micro-app status card",
            "source": "console.log(process.env.PRISM_URL);",
            "triggerKind": "daemon",
            "microApp": {
                "title": "Cluster Status",
                "subtitle": "Live health",
                "url": "https://status.quickme.at",
                "status": ""
            },
            "enabled": true
        });
        let (status, body) = send(
            &app,
            Request::builder()
                .method("PUT")
                .uri("/v1/automations")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::from(payload.to_string()))
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["automation"]["id"], "status-card");
        assert_eq!(body["automation"]["microApp"]["title"], "Cluster Status");
        assert_eq!(body["automation"]["status"], "stopped");

        // List via GET /v1/automations
        let (status, body) = send(
            &app,
            Request::builder()
                .uri("/v1/automations")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["automations"].as_array().unwrap().len(), 1);
        assert_eq!(
            body["automations"][0]["microApp"]["url"],
            "https://status.quickme.at"
        );

        // Start via POST /v1/automations/{id}/start
        let (status, body) = send(
            &app,
            Request::builder()
                .method("POST")
                .uri("/v1/automations/status-card/start")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["automation"]["status"], "running");
        assert_eq!(body["automation"]["running"], true);
        assert_eq!(body["automation"]["microApp"]["status"], "running");

        // Stop via POST /v1/automations/{id}/stop
        let (status, body) = send(
            &app,
            Request::builder()
                .method("POST")
                .uri("/v1/automations/status-card/stop")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["automation"]["status"], "stopped");
        assert_eq!(body["automation"]["running"], false);

        // Delete via DELETE /v1/automations/{id}
        let (status, _) = send(
            &app,
            Request::builder()
                .method("DELETE")
                .uri("/v1/automations/status-card")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::NO_CONTENT);

        // Deleted item is gone
        let (status, _) = send(
            &app,
            Request::builder()
                .uri("/v1/automations/status-card")
                .header("authorization", format!("Bearer {token}"))
                .body(Body::empty())
                .unwrap(),
        )
        .await;
        assert_eq!(status, StatusCode::NOT_FOUND);
    }
}
