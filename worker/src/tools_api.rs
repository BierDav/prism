//! HTTP bridge from the Prism SDK to saved tools in Rocky and Bun.

use crate::admin::{error, unavailable};
use crate::authorize::{HttpRoutes, MachineIdentity, SurfacePermission, allows_tool_scope};
use crate::http::AppState;
use crate::run_records::RunTracker;
use axum::{
    Extension, Json,
    extract::{
        DefaultBodyLimit, Path, Query, State, rejection::JsonRejection, rejection::QueryRejection,
    },
    http::{Method, StatusCode},
    response::{IntoResponse, Response},
    routing::post,
};
use rocky_prism::{PrismError, SavedTool, SavedToolDraft, is_valid_tool_name, retry_unavailable};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::io;
use std::path::Path as FsPath;
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::{fs, io::AsyncReadExt, net::TcpListener, process::Command, sync::oneshot};

const MAX_HITS: usize = 100;
const DEFAULT_SIGNATURE: &str = "(args: unknown) => Promise<unknown>";
const RUN_TIMEOUT: Duration = Duration::from_secs(25);
const MAX_RESULT_BYTES: u64 = 2 << 20;

#[derive(Deserialize)]
pub(crate) struct Search {
    #[serde(default)]
    q: String,
    limit: Option<usize>,
}

#[derive(Serialize)]
struct ToolSummary<'a> {
    name: &'a str,
    version: i64,
    description: &'a str,
    tags: &'a [String],
    signature: &'a str,
}

impl<'a> From<&'a SavedTool> for ToolSummary<'a> {
    fn from(tool: &'a SavedTool) -> Self {
        Self {
            name: &tool.name,
            version: tool.version,
            description: &tool.description,
            tags: &tool.tags,
            signature: &tool.signature,
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Revision<'a> {
    version: i64,
    updated_at: i64,
    updated_by: &'a str,
}

#[derive(Serialize)]
struct ToolInfo<'a> {
    #[serde(flatten)]
    head: &'a SavedTool,
    revisions: Vec<Revision<'a>>,
}

fn storage_error(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(message) => error(StatusCode::BAD_REQUEST, message, "invalid"),
        PrismError::Conflict(message) => error(StatusCode::CONFLICT, message, "conflict"),
        PrismError::NotFound => error(
            StatusCode::NOT_FOUND,
            "No such tool or revision.",
            "not_found",
        ),
        other => unavailable("saved tool storage", other),
    }
}

#[allow(clippy::result_large_err)]
fn json_body<T>(body: Result<Json<T>, JsonRejection>) -> Result<T, Response> {
    body.map(|Json(body)| body).map_err(|err| {
        let status = match err.status() {
            StatusCode::UNPROCESSABLE_ENTITY => StatusCode::BAD_REQUEST,
            status => status,
        };
        error(status, err.body_text(), "invalid")
    })
}

pub(crate) async fn search(
    State(state): State<AppState>,
    query: Result<Query<Search>, QueryRejection>,
) -> Response {
    let Query(query) = match query {
        Ok(query) => query,
        Err(err) => return error(StatusCode::BAD_REQUEST, err.body_text(), "invalid"),
    };
    match state.client.search_saved_tools(&query.q).await {
        Ok(found) => {
            let limit = query.limit.unwrap_or(MAX_HITS).min(MAX_HITS);
            let tools: Vec<_> = found.iter().take(limit).map(ToolSummary::from).collect();
            Json(json!({ "tools": tools })).into_response()
        }
        Err(err) => storage_error(err),
    }
}

async fn load(state: &AppState, name: &str) -> Result<SavedTool, PrismError> {
    state
        .client
        .get_saved_tool(name)
        .await?
        .ok_or(PrismError::NotFound)
}

pub(crate) async fn info(State(state): State<AppState>, Path(name): Path<String>) -> Response {
    let head = match load(&state, &name).await {
        Ok(tool) => tool,
        Err(err) => return storage_error(err),
    };
    let revisions = match state.client.saved_tool_revisions(&name).await {
        Ok(revisions) => revisions,
        Err(err) => return storage_error(err),
    };
    let revisions = revisions
        .iter()
        .filter(|rev| rev.version <= head.version)
        .map(|rev| Revision {
            version: rev.version,
            updated_at: rev.updated_at,
            updated_by: &rev.updated_by,
        })
        .collect();
    Json(ToolInfo {
        head: &head,
        revisions,
    })
    .into_response()
}

#[derive(Deserialize)]
pub(crate) struct Save {
    name: String,
    description: String,
    source: String,
    #[serde(default)]
    scopes: Vec<String>,
    #[serde(default)]
    tags: Vec<String>,
    signature: Option<String>,
}

