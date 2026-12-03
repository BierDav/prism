//! The move package: what the source host writes and the target applies
//! (docs/spaces.md, "Moving a Space").
//!
//! One tar file with fixed member names:
//!
//! - `manifest.json`: [`Manifest`];
//! - `branch.bundle`: `git bundle` of the Space's branch relative to the
//!   remote's default branch (all of the branch's history when there is no
//!   remote default branch); missing when the branch has no commit of its own;
//! - `changes.patch`: `git diff --binary HEAD` (staged and unstaged changes
//!   of tracked files, applied unstaged on the target);
//! - `untracked.tar`: the untracked files that aren't ignored
//!   (`git ls-files --others --exclude-standard`), or every file of a Space
//!   that isn't a Git worktree;
//! - `sessions/<n>`: the native Claude Code session files of the Space's
//!   working directory.
//!
//! The target trusts none of it: member names are fixed, archive entries
//! must stay inside the Space root (no absolute paths, no `..`, no symlinks
//! out, nothing under `.git`), and every path it writes passes the P8
//! denylist ([`SpacePolicy::is_path_denied`]).

use crate::spaces::{SpaceLifecycle, SpacePolicy, canonicalize_best_effort};
use rocky_prism::SpaceRow;
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::process::Command;

pub const PACKAGE_VERSION: u32 = 1;
const MANIFEST: &str = "manifest.json";
const BUNDLE: &str = "branch.bundle";
const PATCH: &str = "changes.patch";
const UNTRACKED: &str = "untracked.tar";
const SESSIONS: &str = "sessions/";
/// The only harness whose sessions are carried (see [`HarnessHomes`]).
pub const CLAUDE_CODE: &str = "claude-code";
/// The most session files one package carries.
const MAX_SESSIONS: usize = 1000;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub version: u32,
    pub space_id: String,
    pub work_path: String,
    /// `None` for a Space that isn't a Git worktree: everything travels in
    /// `untracked.tar`.
    pub git: Option<GitManifest>,
    #[serde(default)]
    pub sessions: Vec<SessionEntry>,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitManifest {
    /// The checked-out branch; empty for a detached HEAD.
    pub branch: String,
    /// The commit HEAD names.
    pub head: String,
    /// `origin`'s URL, which the target clones; empty without `origin`.
    pub origin_url: String,
    /// The remote's default branch the bundle is relative to
    /// (`origin/main`); empty when the bundle carries the whole history.
    pub base: String,
    /// The ref the bundle holds (`refs/heads/<branch>` or `HEAD`); empty
    /// when there is no bundle (HEAD is already on `base`).
    pub bundle_ref: String,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SessionEntry {
    pub harness: String,
    /// The harness home relative to `$HOME`, e.g. `.claude`.
    pub home: String,
    /// The session file's name, e.g. `<uuid>.jsonl`.
    pub file: String,
}

/// What the source put in the package, and what it left behind.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PackReport {
    pub git: bool,
    pub commits: u64,
    pub patch_bytes: u64,
    pub untracked_files: u64,
    pub sessions: u64,
    /// Paths not carried, with the reason.
    pub skipped: Vec<String>,
}

/// What the target applied.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReceiveReport {
    pub tracked_files: u64,
    pub patched_files: u64,
    pub untracked_entries: u64,
    pub sessions: u64,
    /// Session files the target already had and kept.
    pub sessions_kept: Vec<String>,
    pub devshell_warmed: bool,
}

/// The native harness homes whose session files a move carries, relative
/// to `home` (`PRISM_HOST_HARNESS_HOMES`, comma-separated; default
/// `.claude` and T3's Claude home `.config/claude-t3`).
///
/// Only Claude Code's sessions are found by the working directory: they
/// live in `<home>/projects/<cwd with every non-alphanumeric byte as '-'>/
/// <session>.jsonl`, and the Space's path is the same on every host. Codex
/// keeps its sessions by date (`~/.codex/sessions/YYYY/MM/DD`), not by
/// directory, and T3's own thread records stay in the source's T3; neither
/// moves.
#[derive(Clone, Debug, Default)]
pub struct HarnessHomes {
    pub home: Option<PathBuf>,
    pub homes: Vec<String>,
}

