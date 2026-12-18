# Selfpush reference

The full detail behind the [README](../README.md): every setting, route and
behavior. Written for agents and contributors; people setting up Selfpush
should start with the README.

A self-hosted service for sharing content between your own devices: a Rust
HTTP server with embedded web pages and SQLite, and an Android app in
`android/`. Accounts sign in with a password or through Authelia; there is no
public registration. Enrolled phones send and receive notes, links and files,
delivered through the app's own connection to the server or a UnifiedPush
distributor when one is installed, and paired phones mirror notifications and share SMS,
end-to-end encrypted. Scripts can send notes with automation tokens.

Running a server: see the [operations guide](operations.md) for TLS,
secrets, recovery, revoking access and what happens when data is lost.

Notes and links are stored unencrypted in the server database, so do not send passwords
or other sensitive data. Serve any public instance only over HTTPS through a
reverse proxy.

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

Versioned releases are on the repository's **Releases** page: each has the
signed Android app (`selfpush-v<version>.apk` for new releases; from v0.2.0,
the production app in `android/`; earlier
releases shipped the delivery spike) and tags the server image as
`ghcr.io/mehyar-als/selfpush:v<version>`, which `APP_IMAGE` can pin.
`docs/releasing.md` describes how releases are made.

APKs are published on GitHub only with releases. To try the delivery spike
or a development build, build it locally (see
`spikes/android-delivery/README.md`).

The production Android app is built in `android/` and ships in releases from
v0.2.0. It can sign in with
an enrollment key, receive pushes, and sign itself out when the device is
revoked. Without a UnifiedPush distributor app such as ntfy, it keeps its own
connection to the server open in a foreground service (a silent notification
shows while it is connected) and offers to run while the phone is idle; with
a distributor, it registers there and the connection stops. It shows received notes and links in an inbox that also
works offline, posts a notification with **Copy** (and **Open link** for
links) for each new item. Text
shared to **Selfpush** from any app is sent as a link (a single web address)
or a note to all devices or one device; sends made offline wait in the inbox
as "Sending…" and go out once the phone is online, and refused sends show the
server's reason with **Try again** and **Discard**. The `Android app` workflow
builds and tests it when a pull request or `main` changes `android/`,
`VERSION`, or the workflow. It keeps no APK; a local debug build installs as
"Selfpush Dev" (package `mby.selfpush.dev`) next to the release app.

Copy `compose.yaml` and `.env.example` to a directory on the Docker host;
the host does not need Git or Rust. For a Linux shell:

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
| `APP_LOGIN_MODE` | `local` | `local` for username/password sign-in, `oidc` for Authelia only, or `disabled` |
| `APP_PASSWORD_RESET_USER` | empty | Username to reset at next start (local mode); remove after use |
| `APP_OIDC_ISSUER` | empty | Authelia issuer URL, for example `https://auth.example.com`; required for `oidc` |
| `APP_OIDC_CLIENT_ID` | empty | Client ID registered in Authelia |
| `APP_OIDC_CLIENT_SECRET` | empty | Plain client secret; or set `APP_OIDC_CLIENT_SECRET_FILE` to a mounted file instead |
| `APP_OIDC_ALLOWED_GROUPS` | empty | Comma-separated groups allowed to sign in |
| `APP_OIDC_ADMIN_GROUPS` | empty | Comma-separated groups that make an account an administrator; they also allow sign-in |
| `APP_PUSH_ALLOW_PRIVATE_NETWORKS` | `false` | `true` lets devices register `http://` and private-address push endpoints, for a LAN-only distributor; leave off otherwise |
| `APP_PUSH_TITLES` | `true` | `false` turns push titles off. The server then stores every new push with an empty title, whoever sends it, and returns every push, older ones included, with `"title":""`; saved titles stay in the database and return when it is `true` again. The web composer leaves out its title field, `/api/v1/me` reports `"push_titles":false`, and the Android app and browser extension hide their title fields and any titles they kept |
| `APP_UPLOAD_MAX_MB` | `100` | Largest file a user can send, in MiB (1–10240) |
| `APP_UPLOAD_RETENTION_DAYS` | `30` | Days a sent file stays downloadable before its content is deleted (1–3650) |
| `APP_ENVELOPE_RETENTION_DAYS` | `7` | Longest an encrypted envelope waits for its recipient device before it is deleted (1–30) |

Use a unique `DATA_VOLUME` for each installation. Changing `APP_NAME` or
`APP_IMAGE` does not replace the data volume. Changing `DATA_VOLUME` points
the application at different storage. Run only one application instance per
volume and use local disk, not a network filesystem, for SQLite.

The container listens on `:8080` and uses `/data`. Local runs can override
`APP_LISTEN_ADDR` and `APP_DATA_DIR`. Unknown modes and incomplete OIDC
settings fail startup; there is no authentication fallback. With `disabled`,
the sign-in routes return 404. The canonical URL is validated at startup and is the only
cross-origin source trusted for form posts. Use an `https://` URL for any
non-loopback deployment so the session cookie is `Secure` and `__Host-` prefixed.

### Accounts

There is no public registration. On the first start with an empty database the
server logs a one-time setup code:

```sh
docker compose logs app | grep setup_code
```

Open `<APP_PUBLIC_URL>/setup`, enter the code, and choose the administrator
username and password (8 to 256 characters; a passphrase works well). The code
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

### Authelia sign-in

Selfpush is a confidential OpenID Connect client using the authorization code
flow with PKCE (S256). It was written against Authelia v4.39. Register the
client in Authelia's `configuration.yml`:

```yaml
identity_providers:
  oidc:
    clients:
      - client_id: 'selfpush'
        client_name: 'Selfpush'
        # authelia crypto hash generate pbkdf2 --variant sha512 --random --random.length 72 --random.charset rfc3986
        client_secret: '$pbkdf2-sha512$310000$...'
        public: false
        authorization_policy: 'two_factor'
        require_pkce: true
        pkce_challenge_method: 'S256'
        redirect_uris:
          - 'https://selfpush.example.com/auth/oidc/callback'
        scopes: ['openid', 'profile', 'groups']
        response_types: ['code']
        grant_types: ['authorization_code']
        id_token_signed_response_alg: 'RS256'
        access_token_signed_response_alg: 'none'
        userinfo_signed_response_alg: 'none'
        token_endpoint_auth_method: 'client_secret_basic'
```

