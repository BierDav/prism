//! The top-level T3 threads running on every host (`running_threads`), for
//! the apps' Assistant page (docs/prism-api.md, "Threads").
//!
//! The same scans that follow finished turns (`worker/src/threads.rs`) write
//! them: the leader for the T3s no `prism host` scans, each `prism host` for
//! its own. A row is one thread a scan listed as active (running, about to,
//! or waiting for the owner), with the host it runs on and its project. Only
//! threads of their own, never subagents or delegated work.
//!
//! A scan rewrites a row when something the apps show changed, or when it
//! last confirmed it [`RUNNING_THREAD_REFRESH_SECS`] ago, and deletes the
//! rows of its routes that it no longer lists. A row nobody confirmed for
//! [`RUNNING_THREAD_STALE_SECS`] (its host and the leader both lost its T3)
//! is no longer shown, and pruned.
//!
//! `project_icons` holds the favicon T3 shows for a project that has no icon
//! chosen in T3 (the file T3 finds in its workspace, `faviconPath`), as the
//! scans fetch it from T3 (`assets.createUrl`): one row per Prism project ID,
//! checked again at most every [`PROJECT_ICON_CHECK_SECS`]. A favicon over
//! [`PROJECT_ICON_MAX_BYTES`] is not kept (Rocky's frames are small); the apps
//! then draw T3's other icon.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

/// A scan confirms an unchanged row this often.
pub const RUNNING_THREAD_REFRESH_SECS: i64 = 5 * 60;
/// A row not confirmed for this long is not shown.
pub const RUNNING_THREAD_STALE_SECS: i64 = 15 * 60;
/// A project's favicon is asked for again at most this often.
pub const PROJECT_ICON_CHECK_SECS: i64 = 60 * 60;
/// The largest favicon kept, in bytes (base64 in the row: about 4/3 of it).
pub const PROJECT_ICON_MAX_BYTES: usize = 48 * 1024;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct RunningThreadRow {
    pub thread_id: String,
    /// The T3 environment the thread lives in (opens it).
    pub environment_id: String,
    /// The machine the thread runs on.
    pub host: String,
    /// The machine whose T3 the scan called, and the environment link it
    /// called through (empty: that machine's own T3).
    pub client: String,
    pub via: String,
    /// Prism's project ID (`repo:<canonical key>` or
    /// `host:<machine>/<T3 project ID>`, as `GET /v1/projects`), and its
    /// name; both empty for a thread without a project.
    pub project_id: String,
    pub project_name: String,
    /// The icon chosen for the project in T3 (its `projectIcon`, JSON:
    /// `{"kind": "emoji" | "monogram" | "lucide", …}`); empty: none chosen.
    pub project_icon: String,
    pub title: String,
    /// T3's status: `preparing`, `queued`, `starting`, `running` or `waiting`.
    pub status: String,
    /// T3's times of the thread (Unix seconds; 0 unknown).
    pub created_at: i64,
    pub updated_at: i64,
    /// When a scan last confirmed it.
    pub seen_at: i64,
}

impl RunningThreadRow {
    /// Whether the apps would show `other` differently.
    pub fn same_view(&self, other: &RunningThreadRow) -> bool {
        self.environment_id == other.environment_id
            && self.host == other.host
            && self.project_id == other.project_id
            && self.project_name == other.project_name
            && self.project_icon == other.project_icon
            && self.title == other.title
            && self.status == other.status
            && self.created_at == other.created_at
    }

    /// Confirmed recently enough to show.
    pub fn fresh_at(&self, now: i64) -> bool {
        now - self.seen_at <= RUNNING_THREAD_STALE_SECS
    }

    /// The route the scan reached it through (`client\0via`).
    pub fn route(&self) -> String {
        format!("{}\x00{}", self.client, self.via)
    }
}

const COLUMNS: &str = "thread_id, environment_id, host, client, via, project_id, project_name, \
    project_icon, title, status, created_at, updated_at, seen_at";

fn running_row(r: &Row) -> RunningThreadRow {
    RunningThreadRow {
        thread_id: r.get("thread_id").unwrap_or_default(),
        environment_id: r.get("environment_id").unwrap_or_default(),
        host: r.get("host").unwrap_or_default(),
        client: r.get("client").unwrap_or_default(),
        via: r.get("via").unwrap_or_default(),
        project_id: r.get("project_id").unwrap_or_default(),
        project_name: r.get("project_name").unwrap_or_default(),
        project_icon: r.get("project_icon").unwrap_or_default(),
        title: r.get("title").unwrap_or_default(),
        status: r.get("status").unwrap_or_default(),
        created_at: r.get("created_at").unwrap_or(0),
        updated_at: r.get("updated_at").unwrap_or(0),
        seen_at: r.get("seen_at").unwrap_or(0),
    }
}

