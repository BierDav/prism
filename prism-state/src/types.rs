#[derive(Debug, thiserror::Error)]
pub enum PrismError {
    #[error("{0}")]
    InvalidInput(String),
    #[error("{0}")]
    Conflict(String),
    #[error("not found")]
    NotFound,
    #[error("storage error: {0}")]
    Storage(String),
    #[error("storage error: {0}")]
    SchemaMismatch(String),
    #[error("storage busy: {0}")]
    Unavailable(String),
}
impl From<rusqlite::Error> for PrismError {
    fn from(error: rusqlite::Error) -> Self {
        match error.sqlite_error_code() {
            Some(rusqlite::ErrorCode::DatabaseBusy | rusqlite::ErrorCode::DatabaseLocked) => {
                Self::Unavailable(error.to_string())
            }
            _ => Self::Storage(error.to_string()),
        }
    }
}
