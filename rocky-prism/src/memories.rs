//! The owner's memory that every agent shares (`memories`): what one agent
//! learned (a host's quirk, a preference, where something lives) that the
//! next one should know, whichever machine, harness or thread it runs in.
//! It is personal and tied to no chat thread or harness session.
//!
//! Writes are verify-first. Every memory has a `version`; a write names the
//! version it read ([`PrismClient::upsert_memory`]'s `expected_version`) and
//! is refused with [`PrismError::Conflict`] when the memory has moved on, or
//! when it overwrites a memory without naming a version at all. So an agent
//! reads a memory, checks it still holds, and only then replaces it; it
//! never overwrites what another agent wrote in the meantime unseen.
//!
//! A delete leaves a tombstone, so a key's versions keep counting up: a
//! writer still holding version 3 of a deleted and re-created memory can't
//! overwrite the new one.
//!
//! This process checks and writes under one lock, so its own writes never
//! race. Two workers can still each accept a write of the same version
//! before they sync; then every replica keeps the same one of the two rows
//! (the newer, see [`merge`]), and the other is lost as if overwritten.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// A key's length at most, in bytes.
pub const MEMORY_KEY_MAX: usize = 128;
/// A memory's content at most, in bytes.
pub const MEMORY_CONTENT_MAX: usize = 64 << 10;
/// Tags per memory at most.
pub const MEMORY_TAGS_MAX: usize = 32;
/// A tag's length at most, in bytes.
pub const MEMORY_TAG_MAX: usize = 64;
/// Who wrote a memory, at most, in bytes.
pub const MEMORY_SOURCE_MAX: usize = 200;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MemoryRow {
    pub key: String,
    pub content: String,
    /// Lowercase, sorted, without duplicates.
    pub tags: Vec<String>,
    /// When the writer last checked that the content holds: every write.
    pub verified_at: i64,
    pub updated_at: i64,
    /// Who wrote this version: the machine, and the agent when it said
    /// (`david-mm/claude:thread-1`).
    pub source_agent: String,
    /// 1 for a new memory, one more on every write and delete.
    pub version: i64,
    /// A tombstone: the memory was deleted at `version`.
    #[serde(skip)]
    pub deleted: bool,
}

/// Letters, digits, `.`, `_`, `-` and `:`, at most [`MEMORY_KEY_MAX`]
/// bytes: a key fits in a URL path segment as it is.
pub fn is_valid_memory_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= MEMORY_KEY_MAX
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b':'))
}

/// The tags as stored: trimmed, lowercase, sorted, without duplicates or
/// empty ones; refused when one holds whitespace or is too long, or when
/// there are too many.
pub fn normalize_memory_tags(tags: &[String]) -> Result<Vec<String>, PrismError> {
    let mut out: Vec<String> = Vec::new();
    for tag in tags {
        let tag = tag.trim().to_lowercase();
        if tag.is_empty() {
            continue;
        }
        if tag.len() > MEMORY_TAG_MAX || tag.chars().any(|c| c.is_whitespace() || c.is_control()) {
            return Err(PrismError::InvalidInput(format!(
                "{tag:?} is not a valid tag: no spaces, at most {MEMORY_TAG_MAX} bytes"
            )));
        }
        out.push(tag);
    }
    out.sort();
    out.dedup();
    if out.len() > MEMORY_TAGS_MAX {
        return Err(PrismError::InvalidInput(format!(
            "at most {MEMORY_TAGS_MAX} tags"
        )));
    }
    Ok(out)
}

/// Whether `memory` holds every word of `query` (case-insensitive) in its
/// key, content or tags; an empty query matches all. How well: 0 no match,
/// otherwise 1 plus the words found in its key or tags.
fn score(memory: &MemoryRow, query: &str) -> usize {
    let key = memory.key.to_lowercase();
    let content = memory.content.to_lowercase();
    let mut score = 1;
    for word in query.split_whitespace() {
        let word = word.to_lowercase();
        let in_key_or_tags = key.contains(&word) || memory.tags.iter().any(|t| t.contains(&word));
        if in_key_or_tags {
            score += 1;
        } else if !content.contains(&word) {
            return 0;
        }
    }
    score
}

/// Merges two rows of one key, which replicas hold briefly when two
/// workers wrote it before they synced: the higher version wins; at the
/// same version, a delete, then the newer, then the larger content, so
/// every replica keeps the same row.
fn merge(have: MemoryRow, other: MemoryRow) -> MemoryRow {
    let rank = |m: &MemoryRow| (m.version, m.deleted, m.updated_at);
    match rank(&other).cmp(&rank(&have)) {
        std::cmp::Ordering::Greater => other,
        std::cmp::Ordering::Less => have,
        std::cmp::Ordering::Equal => {
            if (&other.content, &other.source_agent) > (&have.content, &have.source_agent) {
                other
            } else {
                have
            }
        }
    }
}

