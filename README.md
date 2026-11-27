# Selfpush

A self-hosted service for sharing content between your own devices.
This implementation is a **deployment foundation with local sign-in and device
enrollment**: a Go HTTP server, embedded web pages, SQLite database, persistent
attachment directory, username/password accounts, and revocable device
credentials. Sharing and the production Android client are not implemented.
There is no public registration or personal-content API.
A disposable Android delivery test exposes one fixed synthetic item; it is not
the product inbox.

Do not store personal data yet. A healthy container means the foundation is
running, not that the planned product is ready. Serve any public instance only
over HTTPS through a reverse proxy.

## Run with Docker Compose

Requires Docker Engine and the Docker Compose v2 plugin on a Linux host.
Images are built for `linux/amd64` and `linux/arm64`.

After you manually push this code to `main`, the `Server` GitHub Actions
workflow checks the code and publishes:

```text
ghcr.io/mehyar-als/selfpush:latest
ghcr.io/mehyar-als/selfpush:main
ghcr.io/mehyar-als/selfpush:sha-<full-commit-sha>
```

In GitHub, enable Actions and allow the workflow to write packages. The
publishing job uses the built-in `GITHUB_TOKEN`; no registry password or SSH
secret is required by CI. If an existing GHCR package denies publication,
connect it to this repository and grant the repository Actions write access.
Images publish only after checks and the container smoke test succeed.
PRs and non-`main` branches are checked but never published.

Copy `compose.yaml` and `.env.example` to a directory on the Docker host;
the host does not need Git or Go. For a Linux shell:

```sh
cp .env.example .env
docker compose pull
docker compose up -d --wait --wait-timeout 60
docker compose ps
curl --fail http://localhost:8080/readyz
```

Open `http://localhost:8080` on the host. From another computer, use an SSH
tunnel, for example `ssh -L 8080:127.0.0.1:8080 user@your-host`, and open the
same local URL. The default published port binds only to host loopback.

New GHCR packages may be private. Either explicitly make this image public
in its package settings, or authenticate on the Docker host with a GitHub
username and a token allowed to read that package (`read:packages` for a
classic PAT). Supply the token interactively, not in Compose or `.env`:

```sh
docker login ghcr.io -u YOUR_GITHUB_USERNAME
```

Registry authentication is needed before `docker compose pull`.

### Configuration

Edit `.env` before starting:

| Variable | Default | Purpose |
|---|---|---|
| `APP_NAME` | `selfpush` | Compose project name; does not change application identity |
| `APP_IMAGE` | `ghcr.io/mehyar-als/selfpush:latest` | Published tag, commit tag, or image digest |
| `APP_PUBLIC_URL` | `http://localhost:8080` | Canonical origin; HTTPS required except on loopback |
| `APP_BIND_ADDRESS` | `127.0.0.1` | Host interface for the published port |
| `APP_PORT` | `8080` | Host port |
| `DATA_VOLUME` | `app-data` | Explicit persistent volume name; keep fixed after first deployment |
| `APP_LOGIN_MODE` | `local` | `local` for username/password sign-in, or `disabled` |
| `APP_PASSWORD_RESET_USER` | empty | Username to reset at next start; remove after use |

Use a unique `DATA_VOLUME` for each installation. Changing `APP_NAME` or
`APP_IMAGE` does not replace the data volume. Changing `DATA_VOLUME` points
the application at different storage. Run only one application instance per
volume and use local disk, not a network filesystem, for SQLite.

The container listens on `:8080` and uses `/data`. Direct Go runs can override
`APP_LISTEN_ADDR` and `APP_DATA_DIR`. `APP_LOGIN_MODE=oidc` and unknown modes
fail startup; there is no authentication fallback. With `disabled`, the sign-in
routes return 404. The canonical URL is validated at startup and is the only
cross-origin source trusted for form posts. Use an `https://` URL for any
non-loopback deployment so the session cookie is `Secure` and `__Host-` prefixed.

### Accounts

There is no public registration. On the first start with an empty database the
server logs a one-time setup code:

```sh
docker compose logs app | grep setup_code
```

Open `<APP_PUBLIC_URL>/setup`, enter the code, and choose the administrator
username and password (15 to 256 characters; a passphrase works well). The code
is held in memory only, is single-use, and is replaced on each restart until an
account exists. Afterwards `/setup` returns 404.

