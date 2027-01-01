use crate::{
    PrismError,
    sqlite::{Database, SqlValue, TableEvents},
};
use std::sync::Arc;

pub struct PrismClient {
    pub(crate) db: Arc<Database>,
    pub(crate) alerts_lock: tokio::sync::Mutex<()>,
    pub(crate) events_lock: tokio::sync::Mutex<()>,
    pub(crate) memories_lock: tokio::sync::Mutex<()>,
    pub(crate) liveness: std::sync::Mutex<crate::hosts::HostLiveness>,
    pub(crate) launching: std::sync::Mutex<std::collections::BTreeSet<String>>,
}

impl PrismClient {
    pub async fn open_or_create(
        directory: String,
        busy_timeout: Option<std::time::Duration>,
    ) -> Result<Self, PrismError> {
        let db = Database::open(directory, busy_timeout).await?;
        Ok(Self {
            db: Arc::new(db),
            alerts_lock: Default::default(),
            events_lock: Default::default(),
            memories_lock: Default::default(),
            liveness: Default::default(),
            launching: Default::default(),
        })
    }
    pub async fn close(&self) -> Result<(), PrismError> {
        self.db.close().await;
        Ok(())
    }
    pub async fn refuse_storage(&self) -> Result<(), PrismError> {
        self.close().await
    }
    pub async fn observe(&self, tables: Option<Vec<String>>) -> Result<TableEvents, PrismError> {
        self.db.observe(tables).await
    }
    pub async fn ping(&self) -> Result<(), PrismError> {
        self.db.query("SELECT 1", vec![]).await?;
        Ok(())
    }
    pub async fn node(&self) -> Result<String, PrismError> {
        self.db
            .query(
                "SELECT value FROM local_metadata WHERE key='instance'",
                vec![],
            )
            .await?
            .next()?
            .ok_or(PrismError::NotFound)?
            .get("value")
            .map_err(storage_err)
    }
    pub async fn import_complete(&self) -> Result<bool, PrismError> {
        Ok(self
            .db
            .query(
                "SELECT 1 FROM local_metadata WHERE key='imported' AND value='1'",
                vec![],
            )
            .await?
            .next()?
            .is_some())
    }
    pub async fn mark_import_complete(&self) -> Result<(), PrismError> {
        self.db
            .write(|tx| {
                tx.execute(
                    "INSERT OR REPLACE INTO local_metadata(key, value) VALUES ('imported', '1')",
                    vec![],
                )?;
                Ok(())
            })
            .await
    }
}
pub(crate) fn storage_err<E: std::fmt::Display + 'static>(err: E) -> PrismError {
    if let Some(e) = (&err as &dyn std::any::Any).downcast_ref::<rusqlite::Error>()
        && matches!(
            e.sqlite_error_code(),
            Some(rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked)
        )
    {
        return PrismError::Unavailable(e.to_string());
    }
    PrismError::Storage(err.to_string())
}
const RETRY_UNAVAILABLE_FOR: std::time::Duration = std::time::Duration::from_secs(8);

/// Runs `write` again while it fails with `PrismError::Unavailable`, backing
/// off from 100 ms to 2 s, for up to `RETRY_UNAVAILABLE_FOR`. Each attempt must
/// be a whole transaction.
pub async fn retry_unavailable<T, F, Fut>(mut write: F) -> Result<T, PrismError>
where
    F: FnMut() -> Fut,
    Fut: std::future::Future<Output = Result<T, PrismError>>,
{
    let started = std::time::Instant::now();
    let mut delay = std::time::Duration::from_millis(100);
    loop {
        match write().await {
            Err(PrismError::Unavailable(_))
                if started.elapsed() + delay < RETRY_UNAVAILABLE_FOR =>
            {
                tokio::time::sleep(delay).await;
                delay = (delay * 2).min(std::time::Duration::from_secs(2));
            }
            other => return other,
        }
    }
}

/// Returns the bytes of a row id, for deterministic tie-breaks.
pub(crate) fn id_bytes(v: &SqlValue) -> Vec<u8> {
    match v {
        SqlValue::Blob(b) => b.clone(),
        SqlValue::Text(t) => t.as_bytes().to_vec(),
        _ => Vec::new(),
    }
}

/// Formats row id bytes as lowercase hex, as `RowIdentity` displays itself.
pub(crate) fn hex_string(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}
