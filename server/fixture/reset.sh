#!/usr/bin/env bash
# Resets ./data to the template: an admin "admin" (password eight888) with a
# browser session and a phone, both with fixed tokens, dated now
# so they never expire or get cleaned up. Pushes are dated 00:01 UTC today, so
# the times pages show are the same in every run of the day.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
rm -rf data && mkdir -p data
cp "$here/template/app.db" data/app.db
cp -r "$here/template/attachments" data/attachments
now=$(date +%s)
sqlite3 data/app.db "UPDATE sessions SET created_at=$now, last_seen_at=$now, expires_at=$now+2592000;
  UPDATE devices SET last_seen_at=$now;
  UPDATE uploads SET expires_at=$now+(expires_at-created_at), created_at=$now;
  UPDATE pushes SET created_at=$now-$now%86400+60;
  UPDATE events SET created_at=$now;
  UPDATE enrollments SET expires_at=$now+(expires_at-created_at),
    consumed_at=CASE WHEN consumed_at IS NULL THEN NULL ELSE $now END, created_at=$now;
  UPDATE audit_log SET at=$now;
  UPDATE invites SET expires_at=$now+(expires_at-created_at), created_at=$now;"