To reset a forgotten password, set `APP_PASSWORD_RESET_USER=<username>` in
`.env`, run `docker compose up -d`, read the new code from the logs, and set a
new password at `/setup`. Resetting signs out all of that user's sessions.
Then remove the variable and run `docker compose up -d` again. Startup fails if
the named user does not exist.

Passwords are hashed with Argon2id. Sessions use an opaque `HttpOnly` cookie,
are stored hashed, expire after 7 days of inactivity or 30 days in total, and
are rotated on sign-in. Sign-in allows 5 attempts per username per minute and
a burst of 20 per client address. Behind a reverse proxy every client shares the
proxy's address, so the address limit is effectively global; the server does not
trust forwarded headers.

### Devices

Signed-in users manage devices at `/devices`. **Generate enrollment key** shows
a single-use key as text, a QR code, and an **Open in the Selfpush app** link
(`selfpush://enroll?key=…&server=…`). A key expires after 10 minutes, can be
cancelled, and generating a new one replaces the user's pending key. Exchanging
it creates one device with its own bearer credential; the server stores only
SHA-256 hashes of keys and credentials and never logs either. Revoking a device
on the website, or the device revoking itself, makes later requests with its
credential fail with `401 DEVICE_REVOKED`. Key generation allows 5 per user and
then one every 30 seconds; exchange allows a burst of 10 per client address and
then one every 6 seconds (effectively global behind a proxy, as above).

Phone camera apps often refuse to open custom-scheme QR codes. On the phone
itself, open `/devices` in the browser, generate a key, and tap **Open in the
Selfpush app**, or type the server and key into the app. Any Android app can
claim the `selfpush` scheme, so the app shows the server from a link and enrolls
only after a tap; enroll only with keys from your own server. There are no live
connections yet, so revocation has none to close.

For private-network testing, bind to the host's private IP and use an existing
TLS reverse proxy with `APP_PUBLIC_URL=https://your-test-host.example`.
Alternatively, a proxy container on the same Compose network can reach
`app:8080`. Configure certificates and HTTPS at that proxy; do not directly
publish unencrypted HTTP to the internet. Authelia and a UnifiedPush
distributor are separate, optional services planned for later slices; neither
is needed now.

## Image updates and rollback

As selected, **image publication is automatic; container updates are manual**.
No host polling agent, Docker socket mount, deployment SSH access, automatic
commit, push, or merge is configured.

After your next manual push or merge to `main`, wait for the `Server`
workflow's publishing job to finish, then run on the Docker host:

```sh
docker compose pull
docker compose up -d --wait --wait-timeout 60
docker compose logs --tail=100 app
```

The named volume survives recreation. `latest` and `main` follow successful
`main` builds; `sha-<full-commit-sha>` identifies a specific build.
For reproducible deployments, pin `APP_IMAGE` to a commit tag or the manifest
digest shown in the publishing job's build summary.

For rollback, set `APP_IMAGE` to a previously working commit tag or digest
in `.env`, then run the same pull/up commands. A failed health check does
not automatically roll back. Newer database schemas are rejected; once
migrations change the schema, an older image may require its matching backup.

### Back up test storage

Stop the service before copying the whole volume, including SQLite sidecar
files and attachments. For example, on a Linux Docker host:

```sh
docker compose stop
docker compose run --rm --no-deps --entrypoint tar app -C /data -czf - . > data-backup.tar.gz
docker compose up -d --wait --wait-timeout 60
```

Keep the backup outside the repository. Do not proceed if the backup command
fails. To restore, stop the service, select a **new, empty** `DATA_VOLUME`
in `.env`, and run:

```sh
docker compose run --rm --no-deps -T --entrypoint tar app -C /data -xzf - < data-backup.tar.gz
docker compose up -d --wait --wait-timeout 60
```

Retain the original volume until the restored instance is verified.
`docker compose down` preserves data; `docker compose down --volumes` destroys
it. Never remove the volume to apply an ordinary image update.

## Local development

Requires Go 1.27.4 or newer. The SQLite driver is pure Go; no C compiler or external
database is required for ordinary builds. From PowerShell:

```powershell
go run .\cmd\server
# In another terminal:
Invoke-RestMethod http://localhost:8080/readyz
```

Defaults are `:8080`, `http://localhost:8080`, and `.\data`.
The Go executable does not read `.env`; Compose reads it.
Stop with Ctrl+C for graceful HTTP shutdown and database closure.

```powershell
go fmt ./...
go vet ./...
go test ./...
go build -o .\bin\app.exe .\cmd\server
go run golang.org/x/vuln/cmd/govulncheck@v1.10.0 ./...
go run github.com/rhysd/actionlint/cmd/actionlint@v1.7.12
```