Put the random secret printed by that command (not the digest) in
`APP_OIDC_CLIENT_SECRET`. The redirect URI is `<APP_PUBLIC_URL>/auth/oidc/callback`.

Accounts are keyed by the issuer and the token's `sub`, never by email or
username. The first sign-in of an allowed identity creates an account named
after `preferred_username` (with a `-2` style suffix if taken); it has no
password. Group membership is read from UserInfo on every sign-in: identities
outside `APP_OIDC_ALLOWED_GROUPS` and `APP_OIDC_ADMIN_GROUPS` are refused, and
when admin groups are set the administrator flag follows them on each sign-in.
Only ID tokens signed with asymmetric keys are accepted. Proxy identity headers
such as `Remote-User` are ignored.

To keep an existing password account and its devices, link it first:

1. Set the `APP_OIDC_*` variables but keep `APP_LOGIN_MODE=local`, then run
   `docker compose up -d`.
2. Sign in with the password and choose **Link Authelia account** on the home
   page. The Authelia account must be in an allowed group.
3. Set `APP_LOGIN_MODE=oidc` and run `docker compose up -d`. Sign in with
   Authelia; the linked account and its devices are unchanged.

In `oidc` mode the password form, `/setup`, and reset codes do not exist. If
Authelia is unreachable, sign-in fails with 503 until it returns; existing
sessions and device credentials keep working. Signing out ends the Selfpush
session only, not the Authelia session. Removing someone from a group blocks
their next sign-in but does not end existing sessions or revoke their devices;
disable the account or sign it out everywhere on its `/admin` page.

### Administration

Administrators see **Administration** on the home page. `/admin` lists the
accounts, shows the Compose settings read-only (the client secret is never
shown), and shows the 100 most recent audit entries. Each account's page
offers:

- **Disable account**: ends its sessions, cancels its pending enrollment keys
  and invitations, and blocks sign-in. Its devices get
  `403 ACCOUNT_DISABLED` but are not revoked; **Enable account** restores them.
- **Sign out everywhere**, **Revoke** for one device, and **Revoke all devices**.
- **Create link invitation** (when an OIDC provider is configured) for an
  account without an Authelia identity. The single-use code expires after one
  hour. Its owner opens `<APP_PUBLIC_URL>/link#<code>`, confirms the account
  name, and signs in to Authelia. This attaches the identity to the existing
  account without creating an account or a session, and works in both login
  modes. Link before the owner's first Authelia sign-in; otherwise that
  sign-in creates a separate empty account. An identity already linked to
  another account is refused, and accounts are never merged.
- **Unlink identity**. In `oidc` mode this also ends the account's sessions;
  administrators cannot unlink themselves there.
- **Delete** for an account that never had pushes or devices, such as one
  created by a premature Authelia sign-in. Delete it, then send a link
  invitation for the intended account.

In `local` mode administrators also create accounts. A new account is never an
administrator and has no password: the administrator sends its single-use
setup link (`<APP_PUBLIC_URL>/account/setup#<code>`, valid for 24 hours), and
its owner chooses a password there. A new code can be issued only while the
account is unused. Anyone signed in with a password can change it on the
**Account** page (`/account`, under **Manage account**) by entering the
current one; that signs out their other browser sessions but not their devices
or automation tokens. Forgotten passwords use the operator reset above, so an
administrator cannot take over someone else's account. Invitation and setup
codes travel in the URL fragment, which browsers do not send to the server,
and only their hashes are stored. Administrators cannot disable, sign out
everywhere, or delete their own account.

The audit log records account creation, setup, disabling and enabling, session
and device revocation, invitations, identity linking and unlinking, changes to
the administrator flag from Authelia groups, and operator setup and reset
codes. Each entry stores the actor, target, time, and client address, and is
kept for 400 days.

### Devices

Signed-in users manage devices at `/devices`. **Generate enrollment key** shows
a single-use key as text, a QR code, and an **Open in the Selfpush app** link
(`selfpush://enroll?key=…&server=…`). A key expires after 10 minutes, can be
cancelled, and generating a new one replaces the user's pending key. Exchanging
it creates one device with its own bearer credential; the server stores only
SHA-256 hashes of keys and credentials and never logs either. Revoking a device
on the website, or the device revoking itself, makes later requests with its
credential fail with `401 DEVICE_REVOKED`. While an administrator has disabled
the account, they fail with `403 ACCOUNT_DISABLED` instead. Key generation allows 5 per user and
then one every 30 seconds; exchange allows a burst of 10 per client address and
then one every 6 seconds (effectively global behind a proxy, as above).

Phone camera apps often refuse to open custom-scheme QR codes. On the phone
itself, open `/devices` in the browser, generate a key, and tap **Open in the
Selfpush app**, or type the server and key into the app. Any Android app can
claim the `selfpush` scheme, so the app shows the server from a link and enrolls
only after a tap; enroll only with keys from your own server. Revoking a device
also closes its live connections and cancels its unsent notes.

### Automation tokens

On `/automation`, **Create token** gives a script or service its own bearer
token (`spa_…`). It is shown once and stored hashed; each user can have 20,
each listed with when it was created and last used, and **Revoke** stops it
at once. A token can only send notes, links and files:

```sh
curl -X POST https://selfpush.example.com/api/v1/pushes \
  -H "Authorization: Bearer $SELFPUSH_TOKEN" \
  -H "Idempotency-Key: $(uuidgen)" \
  -H "Content-Type: application/json" \
  -d '{"type":"note","title":"Backup","body":"Finished","all_devices":true}'
```

A file goes in the three upload steps below, then as a file push. The token
sees only its own uploads, and cannot download files:

