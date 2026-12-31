//! Phase 3 Rocky tables and typed client API:
//! - T3 MCP sessions (`t3_sessions`) and client sessions (`t3_client_sessions`)
//! - Questions (`questions`, `question_answers`)
//! - Agents (`agents`, `agent_requests`, `agent_messages`, `agent_activity`)
//! - Machines, projects, settings, and Android releases

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, SqlValue, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

fn col_str(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn col_opt_str(row: &Row, col: &str) -> Option<String> {
    row.get::<Option<String>>(col)
        .ok()
        .flatten()
        .filter(|s| !s.is_empty())
}

fn col_i64(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

fn col_opt_i64(row: &Row, col: &str) -> Option<i64> {
    row.get::<Option<i64>>(col).ok().flatten()
}

fn col_bool(row: &Row, col: &str) -> bool {
    col_i64(row, col) != 0
}

// ---------------------------------------------------------------------------
// T3 Sessions (paired MCP sessions & client API sessions)
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct T3SessionRow {
    pub machine: String,
    pub origin: String,
    pub token: String,
    pub environment_id: String,
    pub label: String,
    pub access: String,
    pub paired_at: i64,
    pub expires_at: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct T3ClientSessionRow {
    pub machine: String,
    pub origin: String,
    pub token: String,
    pub environment_id: String,
    pub expires_at: i64,
}

// ---------------------------------------------------------------------------
// Questions
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct QuestionRow {
    pub question_id: String,
    pub thread_id: String,
    pub environment_id: String,
    pub host: String,
    pub client: String,
    pub via: String,
    pub title: String,
    pub payload: String,
    pub state: String,
    pub created_at: i64,
    pub updated_at: i64,
}

// ---------------------------------------------------------------------------
// Agents, requests, messages, activity
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct AgentRow {
    pub thread_id: String,
    pub kind: String,
    pub title: String,
    pub alert_id: i64,
    pub target: String,
    pub client: String,
    pub environment_id: String,
    pub host: String,
    pub link: String,
    pub request_text: String,
    pub state: String,
    pub run_status: String,
    pub question_pending: bool,
    pub last_message: String,
    pub requested_by: String,
    pub created_at: i64,
    pub updated_at: i64,
    pub next_check: i64,
    pub reported_run: String,
    pub terminal_run: String,
    pub terminal_seen: i64,
}

impl AgentRow {
    /// The thread this one goes on as, once T3 moved it to another machine
    /// ([`PrismClient::move_agent`]): its link then names that thread.
    pub fn moved_to(&self) -> Option<String> {
        if self.state != "done" {
            return None;
        }
        thread_of_link(&self.link).filter(|thread| *thread != self.thread_id)
    }
}

/// The thread a T3 link names: `…/threads/<env>/<thread>` or
/// `t3-thread://v2/<env>/<thread>`.
fn thread_of_link(link: &str) -> Option<String> {
    ["/threads/", "t3-thread://v2/"].iter().find_map(|marker| {
        let (_, rest) = link.split_once(marker)?;
        let (_, thread) = rest.split_once('/')?;
        let thread = thread.split(['/', '?', '#', ')']).next()?;
        (!thread.is_empty()).then(|| percent_decode(thread))
    })
}

/// `s` with its `%XX` escapes decoded.
pub fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        let escaped = (bytes[i] == b'%')
            .then(|| s.get(i + 1..i + 3))
            .flatten()
            .and_then(|hex| u8::from_str_radix(hex, 16).ok());
        out.push(escaped.unwrap_or(bytes[i]));
        i += if escaped.is_some() { 3 } else { 1 };
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// A new agent, as a device asks a host for it.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct AgentRequestRow {
    pub request_id: String,
    pub task: String,
    pub target: String,
    pub request_text: String,
    pub model_json: String,
    pub project_id: String,
    pub requested_by: String,
    pub requested_at: i64,
}

/// A file a follow-up sends with its text, as the owner attached it (a
/// photo at full resolution, a PDF, any file): uploaded to the thread's T3
/// ahead of the message (the workers' `POST /v1/agents/{id}/attachments`),
/// so only this reference is kept, in the `settings` row
/// [`message_attachments_key`], never the file.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct MessageAttachment {
    /// T3's attachment ID (`t3_attachment_prepare_upload`).
    pub id: String,
    pub name: String,
    #[serde(rename = "mimeType")]
    pub mime_type: String,
    #[serde(rename = "sizeBytes")]
    pub size_bytes: u64,
    /// T3's attachment type, as it was staged: [`ATTACHMENT_IMAGE`] or
    /// [`ATTACHMENT_FILE`]. Empty in references written before files could
    /// be sent, which were all images ([`MessageAttachment::t3_type`]).
    #[serde(rename = "type", default, skip_serializing_if = "String::is_empty")]
    pub kind: String,
}

/// T3's attachment type for an image it shows (JPEG, PNG, WebP or GIF, at
/// most [`MAX_IMAGE_ATTACHMENT_BYTES`]).
pub const ATTACHMENT_IMAGE: &str = "image";
/// T3's attachment type for any other file, the original bytes (at most
/// [`MAX_FILE_ATTACHMENT_BYTES`]).
pub const ATTACHMENT_FILE: &str = "file";
/// The images T3 takes as type [`ATTACHMENT_IMAGE`].
pub const IMAGE_ATTACHMENT_TYPES: [&str; 4] =
    ["image/jpeg", "image/png", "image/webp", "image/gif"];
/// The largest [`ATTACHMENT_IMAGE`] T3 takes: 10 MB.
pub const MAX_IMAGE_ATTACHMENT_BYTES: u64 = 10 * 1024 * 1024;
/// The largest [`ATTACHMENT_FILE`] T3 takes: 50 MB.
pub const MAX_FILE_ATTACHMENT_BYTES: u64 = 50 * 1024 * 1024;

/// The T3 attachment type a file of `mime_type` and `size_bytes` goes as:
/// an image T3 shows while it fits, else the file.
pub fn attachment_type(mime_type: &str, size_bytes: u64) -> &'static str {
    if IMAGE_ATTACHMENT_TYPES.contains(&mime_type) && size_bytes <= MAX_IMAGE_ATTACHMENT_BYTES {
        ATTACHMENT_IMAGE
    } else {
        ATTACHMENT_FILE
    }
}

