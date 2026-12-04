//! What T3 threads publish through the Prism SDK (docs/prism-sdk.md):
//!
//! - `agent_status`: a thread's own current status, an A2UI v1.0 surface the
//!   apps draw on the agent's activity (`statusSurface`). One row per
//!   thread, replaced on every change, at most one change per
//!   [`AGENT_STATUS_MIN_INTERVAL_SECS`]. The worker validates the surface and
//!   the thread's owner before it is stored (worker/src/agent_status.rs).
//! - `outbound_messages`: a message an agent asks to send as the owner.
//!
//! A message moves through these states, each move a checked conditional
//! update (exactly one row changed, or it is refused):
//!
//! ```text
//! resolving ──(phone resolves `to` to one room)──▶ awaiting_approval ──▶ approved ──▶ sending ──▶ sent
//!     └──▶ failed (no room, or several)                    └──▶ declined      └──▶ failed     └──▶ failed
//! ```
//!
//! `resolving`, `awaiting_approval` and `approved` become `expired` at
//! `expires_at`, and `sending` becomes `failed` when its phone has not
//! confirmed it within [`MESSAGE_SENDING_LEASE_SECS`]
//! ([`OutboundMessageRow::state_at`]), so every message ends. The replicated
//! state is never what lets a message go out: the phone sends only what its
//! own device key signed (rocky-prism-ffi's `/v1/outbound-messages/{id}/claim`).

use crate::client::{PrismClient, storage_err};
use crate::phase3::ApprovalAnswerRow;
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

/// Created; the phone resolves its recipient to one room next.
pub const MESSAGE_RESOLVING: &str = "resolving";
/// Waits for the owner's approval of the resolved room and text.
pub const MESSAGE_AWAITING: &str = "awaiting_approval";
/// The owner approved it; the phone that signed the approval sends it next.
pub const MESSAGE_APPROVED: &str = "approved";
/// The owner declined it.
pub const MESSAGE_DECLINED: &str = "declined";
/// Nobody resolved, answered or sent it before `expires_at`.
pub const MESSAGE_EXPIRED: &str = "expired";
/// The phone claimed it and is sending it.
pub const MESSAGE_SENDING: &str = "sending";
pub const MESSAGE_SENT: &str = "sent";
pub const MESSAGE_FAILED: &str = "failed";

/// How long a message may take from the agent's request to being sent:
/// resolving, the owner's answer and the phone's send.
pub const MESSAGE_APPROVAL_SECS: i64 = 24 * 60 * 60;
/// A phone that claimed a message confirms it within this long, or it is
/// `failed` (never sent again: it may have gone out).
pub const MESSAGE_SENDING_LEASE_SECS: i64 = 15 * 60;
/// A message's text at most, in characters.
pub const MESSAGE_TEXT_MAX_CHARS: usize = 4_000;
/// A recipient at most, in characters.
pub const MESSAGE_TO_MAX_CHARS: usize = 200;
/// Unfinished messages (`resolving`, `awaiting_approval`) one host may have
/// at once.
pub const MESSAGE_PENDING_MAX: usize = 5;
/// Messages one host may ask for in an hour.
pub const MESSAGE_HOURLY_MAX: usize = 20;
/// Finished messages are dropped this long after their last change.
pub const MESSAGE_KEEP_SECS: i64 = 30 * 24 * 60 * 60;
/// The networks a message can go over.
pub const MESSAGE_NETWORKS: [&str; 1] = ["matrix"];

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OutboundMessageRow {
    pub message_id: String,
    /// The dev host whose agent asked.
    pub machine: String,
    /// The asking T3 thread, only when it runs on `machine`; empty otherwise.
    pub thread_id: String,
    /// That thread's title and T3 environment, as Prism knew them.
    pub thread_title: String,
    pub environment_id: String,
    /// `matrix`.
    pub network: String,
    /// Whom to send it to, as the agent said it.
    pub recipient: String,
    pub text: String,
    /// See the module docs; [`OutboundMessageRow::state_at`] adds the
    /// states time brings.
    pub state: String,
    /// The `approvals` row that asks the owner (`message:<id>`).
    pub approval_id: String,
    /// The one room `recipient` resolved to, its name, and the owner's
    /// Matrix account that would send it.
    pub room_id: String,
    pub room_name: String,
    pub account: String,
    /// The device that resolved it.
    pub resolved_by: String,
    /// The device whose signed answer decided it.
    pub decided_by: String,
    /// The device that claimed it to send it, when, and the deterministic
    /// Matrix transaction ID passed on unencrypted HTTP sends (encrypted
    /// sends go through the Matrix SDK, which generates its own transaction
    /// ID; at-most-once delivery relies on the phone's local sent record).
    pub delivered_by: String,
    pub claimed_at: i64,
    pub txn_id: String,
    /// The sent event's ID.
    pub event_id: String,
    /// Why it failed, for the owner and the agent.
    pub error: String,
    pub created_at: i64,
    pub updated_at: i64,
    /// It is resolved, answered and sent before this, or never.
    pub expires_at: i64,
}

