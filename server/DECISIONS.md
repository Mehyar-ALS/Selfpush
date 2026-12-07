# Decisions

## ADR-001: Waive 23 obligations
Status: accepted (2026-12-07)
Context: no recorded case exercises 23 obligations: `error:internal/app/auth.go#NewAuth:func NewAuth(ctx context.Context, db *sql.DB, cfg Config, lo`, `error:internal/app/config.go#LoadConfig:return Config{}, err`, `error:internal/app/config.go#LoadConfig:return Config{}, err~2`, `error:internal/app/config.go#LoadConfig:return Config{}, err~3`, `error:internal/app/config.go#LoadConfig:return Config{}, err~4`, `error:internal/app/config.go#LoadConfig:return Config{}, err~5`, `error:internal/app/config.go#LoadConfig:return Config{}, fmt.Errorf("APP_DATA_DIR: %w", err)`, `error:internal/app/config.go#LoadConfig:return Config{}, fmt.Errorf("APP_LOGIN_MODE must be local, o`, `error:internal/app/config.go#LoadConfig:return Config{}, fmt.Errorf("APP_PASSWORD_RESET_USER is not `, `error:internal/app/config.go#LoadConfig:return Config{}, fmt.Errorf("APP_PASSWORD_RESET_USER require` and 13 more, listed in rust/obligations-decisions.toml
Decision: waived, because Startup error paths the recorder cannot capture (the server does not start); rust/fixture/startup-compare.py starts Go and Rust with 45 bad setups and the exit status and log text match in all 45
Consequences: `app lift` no longer stops on them, and nothing proves the lifted program reproduces them; delete the entry from the decisions file to make them block again

## ADR-002: Waive 4 obligations
Status: accepted (2026-12-07)
Context: no recorded case exercises 4 obligations: `export:internal/app/auth.go#NewAuth`, `export:internal/app/config.go#LoadConfig`, `export:internal/app/http.go#Handler`, `export:internal/app/store.go#OpenStore`
Decision: waived, because Internal Go entry points (NewAuth, LoadConfig, Handler, OpenStore); the Rust binary replaces them, and the 477 replayed cases and rust/fixture/startup-compare.py cover what they do
Consequences: `app lift` no longer stops on them, and nothing proves the lifted program reproduces them; delete the entry from the decisions file to make them block again

## ADR-003: Attest 6 families: export, command, flag, route, env, error-path
Status: accepted (2026-12-07)
Context: the ledger cannot prove these families complete (`export`: partial, 5 listed, 2 not listed; `command`: unknown, 0 listed, 2 not listed; `flag`: unknown, 0 listed, 2 not listed; `route`: unknown, 0 listed, 2 not listed; `env`: unknown, 0 listed, 2 not listed; `error-path`: partial, 23 listed, 2 not listed)
Decision: attested by a person, because Every route answers in Rust with fallback rate 0 over 477 replayed cases; app healthcheck is the only command and is ported; the server takes no flags; rust/fixture/startup-compare.py covers every APP_* setting and startup error; exports are internal entry points the binary replaces
Consequences: `app lift` accepts the family as it is listed today; the attestation stops holding as soon as the ledger of the family changes, and a new one is then needed

## ADR-004: Lift to a pure Rust app
Status: accepted (2026-12-07)
Context: `rust-anything app lift` passed on 2026-12-07. All 477 recorded cases pass against `rust/app/target/debug/selfpush`, with 0 fallbacks.
Decision: `rust/app` no longer starts or proxies to the Go server. `rust/app` (binary `selfpush`) and `rust/selfpush-server` (binary `selfpush-rs`) share `selfpush_server::port::cli`. The lift removes the Go bridge (`rust/selfpush-server/go` and `src/wire.rs`). The server code now lives under `src/port/` (`port::web` and `port::cli`) because the lift keeps only `pub mod port` in `lib.rs`.
Consequences: Until cutover, the port used `rust-anything app drift` to find Go changes that needed new recordings.

## ADR-005: The app binary reads PORT
Status: accepted (2026-12-07)
Context: The lift and replay start `rust/app` with only `PORT` set. The Go server ignores `PORT`.
Decision: In `rust/app` only, when `APP_LISTEN_ADDR` is unset and `PORT` is set, the listen address becomes `127.0.0.1:PORT`. If `APP_PUBLIC_URL` is unset, it defaults to `http://127.0.0.1:PORT`. `selfpush-rs` does not use this behavior.
Consequences: This differs from Go. The container set `APP_LISTEN_ADDR`. Deployments using `selfpush-rs` kept the original listen behavior.

## ADR-006: Web assets are a copy in the crate
Status: accepted (2026-12-07)
Context: `rust/selfpush-server/web` was a symlink to `internal/app/web`. The lift builds a copy of the repository without that symlink, so the embedded templates, CSS, and scripts were missing.
Decision: `rust/selfpush-server/web` is a real copy of `internal/app/web`. The 19 files matched on 2026-12-07.
Consequences: Before cutover, both copies needed the same edits. Directory comparisons and replays detected drift.

## ADR-007: Keep only the Rust server
Status: accepted (2026-12-07)

Context: The Rust port passed all checks and has run in production since 2026-12-07. It uses less than half the memory of the Go server.

Decision: Remove the Go server and port tooling. Keep the 477 recorded cases in `server/cases` as the regression suite. Replay them with `rust-anything app replay . --build server/fixture/run.sh`. The [replay instructions](../docs/reference.md#regression-suite) cover the directory layout the tool requires.

Consequences: There is no original server to compare against. A behavior change requires re-recording the affected cases against the Rust server.