```sh
f=backup.log
auth="Authorization: Bearer $SELFPUSH_TOKEN"
id=$(curl -sf -X POST https://selfpush.example.com/api/v1/uploads -H "$auth" \
  -H "Content-Type: application/json" \
  -d "{\"file_name\":\"$f\",\"media_type\":\"text/plain\",\"size\":$(stat -c %s "$f")}" | jq -r .id)
curl -sf -X PUT "https://selfpush.example.com/api/v1/uploads/$id/content" -H "$auth" --data-binary @"$f"
curl -sf -X POST "https://selfpush.example.com/api/v1/uploads/$id/completion" -H "$auth" \
  -H "Content-Type: application/json" -d "{\"sha256\":\"$(sha256sum "$f" | cut -d ' ' -f 1)\"}"
curl -sf -X POST https://selfpush.example.com/api/v1/pushes -H "$auth" \
  -H "Idempotency-Key: $(uuidgen)" -H "Content-Type: application/json" \
  -d "{\"type\":\"file\",\"upload_id\":\"$id\",\"all_devices\":true}"
```

Every other API call with a token gets `403 TOKEN_SCOPE`. Pushes it sent show the token's name, as "Backup script
(automation)", even after it is revoked. Tokens of a disabled account get
`403 ACCOUNT_DISABLED`; deleting the account deletes them.

### Web layout

The public start page offers sign-in or first-time administrator setup.
On signed-in pages, choose your username in the top bar for **Manage account**,
**Appearance** (Auto, Light or Dark) and **Sign out**. When available, the
Authelia link or linked status appears here too. This panel uses a native
popover. Browsers without popover support show its contents in the header.

Signed-in pages use a sidebar above 52rem wide and bottom navigation at
smaller widths. They all share one content width (56rem), so headings stay in
place when switching tabs. The device table switches to labelled rows at 74rem.
The inbox scrolls between the header and composer, so expanding the title
or adding a file leaves the last push reachable. On screens at most 28rem
high, the whole page scrolls together. Navigation and sending work without
JavaScript. The paper plane stays still when reduced motion is requested.

Moving between pages cross-fades in 160 ms while the top bar, sidebar and
bottom navigation stay still (a cross-document view transition). The page's
head waits for `#content` to be parsed before the new page is shown
(`<link rel="expect" blocking="render">`). There is no transition when reduced
motion is requested, or in browsers without cross-document view transitions,
such as Firefox; they change pages at once.

Pages link their stylesheet, scripts and icons with the first 12 hex digits
of the file's SHA-256 (`/style.css?v=ab6a17333a5d`). A request with the
current value gets `Cache-Control: public, max-age=31536000, immutable`, so
after the first page the browser loads them from its cache without asking.
A changed file gets a new URL. Requests without `v`, or with an old value
after an update, keep the server's default `no-store`. Pages themselves stay
`no-store`, so after signing out the back button cannot show the inbox.
The browser tab and bookmarks show the emerald paper plane
(`/icon.svg`, with `/favicon.ico` at 16 and 32 px for browsers without SVG
icons); iOS home-screen shortcuts use `/apple-touch-icon.png` (180 px,
square, as iOS rounds the corners itself).

### Inbox

Signed-in users send notes and links at `/inbox`: an optional title (up to
200 characters; left out when `APP_PUSH_TITLES=false`) and a body (up to 10,000), to one device or all active
devices. Filling in the link field sends a link instead, and the body becomes
optional. A link must be an absolute `http` or `https` URL with a host, at
most 2,048 characters, without spaces or a username or password. The server
stores and shows it but never fetches it. The page lists recent notes and
links with each device's delivery state and updates live in other open tabs.

Pushes are grouped by day. Each row shows the kind, sender and time under
the title. On narrow screens these details can wrap and the message or
attachment uses the full width of the row. Once every recipient device
has a push, a check mark beside the time stands for
"Received by …" (the words are read out and shown on hover); the mark opens
the per-device list. While a push waits or has a problem, that summary is a
line of text below it. An account with no devices sees a link above the list
pointing to **Devices**. The delete button sits at the top right of each push;
with a mouse it shows on hover or keyboard focus. The heading carries a
**Live** status and **Clear history**.

Times come from the server in the browser's time zone, read from the `tz`
cookie that `app.js` writes (percent-encoded, such as `Europe%2FLondon`; an
unknown or missing zone shows UTC and says so). With JavaScript, times within
the last hour read "Just now" or "5 minutes ago", then the local clock, with
the full date and time on hover. They use the browser's first English
language (for example `en-GB` for a 24-hour clock) and update every 30
seconds.

The composer stays one line until it is used. The title switch and the note
that pushes are stored unencrypted appear while the note field (or the title)
has focus, holds text, or a file is chosen; on screens up to 52rem wide the
device choice appears then too. Browsers without `:has()` always show all of
it.

With JavaScript, the page enhances its forms without changing what they
send:

* **Send** posts the same form in the background. The composer empties at
  once and the focus stays in the note field. If the server takes longer than
  150 ms, or a file is attached, a "Sending…" row appears at the top of the
  list, with upload progress for a file; the server's copy then replaces it.
  If the send fails, the text and file come back, with the server's message
  (or a connection message) below the field. The form's idempotency key comes
  from the server's answer, so a retried send cannot arrive twice. One send
  runs at a time.
* **Delete** replaces the push at once with "Deleted from all your devices"
  and **Undo**. The server deletes it 5 seconds later. The time stands still
  while the pointer is over the row or focus is in it, and resumes with at
  least 1.5 seconds left. Leaving the page or hiding the tab deletes at once.
  Deleting with the keyboard moves the focus to **Undo**. If the server
  refuses, the push comes back. Without JavaScript, the button opens a
  confirmation instead.
* A pasted image or file, or a file dropped anywhere on the page, is attached
  (one at a time; pasted text stays text). The chosen file shows as a chip
  with a button to remove it.
* `/` focuses the search, `c` focuses the note field, and Escape closes an
  open menu. Ctrl or Cmd with Enter sends. Search filters the loaded pushes.
  When none match, **Clear search** restores the list and returns focus to
  the search field. If the selected source is empty, **Show all pushes**
  opens the unfiltered inbox.
* Live updates swap in the server's list without moving what is being read or
  losing focus, and new pushes fade in (and slide down when motion is
  allowed).