pub const DEFAULT_HARNESS_HOMES: &str = ".claude,.config/claude-t3";

impl HarnessHomes {
    pub fn from_env(env: impl Fn(&str) -> Option<String>) -> Self {
        let list = env("PRISM_HOST_HARNESS_HOMES").unwrap_or_else(|| DEFAULT_HARNESS_HOMES.into());
        Self {
            home: env("HOME").filter(|h| !h.is_empty()).map(PathBuf::from),
            homes: list
                .split(',')
                .map(str::trim)
                .filter(|h| plain_relative(Path::new(h)))
                .map(str::to_owned)
                .collect(),
        }
    }

    fn project_dir(&self, home: &str, work_path: &str) -> Option<PathBuf> {
        Some(
            self.home
                .as_ref()?
                .join(home)
                .join("projects")
                .join(claude_project_dir(work_path)),
        )
    }
}

/// Claude Code's directory name for a working directory.
pub fn claude_project_dir(cwd: &str) -> String {
    cwd.chars()
        .map(|c| if c.is_ascii_alphanumeric() { c } else { '-' })
        .collect()
}

/// A relative path of normal components only (no root, `.`, `..`).
fn plain_relative(path: &Path) -> bool {
    !path.as_os_str().is_empty() && path.components().all(|c| matches!(c, Component::Normal(_)))
}

