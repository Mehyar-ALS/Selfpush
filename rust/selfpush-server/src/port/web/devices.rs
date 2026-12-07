//! Go's devices.go: reading devices. Enrollment and the device API follow.

use rusqlite::{OptionalExtension, Row, params};

use super::auth::{Device, DeviceSettings};
use super::{App, Bad};

pub const DEVICE_COLUMNS: &str = "id, name, created_at, last_seen_at, push_endpoint IS NOT NULL, coalesce(color, ''), coalesce(settings, '')";

/// Go's `scanDevice`.
pub fn scan_device(r: &Row<'_>) -> rusqlite::Result<Device> {
    let settings: String = r.get(6)?;
    Ok(Device {
        id: r.get(0)?,
        name: r.get(1)?,
        created_at: r.get(2)?,
        last_seen_at: r.get(3)?,
        push_registered: r.get(4)?,
        color: r.get(5)?,
        // The server wrote it, so it parses; a broken row only hides the summary.
        settings: if settings.is_empty() {
            None
        } else {
            serde_json::from_str::<DeviceSettings>(&settings).ok()
        },
    })
}

impl App {
    pub fn list_devices(&self, user_id: &str) -> rusqlite::Result<Vec<Device>> {
        let db = self.read_db();
        let mut st = db.prepare(&format!(
            "SELECT {DEVICE_COLUMNS} FROM devices WHERE user_id = ? AND revoked_at IS NULL ORDER BY created_at, id"
        ))?;
        st.query_map([user_id], scan_device)?.collect()
    }

    pub fn get_device(&self, user_id: &str, id: &str) -> Result<Device, Bad> {
        self.read_db()
            .query_row(
                &format!("SELECT {DEVICE_COLUMNS} FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL"),
                params![id, user_id],
                scan_device,
            )
            .optional()?
            .ok_or(Bad::NotFound)
    }
}

use axum::response::Response;
use rusqlite::Connection;
use serde::Serialize;

use super::auth::{AutomationToken, User, device_json};
use super::goenc::{self, hash_secret, new_code, normalize_code, now_unix, rand_text};
use super::gojson;
use super::gotmpl::{self, V, obj};
use super::httpx::{self, Req, Resp};
use super::inbox::{cancel_deliveries, clean_device_name, scan_strings};
use super::ui;
use super::urlx::encode_values;

const ENROLLMENT_LIFETIME: i64 = 600;
const ENROLLMENT_RETENTION: i64 = 86400;
const REVOKED_DEVICE_RETENTION: i64 = 30 * 86400;
const MAX_MIRROR_APPS: i64 = 10000;
const AUTOMATION_TOKEN_PREFIX: &str = "spa_";
const MAX_AUTOMATION_TOKENS: i64 = 20;

pub struct Enrollment {
    pub id: String,
    pub created_at: i64,
    pub expires_at: i64,
}

/// Why an enrollment key did not work.
pub enum Exchange {
    Invalid,
    Expired,
    Cancelled,
    Used,
    Db(rusqlite::Error),
}

impl From<rusqlite::Error> for Exchange {
    fn from(e: rusqlite::Error) -> Self {
        Exchange::Db(e)
    }
}

pub struct TokenRow {
    pub id: String,
    pub name: String,
    pub created_at: i64,
    pub last_used_at: i64,
}

/// Go's `devicesPage`.
#[derive(Default)]
pub struct DevicesPage {
    pub error: String,
    /// The new key's view, shown once.
    pub new: Option<V>,
    pub new_token: Option<V>,
}

fn settings_view(s: &DeviceSettings) -> V {
    let mirror = match (s.mirror, s.mirror_apps) {
        (false, _) => "Off".to_string(),
        (true, 0) => "On, no apps chosen".into(),
        (true, 1) => "From 1 app".into(),
        (true, n) => format!("From {n} apps"),
    };
    obj([
        ("Mirror", mirror.into()),
        (
            "Receive",
            if s.receive_mirrored { "On" } else { "Off" }.into(),
        ),
        (
            "SMS",
            if s.share_sms { "Shared" } else { "Not shared" }.into(),
        ),
    ])
}

