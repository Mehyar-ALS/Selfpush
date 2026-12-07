# Operations guide

How to run a Selfpush server safely, and what to do when something goes
wrong. Installation, configuration and every setting are in the
[README](../README.md#run-with-docker-compose); this guide links there
instead of repeating it.

## Network and TLS

- Put Selfpush behind a TLS reverse proxy (Caddy, Traefik, nginx) and set
  `APP_PUBLIC_URL` to its `https://` address. The server refuses an `http://`
  public URL except on loopback, and the Android app accepts only `https://`
  servers.
- Keep the container's port private: the default `APP_BIND_ADDRESS=127.0.0.1`
  publishes it on the host's loopback only. A proxy container can instead
  reach `app:8080` on a shared Compose network, with no published port at
  all. Never publish plain HTTP to the internet.
- Raise the proxy's request body limit to at least `APP_UPLOAD_MAX_MB`, or
  large files fail at the proxy. Some CDNs cap requests too (Cloudflare's free
  plan at 100 MB).
- The server does not trust forwarded headers. Behind a proxy every client
  shares the proxy's address, so per-address rate limits act as global limits.
- Notes, links and files are stored unencrypted on the server. Mirrored
  notifications and SMS are end-to-end encrypted between paired devices; the
  server relays them without being able to read them.

## Secrets

- The repository holds no secrets. `.env.example` leaves every secret empty;
  copy it to `.env` and fill in only what you use.
- `APP_OIDC_CLIENT_SECRET` (or a file named by `APP_OIDC_CLIENT_SECRET_FILE`)
  is the only secret setting. Generate it in Authelia, as the README's
  [Authelia sign-in](../README.md#authelia-sign-in) section shows. The admin
  page shows settings but never the secret.
- One-time codes (first setup, password reset) appear only in the server log.
  They are single-use and held in memory.
- The server stores only hashes of passwords, sessions, enrollment keys,
  device credentials and automation tokens, and logs none of them, nor note
  text, SMS or push endpoints.

## Sign-in modes

- `local`: username and password. The first start logs a setup code for the
  administrator.
- `oidc`: Authelia only. Register the redirect URI
  `<APP_PUBLIC_URL>/auth/oidc/callback` in Authelia. The Selfpush container
  must reach the issuer URL (`APP_OIDC_ISSUER`) over HTTPS for discovery,
  tokens and UserInfo; check that it resolves from inside the container, not
  only from your browser. If Authelia is down, sign-in fails with 503, but
  existing sessions and devices keep working.
- Moving password accounts to Authelia without losing their devices:
  [link them first](../README.md#authelia-sign-in), then switch the mode. An
  administrator can also send a link invitation from the account's admin page.

## Recovery

- **Forgotten password** (local mode): set `APP_PASSWORD_RESET_USER=<username>`
  in `.env`, run `docker compose up -d`, read the code with
  `docker compose logs app | grep setup_code`, and set a new password at
  `/setup`. Remove the variable and restart afterwards.
- **Authelia lost or misconfigured** (oidc mode): set `APP_LOGIN_MODE=local`
  and `APP_PASSWORD_RESET_USER=<your admin username>`, restart, and give that
  account a password with the logged code. Fix Authelia, then switch back to
  `oidc`; the password stops working there, and the account keeps its link.
- **Setup code lost before the first account**: restart the container; a new
  code is logged.

## Revoking access

| What | Where | Effect |
| --- | --- | --- |
| One device | `/devices`, or the account's admin page | Its credential fails at once; its unsent notes are cancelled |
| All of an account's devices | Admin page: **Revoke all devices** | As above, for every device |
| Web sessions | Admin page: **Sign out everywhere** | Every browser session of the account ends |
| An automation token | `/automation`: **Revoke** next to the token | The token fails at once; notes it sent keep its name |
| A whole account | Admin page: **Disable account** | Sign-in, sessions, devices and tokens all stop until **Enable account**; nothing is deleted |

Removing someone from an Authelia group blocks their next sign-in only. Also
disable the account or sign it out everywhere.

## Automation tokens

A signed-in user creates tokens on `/automation` for scripts and services. A
token can send notes, links and files to the user's devices and nothing
else: it cannot read pushes, devices, files or encrypted messages.
The page shows a token once; each user can have 20. See the README's
[Automation tokens](../README.md#automation-tokens) section for an example.

## Data and backups

Selfpush has no built-in backup, by design: everything it holds is
disposable. All state lives in the `DATA_VOLUME` volume (the SQLite database
and sent files). If you want a copy anyway, the README shows how to
[copy the volume](../README.md#copy-the-data-volume).

Wiping or losing the volume deletes every account, note and file. Afterwards:

1. The first start logs a new setup code (local mode), or the first Authelia
   sign-in creates the accounts again (oidc mode).
2. Every phone is signed out at its next sync and has to enroll again with a
   new key.
3. Phones then pair again, because their encryption keys and pairings were
   on the server's records too. Mirroring and SMS sharing resume once paired.
4. Recreate automation tokens and update the scripts that use them.

An older image refuses a database migrated by a newer one, so rolling back
past a schema change also means starting with an empty volume.

## Run the Rust server

Set `APP_IMAGE=ghcr.io/mehyar-als/selfpush:rust` in `.env`, then run
`docker compose pull` and `docker compose up -d` to switch. To go back, set
`APP_IMAGE=ghcr.io/mehyar-als/selfpush:latest` and run those commands again.