pub(crate) async fn save(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(name): Path<String>,
    body: Result<Json<Save>, JsonRejection>,
) -> Response {
    let req = match json_body(body) {
        Ok(req) => req,
        Err(response) => return response,
    };
    if name != req.name || !is_valid_tool_name(&name) {
        return error(
            StatusCode::BAD_REQUEST,
            "The path and body need the same valid saved tool name.",
            "invalid",
        );
    }
    if req.description.trim().is_empty()
        || req
            .tags
            .iter()
            .chain(&req.scopes)
            .any(|s| s.trim().is_empty())
    {
        return error(
            StatusCode::BAD_REQUEST,
            "Description, tags and scopes must contain non-empty strings.",
            "invalid",
        );
    }
    let draft = SavedToolDraft {
        name,
        description: req.description,
        source: req.source,
        scopes: req.scopes,
        tags: req.tags,
        signature: req
            .signature
            .unwrap_or_else(|| DEFAULT_SIGNATURE.to_owned()),
    };
    let now = (state.now_fn)();
    saved(retry_unavailable(|| state.client.save_saved_tool(&draft, &machine, now)).await)
}

#[derive(Deserialize)]
pub(crate) struct Rollback {
    version: i64,
}

pub(crate) async fn rollback(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    Path(name): Path<String>,
    body: Result<Json<Rollback>, JsonRejection>,
) -> Response {
    let req = match json_body(body) {
        Ok(req) => req,
        Err(response) => return response,
    };
    if req.version < 1 {
        return error(
            StatusCode::BAD_REQUEST,
            "Version must be positive.",
            "invalid",
        );
    }
    let now = (state.now_fn)();
    saved(
        retry_unavailable(|| {
            state
                .client
                .rollback_saved_tool(&name, req.version, &machine, now)
        })
        .await,
    )
}

fn saved(result: Result<SavedTool, PrismError>) -> Response {
    match result {
        Ok(tool) => Json(json!({ "name": tool.name, "version": tool.version })).into_response(),
        Err(err) => storage_error(err),
    }
}

#[derive(Deserialize)]
pub(crate) struct Run {
    args: Value,
}

pub(crate) async fn run(
    State(state): State<AppState>,
    Extension(machine): Extension<MachineIdentity>,
    Path(name): Path<String>,
    body: Result<Json<Run>, JsonRejection>,
) -> Response {
    let req = match json_body(body) {
        Ok(req) => req,
        Err(response) => return response,
    };
    let tool = match load(&state, &name).await {
        Ok(tool) => tool,
        Err(err) => return storage_error(err),
    };
    if let Some(scope) = tool
        .scopes
        .iter()
        .find(|scope| !allows_tool_scope(&state, &machine, scope))
    {
        return error(
            StatusCode::FORBIDDEN,
            format!("{} needs scope {scope}.", tool.name),
            "forbidden",
        );
    }

    // Finish the audit record even if the caller disconnects during execution.
    match tokio::spawn(run_tracked(state, tool, req.args)).await {
        Ok(response) => response,
        Err(err) => unavailable("saved tool task", err),
    }
}

pub(crate) struct ActiveRun {
    pub(crate) token: String,
    scopes: Vec<String>,
    tracker: Mutex<Option<RunTracker>>,
}

impl ActiveRun {
    pub(crate) fn allows_integration(&self, integration: &str) -> bool {
        self.scopes
            .iter()
            .any(|scope| scope.strip_prefix("proxy:") == Some(integration))
    }

    pub(crate) fn begin_proxy_request(&self, method: &Method) -> bool {
        let mut tracker = self.tracker.lock().expect("tool run tracker");
        let Some(tracker) = tracker.as_mut() else {
            return false;
        };
        if !method.is_safe() {
            tracker.record_external_write();
        }
        true
    }
}

