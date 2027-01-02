//! Launch records: the one authoritative assignment of a request that
//! starts a T3 thread (a new agent, an alert fix), and what became of each
//! attempt to launch it.
//!
//! T3 deduplicates a launch's `clientRequestId` only within one MCP session,
//! its thread list leaves archived threads out and pages, so no runner can
//! prove that an earlier launch by someone else (or by itself before a
//! crash) did not start a thread. So:
//!
//! - Before a runner calls `t3_thread_launch` it records the attempt
//!   ([`LaunchState::Started`]): the concrete route (the machine, the T3 it
//!   calls, the link and the T3 the thread runs on), the resolved project
//!   and the exact launch arguments ([`LaunchRecord::args`]). After T3
//!   answers it records the thread ([`LaunchState::Launched`]). A launch
//!   that never reached T3 (no connection) is [`LaunchState::Unsent`].
//! - Whoever runs the request again reads the record first. Launched: it
//!   reuses the thread. Started without a thread (the outcome is unknown):
//!   it looks for the thread on the recorded T3 by the attempt's marker;
//!   found, it reuses it. Not found: it never launches again by itself. The
//!   attempt becomes [`LaunchState::Uncertain`] and the owner is asked
//!   through Prism's questions ("may already be running on <host>. Launch
//!   again?"). Only their yes ([`LaunchState::Relaunch`]) starts another
//!   attempt; their no ([`LaunchState::Abandoned`]) ends the request.
//! - Every further attempt (after the owner's yes, or an unsent one) goes
//!   out with the recorded arguments on the recorded route, never resolved
//!   again, under its own `clientRequestId` and marker
//!   ([`LaunchRecord::attempt_key`]), so a lookup for one attempt never
//!   finds another's thread.
//!
//! Every change is a compare-and-set ([`PrismClient::advance_launch`]): it
//! commits only if the record is still what the writer read, in the same
//! transaction; a loser re-reads. Rows are only ever inserted, one per
//! attempt, state and writer (`prism.launch.<table>.<request_id>#…` in the
//! replicated `settings` table), so rows merged from replicas that wrote
//! concurrently never overwrite each other: every reader picks the same
//! winner ([`winner`]) by attempt, then state ([`LaunchState::rank`]), then
//! writer node. They are written only around a launch, never while a
//! request waits, and pruned with the finished requests.

use crate::alerts::Notification;
use crate::client::{PrismClient, storage_err};
use crate::phase3::RequestTable;
use crate::sqlite::params;
use crate::types::PrismError;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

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

/// What became of one attempt to launch a request.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum LaunchState {
    /// The runner is about to call T3, or called it and never heard back.
    #[default]
    Started,
    /// The launch never reached T3 (no connection): the next attempt may go
    /// out without asking anyone.
    Unsent,
    /// The thread wasn't found after an unknown outcome: the owner decides.
    Uncertain,
    /// The owner said to launch again: the next attempt goes out.
    Relaunch,
    /// The owner said not to launch again: the request ends. (`declined`
    /// in a record round 2 of P10 step 6 wrote.)
    #[serde(alias = "declined")]
    Abandoned,
    /// T3 answered with the thread (or it was found by its marker).
    Launched,
}

impl LaunchState {
    /// The precedence of states within one attempt, when replicas recorded
    /// different ones: Launched > Relaunch = Abandoned > Uncertain > Unsent >
    /// Started (no record: Fresh).
    pub fn rank(self) -> u8 {
        match self {
            Self::Started => 1,
            Self::Unsent => 2,
            Self::Uncertain => 3,
            Self::Relaunch | Self::Abandoned => 4,
            Self::Launched => 5,
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Started => "started",
            Self::Unsent => "unsent",
            Self::Uncertain => "uncertain",
            Self::Relaunch => "relaunch",
            Self::Abandoned => "abandoned",
            Self::Launched => "launched",
        }
    }
}

