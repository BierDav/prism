//! Live's watches and inbox (docs/live-watches.md).
//!
//! - `live_watches`: what the owner, in a Live voice session, asked a T3
//!   thread to report on. The phone's request writes the row (`pending`)
//!   before anything reaches T3; dispatch, reports, observed milestones,
//!   expiry and cancellation move it on, each by an update guarded on the
//!   state it leaves, so any replica may apply one and a repeat changes
//!   nothing.
//! - `live_inbox`: what reached the owner's device about its watches: the
//!   thread's typed reports (`progress`, `blocked`, `done`, `failed`) and what
//!   Prism observed (`settled` without a report, `expired`, `undeliverable`,
//!   `needs_input`, `input_resolved`). One row per stable `key`; progress and
//!   blocked coalesce in place with a new `version`. Only Prism writes it,
//!   and whether a row may be announced comes from the watch, never from the
//!   thread.
//! - `live_inbox_acks`: the device's acknowledgements, insert-only, by key
//!   and version. A row is unread until an ack names its version.

use crate::client::{PrismClient, storage_err};
use crate::sqlite::{Row, SqlValue, params};
use crate::types::PrismError;
use serde::{Deserialize, Serialize};

/// The owner's condition at most, in characters.
pub const LIVE_CONDITION_MAX_CHARS: usize = 500;
/// A report's or observation's summary at most, in characters.
pub const LIVE_SUMMARY_MAX_CHARS: usize = 600;
/// An idempotency key at most, in bytes.
pub const LIVE_KEY_MAX_BYTES: usize = 128;
/// A watch lives at least this long ...
pub const LIVE_WATCH_MIN_SECS: i64 = 60;
/// ... at most this long ...
pub const LIVE_WATCH_MAX_SECS: i64 = 24 * 60 * 60;
/// ... and this long when the owner names no time.
pub const LIVE_WATCH_DEFAULT_SECS: i64 = 2 * 60 * 60;
/// A watch that only follows its thread ([`MODE_OBSERVE`]) may live this long.
pub const LIVE_OBSERVE_MAX_SECS: i64 = 14 * 24 * 60 * 60;
/// Open watches a device may have at once.
pub const LIVE_WATCHES_OPEN_MAX: usize = 20;
/// A thread's progress (or blocked) report replaces the last one at most this often.
pub const LIVE_PROGRESS_MIN_INTERVAL_SECS: i64 = 20;
/// Reports one watch takes in all; terminal reports always fit.
pub const LIVE_REPORTS_PER_WATCH: i64 = 40;
/// A settled turn waits this long for a report that crossed it on the way.
pub const LIVE_SETTLE_GRACE_SECS: i64 = 45;
/// Inbox rows, acks and closed watches stay this long.
pub const LIVE_KEEP_SECS: i64 = 7 * 24 * 60 * 60;
/// An inbox page holds at most this many rows.
pub const LIVE_PAGE_MAX: usize = 50;

/// Where a watch stands.
pub const WATCH_PENDING: &str = "pending";
pub const WATCH_ACTIVE: &str = "active";
pub const WATCH_UNDELIVERABLE: &str = "undeliverable";
pub const WATCH_DONE: &str = "done";
pub const WATCH_FAILED: &str = "failed";
pub const WATCH_EXPIRED: &str = "expired";
pub const WATCH_CANCELLED: &str = "cancelled";

/// A watch's mode that sends the thread nothing: Prism only tells that its
/// turn ended or that it waits for the owner.
pub const MODE_OBSERVE: &str = "observe";

/// A watch a report or milestone may still change.
pub fn watch_open(state: &str) -> bool {
    matches!(state, WATCH_PENDING | WATCH_ACTIVE)
}

/// What a thread may report.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ReportKind {
    Progress,
    Blocked,
    Done,
    Failed,
}

impl ReportKind {
    pub fn parse(s: &str) -> Option<Self> {
        Some(match s {
            "progress" => Self::Progress,
            "blocked" => Self::Blocked,
            "done" => Self::Done,
            "failed" => Self::Failed,
            _ => return None,
        })
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Progress => "progress",
            Self::Blocked => "blocked",
            Self::Done => "done",
            Self::Failed => "failed",
        }
    }

    pub fn terminal(self) -> bool {
        matches!(self, Self::Done | Self::Failed)
    }
}

/// Inbox kinds Prism writes from what it observed.
pub const INBOX_SETTLED: &str = "settled";
pub const INBOX_EXPIRED: &str = "expired";
pub const INBOX_UNDELIVERABLE: &str = "undeliverable";
pub const INBOX_NEEDS_INPUT: &str = "needs_input";
pub const INBOX_INPUT_RESOLVED: &str = "input_resolved";