#[derive(Debug, thiserror::Error)]
enum RunError {
    #[error("The Bun runner is unavailable.")]
    Io(#[from] io::Error),
    #[error("Bun exited with {0}.")]
    Exit(std::process::ExitStatus),
    #[error("The tool did not return valid JSON.")]
    InvalidResult,
    #[error("The tool result exceeds 2 MiB.")]
    ResultTooLarge,
    #[error("The tool exceeded its execution time limit.")]
    Timeout,
}

async fn run_tracked(mut state: AppState, tool: SavedTool, args: Value) -> Response {
    let mut secret = [0; 32];
    if let Err(err) = getrandom::getrandom(&mut secret) {
        return unavailable("saved tool token", err);
    }
    let tracker = RunTracker::start("tool", &tool.name, &state.node);
    let run_id = tracker.record().run_id.clone();
    let log = state.run_log.clone();
    if let Some(log) = &log {
        log.started(&tracker);
    }
    let access = Arc::new(ActiveRun {
        token: hex::encode(secret),
        scopes: tool.scopes,
        tracker: Mutex::new(Some(tracker)),
    });
    state.tool_run = Some(Arc::clone(&access));

    let result = execute(state, &access.token, &tool.source, args).await;
    let tracker = access
        .tracker
        .lock()
        .expect("tool run tracker")
        .take()
        .expect("active run");
    let record = match &result {
        Ok(_) => tracker.finish_ok(),
        Err(err) => tracker.finish_with_error(err.to_string()),
    };
    if let Some(log) = log {
        log.finished(&record);
    }
    match result {
        Ok(result) => Json(json!({ "runId": run_id, "result": result })).into_response(),
        Err(err) => {
            let (status, code) = match err {
                RunError::Io(ref io) => {
                    eprintln!("prism-worker: saved tool {run_id}: {io}");
                    (StatusCode::SERVICE_UNAVAILABLE, "unavailable")
                }
                RunError::Timeout => (StatusCode::GATEWAY_TIMEOUT, "timed_out"),
                _ => (StatusCode::INTERNAL_SERVER_ERROR, "tool_failed"),
            };
            (
                status,
                Json(json!({ "runId": run_id, "error": err.to_string(), "code": code })),
            )
                .into_response()
        }
    }
}

// Use the checked-in SDK in the temporary package, including its offline docs.
macro_rules! sdk_files {
    ($($file:literal),+ $(,)?) => {
        &[$(($file, include_str!(concat!("../../sdk/", $file)))),+]
    };
}
const SDK_FILES: &[(&str, &str)] = sdk_files![
    "package.json",
    "src/index.ts",
    "src/config.ts",
    "src/client.ts",
    "src/errors.ts",
    "src/types.ts",
    "src/docs/registry.ts",
    "src/docs/topics.ts",
    "src/docs/signatures.generated.ts",
];

async fn write_sdk(dir: &FsPath) -> io::Result<()> {
    let sdk = dir.join("node_modules/@prism/sdk");
    fs::create_dir_all(sdk.join("src/docs")).await?;
    for (path, source) in SDK_FILES {
        fs::write(sdk.join(path), source).await?;
    }
    Ok(())
}

async fn execute(
    state: AppState,
    token: &str,
    source: &str,
    args: Value,
) -> Result<Value, RunError> {
    let dir = tempfile::tempdir()?;
    write_sdk(dir.path()).await?;
    fs::write(dir.path().join("tool.ts"), source).await?;
    fs::write(dir.path().join("args.json"), args.to_string()).await?;
    fs::write(dir.path().join("run.ts"), include_str!("run_tool.ts")).await?;

    // The run's token is accepted only by this listener. It shares the
    // credential proxy's policy and cannot call the public machine API.
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let url = format!("http://{}", listener.local_addr()?);
    let callback = HttpRoutes::new(state)
        .route(
            "/v1/proxy/fetch",
            SurfacePermission::ToolProxy,
            post(crate::credential_proxy::post_fetch).layer(DefaultBodyLimit::max(
                crate::credential_proxy::MAX_REQUEST_BYTES,
            )),
        )
        .into_router();
    let (_shutdown, stopped) = oneshot::channel::<()>();
    tokio::spawn(async move {
        let result = axum::serve(listener, callback)
            .with_graceful_shutdown(async {
                let _ = stopped.await;
            })
            .await;
        if let Err(err) = result {
            eprintln!("prism-worker: saved tool callback: {err}");
        }
    });

    let mut command = Command::new("bun");
    command
        .args(["run", "--no-install", "--no-env-file", "./run.ts"])
        .current_dir(dir.path())
        .env_clear()
        .env("BUN_RUNTIME_TRANSPILER_CACHE_PATH", "0")
        .env("PRISM_URL", url)
        .env("PRISM_TOKEN", token)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    if let Some(path) = std::env::var_os("PATH") {
        command.env("PATH", path);
    }
    let mut child = command.spawn()?;
    let status = match tokio::time::timeout(RUN_TIMEOUT, child.wait()).await {
        Ok(status) => status?,
        Err(_) => {
            let _ = child.kill().await;
            return Err(RunError::Timeout);
        }
    };
    if !status.success() {
        return Err(RunError::Exit(status));
    }

    let mut bytes = Vec::new();
    fs::File::open(dir.path().join("result.json"))
        .await
        .map_err(|_| RunError::InvalidResult)?
        .take(MAX_RESULT_BYTES + 1)
        .read_to_end(&mut bytes)
        .await?;
    if bytes.len() as u64 > MAX_RESULT_BYTES {
        return Err(RunError::ResultTooLarge);
    }
    serde_json::from_slice(&bytes).map_err(|_| RunError::InvalidResult)
}

#[cfg(test)]
mod tests;
