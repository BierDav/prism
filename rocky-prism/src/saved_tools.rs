//! Saved scripts / packages as first-class tools (v1).
//!
//! Stored in Rocky (`saved_tools` and `saved_tool_revisions`) so tools sync
//! P2P over NetBird even when the cluster is down. Every save bumps `version`
//! monotonically and preserves the previous version in `saved_tool_revisions`
//! for non-destructive rollback.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use chrono::Utc;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// Maximum length of a tool name.
pub const MAX_TOOL_NAME_CHARS: usize = 64;
/// Maximum byte length of compact TypeScript source for a saved tool.
pub const MAX_TOOL_SOURCE_BYTES: usize = 128 * 1024;
/// Maximum character length of a tool description.
pub const MAX_TOOL_DESCRIPTION_CHARS: usize = 2_000;
/// Maximum character length of a TypeScript signature.
pub const MAX_TOOL_SIGNATURE_CHARS: usize = 4_000;

fn col_str(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn col_i64(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

fn parse_string_list(raw: &str) -> Vec<String> {
    serde_json::from_str::<Vec<String>>(raw).unwrap_or_default()
}

fn normalize_string_list(items: Vec<String>) -> Vec<String> {
    let mut out = Vec::new();
    for item in items {
        let trimmed = item.trim();
        if !trimmed.is_empty() && !out.iter().any(|existing: &String| existing == trimmed) {
            out.push(trimmed.to_string());
        }
    }
    out
}

/// A saved tool row in `saved_tools` or `saved_tool_revisions`.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedToolRow {
    pub name: String,
    pub version: i64,
    pub description: String,
    pub tags: Vec<String>,
    pub signature: String,
    pub scopes: Vec<String>,
    pub source: String,
    pub updated_at: i64,
    pub updated_by: String,
}

/// Input for [`PrismClient::save_saved_tool`].
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SaveToolInput {
    pub name: String,
    pub description: String,
    pub tags: Vec<String>,
    pub signature: String,
    pub scopes: Vec<String>,
    pub source: String,
    pub updated_at: i64,
    pub updated_by: String,
}

/// Validates a saved tool name: non-empty, ASCII identifier-safe (`[a-zA-Z][a-zA-Z0-9_-]*`),
/// at most [`MAX_TOOL_NAME_CHARS`] characters, and free of path separators or reserved names.
pub fn validate_tool_name(name: &str) -> Result<(), PrismError> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err(PrismError::InvalidInput(
            "Give the saved tool a name.".into(),
        ));
    }
    if trimmed != name {
        return Err(PrismError::InvalidInput(format!(
            "Tool name {name:?} must not have leading or trailing whitespace."
        )));
    }
    if trimmed.len() > MAX_TOOL_NAME_CHARS {
        return Err(PrismError::InvalidInput(format!(
            "Tool name {trimmed:?} is {} characters; at most {MAX_TOOL_NAME_CHARS}.",
            trimmed.len()
        )));
    }
    if matches!(trimmed, "index" | "index.d") {
        return Err(PrismError::InvalidInput(format!(
            "Tool name {trimmed:?} is reserved."
        )));
    }
    let mut chars = trimmed.chars();
    let first = chars.next().unwrap();
    if !first.is_ascii_alphabetic() {
        return Err(PrismError::InvalidInput(format!(
            "Tool name {trimmed:?} must start with an ASCII letter."
        )));
    }
    if !chars.all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_') {
        return Err(PrismError::InvalidInput(format!(
            "Tool name {trimmed:?} may only contain ASCII letters, digits, '-' and '_'."
        )));
    }
    Ok(())
}

fn check_and_normalize_input(mut input: SaveToolInput) -> Result<SaveToolInput, PrismError> {
    validate_tool_name(&input.name)?;
    input.description = input
        .description
        .trim()
        .chars()
        .take(MAX_TOOL_DESCRIPTION_CHARS)
        .collect();
    input.signature = input
        .signature
        .trim()
        .chars()
        .take(MAX_TOOL_SIGNATURE_CHARS)
        .collect();
    input.tags = normalize_string_list(input.tags);
    input.scopes = normalize_string_list(input.scopes);
    input.updated_by = input.updated_by.trim().to_string();
    if input.source.trim().is_empty() {
        return Err(PrismError::InvalidInput(
            "The saved tool needs TypeScript source.".into(),
        ));
    }
    if input.source.len() > MAX_TOOL_SOURCE_BYTES {
        return Err(PrismError::InvalidInput(format!(
            "The saved tool source is {} bytes; at most {MAX_TOOL_SOURCE_BYTES}.",
            input.source.len()
        )));
    }
    if input.updated_at <= 0 {
        input.updated_at = Utc::now().timestamp();
    }
    Ok(input)
}