CI additionally runs the race detector, builds the image, and tests non-root
startup with a read-only root filesystem, readiness, first-run setup code,
sign-in pages, cross-origin rejection, disabled content routes, invalid
settings, and database/file persistence through recreation.
The race detector requires a C compiler; ordinary builds do not.
Set the `Go checks` and `Container smoke test` checks as required in GitHub
branch protection if desired; this repository cannot enforce that locally.

Go, CI tools, action revisions, the Dockerfile frontend, and container images
used by the build are pinned for repeatable builds. When updating Go, update
both `go.mod` and the Docker builder image; the builder will not automatically
download another toolchain.
Check module updates with `go list -m -u all`. The
[SQLite driver](https://pkg.go.dev/modernc.org/sqlite) requires the exact
`modernc.org/libc` version in its own `go.mod`; CI checks this compatibility.
Update action SHAs and image digests explicitly when adopting newer releases.

To build locally with Docker:

```sh
docker build -t selfpush:dev .
```

Set `APP_IMAGE=selfpush:dev` in `.env`, then run `docker compose up -d --wait`.
Do not pull that local-only tag from GHCR.

### HTTP surface

| Request | Response |
|---|---|
| `GET /` | Status page with build revision and account state; no settings or secrets |
| `GET`, `POST /login` | Sign-in form; success sets the session cookie and redirects to `/` |
| `POST /logout` | Ends the current session |
| `GET`, `POST /setup` | First administrator or password reset with the logged one-time code; 404 when none is pending |
| `GET /api/v1/me` | `200 {"is_admin":…,"username":…}` for a valid session or device credential (devices also get a `device` object); otherwise `401 UNAUTHENTICATED` or `401 DEVICE_REVOKED` |
| `GET /devices` | Device list, pending enrollment key, and its QR code; redirects to `/login` when signed out |
| `POST /devices/enrollments`, `POST /devices/enrollments/{id}/cancel`, `POST /devices/{id}/revoke` | Web forms for generating and cancelling keys and revoking devices |
| `POST /api/v1/enrollments`, `DELETE /api/v1/enrollments/{id}` | Generate or cancel a key with a web session |
| `POST /api/v1/enrollments/exchange` | `{"key","name"}` → `201` with the device and its one-time-displayed bearer `token`; `401 ENROLLMENT_INVALID`, `410 ENROLLMENT_EXPIRED`/`ENROLLMENT_CANCELLED`/`ENROLLMENT_USED` |
| `GET /api/v1/devices`, `GET`, `DELETE /api/v1/devices/{id}` | List, read, or revoke the user's devices; a device credential may revoke only its own device |
| `GET /delivery-test` | Browser UI for sending a synthetic Android delivery hint |
| `GET /delivery-test.js` | Client-side test sender; the endpoint is not sent to or stored by Selfpush |
| `GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ` | Fixed synthetic test item, using the public spike token or an active device credential |
| `GET /healthz` | `200 {"status":"ok"}` when the HTTP process is alive |
| `GET /readyz` | `200 {"status":"ok"}` when the database connection responds; otherwise `503 {"status":"unavailable"}` |
| Unimplemented routes, including other `/api/v1/*` paths | `404 {"error":{"code":"NOT_FOUND","message":"Endpoint not available"}}` |

The delivery test token is public and provides no security. The test page sends
an unencrypted item ID directly from the browser to the HTTPS UnifiedPush
distributor. It does not create items or send personal content. See the
[spike instructions](spikes/android-delivery/README.md).

Health routes also accept `HEAD`. Readiness is a database connection probe,
not a continuous disk-capacity, attachment-integrity, or product-readiness test.
`app healthcheck` probes local `/readyz` without a proxy or registry access.
Storage is never served directly over HTTP. Cross-origin form posts are
rejected with 403 using Go's `http.CrossOriginProtection`.

## Implementation layout

`cmd/server` owns startup, shutdown, and the health-probe command.
`internal/app` owns validated configuration, SQLite initialization, HTTP
handlers, accounts, devices, and embedded web assets. `/data/app.db` and `/data/attachments`
share the persistent volume; settings have a reserved table but no editing API.
Schema migrations are an ordered list applied in one transaction; unknown future
versions are refused.

The product scope and remaining work are in [tasks/plan.md](tasks/plan.md)
and [tasks/todo.md](tasks/todo.md). Apart from the synthetic delivery fixture,
sign-in, and device management, the web shell exposes no content operations yet.
