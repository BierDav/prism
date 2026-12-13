//! What T3 threads publish through Prism MCP (docs/prism-mcp.md):
//!
//! - `agent_status`: a thread's own current status, an A2UI v1.0 surface the
//!   apps draw on the agent's activity (`statusSurface`). One row per
//!   thread, replaced on every change, at most one change per
//!   [`AGENT_STATUS_MIN_INTERVAL_SECS`]. The worker validates the surface and
//!   the thread's owner before it is stored (worker/src/agent_status.rs).

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};

fn col_str(r: &Row, col: &str) -> String {
    r.get::<String>(col).unwrap_or_default()
}

fn col_i64(r: &Row, col: &str) -> i64 {
    r.get::<i64>(col).unwrap_or_default()
}

/// A status surface's JSON at most, in bytes.
pub const AGENT_STATUS_MAX_BYTES: usize = 16 << 10;
/// A thread ID at most, in bytes.
pub const AGENT_STATUS_THREAD_MAX: usize = 256;
/// Statuses not changed for this long are dropped on the next write.
pub const AGENT_STATUS_KEEP_SECS: i64 = 7 * 24 * 60 * 60;
/// A thread changes its status at most once in this many seconds: every
/// change replicates to every replica, the phones' too.
pub const AGENT_STATUS_MIN_INTERVAL_SECS: i64 = 5;

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AgentStatusRow {
    /// The T3 thread (a Prism agent's ID is its thread's).
    pub thread_id: String,
    /// The dev host that published it.
    pub machine: String,
    /// The surface as JSON: `{surfaceId, catalogId, components, dataModel}`.
    pub surface_json: String,
    pub updated_at: i64,
}

/// How [`PrismClient::set_agent_status`] went.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum StatusWrite {
    Written,
    /// The same status as stored: nothing written.
    Unchanged,
    /// Changed too soon after the last change: try again in this many seconds.
    TooSoon(i64),
}

fn status_row(r: &Row) -> AgentStatusRow {
    AgentStatusRow {
        thread_id: col_str(r, "thread_id"),
        machine: col_str(r, "machine"),
        surface_json: col_str(r, "surface_json"),
        updated_at: col_i64(r, "updated_at"),
    }
}

impl PrismClient {
    /// The status thread `thread_id` published last, if any.
    pub async fn get_agent_status(
        &self,
        thread_id: &str,
    ) -> Result<Option<AgentStatusRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT thread_id, machine, surface_json, updated_at FROM agent_status
                 WHERE thread_id = ? ORDER BY updated_at DESC, id DESC LIMIT 1",
                params![thread_id.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| status_row(&r)))
    }

    /// Replaces the thread's status with `row`, unless it is the same or
    /// the last change was less than [`AGENT_STATUS_MIN_INTERVAL_SECS`] ago,
    /// and drops statuses no thread changed for [`AGENT_STATUS_KEEP_SECS`].
    pub async fn set_agent_status(&self, row: &AgentStatusRow) -> Result<StatusWrite, PrismError> {
        if row.thread_id.is_empty() || row.thread_id.len() > AGENT_STATUS_THREAD_MAX {
            return Err(PrismError::InvalidInput("invalid thread ID".into()));
        }
        if row.surface_json.len() > AGENT_STATUS_MAX_BYTES {
            return Err(PrismError::InvalidInput(format!(
                "a status surface holds at most {AGENT_STATUS_MAX_BYTES} bytes"
            )));
        }
        let _guard = self.alerts_lock.lock().await;
        if let Some(have) = self.get_agent_status(&row.thread_id).await? {
            if have.surface_json == row.surface_json && have.machine == row.machine {
                return Ok(StatusWrite::Unchanged);
            }
            let wait = have.updated_at + AGENT_STATUS_MIN_INTERVAL_SECS - row.updated_at;
            if wait > 0 {
                return Ok(StatusWrite::TooSoon(wait));
            }
        }
        let r = row.clone();
        let stale = r.updated_at - AGENT_STATUS_KEEP_SECS;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM agent_status WHERE thread_id = ? OR updated_at < ?",
                    params![r.thread_id.clone(), stale],
                )
                .await?;
                let id = tx.next_id("agent_status").await?;
                tx.execute(
                    "INSERT INTO agent_status (id, thread_id, machine, surface_json, updated_at)
                     VALUES (?, ?, ?, ?, ?)",
                    params![id, r.thread_id, r.machine, r.surface_json, r.updated_at],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(StatusWrite::Written)
    }

    /// Removes the thread's status; whether it had one.
    pub async fn clear_agent_status(&self, thread_id: &str) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if self.get_agent_status(thread_id).await?.is_none() {
            return Ok(false);
        }
        self.exec_one(
            "DELETE FROM agent_status WHERE thread_id = ?",
            params![thread_id.to_owned()],
        )
        .await?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests;