/// One attempt of one request's launch, as one replica recorded it
/// ([`LAUNCH_PREFIX`]).
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct LaunchRecord {
    /// `alert_actions` (older records: `agent_requests` too).
    pub table: String,
    pub request_id: String,
    pub state: LaunchState,
    /// Who runs it: a worker or `host:<machine>`.
    pub runner: String,
    /// The request's resolved target: `cluster` or a machine.
    pub machine: String,
    /// The resolved project, as the request named it (agents).
    pub project_id: String,
    /// The T3 the runner calls, and the link on it (`environmentId`).
    pub client: String,
    pub environment_id: String,
    /// The T3 the thread runs on.
    pub host: String,
    /// The MCP session the attempt went out on, for the log.
    pub session: String,
    /// The title the launch set, for the owner's question and the agent.
    pub title: String,
    /// When this attempt started.
    pub started_at: i64,
    /// 1 for the first launch, one more per further attempt.
    pub attempt: u32,
    /// The first attempt's `clientRequestId`; see [`LaunchRecord::attempt_key`].
    pub key: String,
    /// The exact `t3_thread_launch` arguments, resolved at the first
    /// attempt: the project, workspace strategy, model or profile, title and
    /// the message without its marker line. Further attempts send them
    /// again unchanged. Left out of [`LaunchState::Launched`] rows.
    pub args: Value,
    pub thread_id: String,
    pub link: String,
    /// The replica node that wrote this row: the last tie-break.
    pub writer: String,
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
            "the machine it was sent to"
        }
    }

    /// Whether the record names where its attempt goes: not one held for
    /// the owner from an older app's claim, planned only on their yes.
    pub fn routed(&self) -> bool {
        !(self.host.is_empty() && self.client.is_empty() && self.machine.is_empty())
    }

    /// The owner's question about this record's attempt.
    pub fn question_id(&self) -> String {
        format!(
            "{RELAUNCH_QUESTION_PREFIX}{}.{}.{}",
            self.table, self.request_id, self.attempt
        )
    }

    /// The `clientRequestId` (and marker) of this record's attempt: the
    /// first attempt's key, and `<key>:attempt-<n>` for the n-th.
    pub fn attempt_key(&self) -> String {
        if self.attempt <= 1 {
            self.key.clone()
        } else {
            format!("{}:attempt-{}", self.key, self.attempt)
        }
    }

    /// The next attempt on the same route, project and arguments, started
    /// at `now` (after [`LaunchState::Relaunch`] or [`LaunchState::Unsent`]).
    pub fn next_attempt(&self, runner: &str, now: i64) -> LaunchRecord {
        LaunchRecord {
            state: LaunchState::Started,
            runner: runner.to_string(),
            session: String::new(),
            started_at: now,
            attempt: self.attempt + 1,
            thread_id: String::new(),
            link: String::new(),
            writer: String::new(),
            ..self.clone()
        }
    }

    fn table(&self) -> Result<RequestTable, PrismError> {
        match self.table.as_str() {
            "alert_actions" => Ok(RequestTable::AlertActions),
            other => Err(PrismError::InvalidInput(format!(
                "{other:?} has no launches"
            ))),
        }
    }

    /// The order every replica picks the winner by.
    fn order(&self) -> (u32, u8, &str, &str) {
        (
            self.attempt,
            self.state.rank(),
            self.writer.as_str(),
            self.state.name(),
        )
    }

    /// Whether `other` is this very row: the same attempt and state, by the
    /// same writer, with the same route, project, key and thread. The
    /// winner among merged rows depends on the writer as well
    /// ([`winner`]), so a writer that read another replica's row of the
    /// same attempt and state has read a different record: its
    /// compare-and-set must lose, never replace the route and project
    /// that won.
    fn same_record(&self, other: &LaunchRecord) -> bool {
        self.attempt == other.attempt
            && self.state == other.state
            && self.writer == other.writer
            && self.runner == other.runner
            && self.machine == other.machine
            && self.project_id == other.project_id
            && self.client == other.client
            && self.environment_id == other.environment_id
            && self.host == other.host
            && self.key == other.key
            && self.thread_id == other.thread_id
    }
}

/// The record that counts among the rows replicas wrote for one request:
/// the highest attempt, then the highest [`LaunchState::rank`], then the
/// writer node. Never a timestamp: every replica picks the same one.
pub fn winner(rows: impl IntoIterator<Item = LaunchRecord>) -> Option<LaunchRecord> {
    rows.into_iter().max_by(|a, b| a.order().cmp(&b.order()))
}

/// The prefix of every row of one request's record.
fn request_prefix(table: RequestTable, request_id: &str) -> String {
    format!("{LAUNCH_PREFIX}{}.{request_id}#", table.name())
}

/// The one key round 2 of P10 step 6 kept a request's record under, before
/// rows were kept per attempt, state and writer. Read still, so a thread
/// that round launched is reused, never launched again.
fn legacy_key(table: RequestTable, request_id: &str) -> String {
    format!("{LAUNCH_PREFIX}{}.{request_id}", table.name())
}

/// The first attempt's `clientRequestId` of an agent request (its marker:
/// `Prism request: <key>`).
pub fn agent_request_key(requested_by: &str, request_id: &str) -> String {
    format!(
        "prism:agent:{}",
        crate::sha256_hex(&format!("{requested_by}:{request_id}"))
    )
}

/// The `clientRequestId` a launch had before launch records (a fix's is
/// hashed again, [`fix_key`]).
pub fn launch_key(kind: &str, device: &str, request_id: &str) -> String {
    format!("prism:{kind}:{device}:{}", crate::sha256_hex(request_id))
}

/// The first attempt's `clientRequestId` of a fix.
pub fn fix_key(instruction: &str, requested_by: &str, request_id: &str) -> String {
    let kind = if instruction.is_empty() {
        "investigate"
    } else {
        "instruct"
    };
    format!(
        "prism:{}",
        crate::sha256_hex(&launch_key(kind, requested_by, request_id))
    )
}

/// The SQL that reads one request's record rows: this round's, and the
/// legacy row ([`legacy_key`]).
const ROWS_SQL: &str = "SELECT value FROM settings WHERE (key >= ? AND key < ?) OR key = ?";

/// The rows of `prefix` (keys from `prefix` up to, not including, the same
/// with its last `#` replaced by `$`, the next character).
fn prefix_range(prefix: &str) -> (String, String) {
    let end = format!("{}$", &prefix[..prefix.len() - 1]);
    (prefix.to_string(), end)
}

