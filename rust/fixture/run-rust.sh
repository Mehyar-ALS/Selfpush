#!/usr/bin/env bash
# Starts the Rust server for rust-anything with the same settings run-go.sh
# gives the Go server: on $PORT, with the data in ./data of the folder the
# case runs in. The binary is the first argument, or the debug build.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bin="${1:-$here/../app/target/debug/selfpush}"
export APP_LISTEN_ADDR="127.0.0.1:${PORT:?}"
export APP_PUBLIC_URL="http://127.0.0.1:${PORT}"
export APP_DATA_DIR="$PWD/data"
export APP_LOGIN_MODE=local
exec "$bin"
