//! Launch records: the one authoritative assignment of a request that
//! starts a T3 thread (a new agent, an alert fix), and what became of its
//! launch.
//!
//! T3 deduplicates a launch's `clientRequestId` only within one MCP session,
//! its thread list leaves archived threads out, filters by the current
//! title and pages, so no runner can prove that an earlier launch by
//! someone else (or by itself before a crash) did not start a thread. So:
//!
//! - Before a runner calls `t3_thread_launch` it writes the request's
//!   record ([`LaunchState::Started`]): the destination (machine, project,
//!   the T3 it calls and the T3 the thread runs on), the runner and its MCP
//!   session. After T3 answers it records the thread
//!   ([`LaunchState::Launched`]).
//! - Whoever runs the request again (a retry, a new leader, a device or a
//!   host taking it over) reads the record first. Launched: it reuses the
//!   thread. Started without a thread (the outcome is unknown): it looks
//!   for the thread on the recorded T3 by the request's marker; found, it
//!   reuses it. Not found: it never launches again by itself. The record
//!   becomes [`LaunchState::Uncertain`] and the owner is asked through
//!   Prism's questions ("may already be running on <host>. Launch
//!   again?"). Only their yes ([`LaunchState::Relaunch`]) starts another
//!   launch, on the same assignment; their no ([`LaunchState::Declined`])
//!   ends the request. A lookup that fails (T3 doesn't answer) changes
//!   nothing: the request stays pending and is retried with a backoff.
//! - A runner other than the recorded one never sends the request to
//!   another machine or project: the record is the assignment. A host that
//!   is down and holds a request with a record keeps it.
//!
//! Records are rows of the replicated `settings` table
//! (`prism.launch.<table>.<request_id>`): written only around a launch,
//! never while a request waits, and pruned with the finished requests.

use crate::alerts::Notification;
use crate::client::{PrismClient, storage_err};
use crate::phase3::RequestTable;
use crate::types::PrismError;
use rocky_sdk::params;
use serde::{Deserialize, Serialize};
use serde_json::json;

/// The `settings` key prefix of launch records.
pub const LAUNCH_PREFIX: &str = "prism.launch.";
/// The question ID prefix of the owner's "launch again?" questions.
pub const RELAUNCH_QUESTION_PREFIX: &str = "prism.relaunch.";
/// The `client` of a question Prism asks itself: no T3 lists it, so no
/// scan closes it, and no host is routed its answer.
pub const PRISM_QUESTION_CLIENT: &str = "prism";
/// The answers to a "launch again?" question.
pub const RELAUNCH_YES: &str = "Launch again";
pub const RELAUNCH_NO: &str = "Don't launch";

/// What became of a request's launch.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum LaunchState {
    /// The runner is about to call T3, or called it and never heard back.
    #[default]
    Started,
    /// T3 answered with the thread.
    Launched,
    /// The thread wasn't found after an unknown outcome: the owner decides.
    Uncertain,
    /// The owner said to launch again, on the same assignment.
    Relaunch,
    /// The owner said not to launch again.
    Declined,
}

/// One request's launch ([`LAUNCH_PREFIX`]).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct LaunchRecord {
    /// `agent_requests` or `alert_actions`.
    pub table: String,
    pub request_id: String,
    pub state: LaunchState,
    /// Who launched it: a worker, `host:<machine>` or `device:<name>`.
    pub runner: String,
    /// The request's resolved target: `cluster` or a machine.
    pub machine: String,
    /// The resolved project (agents).
    pub project_id: String,
    /// The T3 the runner called, and the link on it (`environmentId`).
    pub client: String,
    pub environment_id: String,
    /// The T3 the thread runs on.
    pub host: String,
    /// The MCP session the launch went out on, for the log.
    pub session: String,
    /// The title the launch set (agents), for the owner's question.
    pub title: String,
    /// When the launch (this attempt) started.
    pub started_at: i64,
    /// 1 for the first launch, one more per launch the owner allowed.
    pub attempt: u32,
    pub thread_id: String,
    pub link: String,
}

impl LaunchRecord {
    /// Where the thread runs, as the owner reads it.
    pub fn place(&self) -> &str {
        if !self.host.is_empty() {
            &self.host
        } else if !self.client.is_empty() {
            &self.client
        } else if !self.machine.is_empty() {
            &self.machine
        } else {
            "the cluster machine"
        }
    }

    /// The owner's question about this record's attempt.
    pub fn question_id(&self) -> String {
        format!(
            "{RELAUNCH_QUESTION_PREFIX}{}.{}.{}",
            self.table, self.request_id, self.attempt
        )
    }
}

fn record_key(table: RequestTable, request_id: &str) -> String {
    format!("{LAUNCH_PREFIX}{}.{request_id}", table.name())
}

