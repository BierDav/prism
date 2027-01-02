//! Offline import of a complete Prism v17 export. The source is always read-only.
use rusqlite::{Connection, OpenFlags, TransactionBehavior, params_from_iter, types::Value};
use std::{error::Error, fs, path::Path};

type Result<T> = std::result::Result<T, Box<dyn Error>>;

fn tables(db: &Connection) -> Result<Vec<String>> {
    Ok(db.prepare("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT IN ('local_metadata','export_counts') ORDER BY name")?
        .query_map([], |r| r.get(0))?.collect::<rusqlite::Result<_>>()?)
}

fn import(source: &Path, directory: &Path) -> Result<i64> {
    let mut input = Connection::open_with_flags(source, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
    input.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA query_only=ON;")?;
    let snapshot = input.transaction()?;
    let version: u32 = snapshot.pragma_query_value(None, "user_version", |row| row.get(0))?;
    if version != 17
        || snapshot.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))? != "ok"
    {
        return Err("expected an intact Prism v17 export".into());
    }
    let expected = Connection::open_in_memory()?;
    expected.execute_batch(include_str!("../schema.sql"))?;
    let names = tables(&expected)?;
    if names.len() != 56
        || names != tables(&snapshot)?
        || snapshot.query_row("SELECT count(*) FROM export_counts", [], |r| {
            r.get::<_, i64>(0)
        })? != names.len() as i64
    {
        return Err("incomplete v17 table manifest".into());
    }
    let mut dir = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        dir.mode(0o700);
    }
    dir.recursive(true).create(directory)?;
    let path = directory.join("prism.sqlite3");
    let mut file = fs::OpenOptions::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        file.mode(0o600);
    }
    file.write(true).create(true).truncate(false).open(&path)?;
    let mut db = Connection::open(&path)?;
    db.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA synchronous=FULL;")?;
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let current: u32 = tx.pragma_query_value(None, "user_version", |r| r.get(0))?;
    if current != 0 && current != prism_state::SCHEMA_VERSION {
        return Err("unsupported destination version".into());
    }
    tx.execute_batch(include_str!("../schema.sql"))?;
    if tables(&tx)? != names
        || tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM local_metadata WHERE key='imported')",
            [],
            |r| r.get::<_, bool>(0),
        )?
    {
        return Err("destination has already been imported or has an unexpected schema".into());
    }
    let mut total = 0i64;
    for name in names {
        // Identifiers come exclusively from the compiled-in schema.
        let sql = format!("SELECT * FROM {name}");
        let mut read = snapshot.prepare(&sql)?;
        let schema = expected.prepare(&sql)?;
        if read.column_names().ne(schema.column_names())
            || tx.prepare(&sql)?.column_names().ne(schema.column_names())
        {
            return Err(format!("column mismatch in {name}").into());
        }
        let count_sql = format!("SELECT count(*) FROM {name}");
        if tx.query_row(&count_sql, [], |r| r.get::<_, i64>(0))? != 0 {
            return Err(format!("destination contains {name} data").into());
        }
        let declared: i64 = snapshot.query_row(
            "SELECT rows FROM export_counts WHERE name=?",
            [&name],
            |r| r.get(0),
        )?;
        let width = read.column_count();
        let marks = vec!["?"; width].join(",");
        let mut insert = tx.prepare(&format!("INSERT INTO {name} VALUES ({marks})"))?;
        let mut verify = tx.prepare(&format!("SELECT * FROM {name} WHERE id=?"))?;
        let mut rows = read.query([])?;
        let mut copied = 0i64;
        while let Some(row) = rows.next()? {
            let values = (0..width)
                .map(|i| row.get::<_, Value>(i))
                .collect::<rusqlite::Result<Vec<_>>>()?;
            if !matches!(&values[0], Value::Blob(id) if id.len()==40) {
                return Err(format!("invalid v17 row ID in {name}").into());
            }
            insert.execute(params_from_iter(&values))?;
            let same = verify.query_row([&values[0]], |stored| {
                for (i, value) in values.iter().enumerate() {
                    if stored.get::<_, Value>(i)? != *value {
                        return Ok(false);
                    }
                }
                Ok(true)
            })?;
            if !same {
                return Err(format!("value mismatch in {name}").into());
            }
            copied += 1;
        }
        if copied != declared || tx.query_row(&count_sql, [], |r| r.get::<_, i64>(0))? != declared {
            return Err(format!("count mismatch in {name}").into());
        }
        total += copied;
    }
    if total == 0 {
        return Err("refusing an empty export".into());
    }
    tx.pragma_update(None, "user_version", prism_state::SCHEMA_VERSION)?;
    tx.execute(
        "INSERT INTO local_metadata(key,value) VALUES ('imported','1')",
        [],
    )?;
    tx.commit()?;
    Ok(total)
}

