#!/usr/bin/env bash
set -euo pipefail

docker compose config --quiet
docker compose up -d --wait --wait-timeout 60
test "$(docker inspect --format '{{.HostConfig.ReadonlyRootfs}}' "$(docker compose ps -q app)")" = true
test "$(curl --fail --silent http://127.0.0.1:8080/healthz)" = '{"status":"ok"}'
test "$(curl --fail --silent http://127.0.0.1:8080/readyz)" = '{"status":"ok"}'
curl --fail --silent http://127.0.0.1:8080/ | grep -q 'Not ready for personal data'
test "$(curl --silent --output /dev/null --write-out '%{http_code}' http://127.0.0.1:8080/api/v1/items)" = 404
# A fresh installation has no account and prints a one-time setup code.
docker compose logs app | grep -q 'no administrator exists'
docker compose logs app | grep -Eq '"setup_code":"[A-Z2-7]{4}(-[A-Z2-7]{4}){7}"'
curl --fail --silent http://127.0.0.1:8080/setup | grep -q 'Create administrator'
curl --fail --silent http://127.0.0.1:8080/login | grep -q 'Sign in'
test "$(curl --silent --output /dev/null --write-out '%{http_code}' http://127.0.0.1:8080/api/v1/me)" = 401
test "$(curl --silent --output /dev/null --write-out '%{http_code}' -H 'Sec-Fetch-Site: cross-site' \
  --data 'username=a&password=b' http://127.0.0.1:8080/login)" = 403
docker compose exec -T app sh -ec '
  test "$(id -u)" = 10001
  test -s /data/app.db
  printf retained > /data/attachments/fixture
'
docker compose stop
# With the service stopped, hash a consistent database and a file on its volume.
before="$(docker compose run --rm --no-deps --entrypoint sh app -ec 'sha256sum /data/app.db /data/attachments/fixture')"
docker compose up -d --force-recreate --wait --wait-timeout 60
docker compose exec -T app sh -ec 'test "$(cat /data/attachments/fixture)" = retained'
docker compose stop
after="$(docker compose run --rm --no-deps --entrypoint sh app -ec 'sha256sum /data/app.db /data/attachments/fixture')"
test "$before" = "$after"
docker compose up -d --wait --wait-timeout 60

if docker compose run --rm --no-deps -e APP_LOGIN_MODE=oidc app; then
  echo "Unsupported login mode was accepted" >&2
  exit 1
fi
if docker compose run --rm --no-deps -e APP_PASSWORD_RESET_USER=nobody app; then
  echo "Password reset for a missing account was accepted" >&2
  exit 1
fi
if docker compose run --rm --no-deps -e APP_PUBLIC_URL=invalid app; then
  echo "Invalid public URL was accepted" >&2
  exit 1
fi
# Storage failures must stop startup rather than silently using another path.
if docker compose run --rm --no-deps -e APP_DATA_DIR=/missing/data app; then
  echo "Unwritable data directory was accepted" >&2
  exit 1
fi
docker compose down