impl PrismClient {
    /// The scanner's latest metadata for a thread, even if it is now stale.
    pub async fn get_running_thread_row(
        &self,
        thread_id: &str,
    ) -> Result<Option<RunningThreadRow>, PrismError> {
        let mut rows = self.db.query(
            &format!("SELECT {COLUMNS} FROM running_threads WHERE thread_id = ? ORDER BY seen_at DESC, host DESC LIMIT 1"),
            params![thread_id.to_owned()],
        ).await.map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .as_ref()
            .map(running_row))
    }

    /// Every row, the newest confirmation per thread, stale ones too.
    pub async fn list_running_thread_rows(&self) -> Result<Vec<RunningThreadRow>, PrismError> {
        let mut rows = self
            .db
            .query(&format!("SELECT {COLUMNS} FROM running_threads"), params![])
            .await
            .map_err(storage_err)?;
        let mut by_thread: BTreeMap<String, RunningThreadRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = running_row(&r);
            match by_thread.get(&row.thread_id) {
                Some(have) if (have.seen_at, &have.host) >= (row.seen_at, &row.host) => {}
                _ => {
                    by_thread.insert(row.thread_id.clone(), row);
                }
            }
        }
        Ok(by_thread.into_values().collect())
    }

    /// The single host's row for `thread_id` at `now`, if one is known.
    /// When rows from different hosts in the fresh window claim the same
    /// thread (or conflicting stale rows when none are fresh), returns
    /// [`PrismError::Conflict`] instead of picking a winner.
    pub async fn running_thread_for_owner(
        &self,
        thread_id: &str,
        now: i64,
    ) -> Result<Option<RunningThreadRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {COLUMNS} FROM running_threads WHERE thread_id = ?"),
                params![thread_id.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        let mut all = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            all.push(running_row(&r));
        }
        if all.is_empty() {
            return Ok(None);
        }
        let fresh: Vec<RunningThreadRow> =
            all.iter().filter(|r| r.fresh_at(now)).cloned().collect();
        let candidates = if fresh.is_empty() { all } else { fresh };
        let hosts: BTreeSet<&str> = candidates.iter().map(|r| r.host.as_str()).collect();
        if hosts.len() > 1 {
            let names: Vec<&str> = hosts.into_iter().collect();
            return Err(PrismError::Conflict(format!(
                "Multiple hosts claim thread {thread_id}: {}.",
                names.join(", ")
            )));
        }
        Ok(candidates.into_iter().max_by_key(|r| r.seen_at))
    }

    /// The threads the apps show: confirmed within
    /// [`RUNNING_THREAD_STALE_SECS`], the newest thread first (by start, so
    /// the list doesn't reorder while they run).
    pub async fn list_running_threads(
        &self,
        now: i64,
    ) -> Result<Vec<RunningThreadRow>, PrismError> {
        let mut rows: Vec<RunningThreadRow> = self
            .list_running_thread_rows()
            .await?
            .into_iter()
            .filter(|r| r.fresh_at(now))
            .collect();
        rows.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| a.thread_id.cmp(&b.thread_id))
        });
        Ok(rows)
    }

    /// Writes `save` (each replacing its thread's rows) and deletes the
    /// threads in `remove`, in one transaction. Nothing to do: no write.
    pub async fn apply_running_threads(
        &self,
        save: &[RunningThreadRow],
        remove: &[String],
    ) -> Result<(), PrismError> {
        if save.is_empty() && remove.is_empty() {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        let (save, remove) = (save.to_vec(), remove.to_vec());
        self.db
            .write(async move |tx| {
                for id in &remove {
                    tx.execute(
                        "DELETE FROM running_threads WHERE thread_id = ?",
                        params![id.clone()],
                    )
                    .await?;
                }
                for r in &save {
                    let r = r.clone();
                    tx.execute(
                        "DELETE FROM running_threads WHERE thread_id = ?",
                        params![r.thread_id.clone()],
                    )
                    .await?;
                    let id = tx.next_id("running_threads").await?;
                    tx.execute(
                        &format!(
                            "INSERT INTO running_threads (id, {COLUMNS}) \
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        ),
                        params![
                            id,
                            r.thread_id,
                            r.environment_id,
                            r.host,
                            r.client,
                            r.via,
                            r.project_id,
                            r.project_name,
                            r.project_icon,
                            r.title,
                            r.status,
                            r.created_at,
                            r.updated_at,
                            r.seen_at
                        ],
                    )
                    .await?;
                }
                Ok::<(), rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// Forgets rows nobody confirmed since `before`.
    pub async fn prune_running_threads(&self, before: i64) -> Result<(), PrismError> {
        let stale = self
            .list_running_thread_rows()
            .await?
            .into_iter()
            .any(|r| r.seen_at < before);
        if !stale {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM running_threads WHERE seen_at < ?",
                    params![before],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }
}

/// A project's favicon as T3 serves it (`project_icons`).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProjectIconRow {
    /// Prism's project ID (`repo:…` or `host:<machine>/…`).
    pub project_id: String,
    /// T3's `fileRevision` of the file; changes with its contents.
    pub revision: String,
    /// Its media type (`image/png`, `image/svg+xml`, `image/x-icon`, …).
    pub mime: String,
    /// The file, base64; empty when there is none or it was too large.
    pub data: String,
    /// When a scan last asked T3 for it.
    pub checked_at: i64,
}

const ICON_COLUMNS: &str = "project_id, revision, mime, data, checked_at";

impl PrismClient {
    /// Every project's favicon row, the latest check per project.
    pub async fn list_project_icons(&self) -> Result<Vec<ProjectIconRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {ICON_COLUMNS} FROM project_icons"),
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_project: BTreeMap<String, ProjectIconRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = ProjectIconRow {
                project_id: r.get("project_id").unwrap_or_default(),
                revision: r.get("revision").unwrap_or_default(),
                mime: r.get("mime").unwrap_or_default(),
                data: r.get("data").unwrap_or_default(),
                checked_at: r.get("checked_at").unwrap_or(0),
            };
            match by_project.get(&row.project_id) {
                Some(have)
                    if (have.checked_at, &have.revision) >= (row.checked_at, &row.revision) => {}
                _ => {
                    by_project.insert(row.project_id.clone(), row);
                }
            }
        }
        Ok(by_project.into_values().collect())
    }

    /// The favicon of `project_id`, if one is kept.
    pub async fn project_icon(
        &self,
        project_id: &str,
    ) -> Result<Option<ProjectIconRow>, PrismError> {
        Ok(self
            .list_project_icons()
            .await?
            .into_iter()
            .find(|r| r.project_id == project_id && !r.data.is_empty()))
    }

    /// Replaces the project's favicon row.
    pub async fn save_project_icon(&self, row: &ProjectIconRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let r = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM project_icons WHERE project_id = ?",
                    params![r.project_id.clone()],
                )
                .await?;
                let id = tx.next_id("project_icons").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO project_icons (id, {ICON_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?)"
                    ),
                    params![id, r.project_id, r.revision, r.mime, r.data, r.checked_at],
                )
                .await
                .map(drop)
            })
            .await
            .map_err(storage_err)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: i64 = 1_800_000_000;

    async fn open() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open_or_create");
        (dir, client)
    }

    fn row(id: &str, created_at: i64, seen_at: i64) -> RunningThreadRow {
        RunningThreadRow {
            thread_id: id.into(),
            environment_id: "env-mb".into(),
            host: "david-mb".into(),
            client: "david-mb".into(),
            title: format!("Title {id}"),
            status: "running".into(),
            created_at,
            updated_at: created_at,
            seen_at,
            ..RunningThreadRow::default()
        }
    }

    #[tokio::test]
    async fn saves_replace_deletes_remove_and_stale_rows_hide() {
        let (_dir, c) = open().await;
        c.apply_running_threads(
            &[
                row("a", NOW - 50, NOW),
                row("b", NOW - 10, NOW),
                row("old", NOW, NOW - 3600),
            ],
            &[],
        )
        .await
        .unwrap();
        let ids = |rows: Vec<RunningThreadRow>| -> Vec<String> {
            rows.into_iter().map(|r| r.thread_id).collect()
        };
        // Newest first; the one nobody confirmed for an hour is hidden.
        assert_eq!(ids(c.list_running_threads(NOW).await.unwrap()), ["b", "a"]);

        let mut waiting = row("a", NOW - 50, NOW + 30);
        waiting.status = "waiting".into();
        c.apply_running_threads(&[waiting], &["b".into()])
            .await
            .unwrap();
        let shown = c.list_running_threads(NOW + 30).await.unwrap();
        assert_eq!(ids(shown.clone()), ["a"]);
        assert_eq!(shown[0].status, "waiting");
        // One row per thread: the save replaced the old one.
        assert_eq!(c.list_running_thread_rows().await.unwrap().len(), 2);

        c.prune_running_threads(NOW - RUNNING_THREAD_STALE_SECS)
            .await
            .unwrap();
        assert_eq!(ids(c.list_running_thread_rows().await.unwrap()), ["a"]);
    }

    #[tokio::test]
    async fn project_icons_keep_the_latest_check() {
        let (_dir, c) = open().await;
        assert_eq!(c.project_icon("repo:x/prism").await.unwrap(), None);
        let icon = ProjectIconRow {
            project_id: "repo:x/prism".into(),
            revision: "r1".into(),
            mime: "image/png".into(),
            data: "iVBORw0KGgo=".into(),
            checked_at: NOW,
        };
        c.save_project_icon(&icon).await.unwrap();
        assert_eq!(
            c.project_icon("repo:x/prism").await.unwrap(),
            Some(icon.clone())
        );
        // Gone from the workspace: the row stays, without a picture.
        c.save_project_icon(&ProjectIconRow {
            data: String::new(),
            checked_at: NOW + 60,
            ..icon
        })
        .await
        .unwrap();
        assert_eq!(c.project_icon("repo:x/prism").await.unwrap(), None);
        assert_eq!(c.list_project_icons().await.unwrap().len(), 1);
    }

    #[test]
    fn only_what_the_apps_show_counts_as_a_change() {
        let a = row("a", NOW, NOW);
        let mut later = a.clone();
        later.seen_at = NOW + 60;
        later.updated_at = NOW + 60;
        later.via = "env-relay".into();
        later.client = "david-server".into();
        assert!(a.same_view(&later));
        later.status = "waiting".into();
        assert!(!a.same_view(&later));
        assert!(a.fresh_at(NOW + RUNNING_THREAD_STALE_SECS));
        assert!(!a.fresh_at(NOW + RUNNING_THREAD_STALE_SECS + 1));
    }

    #[tokio::test]
    async fn conflicting_hosts_in_fresh_window_are_refused() {
        let (_dir, c) = open().await;
        let insert = |r: RunningThreadRow| {
            let db = c.db.clone();
            async move {
                db.write(async move |tx| {
                    let id = tx.next_id("running_threads").await?;
                    tx.execute(
                        &format!(
                            "INSERT INTO running_threads (id, {COLUMNS}) \
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        ),
                        params![
                            id,
                            r.thread_id,
                            r.environment_id,
                            r.host,
                            r.client,
                            r.via,
                            r.project_id,
                            r.project_name,
                            r.project_icon,
                            r.title,
                            r.status,
                            r.created_at,
                            r.updated_at,
                            r.seen_at
                        ],
                    )
                    .await
                    .map(drop)
                })
                .await
                .unwrap();
            }
        };

        // Two different hosts in the fresh window claiming one thread: refused.
        let mut a = row("dup", NOW - 30, NOW);
        a.host = "david-mm".into();
        let mut b = row("dup", NOW - 30, NOW - 10);
        b.host = "david-server".into();
        insert(a).await;
        insert(b).await;
        assert!(matches!(
            c.running_thread_for_owner("dup", NOW).await,
            Err(PrismError::Conflict(_))
        ));

        // One fresh row and one stale row from another host: the fresh host wins.
        let mut fresh_host = row("moved", NOW - 30, NOW);
        fresh_host.host = "david-mm".into();
        let mut stale_host = row("moved", NOW - 30, NOW - RUNNING_THREAD_STALE_SECS - 10);
        stale_host.host = "david-server".into();
        insert(fresh_host).await;
        insert(stale_host).await;
        let owner = c
            .running_thread_for_owner("moved", NOW)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(owner.host, "david-mm");

        // Two fresh rows from the same host: newest seen_at wins.
        let mut older = row("same", NOW - 30, NOW - 5);
        older.host = "david-mm".into();
        let mut newer = row("same", NOW - 30, NOW);
        newer.host = "david-mm".into();
        insert(older).await;
        insert(newer).await;
        let owner = c
            .running_thread_for_owner("same", NOW)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(owner.host, "david-mm");
        assert_eq!(owner.seen_at, NOW);

        // Two stale rows from different hosts when none are fresh: also refused.
        let mut sa = row(
            "stale-dup",
            NOW - 3000,
            NOW - RUNNING_THREAD_STALE_SECS - 10,
        );
        sa.host = "david-mm".into();
        let mut sb = row(
            "stale-dup",
            NOW - 3000,
            NOW - RUNNING_THREAD_STALE_SECS - 20,
        );
        sb.host = "david-server".into();
        insert(sa).await;
        insert(sb).await;
        assert!(matches!(
            c.running_thread_for_owner("stale-dup", NOW).await,
            Err(PrismError::Conflict(_))
        ));
    }
}
