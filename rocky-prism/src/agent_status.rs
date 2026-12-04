//! What T3 threads publish through the Prism SDK (docs/prism-sdk.md):
//!
//! - `agent_status`: a thread's own current status, an A2UI v1.0 surface the
//!   apps draw on the agent's activity (`statusSurface`). One row per
//!   thread, replaced on every change. The worker validates the surface
//!   before it is stored (worker/src/agent_status.rs); this module stores it
//!   as it is.
//! - `outbound_messages`: a message an agent asks to send as the owner. It
//!   waits for the owner's signed approval (an `approvals` row,
//!   `message:<id>`), then the phone, which holds the owner's Matrix session,
//!   claims it, sends it and records how it went:
//!   `awaiting_approval` → `approved` | `declined` (| `expired`), then
//!   `approved` → `sending` → `sent` | `failed`.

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

fn status_row(r: &Row) -> AgentStatusRow {
    AgentStatusRow {
        thread_id: col_str(r, "thread_id"),
        machine: col_str(r, "machine"),
        surface_json: col_str(r, "surface_json"),
        updated_at: col_i64(r, "updated_at"),
    }
}

/// Waits for the owner's approval.
pub const MESSAGE_AWAITING: &str = "awaiting_approval";
/// The owner approved it; the phone sends it next.
pub const MESSAGE_APPROVED: &str = "approved";
/// The owner declined it.
pub const MESSAGE_DECLINED: &str = "declined";
/// The owner did not answer before it expired.
pub const MESSAGE_EXPIRED: &str = "expired";
/// A phone claimed it and is sending it.
pub const MESSAGE_SENDING: &str = "sending";
pub const MESSAGE_SENT: &str = "sent";
pub const MESSAGE_FAILED: &str = "failed";

/// How long the owner has to approve a message.
pub const MESSAGE_APPROVAL_SECS: i64 = 24 * 60 * 60;
/// A message's text at most, in characters.
pub const MESSAGE_TEXT_MAX_CHARS: usize = 4_000;
/// A recipient at most, in characters.
pub const MESSAGE_TO_MAX_CHARS: usize = 200;
/// An approved message no phone sent within this long is no longer sent.
pub const MESSAGE_DELIVERY_SECS: i64 = 24 * 60 * 60;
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
    /// The asking T3 thread, when known.
    pub thread_id: String,
    /// `matrix`.
    pub network: String,
    /// Whom to send it to, as the owner would say it: a contact's or room's
    /// name, or a room ID. The phone resolves it as its own tools do.
    pub recipient: String,
    pub text: String,
    /// See the module docs; [`OutboundMessageRow::state_at`] adds `expired`.
    pub state: String,
    /// The `approvals` row that asks the owner (`message:<id>`).
    pub approval_id: String,
    /// The device whose signed answer decided it.
    pub decided_by: String,
    /// The device that claimed it to send it.
    pub delivered_by: String,
    /// The room it went to (name and ID), once sent.
    pub room: String,
    /// The sent event's ID.
    pub event_id: String,
    /// Why it failed or was refused, for the owner and the agent.
    pub error: String,
    pub created_at: i64,
    pub updated_at: i64,
    /// The owner's approval is no longer taken after this.
    pub expires_at: i64,
}

impl OutboundMessageRow {
    /// Its state at `now`: an unanswered message past `expires_at` is
    /// `expired`.
    pub fn state_at(&self, now: i64) -> &str {
        if self.state == MESSAGE_AWAITING && self.expires_at > 0 && self.expires_at <= now {
            MESSAGE_EXPIRED
        } else {
            &self.state
        }
    }

    /// Whether it changes no more at `now`.
    pub fn finished_at(&self, now: i64) -> bool {
        matches!(
            self.state_at(now),
            MESSAGE_SENT | MESSAGE_FAILED | MESSAGE_DECLINED | MESSAGE_EXPIRED
        )
    }
}

const MESSAGE_COLUMNS: &str = "message_id, machine, thread_id, network, recipient, text, state, approval_id, decided_by, delivered_by, room, event_id, error, created_at, updated_at, expires_at";

