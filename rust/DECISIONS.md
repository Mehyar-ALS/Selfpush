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
