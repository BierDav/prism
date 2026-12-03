//! Saved tools (docs/proposals/agent-platform.md, "Platform primitives",
//! item 7): small TypeScript scripts the owner's agents save once and call
//! again by name through `prism.tools.run(name, args)`. They live in Rocky
//! alone, so they sync between hosts over NetBird while Gitea or the cluster
//! is down.
//!
//! - `saved_tools`: each tool's head, one row per name (a save replaces it;
//!   a delete leaves a tombstone, which a later save of the name replaces).
//! - `saved_tool_revisions`: every version ever saved, for rollback.
//!
//! Versions only grow: a save, and a rollback too, writes the next version
//! (a rollback copies the old revision's content into it), so a version
//! names one content for good. Two replicas saving the same name at once may
//! both write the same next version; reads then take the latest write.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// The longest source a saved tool may have: compact TS, no bundled
/// dependencies.
pub const MAX_SOURCE_BYTES: usize = 64 * 1024;
/// The longest signature.
pub const MAX_SIGNATURE_BYTES: usize = 4 * 1024;
const MAX_NAME_CHARS: usize = 64;
const MAX_DESCRIPTION_CHARS: usize = 2_000;
const MAX_TAGS: usize = 16;
const MAX_TAG_CHARS: usize = 32;
const MAX_SCOPES: usize = 32;
const MAX_SCOPE_CHARS: usize = 64;

/// Names a tool can't take: TS/JS reserved words (it becomes an exported
/// binding) and the files `prism host` writes next to the wrappers.
const RESERVED_NAMES: &[&str] = &[
    "await",
    "break",
    "case",
    "catch",
    "class",
    "const",
    "continue",
    "debugger",
    "default",
    "delete",
    "do",
    "else",
    "enum",
    "export",
    "extends",
    "false",
    "finally",
    "for",
    "function",
    "if",
    "implements",
    "import",
    "in",
    "index",
    "instanceof",
    "interface",
    "let",
    "new",
    "null",
    "package",
    "private",
    "protected",
    "public",
    "return",
    "static",
    "super",
    "switch",
    "this",
    "throw",
    "true",
    "try",
    "typeof",
    "undefined",
    "var",
    "void",
    "while",
    "with",
    "yield",
];

/// One version of a saved tool.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedTool {
    pub name: String,
    pub version: i64,
    pub description: String,
    pub tags: Vec<String>,
    /// The TS function type of the tool, such as
    /// `(args: { repo: string }) => Promise<{ open: number }>`.
    pub signature: String,
    /// What the tool may reach, checked at `prism.tools.run` time.
    pub scopes: Vec<String>,
    pub source: String,
    pub updated_at: i64,
    pub updated_by: String,
    /// A tombstone (heads only).
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub deleted: bool,
}

/// What a save writes; the version, time and author come from the save.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedToolDraft {
    pub name: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub tags: Vec<String>,
    pub signature: String,
    #[serde(default)]
    pub scopes: Vec<String>,
    pub source: String,
}

fn invalid(msg: impl Into<String>) -> PrismError {
    PrismError::InvalidInput(msg.into())
}

/// Whether `name` can name a saved tool: a TS identifier that starts with a
/// lowercase letter (letters, digits, `_`), at most 64 characters, and not a
/// reserved word.
pub fn is_valid_tool_name(name: &str) -> bool {
    let mut chars = name.chars();
    matches!(chars.next(), Some(c) if c.is_ascii_lowercase())
        && chars.all(|c| c.is_ascii_alphanumeric() || c == '_')
        && name.len() <= MAX_NAME_CHARS
        && !RESERVED_NAMES.contains(&name)
}

fn tidy_list(
    what: &str,
    items: &[String],
    max_items: usize,
    max_chars: usize,
    ok: impl Fn(char) -> bool,
) -> Result<Vec<String>, PrismError> {
    let mut out: Vec<String> = Vec::new();
    for item in items {
        let item = item.trim().to_ascii_lowercase();
        if item.is_empty() || out.contains(&item) {
            continue;
        }
        if item.chars().count() > max_chars || !item.chars().all(&ok) {
            return Err(invalid(format!(
                "The {what} {item:?} is not valid: at most {max_chars} of a-z, 0-9 and {}.",
                if what == "scope" { "_ - . :" } else { "_ -" }
            )));
        }
        out.push(item);
    }
    if out.len() > max_items {
        return Err(invalid(format!(
            "A saved tool has at most {max_items} {what}s, not {}.",
            out.len()
        )));
    }
    out.sort();
    Ok(out)
}