const COLUMNS: &str = "key, content, tags, verified_at, updated_at, source_agent, version, deleted";

fn memory_row(r: &Row) -> MemoryRow {
    let tags: String = r.get("tags").unwrap_or_default();
    MemoryRow {
        key: r.get("key").unwrap_or_default(),
        content: r.get("content").unwrap_or_default(),
        tags: serde_json::from_str(&tags).unwrap_or_default(),
        verified_at: r.get("verified_at").unwrap_or(0),
        updated_at: r.get("updated_at").unwrap_or(0),
        source_agent: r.get("source_agent").unwrap_or_default(),
        version: r.get("version").unwrap_or(0),
        deleted: r.get::<i64>("deleted").unwrap_or(0) != 0,
    }
}

fn conflict_with(key: &str, current: Option<&MemoryRow>, expected: Option<i64>) -> PrismError {
    PrismError::Conflict(match (current, expected) {
        (Some(c), None) => format!(
            "memory {key} exists at version {}: read it, check it still holds, then write with expectedVersion {}",
            c.version, c.version
        ),
        (Some(c), Some(e)) => format!(
            "memory {key} is at version {}, not {e}: someone changed it since you read it; read it again and verify before writing",
            c.version
        ),
        (None, _) => format!(
            "memory {key} does not exist (any more): write it without expectedVersion to create it"
        ),
    })
}