/// What the owner answered to a "launch again?" question, if it is one.
pub fn relaunch_answer(question_id: &str, answers_json: &str) -> Option<Result<bool, String>> {
    if !question_id.starts_with(RELAUNCH_QUESTION_PREFIX) {
        return None;
    }
    let answers: serde_json::Map<String, serde_json::Value> = match serde_json::from_str(
        answers_json,
    ) {
        Ok(a) => a,
        Err(_) => return Some(Err("Answers are strings or lists of strings.".into())),
    };
    let said = |label: &str| {
        answers.values().any(|v| match v {
            serde_json::Value::String(s) => s.trim() == label,
            serde_json::Value::Array(a) => a.iter().any(|s| s.as_str() == Some(label)),
            _ => false,
        })
    };
    Some(if said(RELAUNCH_YES) {
        Ok(true)
    } else if said(RELAUNCH_NO) {
        Ok(false)
    } else {
        Err(format!("Answer {RELAUNCH_YES:?} or {RELAUNCH_NO:?}."))
    })
}

impl PrismClient {
    /// The launch record of `request_id` in `table`, if a launch started.
    pub async fn launch_record(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<Option<LaunchRecord>, PrismError> {
        Ok(self
            .get_setting(&record_key(table, request_id))
            .await?
            .and_then(|raw| serde_json::from_str(&raw).ok()))
    }

    /// Whether a launch of `request_id` started and its thread isn't known:
    /// no runner but the one holding it may take it over.
    pub async fn launch_unsettled(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<bool, PrismError> {
        Ok(self
            .launch_record(table, request_id)
            .await?
            .is_some_and(|r| r.state != LaunchState::Launched))
    }

    /// Writes `record` (one write): a runner does before it calls T3
    /// ([`LaunchState::Started`]) and after T3 answered
    /// ([`LaunchState::Launched`]).
    pub async fn save_launch(&self, record: &LaunchRecord, now: i64) -> Result<(), PrismError> {
        let table = match record.table.as_str() {
            "agent_requests" => RequestTable::AgentRequests,
            "alert_actions" => RequestTable::AlertActions,
            other => {
                return Err(PrismError::InvalidInput(format!(
                    "{other:?} has no launches"
                )));
            }
        };
        let value = serde_json::to_string(record).map_err(storage_err)?;
        self.set_setting(&record_key(table, &record.request_id), &value, now)
            .await
    }

    /// The launch's outcome is unknown and its thread wasn't found: the
    /// record becomes [`LaunchState::Uncertain`] and the owner is asked,
    /// with the question, its push (the leader's outbox) and the record in
    /// one transaction. Writes nothing when the record is uncertain already.
    pub async fn ask_relaunch(&self, record: &LaunchRecord, now: i64) -> Result<(), PrismError> {
        let table = match record.table.as_str() {
            "agent_requests" => RequestTable::AgentRequests,
            _ => RequestTable::AlertActions,
        };
        if self
            .launch_record(table, &record.request_id)
            .await?
            .is_some_and(|r| r.state == LaunchState::Uncertain && r.attempt == record.attempt)
        {
            return Ok(());
        }
        let mut uncertain = record.clone();
        uncertain.state = LaunchState::Uncertain;
        let what = if uncertain.title.is_empty() {
            format!("Request {}", uncertain.request_id)
        } else {
            format!("{:?}", uncertain.title)
        };
        let text = format!(
            "{what} may already be running on {}: its launch never reported back and its thread wasn't found. Launch again?",
            uncertain.place()
        );
        let question_id = uncertain.question_id();
        let payload = json!({"questions": [{
            "id": "relaunch",
            "header": "Launch again?",
            "question": text,
            "multiSelect": false,
            "options": [
                {"label": RELAUNCH_YES, "description": format!("Start it again on {}.", uncertain.place())},
                {"label": RELAUNCH_NO, "description": "End the request; look for the thread in T3."},
            ],
        }]});
        let n = Notification {
            kind: "agent.question".into(),
            key: format!("agent.question:{question_id}"),
            time: now,
            title: "Launch again?".into(),
            body: text,
            question_id: question_id.clone(),
            ..Notification::default()
        };
        let pending = self.pending_push_row(&n).await?;
        let key = record_key(table, &uncertain.request_id);
        let value = serde_json::to_string(&uncertain).map_err(storage_err)?;
        let _guard = self.alerts_lock.lock().await;
        let open = self.get_open_question(&question_id).await?.is_some();
        self.db
            .write(async move |tx| {
                crate::alerts::set_setting_tx(tx, &key, &value, now).await?;
                if !open {
                    let id = tx.next_id("questions").await?;
                    tx.execute(
                        "INSERT INTO questions (id, question_id, thread_id, environment_id, host, client, via, title, payload, state, created_at, updated_at)
                         VALUES (?, ?, '', '', '', ?, '', ?, ?, 'open', ?, ?)",
                        params![
                            id,
                            question_id,
                            PRISM_QUESTION_CLIENT,
                            "Launch again?",
                            payload.to_string(),
                            now,
                            now
                        ],
                    )
                    .await?;
                }
                if let Some((key, value)) = pending {
                    crate::alerts::set_setting_tx(tx, &key, &value, now).await?;
                }
                Ok::<_, rocky_sdk::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// Applies the owner's answer to a "launch again?" question: the record
    /// becomes [`LaunchState::Relaunch`] or [`LaunchState::Declined`] and the
    /// question closes. Nothing else: the request's runner acts on it. An
    /// answer to an attempt that is no longer uncertain changes nothing.
    pub async fn answer_relaunch(
        &self,
        question_id: &str,
        yes: bool,
        now: i64,
    ) -> Result<(), PrismError> {
        let rest = question_id
            .strip_prefix(RELAUNCH_QUESTION_PREFIX)
            .ok_or_else(|| PrismError::InvalidInput("not a relaunch question".into()))?;
        let (table, rest) = rest
            .split_once('.')
            .ok_or_else(|| PrismError::InvalidInput("not a relaunch question".into()))?;
        let (request_id, attempt) = rest
            .rsplit_once('.')
            .ok_or_else(|| PrismError::InvalidInput("not a relaunch question".into()))?;
        let table = match table {
            "agent_requests" => RequestTable::AgentRequests,
            "alert_actions" => RequestTable::AlertActions,
            _ => return Err(PrismError::InvalidInput("not a relaunch question".into())),
        };
        if let Some(mut record) = self.launch_record(table, request_id).await?
            && record.state == LaunchState::Uncertain
            && record.attempt.to_string() == attempt
        {
            record.state = if yes {
                LaunchState::Relaunch
            } else {
                LaunchState::Declined
            };
            self.save_launch(&record, now).await?;
        }
        self.close_question(question_id, "answered", now).await
    }

    /// Forgets the launch records of requests finished (or gone) before
    /// `before`, with the requests (`prune_phase3`).
    pub async fn prune_launches(&self, before: i64) -> Result<usize, PrismError> {
        let mut gone = Vec::new();
        for row in self.list_settings().await? {
            let Some(rest) = row.key.strip_prefix(LAUNCH_PREFIX) else {
                continue;
            };
            let Ok(record) = serde_json::from_str::<LaunchRecord>(&row.value) else {
                gone.push(row.key);
                continue;
            };
            if record.started_at >= before {
                continue;
            }
            let table = if rest.starts_with("agent_requests.") {
                "agent_requests"
            } else {
                "alert_actions"
            };
            let mut rows = self
                .db
                .query(
                    &format!("SELECT done_at FROM {table} WHERE request_id = ?"),
                    params![record.request_id.clone()],
                )
                .await
                .map_err(storage_err)?;
            let mut open = false;
            while let Some(r) = rows.next().await.map_err(storage_err)? {
                open |= r.get::<Option<i64>>("done_at").ok().flatten().is_none();
            }
            if !open {
                gone.push(row.key);
            }
        }
        for key in &gone {
            self.delete_setting(key).await?;
        }
        Ok(gone.len())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn relaunch_answers_read_the_options() {
        let q = "prism.relaunch.agent_requests.r1.1";
        assert_eq!(
            relaunch_answer(q, r#"{"Launch again?": "Launch again"}"#),
            Some(Ok(true))
        );
        assert_eq!(
            relaunch_answer(q, r#"{"relaunch": ["Don't launch"]}"#),
            Some(Ok(false))
        );
        assert!(matches!(relaunch_answer(q, r#"{"x": "maybe"}"#), Some(Err(_))));
        assert_eq!(relaunch_answer("req-1", "{}"), None);
    }

    #[tokio::test]
    async fn an_uncertain_launch_asks_the_owner_once_and_takes_their_answer() {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        let record = LaunchRecord {
            table: "agent_requests".into(),
            request_id: "r1".into(),
            runner: "host:david-tp".into(),
            machine: "david-tp".into(),
            host: "david-tp".into(),
            client: "david-tp".into(),
            title: "clean up".into(),
            started_at: 100,
            attempt: 1,
            ..LaunchRecord::default()
        };
        client.save_launch(&record, 100).await.expect("started");
        assert!(
            client
                .launch_unsettled(RequestTable::AgentRequests, "r1")
                .await
                .expect("unsettled")
        );
        client.ask_relaunch(&record, 200).await.expect("ask");
        client.ask_relaunch(&record, 230).await.expect("ask again");
        let open = client.list_open_questions().await.expect("questions");
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].question_id, "prism.relaunch.agent_requests.r1.1");
        assert!(open[0].payload.contains("david-tp"));
        let pending = client.pending_pushes().await.expect("pushes");
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].kind, "agent.question");
        assert_eq!(
            client
                .launch_record(RequestTable::AgentRequests, "r1")
                .await
                .expect("record")
                .expect("some")
                .state,
            LaunchState::Uncertain
        );

        client
            .answer_relaunch(&open[0].question_id, true, 300)
            .await
            .expect("answer");
        assert!(client.list_open_questions().await.expect("q").is_empty());
        assert_eq!(
            client
                .launch_record(RequestTable::AgentRequests, "r1")
                .await
                .expect("record")
                .expect("some")
                .state,
            LaunchState::Relaunch
        );
        client.close().await.expect("close");
    }
}