fn session_file_name(name: &str) -> bool {
    name.len() <= 200
        && name.ends_with(".jsonl")
        && !name.starts_with('.')
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

// ---------------------------------------------------------------------------
// git
// ---------------------------------------------------------------------------

fn git_command(dir: &Path) -> Command {
    let mut cmd = Command::new("git");
    cmd.arg("-C")
        .arg(dir)
        // No hooks, no ext:: transport, no prompts: the package is data.
        .args([
            "-c",
            "core.hooksPath=/dev/null",
            "-c",
            "protocol.ext.allow=never",
        ])
        .env("GIT_TERMINAL_PROMPT", "0")
        .env_remove("GIT_DIR")
        .env_remove("GIT_WORK_TREE")
        .env_remove("GIT_INDEX_FILE");
    cmd
}

fn run(mut cmd: Command, what: &str) -> Result<Vec<u8>, String> {
    let out = cmd.output().map_err(|e| format!("{what}: {e}"))?;
    if !out.status.success() {
        return Err(format!(
            "{what} failed: {}",
            String::from_utf8_lossy(&out.stderr).trim()
        ));
    }
    Ok(out.stdout)
}

fn git(dir: &Path, args: &[&str]) -> Result<Vec<u8>, String> {
    let mut cmd = git_command(dir);
    cmd.args(args);
    run(cmd, &format!("git {}", args.first().copied().unwrap_or("")))
}

fn git_text(dir: &Path, args: &[&str]) -> Result<String, String> {
    Ok(String::from_utf8_lossy(&git(dir, args)?).trim().to_owned())
}

fn git_ok(dir: &Path, args: &[&str]) -> Option<String> {
    git_text(dir, args).ok().filter(|s| !s.is_empty())
}

/// Whether `dir` is the top of a Git worktree.
fn is_git_top(dir: &Path) -> bool {
    git_ok(dir, &["rev-parse", "--show-toplevel"]).is_some_and(|top| {
        canonicalize_best_effort(Path::new(&top)) == canonicalize_best_effort(dir)
    })
}

/// A URL the target may clone: a network transport or an absolute path.
fn cloneable(url: &str) -> bool {
    let lower = url.to_ascii_lowercase();
    if url.starts_with('-') || url.contains(['\n', '\r', '\0']) {
        return false;
    }
    ["https://", "http://", "ssh://", "git://"]
        .iter()
        .any(|p| lower.starts_with(p))
        || url.starts_with('/')
        || url
            .split_once(':')
            .is_some_and(|(host, _)| !host.contains('/') && host.contains('@'))
}

// ---------------------------------------------------------------------------
// pack (source)
// ---------------------------------------------------------------------------

/// Writes the move package for `space` to `out`, with scratch files in
/// `scratch` (an empty directory the caller removes).
pub fn pack(
    space: &SpaceRow,
    homes: &HarnessHomes,
    scratch: &Path,
    out: &Path,
) -> Result<PackReport, String> {
    let wp = PathBuf::from(&space.work_path);
    if !wp.is_dir() {
        return Err(format!("{} is not a directory", wp.display()));
    }
    let mut report = PackReport::default();
    let mut manifest = Manifest {
        version: PACKAGE_VERSION,
        space_id: space.id.clone(),
        work_path: space.work_path.clone(),
        ..Manifest::default()
    };
    let bundle = scratch.join(BUNDLE);
    let untracked = scratch.join(UNTRACKED);
    let mut patch = Vec::new();

    let untracked_paths = if is_git_top(&wp) {
        report.git = true;
        let head = git_ok(&wp, &["rev-parse", "--verify", "-q", "HEAD"])
            .ok_or("the Space's branch has no commit yet")?;
        let branch = git_ok(&wp, &["symbolic-ref", "--short", "-q", "HEAD"]).unwrap_or_default();
        let origin_url = git_ok(&wp, &["remote", "get-url", "origin"]).unwrap_or_default();
        let base = if origin_url.is_empty() {
            String::new()
        } else {
            git_ok(
                &wp,
                &[
                    "rev-parse",
                    "--abbrev-ref",
                    "-q",
                    "--verify",
                    "refs/remotes/origin/HEAD",
                ],
            )
            .or_else(|| {
                ["origin/main", "origin/master"].into_iter().find_map(|b| {
                    git_ok(
                        &wp,
                        &["rev-parse", "--verify", "-q", &format!("refs/remotes/{b}")],
                    )
                    .map(|_| b.to_owned())
                })
            })
            .unwrap_or_default()
        };
        let bundle_ref = if branch.is_empty() {
            "HEAD".to_owned()
        } else {
            format!("refs/heads/{branch}")
        };
        let commits: u64 = if base.is_empty() {
            git_text(&wp, &["rev-list", "--count", "HEAD"])?
        } else {
            git_text(&wp, &["rev-list", "--count", &format!("{base}..HEAD")])?
        }
        .parse()
        .map_err(|e| format!("git rev-list --count: {e}"))?;
        report.commits = commits;
        let mut git_manifest = GitManifest {
            branch,
            head,
            origin_url,
            base: base.clone(),
            bundle_ref: String::new(),
        };
        if commits > 0 {
            let mut args = vec!["bundle", "create", "-q"];
            let bundle_s = bundle.to_string_lossy().into_owned();
            args.push(&bundle_s);
            args.push(&bundle_ref);
            let not_base = format!("^{base}");
            if !base.is_empty() {
                args.push(&not_base);
            }
            git(&wp, &args)?;
            git_manifest.bundle_ref = bundle_ref;
        }
        manifest.git = Some(git_manifest);
        patch = git(
            &wp,
            &[
                "diff",
                "--binary",
                "--no-color",
                "--no-ext-diff",
                "--no-textconv",
                "HEAD",
            ],
        )?;
        report.patch_bytes = patch.len() as u64;
        let listed = git(&wp, &["ls-files", "--others", "--exclude-standard", "-z"])?;
        listed
            .split(|b| *b == 0)
            .filter(|p| !p.is_empty())
            .map(|p| String::from_utf8_lossy(p).into_owned())
            .collect::<Vec<_>>()
    } else {
        let mut all = Vec::new();
        walk_files(&wp, Path::new(""), &mut all)?;
        all
    };

    // The untracked archive: regular files and symlinks that stay inside
    // the Space. Nested repositories, sockets and symlinks out stay behind.
    {
        let file = File::create(&untracked).map_err(|e| format!("create {UNTRACKED}: {e}"))?;
        let mut tar = tar::Builder::new(file);
        tar.follow_symlinks(false);
        for rel in untracked_paths {
            if rel.ends_with('/') {
                report
                    .skipped
                    .push(format!("{rel} (a nested Git repository)"));
                continue;
            }
            let rel_path = Path::new(&rel);
            if !plain_relative(rel_path) || under_git_dir(rel_path) {
                report
                    .skipped
                    .push(format!("{rel} (not a plain relative path)"));
                continue;
            }
            let full = wp.join(rel_path);
            let Ok(meta) = std::fs::symlink_metadata(&full) else {
                continue;
            };
            let ft = meta.file_type();
            if ft.is_symlink() {
                let target =
                    std::fs::read_link(&full).map_err(|e| format!("readlink {rel}: {e}"))?;
                if symlink_escapes(rel_path, &target) {
                    report.skipped.push(format!(
                        "{rel} (a symlink out of the Space, to {})",
                        target.display()
                    ));
                    continue;
                }
            } else if !ft.is_file() {
                report.skipped.push(format!("{rel} (not a regular file)"));
                continue;
            }
            tar.append_path_with_name(&full, rel_path)
                .map_err(|e| format!("archive {rel}: {e}"))?;
            report.untracked_files += 1;
        }
        tar.into_inner()
            .and_then(|mut f| f.flush())
            .map_err(|e| format!("write {UNTRACKED}: {e}"))?;
    }

    // Claude Code sessions of the Space's working directory.
    let mut session_files = Vec::new();
    for home in &homes.homes {
        let Some(dir) = homes.project_dir(home, &space.work_path) else {
            continue;
        };
        let Ok(entries) = std::fs::read_dir(&dir) else {
            continue;
        };
        let mut names: Vec<String> = entries
            .filter_map(Result::ok)
            .filter(|e| e.file_type().is_ok_and(|t| t.is_file()))
            .filter_map(|e| e.file_name().into_string().ok())
            .filter(|n| session_file_name(n))
            .collect();
        names.sort();
        for name in names {
            if session_files.len() >= MAX_SESSIONS {
                report
                    .skipped
                    .push(format!("{home}/projects/.../{name} (too many sessions)"));
                continue;
            }
            manifest.sessions.push(SessionEntry {
                harness: CLAUDE_CODE.into(),
                home: home.clone(),
                file: name.clone(),
            });
            session_files.push(dir.join(name));
        }
    }
    report.sessions = session_files.len() as u64;

    // The package.
    let file = File::create(out).map_err(|e| format!("create package: {e}"))?;
    let mut tar = tar::Builder::new(file);
    let manifest_json = serde_json::to_vec(&manifest).map_err(|e| e.to_string())?;
    append_bytes(&mut tar, MANIFEST, &manifest_json)?;
    if manifest
        .git
        .as_ref()
        .is_some_and(|g| !g.bundle_ref.is_empty())
    {
        append_file(&mut tar, BUNDLE, &bundle)?;
    }
    append_bytes(&mut tar, PATCH, &patch)?;
    append_file(&mut tar, UNTRACKED, &untracked)?;
    for (i, path) in session_files.iter().enumerate() {
        append_file(&mut tar, &format!("{SESSIONS}{i}"), path)?;
    }
    tar.into_inner()
        .and_then(|mut f| f.flush())
        .map_err(|e| format!("write package: {e}"))?;
    Ok(report)
}

fn append_bytes(tar: &mut tar::Builder<File>, name: &str, data: &[u8]) -> Result<(), String> {
    let mut header = tar::Header::new_gnu();
    header.set_size(data.len() as u64);
    header.set_mode(0o600);
    header.set_entry_type(tar::EntryType::Regular);
    header.set_cksum();
    tar.append_data(&mut header, name, data)
        .map_err(|e| format!("package {name}: {e}"))
}

fn append_file(tar: &mut tar::Builder<File>, name: &str, path: &Path) -> Result<(), String> {
    let mut file = File::open(path).map_err(|e| format!("open {}: {e}", path.display()))?;
    tar.append_file(name, &mut file)
        .map_err(|e| format!("package {name}: {e}"))
}

/// Every file below `dir` (relative to the Space root), symlinks not followed.
fn walk_files(root: &Path, rel: &Path, out: &mut Vec<String>) -> Result<(), String> {
    let dir = root.join(rel);
    let entries = std::fs::read_dir(&dir).map_err(|e| format!("read {}: {e}", dir.display()))?;
    for entry in entries {
        let entry = entry.map_err(|e| e.to_string())?;
        let child = rel.join(entry.file_name());
        let ft = entry.file_type().map_err(|e| e.to_string())?;
        if ft.is_dir() {
            walk_files(root, &child, out)?;
        } else {
            out.push(child.to_string_lossy().into_owned());
        }
    }
    Ok(())
}

fn under_git_dir(rel: &Path) -> bool {
    rel.components()
        .any(|c| matches!(c, Component::Normal(s) if s.eq_ignore_ascii_case(".git")))
}

/// Whether a symlink at `rel` (inside the Space) pointing to `target`
/// leaves the Space: an absolute target, or `..` past the root.
pub fn symlink_escapes(rel: &Path, target: &Path) -> bool {
    if target.has_root() || target.as_os_str().is_empty() {
        return true;
    }
    let mut depth: i64 = rel.components().count() as i64 - 1;
    for c in target.components() {
        match c {
            Component::Normal(_) => depth += 1,
            Component::CurDir => {}
            Component::ParentDir => {
                depth -= 1;
                if depth < 0 {
                    return true;
                }
            }
            Component::RootDir | Component::Prefix(_) => return true,
        }
    }
    false
}

// ---------------------------------------------------------------------------
// unpack (target)
// ---------------------------------------------------------------------------

/// Where the target unpacks: the Space policy and worktree root, the harness
/// homes it writes sessions into, and whether to warm the devshell.
#[derive(Clone, Debug)]
pub struct Receiver {
    pub lifecycle: SpaceLifecycle,
    pub homes: HarnessHomes,
    pub warm_devshell: bool,
}

/// Recreates `space`'s worktree at its path from the package at `package`,
/// with scratch files in `scratch`. The path must not exist yet. On any
/// failure everything this wrote is removed again.
pub fn unpack(
    receiver: &Receiver,
    space: &SpaceRow,
    package: &Path,
    scratch: &Path,
) -> Result<ReceiveReport, String> {
    let wp = receiver.lifecycle.validate_work_path(space)?;
    if std::fs::symlink_metadata(&wp).is_ok() {
        return Err(format!(
            "{} already exists on this host; remove it before moving the Space here",
            wp.display()
        ));
    }
    let (manifest, sessions) = read_package(package, scratch)?;
    if manifest.version != PACKAGE_VERSION {
        return Err(format!(
            "package version {} is not {PACKAGE_VERSION}",
            manifest.version
        ));
    }
    // The row, not the package, says where the Space lives.
    if manifest.space_id != space.id {
        return Err("the package is for another Space".into());
    }
    let mut written_sessions = Vec::new();
    let result = apply(
        receiver,
        space,
        &wp,
        &manifest,
        &sessions,
        scratch,
        &mut written_sessions,
    );
    if result.is_err() {
        let _ = std::fs::remove_dir_all(&wp);
        for path in written_sessions {
            let _ = std::fs::remove_file(path);
        }
    }
    result
}

/// Copies the package's members to `scratch` under names this picks, never
/// the archive's.
fn read_package(package: &Path, scratch: &Path) -> Result<(Manifest, Vec<PathBuf>), String> {
    let file = File::open(package).map_err(|e| format!("open package: {e}"))?;
    let mut archive = tar::Archive::new(file);
    let mut manifest = None;
    let mut sessions = std::collections::BTreeMap::new();
    for entry in archive
        .entries()
        .map_err(|e| format!("read package: {e}"))?
    {
        let mut entry = entry.map_err(|e| format!("read package: {e}"))?;
        if entry.header().entry_type() != tar::EntryType::Regular {
            return Err("the package holds something other than files".into());
        }
        let name = entry
            .path()
            .map_err(|e| format!("read package: {e}"))?
            .to_string_lossy()
            .into_owned();
        let dest = match name.as_str() {
            MANIFEST => {
                let mut raw = Vec::new();
                entry
                    .by_ref()
                    .take(1 << 20)
                    .read_to_end(&mut raw)
                    .map_err(|e| format!("read manifest: {e}"))?;
                manifest = Some(
                    serde_json::from_slice::<Manifest>(&raw)
                        .map_err(|e| format!("bad manifest: {e}"))?,
                );
                continue;
            }
            BUNDLE | PATCH | UNTRACKED => scratch.join(&name),
            _ => {
                let index = name
                    .strip_prefix(SESSIONS)
                    .and_then(|n| n.parse::<usize>().ok())
                    .filter(|n| *n < MAX_SESSIONS)
                    .ok_or_else(|| format!("unexpected package member {name:?}"))?;
                let dest = scratch.join(format!("session-{index}"));
                sessions.insert(index, dest.clone());
                dest
            }
        };
        let mut out = File::create(&dest).map_err(|e| format!("stage {name}: {e}"))?;
        std::io::copy(&mut entry, &mut out).map_err(|e| format!("stage {name}: {e}"))?;
    }
    let manifest = manifest.ok_or("the package has no manifest")?;
    if manifest.sessions.len() > MAX_SESSIONS {
        return Err("the package has too many sessions".into());
    }
    let sessions = (0..manifest.sessions.len())
        .map(|i| {
            sessions
                .remove(&i)
                .ok_or_else(|| format!("the package lacks session {i}"))
        })
        .collect::<Result<Vec<_>, _>>()?;
    Ok((manifest, sessions))
}

/// Rejects a path the target would write unless it is a plain relative path
/// outside `.git` that stays in the Space and passes the P8 denylist.
fn check_write(policy: &SpacePolicy, wp: &Path, rel: &Path) -> Result<PathBuf, String> {
    if !plain_relative(rel) {
        return Err(format!(
            "{} is not a plain relative path in the Space",
            rel.display()
        ));
    }
    if under_git_dir(rel) {
        return Err(format!("{} is inside .git", rel.display()));
    }
    let dest = wp.join(rel);
    if policy.is_path_denied(&dest, wp) {
        return Err(format!("{} is denied by the P8 policy", rel.display()));
    }
    // A symlink already in the Space (tracked, or written earlier) must not
    // carry the write out of it.
    if !canonicalize_best_effort(&dest).starts_with(canonicalize_best_effort(wp)) {
        return Err(format!("{} leads out of the Space", rel.display()));
    }
    Ok(dest)
}

fn apply(
    receiver: &Receiver,
    space: &SpaceRow,
    wp: &Path,
    manifest: &Manifest,
    sessions: &[PathBuf],
    scratch: &Path,
    written_sessions: &mut Vec<PathBuf>,
) -> Result<ReceiveReport, String> {
    let policy = &receiver.lifecycle.policy;
    let mut report = ReceiveReport::default();
    if let Some(parent) = wp.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("create {}: {e}", parent.display()))?;
    }

    if let Some(g) = &manifest.git {
        if !g.origin_url.is_empty() && !cloneable(&g.origin_url) {
            return Err(format!("won't clone {:?}", g.origin_url));
        }
        // A local remote is read like any other path: never a sibling
        // Space or a credential directory.
        if g.origin_url.starts_with('/') && policy.is_path_denied(Path::new(&g.origin_url), wp) {
            return Err(format!(
                "won't clone {:?}: denied by the P8 policy",
                g.origin_url
            ));
        }
        if !g.base.is_empty() && g.origin_url.is_empty() {
            return Err("a base branch without a remote".into());
        }
        if g.head.len() < 40 || !g.head.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("the package's HEAD is not a commit id".into());
        }
        let parent = wp.parent().unwrap_or(Path::new("/"));
        if !g.branch.is_empty()
            && git_ok(parent, &["check-ref-format", "--branch", &g.branch]).is_none()
        {
            return Err(format!("{:?} is not a branch name", g.branch));
        }
        if !g.base.is_empty() {
            let wp_s = wp.to_string_lossy().into_owned();
            git(
                parent,
                &["clone", "-q", "--no-checkout", "--", &g.origin_url, &wp_s],
            )?;
        } else {
            std::fs::create_dir(wp).map_err(|e| format!("create {}: {e}", wp.display()))?;
            git(wp, &["init", "-q"])?;
            if !g.origin_url.is_empty() {
                git(wp, &["remote", "add", "origin", &g.origin_url])?;
            }
        }
        if !g.bundle_ref.is_empty() {
            if g.bundle_ref != "HEAD" && !g.bundle_ref.starts_with("refs/heads/") {
                return Err(format!("unexpected bundle ref {:?}", g.bundle_ref));
            }
            let bundle = scratch.join(BUNDLE);
            let bundle_s = bundle.to_string_lossy().into_owned();
            git(
                wp,
                &[
                    "fetch",
                    "-q",
                    "--no-tags",
                    &bundle_s,
                    &format!("+{}:refs/prism-move/head", g.bundle_ref),
                ],
            )?;
        }
        git(wp, &["cat-file", "-e", &format!("{}^{{commit}}", g.head)]).map_err(|_| {
            "the Space's commit is neither in the bundle nor on the remote".to_string()
        })?;
        // Every tracked path passes the policy before anything is checked out.
        let tracked = git(wp, &["ls-tree", "-r", "-z", "--name-only", &g.head])?;
        for path in tracked.split(|b| *b == 0).filter(|p| !p.is_empty()) {
            let rel = String::from_utf8_lossy(path).into_owned();
            check_write(policy, wp, Path::new(&rel))?;
            report.tracked_files += 1;
        }
        if g.branch.is_empty() {
            git(wp, &["checkout", "-q", "--detach", &g.head])?;
        } else {
            git(wp, &["checkout", "-q", "-B", &g.branch, &g.head])?;
            let upstream = format!("refs/remotes/origin/{}", g.branch);
            if git_ok(wp, &["rev-parse", "--verify", "-q", &upstream]).is_some() {
                let _ = git(
                    wp,
                    &[
                        "branch",
                        "-q",
                        &format!("--set-upstream-to=origin/{}", g.branch),
                        &g.branch,
                    ],
                );
            }
        }
        let _ = git(wp, &["update-ref", "-d", "refs/prism-move/head"]);

        let patch = scratch.join(PATCH);
        if std::fs::metadata(&patch).is_ok_and(|m| m.len() > 0) {
            let patch_s = patch.to_string_lossy().into_owned();
            let numstat = git(wp, &["apply", "--numstat", "-z", &patch_s])?;
            for path in numstat_paths(&numstat) {
                check_write(policy, wp, Path::new(&path))?;
                report.patched_files += 1;
            }
            git(wp, &["apply", "--binary", "--whitespace=nowarn", &patch_s])?;
        }
    } else {
        std::fs::create_dir(wp).map_err(|e| format!("create {}: {e}", wp.display()))?;
    }

    report.untracked_entries = unpack_untracked(policy, wp, &scratch.join(UNTRACKED))?;

    // Sessions go to the same harness home under this host's $HOME, in the
    // directory of the same working directory.
    for (entry, staged) in manifest.sessions.iter().zip(sessions) {
        if entry.harness != CLAUDE_CODE
            || !receiver.homes.homes.contains(&entry.home)
            || !session_file_name(&entry.file)
        {
            return Err(format!(
                "won't write session {:?} in {:?}",
                entry.file, entry.home
            ));
        }
        let dir = receiver
            .homes
            .project_dir(&entry.home, &space.work_path)
            .ok_or("no $HOME for the harness sessions")?;
        let dest = dir.join(&entry.file);
        if policy.is_path_denied(&dest, wp) {
            return Err(format!("{} is denied by the P8 policy", dest.display()));
        }
        if std::fs::symlink_metadata(&dest).is_ok() {
            report.sessions_kept.push(entry.file.clone());
            continue;
        }
        std::fs::create_dir_all(&dir).map_err(|e| format!("create {}: {e}", dir.display()))?;
        std::fs::copy(staged, &dest).map_err(|e| format!("write {}: {e}", dest.display()))?;
        written_sessions.push(dest);
        report.sessions += 1;
    }

    if receiver.warm_devshell && !space.flake_ref.trim().is_empty() {
        let mut cmd = crate::spaces::nix_develop_command(space.flake_ref.trim(), wp, &["true"]);
        run_quiet(&mut cmd, "nix develop")?;
        report.devshell_warmed = true;
    }
    Ok(report)
}

