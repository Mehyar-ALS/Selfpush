//! Accounts, sessions, setup codes, sign-in and sign-out, and API authentication.

use super::httpx::LogText;
use argon2::{Algorithm, Argon2, Params, Version};
use axum::response::Response;
use base64::Engine;
use base64::engine::{GeneralPurpose, GeneralPurposeConfig, general_purpose};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;

use super::goenc::{self, GoCase, equal_fold, go_trim_space, hash_secret, now_unix};
use super::gotmpl::{self, obj};
use super::httpx::{self, Cookie, Req, Resp};
use super::{App, DISPLAY_NAME, SetupKind};

pub const SESSION_IDLE: i64 = 7 * 86400;
pub const SESSION_ABSOLUTE: i64 = 30 * 86400;
const SESSION_TOUCH: i64 = 3600;
pub const MAX_FORM_BYTES: usize = 8 << 10;
const MIN_PASSWORD_LEN: usize = 8;
const MAX_PASSWORD_LEN: usize = 256;
pub const MAX_USERNAME_LEN: usize = 64;
pub const MAX_SECRET_LEN: usize = 128;
const DEVICE_TOUCH: i64 = 3600;
const TOKEN_TOUCH: i64 = 3600;
const AUDIT_RETENTION: i64 = 400 * 86400;

const ARGON_MEMORY: u32 = 64 * 1024;
const ARGON_TIME: u32 = 3;
const ARGON_THREADS: u32 = 4;

#[derive(Clone, Debug)]
pub struct User {
    pub id: String,
    pub username: String,
    pub is_admin: bool,
}

#[derive(Clone, Debug, Serialize, serde::Deserialize, PartialEq)]
pub struct DeviceSettings {
    pub mirror: bool,
    pub mirror_apps: i64,
    pub receive_mirrored: bool,
    pub share_sms: bool,
}

#[derive(Clone, Debug)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub created_at: i64,
    pub last_seen_at: i64,
    pub push_registered: bool,
    pub color: String,
    pub settings: Option<DeviceSettings>,
}

#[derive(Clone, Debug)]
pub struct AutomationToken {
    pub id: String,
    pub name: String,
}

/// The caller of an API request.
pub struct Principal {
    pub user: User,
    pub device: Option<Device>,
    pub automation: Option<AutomationToken>,
}

/// Go's `deviceJSON`.
#[derive(Serialize)]
pub struct DeviceJson {
    pub id: String,
    pub name: String,
    pub created_at: String,
    pub last_seen_at: String,
    pub push_registered: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub color: String,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub current: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub settings: Option<DeviceSettings>,
}

pub fn device_json(d: &Device, current: Option<&Device>) -> DeviceJson {
    DeviceJson {
        id: d.id.clone(),
        name: d.name.clone(),
        created_at: goenc::rfc3339(d.created_at),
        last_seen_at: goenc::rfc3339(d.last_seen_at),
        push_registered: d.push_registered,
        color: d.color.clone(),
        current: current.is_some_and(|c| c.id == d.id),
        settings: d.settings.clone(),
    }
}

/// Who did something, for the audit log.
pub struct Actor {
    pub id: String,
    pub name: String,
    pub remote: String,
}

pub fn operator(remote: &str) -> Actor {
    Actor {
        id: String::new(),
        name: "operator".into(),
        remote: remote.into(),
    }
}

pub fn normalize_username(s: &str) -> String {
    go_trim_space(s).to_lowercase_go()
}

pub fn valid_username(s: &str) -> bool {
    if s.is_empty() || s.len() > MAX_USERNAME_LEN {
        return false;
    }
    for (i, c) in s.char_indices() {
        let alnum = c.is_ascii_lowercase() || c.is_ascii_digit();
        if !alnum && (i == 0 || (c != '.' && c != '_' && c != '-')) {
            return false;
        }
    }
    true
}

/// Go's `passwordProblem`.
pub fn password_problem(username: &str, password: &str, confirm: &str) -> String {
    let n = password.chars().count();
    if n < MIN_PASSWORD_LEN {
        format!("Use at least {MIN_PASSWORD_LEN} characters.")
    } else if n > MAX_PASSWORD_LEN {
        format!("Use at most {MAX_PASSWORD_LEN} characters.")
    } else if equal_fold(password, username) {
        "The password must not match the username.".into()
    } else if password != confirm {
        "The passwords do not match.".into()
    } else {
        String::new()
    }
}

