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
# Uploads, made by the server itself and renamed to fixed IDs below:
#   fixtureUploadReserve01  reserved, 6 bytes ("hello\n"), for PUT cases
#   fixtureUploadComplet01  complete "hello\n", for a file push
#   fixtureAttachPng000001  a 1x1 PNG attached to a push
#   fixtureAttachText00001  a text file attached to a push
#   fixtureAttachGone00001  attached, then expired
api() { curl -sf -H 'Authorization: Bearer fixture-phone-token' -H 'Content-Type: application/json' "$@"; }
reserve() { api -d "{\"file_name\":\"$1\",\"media_type\":\"$2\",\"size\":$3}" http://127.0.0.1:$port/api/v1/uploads |
  python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])'; }
upload() { # file name type -> id, completed
  local id; id=$(reserve "$2" "$3" "$(stat -c %s "$1")")
  api -X PUT -H 'Content-Type: application/octet-stream' --data-binary "@$1" http://127.0.0.1:$port/api/v1/uploads/$id/content >/dev/null
  api -d "{\"sha256\":\"$(sha256sum "$1" | cut -c1-64)\"}" http://127.0.0.1:$port/api/v1/uploads/$id/completion >/dev/null
  echo "$id"; }
filepush() { api -H "Idempotency-Key: fixture-$1" -d "{\"type\":\"file\",\"title\":\"$2\",\"upload_id\":\"$1\",\"all_devices\":true}" \
  http://127.0.0.1:$port/api/v1/pushes >/dev/null; }
sqlite3 "$work/data/app.db" "UPDATE devices SET token_hash = unhex('$(printf %s fixture-phone-token | sha256sum | cut -c1-64)');"
printf 'hello\n' >"$work/hello.txt"
python3 -c 'import base64,sys; sys.stdout.buffer.write(base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="))' >"$work/dot.png"
r1=$(reserve hello.txt text/plain 6)
c1=$(upload "$work/hello.txt" hello.txt text/plain)
a1=$(upload "$work/dot.png" dot.png image/png); filepush "$a1" "A dot"
a2=$(upload "$work/hello.txt" notes.txt "text/plain; charset=utf-8"); filepush "$a2" "Notes"
a3=$(upload "$work/hello.txt" old.txt text/plain); filepush "$a3" "Old file"
# Accounts the admin manages, made with the admin form: bob gets a known setup
# code (FIXT-UREB-OBSE-TUPC-ODE0), carol and dave keep theirs unknown.
for u in bob carol dave; do curl -sf -o /dev/null -b "$work/jar" -d "username=$u" http://127.0.0.1:$port/admin/accounts; done
kill $pid; wait $pid 2>/dev/null || true
rename() { sqlite3 "$work/data/app.db" "UPDATE uploads SET id='$2' WHERE id='$1'; UPDATE pushes SET attachment_id='$2' WHERE attachment_id='$1';"
  if [ -f "$work/data/attachments/$1" ]; then mv "$work/data/attachments/$1" "$work/data/attachments/$2"; fi; }
rename "$r1" fixtureUploadReserve01; rename "$c1" fixtureUploadComplet01
rename "$a1" fixtureAttachPng000001; rename "$a2" fixtureAttachText00001; rename "$a3" fixtureAttachGone00001
# The pushes get fixed IDs too: fixturePushPng00000001, fixturePushText0000001, fixturePushGone0000001.
ver=$(sqlite3 "$work/data/app.db" "PRAGMA user_version")
sqlite3 "$work/data/app.db" "DELETE FROM idempotency_keys;" .dump >"$work/dump.sql"; echo "PRAGMA user_version=$ver;" >>"$work/dump.sql"
for pair in "fixtureAttachPng000001 fixturePushPng00000001" "fixtureAttachText00001 fixturePushText0000001" "fixtureAttachGone00001 fixturePushGone0000001"; do
  set -- $pair; old=$(sqlite3 "$work/data/app.db" "SELECT id FROM pushes WHERE attachment_id='$1'")
  sed -i "s/$old/$2/g" "$work/dump.sql"; done
for pair in "admin fixtureAdmin000000000000" "bob fixtureUserBob00000000000" "carol fixtureUserCarol000000000" "dave fixtureUserDave0000000000"; do
  set -- $pair; old=$(sqlite3 "$work/data/app.db" "SELECT id FROM users WHERE username='$1'")
  sed -i "s/$old/$2/g" "$work/dump.sql"; done
for pair in "bob fixtureInviteBob" "carol fixtureInviteCarol" "dave fixtureInviteDave"; do
  set -- $pair; old=$(sqlite3 "$work/data/app.db" "SELECT i.id FROM invites i JOIN users u ON u.id = i.user_id WHERE u.username='$1'")
  sed -i "s/$old/$2/g" "$work/dump.sql"; done
rm "$work/data/app.db"*; sqlite3 "$work/data/app.db" <"$work/dump.sql"
sqlite3 "$work/data/app.db" "UPDATE invites SET code_hash = unhex('$(printf %s FIXTUREBOBSETUPCODE0 | sha256sum | cut -c1-64)') WHERE id = 'fixtureInviteBob';"
sqlite3 "$work/data/app.db" "UPDATE uploads SET state='expired' WHERE id='fixtureAttachGone00001';"
rm -f "$work/data/attachments/fixtureAttachGone00001"
rm -rf "$here/template/attachments"; mkdir -p "$here/template"; cp -r "$work/data/attachments" "$here/template/attachments"
db="$work/data/app.db"
sqlite3 "$db" "DELETE FROM sessions WHERE rowid NOT IN (SELECT max(rowid) FROM sessions);
  UPDATE sessions SET token_hash = unhex('$(printf %s fixture-session-token | sha256sum | cut -c1-64)');
  UPDATE devices SET token_hash = unhex('$(printf %s fixture-phone-token | sha256sum | cut -c1-64)');"
mkdir -p "$here/template" && sqlite3 "$db" "VACUUM INTO '$here/template/app.db.new'" && mv "$here/template/app.db.new" "$here/template/app.db"
sqlite3 "$here/template/app.db" "SELECT 'users', count(*) FROM users UNION ALL SELECT 'sessions', count(*) FROM sessions UNION ALL SELECT 'devices', count(*) FROM devices UNION ALL SELECT 'uploads', count(*) FROM uploads UNION ALL SELECT 'pushes', count(*) FROM pushes;"
