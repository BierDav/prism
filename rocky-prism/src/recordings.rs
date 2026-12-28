//! The owner's recordings (docs/recordings.md): one row for each dictation or
//! piece of a Live conversation, saying where its audio is. The audio and what
//! was said are in the bucket (worker/src/recordings.rs), never here: every row
//! replicates to every device, and its history stays for a while.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{Row, params};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecordingRow {
    pub recording_id: String,
    /// `dictation` or `live`.
    pub kind: String,
    /// The device that recorded it.
    pub device: String,
    /// The chat it belongs to, when it has one.
    pub conversation_id: String,
    pub started_ms: i64,
    pub duration_ms: i64,
    /// The audio in the bucket: `s3://<bucket>/<key>`. What was said is next to
    /// it, with `.json` instead of `.ogg`.
    pub object: String,
    pub bytes: i64,
}

const COLUMNS: &str =
    "recording_id, kind, device, conversation_id, started_ms, duration_ms, object, bytes";

fn row(r: &Row) -> RecordingRow {
    let text = |col: &str| r.get::<String>(col).unwrap_or_default();
    let number = |col: &str| r.get::<i64>(col).unwrap_or_default();
    RecordingRow {
        recording_id: text("recording_id"),
        kind: text("kind"),
        device: text("device"),
        conversation_id: text("conversation_id"),
        started_ms: number("started_ms"),
        duration_ms: number("duration_ms"),
        object: text("object"),
        bytes: number("bytes"),
    }
}

impl PrismClient {
    /// Adds the recording's row, once: whether it was new.
    pub async fn add_recording(&self, recording: &RecordingRow) -> Result<bool, PrismError> {
        if recording.recording_id.is_empty() || recording.object.is_empty() {
            return Err(PrismError::InvalidInput(
                "a recording needs an ID and an object".into(),
            ));
        }
        let _guard = self.alerts_lock.lock().await;
        let mut have = self
            .db
            .query(
                "SELECT id FROM recordings WHERE recording_id = ? LIMIT 1",
                params![recording.recording_id.clone()],
            )
            .await
            .map_err(storage_err)?;
        if have.next().await.map_err(storage_err)?.is_some() {
            return Ok(false);
        }
        let r = recording.clone();
        self.db
            .write(async move |tx| {
                let id = tx.next_id("recordings").await?;
                tx.execute(
                    &format!(
                        "INSERT INTO recordings (id, {COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    ),
                    params![
                        id,
                        r.recording_id,
                        r.kind,
                        r.device,
                        r.conversation_id,
                        r.started_ms,
                        r.duration_ms,
                        r.object,
                        r.bytes
                    ],
                )
                .await
            })
            .await
            .map_err(storage_err)?;
        Ok(true)
    }

    /// The recordings that began in `from_ms..to_ms`, the oldest first, at most `limit`.
    pub async fn recordings(
        &self,
        from_ms: i64,
        to_ms: i64,
        limit: i64,
    ) -> Result<Vec<RecordingRow>, PrismError> {
        let mut rows = self
            .db
            .query(
                &format!(
                    "SELECT {COLUMNS} FROM recordings WHERE started_ms >= ? AND started_ms < ?
                     ORDER BY started_ms, recording_id, id LIMIT ?"
                ),
                params![from_ms, to_ms, limit],
            )
            .await
            .map_err(storage_err)?;
        let mut out: Vec<RecordingRow> = Vec::new();
        while let Some(r) = rows.next().await.map_err(storage_err)? {
            let next = row(&r);
            // Two servers may each have added it before they synced.
            if out.last().map(|l| &l.recording_id) != Some(&next.recording_id) {
                out.push(next);
            }
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn a_recording_is_added_once_and_found_by_time() {
        let dir = tempfile::tempdir().expect("tempdir");
        let c = PrismClient::open_or_create(dir.path().display().to_string(), None)
            .await
            .expect("open_or_create");
        let at = |id: &str, started_ms| RecordingRow {
            recording_id: id.into(),
            kind: "dictation".into(),
            device: "phone".into(),
            conversation_id: "chat".into(),
            started_ms,
            duration_ms: 1500,
            object: format!("s3://b/phone/{id}.ogg"),
            bytes: 6000,
        };
        assert!(c.add_recording(&at("b", 200)).await.unwrap());
        assert!(c.add_recording(&at("a", 100)).await.unwrap());
        assert!(!c.add_recording(&at("a", 100)).await.unwrap());
        assert_eq!(
            c.recordings(0, 300, 10).await.unwrap(),
            [at("a", 100), at("b", 200)]
        );
        assert_eq!(c.recordings(101, 200, 10).await.unwrap(), []);
        assert!(c.add_recording(&at("", 1)).await.is_err());
    }
}