/// Go's `base64.RawStdEncoding`, which accepts non-zero trailing bits.
const B64: GeneralPurpose = GeneralPurpose::new(
    &base64::alphabet::STANDARD,
    GeneralPurposeConfig::new()
        .with_encode_padding(false)
        .with_decode_allow_trailing_bits(true)
        .with_decode_padding_mode(base64::engine::DecodePaddingMode::RequireNone),
);

fn argon_key(password: &[u8], salt: &[u8], t: u32, m: u32, p: u32, len: usize) -> Vec<u8> {
    // x/crypto/argon2 raises the memory to 8 KiB per lane.
    let m = m.max(8 * p);
    let params = Params::new(m, t, p, Some(len)).expect("argon2 parameters");
    let mut out = vec![0u8; len];
    Argon2::new(Algorithm::Argon2id, Version::V0x13, params)
        .hash_password_into(password, salt, &mut out)
        .expect("argon2");
    out
}

/// Go's `hashPassword` with the default parameters.
pub fn hash_password(password: &str) -> String {
    let salt = goenc::random_bytes(16);
    let key = argon_key(
        password.as_bytes(),
        &salt,
        ARGON_TIME,
        ARGON_MEMORY,
        ARGON_THREADS,
        32,
    );
    format!(
        "$argon2id$v=19$m={ARGON_MEMORY},t={ARGON_TIME},p={ARGON_THREADS}${}${}",
        general_purpose::STANDARD_NO_PAD.encode(salt),
        general_purpose::STANDARD_NO_PAD.encode(key)
    )
}

/// Reads a leading decimal number as `fmt.Sscanf("%d")` does.
fn scan_int(s: &str) -> Option<(i64, &str)> {
    let (sign, rest) = match s.as_bytes().first() {
        Some(b'+') => (1, &s[1..]),
        Some(b'-') => (-1, &s[1..]),
        _ => (1, s),
    };
    let end = rest
        .find(|c: char| !c.is_ascii_digit())
        .unwrap_or(rest.len());
    let n: i64 = rest[..end].parse().ok()?;
    Some((sign * n, &rest[end..]))
}

/// Go's `checkPassword`.
pub fn check_password(encoded: &str, password: &str) -> Result<bool, String> {
    let parts: Vec<&str> = encoded.split('$').collect();
    if parts.len() != 6 || !parts[0].is_empty() || parts[1] != "argon2id" {
        return Err("unsupported password hash format".into());
    }
    let version = parts[2]
        .strip_prefix("v=")
        .and_then(scan_int)
        .map(|(v, _)| v);
    if version != Some(19) {
        return Err("unsupported argon2 version".into());
    }
    let params = (|| {
        let (m, r) = scan_int(parts[3].strip_prefix("m=")?)?;
        let (t, r) = scan_int(r.strip_prefix(",t=")?)?;
        let (p, _) = scan_int(r.strip_prefix(",p=")?)?;
        let m = u32::try_from(m).ok()?;
        let t = u32::try_from(t).ok()?;
        let p = u8::try_from(p).ok()?;
        ((8..=1 << 20).contains(&m) && (1..=16).contains(&t) && p >= 1).then_some((m, t, p))
    })();
    let Some((m, t, p)) = params else {
        return Err("invalid argon2 parameters".into());
    };
    let salt = match B64.decode(parts[4]) {
        Ok(s) if s.len() >= 8 => s,
        _ => return Err("invalid argon2 salt".into()),
    };
    let key = match B64.decode(parts[5]) {
        Ok(k) if (16..=64).contains(&k.len()) => k,
        _ => return Err("invalid argon2 key".into()),
    };
    let got = argon_key(password.as_bytes(), &salt, t, m, u32::from(p), key.len());
    Ok(got == key)
}