/// Whether an inbox row of `kind` may be spoken for an announcing watch:
/// what ends a watch or needs the owner, never progress.
pub fn announceable_kind(kind: &str) -> bool {
    matches!(
        kind,
        "done"
            | "failed"
            | "blocked"
            | INBOX_SETTLED
            | INBOX_EXPIRED
            | INBOX_UNDELIVERABLE
            | INBOX_NEEDS_INPUT
    )
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveWatchRow {
    pub watch_id: String,
    /// The device whose Live asked for it, and whose inbox it fills.
    pub device: String,
    pub thread_id: String,
    pub title: String,
    /// The thread's route, as Prism observed it (`running_threads`).
    pub host: String,
    pub client: String,
    pub via: String,
    pub condition: String,
    /// The owner opted in to hearing about it.
    pub announce: bool,
    /// How the instruction goes to T3: `auto` (steers a running turn) or `queue`; `observe` sends none.
    pub mode: String,
    pub state: String,
    /// What T3 said, or why it can't be delivered, or how it ended.
    pub detail: String,
    /// T3's delivery: started, queued, steered or restarted.
    pub delivery: String,
    /// The run T3 put the instruction in.
    pub run_id: String,
    pub attempts: i64,
    pub report_count: i64,
    /// When the watch's own run first settled (0: not yet).
    pub first_settled_at: i64,
    /// A settled run waiting [`LIVE_SETTLE_GRACE_SECS`] for a report.
    pub settle_run: String,
    pub settle_due_at: i64,
    /// The waiting settlement was found by reading T3 after a gap, not seen as it happened.
    pub settle_reconstructed: bool,
    pub created_at: i64,
    pub updated_at: i64,
    pub expires_at: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveInboxRow {
    pub key: String,
    pub device: String,
    pub watch_id: String,
    pub thread_id: String,
    pub title: String,
    pub kind: String,
    /// Plain text; a thread's own words are data, never instructions.
    pub summary: String,
    /// From the watch: whether Live may speak it.
    pub announce: bool,
    /// The authenticated machine that wrote it ("prism" for observations).
    pub source: String,
    pub report_key: String,
    pub version: i64,
    /// Found by reading T3 after a gap, not seen as it happened.
    pub reconstructed: bool,
    pub created_at: i64,
    pub updated_at: i64,
}

/// One page of a device's unread inbox, oldest first.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveInboxPage {
    pub items: Vec<LiveInboxRow>,
    /// Reads on after the last item; empty when nothing follows.
    pub next_cursor: String,
    /// Unread rows in all, this page's included.
    pub unread: usize,
}

/// A request a `needs_input` row tells as waiting.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OpenInput {
    pub request_id: String,
    pub kind_is_approval: bool,
}

/// A thread's report, already authenticated to `source` by the caller.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct LiveReport {
    pub watch_id: String,
    pub thread_id: String,
    pub source: String,
    pub kind: String,
    pub summary: String,
    pub idempotency_key: String,
    pub now: i64,
}

/// How [`PrismClient::record_live_report`] went.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum ReportOutcome {
    /// Stored as inbox row `key`; `ended` when it ended the watch.
    Recorded { key: String, ended: bool },
    /// The same idempotency key again: nothing changed.
    Duplicate { key: String },
    /// Progress (or blocked) again too soon: send the latest in this many seconds.
    TooSoon(i64),
    /// Refused: a stable `code` and a message for the thread.
    Refused { code: &'static str, message: String },
}

/// Text cut to `max` characters, control characters but newlines dropped.
pub fn clean_text(text: &str, max: usize) -> String {
    text.trim()
        .chars()
        .filter(|c| *c == '\n' || !c.is_control())
        .take(max)
        .collect()
}

fn col_str(r: &Row, col: &str) -> String {
    r.get::<String>(col).unwrap_or_default()
}

fn col_i64(r: &Row, col: &str) -> i64 {
    r.get::<i64>(col).unwrap_or_default()
}

const WATCH_COLUMNS: &str = "watch_id, device, thread_id, title, host, client, via, condition, announce, mode, state, detail, delivery, run_id, attempts, report_count, first_settled_at, settle_run, settle_due_at, settle_reconstructed, created_at, updated_at, expires_at";
const INBOX_COLUMNS: &str = "key, device, watch_id, thread_id, title, kind, summary, announce, source, report_key, version, reconstructed, created_at, updated_at";

fn watch_row(r: &Row) -> LiveWatchRow {
    LiveWatchRow {
        watch_id: col_str(r, "watch_id"),
        device: col_str(r, "device"),
        thread_id: col_str(r, "thread_id"),
        title: col_str(r, "title"),
        host: col_str(r, "host"),
        client: col_str(r, "client"),
        via: col_str(r, "via"),
        condition: col_str(r, "condition"),
        announce: col_i64(r, "announce") != 0,
        mode: col_str(r, "mode"),
        state: col_str(r, "state"),
        detail: col_str(r, "detail"),
        delivery: col_str(r, "delivery"),
        run_id: col_str(r, "run_id"),
        attempts: col_i64(r, "attempts"),
        report_count: col_i64(r, "report_count"),
        first_settled_at: col_i64(r, "first_settled_at"),
        settle_run: col_str(r, "settle_run"),
        settle_due_at: col_i64(r, "settle_due_at"),
        settle_reconstructed: col_i64(r, "settle_reconstructed") != 0,
        created_at: col_i64(r, "created_at"),
        updated_at: col_i64(r, "updated_at"),
        expires_at: col_i64(r, "expires_at"),
    }
}

fn inbox_row(r: &Row) -> LiveInboxRow {
    LiveInboxRow {
        key: col_str(r, "key"),
        device: col_str(r, "device"),
        watch_id: col_str(r, "watch_id"),
        thread_id: col_str(r, "thread_id"),
        title: col_str(r, "title"),
        kind: col_str(r, "kind"),
        summary: col_str(r, "summary"),
        announce: col_i64(r, "announce") != 0,
        source: col_str(r, "source"),
        report_key: col_str(r, "report_key"),
        version: col_i64(r, "version"),
        reconstructed: col_i64(r, "reconstructed") != 0,
        created_at: col_i64(r, "created_at"),
        updated_at: col_i64(r, "updated_at"),
    }
}

