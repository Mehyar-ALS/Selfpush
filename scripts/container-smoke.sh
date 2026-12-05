#!/usr/bin/env bash
set -Eeuo pipefail

mode=${1:-local}
case "$mode" in
  local|oidc) ;;
  *) echo "Expected local or oidc" >&2; exit 2 ;;
esac

scratch="$(mktemp -d)"
project="selfpush-smoke-${scratch##*.}"
project="${project,,}"
export DATA_VOLUME="$project-data"
export APP_LOGIN_MODE="$mode" APP_PASSWORD_RESET_USER=
export APP_OIDC_ISSUER= APP_OIDC_CLIENT_ID= APP_OIDC_CLIENT_SECRET= APP_OIDC_CLIENT_SECRET_FILE=
export APP_OIDC_ALLOWED_GROUPS= APP_OIDC_ADMIN_GROUPS=
export APP_BIND_ADDRESS=127.0.0.1 APP_PORT=8080
secret="smoke-password-${scratch##*.}"
compose=(docker compose --env-file /dev/null -p "$project" -f compose.yaml)
if [[ "$mode" == oidc ]]; then
  secret="smoke-oidc-secret-${scratch##*.}"
  export APP_OIDC_CLIENT_SECRET="$secret"
  export APP_OIDC_ISSUER=http://127.0.0.1:9090 APP_OIDC_CLIENT_ID=selfpush-ci APP_OIDC_ADMIN_GROUPS=ci
  compose+=(-f scripts/compose.oidc-smoke.yaml)
fi

cleanup() {
  local status=$?
  if (( status != 0 )); then
    # Logs help a failed run; blank the test secret and the setup code first.
    echo "::group::$mode container logs (redacted)" >&2
    "${compose[@]}" logs --no-color 2>&1 \
      | sed -e "s/$secret/[redacted]/g" -e 's/"setup_code":"[^"]*"/"setup_code":"[redacted]"/g' >&2 || true
    echo "::endgroup::" >&2
  fi
  "${compose[@]}" down --volumes
  rmdir "$scratch"
}
trap cleanup EXIT
trap 'echo "$mode smoke failed at line $LINENO" >&2' ERR

check_logs() {
  if grep -Fq -- "$secret" <<< "$1"; then
    echo "$mode smoke credential found in container output" >&2
    exit 1
  fi
}

base=http://127.0.0.1:8080

"${compose[@]}" config --quiet
"${compose[@]}" up -d --wait --wait-timeout 60
app_id="$("${compose[@]}" ps -q app)"
test "$(docker inspect --format '{{.State.Health.Status}}' "$app_id")" = healthy
test "$(docker inspect --format '{{.HostConfig.ReadonlyRootfs}}' "$app_id")" = true
test "$(curl --fail --silent "$base/healthz")" = '{"status":"ok"}'
test "$(curl --fail --silent "$base/readyz")" = '{"status":"ok"}'
page="$(curl --fail --silent "$base/")"
grep -q 'Not ready for personal data' <<< "$page"
test "$(curl --silent --output /dev/null --write-out '%{http_code}' "$base/api/v1/items")" = 404
login="$(curl --fail --silent "$base/login")"
if [[ "$mode" == oidc ]]; then
  grep -Fq 'href="/auth/oidc/login">Sign in with Authelia' <<< "$login"
  if grep -Fq 'name="password"' <<< "$login"; then
    echo "Password form rendered in OIDC mode" >&2
    exit 1
  fi
  redirect="$(curl --fail --silent --output /dev/null --write-out '%{http_code} %{redirect_url}' "$base/auth/oidc/login")"
  [[ "$redirect" == "303 $APP_OIDC_ISSUER/authorize?"* ]]
  logs="$("${compose[@]}" logs --no-color 2>&1)"
  check_logs "$logs"
  grep -Fq 'OIDC provider ready' <<< "$logs"
  if grep -Fq '"setup_code"' <<< "$logs"; then
    echo "Setup code logged in OIDC mode" >&2
    exit 1
  fi
  exit 0
fi

# A fresh installation has no account and prints a one-time setup code.
logs="$("${compose[@]}" logs --no-color app 2>&1)"
grep -q 'no administrator exists' <<< "$logs"
grep -Eq '"setup_code":"[A-Z2-7]{4}(-[A-Z2-7]{4}){7}"' <<< "$logs"
setup="$(curl --fail --silent "$base/setup")"
grep -Fq 'Create administrator' <<< "$setup"
grep -Fq 'name="password"' <<< "$login"
test "$(curl --silent --output /dev/null --write-out '%{http_code}' \
  --data-urlencode 'username=smoke-user' --data-urlencode "password=$secret" "$base/login")" = 401
test "$(curl --silent --output /dev/null --write-out '%{http_code}' "$base/api/v1/me")" = 401
test "$(curl --silent --output /dev/null --write-out '%{http_code}' -H 'Sec-Fetch-Site: cross-site' \
  --data 'username=a&password=b' "$base/login")" = 403
"${compose[@]}" exec -T app sh -ec '
  test "$(id -u)" = 10001
  test -s /data/app.db
  printf retained > /data/attachments/fixture
'
"${compose[@]}" stop
# With the service stopped, hash a consistent database and a file on its volume.
before="$("${compose[@]}" run --rm --no-deps --entrypoint sh app -ec 'sha256sum /data/app.db /data/attachments/fixture')"
"${compose[@]}" up -d --force-recreate --wait --wait-timeout 60
"${compose[@]}" exec -T app sh -ec 'test "$(cat /data/attachments/fixture)" = retained'
"${compose[@]}" stop
after="$("${compose[@]}" run --rm --no-deps --entrypoint sh app -ec 'sha256sum /data/app.db /data/attachments/fixture')"
test "$before" = "$after"
"${compose[@]}" up -d --wait --wait-timeout 60

if "${compose[@]}" run --rm --no-deps -e APP_LOGIN_MODE=oidc app; then
  echo "OIDC mode without issuer configuration was accepted" >&2
  exit 1
fi
if "${compose[@]}" run --rm --no-deps -e APP_PASSWORD_RESET_USER=nobody app; then
  echo "Password reset for a missing account was accepted" >&2
  exit 1
fi
if "${compose[@]}" run --rm --no-deps -e APP_PUBLIC_URL=invalid app; then
  echo "Invalid public URL was accepted" >&2
  exit 1
fi
# Storage failures must stop startup rather than silently using another path.
if "${compose[@]}" run --rm --no-deps -e APP_DATA_DIR=/missing/data app; then
  echo "Unwritable data directory was accepted" >&2
  exit 1
fi
logs="$("${compose[@]}" logs --no-color app 2>&1)"
check_logs "$logs"