The form can also send one file, up to `APP_UPLOAD_MAX_MB` (100 MiB by
default), with an optional title and note; a push carries a link or a file,
not both. Files are stored under `/data/attachments` and can be downloaded by
the sender, the recipient devices, and the signed-in user's web inbox. They
are always served as downloads (`application/octet-stream`,
`Content-Disposition: attachment`) and never shown inline. After
`APP_UPLOAD_RETENTION_DAYS` (30 by default) the content is deleted; the push
stays and is shown as **expired and deleted**. Unfinished uploads are removed
after 24 hours.

Devices upload in three steps: reserve with `POST /api/v1/uploads`, send the
bytes with `PUT /api/v1/uploads/{id}/content`, then confirm the SHA-256 with
`POST /api/v1/uploads/{id}/completion`. The finished upload is sent with
`POST /api/v1/pushes` and `"type":"file"`. A user can have at most 16
unfinished uploads. Behind a reverse proxy, raise its request body limit to
at least the upload limit (for example nginx `client_max_body_size 100m;`)
and allow slow transfers; the server itself drops a transfer only after one
minute without data.

Delivery works in two steps, so the push service never sees the note:

1. The enrolled app registers its UnifiedPush endpoint with
   `PUT /api/v1/devices/{id}/push-endpoint`. `/devices` then shows
   **Push registered.**
2. When a note is sent, the server's outbox posts `{"push_id":"…"}` to that
   endpoint (`TTL` 24 hours, `Urgency: high`). The app then fetches the note
   with its device credential, which marks it **Received by device**.

Network errors, `429`, and `5xx` responses are retried with backoff for up to
24 hours; other `4xx` responses fail at once. A `404` or `410` from the push
service also clears the endpoint, and the device must register again. A
device without an endpoint is shown as **Waiting for the device**
until it fetches the note over Selfpush's own connection; registering later
does not resend earlier notes. By default only HTTPS
endpoints on public addresses are accepted, and the check is repeated at
connect time. Logs never contain endpoints or note text.

Sending allows a burst of 30 notes per user and then one every 2 seconds.
Every send carries an `Idempotency-Key`; a retry with the same key and content
returns the original note instead of a duplicate. Keys are kept for 7 days.
Pushes are kept until someone deletes them: one at a time or all at once on
the website, or by swiping in the app. A deleted push loses its text and file at
once; an empty row stays until its events expire, so every device learns of the
deletion. Change events, used by
`/api/v1/events` to catch up after a disconnect, are kept for 30 days; an older
cursor gets `410 CURSOR_EXPIRED` and the client reloads the list.

For private-network testing, bind to the host's private IP and use an existing
TLS reverse proxy with `APP_PUBLIC_URL=https://your-test-host.example`.
Alternatively, a proxy container on the same Compose network can reach
`app:8080`. Configure certificates and HTTPS at that proxy; do not directly
publish unencrypted HTTP to the internet. Authelia and a UnifiedPush
distributor are separate, optional services; neither is needed for password
sign-in.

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

### Copy the data volume

