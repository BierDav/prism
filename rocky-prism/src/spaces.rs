//! Isolated agent and build workspaces (`spaces`): one row per Space,
//! keyed by `id`, representing a `/work/<space>` worktree with an optional
//! pinned Nix devshell (`flake_ref`) (docs/spaces.md).
//!
//! One row per space, replaced on every status change. Because two replicas
//! may briefly hold two rows for the same `id`, reads merge them
//! deterministically: a `deleted` row always wins so a racing update cannot
//! resurrect a deleted Space; otherwise the newer `updated_at` wins.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Space is being provisioned (worktree / devshell setup).
pub const SPACE_CREATING: &str = "creating";
/// Space is active and ready for agents or builds.
pub const SPACE_RUNNING: &str = "running";
/// Space is suspended (idle, no active processes).
pub const SPACE_SUSPENDED: &str = "suspended";
/// Space is being moved to another host.
pub const SPACE_MOVING: &str = "moving";
/// Space has been deleted (tombstone).
pub const SPACE_DELETED: &str = "deleted";

/// Maximum length of a space id in bytes.
pub const SPACE_ID_MAX: usize = 128;
/// Maximum length of a space name in bytes.
pub const SPACE_NAME_MAX: usize = 64;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SpaceRow {
    pub id: String,
    pub name: String,
    pub repo_url: String,
    pub branch: String,
    pub host: String,
    /// Worktree path, canonically `/work/<space>`.
    pub work_path: String,
    /// `creating | running | suspended | moving | deleted`.
    pub status: String,
    /// Optional pinned Nix flake reference for `nix develop <flake_ref>`.
    pub flake_ref: String,
    pub created_at: i64,
    pub updated_at: i64,
}

/// Input to create a new Space via [`PrismClient::create_space`].
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct NewSpace {
    pub id: String,
    pub name: String,
    pub repo_url: String,
    pub branch: String,
    pub host: String,
    /// If empty, defaults to `/work/<name>`.
    pub work_path: String,
    pub flake_ref: String,
}

/// Returns whether `status` is one of the five valid Space lifecycle states.
pub fn is_valid_space_status(status: &str) -> bool {
    matches!(
        status,
        SPACE_CREATING | SPACE_RUNNING | SPACE_SUSPENDED | SPACE_MOVING | SPACE_DELETED
    )
}

/// Valid Space ID: ASCII alphanumeric, `-`, `_`, 1..=[`SPACE_ID_MAX`] bytes.
pub fn is_valid_space_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= SPACE_ID_MAX
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

/// Valid Space name: lowercase ASCII alphanumeric, `-`, `_`, starting with
/// an alphanumeric character, 1..=[`SPACE_NAME_MAX`] bytes. Safe as a single
/// path segment under `/work/<name>`.
pub fn is_valid_space_name(name: &str) -> bool {
    let b = name.as_bytes();
    !b.is_empty()
        && b.len() <= SPACE_NAME_MAX
        && (b[0].is_ascii_lowercase() || b[0].is_ascii_digit())
        && b.iter()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(*c, b'-' | b'_'))
}

/// Canonical worktree path for a Space name: `/work/<name>`.
pub fn default_space_work_path(name: &str) -> String {
    format!("/work/{name}")
}

const COLUMNS: &str =
    "space_id, name, repo_url, branch, host, work_path, status, flake_ref, created_at, updated_at";

fn space_row(r: &Row) -> SpaceRow {
    SpaceRow {
        id: r.get("space_id").unwrap_or_default(),
        name: r.get("name").unwrap_or_default(),
        repo_url: r.get("repo_url").unwrap_or_default(),
        branch: r.get("branch").unwrap_or_default(),
        host: r.get("host").unwrap_or_default(),
        work_path: r.get("work_path").unwrap_or_default(),
        status: r.get("status").unwrap_or_default(),
        flake_ref: r.get("flake_ref").unwrap_or_default(),
        created_at: r.get("created_at").unwrap_or(0),
        updated_at: r.get("updated_at").unwrap_or(0),
    }
}

/// Deterministic merge of two rows for the same Space `id`:
/// `deleted` always wins; otherwise the newer `updated_at` wins, with a
/// deterministic tie-break on `(status, host, work_path)`.
fn merge(have: SpaceRow, other: SpaceRow) -> SpaceRow {
    let rank = |s: &SpaceRow| (s.status == SPACE_DELETED, s.updated_at);
    match rank(&other).cmp(&rank(&have)) {
        std::cmp::Ordering::Greater => other,
        std::cmp::Ordering::Less => have,
        std::cmp::Ordering::Equal => {
            if (&other.status, &other.host, &other.work_path)
                > (&have.status, &have.host, &have.work_path)
            {
                other
            } else {
                have
            }
        }
    }
}

