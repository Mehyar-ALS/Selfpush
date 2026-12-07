//! Go's `OpenStore`: the attachment folder with a write check, then
//! `<data>/app.db` in WAL mode with foreign keys, migrated to the latest
//! schema the same way.

use std::path::Path;

use rusqlite::Connection;

use super::config::go_io_error;
use super::migrations::MIGRATIONS;

pub fn open(data_dir: &Path) -> Result<Connection, String> {
    let attachments = data_dir.join("attachments");
    let mut builder = std::fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    std::os::unix::fs::DirBuilderExt::mode(&mut builder, 0o700);
    builder.create(&attachments).map_err(|e| {
        format!(
            "create attachment storage: mkdir {}: {}",
            attachments.display(),
            go_io_error(&e)
        )
    })?;
    let probe = attachments.join(format!(
        ".write-check-{}",
        super::goenc::hex(&super::goenc::random_bytes(4))
    ));
    std::fs::File::create_new(&probe).map_err(|e| {
        format!(
            "attachment storage is not writable: open {}: {}",
            probe.display(),
            go_io_error(&e)
        )
    })?;
    std::fs::remove_file(&probe)
        .map_err(|e| format!("attachment storage write check: close=<nil> remove={e}"))?;
    let path = std::path::absolute(data_dir.join("app.db"))
        .map_err(|e| format!("resolve database path: {e}"))?;
    let db = Connection::open(&path).map_err(|e| format!("open database: {e}"))?;
    db.busy_timeout(std::time::Duration::from_secs(5))
        .map_err(|e| format!("initialize database: {e}"))?;
    initialize(&db).map_err(|e| format!("initialize database: {e}"))?;
    Ok(db)
}

fn initialize(db: &Connection) -> Result<(), String> {
    let mode: String = db
        .query_row("PRAGMA journal_mode=WAL", [], |r| r.get(0))
        .map_err(|e| e.to_string())?;
    if mode != "wal" {
        return Err("database must support WAL mode".into());
    }
    db.execute_batch("PRAGMA foreign_keys=OFF")
        .map_err(|e| e.to_string())?;
    let migrated = migrate(db);
    let restored = db.execute_batch("PRAGMA foreign_keys=ON");
    migrated?;
    restored.map_err(|e| e.to_string())
}

fn migrate(db: &Connection) -> Result<(), String> {
    let e = |e: rusqlite::Error| e.to_string();
    db.execute_batch("BEGIN").map_err(e)?;
    let result = (|| {
        let version: i64 = db
            .query_row("PRAGMA user_version", [], |r| r.get(0))
            .map_err(e)?;
        let latest = MIGRATIONS.len() as i64;
        if version > latest {
            return Err(format!(
                "unsupported database schema {version}; restore a compatible backup before downgrading"
            ));
        }
        for step in &MIGRATIONS[version as usize..] {
            db.execute_batch(step).map_err(e)?;
        }
        if version < latest {
            db.execute_batch(&format!("PRAGMA user_version={latest}"))
                .map_err(e)?;
        }
        let broken = db
            .prepare("PRAGMA foreign_key_check")
            .and_then(|mut s| s.query([])?.next().map(|r| r.is_some()))
            .map_err(e)?;
        if broken {
            return Err("migration left rows with broken foreign keys".into());
        }
        Ok(())
    })();
    match result {
        Ok(()) => db.execute_batch("COMMIT").map_err(e),
        Err(err) => {
            let _ = db.execute_batch("ROLLBACK");
            Err(err)
        }
    }
}