/// Checks a draft before a save and tidies it: trims, lowercases and sorts
/// tags and scopes.
pub fn check_saved_tool(draft: &mut SavedToolDraft) -> Result<(), PrismError> {
    draft.name = draft.name.trim().to_string();
    if !is_valid_tool_name(&draft.name) {
        return Err(invalid(format!(
            "{:?} can't name a saved tool: start with a lowercase letter, then letters, digits or _ \
             (at most {MAX_NAME_CHARS}), and not a reserved word.",
            draft.name
        )));
    }
    draft.description = draft
        .description
        .trim()
        .chars()
        .take(MAX_DESCRIPTION_CHARS)
        .collect();
    draft.tags = tidy_list("tag", &draft.tags, MAX_TAGS, MAX_TAG_CHARS, |c| {
        c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_' || c == '-'
    })?;
    draft.scopes = tidy_list("scope", &draft.scopes, MAX_SCOPES, MAX_SCOPE_CHARS, |c| {
        c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, '_' | '-' | '.' | ':')
    })?;
    draft.signature = draft.signature.trim().to_string();
    check_signature(&draft.signature)?;
    if draft.source.trim().is_empty() {
        return Err(invalid("The saved tool needs a source."));
    }
    if draft.source.len() > MAX_SOURCE_BYTES {
        return Err(invalid(format!(
            "The source is {} bytes; at most {MAX_SOURCE_BYTES} (save compact TS, not bundled dependencies).",
            draft.source.len()
        )));
    }
    Ok(())
}

/// A signature is a TS function type: `(…) => …`, with its brackets
/// balanced. `prism host` writes it into declaration files only, so it never
/// runs; the check keeps it from ending the declaration it is written into.
pub fn check_signature(signature: &str) -> Result<(), PrismError> {
    let bad = |why: &str| {
        invalid(format!(
            "The signature {signature:?} {why}; write a TS function type such as \
             `(args: {{ repo: string }}) => Promise<number>`."
        ))
    };
    if signature.len() > MAX_SIGNATURE_BYTES {
        return Err(bad("is too long"));
    }
    if !signature.starts_with('(') || !signature.contains("=>") {
        return Err(bad("is not a function type"));
    }
    if signature.contains("/*") || signature.contains("*/") || signature.contains("//") {
        return Err(bad("has a comment"));
    }
    if signature.contains(['`', '\\']) {
        return Err(bad("has a template string or escape"));
    }
    let mut stack = Vec::new();
    let mut quote: Option<char> = None;
    let mut prev = ' ';
    for c in signature.chars() {
        let after = std::mem::replace(&mut prev, c);
        if let Some(q) = quote {
            if c == q {
                quote = None;
            } else if c == '\n' {
                return Err(bad("has an unterminated string"));
            }
            continue;
        }
        match c {
            '\'' | '"' => quote = Some(c),
            '(' | '{' | '[' | '<' => stack.push(c),
            ')' | '}' | ']' | '>' => {
                // `=>` is an arrow, not a closing angle bracket.
                if c == '>' && after == '=' {
                    continue;
                }
                let open = match c {
                    ')' => '(',
                    '}' => '{',
                    ']' => '[',
                    _ => '<',
                };
                if stack.pop() != Some(open) {
                    return Err(bad("has unbalanced brackets"));
                }
            }
            // Outside brackets, a `;` would end the declaration.
            ';' if stack.is_empty() => return Err(bad("has a `;` outside brackets")),
            _ => {}
        }
    }
    if quote.is_some() || !stack.is_empty() {
        return Err(bad("has unbalanced brackets or quotes"));
    }
    Ok(())
}

