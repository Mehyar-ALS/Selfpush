package app

import (
	"context"
	"database/sql"
	"fmt"
	"net/url"
	"os"
	"path/filepath"

	_ "modernc.org/sqlite"
)

// migrations[n] upgrades schema version n to n+1. Never edit a released step.
var migrations = []string{
	`CREATE TABLE settings (
		key TEXT PRIMARY KEY NOT NULL,
		value TEXT NOT NULL
	);`,
	`CREATE TABLE users (
		id TEXT PRIMARY KEY NOT NULL,
		username TEXT NOT NULL UNIQUE,
		password_hash TEXT NOT NULL,
		is_admin INTEGER NOT NULL CHECK (is_admin IN (0, 1)),
		created_at INTEGER NOT NULL,
		updated_at INTEGER NOT NULL
	) STRICT;
	CREATE TABLE sessions (
		token_hash BLOB PRIMARY KEY NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL,
		last_seen_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL
	) STRICT;
	CREATE INDEX sessions_user_id ON sessions(user_id);`,
	`CREATE TABLE devices (
		id TEXT PRIMARY KEY NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		name TEXT NOT NULL,
		token_hash BLOB NOT NULL UNIQUE,
		created_at INTEGER NOT NULL,
		last_seen_at INTEGER NOT NULL,
		revoked_at INTEGER
	) STRICT;
	CREATE INDEX devices_user_id ON devices(user_id);
	CREATE TABLE enrollments (
		id TEXT PRIMARY KEY NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		key_hash BLOB NOT NULL UNIQUE,
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL,
		consumed_at INTEGER,
		cancelled_at INTEGER,
		device_id TEXT REFERENCES devices(id) ON DELETE SET NULL
	) STRICT;
	CREATE INDEX enrollments_user_id ON enrollments(user_id);`,
	`CREATE TABLE identities (
		issuer TEXT NOT NULL,
		subject TEXT NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL,
		last_login_at INTEGER,
		PRIMARY KEY (issuer, subject),
		UNIQUE (user_id, issuer)
	) STRICT;`,
	`ALTER TABLE devices ADD COLUMN push_endpoint TEXT;
	CREATE TABLE pushes (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		id TEXT NOT NULL UNIQUE,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		sender_kind TEXT NOT NULL CHECK (sender_kind IN ('web', 'device')),
		sender_device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
		type TEXT NOT NULL CHECK (type IN ('note')),
		title TEXT NOT NULL,
		body TEXT NOT NULL,
		created_at INTEGER NOT NULL
	) STRICT;
	CREATE INDEX pushes_user_seq ON pushes(user_id, seq);
	CREATE TABLE push_recipients (
		push_id TEXT NOT NULL REFERENCES pushes(id) ON DELETE CASCADE,
		device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		state TEXT NOT NULL CHECK (state IN ('pending', 'sent', 'failed', 'no_endpoint', 'cancelled')),
		attempts INTEGER NOT NULL DEFAULT 0,
		next_attempt_at INTEGER,
		last_error TEXT,
		sent_at INTEGER,
		fetched_at INTEGER,
		PRIMARY KEY (push_id, device_id)
	) STRICT;
	CREATE INDEX push_recipients_due ON push_recipients(next_attempt_at) WHERE state = 'pending';
	CREATE INDEX push_recipients_device ON push_recipients(device_id);
	CREATE TABLE events (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		type TEXT NOT NULL,
		push_id TEXT NOT NULL REFERENCES pushes(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL
	) STRICT;
	CREATE INDEX events_user_seq ON events(user_id, seq);
	CREATE INDEX events_push_id ON events(push_id);
	CREATE TABLE idempotency_keys (
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		operation TEXT NOT NULL,
		key TEXT NOT NULL,
		request_hash BLOB NOT NULL,
		push_id TEXT NOT NULL REFERENCES pushes(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL,
		PRIMARY KEY (user_id, operation, key)
	) STRICT;
	CREATE INDEX idempotency_keys_created_at ON idempotency_keys(created_at);`,
}

var schemaVersion = len(migrations)

func OpenStore(ctx context.Context, dataDir string) (*sql.DB, error) {
	if err := os.MkdirAll(filepath.Join(dataDir, "attachments"), 0700); err != nil {
		return nil, fmt.Errorf("create attachment storage: %w", err)
	}
	probe, err := os.CreateTemp(filepath.Join(dataDir, "attachments"), ".write-check-")
	if err != nil {
		return nil, fmt.Errorf("attachment storage is not writable: %w", err)
	}
	closeErr := probe.Close()
	removeErr := os.Remove(probe.Name())
	if closeErr != nil || removeErr != nil {
		return nil, fmt.Errorf("attachment storage write check: close=%v remove=%v", closeErr, removeErr)
	}
	path, err := filepath.Abs(filepath.Join(dataDir, "app.db"))
	if err != nil {
		return nil, fmt.Errorf("resolve database path: %w", err)
	}
	u := url.URL{Scheme: "file", Path: filepath.ToSlash(path)}
	// SQLite URI paths on Windows need a leading slash before the drive letter.
	if filepath.VolumeName(path) != "" {
		u.Path = "/" + u.Path
	}
	q := u.Query()
	q.Add("_pragma", "busy_timeout(5000)")
	q.Add("_pragma", "foreign_keys(1)")
	u.RawQuery = q.Encode()
	db, err := sql.Open("sqlite", u.String())
	if err != nil {
		return nil, fmt.Errorf("open database: %w", err)
	}
	db.SetMaxOpenConns(1)
	if err = initializeStore(ctx, db); err != nil {
		if closeErr := db.Close(); closeErr != nil {
			return nil, fmt.Errorf("initialize database: %w (close: %v)", err, closeErr)
		}
		return nil, fmt.Errorf("initialize database: %w", err)
	}
	return db, nil
}

func initializeStore(ctx context.Context, db *sql.DB) error {
	var mode string
	if err := db.QueryRowContext(ctx, "PRAGMA journal_mode=WAL").Scan(&mode); err != nil {
		return err
	}
	if mode != "wal" {
		return fmt.Errorf("database must support WAL mode")
	}
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var version int
	if err := tx.QueryRowContext(ctx, "PRAGMA user_version").Scan(&version); err != nil {
		return err
	}
	if version > schemaVersion {
		return fmt.Errorf("unsupported database schema %d; restore a compatible backup before downgrading", version)
	}
	for _, step := range migrations[version:] {
		if _, err := tx.ExecContext(ctx, step); err != nil {
			return err
		}
	}
	if version < schemaVersion {
		if _, err := tx.ExecContext(ctx, fmt.Sprintf("PRAGMA user_version=%d", schemaVersion)); err != nil {
			return err
		}
	}
	return tx.Commit()
}