fn row_key(r: &LaunchRecord, table: RequestTable) -> String {
    format!(
        "{}{:06}.{}.{}",
        request_prefix(table, &r.request_id),
        r.attempt,
        r.state.name(),
        r.writer
    )
}

fn rows_tx(
    tx: &mut crate::sqlite::Transaction,
    table: RequestTable,
    request_id: &str,
) -> Result<Vec<LaunchRecord>, crate::sqlite::Error> {
    let (from, to) = prefix_range(&request_prefix(table, request_id));
    let mut rows = tx.query(ROWS_SQL, params![from, to, legacy_key(table, request_id)])?;
    let mut out = Vec::new();
    while let Some(r) = rows.next()? {
        if let Ok(value) = r.get::<String>("value")
            && let Ok(record) = serde_json::from_str::<LaunchRecord>(&value)
            && record.request_id == request_id
        {
            out.push(record);
        }
    }
    drop(rows);
    if out.iter().any(|r| r.key.is_empty()) {
        let mut request = tx.query(&request_sql(table), params![request_id.to_string()])?;
        let found = request.next()?.map(|r| request_keys(&r));
        drop(request);
        fill_legacy_keys(&mut out, request_id, found.as_ref());
    }
    Ok(out)
}

/// The request row fields a legacy record's key comes from.
fn request_sql(table: RequestTable) -> String {
    format!(
        "SELECT requested_by, instruction FROM {} WHERE request_id = ?",
        table.name()
    )
}

fn request_keys(row: &crate::sqlite::Row) -> (String, String) {
    (
        row.get::<String>("requested_by").unwrap_or_default(),
        row.get::<String>("instruction").unwrap_or_default(),
    )
}

/// A round-2 record kept no key: its launch's `clientRequestId` came from
/// the request as the first attempt's does now ([`agent_request_key`],
/// [`fix_key`]). Without the request, it stays empty (nothing is found by
/// its marker, so the owner is asked).
fn fill_legacy_keys(
    rows: &mut [LaunchRecord],
    request_id: &str,
    request: Option<&(String, String)>,
) {
    let Some((requested_by, instruction)) = request else {
        return;
    };
    let key = fix_key(instruction, requested_by, request_id);
    for r in rows.iter_mut().filter(|r| r.key.is_empty()) {
        r.key = key.clone();
    }
}

/// The owner's question a compare-and-set asks with it: its ID, payload and
/// pending push row.
type Ask = (String, Value, Option<(String, String)>);

/// What a compare-and-set of a launch record came to.
#[derive(Debug, Clone, PartialEq)]
pub enum Advance {
    /// It committed: the record as written.
    Done(LaunchRecord),
    /// The record wasn't what the writer read any more: nothing was
    /// written. The record as it is now.
    Lost(Option<LaunchRecord>),
}

/// The owner's answer to a "launch again?" question, if it is one.
pub fn relaunch_answer(question_id: &str, answers_json: &str) -> Option<Result<bool, String>> {
    if !question_id.starts_with(RELAUNCH_QUESTION_PREFIX) {
        return None;
    }
    let answers: serde_json::Map<String, serde_json::Value> =
        match serde_json::from_str(answers_json) {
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

/// The table, request and attempt a "launch again?" question is about.
pub fn relaunch_question(question_id: &str) -> Option<(RequestTable, String, u32)> {
    let rest = question_id.strip_prefix(RELAUNCH_QUESTION_PREFIX)?;
    let (table, rest) = rest.split_once('.')?;
    let (request_id, attempt) = rest.rsplit_once('.')?;
    let table = match table {
        "alert_actions" => RequestTable::AlertActions,
        _ => return None,
    };
    Some((table, request_id.to_string(), attempt.parse().ok()?))
}

/// While a runner in this process launches a request
/// ([`PrismClient::launch_guard`]): dropping it lets the next one in.
pub struct LaunchGuard<'a> {
    client: &'a PrismClient,
    key: String,
}

impl Drop for LaunchGuard<'_> {
    fn drop(&mut self) {
        self.client
            .launching
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .remove(&self.key);
    }
}

