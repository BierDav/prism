//! Spaces Core + P8 Strict Credential & Filesystem Denylist (Slice 4, P8).
//!
//! A Space is a Rocky row (`spaces`) plus a worktree at `/work/<space>` with an
//! optional pinned Nix devshell (`nix develop <flake_ref>`).
//!
//! Before any Space runs, [`SpacePolicy::is_path_denied`] enforces a strict
//! credential and filesystem denylist:
//! - `~/.ssh`, `~/.gnupg`, `~/.aws`, `~/.config/sops`
//! - `prism-root.key` (anywhere)
//! - `/etc/prism` (and `/private/etc/prism` on macOS)
//! - any sibling Space outside `space_root` (e.g. `/work/<other>`)
//!
//! Paths are canonicalized through `std::fs::canonicalize` (realpath / symlink
//! resolution) on the deepest existing ancestor before checking, so symlink
//! escapes and `..` traversals are caught even for non-existent leaf paths.

use crate::authorize::MachineIdentity;
use crate::http::AppState;
use axum::{
    Extension, Json,
    body::Bytes,
    extract::{Path as AxumPath, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use rocky_prism::{
    AttachSpaceThread, NewSpace, PrismError, SPACE_CREATING, SPACE_DELETED, SPACE_RUNNING,
    SPACE_SUSPENDED, SpaceRow, SpaceThreadRow, default_space_work_path, is_valid_space_id,
    is_valid_space_name, retry_unavailable,
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::path::{Component, Path, PathBuf};
use std::process::Command;

/// Default root directory for Space worktrees on dev hosts.
pub const DEFAULT_WORK_ROOT: &str = "/work";

const SUSPEND_MARKER: &str = ".prism-space-suspended";

/// P8 filesystem and credential isolation policy for Spaces.
#[derive(Clone, Debug)]
pub struct SpacePolicy {
    /// Home directory whose credential subdirectories (`~/.ssh`, `~/.gnupg`,
    /// `~/.aws`, `~/.config/sops`) are unconditionally denied.
    pub home_dir: Option<PathBuf>,
    /// Parent directory of Space worktrees (default `/work`).
    pub work_root: PathBuf,
}

impl Default for SpacePolicy {
    fn default() -> Self {
        let home_dir = std::env::var_os("HOME").map(PathBuf::from);
        Self {
            home_dir,
            work_root: PathBuf::from(DEFAULT_WORK_ROOT),
        }
    }
}

impl SpacePolicy {
    pub fn new(home_dir: Option<PathBuf>, work_root: PathBuf) -> Self {
        Self {
            home_dir,
            work_root,
        }
    }

    /// Returns `true` if `path` is denied for a Space rooted at `space_root`.
    ///
    /// Canonicalizes both `path` and `space_root` via realpath/symlink
    /// resolution (resolving the deepest existing ancestor when the leaf does
    /// not yet exist) and unconditionally denies:
    /// - `~/.ssh`, `~/.gnupg`, `~/.aws`, `~/.config/sops` (under `home_dir` or
    ///   any `/home/<user>`, `/Users/<user>`, `/root`)
    /// - any path containing `prism-root.key`
    /// - `/etc/prism` (and `/private/etc/prism`)
    /// - any sibling Space outside `space_root` (under `work_root` or
    ///   `space_root.parent()`)
    pub fn is_path_denied(&self, path: &Path, space_root: &Path) -> bool {
        let canonical_root = canonicalize_best_effort(space_root);
        let candidate = if path.is_absolute() {
            path.to_path_buf()
        } else {
            canonical_root.join(path)
        };
        let lexical = normalize_lexical(&candidate);
        if self.is_resolved_path_denied(&lexical, &canonical_root) {
            return true;
        }
        for visited in resolve_path_hops(&candidate) {
            if self.is_resolved_path_denied(&visited, &canonical_root) {
                return true;
            }
        }
        false
    }

    fn is_resolved_path_denied(&self, resolved: &Path, canonical_root: &Path) -> bool {
        // 1. Unconditionally deny `prism-root.key` anywhere in the path.
        if resolved
            .components()
            .any(|c| matches!(c, Component::Normal(s) if s == "prism-root.key"))
        {
            return true;
        }

        // 2. Unconditionally deny `/etc/prism` (and macOS `/private/etc/prism`).
        for etc_prism in [
            canonicalize_best_effort(Path::new("/etc/prism")),
            PathBuf::from("/etc/prism"),
            PathBuf::from("/private/etc/prism"),
        ] {
            if resolved.starts_with(&etc_prism) {
                return true;
            }
        }

        // 3. Unconditionally deny `~/.ssh`, `~/.gnupg`, `~/.aws`, `~/.config/sops`
        //    under the configured home_dir.
        if let Some(home) = &self.home_dir {
            let canon_home = canonicalize_best_effort(home);
            for rel in [".ssh", ".gnupg", ".aws", ".config/sops"] {
                if resolved.starts_with(canon_home.join(rel))
                    || resolved.starts_with(home.join(rel))
                {
                    return true;
                }
            }
        }

        // Also deny those credential dirs under any standard home directory
        // (`/root`, `/home/<user>`, `/Users/<user>`).
        if is_standard_home_credential_path(resolved) {
            return true;
        }

        // 4. Deny any sibling Space outside `space_root` (under `space_root.parent()`
        //    or `self.work_root`).
        let mut work_roots = Vec::with_capacity(2);
        if let Some(parent) = canonical_root.parent()
            && parent != Path::new("/")
        {
            work_roots.push(parent.to_path_buf());
        }
        let canon_work_root = canonicalize_best_effort(&self.work_root);
        if canon_work_root != Path::new("/") && !work_roots.contains(&canon_work_root) {
            work_roots.push(canon_work_root);
        }

        for wr in work_roots {
            if resolved.starts_with(&wr) && !resolved.starts_with(canonical_root) {
                return true;
            }
        }

        false
    }
}

/// Convenience wrapper using [`SpacePolicy::default`].
pub fn is_path_denied(path: &Path, space_root: &Path) -> bool {
    SpacePolicy::default().is_path_denied(path, space_root)
}

/// Resolves symlinks component-by-component (including dangling symlinks),
/// returning the final normalized path.
pub fn canonicalize_best_effort(path: &Path) -> PathBuf {
    resolve_path_hops(path)
        .into_iter()
        .last()
        .unwrap_or_else(|| normalize_lexical(path))
}

/// Walks `path` component-by-component, following symlinks (including dangling
/// symlinks) and recording every intermediate path crossed as well as the final
/// canonicalized path. Checking all hops prevents a symlink chain like
/// `<space>/link -> /etc/prism -> /nix/store/...` from bypassing the denylist.
fn resolve_path_hops(path: &Path) -> Vec<PathBuf> {
    let mut visited = Vec::new();
    let mut resolved = PathBuf::new();
    let mut pending: std::collections::VecDeque<PathBuf> = path
        .components()
        .map(|c| PathBuf::from(c.as_os_str()))
        .collect();
    let mut symlink_hops = 0usize;

    while let Some(part) = pending.pop_front() {
        match part.components().next() {
            Some(Component::CurDir) => continue,
            Some(Component::ParentDir) => {
                resolved.pop();
                continue;
            }
            Some(Component::RootDir) | Some(Component::Prefix(_)) => {
                resolved.push(&part);
                continue;
            }
            Some(Component::Normal(_)) => {
                resolved.push(&part);
            }
            None => continue,
        }

        if symlink_hops < 40
            && let Ok(meta) = std::fs::symlink_metadata(&resolved)
            && meta.file_type().is_symlink()
            && let Ok(target) = std::fs::read_link(&resolved)
        {
            visited.push(normalize_lexical(&resolved));
            symlink_hops += 1;
            if target.is_absolute() {
                resolved.clear();
            } else {
                resolved.pop();
            }
            let target_parts: Vec<PathBuf> = target
                .components()
                .map(|c| PathBuf::from(c.as_os_str()))
                .collect();
            for tp in target_parts.into_iter().rev() {
                pending.push_front(tp);
            }
        }
    }

    let final_path =
        std::fs::canonicalize(&resolved).unwrap_or_else(|_| normalize_lexical(&resolved));
    visited.push(final_path);
    visited
}

fn normalize_lexical(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

fn is_standard_home_credential_path(canonical: &Path) -> bool {
    let comps: Vec<&str> = canonical
        .components()
        .filter_map(|c| match c {
            Component::Normal(s) => s.to_str(),
            _ => None,
        })
        .collect();

    let rest: Option<&[&str]> = match comps.as_slice() {
        ["root", rest @ ..] => Some(rest),
        ["home", _user, rest @ ..] => Some(rest),
        ["Users", _user, rest @ ..] => Some(rest),
        ["private", "var", "root", rest @ ..] => Some(rest),
        _ => None,
    };

    match rest {
        Some([".ssh", ..]) | Some([".gnupg", ..]) | Some([".aws", ..]) => true,
        Some([".config", "sops", ..]) => true,
        _ => false,
    }
}

/// Builds a pinned Nix devshell command (`nix develop <flake_ref> --command ...`)
/// to execute inside a Space's worktree.
pub fn nix_develop_command(flake_ref: &str, work_path: &Path, args: &[&str]) -> Command {
    let mut cmd = Command::new("nix");
    cmd.arg("develop").arg(flake_ref);
    if !args.is_empty() {
        cmd.arg("--command");
        cmd.args(args);
    }
    cmd.current_dir(work_path);
    cmd
}

/// Manages Space worktree lifecycle operations (`create`, `suspend`, `wake`,
/// `delete`) under `work_root` while enforcing [`SpacePolicy`].
#[derive(Clone, Debug)]
pub struct SpaceLifecycle {
    pub policy: SpacePolicy,
}

impl Default for SpaceLifecycle {
    fn default() -> Self {
        Self {
            policy: SpacePolicy::default(),
        }
    }
}

impl SpaceLifecycle {
    pub fn new(policy: SpacePolicy) -> Self {
        Self { policy }
    }

    /// Validates that `space.work_path` is permitted by `self.policy` and
    /// resides inside `self.policy.work_root`.
    fn validate_work_path(&self, space: &SpaceRow) -> Result<PathBuf, String> {
        let wp = PathBuf::from(&space.work_path);
        if !wp.is_absolute() {
            return Err(format!("work_path must be absolute: {}", space.work_path));
        }
        let canon_work_root = canonicalize_best_effort(&self.policy.work_root);
        let canon_wp = canonicalize_best_effort(&wp);
        if !canon_wp.starts_with(&canon_work_root) || canon_wp == canon_work_root {
            return Err(format!(
                "work_path {} must be a subdirectory of {}",
                space.work_path,
                self.policy.work_root.display()
            ));
        }
        if self.policy.is_path_denied(&wp, &wp) {
            return Err(format!(
                "work_path {} is denied by P8 policy",
                space.work_path
            ));
        }
        Ok(wp)
    }

    /// Creates the `/work/<space>` worktree directory for `space`.
    ///
    /// When `repo_url` points to a local Git repository, uses `git worktree add`
    /// if possible; otherwise creates the workspace directory.
    pub fn create(&self, space: &SpaceRow) -> Result<PathBuf, String> {
        let wp = self.validate_work_path(space)?;
        if let Some(parent) = wp.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("create work root {}: {e}", parent.display()))?;
        }

        let local_repo = Path::new(&space.repo_url);
        if !space.repo_url.is_empty() && local_repo.is_dir() && local_repo.join(".git").exists() {
            let mut cmd = Command::new("git");
            cmd.arg("-C").arg(local_repo).arg("worktree").arg("add");
            if !space.branch.is_empty() {
                cmd.arg("-B").arg(&space.branch);
            }
            cmd.arg(&wp);
            let out = cmd
                .output()
                .map_err(|e| format!("git worktree add failed: {e}"))?;
            if !out.status.success() {
                return Err(format!(
                    "git worktree add failed: {}",
                    String::from_utf8_lossy(&out.stderr).trim()
                ));
            }
        } else {
            std::fs::create_dir_all(&wp)
                .map_err(|e| format!("create space dir {}: {e}", wp.display()))?;
        }
        Ok(wp)
    }

    /// Suspends `space`: records the suspend marker in its worktree.
    pub fn suspend(&self, space: &SpaceRow) -> Result<(), String> {
        if space.status == SPACE_DELETED {
            return Err("cannot suspend a deleted space".into());
        }
        let wp = self.validate_work_path(space)?;
        if wp.exists() {
            std::fs::write(wp.join(SUSPEND_MARKER), b"suspended\n")
                .map_err(|e| format!("write suspend marker: {e}"))?;
        }
        Ok(())
    }

    /// Wakes `space`: ensures its worktree exists, clears the suspend marker,
    /// and returns the pinned `nix develop <flake_ref>` argv if `flake_ref` is set.
    pub fn wake(&self, space: &SpaceRow) -> Result<Option<Vec<String>>, String> {
        if space.status == SPACE_DELETED {
            return Err("cannot wake a deleted space".into());
        }
        let wp = self.validate_work_path(space)?;
        if !wp.exists() {
            std::fs::create_dir_all(&wp)
                .map_err(|e| format!("recreate space dir {}: {e}", wp.display()))?;
        }
        let marker = wp.join(SUSPEND_MARKER);
        if marker.exists() {
            let _ = std::fs::remove_file(&marker);
        }
        if !space.flake_ref.trim().is_empty() {
            Ok(Some(vec![
                "nix".into(),
                "develop".into(),
                space.flake_ref.trim().to_owned(),
            ]))
        } else {
            Ok(None)
        }
    }

    /// Deletes `space`'s worktree directory if it exists.
    pub fn delete(&self, space: &SpaceRow) -> Result<(), String> {
        let wp = self.validate_work_path(space)?;
        if wp.exists() {
            std::fs::remove_dir_all(&wp)
                .map_err(|e| format!("remove space dir {}: {e}", wp.display()))?;
        }
        Ok(())
    }
}

/// Consumes pending micro-app wake requests for Spaces hosted on `machine`.
///
/// For each pending `space_id`, loads the Space from Rocky, verifies it is
/// hosted on `machine` and not deleted, invokes [`SpaceLifecycle::wake`],
/// transitions the Space status to `running`, and marks the micro-app space
/// state as `Active` (clearing the pending wake request).
pub async fn consume_pending_wakes(
    client: &rocky_prism::PrismClient,
    machine: &str,
    lifecycle: &SpaceLifecycle,
    now: i64,
) -> Result<Vec<String>, String> {
    let pending = client
        .pending_micro_app_wakes(machine)
        .await
        .map_err(|e| format!("list pending micro-app wakes: {e}"))?;
    if pending.is_empty() {
        return Ok(Vec::new());
    }
    let mut woken = Vec::new();
    for space_id in pending {
        let space = match client.get_space(&space_id).await {
            Ok(Some(space)) => space,
            Ok(None) => continue,
            Err(err) => {
                eprintln!("prism-worker: wake consumer: load space {space_id}: {err}");
                continue;
            }
        };
        if space.host != machine || space.status == SPACE_DELETED {
            continue;
        }
        if let Err(err) = lifecycle.wake(&space) {
            eprintln!("prism-worker: wake consumer: wake space {space_id}: {err}");
            continue;
        }
        if let Err(err) =
            retry_unavailable(|| client.update_space_status(&space_id, SPACE_RUNNING, now)).await
        {
            eprintln!("prism-worker: wake consumer: mark space {space_id} running: {err}");
            continue;
        }
        if let Err(err) = retry_unavailable(|| {
            client.set_micro_app_space_state(
                machine,
                &space_id,
                rocky_prism::MicroAppSpaceState::Active,
            )
        })
        .await
        {
            eprintln!("prism-worker: wake consumer: mark micro-app space {space_id} active: {err}");
            continue;
        }
        woken.push(space_id);
    }
    Ok(woken)
}

// ---------------------------------------------------------------------------
// HTTP handlers (/v1/spaces)
// ---------------------------------------------------------------------------

fn refuse(status: StatusCode, code: &str, msg: impl Into<String>) -> Response {
    (status, Json(json!({"error": msg.into(), "code": code}))).into_response()
}

fn space_json(s: &SpaceRow) -> Value {
    json!({
        "id": s.id,
        "name": s.name,
        "repoUrl": s.repo_url,
        "branch": s.branch,
        "host": s.host,
        "workPath": s.work_path,
        "status": s.status,
        "flakeRef": s.flake_ref,
        "createdAt": s.created_at,
        "updatedAt": s.updated_at,
    })
}

fn storage_response(err: PrismError) -> Response {
    match err {
        PrismError::InvalidInput(m) => refuse(StatusCode::BAD_REQUEST, "invalid", m),
        PrismError::Conflict(m) => refuse(StatusCode::CONFLICT, "conflict", m),
        PrismError::NotFound => refuse(StatusCode::NOT_FOUND, "not_found", "no such space"),
        other => {
            eprintln!("prism-worker: space storage failed: {other}");
            refuse(StatusCode::SERVICE_UNAVAILABLE, "unavailable", "try again")
        }
    }
}

/// `GET /v1/spaces`: lists all non-deleted Spaces.
pub(crate) async fn list_spaces(State(state): State<AppState>) -> Response {
    match state.client.list_spaces().await {
        Ok(spaces) => Json(json!({"spaces": spaces.iter().map(space_json).collect::<Vec<_>>()}))
            .into_response(),
        Err(e) => storage_response(e),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct CreateSpaceRequest {
    #[serde(default)]
    id: String,
    name: String,
    #[serde(default)]
    repo_url: String,
    #[serde(default)]
    branch: String,
    #[serde(default)]
    host: String,
    #[serde(default)]
    work_path: String,
    #[serde(default)]
    flake_ref: String,
}

/// `POST /v1/spaces`: creates a new Space.
pub(crate) async fn create_space(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    body: Bytes,
) -> Response {
    let req: CreateSpaceRequest = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => return refuse(StatusCode::BAD_REQUEST, "invalid", format!("bad json: {e}")),
    };
    let id = if req.id.trim().is_empty() {
        format!("sp-{}", req.name.trim())
    } else {
        req.id.trim().to_owned()
    };
    if !is_valid_space_id(&id) {
        return refuse(
            StatusCode::BAD_REQUEST,
            "invalid",
            format!("invalid space id: {id:?}"),
        );
    }
    if !is_valid_space_name(&req.name) {
        return refuse(
            StatusCode::BAD_REQUEST,
            "invalid",
            format!("invalid space name: {:?}", req.name),
        );
    }
    let host = if req.host.trim().is_empty() {
        machine
    } else {
        req.host.trim().to_owned()
    };
    let work_path = if req.work_path.trim().is_empty() {
        default_space_work_path(&req.name)
    } else {
        req.work_path.trim().to_owned()
    };
    // Enforce P8 denylist on the requested work_path.
    let wp = PathBuf::from(&work_path);
    if SpacePolicy::default().is_path_denied(&wp, &wp) {
        return refuse(
            StatusCode::FORBIDDEN,
            "policy_denied",
            format!("work_path {work_path:?} is denied by P8 isolation policy"),
        );
    }

    let now = (state.now_fn)();
    let new = NewSpace {
        id,
        name: req.name,
        repo_url: req.repo_url,
        branch: req.branch,
        host,
        work_path,
        flake_ref: req.flake_ref,
    };
    match retry_unavailable(|| state.client.create_space(new.clone(), now)).await {
        Ok(space) => (
            StatusCode::CREATED,
            Json(json!({"space": space_json(&space)})),
        )
            .into_response(),
        Err(e) => storage_response(e),
    }
}

/// `GET /v1/spaces/{id}`: returns one Space.
pub(crate) async fn get_space(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    match state.client.get_space(&id).await {
        Ok(Some(space)) => Json(json!({"space": space_json(&space)})).into_response(),
        Ok(None) => storage_response(PrismError::NotFound),
        Err(e) => storage_response(e),
    }
}

/// `DELETE /v1/spaces/{id}`: marks a Space as `deleted`.
pub(crate) async fn delete_space(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let now = (state.now_fn)();
    match retry_unavailable(|| state.client.delete_space(&id, now)).await {
        Ok(space) => Json(json!({"space": space_json(&space)})).into_response(),
        Err(e) => storage_response(e),
    }
}

/// `POST /v1/spaces/{id}/suspend`: transitions a Space to `suspended`.
pub(crate) async fn suspend_space(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let now = (state.now_fn)();
    match retry_unavailable(|| state.client.update_space_status(&id, SPACE_SUSPENDED, now)).await {
        Ok(space) => Json(json!({"space": space_json(&space)})).into_response(),
        Err(e) => storage_response(e),
    }
}

/// `POST /v1/spaces/{id}/wake`: transitions a Space to `running`.
pub(crate) async fn wake_space(
    State(state): State<AppState>,
    AxumPath(id): AxumPath<String>,
) -> Response {
    let now = (state.now_fn)();
    let current = match state.client.get_space(&id).await {
        Ok(Some(s)) => s,
        Ok(None) => return storage_response(PrismError::NotFound),
        Err(e) => return storage_response(e),
    };
    if !matches!(
        current.status.as_str(),
        SPACE_CREATING | SPACE_SUSPENDED | SPACE_RUNNING
    ) {
        return refuse(
            StatusCode::CONFLICT,
            "invalid_state",
            format!("cannot wake space in status {:?}", current.status),
        );
    }
    match retry_unavailable(|| state.client.update_space_status(&id, SPACE_RUNNING, now)).await {
        Ok(space) => Json(json!({"space": space_json(&space)})).into_response(),
        Err(e) => storage_response(e),
    }
}

fn space_thread_json(t: &SpaceThreadRow) -> Value {
    json!({
        "threadId": t.thread_id,
        "spaceId": t.space_id,
        "host": t.host,
        "environmentId": t.environment_id,
        "title": t.title,
        "attachedBy": t.attached_by,
        "attachedAt": t.attached_at,
        "detached": t.detached,
        "updatedAt": t.updated_at,
    })
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct AttachThreadRequest {
    thread_id: String,
    #[serde(default)]
    host: String,
    #[serde(default)]
    environment_id: String,
    #[serde(default)]
    title: String,
}

/// `POST /v1/spaces/{id}/threads`: attaches a T3 thread to the Space (and
/// moves it from any other), the explicit association Garden shows threads
/// by. What starts or delegates a thread into a Space calls this, or
/// [`rocky_prism::PrismClient::attach_thread_to_space`] directly.
pub(crate) async fn attach_thread(
    State(state): State<AppState>,
    Extension(MachineIdentity(machine)): Extension<MachineIdentity>,
    AxumPath(id): AxumPath<String>,
    body: Bytes,
) -> Response {
    let req: AttachThreadRequest = match serde_json::from_slice(&body) {
        Ok(r) => r,
        Err(e) => return refuse(StatusCode::BAD_REQUEST, "invalid", format!("bad json: {e}")),
    };
    let attach = AttachSpaceThread {
        space_id: id,
        thread_id: req.thread_id,
        host: req.host,
        environment_id: req.environment_id,
        title: req.title,
        attached_by: machine,
    };
    let now = (state.now_fn)();
    match retry_unavailable(|| state.client.attach_thread_to_space(attach.clone(), now)).await {
        Ok(row) => Json(json!({"thread": space_thread_json(&row)})).into_response(),
        Err(e) => storage_response(e),
    }
}

/// `DELETE /v1/spaces/{id}/threads/{thread}`: detaches a thread from the Space.
pub(crate) async fn detach_thread(
    State(state): State<AppState>,
    AxumPath((id, thread)): AxumPath<(String, String)>,
) -> Response {
    let now = (state.now_fn)();
    match retry_unavailable(|| state.client.detach_thread_from_space(&id, &thread, now)).await {
        Ok(row) => Json(json!({"thread": space_thread_json(&row)})).into_response(),
        Err(PrismError::NotFound) => refuse(
            StatusCode::NOT_FOUND,
            "not_found",
            "that thread is not attached to this space",
        ),
        Err(e) => storage_response(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::machine_token;
    use axum::body::Body;
    use axum::http::Request;
    use http_body_util::BodyExt;
    use rocky_prism::PrismClient;
    use std::os::unix::fs::symlink;
    use std::sync::Arc;
    use tower::ServiceExt;

    #[test]
    fn denylist_blocks_credentials_and_siblings() {
        let tmp = tempfile::tempdir().expect("tempdir");
        let home = tmp.path().join("home-alice");
        let work = tmp.path().join("work");
        let space_a = work.join("space-a");
        let space_b = work.join("space-b");
        std::fs::create_dir_all(home.join(".ssh")).unwrap();
        std::fs::create_dir_all(home.join(".gnupg")).unwrap();
        std::fs::create_dir_all(home.join(".aws")).unwrap();
        std::fs::create_dir_all(home.join(".config/sops")).unwrap();
        std::fs::create_dir_all(&space_a).unwrap();
        std::fs::create_dir_all(&space_b).unwrap();

        let policy = SpacePolicy::new(Some(home.clone()), work.clone());

        // Allowed: inside space_a.
        assert!(!policy.is_path_denied(&space_a.join("src/main.rs"), &space_a));
        assert!(!policy.is_path_denied(Path::new("src/main.rs"), &space_a));

        // Denied: credential dirs under home.
        assert!(policy.is_path_denied(&home.join(".ssh/id_ed25519"), &space_a));
        assert!(policy.is_path_denied(&home.join(".gnupg/secring.gpg"), &space_a));
        assert!(policy.is_path_denied(&home.join(".aws/credentials"), &space_a));
        assert!(policy.is_path_denied(&home.join(".config/sops/age/keys.txt"), &space_a));

        // Denied: prism-root.key anywhere (even inside space_a).
        assert!(policy.is_path_denied(&space_a.join("prism-root.key"), &space_a));
        assert!(policy.is_path_denied(Path::new("/var/lib/prism/prism-root.key"), &space_a));

        // Denied: /etc/prism.
        assert!(policy.is_path_denied(Path::new("/etc/prism/config.json"), &space_a));

        // Denied: sibling Space and parent /work listing.
        assert!(policy.is_path_denied(&space_b, &space_a));
        assert!(policy.is_path_denied(&space_b.join("secret.txt"), &space_a));
        assert!(policy.is_path_denied(&work, &space_a));
        assert!(policy.is_path_denied(Path::new("../space-b/file"), &space_a));
    }

    #[test]
    fn denylist_blocks_symlink_escapes() {
        let tmp = tempfile::tempdir().expect("tempdir");
        let home = tmp.path().join("home-bob");
        let work = tmp.path().join("work");
        let space_a = work.join("space-a");
        let space_b = work.join("space-b");
        std::fs::create_dir_all(home.join(".ssh")).unwrap();
        std::fs::write(home.join(".ssh/id_rsa"), b"secret").unwrap();
        std::fs::create_dir_all(&space_a).unwrap();
        std::fs::create_dir_all(&space_b).unwrap();
        std::fs::write(space_b.join("notes.txt"), b"private").unwrap();

        // Symlink inside space_a pointing to ~/.ssh
        let link_ssh = space_a.join("escape-ssh");
        symlink(home.join(".ssh"), &link_ssh).unwrap();

        // Symlink inside space_a pointing to sibling space_b
        let link_sibling = space_a.join("escape-sibling");
        symlink(&space_b, &link_sibling).unwrap();

        // Symlink inside space_a pointing to /etc/prism (even if /etc/prism does not exist)
        let link_etc = space_a.join("escape-etc");
        symlink("/etc/prism", &link_etc).unwrap();

        let policy = SpacePolicy::new(Some(home), work);

        // Existing target via symlink
        assert!(policy.is_path_denied(&link_ssh.join("id_rsa"), &space_a));
        // Non-existent target via symlink
        assert!(policy.is_path_denied(&link_ssh.join("nonexistent_key"), &space_a));
        // Sibling Space via symlink
        assert!(policy.is_path_denied(&link_sibling.join("notes.txt"), &space_a));
        // /etc/prism via symlink
        assert!(policy.is_path_denied(&link_etc.join("client.json"), &space_a));
    }

    #[test]
    fn lifecycle_create_suspend_wake_delete() {
        let tmp = tempfile::tempdir().expect("tempdir");
        let work = tmp.path().join("work");
        let space_dir = work.join("demo");
        let policy = SpacePolicy::new(Some(tmp.path().join("home")), work);
        let lifecycle = SpaceLifecycle::new(policy);

        let space = SpaceRow {
            id: "sp-demo".into(),
            name: "demo".into(),
            host: "david-mb".into(),
            work_path: space_dir.display().to_string(),
            status: SPACE_CREATING.into(),
            flake_ref: "path:/work/demo#default".into(),
            ..SpaceRow::default()
        };

        let created_path = lifecycle.create(&space).expect("create");
        assert!(created_path.is_dir());

        lifecycle.suspend(&space).expect("suspend");
        assert!(created_path.join(SUSPEND_MARKER).exists());

        let nix_cmd = lifecycle.wake(&space).expect("wake");
        assert!(!created_path.join(SUSPEND_MARKER).exists());
        assert_eq!(
            nix_cmd,
            Some(vec![
                "nix".into(),
                "develop".into(),
                "path:/work/demo#default".into(),
            ])
        );

        let cmd = nix_develop_command("path:/work/demo#default", &created_path, &["bash"]);
        assert_eq!(cmd.get_program(), "nix");

        lifecycle.delete(&space).expect("delete");
        assert!(!created_path.exists());
    }

    async fn test_app() -> (tempfile::TempDir, axum::Router, String) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let key = b"test-event-key-0123456789abcdef!".to_vec();
        let token = machine_token(&key, "david-mb").expect("machine_token");
        let state = AppState::new(client, Some(key));
        (dir, crate::http::router(state), token)
    }

    #[tokio::test]
    async fn http_spaces_auth_and_lifecycle() {
        let (_dir, app, token) = test_app().await;

        // Unauthenticated request is rejected.
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/spaces")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::UNAUTHORIZED);

        // Create a Space.
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/spaces")
                    .header("authorization", format!("Bearer {token}"))
                    .header("content-type", "application/json")
                    .body(Body::from(
                        json!({
                            "id": "sp-1",
                            "name": "prism",
                            "repoUrl": "https://gitea.quickme.at/david/prism.git",
                            "branch": "main",
                            "flakeRef": ".#default"
                        })
                        .to_string(),
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["space"]["status"], SPACE_CREATING);
        assert_eq!(v["space"]["workPath"], "/work/prism");

        // Wake -> running.
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/spaces/sp-1/wake")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["space"]["status"], SPACE_RUNNING);

        // Suspend -> suspended.
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/v1/spaces/sp-1/suspend")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["space"]["status"], SPACE_SUSPENDED);

        // GET /v1/spaces/{id}
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/v1/spaces/sp-1")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // DELETE /v1/spaces/{id}
        let resp = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri("/v1/spaces/sp-1")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);

        // GET after delete -> 404.
        let resp = app
            .oneshot(
                Request::builder()
                    .uri("/v1/spaces/sp-1")
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn http_attach_and_detach_thread() {
        let (_dir, app, token) = test_app().await;
        let send = |method: &str, uri: &str, body: Option<Value>| {
            let mut b = Request::builder()
                .method(method)
                .uri(uri)
                .header("authorization", format!("Bearer {token}"));
            if body.is_some() {
                b = b.header("content-type", "application/json");
            }
            b.body(body.map_or_else(Body::empty, |v| Body::from(v.to_string())))
                .unwrap()
        };
        let resp = app
            .clone()
            .oneshot(send(
                "POST",
                "/v1/spaces",
                Some(json!({"id": "sp-1", "name": "preview"})),
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::CREATED);

        // Unknown Space -> 404.
        let resp = app
            .clone()
            .oneshot(send(
                "POST",
                "/v1/spaces/nope/threads",
                Some(json!({"threadId": "thr-1"})),
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::NOT_FOUND);

        let resp = app
            .clone()
            .oneshot(send(
                "POST",
                "/v1/spaces/sp-1/threads",
                Some(json!({"threadId": "thr-1", "environmentId": "env-mb"})),
            ))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let body = resp.into_body().collect().await.unwrap().to_bytes();
        let v: Value = serde_json::from_slice(&body).unwrap();
        assert_eq!(v["thread"]["spaceId"], "sp-1");
        assert_eq!(v["thread"]["host"], "david-mb");
        assert_eq!(v["thread"]["attachedBy"], "david-mb");

        let resp = app
            .clone()
            .oneshot(send("DELETE", "/v1/spaces/sp-1/threads/thr-1", None))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::OK);
        let resp = app
            .oneshot(send("DELETE", "/v1/spaces/sp-1/threads/thr-1", None))
            .await
            .unwrap();
        assert_eq!(resp.status(), StatusCode::NOT_FOUND);
    }

    #[tokio::test]
    async fn consume_pending_wakes_wakes_hosted_space_and_clears_request() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open_or_create"),
        );
        let work = dir.path().join("work");
        let space_dir = work.join("demo");
        let policy = SpacePolicy::new(Some(dir.path().join("home")), work);
        let lifecycle = SpaceLifecycle::new(policy);

        // Create and suspend a Space hosted on "dev-a".
        let space = client
            .create_space(
                NewSpace {
                    id: "sp-demo".into(),
                    name: "demo".into(),
                    repo_url: String::new(),
                    branch: "main".into(),
                    host: "dev-a".into(),
                    work_path: space_dir.display().to_string(),
                    flake_ref: String::new(),
                },
                1_700_000_000,
            )
            .await
            .expect("create_space");
        lifecycle.create(&space).expect("create dir");
        lifecycle.suspend(&space).expect("suspend dir");
        assert!(space_dir.join(SUSPEND_MARKER).exists());
        client
            .update_space_status("sp-demo", SPACE_SUSPENDED, 1_700_000_001)
            .await
            .expect("suspend row");

        // Register a micro-app for sp-demo, suspend it, and queue a wake request.
        let app_cfg = crate::micro_apps::parse_micro_app_config(
            "prism-app.json",
            r#"{"name":"demo","kind":"http","port":47000,"auth":"owner","space_id":"sp-demo","card":{"title":"Demo","subtitle":"App","icon":"box"}}"#,
        )
        .expect("parse micro app");
        client
            .register_micro_app("dev-a", &app_cfg)
            .await
            .expect("register");
        client
            .set_micro_app_space_state(
                "dev-a",
                "sp-demo",
                rocky_prism::MicroAppSpaceState::Suspended,
            )
            .await
            .expect("suspend micro app");
        client
            .request_micro_app_wake("dev-a", "sp-demo")
            .await
            .expect("request wake");

        // Another machine does not consume dev-a's wakes.
        let mut other_host = crate::host::HostWork::new(
            Arc::clone(&client),
            "dev-b",
            crate::host::HostT3::default(),
        );
        other_host.space_lifecycle = lifecycle.clone();
        assert!(
            other_host
                .consume_space_wakes()
                .await
                .expect("dev-b consume")
                .is_empty()
        );
        assert!(space_dir.join(SUSPEND_MARKER).exists());

        // dev-a consumes the wake request, invokes SpaceLifecycle::wake, marks
        // the Space running, and clears the pending wake.
        let mut host = crate::host::HostWork::new(
            Arc::clone(&client),
            "dev-a",
            crate::host::HostT3::default(),
        );
        host.space_lifecycle = lifecycle;
        let woken = host.consume_space_wakes().await.expect("dev-a consume");
        assert_eq!(woken, vec!["sp-demo".to_string()]);
        assert!(!space_dir.join(SUSPEND_MARKER).exists());
        assert_eq!(
            client
                .get_space("sp-demo")
                .await
                .expect("get_space")
                .expect("exists")
                .status,
            SPACE_RUNNING
        );
        assert!(
            client
                .pending_micro_app_wakes("dev-a")
                .await
                .expect("pending")
                .is_empty()
        );
    }
}