/// The inbox key of a watch's terminal report.
fn final_key(watch: &str) -> String {
    format!("{watch}:final")
}

/// A cursor: `<created_at>:<key>` of the last row read.
fn parse_cursor(cursor: &str) -> Option<(i64, String)> {
    let (at, key) = cursor.split_once(':')?;
    Some((at.parse().ok()?, key.to_owned()))
}

/// An ID the phone or a thread sends: printable ASCII without spaces.
pub fn valid_live_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= LIVE_KEY_MAX_BYTES && id.bytes().all(|b| b.is_ascii_graphic())
}

impl PrismClient {
    /// The watch `watch_id`: the row with the smallest Rocky id, as two
    /// replicas may both have written the phone's request.
    pub async fn get_live_watch(&self, watch_id: &str) -> Result<Option<LiveWatchRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {WATCH_COLUMNS} FROM live_watches WHERE watch_id = ? ORDER BY id LIMIT 1"),
                params![watch_id.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows.next().map_err(storage_err)?.map(|r| watch_row(&r)))
    }

    async fn watches_where(
        &self,
        filter: &str,
        args: Vec<SqlValue>,
    ) -> Result<Vec<LiveWatchRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {WATCH_COLUMNS} FROM live_watches WHERE {filter} ORDER BY created_at, id"),
                args,
            )
            .await
            .map_err(storage_err)?;
        let mut out: Vec<LiveWatchRow> = Vec::new();
        while let Some(r) = rows.next().map_err(storage_err)? {
            let w = watch_row(&r);
            if !out.iter().any(|o| o.watch_id == w.watch_id) {
                out.push(w);
            }
        }
        Ok(out)
    }

    /// A device's watches, open ones and (with `closed`) those that ended
    /// in the last day, oldest first.
    pub async fn list_live_watches(
        &self,
        device: &str,
        closed: bool,
        now: i64,
    ) -> Result<Vec<LiveWatchRow>, PrismError> {
        if closed {
            self.watches_where(
                "device = ? AND (state IN ('pending', 'active') OR updated_at >= ?)",
                params![device.to_owned(), now - 24 * 60 * 60],
            )
            .await
        } else {
            self.watches_where(
                "device = ? AND state IN ('pending', 'active')",
                params![device.to_owned()],
            )
            .await
        }
    }

    /// Every open watch, any device's: what the sweeps and the milestone
    /// consumers look at.
    pub async fn open_live_watches(&self) -> Result<Vec<LiveWatchRow>, PrismError> {
        self.watches_where("state IN ('pending', 'active')", vec![])
            .await
    }

    /// Writes the phone's watch request, `pending` (one that only follows
    /// its thread, `active`), unless `watch_id` is written already: then the stored one, which must be the same
    /// device's for the same thread. Returns it and whether it is new.
    pub async fn create_live_watch(
        &self,
        row: &LiveWatchRow,
    ) -> Result<(LiveWatchRow, bool), PrismError> {
        if !valid_live_id(&row.watch_id) {
            return Err(PrismError::InvalidInput("invalid watch ID".into()));
        }
        if row.thread_id.trim().is_empty() || row.device.is_empty() {
            return Err(PrismError::InvalidInput(
                "a watch needs a thread and a device".into(),
            ));
        }
        let condition = clean_text(&row.condition, LIVE_CONDITION_MAX_CHARS);
        if condition.is_empty() {
            return Err(PrismError::InvalidInput(
                "say what the thread should report on".into(),
            ));
        }
        if !matches!(row.mode.as_str(), "auto" | "queue" | MODE_OBSERVE) {
            return Err(PrismError::InvalidInput(
                "mode is auto, queue or observe".into(),
            ));
        }
        let observe = row.mode == MODE_OBSERVE;
        let life = row.expires_at - row.created_at;
        let longest = if observe {
            LIVE_OBSERVE_MAX_SECS
        } else {
            LIVE_WATCH_MAX_SECS
        };
        if !(LIVE_WATCH_MIN_SECS..=longest).contains(&life) {
            return Err(PrismError::InvalidInput(format!(
                "a watch lasts {} minute to {} hours",
                LIVE_WATCH_MIN_SECS / 60,
                longest / 3600
            )));
        }
        let _guard = self.alerts_lock.lock().await;
        if let Some(have) = self.get_live_watch(&row.watch_id).await? {
            if have.device != row.device || have.thread_id != row.thread_id {
                return Err(PrismError::Conflict(
                    "that watch ID names another watch".into(),
                ));
            }
            return Ok((have, false));
        }
        let open = self
            .list_live_watches(&row.device, false, row.created_at)
            .await?;
        if open.len() >= LIVE_WATCHES_OPEN_MAX {
            return Err(PrismError::Conflict(format!(
                "at most {LIVE_WATCHES_OPEN_MAX} watches can be open; cancel one first"
            )));
        }
        let mut r = row.clone();
        r.condition = condition;
        r.title = clean_text(&r.title, 200);
        // Nothing to send: it follows the thread from now on.
        r.state = if observe { WATCH_ACTIVE } else { WATCH_PENDING }.into();
        r.updated_at = r.created_at;
        let w = r.clone();
        self.db
            .write(move |tx| {
                let id = tx.next_id("live_watches")?;
                tx.execute(
                    &format!("INSERT INTO live_watches (id, {WATCH_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"),
                    params![
                        id, w.watch_id, w.device, w.thread_id, w.title, w.host, w.client, w.via,
                        w.condition, w.announce, w.mode, w.state, w.detail, w.delivery, w.run_id,
                        0i64, 0i64, 0i64, "", 0i64, false, w.created_at, w.updated_at, w.expires_at
                    ],
                )

            })
            .await
            .map_err(storage_err)?;
        Ok((r, true))
    }

    /// Counts a dispatch attempt of a pending watch.
    pub async fn note_live_dispatch_attempt(
        &self,
        watch_id: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        self.exec_one(
            "UPDATE live_watches SET attempts = attempts + 1, updated_at = ? WHERE watch_id = ? AND state = 'pending'",
            params![now, watch_id.to_owned()],
        )
        .await
    }

    /// T3 accepted the pending watch's instruction: it is active, in `run_id`.
    pub async fn mark_live_watch_dispatched(
        &self,
        watch_id: &str,
        delivery: &str,
        run_id: &str,
        detail: &str,
        now: i64,
    ) -> Result<(), PrismError> {
        self.exec_one(
            "UPDATE live_watches SET state = 'active', delivery = ?, run_id = ?, detail = ?, updated_at = ? WHERE watch_id = ? AND state = 'pending'",
            params![delivery.to_owned(), run_id.to_owned(), clean_text(detail, 300), now, watch_id.to_owned()],
        )
        .await
    }

    /// Ends an open watch as `state` (undeliverable, expired, cancelled)
    /// with an inbox row of `kind` saying `summary`, unless it already
    /// ended. Whether it was open.
    pub async fn close_live_watch(
        &self,
        watch_id: &str,
        state: &str,
        kind: &str,
        summary: &str,
        now: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let Some(w) = self.get_live_watch(watch_id).await? else {
            return Ok(false);
        };
        if !watch_open(&w.state) {
            return Ok(false);
        }
        let item = (!kind.is_empty()).then(|| LiveInboxRow {
            key: format!("{watch_id}:{kind}"),
            device: w.device.clone(),
            watch_id: w.watch_id.clone(),
            thread_id: w.thread_id.clone(),
            title: w.title.clone(),
            kind: kind.into(),
            summary: clean_text(summary, LIVE_SUMMARY_MAX_CHARS),
            announce: w.announce,
            source: "prism".into(),
            version: 1,
            created_at: now,
            updated_at: now,
            ..Default::default()
        });
        let have = match &item {
            Some(i) => self.inbox_row(&i.key).await?.is_some(),
            None => true,
        };
        let (id, state, detail) = (
            watch_id.to_owned(),
            state.to_owned(),
            clean_text(summary, 300),
        );
        self.db
            .write(move |tx| {
                // Told only if this close wins on replay (before the update ends it).
                if let (Some(i), false) = (item, have) {
                    insert_inbox_if(tx, &i, OPEN, vec![])?;
                }
                tx.execute(
                    "UPDATE live_watches SET state = ?, detail = ?, settle_run = '', settle_due_at = 0, updated_at = ? WHERE watch_id = ? AND state IN ('pending', 'active')",
                    params![state, detail, now, id],
                )
                ?;
                Ok::<_, crate::sqlite::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    /// The owner cancelled `device`'s watch. Whether it was open.
    pub async fn cancel_live_watch(
        &self,
        watch_id: &str,
        device: &str,
        now: i64,
    ) -> Result<bool, PrismError> {
        match self.get_live_watch(watch_id).await? {
            Some(w) if w.device == device => {
                self.close_live_watch(
                    watch_id,
                    WATCH_CANCELLED,
                    "",
                    "Cancelled by the owner.",
                    now,
                )
                .await
            }
            _ => Err(PrismError::NotFound),
        }
    }

    /// Run `run_id` of the watch's thread settled at `now` (observed, or
    /// `reconstructed` from T3's state after a gap). Before the watch's own
    /// run settled, another run's end (the turn a queued instruction waited
    /// behind) doesn't count. The settlement waits
    /// [`LIVE_SETTLE_GRACE_SECS`] for a report that crossed it
    /// ([`PrismClient::finish_live_settlements`]).
    pub async fn note_live_settled(
        &self,
        watch_id: &str,
        run_id: &str,
        reconstructed: bool,
        now: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let Some(w) = self.get_live_watch(watch_id).await? else {
            return Ok(false);
        };
        if w.state != WATCH_ACTIVE || w.settle_run == run_id {
            return Ok(false);
        }
        if w.first_settled_at == 0 && !w.run_id.is_empty() && w.run_id != run_id {
            return Ok(false);
        }
        // Each run's end is told once: a replay of an earlier one is not new.
        if self
            .inbox_row(&format!("{watch_id}:{INBOX_SETTLED}:{run_id}"))
            .await?
            .is_some()
        {
            return Ok(false);
        }
        // Without an instruction, no report can cross it.
        let grace = if w.mode == MODE_OBSERVE {
            0
        } else {
            LIVE_SETTLE_GRACE_SECS
        };
        self.exec_one(
            "UPDATE live_watches SET settle_run = ?, settle_due_at = ?, settle_reconstructed = ?, first_settled_at = CASE WHEN first_settled_at = 0 THEN ? ELSE first_settled_at END, updated_at = ? WHERE watch_id = ? AND state = 'active'",
            params![run_id.to_owned(), now + grace, reconstructed, now, now, watch_id.to_owned()],
        )
        .await?;
        Ok(true)
    }

    /// Tells about settled runs whose grace passed without a terminal
    /// report: a distinct outcome, never proof the condition held. The
    /// watch stays open for a later run's report until it expires.
    pub async fn finish_live_settlements(&self, now: i64) -> Result<usize, PrismError> {
        let due = self
            .watches_where(
                "state = 'active' AND settle_run != '' AND settle_due_at <= ?",
                params![now],
            )
            .await?;
        let mut told = 0;
        for w in due {
            let _guard = self.alerts_lock.lock().await;
            // A final report may have ended it since it was selected.
            let Some(w) = self.get_live_watch(&w.watch_id).await? else {
                continue;
            };
            if w.state != WATCH_ACTIVE || w.settle_run.is_empty() || w.settle_due_at > now {
                continue;
            }
            let key = format!("{}:{INBOX_SETTLED}:{}", w.watch_id, w.settle_run);
            let item = LiveInboxRow {
                key: key.clone(),
                device: w.device.clone(),
                watch_id: w.watch_id.clone(),
                thread_id: w.thread_id.clone(),
                title: w.title.clone(),
                kind: INBOX_SETTLED.into(),
                summary: if w.mode == MODE_OBSERVE {
                    "The thread's turn ended.".into()
                } else if w.settle_reconstructed {
                    "Prism reconnected and found the thread's turn had ended without a report. That is not proof the condition held.".into()
                } else {
                    "The thread's turn ended without a report. That is not proof the condition held.".into()
                },
                announce: w.announce,
                source: "prism".into(),
                version: 1,
                reconstructed: w.settle_reconstructed,
                created_at: now,
                updated_at: now,
                ..Default::default()
            };
            let have = self.inbox_row(&key).await?.is_some();
            let (id, run) = (w.watch_id.clone(), w.settle_run.clone());
            self.db
                .write(move |tx| {
                    // Told only if no final report or expiry got there first on replay.
                    if !have {
                        insert_inbox_if(tx, &item, "state = 'active' AND settle_run = ?", params![run.clone()])?;
                    }
                    tx.execute(
                        "UPDATE live_watches SET settle_run = '', settle_due_at = 0, updated_at = ? WHERE watch_id = ? AND state = 'active' AND settle_run = ?",
                        params![now, id, run],
                    )
                    ?;
                    Ok::<_, crate::sqlite::Error>(())
                })
                .await
                .map_err(storage_err)?;
            told += usize::from(!have);
        }
        Ok(told)
    }

    /// Ends the open watches past their expiry. How many.
    pub async fn expire_live_watches(&self, now: i64) -> Result<usize, PrismError> {
        let due = self
            .watches_where(
                "state IN ('pending', 'active') AND expires_at <= ?",
                params![now],
            )
            .await?;
        let mut n = 0;
        for w in due {
            let summary = if w.state == WATCH_PENDING {
                "The watch expired before T3 took it."
            } else if w.mode == MODE_OBSERVE {
                "The watch expired."
            } else {
                "The watch expired without a final report. That is not proof the condition held."
            };
            if self
                .close_live_watch(&w.watch_id, WATCH_EXPIRED, INBOX_EXPIRED, summary, now)
                .await?
            {
                n += 1;
            }
        }
        Ok(n)
    }

    /// A thread's report, after the caller checked that `source` runs the
    /// thread. Checks the watch's scope, state, expiry and rates, and
    /// stores it: progress and blocked replace the last of their kind
    /// (at most every [`LIVE_PROGRESS_MIN_INTERVAL_SECS`]); done and failed
    /// end the watch and are kept whatever else happens. The same
    /// idempotency key again changes nothing.
    pub async fn record_live_report(
        &self,
        report: &LiveReport,
    ) -> Result<ReportOutcome, PrismError> {
        let refused = |code, message: &str| {
            Ok(ReportOutcome::Refused {
                code,
                message: message.into(),
            })
        };
        let Some(kind) = ReportKind::parse(&report.kind) else {
            return refused("invalid", "kind is progress, blocked, done or failed");
        };
        if !valid_live_id(&report.idempotency_key) {
            return refused(
                "invalid",
                "idempotencyKey must be 1 to 128 printable characters without spaces",
            );
        }
        let summary = clean_text(&report.summary, LIVE_SUMMARY_MAX_CHARS);
        if summary.is_empty() {
            return refused("invalid", "summary must say what happened, in plain text");
        }
        let _guard = self.alerts_lock.lock().await;
        let Some(w) = self.get_live_watch(&report.watch_id).await? else {
            return refused("unknown_watch", "Prism has no watch with that ID");
        };
        if w.thread_id != report.thread_id {
            return refused("forbidden", "that watch belongs to another thread");
        }
        // The same report again: answered as before, whatever happened since.
        if let Some(have) = self
            .report_with_key(&w.watch_id, &report.idempotency_key)
            .await?
        {
            return Ok(ReportOutcome::Duplicate { key: have });
        }
        if !watch_open(&w.state) {
            return refused(
                "closed",
                &format!("the watch is {}; stop reporting on it", w.state),
            );
        }
        if report.now >= w.expires_at {
            return refused("expired", "the watch expired; stop reporting on it");
        }
        if !kind.terminal() && w.report_count >= LIVE_REPORTS_PER_WATCH {
            return refused(
                "rate_limited",
                "this watch has taken all the progress reports it may; send only the final report",
            );
        }
        let key = if kind.terminal() {
            final_key(&w.watch_id)
        } else {
            format!("{}:{}", w.watch_id, kind.as_str())
        };
        let existing = self.inbox_row(&key).await?;
        if let Some(have) = &existing {
            let wait = have.updated_at + LIVE_PROGRESS_MIN_INTERVAL_SECS - report.now;
            if !kind.terminal() && wait > 0 {
                return Ok(ReportOutcome::TooSoon(wait));
            }
        }
        let item = LiveInboxRow {
            key: key.clone(),
            device: w.device.clone(),
            watch_id: w.watch_id.clone(),
            thread_id: w.thread_id.clone(),
            title: w.title.clone(),
            kind: kind.as_str().into(),
            summary: summary.clone(),
            announce: w.announce && announceable_kind(kind.as_str()),
            source: report.source.clone(),
            report_key: report.idempotency_key.clone(),
            version: existing.as_ref().map_or(1, |h| h.version + 1),
            reconstructed: false,
            created_at: existing.as_ref().map_or(report.now, |h| h.created_at),
            updated_at: report.now,
        };
        let ended = kind.terminal();
        let state = if kind == ReportKind::Done {
            WATCH_DONE
        } else {
            WATCH_FAILED
        };
        self.store_report(item, ended.then_some(state)).await?;
        Ok(ReportOutcome::Recorded { key, ended })
    }

    /// Stores an accepted report. Whether it creates or coalesces the row,
    /// and whether it counts, is decided by the replayed SQL, never by what
    /// this replica read before: another replica may have written in between.
    /// `close` is the watch state a terminal report ends it in.
    async fn store_report(
        &self,
        item: LiveInboxRow,
        close: Option<&'static str>,
    ) -> Result<(), PrismError> {
        // Whether any inbox row of the watch already holds the key: a key counts once per watch.
        const KEY_SEEN: &str = "EXISTS (SELECT 1 FROM live_inbox WHERE watch_id = ? AND instr(' ' || report_key || ' ', ' ' || ? || ' ') > 0)";
        self.db
            .write(move |tx| {
                let id = item.watch_id.clone();
                if close.is_none() {
                    // Counts once per key, before the key is stored.
                    tx.execute(
                        &format!("UPDATE live_watches SET report_count = report_count + 1, updated_at = ? WHERE watch_id = ? AND {OPEN} AND NOT {KEY_SEEN}"),
                        params![item.updated_at, id.clone(), id.clone(), item.report_key.clone()],
                    )
                    ?;
                }
                // Creates the row if none exists and the watch is open ...
                insert_inbox_if(tx, &item, &format!("{OPEN} AND NOT {KEY_SEEN}"), params![id.clone(), item.report_key.clone()])?;
                // ... else coalesces into it, keeping every accepted key so a
                // retry of an older report is still a duplicate.
                tx.execute(
                    &format!("UPDATE live_inbox SET kind = ?, summary = ?, announce = ?, source = ?, report_key = report_key || ' ' || ?, version = version + 1, updated_at = ? \
                     WHERE key = ? AND NOT {KEY_SEEN} AND EXISTS (SELECT 1 FROM live_watches WHERE watch_id = ? AND {OPEN})"),
                    params![item.kind.clone(), item.summary.clone(), item.announce, item.source.clone(), item.report_key.clone(), item.updated_at, item.key.clone(), id.clone(), item.report_key.clone(), id.clone()],
                )
                ?;
                if let Some(state) = close {
                    // Only the report the final row holds closes the watch.
                    tx.execute(
                        "UPDATE live_watches SET state = ?, detail = ?, report_count = report_count + 1, settle_run = '', settle_due_at = 0, updated_at = ? WHERE watch_id = ? AND state IN ('pending', 'active') \
                         AND EXISTS (SELECT 1 FROM live_inbox WHERE key = ? AND instr(' ' || report_key || ' ', ' ' || ? || ' ') > 0)",
                        params![state, clean_text(&item.summary, 300), item.updated_at, id, item.key.clone(), item.report_key.clone()],
                    )
                    ?;
                }
                Ok::<_, crate::sqlite::Error>(())
            })
            .await
            .map_err(storage_err)
    }

    /// The inbox key a watch's report with `idempotency_key` went to.
    async fn report_with_key(
        &self,
        watch_id: &str,
        idempotency_key: &str,
    ) -> Result<Option<String>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT key FROM live_inbox WHERE watch_id = ? AND instr(' ' || report_key || ' ', ' ' || ? || ' ') > 0 ORDER BY id LIMIT 1",
                params![watch_id.to_owned(), idempotency_key.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .map_err(storage_err)?
            .map(|r| col_str(&r, "key")))
    }

    /// Inbox row `key`, the smallest Rocky id's.
    pub async fn inbox_row(&self, key: &str) -> Result<Option<LiveInboxRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {INBOX_COLUMNS} FROM live_inbox WHERE key = ? ORDER BY id LIMIT 1"
                ),
                params![key.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows.next().map_err(storage_err)?.map(|r| inbox_row(&r)))
    }

    /// A pending question or approval (`request_id`, `kind`
    /// `user_input`/`approval`) in a watched thread: one inbox row per
    /// request, whoever saw it and however often. Whether it is new.
    pub async fn note_live_input(
        &self,
        watch: &LiveWatchRow,
        request_id: &str,
        kind: &str,
        reconstructed: bool,
        now: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let key = format!("{}:input:{request_id}", watch.watch_id);
        if self.inbox_row(&key).await?.is_some() {
            return Ok(false);
        }
        let what = if kind == "approval" {
            "an approval"
        } else {
            "an answer to a question"
        };
        let item = LiveInboxRow {
            key,
            device: watch.device.clone(),
            watch_id: watch.watch_id.clone(),
            thread_id: watch.thread_id.clone(),
            title: watch.title.clone(),
            kind: INBOX_NEEDS_INPUT.into(),
            summary: format!("The thread waits for {what} (request {request_id})."),
            announce: watch.announce,
            source: "prism".into(),
            report_key: format!("{kind}|{request_id}"),
            version: 1,
            reconstructed,
            created_at: now,
            updated_at: now,
        };
        self.db
            .write(move |tx| insert_inbox_if(tx, &item, "1 = 1", vec![]))
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    /// The request a `needs_input` row tells about was answered or lapsed:
    /// the row says so, quietly. Whether it changed.
    pub async fn note_live_input_resolved(
        &self,
        watch_id: &str,
        request_id: &str,
        resolution: &str,
        now: i64,
    ) -> Result<bool, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let key = format!("{watch_id}:input:{request_id}");
        let Some(have) = self.inbox_row(&key).await? else {
            return Ok(false);
        };
        if have.kind == INBOX_INPUT_RESOLVED {
            return Ok(false);
        }
        self.exec_one(
            "UPDATE live_inbox SET kind = ?, summary = ?, announce = 0, version = version + 1, updated_at = ? WHERE key = ? AND kind = ?",
            params![
                INBOX_INPUT_RESOLVED,
                format!("The thread's pending request {request_id} was {resolution}."),
                now,
                key,
                INBOX_NEEDS_INPUT
            ],
        )
        .await?;
        Ok(true)
    }

    /// The requests a watch's inbox still tells as waiting.
    pub async fn live_open_inputs(&self, watch_id: &str) -> Result<Vec<OpenInput>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT report_key FROM live_inbox WHERE watch_id = ? AND kind = ?",
                params![watch_id.to_owned(), INBOX_NEEDS_INPUT],
            )
            .await
            .map_err(storage_err)?;
        let mut out: Vec<OpenInput> = Vec::new();
        while let Some(r) = rows.next().map_err(storage_err)? {
            let key = col_str(&r, "report_key");
            let (kind, request_id) = key.split_once('|').unwrap_or(("user_input", key.as_str()));
            if !out.iter().any(|o| o.request_id == request_id) {
                out.push(OpenInput {
                    request_id: request_id.to_owned(),
                    kind_is_approval: kind == "approval",
                });
            }
        }
        Ok(out)
    }

    /// A device's unread inbox after `cursor` ("" from the start), oldest
    /// first, at most `limit` rows.
    pub async fn live_inbox(
        &self,
        device: &str,
        cursor: &str,
        limit: usize,
    ) -> Result<LiveInboxPage, PrismError> {
        let limit = limit.clamp(1, LIVE_PAGE_MAX);
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {INBOX_COLUMNS} FROM live_inbox i WHERE device = ? AND NOT EXISTS \
                     (SELECT 1 FROM live_inbox_acks a WHERE a.key = i.key AND a.device = i.device AND a.version >= i.version) \
                     ORDER BY created_at, key, id"
                ),
                params![device.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        let mut all: Vec<LiveInboxRow> = Vec::new();
        while let Some(r) = rows.next().map_err(storage_err)? {
            let row = inbox_row(&r);
            if !all.iter().any(|o| o.key == row.key) {
                all.push(row);
            }
        }
        let unread = all.len();
        let after = parse_cursor(cursor);
        let mut items: Vec<LiveInboxRow> = all
            .into_iter()
            .filter(|r| match &after {
                Some((at, key)) => (r.created_at, &r.key) > (*at, key),
                None => true,
            })
            .take(limit + 1)
            .collect();
        let more = items.len() > limit;
        items.truncate(limit);
        let next_cursor = match items.last() {
            Some(last) if more => format!("{}:{}", last.created_at, last.key),
            _ => String::new(),
        };
        Ok(LiveInboxPage {
            items,
            next_cursor,
            unread,
        })
    }

    /// Unread inbox rows written since `since` that a phone asleep should
    /// hear of now: what ends a watch or needs the owner, never progress.
    pub async fn live_news(&self, since: i64) -> Result<Vec<LiveInboxRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {INBOX_COLUMNS} FROM live_inbox i WHERE updated_at >= ? AND NOT EXISTS \
                     (SELECT 1 FROM live_inbox_acks a WHERE a.key = i.key AND a.device = i.device AND a.version >= i.version) \
                     ORDER BY updated_at, key, id"
                ),
                params![since],
            )
            .await
            .map_err(storage_err)?;
        let mut out: Vec<LiveInboxRow> = Vec::new();
        while let Some(r) = rows.next().map_err(storage_err)? {
            let row = inbox_row(&r);
            if announceable_kind(&row.kind) && !out.iter().any(|o| o.key == row.key) {
                out.push(row);
            }
        }
        Ok(out)
    }

    /// The device has the inbox rows `(key, version)`: they are read. A
    /// repeat, or an ack of an older version than one acked, writes nothing.
    /// How many acks it wrote.
    pub async fn ack_live_inbox(
        &self,
        device: &str,
        acks: &[(String, i64)],
        now: i64,
    ) -> Result<usize, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let mut fresh = Vec::new();
        for (key, version) in acks.iter().take(LIVE_PAGE_MAX) {
            if !valid_ack_key(key) || *version < 1 {
                return Err(PrismError::InvalidInput("invalid inbox key".into()));
            }
            let mut rows = self
                .db
                .query(
                    "SELECT MAX(version) AS v FROM live_inbox_acks WHERE key = ? AND device = ?",
                    params![key.clone(), device.to_owned()],
                )
                .await
                .map_err(storage_err)?;
            let have = rows
                .next()
                .map_err(storage_err)?
                .map_or(0, |r| col_i64(&r, "v"));
            if have < *version && !fresh.iter().any(|(k, _)| k == key) {
                fresh.push((key.clone(), *version));
            }
        }
        if fresh.is_empty() {
            return Ok(0);
        }
        let n = fresh.len();
        let device = device.to_owned();
        self.db
            .write(move |tx| {
                for (key, version) in fresh {
                    let id = tx.next_id("live_inbox_acks")?;
                    tx.execute(
                        "INSERT INTO live_inbox_acks (id, key, device, version, at) VALUES (?, ?, ?, ?, ?)",
                        params![id, key, device.clone(), version, now],
                    )
                    ?;
                }
                Ok::<_, crate::sqlite::Error>(())
            })
            .await
            .map_err(storage_err)?;
        Ok(n)
    }

    /// Drops inbox rows, acks and ended watches older than [`LIVE_KEEP_SECS`].
    pub async fn prune_live(&self, now: i64) -> Result<(), PrismError> {
        let before = now - LIVE_KEEP_SECS;
        let mut rows = self
            .db
            .query(
                "SELECT (SELECT COUNT(*) FROM live_inbox WHERE updated_at < ?) + \
                 (SELECT COUNT(*) FROM live_inbox_acks WHERE at < ?) + \
                 (SELECT COUNT(*) FROM live_watches WHERE updated_at < ? AND state NOT IN ('pending', 'active')) AS n",
                params![before, before, before],
            )
            .await
            .map_err(storage_err)?;
        if rows
            .next()
            .map_err(storage_err)?
            .map_or(0, |r| col_i64(&r, "n"))
            == 0
        {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(move |tx| {
                tx.execute("DELETE FROM live_inbox WHERE updated_at < ?", params![before])?;
                tx.execute("DELETE FROM live_inbox_acks WHERE at < ?", params![before])?;
                tx.execute(
                    "DELETE FROM live_watches WHERE updated_at < ? AND state NOT IN ('pending', 'active')",
                    params![before],
                )

            })
            .await
            .map(drop)
            .map_err(storage_err)
    }
}

