#!/usr/bin/env bash
# Resets ./data to the template: an admin "admin" (password eight888) with a
# browser session and a phone, both with fixed tokens (see build.sh), dated now
# so they never expire during a recording.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
rm -rf data && mkdir -p data
cp "$here/template/app.db" data/app.db
now=$(date +%s)
sqlite3 data/app.db "UPDATE sessions SET created_at=$now, last_seen_at=$now, expires_at=$now+2592000;
  UPDATE devices SET last_seen_at=$now;"