impl MessageAttachment {
    /// Its T3 attachment type: [`Self::kind`], or an image for an older
    /// reference that names none.
    pub fn t3_type(&self) -> &str {
        if self.kind.is_empty() {
            ATTACHMENT_IMAGE
        } else {
            &self.kind
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct CallRequestRow {
    pub request_id: String,
    pub number: String,
    pub requested_by: String,
    pub requested_at: i64,
}

/// How a device request ended, as the leader recorded it: `done_at` is unset
/// while it is pending, `error` is empty when it worked. `thread_id` and
/// `link` are an agent start's thread.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct RequestOutcome {
    pub requested_at: i64,
    pub claimed_by: Option<String>,
    pub done_at: Option<i64>,
    pub error: String,
    pub thread_id: String,
    pub link: String,
}

/// The tables of device requests a [`RequestOutcome`] is read from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RequestTable {
    AlertActions,
}

impl RequestTable {
    pub(crate) fn name(self) -> &'static str {
        match self {
            Self::AlertActions => "alert_actions",
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct AgentActivityRow {
    pub agent_id: String,
    pub status: String,
    pub items_json: String,
    pub updated_at: i64,
}

// ---------------------------------------------------------------------------
// Machines, projects, settings, Android releases
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct MachineRow {
    pub name: String,
    pub status_json: String,
    pub metrics_json: String,
    pub updated_at: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct ProjectRow {
    pub project_id: String,
    pub name: String,
    pub icon_json: String,
    pub machines_json: String,
    pub repository: bool,
    pub updated_at: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct SettingRow {
    pub key: String,
    pub value: String,
    pub updated_at: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AndroidReleaseRow {
    pub package: String,
    pub version_code: i64,
    pub version_name: String,
    pub sha256: String,
    pub size: i64,
    pub uploaded_at: i64,
    pub uploaded_by: String,
    /// The worker whose data volume holds the APK.
    #[serde(skip)]
    pub stored_on: String,
}

// ---------------------------------------------------------------------------
// PrismClient implementations
// ---------------------------------------------------------------------------

impl PrismClient {
    pub(crate) async fn exec_one(&self, sql: &str, args: Vec<SqlValue>) -> Result<(), PrismError> {
        let sql = sql.to_owned();
        self.db
            .write(async move |tx| tx.execute(&sql, args).await)
            .await
            .map(drop)
            .map_err(storage_err)
    }

    pub(crate) async fn insert_one(
        &self,
        table: &str,
        sql: &str,
        mut args: Vec<SqlValue>,
    ) -> Result<(), PrismError> {
        let table = table.to_owned();
        let sql = sql.to_owned();
        self.db
            .write(async move |tx| {
                let id = tx.next_id(&table).await?;
                args.insert(0, id.into());
                tx.execute(&sql, args).await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    pub(crate) async fn request_exists(
        &self,
        table: &str,
        request_id: &str,
    ) -> Result<bool, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT 1 FROM {table} WHERE request_id = ? LIMIT 1"),
                params![request_id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows.next().await.map_err(storage_err)?.is_some())
    }

    pub(crate) async fn claim_request(
        &self,
        table: &str,
        request_id: &str,
        worker: &str,
        now: i64,
        stale_before: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.exec_one(
            &format!(
                "UPDATE {table} SET claimed_by = ?, claimed_at = ? \
                 WHERE request_id = ? AND done_at IS NULL \
                 AND (claimed_by IS NULL OR claimed_by = ? OR (claimed_at < ? AND claimed_by NOT LIKE 'host:%'))"
            ),
            params![worker, now, request_id, worker, stale_before],
        )
        .await?;
        let mut rows = self
            .db
            .query(
                &format!("SELECT claimed_by, done_at FROM {table} WHERE request_id = ?"),
                params![request_id],
            )
            .await
            .map_err(storage_err)?;
        let mut held = false;
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            if col_opt_i64(&r, "done_at").is_some()
                || col_opt_str(&r, "claimed_by").as_deref() != Some(worker)
            {
                return Ok(false);
            }
            held = true;
        }
        Ok(held)
    }

    /// Forgets finished requests and closed questions older than `keep_secs`
    /// (leader only), so these replicated tables, which every phone and Mac
    /// holds, don't grow without bound. A device retrying a request after
    /// that long writes a new one. Nothing uses `approvals` and
    /// `approval_answers` any more, so whatever an older version left there goes.
    ///
    /// Checks each table before opening a write transaction so an empty prune
    /// emits no Rocky frames across the six scopes.
    pub async fn prune_phase3(&self, now: i64, keep_secs: i64) -> Result<(), PrismError> {
        const DONE: &str = "done_at IS NOT NULL AND done_at < ?";
        let before = now - keep_secs;
        let _guard = self.alerts_lock.lock().await;
        let mut stale = Vec::new();
        for (table, old) in [
            ("question_answers", DONE),
            ("agent_requests", DONE),
            ("agent_messages", DONE),
            ("questions", "state != 'open' AND updated_at < ?"),
            ("approvals", "updated_at < ?"),
            ("approval_answers", "requested_at < ?"),
        ] {
            let mut rows = self
                .db
                .query(
                    &format!("SELECT 1 FROM {table} WHERE {old} LIMIT 1"),
                    params![before],
                )
                .await
                .map_err(storage_err)?;
            if rows.next().await.map_err(storage_err)?.is_some() {
                stale.push((table, old));
            }
        }
        if stale.is_empty() {
            return Ok(());
        }
        self.db
            .write(async move |tx| {
                for (table, old) in stale {
                    tx.execute(&format!("DELETE FROM {table} WHERE {old}"), params![before])
                        .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    /// Ends the thread requests an older app wrote here: T3 requests are
    /// direct calls now, so nobody runs these rows. The app that waits for
    /// one shows `error`. Returns how many it ended.
    pub async fn end_stored_thread_requests(
        &self,
        error: &str,
        now: i64,
    ) -> Result<u64, PrismError> {
        const END: &str = "SET done_at = ?1, error = ?2 WHERE done_at IS NULL";
        let error = error.to_string();
        let _guard = self.alerts_lock.lock().await;
        let mut open = false;
        for left in [
            "agent_requests WHERE done_at IS NULL",
            "agent_messages WHERE done_at IS NULL",
            "question_answers WHERE done_at IS NULL",
            "settings WHERE key LIKE 'agent.message.attachments.%'",
        ] {
            let mut rows = self
                .db
                .query(&format!("SELECT 1 FROM {left} LIMIT 1"), params![])
                .await
                .map_err(storage_err)?;
            open |= rows.next().await.map_err(storage_err)?.is_some();
        }
        // A tick with none of them writes nothing.
        if !open {
            return Ok(0);
        }
        self.db
            .write(async move |tx| {
                let mut ended = 0;
                for table in ["agent_requests", "agent_messages", "question_answers"] {
                    ended += tx
                        .execute(
                            &format!("UPDATE {table} {END}"),
                            params![now, error.clone()],
                        )
                        .await?;
                }
                // What Prism asked about such a request, and its files.
                tx.execute(
                    "UPDATE questions SET state = 'closed', updated_at = ? \
                     WHERE state = 'open' AND question_id LIKE 'prism.relaunch.agent_requests.%'",
                    params![now],
                )
                .await?;
                tx.execute(
                    "DELETE FROM settings WHERE key LIKE 'agent.message.attachments.%'",
                    params![],
                )
                .await?;
                Ok::<_, rocky_sdk::Error>(ended)
            })
            .await
            .map_err(storage_err)
    }

    /// How the device request `request_id` in `table` ended, or `None`
    /// while it has not replicated here (or was pruned).
    pub async fn request_outcome(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<Option<RequestOutcome>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT requested_at, claimed_by, done_at, error, thread_id, link FROM {} \
                     WHERE request_id = ? ORDER BY done_at DESC LIMIT 1",
                    table.name()
                ),
                params![request_id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| RequestOutcome {
                requested_at: col_i64(&r, "requested_at"),
                claimed_by: col_opt_str(&r, "claimed_by"),
                done_at: col_opt_i64(&r, "done_at"),
                error: col_str(&r, "error"),
                thread_id: col_str(&r, "thread_id"),
                link: col_str(&r, "link"),
            }))
    }

    // --- T3 Sessions ---

    /// Stores `machine`'s session, unless it is the one stored already (a
    /// host registers the same session again and again; `paired_at` alone
    /// changes nothing): every write stays in every replica's history.
    pub async fn upsert_t3_session(&self, row: &T3SessionRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let stored = self.t3_session_rows(&row.machine).await?;
        if let [only] = stored.as_slice()
            && (T3SessionRow {
                paired_at: row.paired_at,
                ..only.clone()
            }) == *row
        {
            return Ok(());
        }
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM t3_sessions WHERE machine = ?",
                    params![row.machine.clone()],
                )
                .await?;
                let id = tx.next_id("t3_sessions").await?;
                tx.execute(
                    "INSERT INTO t3_sessions (id, machine, origin, token, environment_id, label, access, paired_at, expires_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        id,
                        row.machine,
                        row.origin,
                        row.token,
                        row.environment_id,
                        row.label,
                        row.access,
                        row.paired_at,
                        row.expires_at,
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    /// Forgets how to reach a retired `machine`: its paired session, its
    /// client session, its row in `machines` and its project catalogue. Its
    /// agents and threads are history and stay. Returns whether there was
    /// anything; writes nothing otherwise.
    pub async fn forget_machine(&self, machine: &str) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let prefix = format!("host:{machine}/");
        let mut rows = self
            .db
            .query(
                "SELECT machine FROM t3_sessions WHERE machine = ?
                 UNION ALL SELECT machine FROM t3_client_sessions WHERE machine = ?
                 UNION ALL SELECT name FROM machines WHERE name = ?
                 UNION ALL SELECT project_id FROM projects WHERE substr(project_id, 1, length(?)) = ?
                 LIMIT 1",
                params![
                    machine.to_string(),
                    machine.to_string(),
                    machine.to_string(),
                    prefix.clone(),
                    prefix.clone()
                ],
            )
            .await
            .map_err(storage_err)?;
        let known = rows.next().await.map_err(storage_err)?.is_some();
        drop(rows);
        if !known {
            return Ok(false);
        }
        let machine = machine.to_string();
        self.db
            .write(async move |tx| {
                for sql in [
                    "DELETE FROM t3_sessions WHERE machine = ?",
                    "DELETE FROM t3_client_sessions WHERE machine = ?",
                    "DELETE FROM machines WHERE name = ?",
                ] {
                    tx.execute(sql, params![machine.clone()]).await?;
                }
                tx.execute(
                    "DELETE FROM projects WHERE substr(project_id, 1, length(?)) = ?",
                    params![prefix.clone(), prefix],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    async fn t3_session_rows(&self, machine: &str) -> Result<Vec<T3SessionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT machine, origin, token, environment_id, label, access, paired_at, expires_at
                 FROM t3_sessions WHERE machine = ?",
                params![machine.to_string()],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(T3SessionRow {
                machine: col_str(&r, "machine"),
                origin: col_str(&r, "origin"),
                token: col_str(&r, "token"),
                environment_id: col_str(&r, "environment_id"),
                label: col_str(&r, "label"),
                access: col_str(&r, "access"),
                paired_at: col_i64(&r, "paired_at"),
                expires_at: col_i64(&r, "expires_at"),
            });
        }
        Ok(out)
    }

    pub async fn list_t3_sessions(&self) -> Result<Vec<T3SessionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT machine, origin, token, environment_id, label, access, paired_at, expires_at
                 FROM t3_sessions ORDER BY machine ASC, paired_at DESC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_machine: BTreeMap<String, T3SessionRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let item = T3SessionRow {
                machine: col_str(&r, "machine"),
                origin: col_str(&r, "origin"),
                token: col_str(&r, "token"),
                environment_id: col_str(&r, "environment_id"),
                label: col_str(&r, "label"),
                access: col_str(&r, "access"),
                paired_at: col_i64(&r, "paired_at"),
                expires_at: col_i64(&r, "expires_at"),
            };
            by_machine.entry(item.machine.clone()).or_insert(item);
        }
        Ok(by_machine.into_values().collect())
    }

    /// Stores `machine`'s client session, unless it is the one stored
    /// already (see [`Self::upsert_t3_session`]).
    pub async fn upsert_t3_client_session(
        &self,
        row: &T3ClientSessionRow,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut rows = self
            .db
            .query(
                "SELECT machine, origin, token, environment_id, expires_at
                 FROM t3_client_sessions WHERE machine = ?",
                params![row.machine.clone()],
            )
            .await
            .map_err(storage_err)?;
        let mut stored = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            stored.push(T3ClientSessionRow {
                machine: col_str(&r, "machine"),
                origin: col_str(&r, "origin"),
                token: col_str(&r, "token"),
                environment_id: col_str(&r, "environment_id"),
                expires_at: col_i64(&r, "expires_at"),
            });
        }
        drop(rows);
        if stored.as_slice() == std::slice::from_ref(row) {
            return Ok(());
        }
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM t3_client_sessions WHERE machine = ?",
                    params![row.machine.clone()],
                )
                .await?;
                let id = tx.next_id("t3_client_sessions").await?;
                tx.execute(
                    "INSERT INTO t3_client_sessions (id, machine, origin, token, environment_id, expires_at)
                     VALUES (?, ?, ?, ?, ?, ?)",
                    params![
                        id,
                        row.machine,
                        row.origin,
                        row.token,
                        row.environment_id,
                        row.expires_at,
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn list_t3_client_sessions(
        &self,
        now: i64,
    ) -> Result<Vec<T3ClientSessionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT machine, origin, token, environment_id, expires_at
                 FROM t3_client_sessions WHERE expires_at > ? ORDER BY machine ASC, expires_at DESC",
                params![now],
            )
            .await
            .map_err(storage_err)?;
        let mut by_machine: BTreeMap<String, T3ClientSessionRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let item = T3ClientSessionRow {
                machine: col_str(&r, "machine"),
                origin: col_str(&r, "origin"),
                token: col_str(&r, "token"),
                environment_id: col_str(&r, "environment_id"),
                expires_at: col_i64(&r, "expires_at"),
            };
            by_machine.entry(item.machine.clone()).or_insert(item);
        }
        Ok(by_machine.into_values().collect())
    }

    // --- Questions ---

    pub async fn has_open_question(&self, question_id: &str) -> Result<bool, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT question_id FROM questions WHERE question_id = ? AND state = 'open' LIMIT 1",
                params![question_id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows.next().await.map_err(storage_err)?.is_some())
    }

    /// Inserts or re-opens a question. Returns `true` if newly opened.
    pub async fn upsert_open_question(&self, row: &QuestionRow) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut existing = self
            .db
            .query(
                "SELECT state FROM questions WHERE question_id = ?",
                params![row.question_id.clone()],
            )
            .await
            .map_err(storage_err)?;
        if let Some(first) = existing.next().await.map_err(storage_err)? {
            let state = col_str(&first, "state");
            drop(existing);
            if state == "open" {
                return Ok(false);
            }
            self.exec_one(
                "UPDATE questions SET state = 'open', payload = ?, title = ?, updated_at = ? WHERE question_id = ?",
                params![
                    row.payload.clone(),
                    row.title.clone(),
                    row.updated_at,
                    row.question_id.clone()
                ],
            )
            .await?;
            return Ok(true);
        }
        drop(existing);
        self.insert_one(
            "questions",
            "INSERT INTO questions (id, question_id, thread_id, environment_id, host, client, via, title, payload, state, created_at, updated_at)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?, ?)",
            params![
                row.question_id.clone(),
                row.thread_id.clone(),
                row.environment_id.clone(),
                row.host.clone(),
                row.client.clone(),
                row.via.clone(),
                row.title.clone(),
                row.payload.clone(),
                row.created_at,
                row.updated_at,
            ],
        )
        .await?;
        Ok(true)
    }

    fn row_to_question(r: &Row) -> QuestionRow {
        QuestionRow {
            question_id: col_str(r, "question_id"),
            thread_id: col_str(r, "thread_id"),
            environment_id: col_str(r, "environment_id"),
            host: col_str(r, "host"),
            client: col_str(r, "client"),
            via: col_str(r, "via"),
            title: col_str(r, "title"),
            payload: col_str(r, "payload"),
            state: col_str(r, "state"),
            created_at: col_i64(r, "created_at"),
            updated_at: col_i64(r, "updated_at"),
        }
    }

    pub async fn list_open_questions(&self) -> Result<Vec<QuestionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT question_id, thread_id, environment_id, host, client, via, title, payload, state, created_at, updated_at
                 FROM questions WHERE state = 'open' ORDER BY created_at ASC, question_id ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut seen = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let item = Self::row_to_question(&r);
            seen.entry(item.question_id.clone()).or_insert(item);
        }
        drop(rows);
        let mut out = Vec::with_capacity(seen.len());
        for q in seen.into_values() {
            if self.question_still_asks(&q).await? {
                out.push(q);
            }
        }
        Ok(out)
    }

    /// Whether an open question still asks something: a "launch again?"
    /// question whose attempt is no longer uncertain is stale (it merged in
    /// open from a replica that hadn't seen the answer).
    async fn question_still_asks(&self, q: &QuestionRow) -> Result<bool, PrismError> {
        if q.client != crate::launches::PRISM_QUESTION_CLIENT {
            return Ok(true);
        }
        self.relaunch_question_open(&q.question_id).await
    }

    pub async fn get_open_question(
        &self,
        question_id: &str,
    ) -> Result<Option<QuestionRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT question_id, thread_id, environment_id, host, client, via, title, payload, state, created_at, updated_at
                 FROM questions WHERE question_id = ? AND state = 'open' LIMIT 1",
                params![question_id],
            )
            .await
            .map_err(storage_err)?;
        let Some(q) = rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| Self::row_to_question(&r))
        else {
            return Ok(None);
        };
        drop(rows);
        Ok(self.question_still_asks(&q).await?.then_some(q))
    }