impl PrismClient {
    async fn space_rows(&self, id: Option<&str>) -> Result<BTreeMap<String, SpaceRow>, PrismError> {
        let mut rows = match id {
            Some(id) => {
                self.db
                    .query(
                        &format!("SELECT {COLUMNS} FROM spaces WHERE space_id = ?"),
                        params![id.to_owned()],
                    )
                    .await
            }
            None => {
                self.db
                    .query(&format!("SELECT {COLUMNS} FROM spaces"), params![])
                    .await
            }
        }
        .map_err(storage_err)?;
        let mut by_id: BTreeMap<String, SpaceRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = space_row(&r);
            let merged = match by_id.remove(&row.id) {
                Some(have) => merge(have, row),
                None => row,
            };
            by_id.insert(merged.id.clone(), merged);
        }
        Ok(by_id)
    }

    async fn write_space(&self, row: &SpaceRow) -> Result<(), PrismError> {
        let r = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM spaces WHERE space_id = ?",
                    params![r.id.clone()],
                )
                .await?;
                let row_id = tx.next_id("spaces").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO spaces (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        row_id,
                        r.id,
                        r.name,
                        r.repo_url,
                        r.branch,
                        r.host,
                        r.work_path,
                        r.status,
                        r.flake_ref,
                        r.created_at,
                        r.updated_at,
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Lists all non-deleted Spaces, newest first (tie-broken by `id`).
    pub async fn list_spaces(&self) -> Result<Vec<SpaceRow>, PrismError> {
        let mut out: Vec<SpaceRow> = self
            .space_rows(None)
            .await?
            .into_values()
            .filter(|s| s.status != SPACE_DELETED)
            .collect();
        out.sort_by(|a, b| {
            b.created_at
                .cmp(&a.created_at)
                .then_with(|| a.id.cmp(&b.id))
        });
        Ok(out)
    }

    /// Returns the Space with `id`, or `None` if it does not exist or was deleted.
    pub async fn get_space(&self, id: &str) -> Result<Option<SpaceRow>, PrismError> {
        Ok(self
            .space_rows(Some(id))
            .await?
            .remove(id)
            .filter(|s| s.status != SPACE_DELETED))
    }

    /// Creates a new Space in `creating` status.
    ///
    /// Fails with [`PrismError::InvalidInput`] on invalid `id`, `name`, `host`,
    /// or `work_path`, and with [`PrismError::Conflict`] if an active Space
    /// with the same `id` or `name` already exists.
    pub async fn create_space(&self, new: NewSpace, now: i64) -> Result<SpaceRow, PrismError> {
        if !is_valid_space_id(&new.id) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a valid space id",
                new.id
            )));
        }
        if !is_valid_space_name(&new.name) {
            return Err(PrismError::InvalidInput(format!(
                "{:?} is not a valid space name: lowercase letters, digits, '-' or '_'",
                new.name
            )));
        }
        if new.host.trim().is_empty() {
            return Err(PrismError::InvalidInput("space host is required".into()));
        }
        let work_path = if new.work_path.trim().is_empty() {
            default_space_work_path(&new.name)
        } else {
            new.work_path.trim().to_owned()
        };
        if !work_path.starts_with('/') {
            return Err(PrismError::InvalidInput(format!(
                "space work_path must be absolute: {work_path:?}"
            )));
        }

        let existing = self.space_rows(None).await?;
        if let Some(prev) = existing.get(&new.id)
            && prev.status != SPACE_DELETED
        {
            return Err(PrismError::Conflict(format!(
                "space id {:?} already exists",
                new.id
            )));
        }
        if existing
            .values()
            .any(|s| s.status != SPACE_DELETED && s.name == new.name)
        {
            return Err(PrismError::Conflict(format!(
                "space name {:?} is already in use",
                new.name
            )));
        }

        let row = SpaceRow {
            id: new.id,
            name: new.name,
            repo_url: new.repo_url,
            branch: new.branch,
            host: new.host.trim().to_owned(),
            work_path,
            status: SPACE_CREATING.to_owned(),
            flake_ref: new.flake_ref,
            created_at: now,
            updated_at: now,
        };
        self.write_space(&row).await?;
        Ok(row)
    }

    /// Updates a Space's lifecycle `status` and `updated_at` timestamp.
    ///
    /// Fails with [`PrismError::InvalidInput`] if `status` is unknown, or
    /// [`PrismError::NotFound`] if the Space does not exist or is already deleted.
    pub async fn update_space_status(
        &self,
        id: &str,
        status: &str,
        now: i64,
    ) -> Result<SpaceRow, PrismError> {
        if !is_valid_space_status(status) {
            return Err(PrismError::InvalidInput(format!(
                "{status:?} is not a valid space status"
            )));
        }
        let Some(mut row) = self
            .space_rows(Some(id))
            .await?
            .remove(id)
            .filter(|s| s.status != SPACE_DELETED)
        else {
            return Err(PrismError::NotFound);
        };
        row.status = status.to_owned();
        row.updated_at = now.max(row.updated_at);
        self.write_space(&row).await?;
        Ok(row)
    }

    /// Starts a move: `from` must host the Space and it must be `running` or
    /// `suspended`. Writes `moving` and returns the row as it was before, so
    /// a failed move can restore it ([`PrismClient::restore_space_after_move`]).
    pub async fn begin_space_move(
        &self,
        id: &str,
        from: &str,
        now: i64,
    ) -> Result<SpaceRow, PrismError> {
        let Some(before) = self
            .space_rows(Some(id))
            .await?
            .remove(id)
            .filter(|s| s.status != SPACE_DELETED)
        else {
            return Err(PrismError::NotFound);
        };
        if before.host != from {
            return Err(PrismError::Conflict(format!(
                "space {id:?} is on {:?}, not {from:?}",
                before.host
            )));
        }
        if !matches!(before.status.as_str(), SPACE_RUNNING | SPACE_SUSPENDED) {
            return Err(PrismError::Conflict(format!(
                "space {id:?} is {}: only a running or suspended Space moves",
                before.status
            )));
        }
        let mut row = before.clone();
        row.status = SPACE_MOVING.to_owned();
        row.updated_at = now.max(before.updated_at + 1);
        self.write_space(&row).await?;
        Ok(before)
    }

    /// Commits a move in one write: the Space's `host` becomes `to` and its
    /// status `running`, and every micro-app `from` registered for this Space
    /// is registered by `to` instead, so its edge route, its suspend state
    /// and its wakes follow the Space (docs/micro-apps.md).
    ///
    /// Fails with [`PrismError::Conflict`] unless the Space is `moving` on
    /// `from`.
    pub async fn commit_space_move(
        &self,
        id: &str,
        from: &str,
        to: &str,
        now: i64,
    ) -> Result<SpaceRow, PrismError> {
        let _guard = self.micro_apps_lock.lock().await;
        let Some(mut row) = self
            .space_rows(Some(id))
            .await?
            .remove(id)
            .filter(|s| s.status != SPACE_DELETED)
        else {
            return Err(PrismError::NotFound);
        };
        if row.host != from || row.status != SPACE_MOVING {
            return Err(PrismError::Conflict(format!(
                "space {id:?} is {} on {:?}, not moving from {from:?}",
                row.status, row.host
            )));
        }
        row.host = to.to_owned();
        row.status = SPACE_RUNNING.to_owned();
        row.updated_at = now.max(row.updated_at + 1);
        let mut apps = Vec::new();
        for (name, app) in self.micro_app_rows().await? {
            let Some(config) = app.config else { continue };
            if app.machine == from && config.space_id.as_deref() == Some(id) {
                let encoded = serde_json::to_string(&config)
                    .map_err(|err| PrismError::Storage(err.to_string()))?;
                apps.push((name, encoded, app.revision + 1));
            }
        }
        let r = row.clone();
        let to = to.to_owned();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM spaces WHERE space_id = ?",
                    params![r.id.clone()],
                )
                .await?;
                let row_id = tx.next_id("spaces").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO spaces (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        row_id,
                        r.id,
                        r.name,
                        r.repo_url,
                        r.branch,
                        r.host,
                        r.work_path,
                        r.status,
                        r.flake_ref,
                        r.created_at,
                        r.updated_at,
                    ],
                )
                .await?;
                for (name, config, revision) in apps {
                    tx.execute(
                        "DELETE FROM micro_apps WHERE name = ?",
                        params![name.clone()],
                    )
                    .await?;
                    let app_id = tx.next_id("micro_apps").await?;
                    tx.execute(
                        "INSERT INTO micro_apps (id, name, machine, config, revision) VALUES (?, ?, ?, ?, ?)",
                        params![app_id, name, to.clone(), config, revision],
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(row)
    }

    /// Undoes a failed move: the Space goes back to `host` with `status`
    /// (the row [`PrismClient::begin_space_move`] returned). Only a Space
    /// still `moving` on `host` is restored, so a committed move is never
    /// undone; returns `None` when there was nothing to restore.
    pub async fn restore_space_after_move(
        &self,
        before: &SpaceRow,
        now: i64,
    ) -> Result<Option<SpaceRow>, PrismError> {
        let Some(mut row) = self
            .space_rows(Some(&before.id))
            .await?
            .remove(&before.id)
            .filter(|s| s.status != SPACE_DELETED)
        else {
            return Ok(None);
        };
        if row.status != SPACE_MOVING || row.host != before.host {
            return Ok(None);
        }
        row.status = if before.status == SPACE_MOVING {
            SPACE_RUNNING.to_owned()
        } else {
            before.status.clone()
        };
        row.updated_at = now.max(row.updated_at + 1);
        self.write_space(&row).await?;
        Ok(Some(row))
    }

    /// Marks the Space with `id` as `deleted` (tombstone).
    ///
    /// Returns the deleted [`SpaceRow`], or [`PrismError::NotFound`] if it
    /// does not exist or was already deleted.
    pub async fn delete_space(&self, id: &str, now: i64) -> Result<SpaceRow, PrismError> {
        self.update_space_status(id, SPACE_DELETED, now).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn open() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open_or_create");
        (dir, client)
    }

    #[test]
    fn validates_ids_names_and_statuses() {
        assert!(is_valid_space_id("sp_01-abc"));
        assert!(!is_valid_space_id(""));
        assert!(!is_valid_space_id("bad/id"));

        assert!(is_valid_space_name("prism-dev_1"));
        assert!(!is_valid_space_name(""));
        assert!(!is_valid_space_name("-leading-dash"));
        assert!(!is_valid_space_name("Upper"));
        assert!(!is_valid_space_name("../escape"));

        for st in [
            SPACE_CREATING,
            SPACE_RUNNING,
            SPACE_SUSPENDED,
            SPACE_MOVING,
            SPACE_DELETED,
        ] {
            assert!(is_valid_space_status(st));
        }
        assert!(!is_valid_space_status("unknown"));
    }

    #[test]
    fn merge_prefers_deleted_then_newer() {
        let row = |status: &str, updated_at: i64| SpaceRow {
            id: "s1".into(),
            name: "alpha".into(),
            host: "david-mb".into(),
            work_path: "/work/alpha".into(),
            status: status.into(),
            updated_at,
            ..SpaceRow::default()
        };
        assert_eq!(
            merge(row(SPACE_RUNNING, 100), row(SPACE_DELETED, 50)).status,
            SPACE_DELETED
        );
        assert_eq!(
            merge(row(SPACE_CREATING, 10), row(SPACE_RUNNING, 20)).status,
            SPACE_RUNNING
        );
    }

    fn app(name: &str, space_id: &str) -> crate::micro_apps::MicroAppConfig {
        crate::micro_apps::MicroAppConfig {
            name: name.into(),
            kind: crate::micro_apps::MicroAppKind::Http,
            port: 47000,
            command: None,
            auth: crate::micro_apps::MicroAppAuth::Owner,
            card: crate::micro_apps::MicroAppCard {
                title: "Demo".into(),
                subtitle: String::new(),
                icon: String::new(),
            },
            space_id: Some(space_id.into()),
            ephemeral: false,
        }
    }

    async fn running_space(client: &PrismClient) -> SpaceRow {
        client
            .create_space(
                NewSpace {
                    id: "sp-m".into(),
                    name: "mover".into(),
                    host: "dev-a".into(),
                    ..NewSpace::default()
                },
                100,
            )
            .await
            .expect("create");
        client
            .update_space_status("sp-m", SPACE_RUNNING, 101)
            .await
            .expect("running")
    }

    #[tokio::test]
    async fn commit_moves_the_row_and_its_micro_apps() {
        let (_dir, client) = open().await;
        running_space(&client).await;
        client
            .register_micro_app("dev-a", &app("mover-app", "sp-m"))
            .await
            .expect("register own app");
        client
            .register_micro_app("dev-a", &app("other-app", "sp-other"))
            .await
            .expect("register other app");

        // Only the hosting machine may start a move.
        assert!(matches!(
            client.begin_space_move("sp-m", "dev-b", 102).await,
            Err(PrismError::Conflict(_))
        ));
        let before = client
            .begin_space_move("sp-m", "dev-a", 102)
            .await
            .expect("begin");
        assert_eq!(before.status, SPACE_RUNNING);
        let moving = client.get_space("sp-m").await.unwrap().unwrap();
        assert_eq!(moving.status, SPACE_MOVING);
        // A second move is refused while one is under way.
        assert!(matches!(
            client.begin_space_move("sp-m", "dev-a", 103).await,
            Err(PrismError::Conflict(_))
        ));

        let moved = client
            .commit_space_move("sp-m", "dev-a", "dev-b", 104)
            .await
            .expect("commit");
        assert_eq!(
            (moved.host.as_str(), moved.status.as_str()),
            ("dev-b", SPACE_RUNNING)
        );
        assert_eq!(client.get_space("sp-m").await.unwrap(), Some(moved));

        let registry = client.micro_app_registry().await.expect("registry");
        let machine_of = |name: &str| {
            registry
                .apps
                .iter()
                .find(|a| a.config.name == name)
                .map(|a| a.machine.clone())
        };
        assert_eq!(machine_of("mover-app").as_deref(), Some("dev-b"));
        assert_eq!(machine_of("other-app").as_deref(), Some("dev-a"));

        // A committed move is never undone, and can't be committed twice.
        assert_eq!(
            client.restore_space_after_move(&before, 105).await.unwrap(),
            None
        );
        assert!(matches!(
            client
                .commit_space_move("sp-m", "dev-a", "dev-b", 106)
                .await,
            Err(PrismError::Conflict(_))
        ));
    }

    #[tokio::test]
    async fn restore_returns_a_failed_move_to_its_host() {
        let (_dir, client) = open().await;
        running_space(&client).await;
        client
            .register_micro_app("dev-a", &app("mover-app", "sp-m"))
            .await
            .expect("register");
        let before = client
            .begin_space_move("sp-m", "dev-a", 102)
            .await
            .expect("begin");
        let restored = client
            .restore_space_after_move(&before, 103)
            .await
            .expect("restore")
            .expect("was moving");
        assert_eq!(
            (restored.host.as_str(), restored.status.as_str()),
            ("dev-a", SPACE_RUNNING)
        );
        let registry = client.micro_app_registry().await.expect("registry");
        assert_eq!(registry.apps[0].machine, "dev-a");
    }

    #[tokio::test]
    async fn space_crud_lifecycle() {
        let (_dir, client) = open().await;

        let created = client
            .create_space(
                NewSpace {
                    id: "sp-1".into(),
                    name: "prism".into(),
                    repo_url: "https://gitea.quickme.at/david/prism.git".into(),
                    branch: "main".into(),
                    host: "david-mb".into(),
                    work_path: String::new(),
                    flake_ref: "path:/work/prism#default".into(),
                },
                1000,
            )
            .await
            .expect("create_space");
        assert_eq!(created.status, SPACE_CREATING);
        assert_eq!(created.work_path, "/work/prism");

        // Duplicate id or name is rejected.
        let dup_id = client
            .create_space(
                NewSpace {
                    id: "sp-1".into(),
                    name: "other".into(),
                    host: "david-mb".into(),
                    ..NewSpace::default()
                },
                1001,
            )
            .await;
        assert!(matches!(dup_id, Err(PrismError::Conflict(_))));

        let dup_name = client
            .create_space(
                NewSpace {
                    id: "sp-2".into(),
                    name: "prism".into(),
                    host: "david-mb".into(),
                    ..NewSpace::default()
                },
                1001,
            )
            .await;
        assert!(matches!(dup_name, Err(PrismError::Conflict(_))));

        // List and get.
        let all = client.list_spaces().await.expect("list_spaces");
        assert_eq!(all.len(), 1);
        assert_eq!(all[0], created);
        assert_eq!(
            client.get_space("sp-1").await.expect("get_space"),
            Some(created.clone())
        );

        // Update status: creating -> running -> suspended.
        let running = client
            .update_space_status("sp-1", SPACE_RUNNING, 1010)
            .await
            .expect("running");
        assert_eq!(running.status, SPACE_RUNNING);
        assert_eq!(running.updated_at, 1010);

        let suspended = client
            .update_space_status("sp-1", SPACE_SUSPENDED, 1020)
            .await
            .expect("suspended");
        assert_eq!(suspended.status, SPACE_SUSPENDED);

        // Delete hides it from get & list.
        let deleted = client.delete_space("sp-1", 1030).await.expect("delete");
        assert_eq!(deleted.status, SPACE_DELETED);
        assert_eq!(
            client.get_space("sp-1").await.expect("get after delete"),
            None
        );
        assert!(
            client
                .list_spaces()
                .await
                .expect("list after delete")
                .is_empty()
        );

        // Second delete returns NotFound.
        assert!(matches!(
            client.delete_space("sp-1", 1040).await,
            Err(PrismError::NotFound)
        ));
    }
}
