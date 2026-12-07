#!/usr/bin/env bash
# Builds the Go server and the template database the recordings start from.
# Fixed credentials (test only):
#   session cookie  selfpush_session=fixture-session-token
#   phone token     Authorization: Bearer fixture-phone-token
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$here/../.."
mkdir -p "$here/bin"
(cd "$repo" && go build -o "$here/bin/selfpush-go" ./cmd/server)
work="$(mktemp -d)"; trap 'kill $pid 2>/dev/null || true; rm -rf "$work"' EXIT
port=18555
APP_LISTEN_ADDR=127.0.0.1:$port APP_PUBLIC_URL=http://127.0.0.1:$port APP_DATA_DIR="$work/data" \
  APP_LOGIN_MODE=local "$here/bin/selfpush-go" >"$work/log" 2>&1 & pid=$!
for _ in $(seq 50); do curl -sf -o /dev/null http://127.0.0.1:$port/readyz && break; sleep 0.1; done
code=$(grep -o 'setup_code":"[^"]*' "$work/log" | cut -d'"' -f3)
curl -sf -o /dev/null --data-urlencode "code=$code" -d "username=admin&password=eight888&confirm=eight888" http://127.0.0.1:$port/setup
curl -sf -o /dev/null -c "$work/jar" -d "username=admin&password=eight888" http://127.0.0.1:$port/login
key=$(curl -sf -b "$work/jar" -X POST http://127.0.0.1:$port/api/v1/enrollments |
  python3 -c 'import json,sys,urllib.parse as u; print(u.parse_qs(u.urlsplit(json.load(sys.stdin)["enrollment_uri"]).query)["key"][0])')
curl -sf -o /dev/null -H 'Content-Type: application/json' -d "{\"key\":\"$key\",\"name\":\"Pixel\"}" http://127.0.0.1:$port/api/v1/enrollments/exchange
kill $pid; wait $pid 2>/dev/null || true
db="$work/data/app.db"
sqlite3 "$db" "DELETE FROM sessions WHERE rowid NOT IN (SELECT max(rowid) FROM sessions);
  UPDATE sessions SET token_hash = unhex('$(printf %s fixture-session-token | sha256sum | cut -c1-64)');
  UPDATE devices SET token_hash = unhex('$(printf %s fixture-phone-token | sha256sum | cut -c1-64)');"
mkdir -p "$here/template" && sqlite3 "$db" "VACUUM INTO '$here/template/app.db.new'" && mv "$here/template/app.db.new" "$here/template/app.db"
sqlite3 "$here/template/app.db" "SELECT 'users', count(*) FROM users UNION ALL SELECT 'sessions', count(*) FROM sessions UNION ALL SELECT 'devices', count(*) FROM devices;"
