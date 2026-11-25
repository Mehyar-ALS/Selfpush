#!/usr/bin/env bash
set -euo pipefail

docker compose config --quiet
docker compose up -d --wait --wait-timeout 60
test "$(docker inspect --format '{{.HostConfig.ReadonlyRootfs}}' "$(docker compose ps -q app)")" = true
test "$(curl --fail --silent http://127.0.0.1:8080/healthz)" = '{"status":"ok"}'
test "$(curl --fail --silent http://127.0.0.1:8080/readyz)" = '{"status":"ok"}'
curl --fail --silent http://127.0.0.1:8080/ | grep -q 'Not ready for personal data'
test "$(curl --silent --output /dev/null --write-out '%{http_code}' http://127.0.0.1:8080/api/v1/items)" = 404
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

if docker compose run --rm --no-deps -e APP_LOGIN_MODE=local app; then
  echo "Unsupported login mode was accepted" >&2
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