    pub async fn close_question(
        &self,
        question_id: &str,
        state: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.exec_one(
            "UPDATE questions SET state = ?, updated_at = ? WHERE question_id = ? AND state = 'open'",
            params![state, now, question_id],
        )
        .await
    }

    // --- Agents ---

    pub async fn save_agent(&self, a: &AgentRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let a = a.clone();
        self.db
            .write(async move |tx| save_agent_tx(tx, &a).await)
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    fn row_to_agent(r: &Row) -> AgentRow {
        AgentRow {
            thread_id: col_str(r, "thread_id"),
            kind: col_str(r, "kind"),
            title: col_str(r, "title"),
            alert_id: col_i64(r, "alert_id"),
            target: col_str(r, "target"),
            client: col_str(r, "client"),
            environment_id: col_str(r, "environment_id"),
            host: col_str(r, "host"),
            link: col_str(r, "link"),
            request_text: col_str(r, "request_text"),
            state: col_str(r, "state"),
            run_status: col_str(r, "run_status"),
            question_pending: col_bool(r, "question_pending"),
            last_message: col_str(r, "last_message"),
            requested_by: col_str(r, "requested_by"),
            created_at: col_i64(r, "created_at"),
            updated_at: col_i64(r, "updated_at"),
            next_check: col_i64(r, "next_check"),
            reported_run: col_str(r, "reported_run"),
            terminal_run: col_str(r, "terminal_run"),
            terminal_seen: col_i64(r, "terminal_seen"),
        }
    }

    /// The agent whose thread is `thread_id`, or was before T3 moved it.
    pub async fn get_agent(&self, thread_id: &str) -> Result<Option<AgentRow>, PrismError> {
        let mut agent = self.agent_row(thread_id).await?;
        // Bounded: rows merged from two replicas could name each other.
        for _ in 0..16 {
            let Some(next) = agent.as_ref().and_then(AgentRow::moved_to) else {
                break;
            };
            match self.agent_row(&next).await? {
                Some(moved) => agent = Some(moved),
                None => break,
            }
        }
        Ok(agent)
    }

    /// T3 moved `from`'s thread: it goes on as `to`, and `from`'s row stays
    /// to lead whoever knows the old thread there. In one write.
    pub async fn move_agent(&self, from: &AgentRow, to: &AgentRow) -> Result<(), PrismError> {
        let left = AgentRow {
            state: "done".into(),
            link: to.link.clone(),
            updated_at: to.updated_at,
            ..from.clone()
        };
        let known = self.agent_row(&to.thread_id).await?;
        let _guard = self.alerts_lock.lock().await;
        // A thread that came back finds the row it left behind.
        let arrives = known.is_none_or(|row| row.moved_to().is_some());
        let to = to.clone();
        self.db
            .write(async move |tx| {
                if arrives {
                    save_agent_tx(tx, &to).await?;
                }
                save_agent_tx(tx, &left).await
            })
            .await
            .map_err(storage_err)
            .map(drop)
    }

    async fn agent_row(&self, thread_id: &str) -> Result<Option<AgentRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT thread_id, kind, title, alert_id, target, client, environment_id, host, link,
                        request_text, state, run_status, question_pending, last_message, requested_by,
                        created_at, updated_at, next_check, reported_run, terminal_run, terminal_seen
                 FROM agents WHERE thread_id = ? LIMIT 1",
                params![thread_id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| Self::row_to_agent(&r)))
    }

    pub async fn list_agents(&self) -> Result<Vec<AgentRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT thread_id, kind, title, alert_id, target, client, environment_id, host, link,
                        request_text, state, run_status, question_pending, last_message, requested_by,
                        created_at, updated_at, next_check, reported_run, terminal_run, terminal_seen
                 FROM agents ORDER BY created_at DESC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(Self::row_to_agent(&r));
        }
        out.retain(|agent| agent.moved_to().is_none());
        Ok(out)
    }

    pub async fn due_agents(&self, now: i64) -> Result<Vec<AgentRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT thread_id, kind, title, alert_id, target, client, environment_id, host, link,
                        request_text, state, run_status, question_pending, last_message, requested_by,
                        created_at, updated_at, next_check, reported_run, terminal_run, terminal_seen
                 FROM agents WHERE state != 'done' AND next_check <= ? ORDER BY next_check ASC",
                params![now],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(Self::row_to_agent(&r));
        }
        Ok(out)
    }

    // --- Outgoing Phone Call Requests ---

    pub async fn request_call(
        &self,
        request_id: &str,
        number: &str,
        requested_by: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if self.request_exists("call_requests", request_id).await? {
            return Ok(());
        }
        self.insert_one(
            "call_requests",
            "INSERT INTO call_requests (id, request_id, number, requested_by, requested_at, done_at, error)
             VALUES (?, ?, ?, ?, ?, NULL, NULL)",
            params![request_id, number, requested_by, now],
        )
        .await
    }

    pub async fn pending_call_requests(
        &self,
        since: i64,
    ) -> Result<Vec<CallRequestRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT request_id, number, requested_by, requested_at
                 FROM call_requests
                 WHERE done_at IS NULL AND requested_at >= ?
                 ORDER BY requested_at ASC, id ASC",
                params![since],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            out.push(CallRequestRow {
                request_id: row.get::<String>("request_id").map_err(storage_err)?,
                number: row.get::<String>("number").map_err(storage_err)?,
                requested_by: row.get::<String>("requested_by").map_err(storage_err)?,
                requested_at: row.get::<i64>("requested_at").map_err(storage_err)?,
            });
        }
        Ok(out)
    }

    pub async fn finish_call_request(
        &self,
        request_id: &str,
        now: i64,
        error: Option<&str>,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.exec_one(
            "UPDATE call_requests SET done_at = ?, error = ? WHERE request_id = ? AND done_at IS NULL",
            params![now, error.unwrap_or(""), request_id],
        )
        .await
    }

    // --- Agent Activity ---

    pub async fn save_agent_activity(&self, row: &AgentActivityRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut existing = self
            .db
            .query(
                "SELECT status, items_json FROM agent_activity WHERE agent_id = ?",
                params![row.agent_id.clone()],
            )
            .await
            .map_err(storage_err)?;
        let mut count = 0usize;
        let mut unchanged = false;
        while let Some(r) = existing.next().await.map_err(storage_err)? {
            count += 1;
            unchanged = count == 1
                && col_str(&r, "status") == row.status
                && col_str(&r, "items_json") == row.items_json;
        }
        drop(existing);
        if unchanged {
            return Ok(());
        }
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM agent_activity WHERE agent_id = ?",
                    params![row.agent_id.clone()],
                )
                .await?;
                let id = tx.next_id("agent_activity").await?;
                tx.execute(
                    "INSERT INTO agent_activity (id, agent_id, status, items_json, updated_at) VALUES (?, ?, ?, ?, ?)",
                    params![id, row.agent_id, row.status, row.items_json, row.updated_at],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn get_agent_activity(
        &self,
        agent_id: &str,
    ) -> Result<Option<AgentActivityRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT agent_id, status, items_json, updated_at FROM agent_activity WHERE agent_id = ? LIMIT 1",
                params![agent_id],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| AgentActivityRow {
                agent_id: col_str(&r, "agent_id"),
                status: col_str(&r, "status"),
                items_json: col_str(&r, "items_json"),
                updated_at: col_i64(&r, "updated_at"),
            }))
    }

    // --- Machines ---

    pub async fn upsert_machine(&self, row: &MachineRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut existing = self
            .db
            .query(
                "SELECT status_json, metrics_json FROM machines WHERE name = ?",
                params![row.name.clone()],
            )
            .await
            .map_err(storage_err)?;
        let mut count = 0usize;
        let mut unchanged = false;
        while let Some(r) = existing.next().await.map_err(storage_err)? {
            count += 1;
            unchanged = count == 1
                && col_str(&r, "status_json") == row.status_json
                && col_str(&r, "metrics_json") == row.metrics_json;
        }
        drop(existing);
        if unchanged {
            return Ok(());
        }
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM machines WHERE name = ?",
                    params![row.name.clone()],
                )
                .await?;
                let id = tx.next_id("machines").await?;
                tx.execute(
                    "INSERT INTO machines (id, name, status_json, metrics_json, updated_at) VALUES (?, ?, ?, ?, ?)",
                    params![id, row.name, row.status_json, row.metrics_json, row.updated_at],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn list_machines(&self) -> Result<Vec<MachineRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT name, status_json, metrics_json, updated_at FROM machines ORDER BY name ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_name = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let item = MachineRow {
                name: col_str(&r, "name"),
                status_json: col_str(&r, "status_json"),
                metrics_json: col_str(&r, "metrics_json"),
                updated_at: col_i64(&r, "updated_at"),
            };
            by_name.entry(item.name.clone()).or_insert(item);
        }
        Ok(by_name.into_values().collect())
    }

    // --- Projects ---

    pub async fn replace_projects(&self, projects: &[ProjectRow]) -> Result<(), PrismError> {
        self.replace_projects_where(projects, "").await
    }

    /// Replaces only the rows owned by a T3 machine's successful scan.
    pub async fn replace_machine_projects(
        &self,
        machine: &str,
        projects: &[ProjectRow],
    ) -> Result<(), PrismError> {
        self.replace_projects_where(projects, &format!("host:{machine}/"))
            .await
    }

    async fn replace_projects_where(
        &self,
        projects: &[ProjectRow],
        prefix: &str,
    ) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let key = |p: &ProjectRow| {
            (
                p.project_id.clone(),
                p.name.clone(),
                p.icon_json.clone(),
                p.machines_json.clone(),
                p.repository,
            )
        };
        let mut existing: Vec<_> = self
            .list_projects()
            .await?
            .iter()
            .filter(|p| p.project_id.starts_with(prefix))
            .map(key)
            .collect();
        existing.sort();
        let mut incoming: Vec<_> = projects.iter().map(key).collect();
        incoming.sort();
        if existing == incoming {
            return Ok(());
        }
        let projects = projects.to_vec();
        let prefix = prefix.to_owned();
        self.db
            .write(async move |tx| {
                tx.execute("DELETE FROM projects WHERE substr(project_id, 1, length(?)) = ?",
                    params![prefix.clone(), prefix]).await?;
                for p in projects {
                    let id = tx.next_id("projects").await?;
                    tx.execute(
                        "INSERT INTO projects (id, project_id, name, icon_json, machines_json, repository, updated_at)
                         VALUES (?, ?, ?, ?, ?, ?, ?)",
                        params![
                            id,
                            p.project_id,
                            p.name,
                            p.icon_json,
                            p.machines_json,
                            if p.repository { 1_i64 } else { 0_i64 },
                            p.updated_at,
                        ],
                    )
                    .await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    pub async fn list_projects(&self) -> Result<Vec<ProjectRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT project_id, name, icon_json, machines_json, repository, updated_at
                 FROM projects ORDER BY name ASC, project_id ASC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(ProjectRow {
                project_id: col_str(&r, "project_id"),
                name: col_str(&r, "name"),
                icon_json: col_str(&r, "icon_json"),
                machines_json: col_str(&r, "machines_json"),
                repository: col_bool(&r, "repository"),
                updated_at: col_i64(&r, "updated_at"),
            });
        }
        Ok(out)
    }

    // --- Settings ---

    pub async fn set_setting(&self, key: &str, value: &str, now: i64) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut existing = self
            .db
            .query("SELECT value FROM settings WHERE key = ?", params![key])
            .await
            .map_err(storage_err)?;
        let mut count = 0usize;
        let mut unchanged = false;
        while let Some(r) = existing.next().await.map_err(storage_err)? {
            count += 1;
            unchanged = count == 1 && col_str(&r, "value") == value;
        }
        drop(existing);
        if unchanged {
            return Ok(());
        }
        let key = key.to_owned();
        let value = value.to_owned();
        self.db
            .write(async move |tx| {
                tx.execute("DELETE FROM settings WHERE key = ?", params![key.clone()])
                    .await?;
                let id = tx.next_id("settings").await?;
                tx.execute(
                    "INSERT INTO settings (id, key, value, updated_at) VALUES (?, ?, ?, ?)",
                    params![id, key, value, now],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(())
    }

    /// Removes setting `key`; true when there was one.
    pub async fn delete_setting(&self, key: &str) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if self.get_setting(key).await?.is_none() {
            return Ok(false);
        }
        let key = key.to_owned();
        self.db
            .write(async move |tx| {
                tx.execute("DELETE FROM settings WHERE key = ?", params![key])
                    .await
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    pub async fn get_setting(&self, key: &str) -> Result<Option<String>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT value FROM settings WHERE key = ? ORDER BY updated_at DESC LIMIT 1",
                params![key],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| col_str(&r, "value")))
    }

    pub async fn list_settings(&self) -> Result<Vec<SettingRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT key, value, updated_at FROM settings ORDER BY key ASC, updated_at DESC",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_key = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let item = SettingRow {
                key: col_str(&r, "key"),
                value: col_str(&r, "value"),
                updated_at: col_i64(&r, "updated_at"),
            };
            by_key.entry(item.key.clone()).or_insert(item);
        }
        Ok(by_key.into_values().collect())
    }

    // --- Android Releases ---

    pub async fn get_android_release(
        &self,
        package: &str,
    ) -> Result<Option<AndroidReleaseRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT package, version_code, version_name, sha256, size, uploaded_at, uploaded_by, stored_on
                 FROM android_releases WHERE package = ? ORDER BY version_code DESC LIMIT 1",
                params![package],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| AndroidReleaseRow {
                package: col_str(&r, "package"),
                version_code: col_i64(&r, "version_code"),
                version_name: col_str(&r, "version_name"),
                sha256: col_str(&r, "sha256"),
                size: col_i64(&r, "size"),
                uploaded_at: col_i64(&r, "uploaded_at"),
                uploaded_by: col_str(&r, "uploaded_by"),
                stored_on: col_str(&r, "stored_on"),
            }))
    }

    /// Publishes a new Android release if `version_code` is strictly greater
    /// than the currently published version for that package. Returns `Ok(false)`
    /// on version conflict.
    /// The published release of every package.
    pub async fn list_android_releases(&self) -> Result<Vec<AndroidReleaseRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT DISTINCT package FROM android_releases ORDER BY package",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut packages = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            packages.push(col_str(&r, "package"));
        }
        drop(rows);
        let mut out = Vec::new();
        for p in packages {
            if let Some(rel) = self.get_android_release(&p).await? {
                out.push(rel);
            }
        }
        Ok(out)
    }

    pub async fn put_android_release(&self, row: &AndroidReleaseRow) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut existing = self
            .db
            .query(
                "SELECT version_code FROM android_releases WHERE package = ? ORDER BY version_code DESC LIMIT 1",
                params![row.package.clone()],
            )
            .await
            .map_err(storage_err)?;
        if let Some(first) = existing.next().await.map_err(storage_err)?
            && row.version_code <= col_i64(&first, "version_code")
        {
            return Ok(false);
        }
        drop(existing);
        let row = row.clone();
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM android_releases WHERE package = ?",
                    params![row.package.clone()],
                )
                .await?;
                let id = tx.next_id("android_releases").await?;
                tx.execute(
                    "INSERT INTO android_releases (id, package, version_code, version_name, sha256, size, uploaded_at, uploaded_by, stored_on)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    params![
                        id,
                        row.package,
                        row.version_code,
                        row.version_name,
                        row.sha256,
                        row.size,
                        row.uploaded_at,
                        row.uploaded_by,
                        row.stored_on,
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }
}

