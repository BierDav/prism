//! Moving a Space between dev hosts (`prism space move <id> --to <host>`;
//! docs/spaces.md, "Moving a Space"; slice 2 of
//! docs/proposals/lobby-and-scheduler.md).
//!
//! The source host runs the move, between turns only:
//!
//! 1. No thread attached to the Space may be running: none of the T3
//!    threads whose project's `workspaceRoot` is in the Space is preparing,
//!    queued, starting, running or waiting ([`ThreadCheck`]).
//! 2. The row goes to `moving` ([`PrismClient::begin_space_move`]) and the
//!    source writes the package ([`package::pack`]): a Git bundle of the
//!    branch relative to the remote's default branch, `git diff --binary
//!    HEAD`, the untracked files that aren't ignored, and the Claude Code
//!    session files of the Space's directory.
//! 3. It posts the package to the target's `prism host` over NetBird
//!    (`POST /v1/spaces/{id}/receive`, its own machine token), at the
//!    address fleet's config names for the target, never one read from the
//!    replica. The target recreates the worktree at the same path, applies
//!    the package under the P8 policy and warms the devshell.
//! 4. Once the target confirmed, one Rocky write makes the target the
//!    Space's host, its status `running`, and the target the registering
//!    machine of the Space's micro-apps, so their routes follow
//!    ([`PrismClient::commit_space_move`]). Only then does the source remove
//!    its worktree.
//!
//! Any failure puts the row back on the source (`running`, or `suspended`
//! when it was) and asks the target to remove its copy
//! (`POST /v1/spaces/{id}/receive/abort`). A target that never hears the
//! abort removes the copy itself once the row shows the move didn't land
//! ([`SpaceMover::sweep_incoming`]); a source that crashed mid-move puts its
//! `moving` rows back when it runs again ([`SpaceMover::recover_outgoing`]).

pub mod package;

