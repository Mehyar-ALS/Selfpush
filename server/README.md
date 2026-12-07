# Selfpush server

The Rust server stores pushes in SQLite and serves the web UI.
From this directory, run `cargo build --bin selfpush` to build it.
Run `cargo test` to test it or `cargo run --bin selfpush` to start it.

The web templates, styles and scripts live in [server/web](web/).
See the [reference](../docs/reference.md) for configuration and routes.
