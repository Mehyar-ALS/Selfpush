#!/usr/bin/env bash
# Start the fixture on $PORT with the reset database in ./data.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bin="${1:-$here/../target/debug/selfpush}"
export APP_LISTEN_ADDR="127.0.0.1:${PORT:?}"
export APP_PUBLIC_URL="http://127.0.0.1:${PORT}"
export APP_DATA_DIR="$PWD/data"
export APP_LOGIN_MODE=local
exec "$bin"