impl OutboundMessageRow {
    /// Its state at `now`: past `expires_at` a message not claimed yet is
    /// `expired`, and a claim not confirmed within the lease is `failed`.
    pub fn state_at(&self, now: i64) -> &str {
        let expired = self.expires_at > 0 && self.expires_at <= now;
        match self.state.as_str() {
            MESSAGE_RESOLVING | MESSAGE_AWAITING | MESSAGE_APPROVED if expired => MESSAGE_EXPIRED,
            MESSAGE_SENDING if self.claimed_at + MESSAGE_SENDING_LEASE_SECS <= now => {
                MESSAGE_FAILED
            }
            other => other,
        }
    }

    /// Why it failed at `now`, when it did.
    pub fn error_at(&self, now: i64) -> String {
        if self.state == MESSAGE_SENDING && self.state_at(now) == MESSAGE_FAILED {
            return "The phone did not confirm sending it; it may or may not have gone out, and it won't be sent again.".into();
        }
        self.error.clone()
    }

    /// Whether it changes no more at `now`.
    pub fn finished_at(&self, now: i64) -> bool {
        matches!(
            self.state_at(now),
            MESSAGE_SENT | MESSAGE_FAILED | MESSAGE_DECLINED | MESSAGE_EXPIRED
        )
    }
}

/// How [`PrismClient::create_outbound_message`] went.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MessageCreated {
    New(OutboundMessageRow),
    /// A retry of a request already stored.
    Existing(OutboundMessageRow),
    /// The host asked for too many: why.
    Limited(String),
}

const MESSAGE_COLUMNS: &str = "message_id, machine, thread_id, thread_title, environment_id, network, recipient, text, state, approval_id, room_id, room_name, account, resolved_by, decided_by, delivered_by, claimed_at, txn_id, event_id, error, created_at, updated_at, expires_at";

fn message_row(r: &Row) -> OutboundMessageRow {
    OutboundMessageRow {
        message_id: col_str(r, "message_id"),
        machine: col_str(r, "machine"),
        thread_id: col_str(r, "thread_id"),
        thread_title: col_str(r, "thread_title"),
        environment_id: col_str(r, "environment_id"),
        network: col_str(r, "network"),
        recipient: col_str(r, "recipient"),
        text: col_str(r, "text"),
        state: col_str(r, "state"),
        approval_id: col_str(r, "approval_id"),
        room_id: col_str(r, "room_id"),
        room_name: col_str(r, "room_name"),
        account: col_str(r, "account"),
        resolved_by: col_str(r, "resolved_by"),
        decided_by: col_str(r, "decided_by"),
        delivered_by: col_str(r, "delivered_by"),
        claimed_at: col_i64(r, "claimed_at"),
        txn_id: col_str(r, "txn_id"),
        event_id: col_str(r, "event_id"),
        error: col_str(r, "error"),
        created_at: col_i64(r, "created_at"),
        updated_at: col_i64(r, "updated_at"),
        expires_at: col_i64(r, "expires_at"),
    }
}

/// Where a state may go next, and nowhere else.
fn may_follow(from: &str, to: &str) -> bool {
    matches!(
        (from, to),
        (
            MESSAGE_RESOLVING,
            MESSAGE_AWAITING | MESSAGE_APPROVED | MESSAGE_FAILED
        ) | (MESSAGE_AWAITING, MESSAGE_APPROVED | MESSAGE_DECLINED)
            | (MESSAGE_APPROVED, MESSAGE_SENDING)
            | (MESSAGE_SENDING, MESSAGE_SENT | MESSAGE_FAILED)
    )
}