fn run_quiet(cmd: &mut Command, what: &str) -> Result<(), String> {
    let out = cmd.output().map_err(|e| format!("{what}: {e}"))?;
    if out.status.success() {
        Ok(())
    } else {
        let err = String::from_utf8_lossy(&out.stderr);
        let tail: String = err.lines().rev().take(5).collect::<Vec<_>>().join(" / ");
        Err(format!("{what} failed: {tail}"))
    }
}

/// The paths `git apply --numstat -z` names: `added\tdeleted\tpath\0`, or
/// for a rename `added\tdeleted\t\0from\0to\0`.
pub fn numstat_paths(raw: &[u8]) -> Vec<String> {
    let mut tokens = raw
        .split(|b| *b == 0)
        .map(|t| String::from_utf8_lossy(t).into_owned());
    let mut out = Vec::new();
    while let Some(token) = tokens.next() {
        if token.is_empty() {
            continue;
        }
        let path = token.splitn(3, '\t').nth(2).unwrap_or("").to_owned();
        if path.is_empty() {
            out.extend(tokens.next());
            out.extend(tokens.next());
        } else {
            out.push(path);
        }
    }
    out
}

/// Writes the untracked archive's entries into the Space. Each entry is a
/// regular file, a directory or a symlink that stays inside the Space;
/// anything else fails the move.
pub fn unpack_untracked(policy: &SpacePolicy, wp: &Path, archive: &Path) -> Result<u64, String> {
    let file = File::open(archive).map_err(|e| format!("open {UNTRACKED}: {e}"))?;
    let mut archive = tar::Archive::new(file);
    archive.set_preserve_mtime(true);
    let mut count = 0;
    for entry in archive
        .entries()
        .map_err(|e| format!("read {UNTRACKED}: {e}"))?
    {
        let mut entry = entry.map_err(|e| format!("read {UNTRACKED}: {e}"))?;
        let rel = entry
            .path()
            .map_err(|e| format!("read {UNTRACKED}: {e}"))?
            .into_owned();
        let kind = entry.header().entry_type();
        match kind {
            tar::EntryType::Regular | tar::EntryType::Directory => {}
            tar::EntryType::Symlink => {
                let target = entry
                    .link_name()
                    .map_err(|e| format!("read {UNTRACKED}: {e}"))?
                    .ok_or_else(|| format!("{} is a symlink without a target", rel.display()))?;
                if symlink_escapes(&rel, &target) {
                    return Err(format!(
                        "{} is a symlink out of the Space ({})",
                        rel.display(),
                        target.display()
                    ));
                }
            }
            other => {
                return Err(format!(
                    "{} is a {other:?} entry, not a file, directory or symlink",
                    rel.display()
                ));
            }
        }
        let dest = check_write(policy, wp, &rel)?;
        if let Some(parent) = dest.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("create {}: {e}", parent.display()))?;
        }
        // Never write through something already there: a symlink at `dest`
        // would carry a file elsewhere.
        if kind != tar::EntryType::Directory
            && let Ok(meta) = std::fs::symlink_metadata(&dest)
        {
            if meta.is_dir() {
                return Err(format!("{} is a directory in the Space", rel.display()));
            }
            std::fs::remove_file(&dest).map_err(|e| format!("replace {}: {e}", rel.display()))?;
        }
        entry
            .unpack(&dest)
            .map_err(|e| format!("write {}: {e}", rel.display()))?;
        count += 1;
    }
    Ok(count)
}