fn main() -> Result<()> {
    let args: Vec<_> = std::env::args_os().collect();
    if args.len() != 3 {
        return Err("usage: prism-state-import EXPORTED_FILE LOCAL_DIRECTORY".into());
    }
    let total = import(Path::new(&args[1]), Path::new(&args[2]))?;
    println!("Verified and imported {total} rows across 56 tables");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(path: &Path) -> Result<Connection> {
        let db = Connection::open(path)?;
        db.execute_batch(include_str!("../schema.sql"))?;
        db.execute_batch("PRAGMA user_version=17;
            CREATE TABLE export_counts(name TEXT PRIMARY KEY, rows INTEGER NOT NULL);
            INSERT INTO agent_requests(id,request_id,task,request_text,requested_by,requested_at,claimed_by,claimed_at,done_at,thread_id)
                VALUES (randomblob(40),'request-1','launch','test','phone',10,'mac',11,12,'thread-1');
            INSERT INTO subscription_actions(id,action_id,subscription_id,action_key,kind,revision,state,approved_by,claimed_by,created_at,updated_at)
                VALUES (randomblob(40),'action-1','sub-1','key','send','rev-1','claimed','phone','mac',11,12);
            INSERT INTO pushes VALUES(randomblob(40),'delivery-1',13);
            INSERT INTO t3_sessions(id,machine,origin,token,environment_id,paired_at) VALUES(randomblob(40),'mac','local','fixture','env-1',14);")?;
        for name in tables(&db)? {
            db.execute(
                &format!("INSERT INTO export_counts SELECT ?,count(*) FROM {name}"),
                [&name],
            )?;
        }
        Ok(db)
    }

    #[test]
    fn preserves_every_column_and_refuses_replay() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let source = tmp.path().join("export.sqlite");
        let target = tmp.path().join("local");
        let original = fixture(&source)?;
        assert_eq!(import(&source, &target)?, 4);
        let db = Connection::open(target.join("prism.sqlite3"))?;
        for name in [
            "agent_requests",
            "subscription_actions",
            "pushes",
            "t3_sessions",
        ] {
            let read = |conn: &Connection| {
                conn.query_row(&format!("SELECT * FROM {name}"), [], |r| {
                    (0..r.as_ref().column_count())
                        .map(|i| r.get::<_, Value>(i))
                        .collect::<rusqlite::Result<Vec<_>>>()
                })
            };
            assert_eq!(read(&original)?, read(&db)?);
        }
        assert_eq!(
            db.query_row(
                "SELECT value FROM local_metadata WHERE key='imported'",
                [],
                |r| r.get::<_, String>(0)
            )?,
            "1"
        );
        assert!(import(&source, &target).is_err());
        Ok(())
    }

    #[test]
    fn late_count_failure_rolls_back_every_row_and_marker() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let source = tmp.path().join("export.sqlite");
        let target = tmp.path().join("local");
        let original = fixture(&source)?;
        original.execute(
            "UPDATE export_counts SET rows=2 WHERE name='t3_sessions'",
            [],
        )?;
        fs::create_dir(&target)?;
        let db = Connection::open(target.join("prism.sqlite3"))?;
        db.execute_batch(include_str!("../schema.sql"))?;
        assert!(
            import(&source, &target)
                .unwrap_err()
                .to_string()
                .contains("count mismatch")
        );
        for name in tables(&db)? {
            assert_eq!(
                db.query_row(&format!("SELECT count(*) FROM {name}"), [], |r| r
                    .get::<_, i64>(0))?,
                0
            );
        }
        assert_eq!(
            db.query_row(
                "SELECT count(*) FROM local_metadata WHERE key='imported'",
                [],
                |r| r.get::<_, i64>(0)
            )?,
            0
        );
        original.execute(
            "UPDATE export_counts SET rows=1 WHERE name='t3_sessions'",
            [],
        )?;
        assert_eq!(import(&source, &target)?, 4);
        Ok(())
    }

    #[test]
    fn rejects_incomplete_exports_and_existing_data() -> Result<()> {
        let tmp = tempfile::tempdir()?;
        let source = tmp.path().join("export.sqlite");
        let target = tmp.path().join("local");
        let original = fixture(&source)?;
        fs::create_dir(&target)?;
        let db = Connection::open(target.join("prism.sqlite3"))?;
        db.execute_batch(include_str!("../schema.sql"))?;
        db.execute(
            "INSERT INTO settings VALUES(randomblob(16),'existing','keep',1)",
            [],
        )?;
        assert!(
            import(&source, &target)
                .unwrap_err()
                .to_string()
                .contains("destination contains")
        );
        assert_eq!(
            db.query_row("SELECT value FROM settings", [], |r| r.get::<_, String>(0))?,
            "keep"
        );
        original.execute("DELETE FROM export_counts WHERE name='settings'", [])?;
        assert!(
            import(&source, &target)
                .unwrap_err()
                .to_string()
                .contains("manifest")
        );
        Ok(())
    }
}