impl App {
    /// Go's `newAuth`: drops expired sessions and issues a setup code when needed.
    pub(super) fn new_auth(&self) -> Result<(), String> {
        self.delete_expired_sessions(&self.db())
            .map_err(|e| format!("delete expired sessions: {}", e.log_text()))?;
        if self.cfg.login_mode == "oidc" {
            if self
                .cfg
                .oidc
                .as_ref()
                .is_some_and(|o| o.admin_groups.is_empty())
            {
                httpx::log(
                    "WARN",
                    "APP_OIDC_ADMIN_GROUPS is empty; accounts created by OIDC sign-in are never administrators",
                    &[],
                );
            }
            return Ok(());
        }
        let setup_url = format!("{}/setup", self.cfg.public_url);
        let reset = self.cfg.password_reset_user.clone();
        if !reset.is_empty() {
            let exists: bool = self
                .db()
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)",
                    [&reset],
                    |r| r.get(0),
                )
                .map_err(|e| format!("look up password reset user: {}", e.log_text()))?;
            if !exists {
                return Err(format!(
                    "APP_PASSWORD_RESET_USER: account {} does not exist",
                    go_quote(&reset)
                ));
            }
            let code = self.begin_setup(SetupKind::Reset, &reset);
            httpx::log(
                "WARN",
                "password reset code issued; open the setup page, enter the code, then remove APP_PASSWORD_RESET_USER",
                &[
                    ("user", &reset),
                    ("setup_url", &setup_url),
                    ("setup_code", &code),
                ],
            );
            return Ok(());
        }
        let users: i64 = self
            .db()
            .query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))
            .map_err(|e| format!("count users: {}", e.log_text()))?;
        if users == 0 {
            let code = self.begin_setup(SetupKind::Bootstrap, "");
            httpx::log(
                "WARN",
                "no administrator exists; open the setup page and enter this one-time code",
                &[("setup_url", &setup_url), ("setup_code", &code)],
            );
        }
        Ok(())
    }

    fn begin_setup(&self, kind: SetupKind, user: &str) -> String {
        let (code, grouped) = goenc::new_code();
        let mut s = self.setup_state();
        s.kind = kind;
        s.user = user.to_string();
        s.hash = goenc::sha256(code.as_bytes());
        grouped
    }

    pub fn pending_setup(&self) -> (SetupKind, String) {
        let s = self.setup_state();
        (s.kind, s.user.clone())
    }

    pub fn setup_name(&self) -> String {
        match self.pending_setup().0 {
            SetupKind::Bootstrap => "bootstrap".into(),
            SetupKind::Reset => "reset".into(),
            SetupKind::None => String::new(),
        }
    }

    pub fn delete_expired_sessions(&self, db: &rusqlite::Connection) -> rusqlite::Result<usize> {
        let now = now_unix();
        db.execute(
            "DELETE FROM sessions WHERE expires_at <= ? OR last_seen_at <= ?",
            params![now, now - SESSION_IDLE],
        )
    }

    /// Go's `currentUser`.
    pub fn current_user(&self, r: &Req) -> Result<Option<User>, String> {
        match r.cookie(&self.cookie_name) {
            Some(token) => self.user_for_token(&token),
            None => Ok(None),
        }
    }

    pub fn user_for_token(&self, token: &str) -> Result<Option<User>, String> {
        if token.is_empty() || token.len() > 128 {
            return Ok(None);
        }
        let sum = hash_secret(token);
        let now = now_unix();
        let row = self
            .read_db()
            .query_row(
                "SELECT u.id, u.username, u.is_admin, s.last_seen_at
		FROM sessions s JOIN users u ON u.id = s.user_id
		WHERE s.token_hash = ? AND s.expires_at > ? AND s.last_seen_at > ? AND u.disabled_at IS NULL",
                params![sum, now, now - SESSION_IDLE],
                |r| {
                    Ok((
                        User {
                            id: r.get(0)?,
                            username: r.get(1)?,
                            is_admin: r.get(2)?,
                        },
                        r.get::<_, i64>(3)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| e.log_text())?;
        let Some((user, last_seen)) = row else {
            return Ok(None);
        };
        if now - last_seen >= SESSION_TOUCH {
            self.db()
                .execute(
                    "UPDATE sessions SET last_seen_at = ? WHERE token_hash = ?",
                    params![now, sum],
                )
                .map_err(|e| e.log_text())?;
        }
        Ok(Some(user))
    }

    /// Go's `authenticate`: equal work for unknown and disabled users.
    pub(super) async fn authenticate(
        &self,
        username: &str,
        password: &str,
    ) -> Result<Option<User>, String> {
        let row = self
            .db()
            .query_row(
                "SELECT id, username, is_admin, password_hash FROM users WHERE username = ? AND disabled_at IS NULL",
                [username],
                |r| {
                    Ok((
                        User {
                            id: r.get(0)?,
                            username: r.get(1)?,
                            is_admin: r.get(2)?,
                        },
                        r.get::<_, String>(3)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| e.log_text())?;
        let (user, encoded, found) = match row {
            Some((u, e)) if !e.is_empty() => (Some(u), e, true),
            _ => (None, self.dummy_hash(), false),
        };
        let _slot = self.hash_slots.acquire().await.map_err(|e| e.to_string())?;
        let password = password.to_string();
        let matched = tokio::task::spawn_blocking(move || check_password(&encoded, &password))
            .await
            .map_err(|e| e.to_string())?;
        match matched {
            Err(e) => Err(e),
            Ok(true) if found => Ok(user),
            Ok(_) => Ok(None),
        }
    }

    fn setup_state(&self) -> std::sync::MutexGuard<'_, super::Setup> {
        self.setup.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn dummy_hash(&self) -> String {
        self.dummy_hash
            .get_or_init(|| hash_password(&goenc::rand_text()))
            .clone()
    }

    /// Go's `hash`: Argon2id in a hashing slot.
    pub async fn hash(&self, password: &str) -> Result<String, String> {
        let _slot = self.hash_slots.acquire().await.map_err(|e| e.to_string())?;
        let password = password.to_string();
        tokio::task::spawn_blocking(move || hash_password(&password))
            .await
            .map_err(|e| e.to_string())
    }

    /// Go's `startSession`: replaces a presented session and signs `user_id` in.
    /// `prepare` runs in the same transaction and returns the user to sign in.
    pub fn start_session<E>(
        &self,
        r: &Req,
        resp: &mut Resp,
        prepare: impl FnOnce(&rusqlite::Transaction) -> Result<String, E>,
    ) -> Result<(), StartError<E>> {
        let mut db = self.db();
        let tx = db.transaction().map_err(|e| StartError::Db(e.log_text()))?;
        let user_id = prepare(&tx).map_err(StartError::Prepare)?;
        let db_err = |e: rusqlite::Error| StartError::Db(e.log_text());
        if let Some(c) = r.cookie(&self.cookie_name)
            && !c.is_empty()
        {
            tx.execute(
                "DELETE FROM sessions WHERE token_hash = ?",
                [hash_secret(&c)],
            )
            .map_err(db_err)?;
        }
        self.delete_expired_sessions(&tx).map_err(db_err)?;
        let token = goenc::rand_text();
        let now = now_unix();
        tx.execute(
            "INSERT INTO sessions (token_hash, user_id, created_at, last_seen_at, expires_at) VALUES (?, ?, ?, ?, ?)",
            params![hash_secret(&token), user_id, now, now, now + SESSION_ABSOLUTE],
        )
        .map_err(db_err)?;
        tx.commit().map_err(db_err)?;
        self.set_cookie(resp, &token, SESSION_ABSOLUTE);
        Ok(())
    }

    pub fn set_cookie(&self, resp: &mut Resp, value: &str, max_age: i64) {
        resp.cookie(&Cookie {
            name: self.cookie_name.clone(),
            value: value.into(),
            max_age,
            http_only: true,
            secure: self.secure,
        });
    }

    /// Go's `audit`.
    pub fn audit(
        &self,
        tx: &rusqlite::Connection,
        who: &Actor,
        action: &str,
        target_id: &str,
        target_name: &str,
        detail: &str,
    ) -> rusqlite::Result<()> {
        let now = now_unix();
        tx.execute(
            "DELETE FROM audit_log WHERE at <= ?",
            [now - AUDIT_RETENTION],
        )?;
        tx.execute(
            "INSERT INTO audit_log (at, actor_id, actor_name, action, target_id, target_name, detail, remote)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            params![now, who.id, who.name, action, target_id, target_name, detail, who.remote],
        )?;
        httpx::log(
            "INFO",
            "audit",
            &[
                ("action", action),
                ("actor", &who.name),
                ("target", target_name),
                ("detail", detail),
                ("remote", &who.remote),
            ],
        );
        Ok(())
    }

    fn render_login(
        &self,
        resp: Resp,
        status: u16,
        username: &str,
        error: &str,
        oidc: bool,
    ) -> Response {
        let data = obj([
            ("Name", DISPLAY_NAME.into()),
            ("Username", username.into()),
            ("Error", error.into()),
            ("Setup", self.setup_name().into()),
            ("OIDC", oidc.into()),
        ]);
        resp.html(status, gotmpl::page("login.html", false).execute(&data))
    }

    pub(super) fn login_page(&self, r: &Req) -> Response {
        match self.current_user(r) {
            Err(e) => Resp::new().server_error("load session", e),
            Ok(Some(_)) => Resp::new().redirect(&r.method, "/", 303),
            Ok(None) => self.render_login(Resp::new(), 200, "", "", self.cfg.login_mode == "oidc"),
        }
    }

    pub(super) async fn login(&self, mut r: Req) -> Response {
        let Ok(form) = r.parse_form(MAX_FORM_BYTES).await else {
            return self.render_login(
                Resp::new(),
                400,
                "",
                "The sign-in form could not be read.",
                false,
            );
        };
        let mut username = normalize_username(&form.post("username"));
        if username.len() > MAX_USERNAME_LEN {
            username =
                String::from_utf8_lossy(&username.as_bytes()[..MAX_USERNAME_LEN]).into_owned();
        }
        let now = goenc::now_nanos();
        if !self.ip_limit.allow(&r.remote, now) || !self.user_limit.allow(&username, now) {
            httpx::log("WARN", "login rate limited", &[("remote", &r.remote)]);
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return self.render_login(
                resp,
                429,
                &username,
                "Too many sign-in attempts. Wait a minute and try again.",
                false,
            );
        }
        let user = match self.authenticate(&username, &form.post("password")).await {
            Ok(u) => u,
            Err(e) => return Resp::new().server_error("authenticate", e),
        };
        let Some(user) = user else {
            httpx::log("INFO", "login failed", &[("remote", &r.remote)]);
            return self.render_login(
                Resp::new(),
                401,
                &username,
                "Incorrect username or password.",
                false,
            );
        };
        self.user_limit.reset(&username);
        let mut resp = Resp::new();
        let id = user.id.clone();
        if let Err(e) = self.start_session(&r, &mut resp, |_| Ok::<_, String>(id)) {
            return Resp::new().server_error("create session", e);
        }
        httpx::log(
            "INFO",
            "login succeeded",
            &[("user", &user.username), ("remote", &r.remote)],
        );
        resp.redirect(&r.method, "/", 303)
    }

    pub(super) fn logout(&self, r: &Req) -> Response {
        let mut resp = Resp::new();
        if let Some(c) = r.cookie(&self.cookie_name) {
            if !c.is_empty()
                && let Err(e) = self.db().execute(
                    "DELETE FROM sessions WHERE token_hash = ?",
                    [hash_secret(&c)],
                )
            {
                return Resp::new().server_error("delete session", e);
            }
            self.close_session_streams(&goenc::hex(&hash_secret(&c)));
        }
        self.set_cookie(&mut resp, "", -1);
        resp.redirect(&r.method, "/", 303)
    }

    /// Ends the live streams of a session; none are held here yet.
    fn close_session_streams(&self, hash: &str) {
        self.live.close_session(hash);
    }

    fn render_setup(
        &self,
        resp: Resp,
        status: u16,
        username: &str,
        error: &str,
        reset: bool,
    ) -> Response {
        let data = obj([
            ("Name", DISPLAY_NAME.into()),
            ("Username", username.into()),
            ("Error", error.into()),
            ("Reset", reset.into()),
        ]);
        resp.html(status, gotmpl::page("setup.html", false).execute(&data))
    }

    pub(super) async fn setup_page(&self) -> Response {
        let (kind, user) = self.pending_setup();
        if kind == SetupKind::None {
            return super::not_found();
        }
        self.render_setup(Resp::new(), 200, &user, "", kind == SetupKind::Reset)
    }

    pub(super) async fn setup_submit(&self, mut r: Req) -> Response {
        let (kind, reset_user) = self.pending_setup();
        if kind == SetupKind::None {
            return super::not_found();
        }
        let reset = kind == SetupKind::Reset;
        let mut username = reset_user;
        let Ok(form) = r.parse_form(MAX_FORM_BYTES).await else {
            return self.render_setup(
                Resp::new(),
                400,
                &username,
                "The setup form could not be read.",
                reset,
            );
        };
        if kind == SetupKind::Bootstrap {
            username = normalize_username(&form.post("username"));
            if !valid_username(&username) {
                return self.render_setup(Resp::new(), 400, &username,
                    "Use 1-64 lowercase letters, digits, dots, hyphens, or underscores, starting with a letter or digit.", reset);
            }
        }
        let password = form.post("password");
        let problem = password_problem(&username, &password, &form.post("confirm"));
        if !problem.is_empty() {
            return self.render_setup(Resp::new(), 400, &username, &problem, reset);
        }
        if !self.ip_limit.allow(&r.remote, goenc::now_nanos()) {
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return self.render_setup(
                resp,
                429,
                &username,
                "Too many attempts. Wait a minute and try again.",
                reset,
            );
        }
        let code = form.post("code");
        let sum = goenc::sha256(goenc::normalize_code(&code).as_bytes());
        let matches = |s: &super::Setup| s.kind == kind && kind != SetupKind::None && s.hash == sum;
        if !matches(&self.setup_state()) {
            httpx::log("WARN", "setup code rejected", &[("remote", &r.remote)]);
            return self.render_setup(
                Resp::new(),
                401,
                &username,
                "The setup code is incorrect or has already been used.",
                reset,
            );
        }
        let encoded = match self.hash(&password).await {
            Ok(h) => h,
            Err(e) => return Resp::new().server_error("hash password", e),
        };
        let mut state = self.setup_state();
        if !matches(&state) {
            return self.render_setup(
                Resp::new(),
                401,
                &username,
                "The setup code is incorrect or has already been used.",
                reset,
            );
        }
        let now = now_unix();
        let who = operator(&r.remote);
        let mut resp = Resp::new();
        let result = self.start_session(&r, &mut resp, |tx| -> Result<String, SetupError> {
            if kind == SetupKind::Bootstrap {
                let users: i64 = tx.query_row("SELECT COUNT(*) FROM users", [], |r| r.get(0))?;
                if users > 0 {
                    return Err(SetupError::Conflict);
                }
                let id = goenc::rand_text();
                tx.execute("INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at) VALUES (?, ?, ?, 1, ?, ?)",
                    params![id, username, encoded, now, now])?;
                self.audit(tx, &who, "account.create", &id, &username, "operator setup code; administrator")?;
                return Ok(id);
            }
            let id: String = tx.query_row("UPDATE users SET password_hash = ?, updated_at = ? WHERE username = ? RETURNING id",
                params![encoded, now, username], |r| r.get(0))?;
            tx.execute("DELETE FROM sessions WHERE user_id = ?", [&id])?;
            self.audit(tx, &who, "account.password.reset", &id, &username, "operator setup code; sessions ended")?;
            Ok(id)
        });
        match result {
            Err(StartError::Prepare(SetupError::Conflict)) => {
                *state = super::Setup {
                    kind: SetupKind::None,
                    user: String::new(),
                    hash: Vec::new(),
                };
                return super::not_found();
            }
            Err(e) => return Resp::new().server_error("complete setup", e),
            Ok(()) => {}
        }
        *state = super::Setup {
            kind: SetupKind::None,
            user: String::new(),
            hash: Vec::new(),
        };
        if kind == SetupKind::Bootstrap {
            httpx::log(
                "WARN",
                "administrator created; setup code consumed",
                &[("user", &username), ("remote", &r.remote)],
            );
        } else {
            httpx::log(
                "WARN",
                "password reset completed and other sessions revoked; remove APP_PASSWORD_RESET_USER and restart",
                &[("user", &username), ("remote", &r.remote)],
            );
        }
        resp.redirect(&r.method, "/", 303)
    }

    pub(super) fn me(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        // A Go map: keys in sorted order.
        #[derive(Serialize)]
        struct Me {
            #[serde(skip_serializing_if = "Option::is_none")]
            device: Option<DeviceJson>,
            is_admin: bool,
            push_titles: bool,
            username: String,
        }
        let body = Me {
            device: p.device.as_ref().map(|d| device_json(d, Some(d))),
            is_admin: p.user.is_admin,
            push_titles: self.cfg.push_titles,
            username: p.user.username.clone(),
        };
        Resp::new().json(200, &body)
    }

    /// Go's `authenticateAPI`: a device token or the web session.
    pub fn authenticate_api(&self, r: &Req) -> Result<Principal, Response> {
        self.authenticate_caller(r, false)
    }

    /// Go's `authenticateSender`: automation tokens too.
    pub fn authenticate_sender(&self, r: &Req) -> Result<Principal, Response> {
        self.authenticate_caller(r, true)
    }

    fn authenticate_caller(&self, r: &Req, allow_automation: bool) -> Result<Principal, Response> {
        let invalid = |code: &str, msg: &str| {
            let mut resp = Resp::new();
            resp.set("www-authenticate", "Bearer error=\"invalid_token\"");
            resp.error(401, code, msg)
        };
        if let Some(token) = bearer_token(r) {
            if token.starts_with("spa_") {
                if !allow_automation {
                    return Err(Resp::new().error(
                        403,
                        "TOKEN_SCOPE",
                        "An automation token can only send notes, links and files",
                    ));
                }
                return match self.automation_for_token(&token) {
                    Err(Lookup::Disabled) => Err(Resp::new().error(
                        403,
                        "ACCOUNT_DISABLED",
                        "This account is disabled; ask an administrator",
                    )),
                    Err(Lookup::Db(e)) => Err(Resp::new().server_error("load automation token", e)),
                    Err(Lookup::Revoked) | Ok(None) => Err(invalid(
                        "UNAUTHENTICATED",
                        "Automation token not recognized",
                    )),
                    Ok(Some((t, user))) => Ok(Principal {
                        user,
                        device: None,
                        automation: Some(t),
                    }),
                };
            }
            return match self.device_for_token(&token) {
                Err(Lookup::Revoked) => Err(invalid(
                    "DEVICE_REVOKED",
                    "This device was revoked; enroll it again with a new key",
                )),
                Err(Lookup::Disabled) => Err(Resp::new().error(
                    403,
                    "ACCOUNT_DISABLED",
                    "This account is disabled; ask an administrator",
                )),
                Err(Lookup::Db(e)) => Err(Resp::new().server_error("load device", e)),
                Ok(None) => Err(invalid(
                    "UNAUTHENTICATED",
                    "Device credential not recognized",
                )),
                Ok(Some((device, user))) => Ok(Principal {
                    user,
                    device: Some(device),
                    automation: None,
                }),
            };
        }
        match self.current_user(r) {
            Err(e) => Err(Resp::new().server_error("load session", e)),
            Ok(None) => Err(Resp::new().error(401, "UNAUTHENTICATED", "Sign in required")),
            Ok(Some(user)) => Ok(Principal {
                user,
                device: None,
                automation: None,
            }),
        }
    }

    /// Go's `requireWebSession`.
    pub fn require_web_session(&self, r: &Req) -> Result<User, Response> {
        let p = self.authenticate_api(r)?;
        if p.device.is_some() {
            return Err(Resp::new().error(
                403,
                "FORBIDDEN",
                "Use a signed-in web session for this action",
            ));
        }
        Ok(p.user)
    }

    /// Go's `webUser`: the signed-in user, or a redirect to sign-in.
    pub fn web_user(&self, r: &Req) -> Result<User, Response> {
        match self.current_user(r) {
            Err(e) => Err(Resp::new().server_error("load session", e)),
            Ok(None) => Err(Resp::new().redirect(&r.method, "/login", 303)),
            Ok(Some(u)) => Ok(u),
        }
    }

    /// Go's `deviceForToken`.
    pub fn device_for_token(&self, token: &str) -> Result<Option<(Device, User)>, Lookup> {
        if token.is_empty() || token.len() > MAX_SECRET_LEN {
            return Ok(None);
        }
        let row = self
            .read_db()
            .query_row(
                "SELECT d.id, d.name, d.created_at, d.last_seen_at, d.push_endpoint IS NOT NULL,
		d.revoked_at, u.id, u.username, u.is_admin, u.disabled_at
		FROM devices d JOIN users u ON u.id = d.user_id WHERE d.token_hash = ?",
                [hash_secret(token)],
                |r| {
                    Ok((
                        Device {
                            id: r.get(0)?,
                            name: r.get(1)?,
                            created_at: r.get(2)?,
                            last_seen_at: r.get(3)?,
                            push_registered: r.get(4)?,
                            color: String::new(),
                            settings: None,
                        },
                        r.get::<_, Option<i64>>(5)?,
                        User {
                            id: r.get(6)?,
                            username: r.get(7)?,
                            is_admin: r.get(8)?,
                        },
                        r.get::<_, Option<i64>>(9)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| Lookup::Db(e.log_text()))?;
        let Some((mut d, revoked, u, disabled)) = row else {
            return Ok(None);
        };
        if revoked.is_some() {
            return Err(Lookup::Revoked);
        }
        if disabled.is_some() {
            return Err(Lookup::Disabled);
        }
        let now = now_unix();
        if now - d.last_seen_at >= DEVICE_TOUCH {
            self.db()
                .execute(
                    "UPDATE devices SET last_seen_at = ? WHERE id = ?",
                    params![now, d.id],
                )
                .map_err(|e| Lookup::Db(e.log_text()))?;
            d.last_seen_at = now;
        }
        Ok(Some((d, u)))
    }

    /// Go's `automationForToken`.
    pub fn automation_for_token(
        &self,
        secret: &str,
    ) -> Result<Option<(AutomationToken, User)>, Lookup> {
        if secret.len() > MAX_SECRET_LEN {
            return Ok(None);
        }
        let row = self
            .read_db()
            .query_row(
                "SELECT t.id, t.name, t.created_at, coalesce(t.last_used_at, 0),
		u.id, u.username, u.is_admin, u.disabled_at
		FROM automation_tokens t JOIN users u ON u.id = t.user_id WHERE t.token_hash = ?",
                [hash_secret(secret)],
                |r| {
                    Ok((
                        AutomationToken {
                            id: r.get(0)?,
                            name: r.get(1)?,
                        },
                        r.get::<_, i64>(3)?,
                        User {
                            id: r.get(4)?,
                            username: r.get(5)?,
                            is_admin: r.get(6)?,
                        },
                        r.get::<_, Option<i64>>(7)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| Lookup::Db(e.log_text()))?;
        let Some((t, used, u, disabled)) = row else {
            return Ok(None);
        };
        if disabled.is_some() {
            return Err(Lookup::Disabled);
        }
        let now = now_unix();
        if now - used >= TOKEN_TOUCH {
            self.db()
                .execute(
                    "UPDATE automation_tokens SET last_used_at = ? WHERE id = ?",
                    params![now, t.id],
                )
                .map_err(|e| Lookup::Db(e.log_text()))?;
        }
        Ok(Some((t, u)))
    }
}

pub enum Lookup {
    Revoked,
    Disabled,
    Db(String),
}

pub enum StartError<E> {
    Db(String),
    Prepare(E),
}

impl<E: std::fmt::Display> std::fmt::Display for StartError<E> {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            StartError::Db(e) => f.write_str(e),
            StartError::Prepare(e) => e.fmt(f),
        }
    }
}

pub enum SetupError {
    Conflict,
    Db(rusqlite::Error),
}

impl From<rusqlite::Error> for SetupError {
    fn from(e: rusqlite::Error) -> Self {
        SetupError::Db(e)
    }
}

impl std::fmt::Display for SetupError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            SetupError::Conflict => f.write_str("an account already exists"),
            SetupError::Db(e) => f.write_str(&super::store::go_sqlite_error(e)),
        }
    }
}

/// Go's `bearerToken`: Some when an Authorization header is present.
pub fn bearer_token(r: &Req) -> Option<String> {
    let header = r.header("authorization");
    if header.is_empty() {
        return None;
    }
    let (scheme, token) = header.split_once(' ').unwrap_or((header, ""));
    if !equal_fold(scheme, "Bearer") {
        return Some(String::new());
    }
    Some(go_trim_space(token).to_string())
}

/// Go's `%q` for a plain string.
pub fn go_quote(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checks_go_hashes() {
        let h = hash_password("eight888");
        assert!(check_password(&h, "eight888").unwrap());
        assert!(!check_password(&h, "nine9999").unwrap());
    }
}
