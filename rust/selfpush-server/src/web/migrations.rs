//! The Go server's schema migrations, copied verbatim from internal/app/store.go.

/// `migrations[n]` upgrades schema version n to n+1.
pub const MIGRATIONS: &[&str] = &[
    r#"CREATE TABLE settings (
		key TEXT PRIMARY KEY NOT NULL,
		value TEXT NOT NULL
	);"#,
    r#"CREATE TABLE users (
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
	CREATE INDEX sessions_user_id ON sessions(user_id);"#,
    r#"CREATE TABLE devices (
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
	CREATE INDEX enrollments_user_id ON enrollments(user_id);"#,
    r#"CREATE TABLE identities (
		issuer TEXT NOT NULL,
		subject TEXT NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		created_at INTEGER NOT NULL,
		last_login_at INTEGER,
		PRIMARY KEY (issuer, subject),
		UNIQUE (user_id, issuer)
	) STRICT;"#,
    r#"ALTER TABLE devices ADD COLUMN push_endpoint TEXT;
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
	CREATE INDEX idempotency_keys_created_at ON idempotency_keys(created_at);"#,
    r#"CREATE TABLE pushes_new (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		id TEXT NOT NULL UNIQUE,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		sender_kind TEXT NOT NULL CHECK (sender_kind IN ('web', 'device')),
		sender_device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
		type TEXT NOT NULL CHECK (type IN ('note', 'link')),
		title TEXT NOT NULL,
		body TEXT NOT NULL,
		url TEXT CHECK ((type = 'link') = (url IS NOT NULL)),
		created_at INTEGER NOT NULL
	) STRICT;
	INSERT INTO pushes_new (seq, id, user_id, sender_kind, sender_device_id, type, title, body, created_at)
		SELECT seq, id, user_id, sender_kind, sender_device_id, type, title, body, created_at FROM pushes;
	DELETE FROM sqlite_sequence WHERE name = 'pushes_new';
	INSERT INTO sqlite_sequence (name, seq) SELECT 'pushes_new', seq FROM sqlite_sequence WHERE name = 'pushes';
	DROP TABLE pushes;
	ALTER TABLE pushes_new RENAME TO pushes;
	CREATE INDEX pushes_user_seq ON pushes(user_id, seq);
	ALTER TABLE push_recipients ADD COLUMN opened_at INTEGER;"#,
    r#"ALTER TABLE users ADD COLUMN disabled_at INTEGER;
	CREATE TABLE invites (
		id TEXT PRIMARY KEY NOT NULL,
		kind TEXT NOT NULL CHECK (kind IN ('password', 'link')),
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		code_hash BLOB NOT NULL UNIQUE,
		created_by TEXT REFERENCES users(id) ON DELETE SET NULL,
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL,
		used_at INTEGER,
		cancelled_at INTEGER
	) STRICT;
	CREATE INDEX invites_user_id ON invites(user_id);
	CREATE TABLE audit_log (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		at INTEGER NOT NULL,
		actor_id TEXT NOT NULL,
		actor_name TEXT NOT NULL,
		action TEXT NOT NULL,
		target_id TEXT NOT NULL,
		target_name TEXT NOT NULL,
		detail TEXT NOT NULL,
		remote TEXT NOT NULL
	) STRICT;
	CREATE INDEX audit_log_at ON audit_log(at);
	CREATE INDEX audit_log_target ON audit_log(target_id, seq);"#,
    r#"CREATE TABLE uploads (
		id TEXT PRIMARY KEY NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		uploader TEXT NOT NULL,
		file_name TEXT NOT NULL,
		media_type TEXT NOT NULL,
		size INTEGER NOT NULL CHECK (size >= 0),
		sha256 TEXT,
		state TEXT NOT NULL CHECK (state IN ('reserved', 'uploaded', 'complete', 'attached', 'expired')),
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL,
		CHECK (state IN ('reserved', 'expired') OR sha256 IS NOT NULL)
	) STRICT;
	CREATE INDEX uploads_user_state ON uploads(user_id, state);
	CREATE INDEX uploads_state_expires ON uploads(state, expires_at);
	CREATE TABLE pushes_new (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		id TEXT NOT NULL UNIQUE,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		sender_kind TEXT NOT NULL CHECK (sender_kind IN ('web', 'device')),
		sender_device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
		type TEXT NOT NULL CHECK (type IN ('note', 'link', 'file')),
		title TEXT NOT NULL,
		body TEXT NOT NULL,
		url TEXT CHECK ((type = 'link') = (url IS NOT NULL)),
		attachment_id TEXT UNIQUE REFERENCES uploads(id)
			CHECK ((type = 'file') = (attachment_id IS NOT NULL)),
		created_at INTEGER NOT NULL
	) STRICT;
	INSERT INTO pushes_new (seq, id, user_id, sender_kind, sender_device_id, type, title, body, url, created_at)
		SELECT seq, id, user_id, sender_kind, sender_device_id, type, title, body, url, created_at FROM pushes;
	DELETE FROM sqlite_sequence WHERE name = 'pushes_new';
	INSERT INTO sqlite_sequence (name, seq) SELECT 'pushes_new', seq FROM sqlite_sequence WHERE name = 'pushes';
	DROP TABLE pushes;
	ALTER TABLE pushes_new RENAME TO pushes;
	CREATE INDEX pushes_user_seq ON pushes(user_id, seq);"#,
    r#"CREATE TABLE device_crypto_keys (
		device_id TEXT PRIMARY KEY NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		encryption_public_key BLOB NOT NULL CHECK (length(encryption_public_key) = 32),
		signing_public_key BLOB NOT NULL CHECK (length(signing_public_key) = 32),
		created_at INTEGER NOT NULL
	) STRICT;
	CREATE UNIQUE INDEX device_crypto_encryption_key ON device_crypto_keys(encryption_public_key);
	CREATE UNIQUE INDEX device_crypto_signing_key ON device_crypto_keys(signing_public_key);"#,
    r#"CREATE TABLE device_vouches (
		subject_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		voucher_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		signature BLOB NOT NULL CHECK (length(signature) = 64),
		created_at INTEGER NOT NULL,
		PRIMARY KEY (subject_device_id, voucher_device_id),
		CHECK (subject_device_id <> voucher_device_id)
	) STRICT;
	CREATE INDEX device_vouches_voucher ON device_vouches(voucher_device_id);
	CREATE TABLE pairing_messages (
		id INTEGER PRIMARY KEY,
		sender_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		recipient_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		body BLOB NOT NULL,
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL
	) STRICT;
	CREATE INDEX pairing_messages_recipient ON pairing_messages(recipient_device_id, id);
	CREATE INDEX pairing_messages_sender ON pairing_messages(sender_device_id);"#,
    r#"CREATE TABLE envelope_sends (
		sender_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		message_id BLOB NOT NULL CHECK (length(message_id) = 16),
		request_sha256 BLOB NOT NULL,
		expires_at INTEGER NOT NULL,
		PRIMARY KEY (sender_device_id, message_id)
	) STRICT;
	CREATE INDEX envelope_sends_expiry ON envelope_sends(expires_at);
	CREATE TABLE envelopes (
		id INTEGER PRIMARY KEY,
		sender_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		recipient_device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
		message_id BLOB NOT NULL,
		body BLOB NOT NULL,
		created_at INTEGER NOT NULL,
		expires_at INTEGER NOT NULL,
		UNIQUE (sender_device_id, recipient_device_id, message_id)
	) STRICT;
	CREATE INDEX envelopes_recipient ON envelopes(recipient_device_id, id);
	CREATE INDEX envelopes_expiry ON envelopes(expires_at);"#,
    r#"ALTER TABLE devices ADD COLUMN color TEXT;"#,
    r#"CREATE TABLE automation_tokens (
		id TEXT PRIMARY KEY NOT NULL,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		name TEXT NOT NULL,
		token_hash BLOB NOT NULL UNIQUE,
		created_at INTEGER NOT NULL,
		last_used_at INTEGER
	) STRICT;
	CREATE INDEX automation_tokens_user ON automation_tokens(user_id);
	CREATE TABLE pushes_new (
		seq INTEGER PRIMARY KEY AUTOINCREMENT,
		id TEXT NOT NULL UNIQUE,
		user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
		sender_kind TEXT NOT NULL CHECK (sender_kind IN ('web', 'device', 'automation')),
		sender_device_id TEXT REFERENCES devices(id) ON DELETE SET NULL,
		sender_name TEXT CHECK ((sender_kind = 'automation') = (sender_name IS NOT NULL)),
		type TEXT NOT NULL CHECK (type IN ('note', 'link', 'file')),
		title TEXT NOT NULL,
		body TEXT NOT NULL,
		url TEXT CHECK ((type = 'link') = (url IS NOT NULL)),
		attachment_id TEXT UNIQUE REFERENCES uploads(id)
			CHECK ((type = 'file') = (attachment_id IS NOT NULL)),
		created_at INTEGER NOT NULL
	) STRICT;
	INSERT INTO pushes_new (seq, id, user_id, sender_kind, sender_device_id, type, title, body, url, attachment_id, created_at)
		SELECT seq, id, user_id, sender_kind, sender_device_id, type, title, body, url, attachment_id, created_at FROM pushes;
	DELETE FROM sqlite_sequence WHERE name = 'pushes_new';
	INSERT INTO sqlite_sequence (name, seq) SELECT 'pushes_new', seq FROM sqlite_sequence WHERE name = 'pushes';
	DROP TABLE pushes;
	ALTER TABLE pushes_new RENAME TO pushes;
	CREATE INDEX pushes_user_seq ON pushes(user_id, seq);"#,
    r#"ALTER TABLE push_recipients DROP COLUMN opened_at;"#,
    r#"ALTER TABLE devices ADD COLUMN settings TEXT;"#,
    r#"ALTER TABLE pushes ADD COLUMN deleted_at INTEGER;"#,
];
