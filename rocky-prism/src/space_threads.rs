//! Which T3 thread belongs to which Space (`space_threads`): an explicit,
//! replicated association written where a thread is started in or attached
//! to a Space, never guessed from titles or request text (ADR 0002).
//!
//! One row per thread, keyed by `thread_id`: a thread belongs to at most one
//! Space, so attaching it elsewhere moves it. Every change replaces the row;
//! `detached` makes it a tombstone. Two replicas may briefly hold two rows
//! for the same thread, so reads keep the newest `updated_at` (ties: the
//! tombstone, then the larger `space_id`).
//!
//! The host side writes it with [`PrismClient::attach_thread_to_space`]:
//! the worker's `POST /v1/spaces/{id}/threads` (worker/src/spaces.rs) and
//! anything that delegates a thread into a Space call that one function.
//! [`PrismClient::space_thread_views`] joins the association with what the
//! replica knows about each thread (T3's `running_threads` from the scans,
//! Prism's `agents`, the hosts' reported `threads`, the leader's
//! `thread_finishes`, the `hosts`' T3 environments)
//! so a thread started directly in T3 shows as well as one Prism launched.

use crate::client::{PrismClient, storage_err};
use crate::spaces::SPACE_DELETED;
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Maximum length of a thread id in bytes.
pub const SPACE_THREAD_ID_MAX: usize = 256;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceThreadRow {
    pub thread_id: String,
    pub space_id: String,
    /// The machine whose T3 runs the thread.
    pub host: String,
    /// That T3's environment, for `t3-thread://v2/<env>/<thread>` links.
    /// Empty: the `hosts` row's environment fills it in on read.
    pub environment_id: String,
    /// The thread's title when it was attached; the live title wins on read.
    pub title: String,
    /// Who attached it (a machine, device or `prism`).
    pub attached_by: String,
    pub attached_at: i64,
    pub detached: bool,
    pub updated_at: i64,
}

/// Input to [`PrismClient::attach_thread_to_space`].
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AttachSpaceThread {
    pub space_id: String,
    pub thread_id: String,
    /// Empty: the Space's host.
    pub host: String,
    pub environment_id: String,
    pub title: String,
    pub attached_by: String,
}

/// A thread attached to a Space, joined with what the replica knows about it.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceThreadView {
    pub space_id: String,
    pub thread_id: String,
    pub host: String,
    pub environment_id: String,
    pub title: String,
    /// `running`, T3's status of the last turn (`completed`, `failed`, …),
    /// Prism's agent state, or empty when nothing is known.
    pub status: String,
    pub running: bool,
    pub attached_at: i64,
    /// The newest of the attachment's and the thread's own updates.
    pub updated_at: i64,
}

/// Valid thread id: 1..=[`SPACE_THREAD_ID_MAX`] bytes of printable ASCII
/// without spaces or `/` (T3's ids include `:`, e.g. `mcp:launch:abc`).
pub fn is_valid_space_thread_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= SPACE_THREAD_ID_MAX
        && id.bytes().all(|b| b.is_ascii_graphic() && b != b'/')
}

const COLUMNS: &str = "thread_id, space_id, host, environment_id, title, attached_by, attached_at, detached, updated_at";

fn space_thread_row(r: &Row) -> SpaceThreadRow {
    let detached: i64 = r.get("detached").unwrap_or(0);
    SpaceThreadRow {
        thread_id: r.get("thread_id").unwrap_or_default(),
        space_id: r.get("space_id").unwrap_or_default(),
        host: r.get("host").unwrap_or_default(),
        environment_id: r.get("environment_id").unwrap_or_default(),
        title: r.get("title").unwrap_or_default(),
        attached_by: r.get("attached_by").unwrap_or_default(),
        attached_at: r.get("attached_at").unwrap_or(0),
        detached: detached != 0,
        updated_at: r.get("updated_at").unwrap_or(0),
    }
}

/// Deterministic merge of two rows for the same thread.
fn merge(have: SpaceThreadRow, other: SpaceThreadRow) -> SpaceThreadRow {
    let rank = |r: &SpaceThreadRow| (r.updated_at, r.detached, r.space_id.clone());
    if rank(&other) > rank(&have) {
        other
    } else {
        have
    }
}