impl PrismClient {
    /// Every key's current row, tombstones included.
    async fn memory_rows(
        &self,
        key: Option<&str>,
    ) -> Result<BTreeMap<String, MemoryRow>, PrismError> {
        let mut rows = match key {
            Some(k) => {
                self.db
                    .query(
                        &format!("SELECT {COLUMNS} FROM memories WHERE key = ?"),
                        params![k.to_owned()],
                    )
                    .await
            }
            None => {
                self.db
                    .query(&format!("SELECT {COLUMNS} FROM memories"), params![])
                    .await
            }
        }
        .map_err(storage_err)?;
        let mut by_key: BTreeMap<String, MemoryRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = memory_row(&r);
            let merged = match by_key.remove(&row.key) {
                Some(have) => merge(have, row),
                None => row,
            };
            by_key.insert(merged.key.clone(), merged);
        }
        Ok(by_key)
    }

    /// The memory under `key`, unless there is none or it was deleted.
    pub async fn get_memory(&self, key: &str) -> Result<Option<MemoryRow>, PrismError> {
        Ok(self
            .memory_rows(Some(key))
            .await?
            .remove(key)
            .filter(|m| !m.deleted))
    }

    /// The memories holding every word of `query` in their key, content or
    /// tags (case-insensitive; an empty query: all of them): those found by
    /// their key or tags first, then the most recently written.
    pub async fn search_memories(&self, query: &str) -> Result<Vec<MemoryRow>, PrismError> {
        let mut found: Vec<(usize, MemoryRow)> = self
            .memory_rows(None)
            .await?
            .into_values()
            .filter(|m| !m.deleted)
            .filter_map(|m| {
                let s = score(&m, query);
                (s > 0).then_some((s, m))
            })
            .collect();
        found.sort_by(|(sa, a), (sb, b)| {
            sb.cmp(sa)
                .then_with(|| b.updated_at.cmp(&a.updated_at))
                .then_with(|| a.key.cmp(&b.key))
        });
        Ok(found.into_iter().map(|(_, m)| m).collect())
    }

    /// Writes the memory under `key`, verify-first: `expected_version` must
    /// be the version the caller read (refused with
    /// [`PrismError::Conflict`] otherwise). A new memory, or one that was
    /// deleted, takes `None` (or `Some(0)`); overwriting an existing one
    /// without a version is refused. Returns what it wrote: one version up.
    pub async fn upsert_memory(
        &self,
        key: &str,
        content: &str,
        tags: &[String],
        expected_version: Option<i64>,
        source_agent: &str,
        now: i64,
    ) -> Result<MemoryRow, PrismError> {
        if !is_valid_memory_key(key) {
            return Err(PrismError::InvalidInput(format!(
                "{key:?} is not a valid key: letters, digits, '.', '_', '-' and ':', at most {MEMORY_KEY_MAX} bytes"
            )));
        }
        if content.trim().is_empty() {
            return Err(PrismError::InvalidInput(
                "a memory needs content; delete it instead".into(),
            ));
        }
        if content.len() > MEMORY_CONTENT_MAX {
            return Err(PrismError::InvalidInput(format!(
                "a memory holds at most {MEMORY_CONTENT_MAX} bytes"
            )));
        }
        if source_agent.len() > MEMORY_SOURCE_MAX {
            return Err(PrismError::InvalidInput("the source is too long".into()));
        }
        let tags = normalize_memory_tags(tags)?;
        let _guard = self.memories_lock.lock().await;
        let stored = self.memory_rows(Some(key)).await?.remove(key);
        let current = stored.as_ref().filter(|m| !m.deleted);
        match (current, expected_version) {
            (Some(c), Some(e)) if c.version == e => {}
            (None, None | Some(0)) => {}
            (current, expected) => return Err(conflict_with(key, current, expected)),
        }
        let row = MemoryRow {
            key: key.to_owned(),
            content: content.to_owned(),
            tags,
            verified_at: now,
            updated_at: now,
            source_agent: source_agent.to_owned(),
            version: stored.map_or(0, |m| m.version) + 1,
            deleted: false,
        };
        self.write_memory(&row).await?;
        Ok(row)
    }

    /// Deletes the memory under `key`, if `expected_version` (when given)
    /// is still its version. Returns the version deleted; `NotFound` when
    /// there is none.
    pub async fn delete_memory(
        &self,
        key: &str,
        expected_version: Option<i64>,
        source_agent: &str,
        now: i64,
    ) -> Result<MemoryRow, PrismError> {
        let _guard = self.memories_lock.lock().await;
        let Some(current) = self
            .memory_rows(Some(key))
            .await?
            .remove(key)
            .filter(|m| !m.deleted)
        else {
            return Err(PrismError::NotFound);
        };
        if expected_version.is_some_and(|e| e != current.version) {
            return Err(conflict_with(key, Some(&current), expected_version));
        }
        let tombstone = MemoryRow {
            key: key.to_owned(),
            verified_at: 0,
            updated_at: now,
            source_agent: source_agent.to_owned(),
            version: current.version + 1,
            deleted: true,
            ..MemoryRow::default()
        };
        self.write_memory(&tombstone).await?;
        Ok(current)
    }

    /// Replaces the key's rows on this replica with `row`.
    async fn write_memory(&self, row: &MemoryRow) -> Result<(), PrismError> {
        let r = row.clone();
        let tags =
            serde_json::to_string(&r.tags).map_err(|e| PrismError::Storage(e.to_string()))?;
        self.db
            .write(async move |tx| {
                tx.execute("DELETE FROM memories WHERE key = ?", params![r.key.clone()])
                    .await?;
                let id = tx.next_id("memories").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO memories (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        id,
                        r.key,
                        r.content,
                        tags,
                        r.verified_at,
                        r.updated_at,
                        r.source_agent,
                        r.version,
                        r.deleted
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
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

    fn tags(t: &[&str]) -> Vec<String> {
        t.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn keys_and_tags() {
        for ok in [
            "a",
            "host.david-mm.gpu",
            "deploy:prism_worker",
            &"k".repeat(128),
        ] {
            assert!(is_valid_memory_key(ok), "{ok}");
        }
        for bad in ["", "a/b", "a b", "ä", &"k".repeat(129)] {
            assert!(!is_valid_memory_key(bad), "{bad}");
        }
        assert_eq!(
            normalize_memory_tags(&tags(&[" Rust ", "", "infra", "rust"])).unwrap(),
            tags(&["infra", "rust"])
        );
        assert!(normalize_memory_tags(&tags(&["two words"])).is_err());
    }

    #[test]
    fn replicas_keep_the_same_row() {
        let row = |version, deleted, updated_at, content: &str| MemoryRow {
            key: "k".into(),
            content: content.into(),
            version,
            deleted,
            updated_at,
            ..MemoryRow::default()
        };
        // The higher version wins, whatever its time.
        assert_eq!(
            merge(row(3, false, 9, "a"), row(4, false, 1, "b")).version,
            4
        );
        // At one version a delete wins, then the newer, then the larger content.
        assert!(merge(row(4, false, 9, "a"), row(4, true, 1, "")).deleted);
        assert_eq!(
            merge(row(4, false, 9, "a"), row(4, false, 5, "b")).content,
            "a"
        );
        assert_eq!(
            merge(row(4, false, 5, "a"), row(4, false, 5, "b")).content,
            "b"
        );
        assert_eq!(
            merge(row(4, false, 5, "b"), row(4, false, 5, "a")).content,
            "b"
        );
    }

    #[tokio::test]
    async fn search_finds_every_word_in_key_content_or_tags() {
        let (_dir, client) = open().await;
        client
            .upsert_memory(
                "host.david-mm",
                "The GPU is an M4 Max",
                &tags(&["hardware"]),
                None,
                "a",
                100,
            )
            .await
            .unwrap();
        client
            .upsert_memory(
                "deploy.prism",
                "Pin the worker image after a hardware change",
                &[],
                None,
                "b",
                200,
            )
            .await
            .unwrap();
        client
            .upsert_memory(
                "prefs.editor",
                "The owner edits in Zed",
                &tags(&["prefs"]),
                None,
                "c",
                300,
            )
            .await
            .unwrap();

        let keys = |found: Vec<MemoryRow>| found.into_iter().map(|m| m.key).collect::<Vec<_>>();
        // Empty: all, newest first.
        assert_eq!(
            keys(client.search_memories("").await.unwrap()),
            ["prefs.editor", "deploy.prism", "host.david-mm"]
        );
        // A tag match ranks above a newer content match.
        assert_eq!(
            keys(client.search_memories("HARDWARE").await.unwrap()),
            ["host.david-mm", "deploy.prism"]
        );
        // Every word must be found somewhere.
        assert_eq!(
            keys(client.search_memories("gpu max").await.unwrap()),
            ["host.david-mm"]
        );
        assert!(client.search_memories("gpu zed").await.unwrap().is_empty());
        // Deleted memories are not found.
        client
            .delete_memory("prefs.editor", None, "c", 400)
            .await
            .unwrap();
        assert!(client.search_memories("zed").await.unwrap().is_empty());
    }

    #[tokio::test]
    async fn writes_must_name_the_version_they_read() {
        let (_dir, client) = open().await;
        let created = client
            .upsert_memory("k", "first", &tags(&["t"]), None, "david-mm/agent-a", 100)
            .await
            .unwrap();
        assert_eq!((created.version, created.verified_at), (1, 100));

        // A blind overwrite and a stale version are refused; nothing changes.
        for expected in [None, Some(0), Some(2)] {
            let err = client
                .upsert_memory("k", "blind", &[], expected, "david-mm/agent-b", 150)
                .await
                .unwrap_err();
            assert!(
                matches!(err, PrismError::Conflict(_)),
                "{expected:?}: {err:?}"
            );
        }
        assert_eq!(client.get_memory("k").await.unwrap().unwrap(), created);

        // A write naming the version read goes through, one version up.
        let updated = client
            .upsert_memory("k", "second", &[], Some(1), "david-mm/agent-b", 200)
            .await
            .unwrap();
        assert_eq!(
            (
                updated.version,
                updated.content.as_str(),
                updated.source_agent.as_str()
            ),
            (2, "second", "david-mm/agent-b")
        );
        assert_eq!(client.get_memory("k").await.unwrap().unwrap(), updated);
        // The first agent, still holding version 1, can't write over it.
        assert!(matches!(
            client
                .upsert_memory("k", "stale", &[], Some(1), "a", 300)
                .await,
            Err(PrismError::Conflict(_))
        ));
        // A version for a memory that doesn't exist is refused too.
        assert!(matches!(
            client
                .upsert_memory("nope", "x", &[], Some(1), "a", 300)
                .await,
            Err(PrismError::Conflict(_))
        ));
        // Invalid input.
        assert!(matches!(
            client.upsert_memory("a/b", "x", &[], None, "a", 300).await,
            Err(PrismError::InvalidInput(_))
        ));
        assert!(matches!(
            client
                .upsert_memory("k", "  ", &[], Some(2), "a", 300)
                .await,
            Err(PrismError::InvalidInput(_))
        ));
    }

    #[tokio::test]
    async fn delete_leaves_a_tombstone_versions_keep_counting() {
        let (_dir, client) = open().await;
        client
            .upsert_memory("k", "v1", &[], None, "a", 100)
            .await
            .unwrap();
        client
            .upsert_memory("k", "v2", &[], Some(1), "a", 110)
            .await
            .unwrap();
        // A delete naming a stale version is refused.
        assert!(matches!(
            client.delete_memory("k", Some(1), "b", 120).await,
            Err(PrismError::Conflict(_))
        ));
        let deleted = client.delete_memory("k", Some(2), "b", 130).await.unwrap();
        assert_eq!(deleted.content, "v2");
        assert_eq!(client.get_memory("k").await.unwrap(), None);
        assert!(matches!(
            client.delete_memory("k", None, "b", 140).await,
            Err(PrismError::NotFound)
        ));
        // Re-created, it continues after the tombstone's version 3, so a
        // writer still holding version 1 or 2 can't overwrite it.
        let again = client
            .upsert_memory("k", "new", &[], None, "c", 150)
            .await
            .unwrap();
        assert_eq!(again.version, 4);
        assert!(matches!(
            client
                .upsert_memory("k", "stale", &[], Some(2), "a", 160)
                .await,
            Err(PrismError::Conflict(_))
        ));
    }
}