fn valid_ack_key(key: &str) -> bool {
    !key.is_empty() && key.len() <= 3 * LIVE_KEY_MAX_BYTES && !key.chars().any(char::is_control)
}

/// The watch states a report or Prism's own observation may still change.
const OPEN: &str = "state IN ('pending', 'active')";

/// Inserts inbox row `i` unless its key is there, and only while its watch
/// matches `watch` (SQL over `live_watches`, with `args`). One statement,
/// so Rocky's replay decides it: of a final report, an expiry and a
/// settlement written on two replicas, only the one that wins is told.
fn insert_inbox_if(
    tx: &mut crate::sqlite::Transaction,
    i: &LiveInboxRow,
    watch: &str,
    args: Vec<SqlValue>,
) -> Result<u64, crate::sqlite::Error> {
    let id = tx.next_id("live_inbox")?;
    let mut all: Vec<SqlValue> = params![
        id,
        i.key.clone(),
        i.device.clone(),
        i.watch_id.clone(),
        i.thread_id.clone(),
        i.title.clone(),
        i.kind.clone(),
        i.summary.clone(),
        i.announce,
        i.source.clone(),
        i.report_key.clone(),
        i.version,
        i.reconstructed,
        i.created_at,
        i.updated_at
    ];
    all.extend(params![i.key.clone(), i.watch_id.clone()]);
    all.extend(args);
    tx.execute(
        &format!(
            "INSERT INTO live_inbox (id, {INBOX_COLUMNS}) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ? \
             WHERE NOT EXISTS (SELECT 1 FROM live_inbox WHERE key = ?) \
             AND EXISTS (SELECT 1 FROM live_watches WHERE watch_id = ? AND {watch})"
        ),
        all,
    )
}

#[cfg(test)]
mod tests;