impl PrismClient {
    async fn space_thread_rows(&self) -> Result<BTreeMap<String, SpaceThreadRow>, PrismError> {
        let mut rows = self
            .db
            .query(&format!("SELECT {COLUMNS} FROM space_threads"), params![])
            .await
            .map_err(storage_err)?;
        let mut by_thread: BTreeMap<String, SpaceThreadRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = space_thread_row(&r);
            let merged = match by_thread.remove(&row.thread_id) {
                Some(have) => merge(have, row),
                None => row,
            };
            by_thread.insert(merged.thread_id.clone(), merged);
        }
        Ok(by_thread)
    }

    async fn write_space_thread(&self, row: &SpaceThreadRow) -> Result<(), PrismError> {
        let r = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM space_threads WHERE thread_id = ?",
                    params![r.thread_id.clone()],
                )
                .await?;
                let row_id = tx.next_id("space_threads").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO space_threads (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        row_id,
                        r.thread_id,
                        r.space_id,
                        r.host,
                        r.environment_id,
                        r.title,
                        r.attached_by,
                        r.attached_at,
                        r.detached,
                        r.updated_at,
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Attaches `thread_id` to the Space `space_id`, moving it from any
    /// other Space. Call it wherever a thread is started in a Space or
    /// delegated into one.
    ///
    /// Fails with [`PrismError::InvalidInput`] on an invalid thread id and
    /// [`PrismError::NotFound`] when the Space does not exist or was deleted.
    pub async fn attach_thread_to_space(
        &self,
        attach: AttachSpaceThread,
        now: i64,
    ) -> Result<SpaceThreadRow, PrismError> {
        let thread_id = attach.thread_id.trim().to_owned();
        if !is_valid_space_thread_id(&thread_id) {
            return Err(PrismError::InvalidInput(format!(
                "{thread_id:?} is not a valid thread id"
            )));
        }
        let Some(space) = self.get_space(attach.space_id.trim()).await? else {
            return Err(PrismError::NotFound);
        };
        let prev = self.space_thread_rows().await?.remove(&thread_id);
        let host = match attach.host.trim() {
            "" => space.host.clone(),
            host => host.to_owned(),
        };
        let attached_at = match &prev {
            Some(p) if !p.detached && p.space_id == space.id => p.attached_at,
            _ => now,
        };
        let row = SpaceThreadRow {
            thread_id,
            space_id: space.id,
            host,
            environment_id: attach.environment_id.trim().to_owned(),
            title: attach.title.trim().to_owned(),
            attached_by: attach.attached_by,
            attached_at,
            detached: false,
            updated_at: prev.map_or(now, |p| now.max(p.updated_at + 1)),
        };
        self.write_space_thread(&row).await?;
        Ok(row)
    }

    /// Detaches `thread_id` from the Space `space_id`.
    ///
    /// Fails with [`PrismError::NotFound`] when the thread is not attached
    /// to that Space.
    pub async fn detach_thread_from_space(
        &self,
        space_id: &str,
        thread_id: &str,
        now: i64,
    ) -> Result<SpaceThreadRow, PrismError> {
        let Some(mut row) = self
            .space_thread_rows()
            .await?
            .remove(thread_id)
            .filter(|r| !r.detached && r.space_id == space_id)
        else {
            return Err(PrismError::NotFound);
        };
        row.detached = true;
        row.updated_at = now.max(row.updated_at + 1);
        self.write_space_thread(&row).await?;
        Ok(row)
    }

    /// Every attached thread (no tombstones), newest attachment first.
    pub async fn list_space_threads(&self) -> Result<Vec<SpaceThreadRow>, PrismError> {
        let mut out: Vec<SpaceThreadRow> = self
            .space_thread_rows()
            .await?
            .into_values()
            .filter(|r| !r.detached)
            .collect();
        out.sort_by(|a, b| {
            b.attached_at
                .cmp(&a.attached_at)
                .then_with(|| a.thread_id.cmp(&b.thread_id))
        });
        Ok(out)
    }

    /// The attached threads of live Spaces, each joined with its title,
    /// status and T3 environment from the replica's other tables (T3's own
    /// `running_threads` confirmed by `now` first); most recently updated
    /// first.
    pub async fn space_thread_views(&self, now: i64) -> Result<Vec<SpaceThreadView>, PrismError> {
        let attached = self.list_space_threads().await?;
        if attached.is_empty() {
            return Ok(Vec::new());
        }
        let live: BTreeMap<String, String> = self
            .list_spaces()
            .await?
            .into_iter()
            .filter(|s| s.status != SPACE_DELETED)
            .map(|s| (s.id, s.host))
            .collect();
        let agents: BTreeMap<String, crate::phase3::AgentRow> = self
            .list_agents()
            .await?
            .into_iter()
            .map(|a| (a.thread_id.clone(), a))
            .collect();
        let finishes: BTreeMap<String, crate::presence::ThreadFinishRow> = self
            .list_thread_finishes(&[])
            .await?
            .into_iter()
            .map(|f| (f.thread_id.clone(), f))
            .collect();
        let live_t3: BTreeMap<String, crate::running_threads::RunningThreadRow> = self
            .list_running_threads(now)
            .await?
            .into_iter()
            .map(|t| (t.thread_id.clone(), t))
            .collect();
        let running = self.reported_threads().await?;
        let environments = self.host_environments().await?;

        let mut out: Vec<SpaceThreadView> = attached
            .into_iter()
            .filter(|r| live.contains_key(&r.space_id))
            .map(|r| {
                let agent = agents.get(&r.thread_id);
                let finish = finishes.get(&r.thread_id);
                let report = running.get(&(r.host.clone(), r.thread_id.clone()));
                let t3 = live_t3.get(&r.thread_id);
                let first = |vals: [Option<&str>; 5]| {
                    vals.into_iter()
                        .flatten()
                        .find(|v| !v.is_empty())
                        .unwrap_or_default()
                        .to_owned()
                };
                let title = first([
                    t3.map(|t| t.title.as_str()),
                    report.map(|t| t.0.as_str()),
                    finish.map(|f| f.title.as_str()),
                    agent.map(|a| a.title.as_str()),
                    Some(r.title.as_str()),
                ]);
                let environment_id = first([
                    Some(r.environment_id.as_str()),
                    t3.map(|t| t.environment_id.as_str()),
                    agent.map(|a| a.environment_id.as_str()),
                    finish.map(|f| f.environment_id.as_str()),
                    environments.get(&r.host).map(String::as_str),
                ]);
                let is_running = t3.is_some()
                    || report.is_some_and(|t| t.1)
                    || finish.is_some_and(|f| f.state == "active");
                let status = if let Some(t) = t3.filter(|t| !t.status.is_empty()) {
                    // T3's own: `running`, `waiting` (for the owner), `queued`, …
                    t.status.clone()
                } else if is_running {
                    "running".to_owned()
                } else {
                    first([
                        None,
                        finish.map(|f| f.status.as_str()),
                        agent.map(|a| a.run_status.as_str()),
                        agent.map(|a| a.state.as_str()),
                        None,
                    ])
                };
                let updated_at = [
                    Some(r.updated_at),
                    t3.map(|t| t.updated_at),
                    report.map(|t| t.2),
                    finish.map(|f| f.updated_at),
                    agent.map(|a| a.updated_at),
                ]
                .into_iter()
                .flatten()
                .max()
                .unwrap_or(r.updated_at);
                SpaceThreadView {
                    space_id: r.space_id,
                    thread_id: r.thread_id,
                    host: r.host,
                    environment_id,
                    title,
                    status,
                    running: is_running,
                    attached_at: r.attached_at,
                    updated_at,
                }
            })
            .collect();
        out.sort_by(|a, b| {
            b.updated_at
                .cmp(&a.updated_at)
                .then_with(|| a.thread_id.cmp(&b.thread_id))
        });
        Ok(out)
    }

    /// The hosts' reported threads: `(host, thread) -> (title, running, updated_at)`.
    async fn reported_threads(
        &self,
    ) -> Result<BTreeMap<(String, String), (String, bool, i64)>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT host, thread_id, title, running, updated_at FROM threads",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut out: BTreeMap<(String, String), (String, bool, i64)> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let host: String = r.get("host").unwrap_or_default();
            let thread: String = r.get("thread_id").unwrap_or_default();
            let running: i64 = r.get("running").unwrap_or(0);
            let updated_at: i64 = r.get("updated_at").unwrap_or(0);
            let entry = (r.get("title").unwrap_or_default(), running != 0, updated_at);
            match out.get(&(host.clone(), thread.clone())) {
                Some(have) if have.2 >= updated_at => {}
                _ => {
                    out.insert((host, thread), entry);
                }
            }
        }
        Ok(out)
    }

    /// Each host's T3 environment from its newest report.
    async fn host_environments(&self) -> Result<BTreeMap<String, String>, PrismError> {
        let mut rows = self
            .db
            .query("SELECT name, seen_at, environment_id FROM hosts", params![])
            .await
            .map_err(storage_err)?;
        let mut newest: BTreeMap<String, (i64, String)> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let name: String = r.get("name").unwrap_or_default();
            let seen_at: i64 = r.get("seen_at").unwrap_or(0);
            let env: String = r.get("environment_id").unwrap_or_default();
            if env.is_empty() {
                continue;
            }
            match newest.get(&name) {
                Some(have) if have.0 >= seen_at => {}
                _ => {
                    newest.insert(name, (seen_at, env));
                }
            }
        }
        Ok(newest.into_iter().map(|(k, v)| (k, v.1)).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::spaces::{NewSpace, SPACE_RUNNING};

    async fn open() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open_or_create");
        (dir, client)
    }

    async fn space(client: &PrismClient, id: &str, name: &str, host: &str) {
        client
            .create_space(
                NewSpace {
                    id: id.into(),
                    name: name.into(),
                    host: host.into(),
                    ..NewSpace::default()
                },
                100,
            )
            .await
            .expect("create space");
        client
            .update_space_status(id, SPACE_RUNNING, 101)
            .await
            .expect("running");
    }

    #[test]
    fn validates_thread_ids() {
        assert!(is_valid_space_thread_id("thr-42"));
        assert!(is_valid_space_thread_id("mcp:launch:abc"));
        assert!(!is_valid_space_thread_id(""));
        assert!(!is_valid_space_thread_id("a b"));
        assert!(!is_valid_space_thread_id("a/b"));
    }

    #[tokio::test]
    async fn attach_move_and_detach() {
        let (_dir, client) = open().await;
        space(&client, "sp-a", "preview", "dev-a").await;
        space(&client, "sp-b", "preview-api", "dev-a").await;

        let missing = client
            .attach_thread_to_space(
                AttachSpaceThread {
                    space_id: "nope".into(),
                    thread_id: "t1".into(),
                    ..AttachSpaceThread::default()
                },
                200,
            )
            .await;
        assert!(matches!(missing, Err(PrismError::NotFound)));

        let row = client
            .attach_thread_to_space(
                AttachSpaceThread {
                    space_id: "sp-a".into(),
                    thread_id: "t1".into(),
                    title: "Fix preview-api tests".into(),
                    attached_by: "dev-a".into(),
                    ..AttachSpaceThread::default()
                },
                200,
            )
            .await
            .expect("attach");
        assert_eq!(row.host, "dev-a", "defaults to the Space's host");

        // Moving it to the other Space leaves it in exactly one.
        client
            .attach_thread_to_space(
                AttachSpaceThread {
                    space_id: "sp-b".into(),
                    thread_id: "t1".into(),
                    ..AttachSpaceThread::default()
                },
                200,
            )
            .await
            .expect("move");
        let all = client.list_space_threads().await.expect("list");
        assert_eq!(all.len(), 1);
        assert_eq!(all[0].space_id, "sp-b");

        assert!(matches!(
            client.detach_thread_from_space("sp-a", "t1", 300).await,
            Err(PrismError::NotFound)
        ));
        client
            .detach_thread_from_space("sp-b", "t1", 300)
            .await
            .expect("detach");
        assert!(client.list_space_threads().await.expect("list").is_empty());
    }

    #[tokio::test]
    async fn views_join_finishes_and_host_environment() {
        let (_dir, client) = open().await;
        space(&client, "sp-a", "preview", "dev-a").await;
        // A thread started directly in T3: Prism has no agent row for it,
        // only the leader's finished-thread watch.
        client
            .save_thread_finish(&crate::presence::ThreadFinishRow {
                thread_id: "t3-direct".into(),
                environment_id: "env-a".into(),
                host: "dev-a".into(),
                title: "Tune the preview build".into(),
                state: "sent".into(),
                status: "completed".into(),
                finished_at: 250,
                updated_at: 260,
                ..Default::default()
            })
            .await
            .expect("finish");
        client
            .attach_thread_to_space(
                AttachSpaceThread {
                    space_id: "sp-a".into(),
                    thread_id: "t3-direct".into(),
                    ..AttachSpaceThread::default()
                },
                200,
            )
            .await
            .expect("attach");
        let views = client.space_thread_views(1_000).await.expect("views");
        assert_eq!(views.len(), 1);
        assert_eq!(views[0].title, "Tune the preview build");
        assert_eq!(views[0].status, "completed");
        assert_eq!(views[0].environment_id, "env-a");
        assert!(!views[0].running);
        assert_eq!(views[0].updated_at, 260);

        // Running again: T3's own running thread (the scans' `running_threads`)
        // wins while it is fresh.
        client
            .apply_running_threads(
                &[crate::running_threads::RunningThreadRow {
                    thread_id: "t3-direct".into(),
                    environment_id: "env-a".into(),
                    host: "dev-a".into(),
                    title: "Tune the preview build, again".into(),
                    status: "waiting".into(),
                    updated_at: 900,
                    seen_at: 950,
                    ..Default::default()
                }],
                &[],
            )
            .await
            .expect("running thread");
        let views = client.space_thread_views(1_000).await.expect("views");
        assert_eq!(views[0].title, "Tune the preview build, again");
        assert_eq!(views[0].status, "waiting");
        assert!(views[0].running);
        assert_eq!(views[0].updated_at, 900);
        // Long after its last confirmation it no longer counts.
        let stale = client
            .space_thread_views(950 + crate::running_threads::RUNNING_THREAD_STALE_SECS + 1)
            .await
            .expect("views");
        assert_eq!(stale[0].status, "completed");

        // A deleted Space's threads drop out.
        client.delete_space("sp-a", 300).await.expect("delete");
        assert!(
            client
                .space_thread_views(1_000)
                .await
                .expect("views")
                .is_empty()
        );
    }
}