/// Go's `revokeDevicesTx`: one device, or every active one when `id` is empty.
pub fn revoke_devices_tx(
    tx: &Connection,
    user_id: &str,
    id: &str,
) -> rusqlite::Result<(Vec<String>, bool)> {
    let now = now_unix();
    let ids = if id.is_empty() {
        scan_strings(
            tx,
            "UPDATE devices SET revoked_at = ?, push_endpoint = NULL
			WHERE user_id = ? AND revoked_at IS NULL RETURNING id",
            &[now.into(), user_id.to_string().into()],
        )?
    } else {
        scan_strings(
            tx,
            "UPDATE devices SET revoked_at = coalesce(revoked_at, ?), push_endpoint = NULL
		WHERE id = ? AND user_id = ? RETURNING id",
            &[
                now.into(),
                id.to_string().into(),
                user_id.to_string().into(),
            ],
        )?
    };
    let mut cancelled = false;
    for device_id in &ids {
        for q in [
            "DELETE FROM device_crypto_keys WHERE device_id = ?",
            "DELETE FROM device_vouches WHERE subject_device_id = ?1 OR voucher_device_id = ?1",
            "DELETE FROM pairing_messages WHERE sender_device_id = ?1 OR recipient_device_id = ?1",
            "DELETE FROM envelopes WHERE sender_device_id = ?1 OR recipient_device_id = ?1",
            "DELETE FROM envelope_sends WHERE sender_device_id = ?1",
        ] {
            tx.execute(q, [device_id])?;
        }
        cancelled |= cancel_deliveries(tx, user_id, device_id, now)?;
    }
    Ok((ids, cancelled))
}

fn display_time(t: i64) -> String {
    ui::display_time(t)
}

impl App {
    /// Go's `createEnrollment`: the new key in display groups.
    pub fn create_enrollment(&self, user_id: &str) -> rusqlite::Result<(Enrollment, String)> {
        let now = now_unix();
        let (key, grouped) = new_code();
        let e = Enrollment {
            id: rand_text(),
            created_at: now,
            expires_at: now + ENROLLMENT_LIFETIME,
        };
        let mut db = self.db();
        let tx = db.transaction()?;
        tx.execute(
            "DELETE FROM enrollments WHERE expires_at <= ?",
            [now - ENROLLMENT_RETENTION],
        )?;
        tx.execute(
            "DELETE FROM devices WHERE revoked_at <= ?",
            [now - REVOKED_DEVICE_RETENTION],
        )?;
        tx.execute(
            "UPDATE enrollments SET cancelled_at = ?
			WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?",
            params![now, user_id, now],
        )?;
        tx.execute(
            "INSERT INTO enrollments (id, user_id, key_hash, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
            params![e.id, user_id, hash_secret(&key), now, e.expires_at],
        )?;
        tx.commit()?;
        Ok((e, grouped))
    }

    fn pending_enrollment(&self, user_id: &str) -> rusqlite::Result<Option<Enrollment>> {
        self.db()
            .query_row(
                "SELECT id, created_at, expires_at FROM enrollments
		WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		ORDER BY created_at DESC LIMIT 1",
                params![user_id, now_unix()],
                |r| {
                    Ok(Enrollment {
                        id: r.get(0)?,
                        created_at: r.get(1)?,
                        expires_at: r.get(2)?,
                    })
                },
            )
            .optional()
    }

    /// Go's `cancelEnrollment`: Ok for keys already cancelled or expired.
    fn cancel_enrollment(&self, user_id: &str, id: &str) -> Result<(), Exchange> {
        let db = self.db();
        let n = db.execute(
            "UPDATE enrollments SET cancelled_at = ?
		WHERE id = ? AND user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL",
            params![now_unix(), id, user_id],
        )?;
        if n == 1 {
            return Ok(());
        }
        let consumed: Option<Option<i64>> = db
            .query_row(
                "SELECT consumed_at FROM enrollments WHERE id = ? AND user_id = ?",
                params![id, user_id],
                |r| r.get(0),
            )
            .optional()?;
        match consumed {
            None => Err(Exchange::Invalid),
            Some(Some(_)) => Err(Exchange::Used),
            Some(None) => Ok(()),
        }
    }

