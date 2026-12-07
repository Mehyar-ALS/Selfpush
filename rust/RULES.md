# Port rules

Behavior the port must keep exactly, learned from corrections. Every agent prompt rust-anything writes includes these rules. Edit them by hand, or add one with `rust-anything rules --add`.

- The Rust server must behave identically to the Go server: same status codes, headers, JSON bodies and HTML for the same requests, so the Android app, browser extension and website cannot tell them apart.
- Keep the same SQLite schema, migrations, data directory layout and row contents as the Go server, so either server can open the other's data directory.
- Password hashes stay Argon2id in the Go server's encoded format, so accounts keep working when switching servers.
- Port only the production server (cmd/server and internal/app); the spikes/android-delivery relay is out of scope.
- Use axum + tokio, rusqlite (bundled), argon2, openidconnect, governor, qrcode and minijinja unless a rule says otherwise.
- Rate limiting is a hand port of golang.org/x/time/rate (token bucket per key, same refill math), not governor, so limits trip on exactly the same requests.
- HTML pages render the same internal/app/web/*.html files through a small Go html/template interpreter in Rust (same whitespace trimming and contextual escaping), not minijinja, so the bytes match Go's output.
