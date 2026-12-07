# Port rules

These rules guided the server port. ADR-007 records the cutover to Rust.

- The Rust server must behave identically to the Go server: same status codes, headers, JSON bodies and HTML for the same requests, so the Android app, browser extension and website cannot tell them apart.
- Keep the same SQLite schema, migrations, data directory layout and row contents as the Go server, so either server can open the other's data directory.
- Password hashes stay Argon2id in the Go server's encoded format, so accounts keep working when switching servers.
- These rules apply to the production server in `server/`. The delivery spike is separate.
- Use axum + tokio, rusqlite (bundled), argon2, openidconnect, governor, qrcode and minijinja unless a rule says otherwise.
- Rate limiting is a token bucket per key with the original refill arithmetic, so limits trip on exactly the same requests.
- HTML pages render the templates in `server/web/` through a small interpreter for Go’s `html/template` syntax in Rust (same whitespace trimming and contextual escaping), not minijinja, so the bytes match Go's output.
