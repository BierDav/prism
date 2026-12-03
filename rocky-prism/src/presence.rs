//! Whether the owner is at a Mac (`presence`), and the T3 threads the leader
//! may tell the phone about (`thread_finishes`).
//!
//! Each Mac writes its own `presence` row: when it changes (input after an
//! idle minute, the idle minute running out, the lid closing, sleep, the
//! screen locking) and every [`PRESENCE_HEARTBEAT_SECS`] while the owner is
//! there, with the time of the last keyboard or mouse input. A row not
//! refreshed for [`PRESENCE_FRESH_SECS`] counts as away: a Mac that slept or
//! lost its network before its last write synced.
//!
//! When a thread's turn ends, the leader asks [`finish_decision`]: away from
//! every Mac, the phone is told at once; at a Mac, the turn is held until
//! that Mac either sees input (the owner was there after it ended: nothing
//! to send) or goes away without any (sent then, retroactively).

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

/// How often a Mac refreshes its row while the owner is at it.
pub const PRESENCE_HEARTBEAT_SECS: i64 = 10 * 60;
/// A `presence` row older than this counts as away.
pub const PRESENCE_FRESH_SECS: i64 = 15 * 60;
/// Without keyboard or mouse input for this long, a Mac counts as away.
pub const PRESENCE_IDLE_SECS: i64 = 60;
/// A turn held for this long is sent whatever the Macs say: a Mac that
/// claims the owner is there without input for that long is wrong.
pub const THREAD_HOLD_MAX_SECS: i64 = 15 * 60;

/// A thread being watched (`thread_finishes.state`).
pub const THREAD_ACTIVE: &str = "active";
/// A turn ended while the owner was at a Mac; waiting for that Mac.
pub const THREAD_HELD: &str = "held";
/// The phone was told.
pub const THREAD_SENT: &str = "sent";
/// The owner was at a Mac after the turn ended: nothing sent.
pub const THREAD_SEEN: &str = "seen";
/// Nothing to tell: stopped by someone, old news, or gone.
pub const THREAD_SKIPPED: &str = "skipped";

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct PresenceRow {
    pub device: String,
    pub present: bool,
    pub reason: String,
    /// The Mac's last keyboard or mouse input, by its clock.
    pub last_input_at: i64,
    /// When `present` last changed.
    pub changed_at: i64,
    pub updated_at: i64,
}

impl PresenceRow {
    /// Present, and refreshed recently enough to believe it.
    pub fn present_at(&self, now: i64) -> bool {
        self.present && now - self.updated_at <= PRESENCE_FRESH_SECS
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct ThreadFinishRow {
    pub thread_id: String,
    pub environment_id: String,
    pub host: String,
    /// The T3 Prism reached the thread through, and its environment link.
    pub client: String,
    pub via: String,
    pub title: String,
    /// The turn the row is about: the running one while `active`, the one
    /// that ended otherwise.
    pub run_id: String,
    pub state: String,
    /// T3's status of the ended turn (`completed`, `failed`, …).
    pub status: String,
    /// The turn's final message.
    pub body: String,
    /// When the turn ended, by T3's clock.
    pub finished_at: i64,
    pub updated_at: i64,
}

/// What to do with a turn that ended at `finished_at`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FinishDecision {
    /// Tell the phone now.
    Send,
    /// The owner is at a Mac and hasn't touched it since: wait.
    Hold,
    /// The owner used a Mac after the turn ended: they have seen it.
    Seen,
}

/// Decides about a turn that ended at `finished_at`, from every Mac's
/// presence (`docs/worker.md`, "Finished threads").
pub fn finish_decision(finished_at: i64, presences: &[PresenceRow], now: i64) -> FinishDecision {
    if presences.iter().any(|p| p.last_input_at > finished_at) {
        return FinishDecision::Seen;
    }
    if now - finished_at < THREAD_HOLD_MAX_SECS && presences.iter().any(|p| p.present_at(now)) {
        return FinishDecision::Hold;
    }
    FinishDecision::Send
}

fn text(row: &Row, col: &str) -> String {
    row.get::<String>(col).unwrap_or_default()
}

fn int(row: &Row, col: &str) -> i64 {
    row.get::<i64>(col).unwrap_or(0)
}

fn finish_row(r: &Row) -> ThreadFinishRow {
    ThreadFinishRow {
        thread_id: text(r, "thread_id"),
        environment_id: text(r, "environment_id"),
        host: text(r, "host"),
        client: text(r, "client"),
        via: text(r, "via"),
        title: text(r, "title"),
        run_id: text(r, "run_id"),
        state: text(r, "state"),
        status: text(r, "status"),
        body: text(r, "body"),
        finished_at: int(r, "finished_at"),
        updated_at: int(r, "updated_at"),
    }
}

const FINISH_COLUMNS: &str = "thread_id, environment_id, host, client, via, title, run_id, state, status, body, finished_at, updated_at";

impl PrismClient {
    /// This Mac's presence (`PUT /v1/presence`). `changed_at` moves only
    /// when `present` does.
    pub async fn report_presence(
        &self,
        device: &str,
        present: bool,
        reason: &str,
        last_input_at: i64,
        now: i64,
    ) -> Result<(), PrismError> {
        let previous = self
            .list_presence()
            .await?
            .into_iter()
            .find(|p| p.device == device);
        if let Some(p) = &previous
            && p.present == present
            && p.reason == reason
            && now - p.updated_at < PRESENCE_HEARTBEAT_SECS
        {
            return Ok(());
        }
        let changed_at = match &previous {
            Some(p) if p.present == present => p.changed_at,
            _ => now,
        };
        let (device, reason) = (device.to_owned(), reason.to_owned());
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM presence WHERE device = ?",
                    params![device.clone()],
                )
                .await?;
                let id = tx.next_id("presence").await?;
                tx.execute(
                    "INSERT INTO presence (id, device, present, reason, last_input_at, changed_at, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?)",
                    params![
                        id,
                        device,
                        if present { 1_i64 } else { 0_i64 },
                        reason,
                        last_input_at,
                        changed_at,
                        now
                    ],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }

    /// Every Mac's presence, the newest row per device.
    pub async fn list_presence(&self) -> Result<Vec<PresenceRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                "SELECT device, present, reason, last_input_at, changed_at, updated_at FROM presence",
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_device: BTreeMap<String, PresenceRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = PresenceRow {
                device: text(&r, "device"),
                present: int(&r, "present") != 0,
                reason: text(&r, "reason"),
                last_input_at: int(&r, "last_input_at"),
                changed_at: int(&r, "changed_at"),
                updated_at: int(&r, "updated_at"),
            };
            match by_device.get(&row.device) {
                Some(have) if have.updated_at >= row.updated_at => {}
                _ => {
                    by_device.insert(row.device.clone(), row);
                }
            }
        }
        Ok(by_device.into_values().collect())
    }

    /// The latest metadata for a watched thread, including ended turns.
    pub async fn get_thread_finish(
        &self,
        thread_id: &str,
    ) -> Result<Option<ThreadFinishRow>, PrismError> {
        let mut rows = self.db.query(
            &format!("SELECT {FINISH_COLUMNS} FROM thread_finishes WHERE thread_id = ? ORDER BY updated_at DESC LIMIT 1"),
            params![thread_id.to_owned()],
        ).await.map_err(storage_err)?;
        Ok(rows
            .next()
            .await
            .map_err(storage_err)?
            .as_ref()
            .map(finish_row))
    }

    /// The watched threads, the newest row per thread; `states` empty: all.
    pub async fn list_thread_finishes(
        &self,
        states: &[&str],
    ) -> Result<Vec<ThreadFinishRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!("SELECT {FINISH_COLUMNS} FROM thread_finishes"),
                params![],
            )
            .await
            .map_err(storage_err)?;
        let mut by_thread: BTreeMap<String, ThreadFinishRow> = BTreeMap::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let row = finish_row(&r);
            match by_thread.get(&row.thread_id) {
                Some(have) if have.updated_at >= row.updated_at => {}
                _ => {
                    by_thread.insert(row.thread_id.clone(), row);
                }
            }
        }
        Ok(by_thread
            .into_values()
            .filter(|r| states.is_empty() || states.contains(&r.state.as_str()))
            .collect())
    }

    /// Replaces the thread's row.
    pub async fn save_thread_finish(&self, row: &ThreadFinishRow) -> Result<(), PrismError> {
        let _guard = self.alerts_lock.lock().await;
        let r = row.clone();
        self.db
            .write(async move |tx| save_thread_finish_tx(tx, &r).await)
            .await
            .map_err(storage_err)
    }

    /// Forgets threads that ended, or stopped changing, before `before`.
    pub async fn prune_thread_finishes(&self, before: i64) -> Result<(), PrismError> {
        let stale = self
            .list_thread_finishes(&[])
            .await?
            .into_iter()
            .any(|r| r.updated_at < before);
        if !stale {
            return Ok(());
        }
        let _guard = self.alerts_lock.lock().await;
        self.db
            .write(async move |tx| {
                tx.execute(
                    "DELETE FROM thread_finishes WHERE updated_at < ?",
                    params![before],
                )
                .await
            })
            .await
            .map(drop)
            .map_err(storage_err)
    }
}

