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
        // os.MkdirAll reports a path that exists but is no folder as ENOTDIR.
        let text = if e.kind() == std::io::ErrorKind::AlreadyExists {
            "not a directory".to_string()
        } else {
            go_io_error(&e)
        };
        format!(
            "create attachment storage: mkdir {}: {text}",
            attachments.display()
        )
    })?;
    // os.CreateTemp: the pattern and a random uint32 in decimal.
    let r = super::goenc::random_bytes(4);
    let probe = attachments.join(format!(
        ".write-check-{}",
        u32::from_le_bytes([r[0], r[1], r[2], r[3]])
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
    // database/sql opens lazily, so Go meets these failures on first use.
    // rusqlite adds the path to an open failure; Go has the error string alone.
    let db = Connection::open(&path).map_err(|e| {
        let e = match e {
            rusqlite::Error::SqliteFailure(err, _) => rusqlite::Error::SqliteFailure(err, None),
            e => e,
        };
        format!("initialize database: {}", go_sqlite_error(&e))
    })?;
    db.busy_timeout(std::time::Duration::from_secs(5))
        .map_err(|e| format!("initialize database: {}", go_sqlite_error(&e)))?;
    initialize(&db).map_err(|e| format!("initialize database: {e}"))?;
    Ok(db)
}

/// Read-only connections to the database `open` prepared, one per CPU up to
/// eight.
pub fn open_readers(data_dir: &Path) -> Result<Vec<Connection>, String> {
    use rusqlite::OpenFlags;
    let path = std::path::absolute(data_dir.join("app.db"))
        .map_err(|e| format!("resolve database path: {e}"))?;
    let n = std::thread::available_parallelism().map_or(4, |n| n.get().min(8));
    (0..n)
        .map(|_| {
            let c = Connection::open_with_flags(
                &path,
                OpenFlags::SQLITE_OPEN_READ_ONLY
                    | OpenFlags::SQLITE_OPEN_NO_MUTEX
                    | OpenFlags::SQLITE_OPEN_URI,
            )
            .map_err(|e| format!("initialize database: {}", go_sqlite_error(&e)))?;
            c.busy_timeout(std::time::Duration::from_secs(5))
                .map_err(|e| format!("initialize database: {}", go_sqlite_error(&e)))?;
            Ok(c)
        })
        .collect()
}

fn initialize(db: &Connection) -> Result<(), String> {
    let mode: String = db
        .query_row("PRAGMA journal_mode=WAL", [], |r| r.get(0))
        .map_err(|e| go_sqlite_error(&e))?;
    if mode != "wal" {
        return Err("database must support WAL mode".into());
    }
    db.execute_batch("PRAGMA foreign_keys=OFF")
        .map_err(|e| go_sqlite_error(&e))?;
    let migrated = migrate(db);
    let restored = db.execute_batch("PRAGMA foreign_keys=ON");
    migrated?;
    restored.map_err(|e| go_sqlite_error(&e))
}

fn migrate(db: &Connection) -> Result<(), String> {
    let e = |e: rusqlite::Error| go_sqlite_error(&e);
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

/// The text modernc.org/sqlite gives an error: `errstr (code)`, or
/// `errstr: errmsg (code)` when the message says more.
pub fn go_sqlite_error(e: &rusqlite::Error) -> String {
    match e {
        rusqlite::Error::SqliteFailure(err, msg) => {
            let rc = err.extended_code;
            // SAFETY: sqlite3_errstr returns a static, NUL-terminated string for any code.
            let text = unsafe { std::ffi::CStr::from_ptr(rusqlite::ffi::sqlite3_errstr(rc)) }
                .to_string_lossy()
                .into_owned();
            let busy = if rc == rusqlite::ffi::SQLITE_BUSY {
                " (SQLITE_BUSY)"
            } else {
                ""
            };
            match msg {
                Some(m) if *m != text => format!("{text}: {m} ({rc}){busy}"),
                _ => format!("{text} ({rc}){busy}"),
            }
        }
        rusqlite::Error::QueryReturnedNoRows => "sql: no rows in result set".into(),
        e => e.to_string(),
    }
}