/// How well `tool` matches every term of `query` (lowercase, split on
/// whitespace): 0 when a term matches nothing, more for matches in the name
/// than in tags, the description or the signature.
pub fn search_score(tool: &SavedTool, query: &str) -> u32 {
    let name = tool.name.to_ascii_lowercase();
    let description = tool.description.to_lowercase();
    let signature = tool.signature.to_lowercase();
    let mut total = 0;
    for term in query.split_whitespace().map(str::to_lowercase) {
        let mut score = 0;
        if name == term {
            score += 100;
        } else if name.contains(&term) {
            score += 40;
        }
        if tool.tags.contains(&term) {
            score += 30;
        } else if tool.tags.iter().any(|t| t.contains(&term)) {
            score += 15;
        }
        if description.contains(&term) {
            score += 10;
        }
        if signature.contains(&term) {
            score += 3;
        }
        if score == 0 {
            return 0;
        }
        total += score;
    }
    total
}

fn json_list(raw: &str) -> Vec<String> {
    serde_json::from_str(raw).unwrap_or_default()
}

fn tool_from(row: &Row, head: bool) -> SavedTool {
    let s = |col: &str| row.get::<String>(col).unwrap_or_default();
    let i = |col: &str| row.get::<i64>(col).unwrap_or(0);
    SavedTool {
        name: s("name"),
        version: i("version"),
        description: s("description"),
        tags: json_list(&s("tags")),
        signature: s("signature"),
        scopes: json_list(&s("scopes")),
        source: s("source"),
        updated_at: i("updated_at"),
        updated_by: s("updated_by"),
        deleted: head && i("deleted") != 0,
    }
}

const REVISION_COLUMNS: &str =
    "name, version, description, tags, signature, scopes, source, updated_at, updated_by";

fn tool_params(tool: &SavedTool) -> Vec<rocky_sdk::SqlValue> {
    params![
        tool.name.clone(),
        tool.version,
        tool.description.clone(),
        serde_json::to_string(&tool.tags).unwrap_or_else(|_| "[]".into()),
        tool.signature.clone(),
        serde_json::to_string(&tool.scopes).unwrap_or_else(|_| "[]".into()),
        tool.source.clone(),
        tool.updated_at,
        tool.updated_by.clone()
    ]
}

