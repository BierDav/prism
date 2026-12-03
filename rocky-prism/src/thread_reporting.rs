//! Agent-written Assistant widgets and answers. The T3 scanner owns its
//! running-thread rows independently of these tables.

use crate::client::{PrismClient, storage_err};
use crate::{PrismError, RunningThreadRow};
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, btree_map::Entry};

pub const RECENT_THREAD_ANSWER_MS: i64 = 24 * 60 * 60 * 1000;
const THREAD_REPORTING_KEEP_MS: i64 = 7 * RECENT_THREAD_ANSWER_MS;

/// A report or a patch, where omitted widgets keep their current values.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ThreadReport {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub task_list: Option<Vec<ReportTask>>,
    #[serde(alias = "benchmark_scores", skip_serializing_if = "Option::is_none")]
    pub metrics: Option<Vec<ReportMetric>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub screenshots: Option<Vec<ReportScreenshot>>,
    #[serde(alias = "note", skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReportTask {
    pub label: String,
    pub status: ReportTaskStatus,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReportTaskStatus {
    Pending,
    InProgress,
    Done,
    Failed,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ReportMetric {
    pub name: String,
    pub value: f64,
    pub unit: Option<String>,
    pub delta: Option<f64>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ReportScreenshot {
    pub url_or_data: String,
    pub caption: Option<String>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct ThreadAnswer {
    pub answer_text: String,
    pub answered_at_ms: i64,
}

/// The thread's identity when it answered, so its reply can still be shown
/// and opened in T3 when the running-thread row is removed.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ThreadAnswerRow {
    pub thread: RunningThreadRow,
    pub answer: ThreadAnswer,
}

type ThreadKey = (String, String);

fn answer_row(row: &Row) -> Result<ThreadAnswerRow, PrismError> {
    let thread_json: String = row.get("thread_json").map_err(storage_err)?;
    Ok(ThreadAnswerRow {
        thread: serde_json::from_str(&thread_json).map_err(storage_err)?,
        answer: ThreadAnswer {
            answer_text: row.get("answer_text").map_err(storage_err)?,
            answered_at_ms: row.get("answered_at_ms").map_err(storage_err)?,
        },
    })
}

impl PrismClient {
    pub async fn update_thread_report(
        &self,
        host: &str,
        thread_id: &str,
        patch: ThreadReport,
        now_ms: i64,
    ) -> Result<(), PrismError> {
        let widgets: BTreeMap<String, serde_json::Value> =
            serde_json::from_value(serde_json::to_value(patch).map_err(storage_err)?)
                .map_err(storage_err)?;
        let (host, thread_id) = (host.to_owned(), thread_id.to_owned());
        self.db
            .write(async move |tx| {
                for (widget, payload) in widgets {
                    // Independent rows let patches to different widgets converge
                    // even when different Rocky replicas accept them.
                    tx.execute(
                        "DELETE FROM thread_reports WHERE host = ? AND thread_id = ? AND widget = ? AND updated_at_ms <= ?",
                        params![host.clone(), thread_id.clone(), widget.clone(), now_ms],
                    )
                    .await?;
                    let id = tx.next_id("thread_reports").await?;
                    tx.execute(
                        "INSERT INTO thread_reports (id, host, thread_id, widget, payload_json, updated_at_ms) VALUES (?, ?, ?, ?, ?, ?)",
                        params![id, host.clone(), thread_id.clone(), widget, payload.to_string(), now_ms],
                    )
                    .await?;
                }
                Ok::<(), rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// Widget rows for fresh scanner entries. Local replacements delete the
    /// previous row, and concurrent replacements converge by time and row ID.
    pub async fn list_active_thread_reports(
        &self,
        now_ms: i64,
    ) -> Result<BTreeMap<ThreadKey, ThreadReport>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT host, thread_id, widget, payload_json FROM thread_reports AS report
                 WHERE updated_at_ms >= ? AND EXISTS (
                     SELECT 1 FROM running_threads AS thread
                     WHERE thread.host = report.host AND thread.thread_id = report.thread_id
                       AND thread.seen_at >= ?
                 )
                 ORDER BY updated_at_ms DESC, id DESC",
                params![
                    now_ms - THREAD_REPORTING_KEEP_MS,
                    now_ms / 1000 - crate::RUNNING_THREAD_STALE_SECS
                ],
            )
            .await
            .map_err(storage_err)?;
        let mut reports = BTreeMap::<ThreadKey, serde_json::Map<String, serde_json::Value>>::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let key = (
                row.get("host").map_err(storage_err)?,
                row.get("thread_id").map_err(storage_err)?,
            );
            let widget: String = row.get("widget").map_err(storage_err)?;
            let report = reports.entry(key).or_default();
            if !report.contains_key(&widget) {
                let payload: String = row.get("payload_json").map_err(storage_err)?;
                report.insert(widget, serde_json::from_str(&payload).map_err(storage_err)?);
            }
        }
        reports
            .into_iter()
            .map(|(key, report)| {
                let report = serde_json::from_value(serde_json::Value::Object(report))
                    .map_err(storage_err)?;
                Ok((key, report))
            })
            .collect()
    }

    pub async fn save_thread_answer(&self, row: &ThreadAnswerRow) -> Result<(), PrismError> {
        let thread_json = serde_json::to_string(&row.thread).map_err(storage_err)?;
        let ThreadAnswerRow { thread, answer } = row.clone();
        let ThreadAnswer {
            answer_text,
            answered_at_ms,
        } = answer;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM thread_answers WHERE host = ? AND thread_id = ? AND answered_at_ms <= ?",
                    params![thread.host.clone(), thread.thread_id.clone(), answered_at_ms],
                )
                .await?;
                let id = tx.next_id("thread_answers").await?;
                tx.execute(
                    "INSERT INTO thread_answers (id, host, thread_id, thread_json, answer_text, answered_at_ms) VALUES (?, ?, ?, ?, ?, ?)",
                    params![id, thread.host, thread.thread_id, thread_json, answer_text, answered_at_ms],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Latest answer per host and thread, including those that stopped.
    pub async fn list_thread_answers(
        &self,
        now_ms: i64,
    ) -> Result<BTreeMap<ThreadKey, ThreadAnswerRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT host, thread_id, thread_json, answer_text, answered_at_ms FROM thread_answers
                 WHERE answered_at_ms >= ? ORDER BY answered_at_ms DESC, id DESC",
                params![now_ms - THREAD_REPORTING_KEEP_MS],
            )
            .await
            .map_err(storage_err)?;
        let mut answers = BTreeMap::new();
        while let Some(row) = rows.next().await.map_err(storage_err)? {
            let key = (
                row.get("host").map_err(storage_err)?,
                row.get("thread_id").map_err(storage_err)?,
            );
            if let Entry::Vacant(slot) = answers.entry(key) {
                slot.insert(answer_row(&row)?);
            }
        }
        Ok(answers)
    }

    pub async fn last_thread_answer(
        &self,
        host: &str,
        thread_id: &str,
        now_ms: i64,
    ) -> Result<Option<ThreadAnswer>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT answer_text, answered_at_ms FROM thread_answers
                 WHERE host = ? AND thread_id = ? AND answered_at_ms >= ?
                 ORDER BY answered_at_ms DESC, id DESC LIMIT 1",
                params![
                    host.to_owned(),
                    thread_id.to_owned(),
                    now_ms - THREAD_REPORTING_KEEP_MS
                ],
            )
            .await
            .map_err(storage_err)?;
        rows.next()
            .await
            .map_err(storage_err)?
            .map(|row| {
                Ok(ThreadAnswer {
                    answer_text: row.get("answer_text").map_err(storage_err)?,
                    answered_at_ms: row.get("answered_at_ms").map_err(storage_err)?,
                })
            })
            .transpose()
    }

    pub async fn prune_thread_reporting(&self, now_ms: i64) -> Result<(), PrismError> {
        let before = now_ms - THREAD_REPORTING_KEEP_MS;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM thread_reports WHERE updated_at_ms < ?",
                    params![before],
                )
                .await?;
                tx.execute(
                    "DELETE FROM thread_answers WHERE answered_at_ms < ?",
                    params![before],
                )
                .await?;
                Ok::<(), rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }
}