Selfpush has no built-in backup; its data is disposable (see the
[operations guide](operations.md#data-and-backups)). To keep a copy
anyway, stop the service before copying the whole volume, including SQLite sidecar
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

## Server image

The root Dockerfile builds the server from `server/`. The build stage uses
cargo-zigbuild to cross-compile static musl binaries. The Alpine runtime runs
as user `10001`, stores data in `/data`, listens on port `8080` and checks
readiness with `app healthcheck`.

The Server workflow publishes `:latest`, `:main` and `:sha-<commit>`.
The Release workflow adds `:v<version>` to the same image.
The old `:rust`, `:v<version>-rust` and `:sha-<commit>-rust` tags remain
available and receive no further updates.

To build a local image, run this from the repository root:

```sh
docker build -t selfpush:dev .
```

Set `APP_IMAGE=selfpush:dev` in `.env`, then run `docker compose up -d --wait`.

## Local development

The server requires Rust 1.97 or newer and a C compiler for bundled SQLite.
From the repository root, run:

```sh
cd server
cargo fmt --check
cargo clippy --all-targets --locked -- -D warnings
cargo test --locked
cargo build --locked --bin selfpush
cargo run --bin selfpush
```

The defaults are `:8080`, `http://localhost:8080` and `./data` in the current
directory. Set environment variables in the shell for a local run. Compose
reads `.env`. Check readiness at `http://localhost:8080/readyz` and stop with
Ctrl+C for graceful shutdown.

The `Rust checks` job checks formatting, Clippy and tests on stable Rust.
The `Container smoke test` job checks local and OIDC startup, readiness,
sign-in, cross-origin rejection, invalid settings and data persistence
through container recreation. Both jobs must pass before publication.

### Regression suite

The 477 recorded HTTP cases in `server/cases` cover response status, headers,
bodies and database effects. From the repository root, build the debug binary
with the default version (`dev`) and replay the suite with Bash, the `sqlite3`
command and `rust-anything` installed:

```sh
cargo build --locked --manifest-path server/Cargo.toml --bin selfpush
bash server/fixture/replay.sh
```

The script runs `rust-anything app replay . --build server/fixture/run.sh` in
a temporary directory with the case layout required by rust-anything 5.1.1.
The admin page displays the absolute data directory. In the temporary copies,
the script replaces that recorded path with the directory used by this run.
The fixture resets its database from `server/fixture/template`.

### Android app

The app uses Material 3 with emerald accents and system, light, dark and
black themes. Reading and form columns stay centered up to 640 dp wide.
Sign-in and the empty inbox use the same paper plane as the website.

Tap the device name at the top of the inbox to choose a device or source.
**All**, **Notes**, **Links** and **Files** narrow that selection, including
queued and failed sends. The four choices share one row, or two rows when
the available width is below 248 dp times the system font scale. Each target
is at least 48 dp high. **All** keeps the chosen device. If nothing
matches, **Reset filters** restores all devices and types. The menu for
clearing the entire inbox appears only in the unfiltered inbox with saved
pushes. Individual swipe actions still work in filtered views.

In **Send**, tap the recipient row to choose a destination. The optional
title and note share a writing area. When the server turns off titles, only
the note field appears. The photo and file pickers stay beside **Send**
above the keyboard. In **Devices**, tap a device row in the share colors
section to change its shortcut color.

**Motion and feel.** The app uses the Material 3 Expressive theme and its
expressive motion scheme (springs). Screens follow Material transitions:
a short shared-axis slide when going deeper into a tab and back, a fade
through between tabs, and a container transform when a push opens (its
card grows into the push's screen and shrinks back on Back, including
predictive Back). Inbox rows fade in and out and slide into place when
pushes arrive, are removed or are filtered; a queued push's card opens up
smoothly when its send fails. The **Send** button shrinks to its icon once
the inbox scrolls. Waits use the expressive loading indicator, also in
pull to refresh. With **Remove animations** on in Android's settings,
transitions are instant.

Haptics: a tick when a swipe passes the point where letting go removes or
deletes a push, and when a pull to refresh starts; a confirm when **Send**
or the share sheet queues a push, and when the clipboard tile sends.

**Launch screen.** The app icon on the theme's background color (light or
dark) stays until the app knows whether to show sign-in or the inbox, so
no blank frame shows first.

**Quick Settings tile.** **Send clipboard** sends the text on the
clipboard to all devices in one tap, as a link if it is a web address
(the same rules as sharing text). A short message says whether it was
queued, or that the clipboard holds no text, the text is too long, or the
phone is not signed in. On a locked phone the tile asks to unlock first.
It opens an invisible activity for a moment, because Android lets only
the app in front read the clipboard; Android may also show its own
"pasted from your clipboard" message.

**Home-screen widget.** **Recent pushes** lists up to 20 of the newest
pushes in the inbox, each with its title, a preview (a link shows its
site), where it came from and how long ago. Tap a push to open it in the
app, or the pencil to write a new one. On Android 15 and newer the widget
picker shows a preview with two sample pushes. It follows the app's
colors in light and dark mode, shows a sign-in message while signed out,
and redraws while the app runs whenever the inbox changes. It is
resizable from 2×2 cells up.

`android/` needs JDK 21 or newer (the Robolectric unit tests run Android 37
on the JVM) and an Android SDK (`ANDROID_HOME` or
`local.properties`). The Android Gradle Plugin downloads the missing SDK
platform (Android 37.2) and build tools once the SDK licenses are accepted.

```powershell
cd android
.\gradlew.bat build          # unit tests, Android Lint, debug and release builds
.\gradlew.bat installFossDebug
```

Versions are pinned in `android/gradle/libs.versions.toml`, and shared build
settings live in the `android/build-logic` convention plugins. The app ID
comes from `selfpush.applicationId` in `android/gradle.properties`; debug
builds add `.dev`. The version name and code come from the root `VERSION`
file. Release builds are signed only when `SELFPUSH_RELEASE_KEYSTORE` and
`SELFPUSH_RELEASE_KEYSTORE_PASSWORD` are set (key alias `selfpush`).

The app accepts only `https://` servers. Debug builds also accept `http://`
for localhost and private-network addresses, so an emulator can enroll
against a server on the development machine through
`adb reverse tcp:8080 tcp:8080` and `http://localhost:8080`. On networks
where Android's connectivity check fails (some corporate proxies), Android
reports the network as only partly working and the app waits to upload its
push endpoint until the network passes the check.

### Browser extension (Firefox and Chrome)

`extension/` is one Manifest V3 extension for Firefox 140 or newer (142 on Android) and Chrome
137 or newer (also Chromium, Edge and Brave). It joins the account as a
device, sends from the browser and receives pushes sent to it. After pairing
with a phone, it also reads and sends that phone's texts and shows its
mirrored notifications ([ADR 0003](adr/0003-browser-extension-as-a-paired-device.md)).
Firefox runs
`background.js` as an event page (`background.scripts`) and Chrome as a
module service worker (`background.service_worker`); each ignores the other
key, so `web-ext lint` reports one expected warning about `service_worker`,
and one about `offscreen`, which the Firefox package leaves out. It has no build
step or dependencies: Firefox loads the files as they are.

The popup and extension tabs follow the browser’s light or dark theme.
They share the website’s paper plane and emerald accent. The popup groups
**This page** and **A note** as keyboard-accessible radio buttons, displays
the destination just above **Send** and keeps **Settings** in the header.
Ctrl or Cmd with Enter in the note field sends the push. The button changes
to **Sending…** and then **Sent** with a check mark. If the send fails,
the popup shows the error and enables **Send** again.
Phone shortcuts appear below the send controls when sharing is enabled.
If the background process cannot report sharing status, the popup still
offers page, note and file sending.

- **Connect**: on the website, **Devices** → **Add a device**, then paste the
  key (and the server address) or the **Open in the Selfpush app** link into
  the extension's settings page. Firefox asks once for access to that server;
  it is the only site the extension reads or writes.
- **Send**: the toolbar popup sends **This page** (the current page as a link)
  or **A note** (an optional title and a note), to all devices or one. On a
  browser page, such as the new tab page, only **A note** is available.
  The **To** menu opens with the devices the server listed last time and the
  last device sent to already chosen; the server's current list then replaces
  them, keeping a choice made meanwhile. Signing out forgets the list.
  **Send files…** opens `send.html` in a tab, because Firefox closes the popup
  when a file picker opens. That page sends files (chosen, or dropped anywhere
  on the page), a note, or both. The list below the file picker shows each
  file by name. **Remove** takes one file out before sending and moves focus
  to the next removal button, the previous button or the empty picker.
  As in the Android app, each file arrives as a separate push. The title
  and note go with the first file. Each file goes
  through the upload steps (reserve, `PUT` the bytes, confirm the SHA-256) and
  then a `"type":"file"` push. The browser reads each file into memory to hash
  it, so a file that does not fit fails with "The browser could not read this
  file". When the server answers `RATE_LIMITED`, the page waits 2 seconds and
  tries again, up to 5 times, with the same idempotency key. After a failure,
  the page keeps only the files that were not sent. The tab asks before it
  closes during a send. The right-click menu sends a page, a
  link, or selected text (as a note ending with the page address) to all
  devices; the outcome shows as ✓ or ! on the toolbar button.
- **Receive**: pushes sent to the browser (to it, or to all devices) show as
  notifications while the browser is open. Links also open in a background tab
  unless **Open links sent here in a new tab** is turned off; clicking the
  notification goes to the link's tab, or to the inbox for notes and files.
  The extension reads `/api/v1/live` while the browser keeps its background
  awake, and `/api/v1/events` every 30 seconds otherwise, so a push can take
  up to half a minute. Reading a push marks it delivered for the sender.
  Pushes sent while the browser was closed show when it starts again.
- **Disconnect** on the settings page removes the browser from the account.
- **Titles**: the popup and `send.html` read `/api/v1/me` and hide the title
  field while `push_titles` is `false`. They keep the last answer in extension
  storage, so the field is right as the page opens, and change it if the
  server's answer differs.
- **Version**: the settings page shows the extension's own version (from
  `manifest.json`, separate from the release version) in its credit line.
  A browser revoked on the website forgets its credential at its next send.
  Disconnecting also deletes the browser's keys, its pairings and the texts
  it holds.
