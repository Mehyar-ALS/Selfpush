#!/usr/bin/env bash
# rust-anything 5.1.1 expects its case directory beneath rust/.
set -euo pipefail
server="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="$(mktemp -d /tmp/selfpush-replay.XXXXXXXX)"
trap 'rm -rf "$work"' EXIT
cd "$work"
case_root="$work/rust"
mkdir "$case_root"
cases="$case_root/app-cases"
cp -R "$server/cases" "$cases"
# The admin page shows APP_DATA_DIR. Check the exact path used by this run.
recorded_dir=/home/mehyar/code/Selfpush/data
sed -i "s|<dd>$recorded_dir</dd>|<dd>$work/data</dd>|g" "$cases"/http/*.body
ln -s "$server" server
if rust-anything app replay . --build server/fixture/run.sh "$@"; then
    exit 0
else
    status=$?
    if [[ -f "$cases/replay-report.md" ]]; then
        cat "$cases/replay-report.md" >&2
    fi
    exit "$status"
fi
