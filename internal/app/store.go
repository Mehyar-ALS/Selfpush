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
	switch version {
	case 0:
		if _, err := tx.ExecContext(ctx, `CREATE TABLE settings (
			key TEXT PRIMARY KEY NOT NULL,
			value TEXT NOT NULL
		);
		PRAGMA user_version=1;`); err != nil {
			return err
		}
	case 1:
	default:
		return fmt.Errorf("unsupported database schema %d; restore a compatible backup before downgrading", version)
	}
	return tx.Commit()
}