impl PrismClient {
    /// Close imported, unacknowledged host assignments whose only attempt
    /// was planned but never sent. Preserve ambiguous and instructed work.
    pub async fn recover_imported_fixes(&self, now: i64) -> Result<u64, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        self.db.write(move |tx| {
            if tx.query("SELECT 1 FROM local_metadata WHERE key='imported' AND value='1'", params![])?.next()?.is_none() {
                return Ok(0);
            }
            let mut pending = tx.query(
                "SELECT a.id, a.request_id, a.claimed_by FROM alert_actions a
                 WHERE a.done_at IS NULL AND a.kind='fix' AND a.instruction=''
                 AND a.thread_id='' AND a.link='' AND a.claimed_by LIKE 'host:%'
                 AND a.claimed_at=a.requested_at
                 AND (SELECT count(*) FROM alert_actions b WHERE b.request_id=a.request_id)=1
                 AND (SELECT count(*) FROM alerts e WHERE e.key=a.alert)=1
                 AND EXISTS (SELECT 1 FROM alerts e WHERE e.key=a.alert AND e.state='resolved' AND e.resolved_at IS NOT NULL)",
                params![],
            )?;
            let mut closed = 0;
            while let Some(row) = pending.next()? {
                let id: Vec<u8> = row.get("id")?;
                let request: String = row.get("request_id")?;
                let claim: String = row.get("claimed_by")?;
                let table = RequestTable::AlertActions;
                let (from, to) = prefix_range(&request_prefix(table, &request));
                let mut records = tx.query(ROWS_SQL, params![from, to, legacy_key(table, &request)])?;
                let Some(record) = records.next()? else { continue };
                if records.next()?.is_some() { continue; }
                let Ok(launch) = serde_json::from_str::<LaunchRecord>(&record.get::<String>("value")?) else { continue };
                if launch.table != "alert_actions" || launch.request_id != request
                    || launch.runner != claim || launch.state != LaunchState::Unsent
                    || launch.attempt != 0 || !launch.args.is_object()
                    || !launch.thread_id.is_empty() || !launch.link.is_empty() {
                    continue;
                }
                closed += tx.execute(
                    "UPDATE alert_actions SET done_at=?, error='The alert is no longer open. The pending fix was never launched.' WHERE id=? AND done_at IS NULL",
                    params![now, id],
                )?;
            }
            Ok(closed)
        }).await
    }

    /// The guard of a launch of `request_id` in this process, or None while
    /// another runner of this process (the leader, a host, a test's second
    /// call) launches it: only one attempt is in flight per request and node.
    pub fn launch_guard(&self, table: RequestTable, request_id: &str) -> Option<LaunchGuard<'_>> {
        let key = format!("{}.{request_id}", table.name());
        let fresh = self
            .launching
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .insert(key.clone());
        // Built only when it is ours: dropping one removes the key.
        fresh.then(|| LaunchGuard { client: self, key })
    }

    /// The launch record of `request_id` in `table` ([`winner`]), if a
    /// launch started.
    pub async fn launch_record(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<Option<LaunchRecord>, PrismError> {
        let (from, to) = prefix_range(&request_prefix(table, request_id));
        let mut rows = self
            .db
            .query(ROWS_SQL, params![from, to, legacy_key(table, request_id)])
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().map_err(storage_err)? {
            if let Ok(value) = r.get::<String>("value")
                && let Ok(record) = serde_json::from_str::<LaunchRecord>(&value)
                && record.request_id == request_id
            {
                out.push(record);
            }
        }
        drop(rows);
        if out.iter().any(|r| r.key.is_empty()) {
            let mut request = self
                .db
                .query(&request_sql(table), params![request_id.to_string()])
                .await
                .map_err(storage_err)?;
            let found = request
                .next()
                .map_err(storage_err)?
                .map(|r| request_keys(&r));
            fill_legacy_keys(&mut out, request_id, found.as_ref());
        }
        Ok(winner(out))
    }

    /// Whether a launch of `request_id` started and neither its thread is
    /// known nor the owner gave it up: no runner but the one holding it may
    /// take it over.
    pub async fn launch_unsettled(
        &self,
        table: RequestTable,
        request_id: &str,
    ) -> Result<bool, PrismError> {
        Ok(self
            .launch_record(table, request_id)
            .await?
            .is_some_and(|r| !matches!(r.state, LaunchState::Launched | LaunchState::Abandoned)))
    }

    /// Records `next` if the record is still `read` (same attempt and
    /// state; None: no record yet), in one transaction: a compare-and-set.
    /// [`Advance::Lost`] wrote nothing and carries the record as it is now.
    pub async fn advance_launch(
        &self,
        read: Option<&LaunchRecord>,
        next: &LaunchRecord,
        now: i64,
    ) -> Result<Advance, PrismError> {
        self.advance_with(read, next, now, None).await
    }

    async fn advance_with(
        &self,
        read: Option<&LaunchRecord>,
        next: &LaunchRecord,
        now: i64,
        question: Option<Ask>,
    ) -> Result<Advance, PrismError> {
        let table = next.table()?;
        let mut next = next.clone();
        next.writer = self.node().await?;
        if next.state == LaunchState::Launched {
            next.args = Value::Null;
        }
        let key = row_key(&next, table);
        let value = serde_json::to_string(&next).map_err(storage_err)?;
        let read = read.cloned();
        let request_id = next.request_id.clone();
        let _guard = self.alerts_lock.lock().await;
        let lost = self
            .db
            .write(move |tx| {
                let now_rows = rows_tx(tx, table, &request_id)?;
                let current = winner(now_rows);
                let same = match (&current, &read) {
                    (None, None) => true,
                    (Some(c), Some(r)) => c.same_record(r),
                    _ => false,
                };
                if !same {
                    return Ok::<_, crate::sqlite::Error>(Some(current));
                }
                crate::alerts::set_setting_tx(tx, &key, &value, now)?;
                if let Some((question_id, payload, pending)) = question {
                    let mut open = tx
                        .query(
                            "SELECT 1 FROM questions WHERE question_id = ? LIMIT 1",
                            params![question_id.clone()],
                        )
                        ?;
                    let asked = open.next()?.is_some();
                    drop(open);
                    if !asked {
                        let id = tx.next_id("questions")?;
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
                        ?;
                    }
                    if let Some((key, value)) = pending {
                        crate::alerts::set_setting_tx(tx, &key, &value, now)?;
                    }
                }
                Ok(None)
            })
            .await
            .map_err(storage_err)?;
        Ok(match lost {
            Some(current) => Advance::Lost(current),
            None => Advance::Done(next),
        })
    }

    /// The attempt `started` ([`LaunchState::Started`]) wasn't found after
    /// an unknown outcome: it becomes [`LaunchState::Uncertain`] and the
    /// owner is asked, with the question and its push (the leader's outbox)
    /// in the same compare-and-set. Lost (the owner answered meanwhile,
    /// another runner found the thread): nothing is written or asked.
    pub async fn ask_relaunch(
        &self,
        started: &LaunchRecord,
        now: i64,
    ) -> Result<Advance, PrismError> {
        self.ask_owner(
            Some(started),
            started,
            "its launch never reported back and its thread wasn't found",
            now,
        )
        .await
    }

    /// A request an older app held (a stale `device:` claim) and may have
    /// launched without the marker its thread could be found by: its first
    /// attempt (`first`, planned, not sent) is recorded
    /// [`LaunchState::Uncertain`] and the owner is asked, as for an unknown
    /// outcome, in one compare-and-set against no record. Nothing is
    /// launched unasked.
    pub async fn ask_before_launch(
        &self,
        first: &LaunchRecord,
        device: &str,
        now: i64,
    ) -> Result<Advance, PrismError> {
        let why = format!(
            "{device} took it with an older app, which may have launched it without a mark Prism can find it by"
        );
        self.ask_owner(None, first, &why, now).await
    }

    async fn ask_owner(
        &self,
        read: Option<&LaunchRecord>,
        attempt: &LaunchRecord,
        why: &str,
        now: i64,
    ) -> Result<Advance, PrismError> {
        let mut uncertain = attempt.clone();
        uncertain.state = LaunchState::Uncertain;
        let what = if uncertain.title.is_empty() {
            format!("Request {}", uncertain.request_id)
        } else {
            format!("{:?}", uncertain.title)
        };
        let on = if uncertain.routed() {
            format!(" on {}", uncertain.place())
        } else {
            String::new()
        };
        let text = format!("{what} may already be running{on}: {why}. Launch again?");
        let question_id = uncertain.question_id();
        let payload = json!({"questions": [{
            "id": "relaunch",
            "header": "Launch again?",
            "question": text,
            "multiSelect": false,
            "options": [
                {"label": RELAUNCH_YES, "description": format!("Start it again{on}.")},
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
        self.advance_with(read, &uncertain, now, Some((question_id, payload, pending)))
            .await
    }

    /// Applies the owner's answer to a "launch again?" question: if its
    /// attempt is still [`LaunchState::Uncertain`], it becomes
    /// [`LaunchState::Relaunch`] or [`LaunchState::Abandoned`]
    /// (compare-and-set), and the question closes either way. Nothing else:
    /// the request's runner acts on it.
    pub async fn answer_relaunch(
        &self,
        question_id: &str,
        yes: bool,
        now: i64,
    ) -> Result<(), PrismError> {
        let (table, request_id, attempt) = relaunch_question(question_id)
            .ok_or_else(|| PrismError::InvalidInput("not a relaunch question".into()))?;
        let mut current = self.launch_record(table, &request_id).await?;
        while let Some(record) = current
            .clone()
            .filter(|r| r.state == LaunchState::Uncertain && r.attempt == attempt)
        {
            let mut answered = record.clone();
            answered.state = if yes {
                LaunchState::Relaunch
            } else {
                LaunchState::Abandoned
            };
            match self.advance_launch(Some(&record), &answered, now).await? {
                Advance::Done(_) => break,
                Advance::Lost(now_is) => current = now_is,
            }
        }
        self.close_question(question_id, "answered", now).await
    }

    /// Whether a "launch again?" question still asks something: its attempt
    /// is the record's and still uncertain. A question asked by a replica
    /// that hadn't seen the owner's answer, or another runner's find, merges
    /// in open; it is stale.
    pub async fn relaunch_question_open(&self, question_id: &str) -> Result<bool, PrismError> {
        let Some((table, request_id, attempt)) = relaunch_question(question_id) else {
            return Ok(false);
        };
        Ok(self
            .launch_record(table, &request_id)
            .await?
            .is_some_and(|r| r.state == LaunchState::Uncertain && r.attempt == attempt))
    }

    /// Forgets the launch records of requests finished (or gone) whose last
    /// attempt started before `before`, with the requests (`prune_phase3`).
    pub async fn prune_launches(&self, before: i64) -> Result<usize, PrismError> {
        let mut by_request: BTreeMap<(String, String), (Vec<String>, i64)> = BTreeMap::new();
        let mut gone = Vec::new();
        for row in self.list_settings().await? {
            if !row.key.starts_with(LAUNCH_PREFIX) {
                continue;
            }
            let Ok(record) = serde_json::from_str::<LaunchRecord>(&row.value) else {
                gone.push(row.key);
                continue;
            };
            let entry = by_request
                .entry((record.table.clone(), record.request_id.clone()))
                .or_default();
            entry.0.push(row.key);
            entry.1 = entry.1.max(record.started_at);
        }
        let mut open_requests = BTreeSet::new();
        for ((table, request_id), (_, latest)) in &by_request {
            if *latest >= before || !matches!(table.as_str(), "agent_requests" | "alert_actions") {
                open_requests.insert((table.clone(), request_id.clone()));
                continue;
            }
            let mut rows = self
                .db
                .query(
                    &format!("SELECT done_at FROM {table} WHERE request_id = ?"),
                    params![request_id.clone()],
                )
                .await
                .map_err(storage_err)?;
            while let Some(r) = rows.next().map_err(storage_err)? {
                if r.get::<Option<i64>>("done_at").ok().flatten().is_none() {
                    open_requests.insert((table.clone(), request_id.clone()));
                }
            }
        }
        for (request, (keys, _)) in by_request {
            if !open_requests.contains(&request) {
                gone.extend(keys);
            }
        }
        if gone.is_empty() {
            return Ok(0);
        }
        let n = gone.len();
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(move |tx| {
                for key in gone {
                    tx.execute("DELETE FROM settings WHERE key = ?", params![key])?;
                }
                Ok::<_, crate::sqlite::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn record(state: LaunchState, attempt: u32, writer: &str) -> LaunchRecord {
        LaunchRecord {
            table: "alert_actions".into(),
            request_id: "r1".into(),
            state,
            attempt,
            writer: writer.into(),
            ..LaunchRecord::default()
        }
    }

    #[test]
    fn relaunch_answers_read_the_options() {
        let q = "prism.relaunch.alert_actions.r1.1";
        assert_eq!(
            relaunch_answer(q, r#"{"Launch again?": "Launch again"}"#),
            Some(Ok(true))
        );
        assert_eq!(
            relaunch_answer(q, r#"{"relaunch": ["Don't launch"]}"#),
            Some(Ok(false))
        );
        assert!(matches!(
            relaunch_answer(q, r#"{"x": "maybe"}"#),
            Some(Err(_))
        ));
        assert_eq!(relaunch_answer("req-1", "{}"), None);
        assert_eq!(
            relaunch_question("prism.relaunch.alert_actions.a.b.3"),
            Some((RequestTable::AlertActions, "a.b".into(), 3))
        );
    }

    #[test]
    fn merged_rows_pick_one_winner_whatever_their_order() {
        use LaunchState::*;
        let rows = vec![
            record(Started, 1, "b"),
            record(Uncertain, 1, "a"),
            record(Relaunch, 1, "c"),
            record(Started, 1, "a"),
        ];
        // The owner's yes beats a delayed lookup's "uncertain".
        let w = winner(rows.clone()).expect("winner");
        assert_eq!((w.state, w.attempt), (Relaunch, 1));
        let mut reversed = rows.clone();
        reversed.reverse();
        assert_eq!(winner(reversed), Some(w));
        // A later attempt beats everything of an earlier one.
        let mut more = rows.clone();
        more.push(record(Started, 2, "a"));
        assert_eq!(
            winner(more).map(|w| (w.state, w.attempt)),
            Some((Started, 2))
        );
        // A found thread beats the owner's answer of the same attempt.
        let mut found = rows;
        found.push(record(Launched, 1, "a"));
        assert_eq!(winner(found).map(|w| w.state), Some(Launched));
        // Ties: the writer node decides, the same on every replica.
        let tie = vec![record(Started, 1, "b"), record(Started, 1, "a")];
        assert_eq!(winner(tie).map(|w| w.writer), Some("b".into()));
    }

    #[test]
    fn every_attempt_has_its_own_key() {
        let mut r = record(LaunchState::Relaunch, 1, "a");
        r.key = "prism:agent:abc".into();
        assert_eq!(r.attempt_key(), "prism:agent:abc");
        let next = r.next_attempt("w0", 5);
        assert_eq!(
            (next.state, next.attempt, next.attempt_key().as_str()),
            (LaunchState::Started, 2, "prism:agent:abc:attempt-2")
        );
    }

    async fn open() -> (tempfile::TempDir, PrismClient) {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open");
        (dir, client)
    }

    #[tokio::test]
    async fn launch_records_change_only_from_what_the_writer_read() {
        let (_dir, client) = open().await;
        let started = LaunchRecord {
            started_at: 100,
            ..record(LaunchState::Started, 1, "")
        };
        let Advance::Done(first) = client
            .advance_launch(None, &started, 100)
            .await
            .expect("cas")
        else {
            panic!("the first start wins");
        };
        // A second runner that read "no record" loses and sees the first.
        match client
            .advance_launch(None, &started, 101)
            .await
            .expect("cas")
        {
            Advance::Lost(Some(now)) => assert_eq!(now.state, LaunchState::Started),
            other => panic!("expected a lost start, got {other:?}"),
        }
        let mut launched = first.clone();
        launched.state = LaunchState::Launched;
        launched.thread_id = "t1".into();
        assert!(matches!(
            client
                .advance_launch(Some(&first), &launched, 102)
                .await
                .expect("cas"),
            Advance::Done(_)
        ));
        // A delayed lookup that read "started" can't make it uncertain.
        assert!(matches!(
            client.ask_relaunch(&first, 103).await.expect("ask"),
            Advance::Lost(Some(LaunchRecord {
                state: LaunchState::Launched,
                ..
            }))
        ));
        assert!(client.list_open_questions().await.expect("q").is_empty());
        let w = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("some");
        assert_eq!(
            (w.state, w.thread_id.as_str(), w.args.clone()),
            (LaunchState::Launched, "t1", Value::Null)
        );
        client.close().await.expect("close");
    }

    /// Re-review 2: a lookup that read "started" before the owner answered
    /// "launch again" and finishes after it never turns the record back to
    /// "uncertain" or reopens the question: locally its compare-and-set
    /// loses; merged from a replica that hadn't seen the answer, its rows
    /// lose to the answer ([`winner`]) and its reopened question is stale,
    /// so nobody is asked again and the owner's push stays as it was.
    #[tokio::test]
    async fn a_delayed_lookup_never_undoes_the_owners_answer() {
        let (_dir, client) = open().await;
        let first = LaunchRecord {
            title: "clean up".into(),
            host: "demo-tp".into(),
            started_at: 100,
            ..record(LaunchState::Started, 1, "")
        };
        let Advance::Done(started) = client
            .advance_launch(None, &first, 100)
            .await
            .expect("start")
        else {
            panic!("start");
        };
        assert!(matches!(
            client.ask_relaunch(&started, 200).await.expect("ask"),
            Advance::Done(_)
        ));
        let question = started.question_id();
        let pushes = client.pending_pushes().await.expect("pushes");
        assert_eq!(pushes.len(), 1);
        assert_eq!(pushes[0].question_id, question);
        client
            .answer_relaunch(&question, true, 300)
            .await
            .expect("yes");

        // The delayed lookup, here: lost, nothing written.
        let settings = client.list_settings().await.expect("settings");
        match client.ask_relaunch(&started, 400).await.expect("late ask") {
            Advance::Lost(Some(now)) => assert_eq!(now.state, LaunchState::Relaunch),
            other => panic!("expected the owner's answer, got {other:?}"),
        }
        assert_eq!(client.list_settings().await.expect("settings"), settings);

        // The same lookup on a replica that hadn't seen the answer: its
        // "uncertain" row and its open question merge in.
        let mut late = started.clone();
        late.state = LaunchState::Uncertain;
        late.writer = "ffff-late-replica".into();
        client
            .set_setting(
                &row_key(&late, RequestTable::AlertActions),
                &serde_json::to_string(&late).expect("json"),
                400,
            )
            .await
            .expect("merged row");
        client
            .upsert_open_question(&crate::QuestionRow {
                question_id: question.clone(),
                client: PRISM_QUESTION_CLIENT.into(),
                title: "Launch again?".into(),
                state: "open".into(),
                created_at: 400,
                updated_at: 400,
                ..Default::default()
            })
            .await
            .expect("merged question");
        let now = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("some");
        assert_eq!(now.state, LaunchState::Relaunch, "the owner's answer wins");
        assert!(client.list_open_questions().await.expect("q").is_empty());
        assert!(
            client
                .get_open_question(&question)
                .await
                .expect("q")
                .is_none()
        );
        client.close().await.expect("close");
    }

    #[tokio::test]
    async fn an_uncertain_launch_asks_the_owner_once_and_takes_their_answer() {
        let (_dir, client) = open().await;
        let record = LaunchRecord {
            table: "alert_actions".into(),
            request_id: "r1".into(),
            runner: "host:demo-tp".into(),
            machine: "demo-tp".into(),
            host: "demo-tp".into(),
            client: "demo-tp".into(),
            title: "clean up".into(),
            started_at: 100,
            attempt: 1,
            ..LaunchRecord::default()
        };
        let Advance::Done(started) = client
            .advance_launch(None, &record, 100)
            .await
            .expect("start")
        else {
            panic!("start");
        };
        assert!(
            client
                .launch_unsettled(RequestTable::AlertActions, "r1")
                .await
                .expect("unsettled")
        );
        assert!(matches!(
            client.ask_relaunch(&started, 200).await.expect("ask"),
            Advance::Done(_)
        ));
        assert!(matches!(
            client.ask_relaunch(&started, 230).await.expect("ask again"),
            Advance::Lost(_)
        ));
        let open = client.list_open_questions().await.expect("questions");
        assert_eq!(open.len(), 1);
        assert_eq!(open[0].question_id, "prism.relaunch.alert_actions.r1.1");
        assert!(open[0].payload.contains("demo-tp"));
        assert!(
            client
                .relaunch_question_open(&open[0].question_id)
                .await
                .expect("open")
        );
        let pending = client.pending_pushes().await.expect("pushes");
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].kind, "agent.question");

        client
            .answer_relaunch(&open[0].question_id, true, 300)
            .await
            .expect("answer");
        assert!(client.list_open_questions().await.expect("q").is_empty());
        assert!(
            !client
                .relaunch_question_open(&open[0].question_id)
                .await
                .expect("open")
        );
        let now = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("record")
            .expect("some");
        assert_eq!(now.state, LaunchState::Relaunch);
        // A second answer (another device) changes nothing.
        client
            .answer_relaunch(&open[0].question_id, false, 310)
            .await
            .expect("answer again");
        assert_eq!(
            client
                .launch_record(RequestTable::AlertActions, "r1")
                .await
                .expect("record")
                .expect("some")
                .state,
            LaunchState::Relaunch
        );
        client.close().await.expect("close");
    }

    /// Round-3 finding 3: winner selection orders by the writer too, so
    /// the compare-and-set compares the whole row. Host A read its own
    /// `Unsent` row; host B's `Unsent` row of the same attempt (another
    /// route and project) merged in and wins. A's compare-and-set against
    /// what it read loses, so B's route and project stay the request's.
    #[tokio::test]
    async fn a_stale_read_never_replaces_the_winning_route_and_project() {
        let (_dir, client) = open().await;
        let started = LaunchRecord {
            started_at: 100,
            client: "demo-a".into(),
            host: "demo-a".into(),
            project_id: "project-a".into(),
            key: "prism:agent:k".into(),
            ..record(LaunchState::Started, 1, "")
        };
        let Advance::Done(started) = client
            .advance_launch(None, &started, 100)
            .await
            .expect("cas")
        else {
            panic!("start");
        };
        let mut unsent = started.clone();
        unsent.state = LaunchState::Unsent;
        let Advance::Done(a) = client
            .advance_launch(Some(&started), &unsent, 101)
            .await
            .expect("cas")
        else {
            panic!("unsent");
        };
        // Host B's row of the same attempt and state, merged from its
        // replica: its writer sorts after A's, so it wins.
        let b = LaunchRecord {
            client: "demo-b".into(),
            host: "demo-b".into(),
            project_id: "project-b".into(),
            writer: format!("{}~", a.writer),
            ..a.clone()
        };
        client
            .set_setting(
                &row_key(&b, RequestTable::AlertActions),
                &serde_json::to_string(&b).expect("json"),
                102,
            )
            .await
            .expect("merge");
        let winning = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("some");
        assert_eq!(winning.project_id, "project-b");
        // A sends its next attempt from what it read: it loses.
        match client
            .advance_launch(Some(&a), &a.next_attempt("host:demo-a", 103), 103)
            .await
            .expect("cas")
        {
            Advance::Lost(Some(now)) => assert_eq!(now, winning),
            other => panic!("expected a lost compare-and-set, got {other:?}"),
        }
        let still = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("some");
        assert_eq!(
            (
                still.attempt,
                still.client.as_str(),
                still.project_id.as_str()
            ),
            (1, "demo-b", "project-b")
        );
        // Read again, the next attempt goes out on B's route.
        assert!(matches!(
            client
                .advance_launch(Some(&still), &still.next_attempt("host:demo-a", 104), 104)
                .await
                .expect("cas"),
            Advance::Done(LaunchRecord { attempt: 2, .. })
        ));
        client.close().await.expect("close");
    }

    /// Round-3 finding 1: a record round 2 wrote under the request's one
    /// key (`prism.launch.<table>.<id>`, no key, no arguments, `declined`)
    /// is still read, its key derived from the request, so its thread is
    /// reused, never launched again.
    #[tokio::test]
    async fn a_round_two_record_is_still_read() {
        let (_dir, client) = open().await;
        client
            .insert_one(
                "alert_actions",
                "INSERT INTO alert_actions (id, request_id, alert, kind, instruction, requested_by, requested_at) VALUES (?, 'r1', 'a', 'fix', '', 'demo-pixel', 90)",
                params![],
            )
            .await
            .expect("request");
        let legacy = serde_json::json!({
            "table": "alert_actions",
            "requestId": "r1",
            "state": "launched",
            "runner": "host:demo-mb",
            "machine": "demo-mb",
            "client": "demo-mb",
            "host": "demo-mb",
            "startedAt": 100,
            "attempt": 1,
            "threadId": "t-legacy",
            "link": "t3-thread://v2/env/t-legacy",
        });
        client
            .set_setting("prism.launch.alert_actions.r1", &legacy.to_string(), 100)
            .await
            .expect("legacy");
        let read = client
            .launch_record(RequestTable::AlertActions, "r1")
            .await
            .expect("read")
            .expect("the legacy record");
        assert_eq!(read.state, LaunchState::Launched);
        assert_eq!(read.thread_id, "t-legacy");
        assert_eq!(read.key, fix_key("", "demo-pixel", "r1"));
        assert!(
            !client
                .launch_unsettled(RequestTable::AlertActions, "r1")
                .await
                .expect("settled")
        );
        // A fix's: `declined` is the owner's no; the key is the fix's.
        client
            .set_setting(
                "prism.launch.alert_actions.f1",
                &serde_json::json!({
                    "table": "alert_actions", "requestId": "f1", "state": "declined",
                    "attempt": 1, "startedAt": 100,
                })
                .to_string(),
                100,
            )
            .await
            .expect("legacy fix");
        let fix = client
            .launch_record(RequestTable::AlertActions, "f1")
            .await
            .expect("read")
            .expect("the legacy fix");
        assert_eq!(fix.state, LaunchState::Abandoned);
        // A compare-and-set from the legacy record, read as it is, wins.
        let mut relaunched = read.clone();
        relaunched.attempt = 2;
        relaunched.state = LaunchState::Started;
        assert!(matches!(
            client
                .advance_launch(Some(&read), &relaunched, 110)
                .await
                .expect("cas"),
            Advance::Done(_)
        ));
        client.close().await.expect("close");
    }
}