fn message_row(r: &Row) -> OutboundMessageRow {
    OutboundMessageRow {
        message_id: col_str(r, "message_id"),
        machine: col_str(r, "machine"),
        thread_id: col_str(r, "thread_id"),
        network: col_str(r, "network"),
        recipient: col_str(r, "recipient"),
        text: col_str(r, "text"),
        state: col_str(r, "state"),
        approval_id: col_str(r, "approval_id"),
        decided_by: col_str(r, "decided_by"),
        delivered_by: col_str(r, "delivered_by"),
        room: col_str(r, "room"),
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
        (MESSAGE_AWAITING, MESSAGE_APPROVED | MESSAGE_DECLINED)
            | (MESSAGE_APPROVED, MESSAGE_SENDING | MESSAGE_FAILED)
            | (MESSAGE_SENDING, MESSAGE_SENT | MESSAGE_FAILED)
    )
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

    /// Replaces the thread's status with `row`, and drops statuses no
    /// thread changed for [`AGENT_STATUS_KEEP_SECS`].
    pub async fn set_agent_status(&self, row: &AgentStatusRow) -> Result<(), PrismError> {
        if row.thread_id.is_empty() || row.thread_id.len() > AGENT_STATUS_THREAD_MAX {
            return Err(PrismError::InvalidInput("invalid thread ID".into()));
        }
        if row.surface_json.len() > AGENT_STATUS_MAX_BYTES {
            return Err(PrismError::InvalidInput(format!(
                "a status surface holds at most {AGENT_STATUS_MAX_BYTES} bytes"
            )));
        }
        let _guard = self.alerts_lock.lock().await;
        if let Some(have) = self.get_agent_status(&row.thread_id).await?
            && have.surface_json == row.surface_json
            && have.machine == row.machine
        {
            return Ok(());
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
            .map(|_| ())
            .map_err(storage_err)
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

    /// Stores a new message as `row` says, `awaiting_approval`. A message
    /// with the same ID is not stored again: returns it with `false`
    /// (a retried request), or refuses one with other content.
    pub async fn create_outbound_message(
        &self,
        row: &OutboundMessageRow,
    ) -> Result<(OutboundMessageRow, bool), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        if let Some(have) = self.get_outbound_message(&row.message_id).await? {
            if have.recipient == row.recipient
                && have.text == row.text
                && have.network == row.network
                && have.machine == row.machine
            {
                return Ok((have, false));
            }
            return Err(PrismError::Conflict(format!(
                "message {} exists with other content: use a new requestId",
                row.message_id
            )));
        }
        let mut r = row.clone();
        r.state = MESSAGE_AWAITING.into();
        let stored = r.clone();
        let stale = r.created_at - MESSAGE_KEEP_SECS;
        self.db
            .write(async move |tx| {
                // Finished messages nobody looks at any more.
                tx.execute(
                    "DELETE FROM outbound_messages WHERE updated_at < ?
                     AND state IN ('sent', 'failed', 'declined', 'awaiting_approval')",
                    params![stale],
                )
                .await?;
                let id = tx.next_id("outbound_messages").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO outbound_messages (id, {MESSAGE_COLUMNS})
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        id,
                        r.message_id,
                        r.machine,
                        r.thread_id,
                        r.network,
                        r.recipient,
                        r.text,
                        r.state,
                        r.approval_id,
                        r.decided_by,
                        r.delivered_by,
                        r.room,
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
        Ok((stored, true))
    }

    /// Moves the message from its current state to `to` when the state
    /// machine allows it (`Conflict` otherwise), with `change` applied.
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
        let from = row.state_at(now).to_owned();
        if !may_follow(&from, to) {
            return Err(PrismError::Conflict(format!(
                "message {message_id} is {from}, so it can't become {to}"
            )));
        }
        change(&mut row)?;
        row.state = to.to_owned();
        row.updated_at = now;
        let r = row.clone();
        self.exec_one(
            "UPDATE outbound_messages SET state = ?, decided_by = ?, delivered_by = ?, room = ?,
             event_id = ?, error = ?, updated_at = ? WHERE message_id = ? AND state = ?",
            params![
                r.state,
                r.decided_by,
                r.delivered_by,
                r.room,
                r.event_id,
                r.error,
                r.updated_at,
                r.message_id,
                from
            ],
        )
        .await?;
        Ok(row)
    }

    /// The owner's decision, from the device that signed it.
    pub async fn decide_outbound_message(
        &self,
        message_id: &str,
        approved: bool,
        device: &str,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        let to = if approved {
            MESSAGE_APPROVED
        } else {
            MESSAGE_DECLINED
        };
        self.move_outbound_message(message_id, to, now, |r| {
            r.decided_by = device.to_owned();
            Ok(())
        })
        .await
    }

    /// Approved messages no device has claimed, oldest first, without those
    /// approved too long ago to still send ([`MESSAGE_DELIVERY_SECS`]).
    pub async fn deliverable_outbound_messages(
        &self,
        now: i64,
    ) -> Result<Vec<OutboundMessageRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {MESSAGE_COLUMNS} FROM outbound_messages
                     WHERE state = 'approved' AND updated_at >= ?
                     ORDER BY created_at ASC, id ASC"
                ),
                params![now - MESSAGE_DELIVERY_SECS],
            )
            .await
            .map_err(storage_err)?;
        let mut out = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            out.push(message_row(&r));
        }
        Ok(out)
    }

    /// `device` takes the approved message to send it; `Conflict` when it
    /// is not approved (any more).
    pub async fn claim_outbound_message(
        &self,
        message_id: &str,
        device: &str,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        self.move_outbound_message(message_id, MESSAGE_SENDING, now, |r| {
            r.delivered_by = device.to_owned();
            Ok(())
        })
        .await
    }

    /// How sending went, from the device that claimed it: `Ok((room,
    /// event_id))` or `Err(why)`.
    pub async fn finish_outbound_message(
        &self,
        message_id: &str,
        device: &str,
        outcome: Result<(String, String), String>,
        now: i64,
    ) -> Result<OutboundMessageRow, PrismError> {
        let to = if outcome.is_ok() {
            MESSAGE_SENT
        } else {
            MESSAGE_FAILED
        };
        self.move_outbound_message(message_id, to, now, |r| {
            if r.state == MESSAGE_SENDING && r.delivered_by != device {
                return Err(PrismError::Conflict(format!(
                    "{} is sending this message, not {device}",
                    r.delivered_by
                )));
            }
            r.delivered_by = device.to_owned();
            match outcome {
                Ok((room, event)) => {
                    r.room = room;
                    r.event_id = event;
                    r.error.clear();
                }
                Err(why) => r.error = why,
            }
            Ok(())
        })
        .await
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

    fn status(thread: &str, surface: &str, at: i64) -> AgentStatusRow {
        AgentStatusRow {
            thread_id: thread.into(),
            machine: "david-mm".into(),
            surface_json: surface.into(),
            updated_at: at,
        }
    }

    #[tokio::test]
    async fn a_status_is_replaced_cleared_and_old_ones_dropped() {
        let (_dir, c) = open().await;
        c.set_agent_status(&status("t-old", "{\"a\":0}", 10))
            .await
            .unwrap();
        c.set_agent_status(&status("t1", "{\"a\":1}", 100))
            .await
            .unwrap();
        c.set_agent_status(&status("t1", "{\"a\":2}", 200))
            .await
            .unwrap();
        let got = c.get_agent_status("t1").await.unwrap().unwrap();
        assert_eq!(got.surface_json, "{\"a\":2}");
        assert_eq!(got.updated_at, 200);

        // A write a week later drops the statuses nobody changed since.
        c.set_agent_status(&status("t2", "{}", 10 + AGENT_STATUS_KEEP_SECS + 1))
            .await
            .unwrap();
        assert!(c.get_agent_status("t-old").await.unwrap().is_none());

        assert!(c.clear_agent_status("t1").await.unwrap());
        assert!(!c.clear_agent_status("t1").await.unwrap());
        assert!(c.get_agent_status("t1").await.unwrap().is_none());

        let big = "x".repeat(AGENT_STATUS_MAX_BYTES + 1);
        assert!(matches!(
            c.set_agent_status(&status("t3", &big, 300)).await,
            Err(PrismError::InvalidInput(_))
        ));
    }

    fn message(id: &str, text: &str) -> OutboundMessageRow {
        OutboundMessageRow {
            message_id: id.into(),
            machine: "david-mm".into(),
            thread_id: "t1".into(),
            network: "matrix".into(),
            recipient: "Papa".into(),
            text: text.into(),
            approval_id: format!("message:{id}"),
            created_at: 100,
            updated_at: 100,
            expires_at: 100 + MESSAGE_APPROVAL_SECS,
            ..OutboundMessageRow::default()
        }
    }

    #[tokio::test]
    async fn a_message_goes_from_approval_to_sent_once() {
        let (_dir, c) = open().await;
        let (m, created) = c
            .create_outbound_message(&message("m1", "hi"))
            .await
            .unwrap();
        assert!(created);
        assert_eq!(m.state, MESSAGE_AWAITING);
        // A retry is the same message; other content under its ID is refused.
        let (_, again) = c
            .create_outbound_message(&message("m1", "hi"))
            .await
            .unwrap();
        assert!(!again);
        assert!(matches!(
            c.create_outbound_message(&message("m1", "other")).await,
            Err(PrismError::Conflict(_))
        ));

        // Not sendable before the owner approves it.
        assert!(
            c.deliverable_outbound_messages(150)
                .await
                .unwrap()
                .is_empty()
        );
        assert!(matches!(
            c.claim_outbound_message("m1", "david-pixel", 150).await,
            Err(PrismError::Conflict(_))
        ));

        c.decide_outbound_message("m1", true, "david-pixel", 200)
            .await
            .unwrap();
        // Decided once only.
        assert!(
            c.decide_outbound_message("m1", false, "david-pixel", 201)
                .await
                .is_err()
        );
        let ready = c.deliverable_outbound_messages(300).await.unwrap();
        assert_eq!(ready.len(), 1);
        assert_eq!(ready[0].decided_by, "david-pixel");

        c.claim_outbound_message("m1", "david-pixel", 300)
            .await
            .unwrap();
        assert!(
            c.deliverable_outbound_messages(300)
                .await
                .unwrap()
                .is_empty()
        );
        assert!(
            c.claim_outbound_message("m1", "other-phone", 301)
                .await
                .is_err()
        );
        assert!(
            c.finish_outbound_message("m1", "other-phone", Ok(("Papa".into(), "$e".into())), 302)
                .await
                .is_err()
        );
        let sent = c
            .finish_outbound_message(
                "m1",
                "david-pixel",
                Ok(("Papa (!r:example.org)".into(), "$e1".into())),
                303,
            )
            .await
            .unwrap();
        assert_eq!(sent.state, MESSAGE_SENT);
        assert_eq!(sent.event_id, "$e1");
        assert!(sent.finished_at(400));
        let stored = c.get_outbound_message("m1").await.unwrap().unwrap();
        assert_eq!(stored, sent);
    }

    #[tokio::test]
    async fn a_declined_or_expired_message_is_never_sent() {
        let (_dir, c) = open().await;
        c.create_outbound_message(&message("m2", "hi"))
            .await
            .unwrap();
        let declined = c
            .decide_outbound_message("m2", false, "david-pixel", 200)
            .await
            .unwrap();
        assert_eq!(declined.state, MESSAGE_DECLINED);
        assert!(
            c.claim_outbound_message("m2", "david-pixel", 201)
                .await
                .is_err()
        );

        c.create_outbound_message(&message("m3", "hi"))
            .await
            .unwrap();
        let late = 100 + MESSAGE_APPROVAL_SECS;
        let row = c.get_outbound_message("m3").await.unwrap().unwrap();
        assert_eq!(row.state_at(late), MESSAGE_EXPIRED);
        assert!(
            c.decide_outbound_message("m3", true, "david-pixel", late)
                .await
                .is_err()
        );
    }
}