impl PrismClient {
    /// Every saved tool's head, tombstones included, by name.
    async fn saved_tool_heads(&self) -> Result<BTreeMap<String, SavedTool>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {REVISION_COLUMNS}, deleted FROM saved_tools \
                     ORDER BY version ASC, updated_at ASC, id ASC"
                ),
                params![],
            )
            .await
            .map_err(storage_err)?;
        // Replicas may each have written a head for the same name: the
        // highest version wins, then the latest write.
        let mut heads = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let tool = tool_from(&r, true);
            heads.insert(tool.name.clone(), tool);
        }
        Ok(heads)
    }

    /// Every saved tool (no tombstones), by name.
    pub async fn list_saved_tools(&self) -> Result<Vec<SavedTool>, PrismError> {
        Ok(self
            .saved_tool_heads()
            .await?
            .into_values()
            .filter(|t| !t.deleted)
            .collect())
    }

    /// The saved tool `name`'s current version; `None` when there is none or
    /// it was deleted.
    pub async fn get_saved_tool(&self, name: &str) -> Result<Option<SavedTool>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {REVISION_COLUMNS}, deleted FROM saved_tools WHERE name = ? \
                     ORDER BY version DESC, updated_at DESC, id DESC LIMIT 1"
                ),
                params![name],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| tool_from(&r, true))
            .filter(|t| !t.deleted))
    }

    /// The saved tools matching every term of `query`, best first (then by
    /// name). An empty query lists them all.
    pub async fn search_saved_tools(&self, query: &str) -> Result<Vec<SavedTool>, PrismError> {
        let tools = self.list_saved_tools().await?;
        if query.trim().is_empty() {
            return Ok(tools);
        }
        let mut scored: Vec<(u32, SavedTool)> = tools
            .into_iter()
            .map(|t| (search_score(&t, query), t))
            .filter(|(score, _)| *score > 0)
            .collect();
        scored.sort_by(|(a, ta), (b, tb)| b.cmp(a).then_with(|| ta.name.cmp(&tb.name)));
        Ok(scored.into_iter().map(|(_, t)| t).collect())
    }

    /// Every version of the saved tool `name`, oldest first.
    pub async fn saved_tool_revisions(&self, name: &str) -> Result<Vec<SavedTool>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {REVISION_COLUMNS} FROM saved_tool_revisions WHERE name = ? \
                     ORDER BY version ASC, updated_at ASC, id ASC"
                ),
                params![name],
            )
            .await
            .map_err(storage_err)?;
        // Two replicas may have written the same version: the latest wins.
        let mut by_version = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let tool = tool_from(&r, false);
            by_version.insert(tool.version, tool);
        }
        Ok(by_version.into_values().collect())
    }

    /// The highest version `name` ever had, deleted or not (0 for none).
    async fn last_saved_tool_version(&self, name: &str) -> Result<i64, PrismError> {
        let mut last = 0;
        for table in ["saved_tools", "saved_tool_revisions"] {
            let mut rows = self
                .db
                .query(
                    &format!("SELECT MAX(version) AS last FROM {table} WHERE name = ?"),
                    params![name],
                )
                .await
                .map_err(storage_err)?;
            if let Some(r) = rows.next().await.map_err(storage_err)? {
                last = last.max(r.get::<Option<i64>>("last").ok().flatten().unwrap_or(0));
            }
        }
        Ok(last)
    }

    /// Writes `tool` as its name's head and, unless it is a tombstone, as a
    /// revision. The caller holds `alerts_lock`.
    async fn write_saved_tool(&self, tool: SavedTool) -> Result<(), PrismError> {
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM saved_tools WHERE name = ?",
                    params![tool.name.clone()],
                )
                .await?;
                let id = tx.next_id("saved_tools").await?;
                let mut head = params![id];
                head.extend(tool_params(&tool));
                head.extend(params![tool.deleted]);
                tx.execute(
                    &format!(
                        "INSERT INTO saved_tools (id, {REVISION_COLUMNS}, deleted) \
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    head,
                )
                .await?;
                if !tool.deleted {
                    let id = tx.next_id("saved_tool_revisions").await?;
                    let mut revision = params![id];
                    revision.extend(tool_params(&tool));
                    tx.execute(
                        &format!(
                            "INSERT INTO saved_tool_revisions (id, {REVISION_COLUMNS}) \
                             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        ),
                        revision,
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// Saves `draft` as the next version of its name ([`check_saved_tool`]
    /// first) and keeps every earlier version for rollback. A deleted name
    /// is saved anew, its versions going on from the last. Returns what was
    /// saved.
    pub async fn save_saved_tool(
        &self,
        draft: &SavedToolDraft,
        by: &str,
        now: i64,
    ) -> Result<SavedTool, PrismError> {
        let mut draft = draft.clone();
        check_saved_tool(&mut draft)?;
        let _guard = self.alerts_lock.lock().await;
        // Wrappers are files, and macOS doesn't tell `myTool.ts` from
        // `mytool.ts`: names may not differ by case alone.
        let lower = draft.name.to_ascii_lowercase();
        if let Some(other) = self
            .list_saved_tools()
            .await?
            .into_iter()
            .find(|t| t.name != draft.name && t.name.to_ascii_lowercase() == lower)
        {
            return Err(PrismError::Conflict(format!(
                "A saved tool named {:?} exists; names may not differ by case alone.",
                other.name
            )));
        }
        let tool = SavedTool {
            version: self.last_saved_tool_version(&draft.name).await? + 1,
            name: draft.name,
            description: draft.description,
            tags: draft.tags,
            signature: draft.signature,
            scopes: draft.scopes,
            source: draft.source,
            updated_at: now,
            updated_by: by.to_string(),
            deleted: false,
        };
        self.write_saved_tool(tool.clone()).await?;
        Ok(tool)
    }

    /// Makes `version` of `name` current again, as the next version (so a
    /// version always names one content). Restores a deleted tool too.
    pub async fn rollback_saved_tool(
        &self,
        name: &str,
        version: i64,
        by: &str,
        now: i64,
    ) -> Result<SavedTool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let Some(old) = self
            .saved_tool_revisions(name)
            .await?
            .into_iter()
            .find(|t| t.version == version)
        else {
            return Err(PrismError::NotFound);
        };
        let tool = SavedTool {
            version: self.last_saved_tool_version(name).await? + 1,
            updated_at: now,
            updated_by: by.to_string(),
            deleted: false,
            ..old
        };
        self.write_saved_tool(tool.clone()).await?;
        Ok(tool)
    }

    /// Deletes the saved tool `name`: its head becomes a tombstone (so
    /// `prism host` removes its wrapper); its revisions stay for a rollback.
    /// False when there was no such tool.
    pub async fn delete_saved_tool(
        &self,
        name: &str,
        by: &str,
        now: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let Some(have) = self.get_saved_tool(name).await? else {
            return Ok(false);
        };
        let tombstone = SavedTool {
            name: have.name,
            version: self.last_saved_tool_version(name).await? + 1,
            signature: have.signature,
            updated_at: now,
            updated_by: by.to_string(),
            deleted: true,
            ..Default::default()
        };
        self.write_saved_tool(tombstone).await?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn open() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().unwrap();
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .unwrap();
        (dir, client)
    }

    fn draft(name: &str, source: &str) -> SavedToolDraft {
        SavedToolDraft {
            name: name.into(),
            description: format!("Does {name}."),
            tags: vec!["GitHub".into(), " ci ".into(), "ci".into()],
            signature: "(args: { repo: string }) => Promise<{ open: number }>".into(),
            scopes: vec!["net:api.github.com".into()],
            source: source.into(),
        }
    }

    #[test]
    fn names_are_lowercase_ts_identifiers() {
        assert!(is_valid_tool_name("openPrs"));
        assert!(is_valid_tool_name("open_prs2"));
        assert!(!is_valid_tool_name("OpenPrs"));
        assert!(!is_valid_tool_name("open-prs"));
        assert!(!is_valid_tool_name("2prs"));
        assert!(!is_valid_tool_name(""));
        assert!(!is_valid_tool_name("delete"));
        assert!(!is_valid_tool_name("index"));
        assert!(!is_valid_tool_name(&"a".repeat(65)));
    }

    #[test]
    fn signatures_are_function_types_that_cant_escape() {
        for ok in [
            "() => Promise<void>",
            "(args: { repo: string; n?: number }) => Promise<{ open: number }>",
            "(args: { kind: 'a' | \"b\" }) => Promise<Array<[string, number]>>",
            "(args: { cb: () => void }) => Promise<() => number>",
        ] {
            check_signature(ok).unwrap_or_else(|e| panic!("{ok}: {e}"));
        }
        for bad in [
            "string",
            "() => void; console.log(1)",
            "() => void /* x */",
            "() => void // x",
            "(a: { b: string ) => void",
            "() => `x`",
            "(a: 'x) => void",
        ] {
            assert!(check_signature(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn drafts_are_checked_and_tidied() {
        let mut d = draft("  openPrs ", "export default async () => 1");
        check_saved_tool(&mut d).unwrap();
        assert_eq!(d.name, "openPrs");
        assert_eq!(d.tags, vec!["ci", "github"]);
        let mut d = draft("openPrs", "  ");
        assert!(check_saved_tool(&mut d).is_err());
        let mut d = draft("openPrs", &"x".repeat(MAX_SOURCE_BYTES + 1));
        assert!(check_saved_tool(&mut d).is_err());
        let mut d = draft("openPrs", "1");
        d.scopes = vec!["net api".into()];
        assert!(check_saved_tool(&mut d).is_err());
    }

    #[tokio::test]
    async fn a_save_bumps_the_version_and_keeps_the_old_one() {
        let (_dir, client) = open().await;
        let v1 = client
            .save_saved_tool(&draft("openPrs", "return 1"), "host-a", 100)
            .await
            .unwrap();
        assert_eq!(v1.version, 1);
        assert_eq!(v1.updated_by, "host-a");
        let v2 = client
            .save_saved_tool(&draft("openPrs", "return 2"), "host-b", 200)
            .await
            .unwrap();
        assert_eq!(v2.version, 2);

        let got = client.get_saved_tool("openPrs").await.unwrap().unwrap();
        assert_eq!(got, v2);
        assert_eq!(got.tags, vec!["ci", "github"]);
        let revisions = client.saved_tool_revisions("openPrs").await.unwrap();
        assert_eq!(revisions, vec![v1, v2.clone()]);
        assert_eq!(client.list_saved_tools().await.unwrap(), vec![v2]);
        assert_eq!(client.get_saved_tool("nothing").await.unwrap(), None);
    }

    #[tokio::test]
    async fn names_may_not_differ_by_case_alone() {
        let (_dir, client) = open().await;
        client
            .save_saved_tool(&draft("openPrs", "1"), "a", 1)
            .await
            .unwrap();
        let err = client
            .save_saved_tool(&draft("openprs", "1"), "a", 2)
            .await
            .unwrap_err();
        assert!(matches!(err, PrismError::Conflict(_)), "{err:?}");
    }

    #[tokio::test]
    async fn search_matches_every_term_best_first() {
        let (_dir, client) = open().await;
        client
            .save_saved_tool(&draft("openPrs", "1"), "a", 1)
            .await
            .unwrap();
        let mut weather = draft("weather", "2");
        weather.description = "Today's forecast, including open-air events.".into();
        weather.tags = vec!["home".into()];
        weather.scopes = vec![];
        client.save_saved_tool(&weather, "a", 2).await.unwrap();

        let names = |tools: Vec<SavedTool>| tools.into_iter().map(|t| t.name).collect::<Vec<_>>();
        // The name match ranks above the description match.
        assert_eq!(
            names(client.search_saved_tools("open").await.unwrap()),
            vec!["openPrs", "weather"]
        );
        assert_eq!(
            names(client.search_saved_tools("GITHUB").await.unwrap()),
            vec!["openPrs"]
        );
        assert_eq!(
            names(client.search_saved_tools("open home").await.unwrap()),
            vec!["weather"]
        );
        assert!(
            client
                .search_saved_tools("nothing")
                .await
                .unwrap()
                .is_empty()
        );
        assert_eq!(client.search_saved_tools(" ").await.unwrap().len(), 2);
    }

    #[tokio::test]
    async fn a_rollback_restores_an_old_version_as_the_next() {
        let (_dir, client) = open().await;
        let v1 = client
            .save_saved_tool(&draft("openPrs", "return 1"), "a", 100)
            .await
            .unwrap();
        client
            .save_saved_tool(&draft("openPrs", "return 2"), "a", 200)
            .await
            .unwrap();
        let v3 = client
            .rollback_saved_tool("openPrs", 1, "b", 300)
            .await
            .unwrap();
        assert_eq!(v3.version, 3);
        assert_eq!(v3.source, v1.source);
        assert_eq!(v3.updated_by, "b");
        assert_eq!(client.get_saved_tool("openPrs").await.unwrap(), Some(v3));
        assert_eq!(
            client.saved_tool_revisions("openPrs").await.unwrap().len(),
            3
        );
        assert!(matches!(
            client.rollback_saved_tool("openPrs", 9, "b", 400).await,
            Err(PrismError::NotFound)
        ));
        assert!(matches!(
            client.rollback_saved_tool("nothing", 1, "b", 400).await,
            Err(PrismError::NotFound)
        ));
    }

    #[tokio::test]
    async fn a_delete_leaves_revisions_and_a_later_save_goes_on() {
        let (_dir, client) = open().await;
        client
            .save_saved_tool(&draft("openPrs", "return 1"), "a", 100)
            .await
            .unwrap();
        assert!(client.delete_saved_tool("openPrs", "a", 200).await.unwrap());
        assert!(!client.delete_saved_tool("openPrs", "a", 201).await.unwrap());
        assert_eq!(client.get_saved_tool("openPrs").await.unwrap(), None);
        assert!(client.list_saved_tools().await.unwrap().is_empty());
        assert!(client.search_saved_tools("open").await.unwrap().is_empty());

        // The tombstone took version 2; the next save is 3.
        let again = client
            .save_saved_tool(&draft("openPrs", "return 3"), "a", 300)
            .await
            .unwrap();
        assert_eq!(again.version, 3);
        // A rollback restores a deleted tool, too.
        client.delete_saved_tool("openPrs", "a", 400).await.unwrap();
        let back = client
            .rollback_saved_tool("openPrs", 1, "a", 500)
            .await
            .unwrap();
        assert_eq!((back.version, back.source.as_str()), (5, "return 1"));
    }
}