- **Pair with a phone**: under **Your phones** on the settings page, choose
  **Pair with a phone**. On the phone, open **Your devices** → **Scan a code**
  and scan the code. Both show six words; if they match, choose **Same words on both
  devices**. The code expires after a few minutes, and the page checks for the
  phone every 2 seconds. Devices that a paired device vouches for (ADR 0002)
  are accepted without pairing, and the browser shows a notification for each.
  **Forget** removes one device's pairing; a device whose keys changed must be
  forgotten and paired again.
- **Texts**: when a paired phone turns on **Share SMS with my other phones**,
  each new text shows as a notification with **Reply** and, when the text
  holds a one-time code, **Copy code**. Firefox shows no buttons, so a click
  copies the code, or opens the conversation when there is none. The popup
  then shows **Texts**, which opens `texts.html`: the phone's conversations,
  a search for contacts, a conversation's messages with **Show older messages**,
  and a form to send a text (with a SIM choice on dual-SIM phones). The page
  asks the phone for each list and waits up to 2 minutes for the answer.
  When a text fails, a notification says why.
- **Phone notifications**: with **Show notifications from my
  phones** turned on in the settings, notifications that a paired phone
  mirrors show in the browser with the phone's actions (at most two buttons,
  plus **Dismiss**). The popup then shows **Phone notifications**, which opens
  `notifications.html`: every live mirrored notification, with all its
  actions, reply fields for actions that take text, and **Dismiss**.
  Turning the setting off closes them.

Texts and mirrored notifications travel as end-to-end encrypted envelopes
(`/api/v1/crypto/*`). The browser reads its envelopes after each push sync,
so they arrive as fast as pushes. They stay in `storage.session`, which the
browser keeps in memory only: closing the browser forgets them, and the
texts page shows only texts from the last 24 hours (at most 200). The private
keys are non-extractable WebCrypto keys in IndexedDB; the pairings, the
outgoing queue and the sharing phones' SIMs are in `storage.local` under
`e2ee`. Pages ask the background page through `runtime.sendMessage` with
`{to: "background", op}`: `sharing` (the sharing phones and the mirror
setting), `query`, `send`, `act`, `mirror` and `sync`. The background page
tells open pages of each change with `{from: "background", type}`.

Other permissions: `storage`, `contextMenus`, `activeTab` (the popup reads
only the tab it was opened on), `notifications`, `alarms` (the 30-second
check), `clipboardWrite` (**Copy code**) and, on Chrome only, `offscreen`: a
service worker cannot reach the clipboard, so a hidden page copies the code
and closes. The credential is a device token, as on a
phone; the extension never sees a password. Requests from the extension carry
its own `moz-extension://` origin, so the server skips its cross-origin check
for requests with an `Authorization` header and for the key exchange; pages
that rely on the session cookie keep it.

```sh
cd extension
node --test test/     # unit tests (Node 22 or newer)
```

`bash package.sh` (or `npm run build`) writes
`dist/selfpush-firefox-v<version>.zip`, the file to upload to
addons.mozilla.org for signing (unlisted: Mozilla signs it and the signed
`.xpi` is attached to the release as `selfpush-firefox-v<version>.xpi`), and
`dist/selfpush-chrome-v<version>.zip`, the release's Chrome download, without
the Firefox-only manifest keys. `<version>` is the release version from the
repository's `VERSION` file, as in the APK's name. The Firefox package leaves out the `offscreen`
permission and `offscreen.html`.

For development, load the folder itself: in Firefox open
`about:debugging#/runtime/this-firefox` → **Load Temporary Add-on…** →
`extension/manifest.json` (it stays until Firefox restarts); in Chrome use
**Load unpacked** on `extension/` (Chrome then notes the unrecognized
`browser_specific_settings` key, which is harmless).

### HTTP surface