    /// Go's `exchangeEnrollment`.
    fn exchange_enrollment(
        &self,
        key: &str,
        name: &str,
    ) -> Result<(Device, String, User), Exchange> {
        let key = normalize_code(key);
        if key.is_empty() || key.len() > super::auth::MAX_SECRET_LEN {
            return Err(Exchange::Invalid);
        }
        let key_hash = hash_secret(&key);
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let row: Option<(String, String)> = tx
            .query_row(
                "UPDATE enrollments SET consumed_at = ?
		WHERE key_hash = ? AND consumed_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		AND user_id IN (SELECT id FROM users WHERE disabled_at IS NULL)
		RETURNING id, user_id",
                params![now, key_hash, now],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((enrollment_id, user_id)) = row else {
            let state: Option<(Option<i64>, Option<i64>)> = tx
                .query_row(
                    "SELECT consumed_at, cancelled_at FROM enrollments WHERE key_hash = ?",
                    [&key_hash],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            return Err(match state {
                None => Exchange::Invalid,
                Some((Some(_), _)) => Exchange::Used,
                Some((None, Some(_))) => Exchange::Cancelled,
                Some((None, None)) => Exchange::Expired,
            });
        };
        let (username, is_admin): (String, bool) = tx.query_row(
            "SELECT username, is_admin FROM users WHERE id = ?",
            [&user_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let device = Device {
            id: rand_text(),
            name: name.to_string(),
            created_at: now,
            last_seen_at: now,
            push_registered: false,
            color: String::new(),
            settings: None,
        };
        let token = rand_text();
        tx.execute(
            "INSERT INTO devices (id, user_id, name, token_hash, created_at, last_seen_at)
		VALUES (?, ?, ?, ?, ?, ?)",
            params![device.id, user_id, name, hash_secret(&token), now, now],
        )?;
        tx.execute(
            "UPDATE enrollments SET device_id = ? WHERE id = ?",
            params![device.id, enrollment_id],
        )?;
        tx.commit()?;
        Ok((
            device,
            token,
            User {
                id: user_id,
                username,
                is_admin,
            },
        ))
    }

    fn set_device_column(
        &self,
        column: &str,
        user_id: &str,
        id: &str,
        value: &str,
    ) -> Result<(), Bad> {
        let n = self.db().execute(
            &format!("UPDATE devices SET {column} = ?\n\t\tWHERE id = ? AND user_id = ? AND revoked_at IS NULL"),
            params![value, id, user_id],
        )?;
        if n == 0 {
            return Err(Bad::NotFound);
        }
        Ok(())
    }

    /// Go's `revokeDevice`.
    pub fn revoke_device(&self, user_id: &str, id: &str) -> Result<(), Bad> {
        let mut db = self.db();
        let tx = db.transaction()?;
        let (ids, cancelled) = revoke_devices_tx(&tx, user_id, id)?;
        if ids.is_empty() {
            return Err(Bad::NotFound);
        }
        tx.commit()?;
        drop(db);
        self.after_revoke(user_id, &ids, cancelled);
        Ok(())
    }

    /// Go's `afterRevoke`.
    pub fn after_revoke(&self, user_id: &str, ids: &[String], cancelled: bool) {
        for id in ids {
            self.live.close_device(id);
        }
        if cancelled {
            self.live.notify(user_id);
        }
    }

    fn enrollment_uri(&self, key: &str) -> String {
        let key = normalize_code(key);
        format!(
            "selfpush://enroll?{}",
            encode_values(&[
                ("server", self.cfg.public_url.as_str()),
                ("key", key.as_str())
            ])
        )
    }

    fn create_automation_token(
        &self,
        user_id: &str,
        name: &str,
    ) -> Result<(AutomationToken, String), Bad> {
        let now = now_unix();
        let t = AutomationToken {
            id: rand_text(),
            name: name.to_string(),
        };
        let secret = format!("{AUTOMATION_TOKEN_PREFIX}{}", rand_text());
        let mut db = self.db();
        let tx = db.transaction()?;
        let count: i64 = tx.query_row(
            "SELECT count(*) FROM automation_tokens WHERE user_id = ?",
            [user_id],
            |r| r.get(0),
        )?;
        if count >= MAX_AUTOMATION_TOKENS {
            return Err(Bad::Other("too many automation tokens".into()));
        }
        tx.execute(
            "INSERT INTO automation_tokens (id, user_id, name, token_hash, created_at)
		VALUES (?, ?, ?, ?, ?)",
            params![t.id, user_id, name, hash_secret(&secret), now],
        )?;
        tx.commit()?;
        Ok((t, secret))
    }

    fn list_automation_tokens(&self, user_id: &str) -> rusqlite::Result<Vec<TokenRow>> {
        let db = self.read_db();
        let mut st = db.prepare(
            "SELECT id, name, created_at, coalesce(last_used_at, 0)
		FROM automation_tokens WHERE user_id = ? ORDER BY created_at, id",
        )?;
        st.query_map([user_id], |r| {
            Ok(TokenRow {
                id: r.get(0)?,
                name: r.get(1)?,
                created_at: r.get(2)?,
                last_used_at: r.get(3)?,
            })
        })?
        .collect()
    }

    fn revoke_automation_token(&self, user_id: &str, id: &str) -> Result<(), Bad> {
        let n = self.db().execute(
            "DELETE FROM automation_tokens WHERE id = ? AND user_id = ?",
            params![id, user_id],
        )?;
        if n == 0 {
            return Err(Bad::NotFound);
        }
        Ok(())
    }

    /// Go's `rateLimitedEnrollment`: sets Retry-After on `resp` when limited.
    fn rate_limited_enrollment(&self, resp: &mut Resp, r: &Req, user_id: &str) -> bool {
        if self.enroll_limit.allow(user_id, goenc::now_nanos()) {
            return false;
        }
        httpx::log(
            "WARN",
            "enrollment key generation rate limited",
            &[("remote", &r.remote)],
        );
        resp.set("retry-after", "30");
        true
    }

    /// `POST /api/v1/enrollments`.
    pub(super) fn api_create_enrollment(&self, r: &Req) -> Response {
        let user = match self.require_web_session(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let mut resp = Resp::new();
        if self.rate_limited_enrollment(&mut resp, r, &user.id) {
            return resp.error(
                429,
                "RATE_LIMITED",
                "Too many enrollment keys; wait and try again",
            );
        }
        let (e, key) = match self.create_enrollment(&user.id) {
            Ok(x) => x,
            Err(err) => return resp.server_error("create enrollment", err),
        };
        httpx::log(
            "INFO",
            "enrollment key created",
            &[("user", &user.username), ("enrollment", &e.id)],
        );
        #[derive(Serialize)]
        struct Out {
            enrollment_uri: String,
            expires_at: String,
            id: String,
            key: String,
            server: String,
        }
        resp.json(
            201,
            &Out {
                enrollment_uri: self.enrollment_uri(&key),
                expires_at: goenc::rfc3339(e.expires_at),
                id: e.id,
                key,
                server: self.cfg.public_url.clone(),
            },
        )
    }

    /// `DELETE /api/v1/enrollments/{id}`.
    pub(super) fn api_cancel_enrollment(&self, r: &Req) -> Response {
        let user = match self.require_web_session(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        match self.cancel_enrollment(&user.id, &r.param("id")) {
            Err(Exchange::Invalid) => {
                Resp::new().error(404, "NOT_FOUND", "Enrollment key not found")
            }
            Err(Exchange::Used) => Resp::new().error(
                409,
                "ENROLLMENT_USED",
                "The key was already used; revoke the device instead",
            ),
            Err(Exchange::Db(e)) => Resp::new().server_error("cancel enrollment", e),
            Err(_) | Ok(()) => Resp::new().status(204),
        }
    }

    /// `POST /api/v1/enrollments/exchange`.
    pub(super) async fn api_exchange(&self, mut r: Req) -> Response {
        let ip = r.remote.clone();
        if !self.exchange_limit.allow(&ip, goenc::now_nanos()) {
            httpx::log(
                "WARN",
                "enrollment exchange rate limited",
                &[("remote", &ip)],
            );
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return resp.error(
                429,
                "RATE_LIMITED",
                "Too many enrollment attempts; wait and try again",
            );
        }
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let req = body.ok().and_then(|b| {
            let o = gojson::decode_object(&b).ok()?;
            Some((o.str("key").ok()?, o.str("name").ok()?))
        });
        let Some((key, name)) = req else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send a JSON object with key and name",
            );
        };
        let (name, ok) = clean_device_name(&name);
        if !ok {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Device name must be 1-64 characters",
            );
        }
        match self.exchange_enrollment(&key, &name) {
            Err(e) => {
                let (status, code, message) = match e {
                    Exchange::Invalid => {
                        (401, "ENROLLMENT_INVALID", "The enrollment key is not valid")
                    }
                    Exchange::Expired => (
                        410,
                        "ENROLLMENT_EXPIRED",
                        "The enrollment key expired; generate a new one",
                    ),
                    Exchange::Cancelled => (
                        410,
                        "ENROLLMENT_CANCELLED",
                        "The enrollment key was cancelled; generate a new one",
                    ),
                    Exchange::Used => (
                        410,
                        "ENROLLMENT_USED",
                        "The enrollment key was already used; generate a new one",
                    ),
                    Exchange::Db(e) => return Resp::new().server_error("exchange enrollment", e),
                };
                httpx::log(
                    "WARN",
                    "enrollment key rejected",
                    &[("reason", code), ("remote", &ip)],
                );
                Resp::new().error(status, code, message)
            }
            Ok((device, token, user)) => {
                httpx::log(
                    "INFO",
                    "device enrolled",
                    &[
                        ("user", &user.username),
                        ("device", &device.id),
                        ("remote", &ip),
                    ],
                );
                #[derive(Serialize)]
                struct Out {
                    device: super::auth::DeviceJson,
                    token: String,
                    token_type: &'static str,
                    username: String,
                }
                Resp::new().json(
                    201,
                    &Out {
                        device: device_json(&device, Some(&device)),
                        token,
                        token_type: "Bearer",
                        username: user.username,
                    },
                )
            }
        }
    }

    /// `GET /api/v1/devices`.
    pub(super) fn api_list_devices(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        match self.list_devices(&p.user.id) {
            Err(e) => Resp::new().server_error("list devices", e),
            Ok(devices) => {
                #[derive(Serialize)]
                struct Out {
                    devices: Vec<super::auth::DeviceJson>,
                }
                let devices = devices
                    .iter()
                    .map(|d| device_json(d, p.device.as_ref()))
                    .collect();
                Resp::new().json(200, &Out { devices })
            }
        }
    }

    /// `GET /api/v1/devices/{id}`.
    pub(super) fn api_get_device(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        match self.get_device(&p.user.id, &r.param("id")) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Device not found"),
            Err(e) => Resp::new().server_error("get device", e),
            Ok(d) => Resp::new().json(200, &device_json(&d, p.device.as_ref())),
        }
    }

    /// `PUT /api/v1/devices/{id}/color`.
    pub(super) async fn api_put_device_color(&self, mut r: Req) -> Response {
        let p = match self.authenticate_api(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let color = body
            .ok()
            .and_then(|b| gojson::decode_object(&b).ok()?.str("color").ok())
            .filter(|c| ui::DEVICE_COLORS.contains(&c.as_str()));
        let Some(color) = color else {
            return Resp::new().error(
                400,
                "INVALID_COLOR",
                &format!(
                    "Send a JSON object with color, one of {}",
                    ui::DEVICE_COLORS.join(", ")
                ),
            );
        };
        match self.set_device_column("color", &p.user.id, &r.param("id"), &color) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Device not found"),
            Err(e) => Resp::new().server_error("set device color", e),
            Ok(()) => {
                self.live.notify(&p.user.id);
                Resp::new().status(204)
            }
        }
    }

    /// `PUT /api/v1/devices/{id}/settings`.
    pub(super) async fn api_put_device_settings(&self, mut r: Req) -> Response {
        let p = match self.authenticate_api(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        if p.device.as_ref().is_none_or(|d| d.id != id) {
            return Resp::new().error(
                403,
                "FORBIDDEN",
                "Only the device itself can report its settings",
            );
        }
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let s = body.ok().and_then(|b| {
            let o = gojson::decode_object(&b).ok()?;
            let s = DeviceSettings {
                mirror: o.opt_bool("mirror").ok()??,
                mirror_apps: o.opt_int("mirror_apps").ok()??,
                receive_mirrored: o.opt_bool("receive_mirrored").ok()??,
                share_sms: o.opt_bool("share_sms").ok()??,
            };
            (0..=MAX_MIRROR_APPS).contains(&s.mirror_apps).then_some(s)
        });
        let Some(s) = s else {
            return Resp::new().error(
                400,
                "INVALID_SETTINGS",
                "Send a JSON object with mirror, receive_mirrored and share_sms (true or false) and mirror_apps (0 to 10000)",
            );
        };
        let raw = serde_json::to_string(&s).unwrap_or_default();
        match self.set_device_column("settings", &p.user.id, &id, &raw) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Device not found"),
            Err(e) => Resp::new().server_error("set device settings", e),
            Ok(()) => {
                self.live.notify(&p.user.id);
                Resp::new().status(204)
            }
        }
    }

    /// `DELETE /api/v1/devices/{id}`.
    pub(super) fn api_revoke_device(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        if p.device.as_ref().is_some_and(|d| d.id != id) {
            return Resp::new().error(403, "FORBIDDEN", "A device can revoke only itself");
        }
        match self.revoke_device(&p.user.id, &id) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Device not found"),
            Err(e) => Resp::new().server_error("revoke device", e),
            Ok(()) => {
                let by = if p.device.is_some() { "true" } else { "false" };
                httpx::log(
                    "INFO",
                    "device revoked",
                    &[
                        ("user", &p.user.username),
                        ("device", &id),
                        ("by_device", by),
                    ],
                );
                Resp::new().status(204)
            }
        }
    }

    /// Go's `renderDevices`, onto `resp` so a Retry-After set before stays.
    fn render_devices(
        &self,
        resp: Resp,
        r: &Req,
        status: u16,
        user: &User,
        page: DevicesPage,
    ) -> Response {
        let devices = match self.list_devices(&user.id) {
            Ok(d) => d,
            Err(e) => return resp.server_error("list devices", e),
        };
        let nav = self.nav(r, user, "devices");
        let online = self.live.connected(&user.id);
        let now = now_unix();
        let zone = ui::zone_of(r);
        let views: Vec<V> = devices
            .iter()
            .map(|d| {
                obj([
                    ("ID", d.id.clone().into()),
                    ("Name", d.name.clone().into()),
                    ("Added", ui::date_time(d.created_at, zone).into()),
                    ("LastSeen", ui::ago(d.last_seen_at, now, zone).into()),
                    ("PushRegistered", d.push_registered.into()),
                    ("AddedAt", ui::rfc3339(d.created_at).into()),
                    ("LastSeenAt", ui::rfc3339(d.last_seen_at).into()),
                    ("Avatar", ui::device_avatar(&d.name, &d.color)),
                    ("Online", online.contains(&d.id).into()),
                    (
                        "Settings",
                        d.settings.as_ref().map_or(V::Nil, settings_view),
                    ),
                ])
            })
            .collect();
        let mut pending = V::Nil;
        if page.new.is_none() {
            match self.pending_enrollment(&user.id) {
                Err(e) => return resp.server_error("load enrollment", e),
                Ok(Some(p)) => {
                    pending = obj([
                        ("ID", p.id.into()),
                        ("Created", display_time(p.created_at).into()),
                        ("Expires", display_time(p.expires_at).into()),
                    ]);
                }
                Ok(None) => {}
            }
        }
        let data = obj([
            ("Nav", nav),
            (
                "Devices",
                if views.is_empty() {
                    V::Nil
                } else {
                    V::List(views)
                },
            ),
            ("Pending", pending),
            ("New", page.new.unwrap_or(V::Nil)),
            ("Tokens", V::Nil),
            ("NewToken", V::Nil),
            ("Error", page.error.into()),
        ]);
        resp.html(status, gotmpl::page("devices.html", true).execute(&data))
    }

    /// Go's `renderAutomation`.
    fn render_automation(&self, r: &Req, status: u16, user: &User, page: DevicesPage) -> Response {
        let nav = self.nav(r, user, "automation");
        let tokens = match self.list_automation_tokens(&user.id) {
            Ok(t) => t,
            Err(e) => return Resp::new().server_error("list automation tokens", e),
        };
        let views: Vec<V> = tokens
            .into_iter()
            .map(|t| {
                obj([
                    ("ID", t.id.into()),
                    ("Name", t.name.into()),
                    ("Created", display_time(t.created_at).into()),
                    (
                        "LastUsed",
                        if t.last_used_at == 0 {
                            "never".to_string()
                        } else {
                            display_time(t.last_used_at)
                        }
                        .into(),
                    ),
                ])
            })
            .collect();
        let data = obj([
            ("Nav", nav),
            ("Devices", V::Nil),
            ("Pending", V::Nil),
            ("New", V::Nil),
            (
                "Tokens",
                if views.is_empty() {
                    V::Nil
                } else {
                    V::List(views)
                },
            ),
            ("NewToken", page.new_token.unwrap_or(V::Nil)),
            ("Error", page.error.into()),
        ]);
        Resp::new().html(status, gotmpl::page("automation.html", true).execute(&data))
    }

    /// `GET /devices`.
    pub(super) fn page_devices(&self, r: &Req) -> Response {
        match self.web_user(r) {
            Ok(user) => self.render_devices(Resp::new(), r, 200, &user, DevicesPage::default()),
            Err(resp) => resp,
        }
    }

    /// `GET /automation`.
    pub(super) fn page_automation(&self, r: &Req) -> Response {
        match self.web_user(r) {
            Ok(user) => self.render_automation(r, 200, &user, DevicesPage::default()),
            Err(resp) => resp,
        }
    }

    /// `POST /devices/enrollments`: the key shows in this response only.
    pub(super) fn page_create_enrollment(&self, r: &Req) -> Response {
        let user = match self.web_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let mut resp = Resp::new();
        if self.rate_limited_enrollment(&mut resp, r, &user.id) {
            let page = DevicesPage {
                error: "Too many enrollment keys. Wait a minute and try again.".into(),
                ..Default::default()
            };
            return self.render_devices(resp, r, 429, &user, page);
        }
        let (e, key) = match self.create_enrollment(&user.id) {
            Ok(x) => x,
            Err(err) => return resp.server_error("create enrollment", err),
        };
        let uri = self.enrollment_uri(&key);
        let Some(code) = super::qr::svg(&uri) else {
            return resp.server_error("render enrollment QR code", "text too long to encode as QR");
        };
        httpx::log(
            "INFO",
            "enrollment key created",
            &[("user", &user.username), ("enrollment", &e.id)],
        );
        let new = obj([
            ("ID", e.id.into()),
            ("Server", self.cfg.public_url.clone().into()),
            ("Key", key.into()),
            ("Expires", display_time(e.expires_at).into()),
            ("URI", V::Url(uri)),
            ("QR", V::Html(code)),
        ]);
        self.render_devices(
            resp,
            r,
            200,
            &user,
            DevicesPage {
                new: Some(new),
                ..Default::default()
            },
        )
    }

    /// `POST /devices/enrollments/{id}/cancel`.
    pub(super) fn page_cancel_enrollment(&self, r: &Req) -> Response {
        let user = match self.web_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let page = |msg: &str| DevicesPage {
            error: msg.into(),
            ..Default::default()
        };
        match self.cancel_enrollment(&user.id, &r.param("id")) {
            Err(Exchange::Invalid) => self.render_devices(
                Resp::new(),
                r,
                404,
                &user,
                page("That enrollment key no longer exists."),
            ),
            Err(Exchange::Used) => self.render_devices(
                Resp::new(),
                r,
                409,
                &user,
                page(
                    "That key was already used. Revoke the device below if you did not enroll it.",
                ),
            ),
            Err(Exchange::Db(e)) => Resp::new().server_error("cancel enrollment", e),
            Err(_) | Ok(()) => Resp::new().redirect(&r.method, "/devices", 303),
        }
    }

    /// `POST /devices/{id}/revoke`.
    pub(super) fn page_revoke_device(&self, r: &Req) -> Response {
        let user = match self.web_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        match self.revoke_device(&user.id, &id) {
            Err(Bad::NotFound) => self.render_devices(
                Resp::new(),
                r,
                404,
                &user,
                DevicesPage {
                    error: "That device no longer exists.".into(),
                    ..Default::default()
                },
            ),
            Err(e) => Resp::new().server_error("revoke device", e),
            Ok(()) => {
                httpx::log(
                    "INFO",
                    "device revoked",
                    &[
                        ("user", &user.username),
                        ("device", &id),
                        ("by_device", "false"),
                    ],
                );
                Resp::new().redirect(&r.method, "/devices", 303)
            }
        }
    }

    /// `POST /devices/tokens`: the secret shows in this response only.
    pub(super) async fn page_create_token(&self, mut r: Req) -> Response {
        let user = match self.web_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let form = r.form_lenient(10 << 20).await;
        let page = |msg: &str| DevicesPage {
            error: msg.into(),
            ..Default::default()
        };
        let (name, ok) = clean_device_name(&form.post("name"));
        if !ok {
            return self.render_automation(
                &r,
                400,
                &user,
                page(
                    "Give the token a name of 1 to 64 characters, such as the script that uses it.",
                ),
            );
        }
        match self.create_automation_token(&user.id, &name) {
            Err(Bad::Other(_)) => self.render_automation(
                &r,
                409,
                &user,
                page("You have the most automation tokens allowed. Revoke one you no longer use first."),
            ),
            Err(e) => Resp::new().server_error("create automation token", e),
            Ok((t, secret)) => {
                httpx::log("INFO", "automation token created", &[("user", &user.username), ("token", &t.id)]);
                let new = obj([
                    ("Name", t.name.into()),
                    ("Secret", secret.into()),
                    ("Server", self.cfg.public_url.clone().into()),
                ]);
                self.render_automation(&r, 200, &user, DevicesPage { new_token: Some(new), ..Default::default() })
            }
        }
    }

    /// `POST /devices/tokens/{id}/revoke`.
    pub(super) fn page_revoke_token(&self, r: &Req) -> Response {
        let user = match self.web_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        match self.revoke_automation_token(&user.id, &id) {
            Err(Bad::NotFound) => self.render_automation(
                r,
                404,
                &user,
                DevicesPage {
                    error: "That automation token no longer exists.".into(),
                    ..Default::default()
                },
            ),
            Err(e) => Resp::new().server_error("revoke automation token", e),
            Ok(()) => {
                httpx::log(
                    "INFO",
                    "automation token revoked",
                    &[("user", &user.username), ("token", &id)],
                );
                Resp::new().redirect(&r.method, "/automation", 303)
            }
        }
    }
}