/// Replaces the agent's row inside a transaction.
pub(crate) async fn save_agent_tx(
    tx: &mut rocky_sdk::Transaction,
    a: &AgentRow,
) -> Result<(), rocky_sdk::Error> {
    let a = a.clone();
    tx.execute(
        "DELETE FROM agents WHERE thread_id = ?",
        params![a.thread_id.clone()],
    )
    .await?;
    let id = tx.next_id("agents").await?;
    tx.execute(
        "INSERT INTO agents (id,
            thread_id, kind, title, alert_id, target, client, environment_id, host, link,
            request_text, state, run_status, question_pending, last_message, requested_by,
            created_at, updated_at, next_check, reported_run, terminal_run, terminal_seen
         ) VALUES (?, ?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
        params![
            id,
            a.thread_id,
            a.kind,
            a.title,
            a.alert_id,
            a.target,
            a.client,
            a.environment_id,
            a.host,
            a.link,
            a.request_text,
            a.state,
            a.run_status,
            if a.question_pending { 1_i64 } else { 0_i64 },
            a.last_message,
            a.requested_by,
            a.created_at,
            a.updated_at,
            a.next_check,
            a.reported_run,
            a.terminal_run,
            a.terminal_seen,
        ],
    )
    .await
    .map(drop)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// An older app's requests end with a word to the owner, once, and go
    /// with the other finished rows. Nothing else is touched.
    #[tokio::test]
    async fn an_older_apps_thread_requests_end_and_are_pruned() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        assert_eq!(
            client
                .end_stored_thread_requests("x", 1)
                .await
                .expect("none"),
            0
        );
        for (table, columns, values) in [
            (
                "agent_requests",
                "task, target, request_text, model_json, project_id, claimed_by, claimed_at, thread_id, link",
                "'do', '', 'x', '', '', 'host:demo-tp', 100, '', ''",
            ),
            (
                "agent_messages",
                "agent_id, kind, text",
                "'t1', 'message', 'go on'",
            ),
            (
                "question_answers",
                "question_id, answers_json",
                "'q1', '{}'",
            ),
        ] {
            for (id, done) in [("open", "NULL"), ("done", "50")] {
                let sql = format!(
                    "INSERT INTO {table} (id, request_id, requested_by, requested_at, done_at, error, {columns})
                     VALUES (?, '{id}', 'demo-pixel', 100, {done}, '', {values})"
                );
                client
                    .insert_one(table, &sql, params![])
                    .await
                    .expect(table);
            }
        }
        let ask = |id: &str| QuestionRow {
            question_id: id.into(),
            payload: "{}".into(),
            state: "open".into(),
            created_at: 100,
            updated_at: 100,
            ..QuestionRow::default()
        };
        for id in ["prism.relaunch.agent_requests.r1.1", "q-of-t3"] {
            client.upsert_open_question(&ask(id)).await.expect("ask");
        }
        for key in ["agent.message.attachments.m1", "model"] {
            client.set_setting(key, "[]", 100).await.expect("setting");
        }

        assert_eq!(
            client
                .end_stored_thread_requests("Update", 200)
                .await
                .expect("end"),
            3
        );
        let rows = async |table: &str| {
            let sql = format!("SELECT request_id, done_at, error FROM {table} ORDER BY done_at");
            let mut rows = client.db.query(&sql, params![]).await.expect(table);
            let mut out = Vec::new();
            while let Some(r) = rows.next().await.expect("row") {
                out.push((
                    col_str(&r, "request_id"),
                    col_opt_i64(&r, "done_at"),
                    col_str(&r, "error"),
                ));
            }
            out
        };
        for table in ["agent_requests", "agent_messages", "question_answers"] {
            assert_eq!(
                rows(table).await,
                [
                    ("done".to_string(), Some(50), String::new()),
                    ("open".to_string(), Some(200), "Update".to_string())
                ],
                "{table}"
            );
        }
        let open = client.list_open_questions().await.expect("open");
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].question_id, "q-of-t3");
        let settings = client.list_settings().await.expect("settings");
        assert_eq!(settings.len(), 1);
        assert_eq!(settings[0].key, "model");
        assert_eq!(
            client
                .end_stored_thread_requests("Update", 300)
                .await
                .expect("again"),
            0
        );
        // The files of a message that had ended go too.
        let left = "agent.message.attachments.m2";
        client.set_setting(left, "[]", 300).await.expect("setting");
        let ended = client.end_stored_thread_requests("Update", 300).await;
        assert_eq!(ended.expect("again"), 0);
        assert_eq!(client.get_setting(left).await.expect("get"), None);

        client.prune_phase3(300, 150).await.expect("prune");
        for table in ["agent_requests", "agent_messages", "question_answers"] {
            assert_eq!(rows(table).await.len(), 1, "{table}");
        }
        client.close().await.expect("close");
    }
}
