//! Compiled only as an example in the archived v17 workspace.
use rocky_prism::{enroll::load_identity, prism_schema};
use rocky_sdk::{Configuration, RoutineSealing, SqlValue};
use rusqlite::{Connection, params_from_iter, types::Value};
use std::{error::Error, path::Path};

type Result<T> = std::result::Result<T, Box<dyn Error>>;

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<_> = std::env::args().collect();
    let source = Path::new(&args[1]);
    let output = Path::new(&args[2]);
    let identity = load_identity(source)?.ok_or("missing replica identity")?;
    let db = Configuration::new(&args[1], &prism_schema()?)?
        .identity(identity)
        .routine_sealing(RoutineSealing::Manual)
        .open()
        .await?;
    let parent = output
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let file = tempfile::NamedTempFile::new_in(parent)?;
    let mut dest = Connection::open(file.path())?;
    let tx = dest.transaction()?;
    tx.execute_batch(include_str!("schema.sql"))?;
    tx.execute_batch("CREATE TABLE export_counts(name TEXT PRIMARY KEY, rows INTEGER NOT NULL)")?;
    let names = tx.prepare("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT IN ('local_metadata','export_counts') ORDER BY name")?.query_map([], |r| r.get::<_,String>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
    if names.len() != 56 {
        return Err("unexpected v17 table count".into());
    }
    let mut total = 0;
    for name in names {
        let columns = tx
            .prepare("SELECT name FROM pragma_table_info(?) ORDER BY cid")?
            .query_map([&name], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut rows = db.query(&format!("SELECT * FROM {name}"), vec![]).await?;
        if rows.columns().len() != columns.len()
            || !columns.iter().all(|c| rows.columns().contains(c))
        {
            return Err(format!("column mismatch in {name}").into());
        }
        let marks = vec!["?"; columns.len()].join(",");
        let mut insert = tx.prepare(&format!("INSERT INTO {name} VALUES ({marks})"))?;
        let mut count = 0i64;
        while let Some(row) = rows.next().await? {
            let mut values = Vec::with_capacity(columns.len());
            for column in &columns {
                values.push(match row.get::<SqlValue>(column)? {
                    SqlValue::Null => Value::Null,
                    SqlValue::Integer(n) => Value::Integer(n),
                    SqlValue::Real(n) => Value::Real(n.get()),
                    SqlValue::Text(s) => Value::Text(s),
                    SqlValue::Blob(b) => Value::Blob(b),
                });
            }
            insert.execute(params_from_iter(values))?;
            count += 1;
        }
        tx.execute("INSERT INTO export_counts VALUES (?,?)", (&name, count))?;
        total += count;
    }
    db.close().await?;
    tx.pragma_update(None, "user_version", 17)?;
    tx.commit()?;
    drop(dest);
    file.as_file().sync_all()?;
    file.persist_noclobber(output)?;
    std::fs::File::open(parent)?.sync_all()?;
    println!("Exported {total} rows across 56 tables");
    Ok(())
}