fn saved_tool_from(row: &Row) -> SavedToolRow {
    SavedToolRow {
        name: col_str(row, "name"),
        version: col_i64(row, "version"),
        description: col_str(row, "description"),
        tags: parse_string_list(&col_str(row, "tags")),
        signature: col_str(row, "signature"),
        scopes: parse_string_list(&col_str(row, "scopes")),
        source: col_str(row, "source"),
        updated_at: col_i64(row, "updated_at"),
        updated_by: col_str(row, "updated_by"),
    }
}

fn matches_query(tool: &SavedToolRow, query_lower: &str) -> bool {
    if query_lower.is_empty() {
        return true;
    }
    tool.name.to_ascii_lowercase().contains(query_lower)
        || tool.description.to_ascii_lowercase().contains(query_lower)
        || tool.signature.to_ascii_lowercase().contains(query_lower)
        || tool
            .tags
            .iter()
            .any(|t| t.to_ascii_lowercase().contains(query_lower))
        || tool
            .scopes
            .iter()
            .any(|s| s.to_ascii_lowercase().contains(query_lower))
}

impl PrismClient {
    /// Lists all active saved tools, deduplicated by name (highest version wins)
    /// and sorted ascending by name.
    pub async fn list_saved_tools(&self) -> Result<Vec<SavedToolRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT name, version, description, tags, signature, scopes, source, updated_at, updated_by \
                 FROM saved_tools ORDER BY name ASC, version DESC, updated_at DESC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_name: BTreeMap<String, SavedToolRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let tool = saved_tool_from(&r);
            by_name
                .entry(tool.name.clone())
                .and_modify(|existing| {
                    if (tool.version, tool.updated_at) > (existing.version, existing.updated_at) {
                        *existing = tool.clone();
                    }
                })
                .or_insert(tool);
        }
        Ok(by_name.into_values().collect())
    }

    /// Fetches the active version of a saved tool by exact name.
    pub async fn get_saved_tool(&self, name: &str) -> Result<Option<SavedToolRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT name, version, description, tags, signature, scopes, source, updated_at, updated_by \
                 FROM saved_tools WHERE name = ? ORDER BY version DESC, updated_at DESC",
                params![name],
            )
            .await
            .map_err(storage_err)?;
        let mut best: Option<SavedToolRow> = None;
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let tool = saved_tool_from(&r);
            if best
                .as_ref()
                .map(|b| (tool.version, tool.updated_at) > (b.version, b.updated_at))
                .unwrap_or(true)
            {
                best = Some(tool);
            }
        }
        Ok(best)
    }

    /// Searches active saved tools case-insensitively across name, description,
    /// tags, signature, and scopes.
    pub async fn search_saved_tools(&self, query: &str) -> Result<Vec<SavedToolRow>, PrismError> {
        let q = query.trim().to_ascii_lowercase();
        let tools = self.list_saved_tools().await?;
        Ok(tools
            .into_iter()
            .filter(|tool| matches_query(tool, &q))
            .collect())
    }

    /// Lists preserved revisions for a tool, sorted ascending by version.
    pub async fn list_saved_tool_revisions(
        &self,
        name: &str,
    ) -> Result<Vec<SavedToolRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT name, version, description, tags, signature, scopes, source, updated_at, updated_by \
                 FROM saved_tool_revisions WHERE name = ? ORDER BY version ASC, updated_at DESC",
                params![name],
            )
            .await
            .map_err(storage_err)?;
        let mut by_version: BTreeMap<i64, SavedToolRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let rev = saved_tool_from(&r);
            by_version
                .entry(rev.version)
                .and_modify(|existing| {
                    if rev.updated_at > existing.updated_at {
                        *existing = rev.clone();
                    }
                })
                .or_insert(rev);
        }
        Ok(by_version.into_values().collect())
    }

    /// Saves a tool, monotonically bumping its version and preserving the
    /// previous active version in `saved_tool_revisions`.
    pub async fn save_saved_tool(&self, input: SaveToolInput) -> Result<SavedToolRow, PrismError> {
        let input = check_and_normalize_input(input)?;
        let _guard = self.alerts_lock.lock().await;

        let existing = self.get_saved_tool(&input.name).await?;
        let max_rev_version = self
            .list_saved_tool_revisions(&input.name)
            .await?
            .into_iter()
            .map(|r| r.version)
            .max()
            .unwrap_or(0);
        let next_version = existing
            .as_ref()
            .map(|e| e.version)
            .unwrap_or(0)
            .max(max_rev_version)
            + 1;

        let new_row = SavedToolRow {
            name: input.name,
            version: next_version,
            description: input.description,
            tags: input.tags,
            signature: input.signature,
            scopes: input.scopes,
            source: input.source,
            updated_at: input.updated_at,
            updated_by: input.updated_by,
        };

        let new_tags_json = serde_json::to_string(&new_row.tags)
            .map_err(|e| PrismError::Storage(e.to_string()))?;
        let new_scopes_json = serde_json::to_string(&new_row.scopes)
            .map_err(|e| PrismError::Storage(e.to_string()))?;

        let prev_record = match existing {
            Some(prev) => {
                let tags_json = serde_json::to_string(&prev.tags)
                    .map_err(|e| PrismError::Storage(e.to_string()))?;
                let scopes_json = serde_json::to_string(&prev.scopes)
                    .map_err(|e| PrismError::Storage(e.to_string()))?;
                Some((prev, tags_json, scopes_json))
            }
            None => None,
        };

        let row_to_write = new_row.clone();
        self.db
            .write(async move |tx| {
                if let Some((prev, prev_tags, prev_scopes)) = prev_record {
                    tx.execute(
                        "DELETE FROM saved_tool_revisions WHERE name = ? AND version = ?",
                        params![prev.name.as_str(), prev.version],
                    )
                    .await?;
                    tx.execute(
                        "INSERT INTO saved_tool_revisions \
                         (name, version, description, tags, signature, scopes, source, updated_at, updated_by) \
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        params![
                            prev.name.as_str(),
                            prev.version,
                            prev.description.as_str(),
                            prev_tags.as_str(),
                            prev.signature.as_str(),
                            prev_scopes.as_str(),
                            prev.source.as_str(),
                            prev.updated_at,
                            prev.updated_by.as_str(),
                        ],
                    )
                    .await?;
                }
                tx.execute(
                    "DELETE FROM saved_tools WHERE name = ?",
                    params![row_to_write.name.as_str()],
                )
                .await?;
                tx.execute(
                    "INSERT INTO saved_tools \
                     (name, version, description, tags, signature, scopes, source, updated_at, updated_by) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        row_to_write.name.as_str(),
                        row_to_write.version,
                        row_to_write.description.as_str(),
                        new_tags_json.as_str(),
                        row_to_write.signature.as_str(),
                        new_scopes_json.as_str(),
                        row_to_write.source.as_str(),
                        row_to_write.updated_at,
                        row_to_write.updated_by.as_str(),
                    ],
                )
                .await?;
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;

        Ok(new_row)
    }

    /// Rolls a saved tool back to a previously preserved `version`.
    ///
    /// Preserves the current active version in `saved_tool_revisions` and writes
    /// a new monotonic version with the target revision's metadata and source.
    pub async fn rollback_saved_tool(
        &self,
        name: &str,
        version: i64,
    ) -> Result<SavedToolRow, PrismError> {
        let _guard = self.alerts_lock.lock().await;

        let current = self
            .get_saved_tool(name)
            .await?
            .ok_or(PrismError::NotFound)?;
        if current.version == version {
            return Ok(current);
        }

        let revisions = self.list_saved_tool_revisions(name).await?;
        let target = revisions
            .iter()
            .find(|r| r.version == version)
            .cloned()
            .ok_or(PrismError::NotFound)?;

        let max_rev_version = revisions.iter().map(|r| r.version).max().unwrap_or(0);
        let next_version = current.version.max(max_rev_version) + 1;
        let now = Utc::now().timestamp();

        let rolled_back = SavedToolRow {
            name: current.name.clone(),
            version: next_version,
            description: target.description,
            tags: target.tags,
            signature: target.signature,
            scopes: target.scopes,
            source: target.source,
            updated_at: now,
            updated_by: target.updated_by,
        };

        let cur_tags_json = serde_json::to_string(&current.tags)
            .map_err(|e| PrismError::Storage(e.to_string()))?;
        let cur_scopes_json = serde_json::to_string(&current.scopes)
            .map_err(|e| PrismError::Storage(e.to_string()))?;
        let new_tags_json = serde_json::to_string(&rolled_back.tags)
            .map_err(|e| PrismError::Storage(e.to_string()))?;
        let new_scopes_json = serde_json::to_string(&rolled_back.scopes)
            .map_err(|e| PrismError::Storage(e.to_string()))?;

        let row_to_write = rolled_back.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM saved_tool_revisions WHERE name = ? AND version = ?",
                    params![current.name.as_str(), current.version],
                )
                .await?;
                tx.execute(
                    "INSERT INTO saved_tool_revisions \
                     (name, version, description, tags, signature, scopes, source, updated_at, updated_by) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        current.name.as_str(),
                        current.version,
                        current.description.as_str(),
                        cur_tags_json.as_str(),
                        current.signature.as_str(),
                        cur_scopes_json.as_str(),
                        current.source.as_str(),
                        current.updated_at,
                        current.updated_by.as_str(),
                    ],
                )
                .await?;
                tx.execute(
                    "DELETE FROM saved_tools WHERE name = ?",
                    params![row_to_write.name.as_str()],
                )
                .await?;
                tx.execute(
                    "INSERT INTO saved_tools \
                     (name, version, description, tags, signature, scopes, source, updated_at, updated_by) \
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        row_to_write.name.as_str(),
                        row_to_write.version,
                        row_to_write.description.as_str(),
                        new_tags_json.as_str(),
                        row_to_write.signature.as_str(),
                        new_scopes_json.as_str(),
                        row_to_write.source.as_str(),
                        row_to_write.updated_at,
                        row_to_write.updated_by.as_str(),
                    ],
                )
                .await?;
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;

        Ok(rolled_back)
    }

    /// Deletes a saved tool from the active table (revisions remain in history).
    pub async fn delete_saved_tool(&self, name: &str) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let existed = self.get_saved_tool(name).await?.is_some();
        if !existed {
            return Ok(false);
        }
        let name_owned = name.to_string();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM saved_tools WHERE name = ?",
                    params![name_owned.as_str()],
                )
                .await?;
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn open_test_client() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().join("db").display().to_string(), None)
            .await
            .expect("open");
        (dir, client)
    }

    #[test]
    fn validates_tool_names() {
        assert!(validate_tool_name("fetchWeather").is_ok());
        assert!(validate_tool_name("deploy-preview_v1").is_ok());
        assert!(validate_tool_name("").is_err());
        assert!(validate_tool_name("  padded").is_err());
        assert!(validate_tool_name("123bad").is_err());
        assert!(validate_tool_name("../escape").is_err());
        assert!(validate_tool_name("foo/bar").is_err());
        assert!(validate_tool_name("index").is_err());
    }

    #[tokio::test]
    async fn save_bumps_version_and_preserves_revisions() {
        let (_dir, client) = open_test_client().await;

        let v1 = client
            .save_saved_tool(SaveToolInput {
                name: "fetch-weather".into(),
                description: "Fetch forecast for a city".into(),
                tags: vec!["weather".into(), "  utility ".into(), "weather".into()],
                signature: "(args: { city: string }) => Promise<{ tempC: number }>".into(),
                scopes: vec!["net:weather".into()],
                source: "export default async ({ city }) => ({ tempC: 21 });".into(),
                updated_at: 1_700_000_000,
                updated_by: "agent-1".into(),
            })
            .await
            .expect("save v1");
        assert_eq!(v1.version, 1);
        assert_eq!(v1.tags, vec!["weather", "utility"]);

        let v2 = client
            .save_saved_tool(SaveToolInput {
                name: "fetch-weather".into(),
                description: "Fetch hourly forecast for a city".into(),
                tags: vec!["weather".into(), "hourly".into()],
                signature: "(args: { city: string; hours?: number }) => Promise<{ tempC: number }>"
                    .into(),
                scopes: vec!["net:weather".into()],
                source: "export default async ({ city, hours = 12 }) => ({ tempC: 22 });".into(),
                updated_at: 1_700_000_100,
                updated_by: "agent-2".into(),
            })
            .await
            .expect("save v2");
        assert_eq!(v2.version, 2);

        let active = client
            .get_saved_tool("fetch-weather")
            .await
            .expect("get")
            .expect("exists");
        assert_eq!(active, v2);

        let revisions = client
            .list_saved_tool_revisions("fetch-weather")
            .await
            .expect("revisions");
        assert_eq!(revisions, vec![v1]);
    }

    #[tokio::test]
    async fn search_matches_name_description_tags_and_scopes() {
        let (_dir, client) = open_test_client().await;

        client
            .save_saved_tool(SaveToolInput {
                name: "summarize-pr".into(),
                description: "Summarize pull request diff".into(),
                tags: vec!["git".into(), "review".into()],
                signature: "(args: { pr: number }) => Promise<string>".into(),
                scopes: vec!["scm:read".into()],
                source: "export default async () => 'ok';".into(),
                updated_at: 1_700_000_000,
                updated_by: "agent".into(),
            })
            .await
            .expect("save summarize-pr");

        client
            .save_saved_tool(SaveToolInput {
                name: "check-disk".into(),
                description: "Inspect host disk usage".into(),
                tags: vec!["ops".into()],
                signature: "() => Promise<{ freeGb: number }>".into(),
                scopes: vec!["host:metrics".into()],
                source: "export default async () => ({ freeGb: 42 });".into(),
                updated_at: 1_700_000_001,
                updated_by: "agent".into(),
            })
            .await
            .expect("save check-disk");

        let all = client.list_saved_tools().await.expect("list");
        assert_eq!(all.len(), 2);
        assert_eq!(all[0].name, "check-disk");
        assert_eq!(all[1].name, "summarize-pr");

        let by_tag = client.search_saved_tools("REVIEW").await.expect("search tag");
        assert_eq!(by_tag.len(), 1);
        assert_eq!(by_tag[0].name, "summarize-pr");

        let by_scope = client
            .search_saved_tools("host:metrics")
            .await
            .expect("search scope");
        assert_eq!(by_scope.len(), 1);
        assert_eq!(by_scope[0].name, "check-disk");

        let by_desc = client
            .search_saved_tools("pull request")
            .await
            .expect("search desc");
        assert_eq!(by_desc.len(), 1);
        assert_eq!(by_desc[0].name, "summarize-pr");

        let empty = client.search_saved_tools("").await.expect("search empty");
        assert_eq!(empty.len(), 2);
    }

    #[tokio::test]
    async fn rollback_restores_previous_version_monotonically() {
        let (_dir, client) = open_test_client().await;

        let v1 = client
            .save_saved_tool(SaveToolInput {
                name: "ping-service".into(),
                description: "v1 ping".into(),
                tags: vec!["ops".into()],
                signature: "(args: { url: string }) => Promise<boolean>".into(),
                scopes: vec!["net:probe".into()],
                source: "export default async () => true;".into(),
                updated_at: 1_700_000_000,
                updated_by: "alice".into(),
            })
            .await
            .expect("save v1");

        let v2 = client
            .save_saved_tool(SaveToolInput {
                name: "ping-service".into(),
                description: "v2 broken".into(),
                tags: vec!["ops".into(), "broken".into()],
                signature: "(args: { url: string }) => Promise<boolean>".into(),
                scopes: vec!["net:probe".into()],
                source: "export default async () => { throw new Error('boom'); };".into(),
                updated_at: 1_700_000_050,
                updated_by: "bob".into(),
            })
            .await
            .expect("save v2");
        assert_eq!(v2.version, 2);

        let v3 = client
            .rollback_saved_tool("ping-service", 1)
            .await
            .expect("rollback to v1");
        assert_eq!(v3.version, 3);
        assert_eq!(v3.description, v1.description);
        assert_eq!(v3.source, v1.source);
        assert_eq!(v3.tags, v1.tags);

        let active = client
            .get_saved_tool("ping-service")
            .await
            .expect("get")
            .expect("exists");
        assert_eq!(active, v3);

        let revisions = client
            .list_saved_tool_revisions("ping-service")
            .await
            .expect("revisions");
        assert_eq!(revisions.len(), 2);
        assert_eq!(revisions[0].version, 1);
        assert_eq!(revisions[1].version, 2);

        // Rolling back to a missing version returns NotFound.
        let missing = client.rollback_saved_tool("ping-service", 99).await;
        assert!(matches!(missing, Err(PrismError::NotFound)));
    }
}