| Request | Response |
|---|---|
| `GET /` | Status page with build revision and account state; no settings or secrets |
| `GET`, `POST /login` | Sign-in page; in local mode the form sets the session cookie and redirects to `/`. In `oidc` mode only `GET` exists and links to Authelia |
| `POST /logout` | Ends the current session |
| `GET /account` | The signed-in account: name and, in local mode, the password change form |
| `POST /account/password` | Local mode only: change the signed-in account's password with the current one; ends its other browser sessions |
| `GET`, `POST /setup` | Local mode only: first administrator or password reset with the logged one-time code; 404 when none is pending |
| `GET /auth/oidc/login` | `oidc` mode: redirects to Authelia |
| `GET /auth/oidc/link` | Local mode with OIDC settings: links the signed-in account to an Authelia identity |
| `GET /auth/oidc/callback` | Authelia redirect target; finishes sign-in or linking |
| `GET /api/v1/me` | `200 {"is_admin":…,"push_titles":…,"username":…}` (`push_titles` is `APP_PUSH_TITLES`) for a valid session or device credential (devices also get a `device` object); otherwise `401 UNAUTHENTICATED` or `401 DEVICE_REVOKED` |
| `GET /devices` | Device list, pending enrollment key, and its QR code; redirects to `/login` when signed out |
| `POST /devices/enrollments`, `POST /devices/enrollments/{id}/cancel`, `POST /devices/{id}/revoke` | Web forms for generating and cancelling keys and revoking devices |
| `POST /api/v1/enrollments`, `DELETE /api/v1/enrollments/{id}` | Generate or cancel a key with a web session |
| `POST /api/v1/enrollments/exchange` | `{"key","name"}` → `201` with the device and its one-time-displayed bearer `token`; `401 ENROLLMENT_INVALID`, `410 ENROLLMENT_EXPIRED`/`ENROLLMENT_CANCELLED`/`ENROLLMENT_USED` |
| `GET /api/v1/devices`, `GET`, `DELETE /api/v1/devices/{id}` | List, read, or revoke the user's devices; a device credential may revoke only its own device. Revoking a device also removes its registered public keys |
| `PUT /api/v1/devices/{id}/color` | Any of the user's devices or a web session: `{"color":"red"}`, one of `emerald`, `blue`, `purple`, `pink`, `red`, `orange`, `gold`, `teal`, `slate` → `204`; device lists then carry it as `color`, which is left out until one is set; `400 INVALID_COLOR`, `404 NOT_FOUND` |
| `PUT /api/v1/devices/{id}/settings` | The device itself only: reports `{"mirror","mirror_apps","receive_mirrored","share_sms"}` for the Devices tab → `204`. `400 INVALID_SETTINGS` when a field is missing or wrong, `403 FORBIDDEN` for web sessions and other devices. `GET /api/v1/devices` then includes `settings` |
| `PUT`, `DELETE /api/v1/devices/{id}/push-endpoint` | Device credential only, for its own device: `{"endpoint":"https://…"}` → `204`; `400 INVALID_PUSH_ENDPOINT`, `403 FORBIDDEN` |
| `PUT /api/v1/devices/{id}/crypto-keys` | Device bearer credential only, for its own device: `{"encryption_public_key":"…","signing_public_key":"…"}` with two raw 32-byte keys in unpadded base64url → `204`; same-key retries succeed; `400 INVALID_REQUEST`/`INVALID_PUBLIC_KEY`, `401 UNAUTHENTICATED`/`DEVICE_REVOKED`, `403 ACCOUNT_DISABLED`/`FORBIDDEN`, `404 NOT_FOUND`, `409 CRYPTO_KEYS_ALREADY_REGISTERED`/`CRYPTO_KEY_IN_USE`. The Android app and the browser extension are the supported clients; the server does not detect client platform |
| `GET /api/v1/crypto/roster` | Device bearer credential only. Works for every account; each account sees only its own devices. Returns `server_instance_id` and all active devices in `devices[]`; registered keys and IDs (`encryption_public_key`, `encryption_key_id`, `signing_public_key`, `signing_key_id`) appear when present, and `vouches[]` lists other devices' vouches for each (`by`, `signature`). `crypto_ready` means keys are registered, not that a device is trusted; trust requires QR pairing or a vouch the client checks. `401 UNAUTHENTICATED`/`DEVICE_REVOKED`, `403 ACCOUNT_DISABLED`/`FORBIDDEN` |
| `PUT /api/v1/crypto/vouches/{id}` | Device bearer credential only: the device's vouch for another active device of the account, `{"signature":"…"}` (64 bytes, unpadded base64url) → `204`; storing again replaces it. Both devices need registered keys. The server does not check the signature. Revoking either device deletes the vouch. `400 INVALID_REQUEST`/`INVALID_SIGNATURE`, `404 NOT_FOUND`, `409 CRYPTO_NOT_READY` |
| `POST /api/v1/crypto/pairing-messages` | Device bearer credential only: `{"to":"dev_…","body":"…"}` with an opaque body of 1 to 2,048 bytes in unpadded base64url, for another active device of the account → `204`. Messages expire after 10 minutes; at most 8 wait per device. `400 INVALID_REQUEST`, `404 NOT_FOUND`, `429 PAIRING_MAILBOX_FULL` |
| `GET /api/v1/crypto/pairing-messages` | Device bearer credential only: returns `{"messages":[{"from","body"}]}`, oldest first, and deletes them |
| `POST /api/v1/crypto/envelopes` | Device bearer credential only: `{"message_id":"…","expires_at":<unix>,"envelopes":[{"to":"dev_…","body":"…"}]}` with a 16-byte message ID and opaque bodies (up to 32 KiB each, 1–64 distinct other devices of the account) in unpadded base64url → `204`. All or nothing; the exact same send again also returns `204` and is not stored twice. Recipients get a content-free push. `400 INVALID_REQUEST`, `409 RECIPIENT_UNAVAILABLE`/`ENVELOPE_CONFLICT`/`CRYPTO_NOT_READY` |
| `GET /api/v1/crypto/envelopes` | Device bearer credential only: `{"envelopes":[{"id","from","message_id","expires_at","body"}]}`, unexpired, oldest first |
| `DELETE /api/v1/crypto/envelopes/{id}` | Device bearer credential only, for the recipient: acknowledges and deletes the envelope → `204`; `404 NOT_FOUND` |
| `GET /admin`, `GET /admin/accounts/{id}` | Administration pages; `404` for non-administrators |
| `POST /admin/accounts/{id}/…` | Administrator forms: `disable`, `enable`, `sessions/revoke`, `devices/revoke`, `devices/{device}/revoke`, `link-invite`, `invites/{invite}/cancel`, `unlink`, `delete`; in local mode also `POST /admin/accounts` and `password-invite` |
| `GET`, `POST /link` | Redeem a link invitation (when an OIDC provider is configured) |
| `GET`, `POST /account/setup` | Choose the first password with a setup code (local mode) |
| `GET /code.js` | Moves an invitation code from the URL fragment into the form |
| `GET`, `POST /inbox` | Inbox page and its send form (multipart, with an optional `file`); redirects to `/login` when signed out. `413` for a file over the limit, `422` for a file and a link together |
| `GET /inbox.js` | Live-update script for the inbox page |
| `POST /api/v1/pushes` | `{"type":"note","title","body","device_ids":[…]}` or `"all_devices":true` (every other active device; with none, the push reaches only the web inbox), or `{"type":"link","url","title","body",…}` with an optional body, with an `Idempotency-Key` header → `201`, or `200` with `Idempotent-Replayed: true` for a retry; `400 INVALID_REQUEST`/`INVALID_RECIPIENT`/`IDEMPOTENCY_KEY_REQUIRED`, `422 IDEMPOTENCY_KEY_REUSED`, `429 RATE_LIMITED`. With the upload endpoints, the only ones an automation token may call; its pushes have `"sender":{"kind":"automation","name":"…"}` |
| `POST /api/v1/pushes` with a file | `{"type":"file","upload_id","title","body",…}` for a completed upload; the push gets a `file` object (`id`, `name`, `media_type`, `size`, `sha256`, `expires_at`, `expired`, `content_url`); `409 UPLOAD_NOT_READY` |
| `POST /api/v1/uploads` | `{"file_name","media_type","size"}` → `201` with `Location` and the upload (`id`, `state`, `expires_at`, `content_url`); `413 FILE_TOO_LARGE`, `429 TOO_MANY_UPLOADS` |
| `GET /api/v1/uploads/{id}` | The user's upload and its `state` (`reserved`, `uploaded`, `complete`, `attached`, `expired`) |
| `PUT /api/v1/uploads/{id}/content` | Raw file bytes → `200` with the upload and its `sha256`; `400 SIZE_MISMATCH`/`UPLOAD_INCOMPLETE`, `409 UPLOAD_STATE`/`UPLOAD_IN_PROGRESS`, `410 UPLOAD_EXPIRED`, `507 STORAGE_FAILED` |
| `POST /api/v1/uploads/{id}/completion` | `{"sha256"}` → `200`; repeats are idempotent. `422 CHECKSUM_MISMATCH` deletes the bytes so they can be sent again |
| `GET /api/v1/attachments/{id}/content` | File download for the sender, recipient devices, and web sessions, with `Range` and `ETag` support; `404 NOT_FOUND` when not visible, `410 ATTACHMENT_EXPIRED` after retention. Expiry sends a `push.updated` event |
| `GET /api/v1/pushes?limit=&before=` | Newest notes first (up to 100 per page) with a `cursor` for `/api/v1/events`. A device sees only notes it sent or received |
| `GET /api/v1/pushes/{id}` | One note or link with its recipients (`url` only on links; `sent_at` and `fetched_at` per recipient); the recipient device's first read marks it received |
| `DELETE /api/v1/pushes/{id}` | Deletes the push for every device and the server, with its file and any hints still queued → `204`, also when it was already deleted; `404 NOT_FOUND` for a push the caller cannot see. Other devices learn of it from a `push.deleted` event. Not for automation tokens |
| `DELETE /api/v1/pushes?until=` | Deletes, for every device, the pushes the caller can see that were sent at or before `until` (RFC 3339, such as the newest `created_at` shown), so a push that arrives meanwhile stays → `{"deleted":n}`; `400 INVALID_REQUEST` without a valid `until` |
| `GET /api/v1/devices/{id}/waiting` | The device itself only: `{"pushes":n}`, how many pushes to it it has not fetched, without fetching them. A phone still locked after a reboot uses it to say that pushes wait. `403 FORBIDDEN` for web sessions and other devices |
| `GET /api/v1/events?cursor=` | Changes after the cursor, up to 100 per page; `410 CURSOR_EXPIRED` when too old. Each event has a `type` (`push.created`, `push.updated` or `push.deleted`) and the push's current state; every event of a deleted push says `push.deleted` and carries an empty note with no recipients |
| `GET /api/v1/live` | Server-sent events: `event: changed` means read `/api/v1/events`. At most 16 streams per user (`429 TOO_MANY_STREAMS`); ends on sign-out, session expiry, or device revocation |
| `GET /delivery-test` | Browser UI for sending a synthetic Android delivery hint |
| `GET /delivery-test.js` | Client-side test sender; the endpoint is not sent to or stored by Selfpush |
| `GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ` | Fixed synthetic test item, using the public spike token or an active device credential |
| `GET /style.css`, `/app.js`, `/inbox.js`, `/code.js`, `/delivery-test.js`, `/favicon.ico`, `/icon.svg`, `/apple-touch-icon.png` | Embedded web files; cached for a year with the current `?v=` version (see Web layout), otherwise `no-store` |
| `GET /healthz` | `200 {"status":"ok"}` when the HTTP process is alive |
| `GET /readyz` | `200 {"status":"ok"}` when the database connection responds; otherwise `503 {"status":"unavailable"}` |
| Unimplemented routes, including other `/api/v1/*` paths | `404 {"error":{"code":"NOT_FOUND","message":"Endpoint not available"}}` |