use crate::authorize::MachineIdentity;
use crate::config::Config;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::{Body, Bytes},
    extract::{Path as AxumPath, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use futures_util::{StreamExt, future::BoxFuture};
use package::{HarnessHomes, PackReport, ReceiveReport, Receiver};
use rocky_prism::{
    HOST_HEALTH_PORT, PrismClient, PrismError, SPACE_MOVING, SpaceRow, retry_unavailable,
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

/// The largest package a target takes.
pub const MAX_PACKAGE_BYTES: u64 = 8 << 30;
/// How long the source waits for the target to apply the package and warm
/// the devshell.
const RECEIVE_TIMEOUT: Duration = Duration::from_secs(60 * 60);
/// How long the target waits for its replica to show the Space `moving`
/// from the caller (the source wrote it just before it posted).
const ROW_WAIT: Duration = Duration::from_secs(30);
/// Set on a move a host passed on to the Space's host, so it is passed on
/// once at most.
const FORWARDED: &str = "x-prism-space-move-forwarded";
/// The host the source means to move the Space to; a receiver that is
/// another refuses, so a wrong address in the config can't commit the Space
/// to a host that doesn't have it.
const TARGET: &str = "x-prism-space-move-to";

/// The titles of the running threads attached to the Space at a path.
pub type ThreadCheck =
    Arc<dyn Fn(PathBuf) -> BoxFuture<'static, Result<Vec<String>, String>> + Send + Sync>;
/// A dev host's `prism host` API base URL, from fleet's config.
pub type HostUrl = Arc<dyn Fn(&str) -> Option<String> + Send + Sync>;

/// A `prism host`'s part in moves, both as source and as target.
pub struct SpaceMover {
    pub machine: String,
    pub receiver: Receiver,
    /// Scratch files and the markers of copies received but not committed:
    /// `<data dir>/space-moves`.
    pub dir: PathBuf,
    pub threads: ThreadCheck,
    pub host_url: HostUrl,
    pub row_wait: Duration,
    http: reqwest::Client,
    /// Spaces this host is moving out now.
    outgoing: Mutex<BTreeSet<String>>,
    /// Spaces this host is receiving now, and whether an abort came in.
    incoming: Mutex<BTreeMap<String, bool>>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MoveOutcome {
    pub space: serde_json::Value,
    pub from: String,
    pub carried: PackReport,
    pub received: ReceiveReport,
    pub warnings: Vec<String>,
}

#[derive(Debug)]
pub enum MoveError {
    /// The Space is on another host, which runs its moves.
    NotHere(String),
    Refused(StatusCode, &'static str, String),
}

fn refused(status: StatusCode, code: &'static str, msg: impl Into<String>) -> MoveError {
    MoveError::Refused(status, code, msg.into())
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Marker {
    space_id: String,
    work_path: String,
    from: String,
}

struct Scratch(PathBuf);

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn nonce() -> u128 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos())
}

/// The API of a dev host as fleet's config names it: its `prism_url`, else
/// its NetBird address (`publish.machines`) on the host API's port.
pub fn host_url_from_config(cfg: Arc<Config>) -> HostUrl {
    Arc::new(move |machine: &str| {
        if let Some(url) = cfg
            .machines
            .get(machine)
            .map(|m| m.prism_url.trim().trim_end_matches('/'))
            .filter(|u| !u.is_empty())
        {
            return Some(url.to_owned());
        }
        cfg.publish
            .machines
            .get(machine)
            .filter(|a| crate::publications::netbird_address(a))
            .map(|a| format!("http://{a}:{HOST_HEALTH_PORT}"))
    })
}

/// [`ThreadCheck`] through this host's T3 (MCP): the projects whose
/// `workspaceRoot` is in the Space, then the active threads of those
/// projects, subagents and delegated work included. A host without a T3
/// session runs no threads.
pub fn t3_thread_check(t3: &crate::host::HostT3) -> ThreadCheck {
    let Some(token) = t3.mcp_token.clone() else {
        return Arc::new(|_| Box::pin(async { Ok(Vec::new()) }));
    };
    let mcp = Arc::new(crate::t3::McpClient::new(
        format!("{}/mcp", t3.origin.trim_end_matches('/')),
        Box::new(move || token.clone()),
    ));
    Arc::new(move |space: PathBuf| {
        let mcp = Arc::clone(&mcp);
        Box::pin(async move {
            let space = crate::spaces::canonicalize_best_effort(&space);
            let mut projects = BTreeSet::new();
            let mut cursor: Option<u64> = None;
            for _ in 0..20 {
                let mut args = json!({});
                if let Some(c) = cursor {
                    args["cursor"] = json!(c);
                }
                let list = mcp
                    .call("t3_project_list", args)
                    .await
                    .map_err(|e| format!("T3 project list: {e}"))?;
                for p in list["projects"].as_array().into_iter().flatten() {
                    let root = p["workspaceRoot"].as_str().unwrap_or("");
                    if !root.is_empty()
                        && crate::spaces::canonicalize_best_effort(Path::new(root))
                            .starts_with(&space)
                        && let Some(id) = p["id"].as_str()
                    {
                        projects.insert(id.to_owned());
                    }
                }
                let next = list["nextCursor"].as_u64();
                if next.is_none() || next <= cursor {
                    break;
                }
                cursor = next;
            }
            if projects.is_empty() {
                return Ok(Vec::new());
            }
            let mut running = Vec::new();
            let mut cursor: Option<u64> = None;
            for _ in 0..20 {
                let mut args = json!({
                    "allProjects": true,
                    "statuses": ["preparing", "queued", "starting", "running", "waiting"],
                    "includeSubagents": true,
                    "limit": 100,
                });
                if let Some(c) = cursor {
                    args["cursor"] = json!(c);
                }
                let list = mcp
                    .call("t3_thread_list", args)
                    .await
                    .map_err(|e| format!("T3 thread list: {e}"))?;
                for t in list["threads"].as_array().into_iter().flatten() {
                    if t["projectId"]
                        .as_str()
                        .is_some_and(|p| projects.contains(p))
                    {
                        let title = t["title"].as_str().unwrap_or("");
                        let id = t["threadId"].as_str().unwrap_or("");
                        running.push(if title.is_empty() { id } else { title }.to_owned());
                    }
                }
                let next = list["nextCursor"].as_u64();
                if next.is_none() || next <= cursor {
                    break;
                }
                cursor = next;
            }
            Ok(running)
        })
    })
}

impl SpaceMover {
    pub fn new(
        machine: &str,
        receiver: Receiver,
        dir: PathBuf,
        threads: ThreadCheck,
        host_url: HostUrl,
    ) -> Self {
        Self {
            machine: machine.to_owned(),
            receiver,
            dir,
            threads,
            host_url,
            row_wait: ROW_WAIT,
            http: reqwest::Client::builder()
                .connect_timeout(Duration::from_secs(10))
                .timeout(RECEIVE_TIMEOUT)
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .expect("reqwest client"),
            outgoing: Mutex::default(),
            incoming: Mutex::default(),
        }
    }

    /// The mover of a `prism host`: its T3 for the thread check, fleet's
    /// config for the other hosts' addresses, `PRISM_HOST_HARNESS_HOMES`.
    pub fn for_host(
        machine: &str,
        data_dir: &Path,
        t3: &crate::host::HostT3,
        cfg: Arc<Config>,
        env: impl Fn(&str) -> Option<String>,
    ) -> Self {
        Self::new(
            machine,
            Receiver {
                lifecycle: crate::spaces::SpaceLifecycle::default(),
                homes: HarnessHomes::from_env(env),
                warm_devshell: true,
            },
            data_dir.join("space-moves"),
            t3_thread_check(t3),
            host_url_from_config(cfg),
        )
    }

    fn marker(&self, id: &str) -> PathBuf {
        self.dir.join(format!("in-{id}.json"))
    }

    fn scratch(&self, what: &str, id: &str) -> Result<Scratch, String> {
        let dir = self.dir.join(format!("{what}-{id}-{}", nonce()));
        std::fs::create_dir_all(&dir).map_err(|e| format!("create {}: {e}", dir.display()))?;
        Ok(Scratch(dir))
    }

    // -- source ---------------------------------------------------------

    /// Moves the Space `id`, which this host holds, to `to`.
    pub async fn move_out(
        &self,
        client: &PrismClient,
        key: &[u8],
        id: &str,
        to: &str,
        now: &(dyn Fn() -> i64 + Send + Sync),
    ) -> Result<MoveOutcome, MoveError> {
        let to = to.trim();
        if to.is_empty() {
            return Err(refused(
                StatusCode::BAD_REQUEST,
                "invalid",
                "name the target host",
            ));
        }
        if to == "auto" {
            return Err(refused(
                StatusCode::BAD_REQUEST,
                "invalid",
                "--to auto comes with the scheduler; name a host",
            ));
        }
        let row = match client.get_space(id).await {
            Ok(Some(row)) => row,
            Ok(None) => return Err(refused(StatusCode::NOT_FOUND, "not_found", "no such space")),
            Err(e) => return Err(storage(e)),
        };
        if row.host != self.machine {
            return Err(MoveError::NotHere(row.host));
        }
        if to == self.machine {
            return Err(refused(
                StatusCode::BAD_REQUEST,
                "invalid",
                format!("the Space is on {to} already"),
            ));
        }
        let Some(target) = (self.host_url)(to) else {
            return Err(refused(
                StatusCode::NOT_FOUND,
                "unknown_host",
                format!("{to} is not a dev host in this host's config"),
            ));
        };
        if !self
            .outgoing
            .lock()
            .expect("outgoing")
            .insert(id.to_owned())
        {
            return Err(refused(
                StatusCode::CONFLICT,
                "moving",
                "the Space is moving already",
            ));
        }
        let result = self
            .move_out_locked(client, key, &row, to, &target, now)
            .await;
        self.outgoing.lock().expect("outgoing").remove(id);
        result
    }

    async fn move_out_locked(
        &self,
        client: &PrismClient,
        key: &[u8],
        row: &SpaceRow,
        to: &str,
        target: &str,
        now: &(dyn Fn() -> i64 + Send + Sync),
    ) -> Result<MoveOutcome, MoveError> {
        let running = (self.threads)(PathBuf::from(&row.work_path))
            .await
            .map_err(|e| {
                refused(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "threads_unknown",
                    format!("can't tell whether a thread in the Space is running: {e}"),
                )
            })?;
        if !running.is_empty() {
            return Err(refused(
                StatusCode::CONFLICT,
                "thread_running",
                format!(
                    "a thread attached to the Space is running ({}); move it between turns",
                    running.join(", ")
                ),
            ));
        }
        let before = retry_unavailable(|| client.begin_space_move(&row.id, &self.machine, now()))
            .await
            .map_err(storage)?;

        let mut sent = false;
        let result = self
            .transfer(client, key, &before, to, target, now, &mut sent)
            .await;
        match result {
            Ok(outcome) => Ok(outcome),
            Err(err) => {
                if sent {
                    self.abort_target(key, &before.id, target).await;
                }
                if let Err(e) =
                    retry_unavailable(|| client.restore_space_after_move(&before, now())).await
                {
                    eprintln!(
                        "prism-worker: space move {}: restoring the row failed: {e}",
                        before.id
                    );
                }
                Err(err)
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    async fn transfer(
        &self,
        client: &PrismClient,
        key: &[u8],
        before: &SpaceRow,
        to: &str,
        target: &str,
        now: &(dyn Fn() -> i64 + Send + Sync),
        sent: &mut bool,
    ) -> Result<MoveOutcome, MoveError> {
        let fail = |code, msg: String| refused(StatusCode::BAD_GATEWAY, code, msg);
        let scratch = self
            .scratch("out", &before.id)
            .map_err(|e| fail("pack_failed", e))?;
        let package = scratch.0.join("package.tar");
        let carried = {
            let (space, homes, dir, out) = (
                before.clone(),
                self.receiver.homes.clone(),
                scratch.0.clone(),
                package.clone(),
            );
            tokio::task::spawn_blocking(move || package::pack(&space, &homes, &dir, &out))
                .await
                .map_err(|e| fail("pack_failed", e.to_string()))?
                .map_err(|e| fail("pack_failed", format!("packing the Space failed: {e}")))?
        };

        let token = crate::auth::machine_token(key, &self.machine)
            .map_err(|e| fail("token", e.to_string()))?;
        let size = tokio::fs::metadata(&package)
            .await
            .map_err(|e| fail("pack_failed", e.to_string()))?
            .len();
        let file = tokio::fs::File::open(&package)
            .await
            .map_err(|e| fail("pack_failed", e.to_string()))?;
        let stream = futures_util::stream::unfold(Some(file), |file| async move {
            let mut file = file?;
            let mut buf = vec![0u8; 256 * 1024];
            match file.read(&mut buf).await {
                Ok(0) => None,
                Ok(n) => {
                    buf.truncate(n);
                    Some((Ok::<_, std::io::Error>(buf), Some(file)))
                }
                Err(e) => Some((Err(e), None)),
            }
        });
        *sent = true;
        let response = self
            .http
            .post(format!("{target}/v1/spaces/{}/receive", before.id))
            .bearer_auth(&token)
            .header(header::CONTENT_TYPE, "application/x-tar")
            .header(TARGET, to)
            .header(header::CONTENT_LENGTH, size)
            .body(reqwest::Body::wrap_stream(stream))
            .send()
            .await
            .map_err(|e| {
                fail(
                    "target_unreachable",
                    format!("{to} didn't take the Space: {e}"),
                )
            })?;
        let status = response.status();
        let body: serde_json::Value = response.json().await.unwrap_or_default();
        if !status.is_success() {
            let why = body["error"].as_str().unwrap_or("no reason given");
            return Err(fail(
                "target_failed",
                format!("{to} couldn't set the Space up ({status}): {why}"),
            ));
        }
        let received: ReceiveReport =
            serde_json::from_value(body["received"].clone()).unwrap_or_default();

        let space =
            retry_unavailable(|| client.commit_space_move(&before.id, &self.machine, to, now()))
                .await
                .map_err(|e| fail("commit_failed", format!("recording the move failed: {e}")))?;

        // The target has it; only now does the source copy go.
        let mut warnings = Vec::new();
        let (lifecycle, old) = (self.receiver.lifecycle.clone(), before.clone());
        match tokio::task::spawn_blocking(move || remove_worktree(&lifecycle, &old)).await {
            Ok(Ok(())) => {}
            Ok(Err(e)) => warnings.push(format!(
                "the Space moved, but its old worktree on {} is still there: {e}",
                self.machine
            )),
            Err(e) => warnings.push(e.to_string()),
        }
        Ok(MoveOutcome {
            space: crate::spaces::space_json(&space),
            from: self.machine.clone(),
            carried,
            received,
            warnings,
        })
    }

    async fn abort_target(&self, key: &[u8], id: &str, target: &str) {
        let Ok(token) = crate::auth::machine_token(key, &self.machine) else {
            return;
        };
        let sent = self
            .http
            .post(format!("{target}/v1/spaces/{id}/receive/abort"))
            .bearer_auth(token)
            .timeout(Duration::from_secs(30))
            .send()
            .await;
        if let Err(e) = sent.and_then(reqwest::Response::error_for_status) {
            eprintln!(
                "prism-worker: space move {id}: the target didn't confirm the abort ({e}); \
                 it removes its copy once it sees the move failed"
            );
        }
    }

    /// Puts back the Spaces this host left `moving` (it stopped mid-move):
    /// every `moving` row it holds that no move of this process runs.
    pub async fn recover_outgoing(&self, client: &PrismClient, now: i64) -> Vec<String> {
        let Ok(spaces) = client.list_spaces().await else {
            return Vec::new();
        };
        let mut restored = Vec::new();
        for row in spaces {
            if row.host != self.machine || row.status != SPACE_MOVING {
                continue;
            }
            if self.outgoing.lock().expect("outgoing").contains(&row.id) {
                continue;
            }
            match client.restore_space_after_move(&row, now).await {
                Ok(Some(_)) => restored.push(row.id),
                Ok(None) => {}
                Err(e) => eprintln!("prism-worker: space move {}: restore: {e}", row.id),
            }
        }
        restored
    }

    /// Settles the copies this host received: a committed move (the row
    /// names this host) keeps its copy; one that didn't land (the row is
    /// back on another host, or gone) loses it. A move still under way
    /// waits.
    pub async fn sweep_incoming(&self, client: &PrismClient) -> Vec<String> {
        let Ok(entries) = std::fs::read_dir(&self.dir) else {
            return Vec::new();
        };
        let mut removed = Vec::new();
        for entry in entries.filter_map(Result::ok) {
            let path = entry.path();
            let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            if !name.starts_with("in-") || !name.ends_with(".json") {
                continue;
            }
            let Ok(marker) = std::fs::read(&path)
                .map_err(|e| e.to_string())
                .and_then(|raw| serde_json::from_slice::<Marker>(&raw).map_err(|e| e.to_string()))
            else {
                continue;
            };
            if self
                .incoming
                .lock()
                .expect("incoming")
                .contains_key(&marker.space_id)
            {
                continue;
            }
            let row = match client.get_space(&marker.space_id).await {
                Ok(row) => row,
                Err(_) => continue,
            };
            match row {
                Some(r) if r.host == self.machine => {
                    let _ = std::fs::remove_file(&path);
                }
                Some(r) if r.status == SPACE_MOVING => {}
                _ => {
                    if self.remove_copy(&marker).is_ok() {
                        let _ = std::fs::remove_file(&path);
                        removed.push(marker.space_id);
                    }
                }
            }
        }
        removed
    }

    fn remove_copy(&self, marker: &Marker) -> Result<(), String> {
        let row = SpaceRow {
            id: marker.space_id.clone(),
            work_path: marker.work_path.clone(),
            ..SpaceRow::default()
        };
        self.receiver.lifecycle.delete(&row)
    }

    // -- target ---------------------------------------------------------

    /// Waits until this replica shows the Space `moving` from `from`.
    async fn moving_row(&self, client: &PrismClient, id: &str, from: &str) -> Option<SpaceRow> {
        let deadline = tokio::time::Instant::now() + self.row_wait;
        loop {
            if let Ok(Some(row)) = client.get_space(id).await
                && row.status == SPACE_MOVING
                && row.host == from
            {
                return Some(row);
            }
            if tokio::time::Instant::now() >= deadline {
                return None;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }

    async fn receive(
        &self,
        client: &PrismClient,
        from: &str,
        id: &str,
        body: Body,
    ) -> Result<ReceiveReport, MoveError> {
        if from == self.machine {
            return Err(refused(
                StatusCode::BAD_REQUEST,
                "invalid",
                "a host doesn't move a Space to itself",
            ));
        }
        let Some(row) = self.moving_row(client, id, from).await else {
            return Err(refused(
                StatusCode::CONFLICT,
                "not_moving",
                format!("the Space isn't moving from {from}"),
            ));
        };
        std::fs::create_dir_all(&self.dir).map_err(|e| internal(e.to_string()))?;
        let marker = Marker {
            space_id: row.id.clone(),
            work_path: row.work_path.clone(),
            from: from.to_owned(),
        };
        {
            let mut incoming = self.incoming.lock().expect("incoming");
            if incoming.contains_key(id) || self.marker(id).exists() {
                return Err(refused(
                    StatusCode::CONFLICT,
                    "receiving",
                    "this host holds a copy of the Space already",
                ));
            }
            incoming.insert(id.to_owned(), false);
        }
        let result = self.receive_into(&row, &marker, body).await;
        let aborted = self
            .incoming
            .lock()
            .expect("incoming")
            .remove(id)
            .unwrap_or(false);
        match result {
            Ok(_) if aborted => {
                let _ = self.remove_copy(&marker);
                let _ = std::fs::remove_file(self.marker(id));
                Err(refused(
                    StatusCode::CONFLICT,
                    "aborted",
                    "the source aborted the move",
                ))
            }
            Ok(report) => Ok(report),
            Err(e) => {
                let _ = std::fs::remove_file(self.marker(id));
                Err(e)
            }
        }
    }

    async fn receive_into(
        &self,
        row: &SpaceRow,
        marker: &Marker,
        body: Body,
    ) -> Result<ReceiveReport, MoveError> {
        let raw = serde_json::to_vec(marker).map_err(|e| internal(e.to_string()))?;
        std::fs::write(self.marker(&row.id), raw).map_err(|e| internal(e.to_string()))?;
        let scratch = self.scratch("in", &row.id).map_err(internal)?;
        let package = scratch.0.join("package.tar");
        let mut file = tokio::fs::File::create(&package)
            .await
            .map_err(|e| internal(e.to_string()))?;
        let mut stream = body.into_data_stream();
        let mut total = 0u64;
        while let Some(chunk) = stream.next().await {
            let chunk: Bytes = chunk.map_err(|e| {
                refused(
                    StatusCode::BAD_REQUEST,
                    "invalid",
                    format!("reading the package: {e}"),
                )
            })?;
            total += chunk.len() as u64;
            if total > MAX_PACKAGE_BYTES {
                return Err(refused(
                    StatusCode::PAYLOAD_TOO_LARGE,
                    "too_large",
                    format!("the package is over {MAX_PACKAGE_BYTES} bytes"),
                ));
            }
            file.write_all(&chunk)
                .await
                .map_err(|e| internal(e.to_string()))?;
        }
        file.flush().await.map_err(|e| internal(e.to_string()))?;
        drop(file);
        let (receiver, space, dir) = (self.receiver.clone(), row.clone(), scratch.0.clone());
        tokio::task::spawn_blocking(move || package::unpack(&receiver, &space, &package, &dir))
            .await
            .map_err(|e| internal(e.to_string()))?
            .map_err(|e| refused(StatusCode::UNPROCESSABLE_ENTITY, "apply_failed", e))
    }

    async fn abort(&self, client: &PrismClient, from: &str, id: &str) -> Result<bool, MoveError> {
        let row = client.get_space(id).await.map_err(storage)?;
        if let Some(row) = &row {
            if row.host == self.machine {
                return Err(refused(
                    StatusCode::CONFLICT,
                    "committed",
                    "the move was committed: the Space is on this host now",
                ));
            }
            if row.host != from {
                return Err(refused(
                    StatusCode::FORBIDDEN,
                    "forbidden",
                    format!("the Space is on {}, not {from}", row.host),
                ));
            }
        }
        if let Some(aborted) = self.incoming.lock().expect("incoming").get_mut(id) {
            *aborted = true;
            return Ok(true);
        }
        let path = self.marker(id);
        let Ok(raw) = std::fs::read(&path) else {
            return Ok(false);
        };
        let marker: Marker = serde_json::from_slice(&raw).map_err(|e| internal(e.to_string()))?;
        self.remove_copy(&marker).map_err(internal)?;
        let _ = std::fs::remove_file(&path);
        Ok(true)
    }
}

/// Removes the source worktree after a move. A worktree `git worktree add`
/// made is pruned from its main repository too.
fn remove_worktree(
    lifecycle: &crate::spaces::SpaceLifecycle,
    row: &SpaceRow,
) -> Result<(), String> {
    let wp = Path::new(&row.work_path);
    let common = wp
        .join(".git")
        .is_file()
        .then(|| {
            std::process::Command::new("git")
                .arg("-C")
                .arg(wp)
                .args(["rev-parse", "--path-format=absolute", "--git-common-dir"])
                .output()
                .ok()
                .filter(|o| o.status.success())
                .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_owned())
        })
        .flatten();
    lifecycle.delete(row)?;
    if let Some(common) = common {
        let _ = std::process::Command::new("git")
            .arg("--git-dir")
            .arg(common)
            .args(["worktree", "prune"])
            .output();
    }
    Ok(())
}

fn storage(e: PrismError) -> MoveError {
    match e {
        PrismError::NotFound => refused(StatusCode::NOT_FOUND, "not_found", "no such space"),
        PrismError::Conflict(m) => refused(StatusCode::CONFLICT, "conflict", m),
        PrismError::InvalidInput(m) => refused(StatusCode::BAD_REQUEST, "invalid", m),
        other => refused(
            StatusCode::SERVICE_UNAVAILABLE,
            "unavailable",
            other.to_string(),
        ),
    }
}

fn internal(e: String) -> MoveError {
    refused(StatusCode::INTERNAL_SERVER_ERROR, "internal", e)
}

fn error_response(err: MoveError) -> Response {
    match err {
        MoveError::NotHere(host) => (
            StatusCode::CONFLICT,
            Json(json!({"error": format!("the Space is on {host}; move it there"), "code": "not_here", "host": host})),
        )
            .into_response(),
        MoveError::Refused(status, code, msg) => {
            (status, Json(json!({"error": msg, "code": code}))).into_response()
        }
    }
}

fn no_mover() -> Response {
    error_response(refused(
        StatusCode::CONFLICT,
        "not_a_host",
        "only a dev host's prism host moves Spaces",
    ))
}

// ---------------------------------------------------------------------------
// HTTP handlers
// ---------------------------------------------------------------------------

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct MoveRequest {
    to: String,
}

/// `POST /v1/spaces/{id}/move` `{"to": "<host>"}`: moves the Space. Any dev
/// host takes it; one that doesn't hold the Space passes it on once to the
/// host that does, with the caller's token.
pub(crate) async fn move_space(
    State(state): State<AppState>,
    Extension(MachineIdentity(_caller)): Extension<MachineIdentity>,
    AxumPath(id): AxumPath<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    let req: MoveRequest = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => {
            return error_response(refused(
                StatusCode::BAD_REQUEST,
                "invalid",
                format!("bad json: {e}"),
            ));
        }
    };
    let Some(mover) = state.space_mover.clone() else {
        return no_mover();
    };
    let Some(key) = state.event_key.clone() else {
        return error_response(refused(
            StatusCode::SERVICE_UNAVAILABLE,
            "unavailable",
            "no event key",
        ));
    };
    let now = Arc::clone(&state.now_fn);
    match mover
        .move_out(&state.client, &key, &id, &req.to, &*now)
        .await
    {
        Ok(outcome) => Json(outcome).into_response(),
        Err(MoveError::NotHere(host)) if !headers.contains_key(FORWARDED) => {
            let Some(url) = (mover.host_url)(&host) else {
                return error_response(MoveError::NotHere(host));
            };
            let mut request = mover
                .http
                .post(format!("{url}/v1/spaces/{id}/move"))
                .header(FORWARDED, "1")
                .header(header::CONTENT_TYPE, "application/json")
                .body(body);
            if let Some(auth) = headers.get(header::AUTHORIZATION) {
                request = request.header(header::AUTHORIZATION, auth.clone());
            }
            match request.send().await {
                Ok(resp) => {
                    let status = StatusCode::from_u16(resp.status().as_u16())
                        .unwrap_or(StatusCode::BAD_GATEWAY);
                    let bytes = resp.bytes().await.unwrap_or_default();
                    (status, [(header::CONTENT_TYPE, "application/json")], bytes).into_response()
                }
                Err(e) => error_response(refused(
                    StatusCode::BAD_GATEWAY,
                    "source_unreachable",
                    format!("the Space is on {host}, which didn't answer: {e}"),
                )),
            }
        }
        Err(err) => error_response(err),
    }
}

/// `POST /v1/spaces/{id}/receive`: the source host (the caller, which the
/// replica must show holding the Space `moving`) sends the package.
pub(crate) async fn receive_space(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    AxumPath(id): AxumPath<String>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    let Some(mover) = state.space_mover.clone() else {
        return no_mover();
    };
    let meant = headers.get(TARGET).and_then(|v| v.to_str().ok());
    if meant != Some(mover.machine.as_str()) {
        return error_response(refused(
            StatusCode::MISDIRECTED_REQUEST,
            "wrong_host",
            format!(
                "this is {}, not {}",
                mover.machine,
                meant.unwrap_or("the host the move names")
            ),
        ));
    }
    match mover.receive(&state.client, &caller, &id, body).await {
        Ok(report) => Json(json!({"received": report})).into_response(),
        Err(err) => error_response(err),
    }
}

/// `POST /v1/spaces/{id}/receive/abort`: the source gave the move up; the
/// target removes its copy, unless the move was committed.
pub(crate) async fn abort_receive(
    State(state): State<AppState>,
    Extension(MachineIdentity(caller)): Extension<MachineIdentity>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let Some(mover) = state.space_mover.clone() else {
        return no_mover();
    };
    match mover.abort(&state.client, &caller, &id).await {
        Ok(removed) => Json(json!({"removed": removed})).into_response(),
        Err(err) => error_response(err),
    }
}

#[cfg(test)]
mod tests;
