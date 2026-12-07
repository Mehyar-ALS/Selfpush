#!/usr/bin/env bash
# Starts the Go server for rust-anything: on $PORT, with the data in ./data of
# the folder the case runs in (reset.sh fills it from the template first).
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export APP_LISTEN_ADDR="127.0.0.1:${PORT:?}"
export APP_PUBLIC_URL="http://127.0.0.1:${PORT}"
export APP_DATA_DIR="$PWD/data"
export APP_LOGIN_MODE=local
exec "$here/bin/selfpush-go"
