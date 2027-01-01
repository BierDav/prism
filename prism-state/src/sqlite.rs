//! SQLite belongs to one installation. Run each transaction on a blocking
//! thread, release its connection before returning rows, and notify local
//! observers only after COMMIT.
use crate::PrismError;
use rusqlite::{Connection, params_from_iter, types::FromSql};
pub(crate) use rusqlite::{Error, types::Value as SqlValue};
use std::{
    collections::BTreeSet,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::broadcast;

pub(crate) trait IntoSqlValue {
    fn into_sql(self) -> SqlValue;
}

impl IntoSqlValue for SqlValue {
    fn into_sql(self) -> SqlValue {
        self
    }
}
impl IntoSqlValue for &SqlValue {
    fn into_sql(self) -> SqlValue {
        self.clone()
    }
}
impl IntoSqlValue for &str {
    fn into_sql(self) -> SqlValue {
        SqlValue::Text(self.to_owned())
    }
}
impl IntoSqlValue for &&str {
    fn into_sql(self) -> SqlValue {
        SqlValue::Text((*self).to_owned())
    }
}
impl IntoSqlValue for String {
    fn into_sql(self) -> SqlValue {
        SqlValue::Text(self)
    }
}
impl IntoSqlValue for &String {
    fn into_sql(self) -> SqlValue {
        SqlValue::Text(self.clone())
    }
}
impl IntoSqlValue for i64 {
    fn into_sql(self) -> SqlValue {
        SqlValue::Integer(self)
    }
}
impl IntoSqlValue for &i64 {
    fn into_sql(self) -> SqlValue {
        SqlValue::Integer(*self)
    }
}
impl IntoSqlValue for i32 {
    fn into_sql(self) -> SqlValue {
        SqlValue::Integer(i64::from(self))
    }
}
impl IntoSqlValue for u32 {
    fn into_sql(self) -> SqlValue {
        SqlValue::Integer(i64::from(self))
    }
}
impl IntoSqlValue for bool {
    fn into_sql(self) -> SqlValue {
        SqlValue::Integer(i64::from(self))
    }
}
impl IntoSqlValue for f64 {
    fn into_sql(self) -> SqlValue {
        SqlValue::Real(self)
    }
}
impl IntoSqlValue for Vec<u8> {
    fn into_sql(self) -> SqlValue {
        SqlValue::Blob(self)
    }
}
impl IntoSqlValue for &[u8] {
    fn into_sql(self) -> SqlValue {
        SqlValue::Blob(self.to_vec())
    }
}
impl IntoSqlValue for &Vec<u8> {
    fn into_sql(self) -> SqlValue {
        SqlValue::Blob(self.clone())
    }
}
impl<T: IntoSqlValue> IntoSqlValue for Option<T> {
    fn into_sql(self) -> SqlValue {
        match self {
            Some(v) => v.into_sql(),
            None => SqlValue::Null,
        }
    }
}
impl<T: Clone + IntoSqlValue> IntoSqlValue for &Option<T> {
    fn into_sql(self) -> SqlValue {
        match self {
            Some(v) => v.clone().into_sql(),
            None => SqlValue::Null,
        }
    }
}

macro_rules! params {
    ($($value:expr),* $(,)?) => {vec![$(crate::sqlite::IntoSqlValue::into_sql($value)),*]};
}
pub(crate) use params;

pub(crate) struct Row {
    names: Arc<Vec<String>>,
    values: Vec<SqlValue>,
}
impl Row {
    pub fn get<T: FromSql>(&self, name: &str) -> rusqlite::Result<T> {
        let i = self
            .names
            .iter()
            .position(|n| n == name)
            .ok_or_else(|| Error::InvalidColumnName(name.into()))?;
        let value = rusqlite::types::ValueRef::from(&self.values[i]);
        T::column_result(value)
            .map_err(|e| Error::FromSqlConversionFailure(i, value.data_type(), Box::new(e)))
    }
}
pub(crate) struct Rows(std::vec::IntoIter<Row>);
impl Rows {
    pub fn next(&mut self) -> rusqlite::Result<Option<Row>> {
        Ok(self.0.next())
    }
}
fn read(conn: &Connection, sql: &str, args: Vec<SqlValue>) -> rusqlite::Result<Rows> {
    let mut stmt = conn.prepare_cached(sql)?;
    let names = Arc::new(
        stmt.column_names()
            .into_iter()
            .map(str::to_owned)
            .collect::<Vec<_>>(),
    );
    let rows = stmt
        .query_map(params_from_iter(args), |row| {
            let values = (0..names.len())
                .map(|i| row.get(i))
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(Row {
                names: names.clone(),
                values,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Rows(rows.into_iter()))
}
pub(crate) struct Transaction<'a>(rusqlite::Transaction<'a>);
impl Transaction<'_> {
    pub fn query(&self, sql: &str, args: Vec<SqlValue>) -> rusqlite::Result<Rows> {
        read(&self.0, sql, args)
    }
    pub fn execute(&self, sql: &str, args: Vec<SqlValue>) -> rusqlite::Result<u64> {
        self.0
            .prepare_cached(sql)?
            .execute(params_from_iter(args))
            .map(|n| n as u64)
    }
    pub fn next_id(&self, _table: &str) -> rusqlite::Result<Vec<u8>> {
        self.0.query_row("SELECT randomblob(16)", [], |r| r.get(0))
    }
}
#[derive(Clone)]
pub struct Change {
    pub tables: Vec<String>,
}
pub struct TableEvents {
    tables: Option<Vec<String>>,
    rx: broadcast::Receiver<Change>,
}
impl TableEvents {
    pub async fn next(&mut self) -> Result<Change, PrismError> {
        loop {
            match self.rx.recv().await {
                Ok(change)
                    if self.tables.as_ref().is_none_or(|t| {
                        t.is_empty() || change.tables.iter().any(|name| t.contains(name))
                    }) =>
                {
                    return Ok(change);
                }
                Ok(_) => continue,
                Err(broadcast::error::RecvError::Lagged(_)) => {
                    return Ok(Change {
                        tables: self.tables.clone().unwrap_or_default(),
                    });
                }
                Err(_) => return Err(PrismError::Storage("Database closed".into())),
            }
        }
    }
}
struct State {
    conn: Connection,
    notify: broadcast::Sender<Change>,
    touched: Arc<Mutex<BTreeSet<String>>>,
}
pub(crate) struct Database(Arc<Mutex<Option<State>>>);
impl Database {
    pub async fn open(directory: String, timeout: Option<Duration>) -> Result<Self, PrismError> {
        tokio::task::spawn_blocking(move ||{
            let path=PathBuf::from(directory);
            std::fs::create_dir_all(&path).map_err(crate::client::storage_err)?;
            let file=path.join("prism.sqlite3");
            #[cfg(unix)] {
                use std::os::unix::fs::OpenOptionsExt;
                std::fs::OpenOptions::new().create(true).truncate(false).mode(0o600).write(true).open(&file).map_err(crate::client::storage_err)?;
            }
            let mut conn=Connection::open(file)?;
            conn.busy_timeout(timeout.unwrap_or(Duration::from_secs(5)))?;
            conn.execute_batch("PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON; PRAGMA trusted_schema=OFF;")?;
            let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?;
            let version:u32=tx.pragma_query_value(None,"user_version",|r|r.get(0))?;
            if version>crate::SCHEMA_VERSION {return Err(PrismError::SchemaMismatch(format!("Unsupported local schema {version}")))}
            tx.execute_batch(include_str!("schema.sql"))?;
            tx.pragma_update(None,"user_version",crate::SCHEMA_VERSION)?;
            tx.commit()?;
            let touched=Arc::new(Mutex::new(BTreeSet::new()));
            let names=Arc::clone(&touched);
            let _ = conn.update_hook(Some(move |_:rusqlite::hooks::Action,_:&str,table:&str,_:i64|{
                names.lock().unwrap().insert(table.to_owned());
            }));
            Ok(Self(Arc::new(Mutex::new(Some(State{conn,notify:broadcast::channel(128).0,touched})))))
        }).await.map_err(crate::client::storage_err)?
    }
    async fn run<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut State) -> rusqlite::Result<T> + Send + 'static,
    ) -> Result<T, PrismError> {
        let db = self.0.clone();
        tokio::task::spawn_blocking(move || {
            let mut guard = db
                .lock()
                .map_err(|_| PrismError::Storage("Database task failed".into()))?;
            let state = guard
                .as_mut()
                .ok_or_else(|| PrismError::Storage("Database closed".into()))?;
            f(state).map_err(PrismError::from)
        })
        .await
        .map_err(crate::client::storage_err)?
    }
    pub async fn query(&self, sql: &str, args: Vec<SqlValue>) -> Result<Rows, PrismError> {
        let sql = sql.to_owned();
        self.run(move |s| read(&s.conn, &sql, args)).await
    }
    pub async fn write<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Transaction<'_>) -> rusqlite::Result<T> + Send + 'static,
    ) -> Result<T, PrismError> {
        self.run(move |s| {
            s.touched.lock().unwrap().clear();
            let mut tx = Transaction(
                s.conn
                    .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)?,
            );
            let result = f(&mut tx)?;
            tx.0.commit()?;
            let touched = std::mem::take(&mut *s.touched.lock().unwrap());
            if !touched.is_empty() {
                let _ = s.notify.send(Change {
                    tables: touched.into_iter().collect(),
                });
            }
            Ok(result)
        })
        .await
    }
    pub async fn close(&self) {
        let db = self.0.clone();
        let _ = tokio::task::spawn_blocking(move || {
            db.lock().unwrap().take();
        })
        .await;
    }
    pub async fn observe(&self, tables: Option<Vec<String>>) -> Result<TableEvents, PrismError> {
        self.run(move |s| {
            Ok(TableEvents {
                rx: s.notify.subscribe(),
                tables,
            })
        })
        .await
    }
}