/// The deterministic Matrix transaction ID passed on unencrypted sends of
/// message `id` (encrypted sends use the Matrix SDK's own transaction ID).
pub fn message_txn_id(message_id: &str) -> String {
    format!("prism-{message_id}")
}

impl PrismClient {
    // --- Agent status -------------------------------------------------------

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

    // --- Outbound messages --------------------------------------------------

    pub async fn get_outbound_message(
        &self,
        message_id: &str,
    ) -> Result<Option<OutboundMessageRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {MESSAGE_COLUMNS} FROM outbound_messages WHERE message_id = ?
                     ORDER BY updated_at DESC, id DESC LIMIT 1"
                ),
                params![message_id.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .map(|r| message_row(&r)))
    }

    async fn outbound_messages_where(
        &self,
        filter: &str,
        args: Vec<rocky_sdk::SqlValue>,
    ) -> Result<Vec<OutboundMessageRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {MESSAGE_COLUMNS} FROM outbound_messages WHERE {filter}
                     ORDER BY created_at ASC, id ASC"
                ),
                args,
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        let mut seen = std::collections::HashSet::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = message_row(&r);
            if seen.insert(row.message_id.clone()) {
                out.push(row);
            }
        }
        Ok(out)
    }

    /// Stores a new message as `row` says, `resolving`, unless `row.machine`
    /// already has [`MESSAGE_PENDING_MAX`] unfinished messages or asked for
    /// [`MESSAGE_HOURLY_MAX`] in the last hour. A message with the same ID is
    /// not stored again: [`MessageCreated::Existing`] (a retried request),
    /// or `Conflict` when its content differs.
    pub async fn create_outbound_message(
        &self,
        row: &OutboundMessageRow,
    ) -> Result<MessageCreated, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if let Some(have) = self.get_outbound_message(&row.message_id).await? {
            if have.recipient == row.recipient
                && have.text == row.text
                && have.network == row.network
                && have.machine == row.machine
            {
                return Ok(MessageCreated::Existing(have));
            }
            return Err(PrismError::Conflict(format!(
                "message {} exists with other content: use a new requestId",
                row.message_id
            )));
        }
        let now = row.created_at;
        let hour_ago = now - 60 * 60;
        let mine = self
            .outbound_messages_where(
                "machine = ? AND (created_at > ? OR (state IN ('resolving', 'awaiting_approval') AND expires_at > ?))",
                params![row.machine.clone(), hour_ago, now],
            )
            .await?;
        let pending = mine
            .iter()
            .filter(|m| matches!(m.state_at(now), MESSAGE_RESOLVING | MESSAGE_AWAITING))
            .count();
        if pending >= MESSAGE_PENDING_MAX {
            return Ok(MessageCreated::Limited(format!(
                "{} already has {pending} messages waiting for the owner; wait for their answers first",
                row.machine
            )));
        }
        if mine.iter().filter(|m| m.created_at > hour_ago).count() >= MESSAGE_HOURLY_MAX {
            return Ok(MessageCreated::Limited(format!(
                "{} asked for {MESSAGE_HOURLY_MAX} messages in the last hour; try again later",
                row.machine
            )));
        }
        let r = OutboundMessageRow {
            state: MESSAGE_RESOLVING.into(),
            ..row.clone()
        };
        let stored = r.clone();
        let stale = now - MESSAGE_KEEP_SECS;
        self.db
            .write(async move |tx| {
                // Finished messages nobody looks at any more.
                tx.execute(
                    "DELETE FROM outbound_messages WHERE updated_at < ?",
                    params![stale],
                )
                .await?;
                let row_id = tx.next_id("outbound_messages").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO outbound_messages (id, {MESSAGE_COLUMNS})
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        row_id,
                        r.message_id,
                        r.machine,
                        r.thread_id,
                        r.thread_title,
                        r.environment_id,
                        r.network,
                        r.recipient,
                        r.text,
                        r.state,
                        r.approval_id,
                        r.room_id,
                        r.room_name,
                        r.account,
                        r.resolved_by,
                        r.decided_by,
                        r.delivered_by,
                        r.claimed_at,
                        r.txn_id,
                        r.event_id,
                        r.error,
                        r.created_at,
                        r.updated_at,
                        r.expires_at
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(MessageCreated::New(stored))
    }

    /// Moves the message from its state at `now` to `to` when the state
    /// machine allows it, with `change` applied, as one conditional update
    /// that must change exactly that row (`Conflict` otherwise: another
    /// writer moved it first).
    async fn move_outbound_message(
        &self,
        message_id: &str,
        to: &str,
        now: i64,
        change: impl FnOnce(&mut OutboundMessageRow) -> Result<(), PrismError>,
    ) -> Result<OutboundMessageRow, PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let Some(mut row) = self.get_outbound_message(message_id).await? else {
            return Err(PrismError::NotFound);
        };
        // Time ends every state but `sending`, whose late confirmation is
        // still the truth about what was sent.
        let from = row.state.clone();
        let live = row.state_at(now).to_owned();
        if !may_follow(&from, to) || (from != MESSAGE_SENDING && live != from) {
            return Err(PrismError::Conflict(format!(
                "message {message_id} is {live}, so it can't become {to}"
            )));
        }
        let before = (row.state.clone(), row.updated_at);
        change(&mut row)?;
        row.state = to.to_owned();
        row.updated_at = now;
        let r = row.clone();
        let changed = self
            .db
            .write(async move |tx| {
                tx.execute(
                    "UPDATE outbound_messages SET state = ?, room_id = ?, room_name = ?, account = ?,
                     resolved_by = ?, decided_by = ?, delivered_by = ?, claimed_at = ?, txn_id = ?,
                     event_id = ?, error = ?, updated_at = ?
                     WHERE message_id = ? AND state = ? AND updated_at = ?",
                    params![
                        r.state,
                        r.room_id,
                        r.room_name,
                        r.account,
                        r.resolved_by,
                        r.decided_by,
                        r.delivered_by,
                        r.claimed_at,
                        r.txn_id,
                        r.event_id,
                        r.error,
                        r.updated_at,
                        r.message_id,
                        before.0,
                        before.1
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        if changed != 1 {
            return Err(PrismError::Conflict(format!(
                "message {message_id} changed meanwhile ({changed} rows matched)"
            )));
        }
        Ok(row)
    }

    /// Messages waiting for `device` to resolve their recipient, oldest
    /// first, without expired ones. Only messages assigned to `device` (or
    /// unassigned, when no sender device was configured) are returned.
    pub async fn resolvable_outbound_messages(
        &self,
        device: &str,
        now: i64,
    ) -> Result<Vec<OutboundMessageRow>, PrismError> {
        self.outbound_messages_where(
            "state = 'resolving' AND (resolved_by = '' OR resolved_by = ?) AND expires_at > ?",
            params![device.to_owned(), now],
        )
        .await
    }

    /// The phone `device` resolved the recipient to one room: `Ok((room_id,
    /// room_name, account))`, the owner's Matrix account that would send
    /// it, or `Err(why)` when it couldn't (no room, or several).
    pub async fn resolve_outbound_message(
        &self,
        message_id: &str,
        device: &str,
        outcome: Result<(String, String, String), String>,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        match outcome {
            Ok((room_id, room_name, account)) => {
                if room_id.trim().is_empty() || account.trim().is_empty() {
                    return Err(PrismError::InvalidInput(
                        "a resolved message needs its room ID and the sending account".into(),
                    ));
                }
                self.move_outbound_message(message_id, MESSAGE_APPROVED, now, |r| {
                    if !r.resolved_by.is_empty() && r.resolved_by != device {
                        return Err(PrismError::Conflict(format!(
                            "message {message_id} is assigned to {}, not {device}",
                            r.resolved_by
                        )));
                    }
                    r.room_id = room_id;
                    r.room_name = room_name;
                    r.account = account;
                    r.resolved_by = device.to_owned();
                    r.decided_by = device.to_owned();
                    Ok(())
                })
                .await
            }
            Err(why) => {
                self.move_outbound_message(message_id, MESSAGE_FAILED, now, |r| {
                    if !r.resolved_by.is_empty() && r.resolved_by != device {
                        return Err(PrismError::Conflict(format!(
                            "message {message_id} is assigned to {}, not {device}",
                            r.resolved_by
                        )));
                    }
                    r.resolved_by = device.to_owned();
                    r.error = why;
                    Ok(())
                })
                .await
            }
        }
    }

    /// Approved messages whose approval `device` signed, oldest first,
    /// without expired ones: the ones it may send (after checking its own
    /// signature, rocky-prism-ffi).
    pub async fn deliverable_outbound_messages(
        &self,
        device: &str,
        now: i64,
    ) -> Result<Vec<OutboundMessageRow>, PrismError> {
        self.outbound_messages_where(
            "state = 'approved' AND decided_by = ? AND expires_at > ?",
            params![device.to_owned(), now],
        )
        .await
    }

    /// The answers `device` gave to approval `approval_id`, as it signed them.
    pub async fn approval_answers_by(
        &self,
        approval_id: &str,
        device: &str,
    ) -> Result<Vec<ApprovalAnswerRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT request_id, approval_id, message, signature, requested_by, requested_at
                 FROM approval_answers WHERE approval_id = ? AND requested_by = ?
                 ORDER BY requested_at ASC",
                params![approval_id.to_owned(), device.to_owned()],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(ApprovalAnswerRow {
                request_id: col_str(&r, "request_id"),
                approval_id: col_str(&r, "approval_id"),
                message: col_str(&r, "message"),
                signature: col_str(&r, "signature"),
                requested_by: col_str(&r, "requested_by"),
                requested_at: col_i64(&r, "requested_at"),
                ..ApprovalAnswerRow::default()
            });
        }
        Ok(out)
    }

    /// `device`, which signed the approval, takes the approved message to
    /// send it, before it expires; `Conflict` when it is not approved by
    /// `device` (any more) or another writer moved it first.
    pub async fn claim_outbound_message(
        &self,
        message_id: &str,
        device: &str,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        self.move_outbound_message(message_id, MESSAGE_SENDING, now, |r| {
            if r.decided_by != device {
                return Err(PrismError::Conflict(format!(
                    "{} approved this message, not {device}: only that device sends it",
                    if r.decided_by.is_empty() {
                        "nobody"
                    } else {
                        r.decided_by.as_str()
                    }
                )));
            }
            r.delivered_by = device.to_owned();
            r.claimed_at = now;
            r.txn_id = message_txn_id(&r.message_id);
            Ok(())
        })
        .await
    }

    /// How sending went, from the device that claimed it: `Ok(event_id)` or
    /// `Err(why)`. A repeat of the outcome already stored (the phone lost
    /// the first answer) is `Ok`. `Conflict` means the message has left
    /// `sending` for good, or another device is sending it; a write that
    /// lost a race while the message is still `sending` here is
    /// `Unavailable`, so the phone tries again.
    pub async fn finish_outbound_message(
        &self,
        message_id: &str,
        device: &str,
        outcome: Result<String, String>,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        let to = if outcome.is_ok() {
            MESSAGE_SENT
        } else {
            MESSAGE_FAILED
        };
        let moved = self
            .move_outbound_message(message_id, to, now, |r| {
                if r.delivered_by != device {
                    return Err(PrismError::Conflict(format!(
                        "{device} is not sending message {message_id}"
                    )));
                }
                match outcome.clone() {
                    Ok(event) => {
                        r.event_id = event;
                        r.error.clear();
                    }
                    Err(why) => r.error = why,
                }
                Ok(())
            })
            .await;
        let Err(PrismError::Conflict(why)) = moved else {
            return moved;
        };
        let Some(row) = self.get_outbound_message(message_id).await? else {
            return Err(PrismError::NotFound);
        };
        if row.delivered_by != device {
            return Err(PrismError::Conflict(why));
        }
        let stored = match &outcome {
            Ok(event) => row.state == MESSAGE_SENT && row.event_id == *event,
            Err(e) => row.state == MESSAGE_FAILED && row.error == *e,
        };
        if stored {
            Ok(row)
        } else if row.state == MESSAGE_SENDING {
            Err(PrismError::Unavailable(why))
        } else {
            Err(PrismError::Conflict(why))
        }
    }
}

#[cfg(test)]
mod tests;