/// Replaces the thread's row inside a transaction.
pub(crate) async fn save_thread_finish_tx(
    tx: &mut rocky_sdk::Transaction,
    r: &ThreadFinishRow,
) -> Result<(), rocky_sdk::Error> {
    let r = r.clone();
    tx.execute(
        "DELETE FROM thread_finishes WHERE thread_id = ?",
        params![r.thread_id.clone()],
    )
    .await?;
    let id = tx.next_id("thread_finishes").await?;
    tx.execute(
        &format!(
            "INSERT INTO thread_finishes (id, {FINISH_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        ),
        params![
            id,
            r.thread_id,
            r.environment_id,
            r.host,
            r.client,
            r.via,
            r.title,
            r.run_id,
            r.state,
            r.status,
            r.body,
            r.finished_at,
            r.updated_at
        ],
    )
    .await
    .map(drop)
}

#[cfg(test)]
mod tests {
    use super::*;

    const NOW: i64 = 1_800_000_000;

    fn mac(present: bool, last_input_at: i64, updated_at: i64) -> PresenceRow {
        PresenceRow {
            device: "david-mb".into(),
            present,
            reason: String::new(),
            last_input_at,
            changed_at: 0,
            updated_at,
        }
    }

    #[test]
    fn no_mac_or_an_away_one_sends_at_once() {
        assert_eq!(finish_decision(NOW, &[], NOW), FinishDecision::Send);
        let away = mac(false, NOW - 120, NOW - 60);
        assert_eq!(finish_decision(NOW, &[away], NOW), FinishDecision::Send);
    }

    #[test]
    fn a_present_mac_holds_until_input_or_idle() {
        // At the Mac, last input before the end: hold.
        let present = mac(true, NOW - 10, NOW - 5);
        assert_eq!(
            finish_decision(NOW, &[present], NOW + 20),
            FinishDecision::Hold
        );
        // Input after the end: seen.
        let touched = mac(true, NOW + 15, NOW + 30);
        assert_eq!(
            finish_decision(NOW, &[touched], NOW + 30),
            FinishDecision::Seen
        );
        // The idle minute ran out without input: retroactively sent.
        let idle = mac(false, NOW - 10, NOW + 50);
        assert_eq!(
            finish_decision(NOW, &[idle], NOW + 52),
            FinishDecision::Send
        );
    }

    #[test]
    fn a_silent_mac_counts_as_away_and_holds_end() {
        // Present, but no heartbeat for longer than PRESENCE_FRESH_SECS.
        let silent = mac(true, NOW - 10, NOW - 5);
        assert_eq!(
            finish_decision(
                NOW,
                std::slice::from_ref(&silent),
                NOW - 5 + PRESENCE_FRESH_SECS + 1
            ),
            FinishDecision::Send
        );
        // Fresh, but held for too long.
        let fresh = mac(true, NOW - 10, NOW + THREAD_HOLD_MAX_SECS);
        assert_eq!(
            finish_decision(NOW, &[fresh], NOW + THREAD_HOLD_MAX_SECS),
            FinishDecision::Send
        );
    }

    #[test]
    fn any_mac_counts() {
        let away = mac(false, NOW - 300, NOW - 200);
        let mut other = mac(true, NOW - 5, NOW);
        other.device = "david-mm".into();
        assert_eq!(
            finish_decision(NOW, &[away.clone(), other.clone()], NOW + 10),
            FinishDecision::Hold
        );
        other.last_input_at = NOW + 8;
        assert_eq!(
            finish_decision(NOW, &[away, other], NOW + 10),
            FinishDecision::Seen
        );
    }
}
