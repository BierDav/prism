//! The assistant's chats were three tables here. They live on the phone now,
//! with a copy in ClickHouse (docs/chats.md), and the leader deletes what is
//! left of them. The tables stay defined, so live replicas still open.

use crate::client::{PrismClient, storage_err};
use crate::types::PrismError;
use rocky_sdk::{SqlValue, params};

const TABLES: [&str; 3] = [
    "assistant_entries",
    "assistant_history",
    "assistant_conversations",
];
/// Rows per transaction, so that its intent stays well below Rocky's 128 KiB.
const BATCH: usize = 200;

/// The longest chat ID, in bytes.
const MAX_ID_BYTES: usize = 100;

/// A chat's ID: letters, digits and `-_.:`, at most [`MAX_ID_BYTES`].
pub fn is_valid_conversation_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= MAX_ID_BYTES
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_.:".contains(&b))
}

impl PrismClient {
    /// Deletes every chat left in Rocky; how many rows there were.
    pub async fn forget_assistant_conversations(&self) -> Result<usize, PrismError> {
        let mut gone = 0;
        for table in TABLES {
            loop {
                let mut rows = self
                    .db
                    .query(
                        &format!("SELECT id FROM {table} ORDER BY id ASC LIMIT {BATCH}"),
                        params![],
                    )
                    .await
                    .map_err(storage_err)?;
                let mut ids = Vec::new();
                while let Some(r) = rows.next().await.map_err(storage_err)? {
                    ids.push(r.get::<SqlValue>("id").map_err(storage_err)?);
                }
                drop(rows);
                if ids.is_empty() {
                    break;
                }
                gone += ids.len();
                let marks = vec!["?"; ids.len()].join(", ");
                let sql = format!("DELETE FROM {table} WHERE id IN ({marks})");
                self.db
                    .write(async move |tx| tx.execute(&sql, ids).await)
                    .await
                    .map_err(storage_err)?;
            }
        }
        Ok(gone)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn every_row_of_every_chat_goes_and_nothing_else() {
        let dir = tempfile::tempdir().expect("tempdir");
        let path = dir.path().join("db").display().to_string();
        let client = PrismClient::open_or_create(path, None).await.expect("open");
        client.set_setting("kept", "1", 1).await.expect("setting");
        client
            .db
            .write(async move |tx| {
                // More than one batch.
                for n in 0..(BATCH as i64 + 5) {
                    let id = tx.next_id("assistant_entries").await?;
                    tx.execute(
                        "INSERT INTO assistant_entries (id, conversation_id, position, revision, entry_id, body) \
                         VALUES (?, 'c', ?, 1, 'e', '{}')",
                        params![id, n],
                    )
                    .await?;
                }
                Ok::<_, PrismError>(())
            })
            .await
            .expect("entries");
        client
            .db
            .write(async move |tx| {
                let id = tx.next_id("assistant_conversations").await?;
                tx.execute(
                    "INSERT INTO assistant_conversations (id, conversation_id, device, created_at, updated_at) \
                     VALUES (?, 'c', 'demo-pixel', 1, 1)",
                    params![id],
                )
                .await?;
                Ok::<_, PrismError>(())
            })
            .await
            .expect("chat");
        assert_eq!(
            client.forget_assistant_conversations().await.expect("gone"),
            BATCH + 6
        );
        assert_eq!(
            client.forget_assistant_conversations().await.expect("none"),
            0
        );
        assert_eq!(
            client.get_setting("kept").await.expect("get").as_deref(),
            Some("1")
        );
    }
}