The delivery test token is public and provides no security. The test page sends
an unencrypted item ID directly from the browser to the HTTPS UnifiedPush
distributor. It does not create items or send personal content. See the
[spike instructions](../spikes/android-delivery/README.md).

Health routes also accept `HEAD`. Readiness is a database connection probe,
not a continuous disk-capacity, attachment-integrity, or product-readiness test.
`app healthcheck` probes local `/readyz` without a proxy or registry access.
Storage is never served directly over HTTP. Cross-origin form posts are
rejected with 403.

Connection limits: a client has 5 seconds to send the request headers (at
most 16 KiB; more gets `431`), 15 seconds to send the whole request, and the
server has 15 seconds to write the response. An idle keep-alive connection
closes after 60 seconds. File transfers are exempt while they keep moving:
uploads (`PUT /api/v1/uploads/{id}/content` and the inbox form's file) and
downloads close only after a minute without data, and an upload may then still
write its response. The live stream has no read limit, and each event must be
written within 10 seconds. On shutdown, open requests have 10 seconds to
finish; push hints still being sent are dropped and retried after the restart.

## Implementation layout

`server/src/main.rs` starts the `selfpush` binary. `server/src/cli.rs` handles
startup, shutdown and the health check. `server/src/net.rs` validates network
addresses. The `web` module in `server/src/web.rs` and `server/src/web/` handles
configuration, SQLite, HTTP requests, accounts and devices. The binary embeds
templates, CSS and scripts from `server/web/`. `/data/app.db` and `/data/attachments`
share the persistent volume; settings have a reserved table but no editing API.
Schema migrations are an ordered list applied in one transaction; unknown future
versions are refused.

The product scope and remaining work are in [tasks/todo.md](../tasks/todo.md).
Apart from the synthetic delivery fixture,
sign-in, device management, notes, links, and files, the web shell exposes no
content operations yet. The outbox runs inside the server process and resumes
pending deliveries after a restart. A sweep in the same process deletes
expired files, abandoned uploads, and leftover temporary files.
