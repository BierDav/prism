//! Isolated agent and build workspaces (`spaces`): one row per Space,
//! keyed by `id`, representing a `/work/<space>` worktree with an optional
//! pinned Nix devshell (`flake_ref`) (docs/spaces.md).
//!
//! One row per space, replaced on every status change. Because two replicas
//! may briefly hold two rows for the same `id`, reads merge them
//! deterministically: a `deleted` row always wins so a racing update cannot
//! resurrect a deleted Space; otherwise the newer `updated_at` wins.

use crate::client::{PrismClient, storage_err};
use crate::sqlite::{Row, params};
use crate::types::PrismError;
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
        while let Some(r) = rows.next().map_err(storage_err)? {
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
            .write(move |tx| {
                tx.execute(
                    "DELETE FROM spaces WHERE space_id = ?",
                    params![r.id.clone()],
                )
                ?;
                let row_id = tx.next_id("spaces")?;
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
            host: "demo-mb".into(),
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

    #[tokio::test]
    async fn space_crud_lifecycle() {
        let (_dir, client) = open().await;

        let created = client
            .create_space(
                NewSpace {
                    id: "sp-1".into(),
                    name: "prism".into(),
                    repo_url: "https://gitea.example.org/demo/prism.git".into(),
                    branch: "main".into(),
                    host: "demo-mb".into(),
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
                    host: "demo-mb".into(),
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
                    host: "demo-mb".into(),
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
