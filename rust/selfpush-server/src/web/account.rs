//! Go's account_http.go: the Account page and changing one's own password.

use axum::response::Response;
use rusqlite::{OptionalExtension, params};

use super::App;
use super::auth::{Actor, MAX_FORM_BYTES, User, password_problem};
use super::goenc::{self, hash_secret};
use super::gotmpl::{self, obj};
use super::httpx::{self, Req, Resp};

/// Go's `accountPage` without `Nav`.
#[derive(Default)]
struct AccountPage {
    changed: bool,
    error: String,
}

enum ChangeError {
    NotFound,
    Db(String),
}

impl From<rusqlite::Error> for ChangeError {
    fn from(e: rusqlite::Error) -> Self {
        ChangeError::Db(super::store::go_sqlite_error(&e))
    }
}

impl App {
    /// `GET /account`.
    pub(super) fn page_account(&self, r: &Req) -> Response {
        let user = match self.web_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let page = AccountPage {
            changed: r.query("changed") == "1",
            ..Default::default()
        };
        self.render_account(Resp::new(), r, 200, &user, page)
    }

    fn render_account(
        &self,
        resp: Resp,
        r: &Req,
        status: u16,
        user: &User,
        page: AccountPage,
    ) -> Response {
        let encoded: Result<String, _> = self.db().query_row(
            "SELECT password_hash FROM users WHERE id = ?",
            [&user.id],
            |row| row.get(0),
        );
        let encoded = match encoded {
            Ok(e) => e,
            Err(e) => return Resp::new().server_error("load account", e),
        };
        let data = obj([
            ("Nav", self.nav(r, user, "account")),
            ("LocalMode", (self.cfg.login_mode == "local").into()),
            ("HasPassword", (!encoded.is_empty()).into()),
            ("Changed", page.changed.into()),
            ("Error", page.error.into()),
        ]);
        resp.html(status, gotmpl::page("account.html", true).execute(&data))
    }

    /// `POST /account/password`: needs the current password, so a session left
    /// open on a shared computer cannot lock the owner out. Other browser
    /// sessions end; devices and automation tokens keep working.
    pub(super) async fn page_change_password(&self, mut r: Req) -> Response {
        let user = match self.web_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let fail = |r: &Req, resp: Resp, status: u16, message: &str| {
            let page = AccountPage {
                error: message.into(),
                ..Default::default()
            };
            self.render_account(resp, r, status, &user, page)
        };
        let Ok(form) = r.parse_form(MAX_FORM_BYTES).await else {
            return fail(&r, Resp::new(), 400, "The form could not be read.");
        };
        let ip = r.remote.clone();
        let now = goenc::now_nanos();
        if !self.ip_limit.allow(&ip, now) || !self.user_limit.allow(&user.username, now) {
            httpx::log(
                "WARN",
                "password change rate limited",
                &[("user", &user.username), ("remote", &ip)],
            );
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return fail(
                &r,
                resp,
                429,
                "Too many attempts. Wait a minute and try again.",
            );
        }
        let current = form.post("current");
        let next = form.post("password");
        let checked = match self.authenticate(&user.username, &current).await {
            Ok(c) => c,
            Err(e) => return Resp::new().server_error("check password", e),
        };
        if checked.is_none_or(|c| c.id != user.id) {
            httpx::log(
                "INFO",
                "password change refused: wrong current password",
                &[("user", &user.username), ("remote", &ip)],
            );
            return fail(&r, Resp::new(), 400, "The current password is not right.");
        }
        let problem = password_problem(&user.username, &next, &form.post("confirm"));
        if !problem.is_empty() {
            return fail(&r, Resp::new(), 400, &problem);
        }
        if next == current {
            return fail(
                &r,
                Resp::new(),
                400,
                "The new password is the same as the current one.",
            );
        }
        self.user_limit.reset(&user.username);
        let encoded = match self.hash(&next).await {
            Ok(e) => e,
            Err(e) => return Resp::new().server_error("hash password", e),
        };
        match self.change_password(&r, &user, &encoded, &ip) {
            // The session ended, or the account was disabled, while the hash was made.
            Err(ChangeError::NotFound) => Resp::new().redirect(&r.method, "/login", 303),
            Err(ChangeError::Db(e)) => Resp::new().server_error("change password", e),
            Ok(ended) => {
                httpx::log(
                    "INFO",
                    "password changed",
                    &[
                        ("user", &user.username),
                        ("other_sessions_ended", &ended.to_string()),
                        ("remote", &ip),
                    ],
                );
                Resp::new().redirect(&r.method, "/account?changed=1", 303)
            }
        }
    }

    /// Go's `changePassword`: stores the new hash and ends every session of the
    /// account but the one making the change. Returns how many ended.
    fn change_password(
        &self,
        r: &Req,
        user: &User,
        encoded: &str,
        ip: &str,
    ) -> Result<usize, ChangeError> {
        let Some(cookie) = r.cookie(&self.cookie_name) else {
            return Err(ChangeError::NotFound);
        };
        let keep = hash_secret(&cookie);
        let mut db = self.db();
        let tx = db.transaction()?;
        let n = tx.execute(
            "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ? AND disabled_at IS NULL",
            params![encoded, goenc::now_unix(), user.id],
        )?;
        if n != 1 {
            return Err(ChangeError::NotFound);
        }
        let mine: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM sessions WHERE token_hash = ? AND user_id = ?",
                params![keep, user.id],
                |row| row.get(0),
            )
            .optional()?
            .unwrap_or(0);
        if mine != 1 {
            return Err(ChangeError::NotFound);
        }
        let ended = tx.execute(
            "DELETE FROM sessions WHERE user_id = ? AND token_hash != ?",
            params![user.id, keep],
        )?;
        let who = Actor {
            id: user.id.clone(),
            name: user.username.clone(),
            remote: ip.into(),
        };
        self.audit(
            &tx,
            &who,
            "account.password.change",
            &user.id,
            &user.username,
            "",
        )?;
        tx.commit()?;
        Ok(ended)
    }
}

/// Go's delivery.go: a fixed synthetic item for the Android delivery check.
const DELIVERY_ITEM_ID: &str = "ZGVsaXZlcnktdGVzdC0wMQ";
const DELIVERY_TOKEN: &str = "selfpush-delivery-spike-test-token-not-secret";

impl App {
    /// `GET /delivery-test`.
    pub(super) fn page_delivery_test(&self) -> Response {
        let data = obj([
            ("Name", super::DISPLAY_NAME.into()),
            ("ItemID", DELIVERY_ITEM_ID.into()),
            ("Token", DELIVERY_TOKEN.into()),
        ]);
        let body = gotmpl::page("delivery.html", false).execute(&data);
        let mut resp = Resp::new();
        resp.set(
            "content-security-policy",
            "default-src 'none'; script-src 'self'; style-src 'self'; connect-src https:; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
        );
        resp.html(200, body)
    }

    /// `GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ`: for the public test token or,
    /// when login is on, any active device credential.
    pub(super) fn api_delivery_item(&self, r: &Req) -> Response {
        let auth = r.header("authorization");
        let expected = format!("Bearer {DELIVERY_TOKEN}");
        if !goenc::constant_time_eq(auth.as_bytes(), expected.as_bytes()) {
            if !self.auth_on || auth.is_empty() {
                let mut resp = Resp::new();
                resp.set("www-authenticate", "Bearer realm=\"delivery-test\"");
                return resp.error(401, "UNAUTHORIZED", "Delivery test token required");
            }
            if let Err(resp) = self.authenticate_api(r) {
                return resp;
            }
        }
        #[derive(serde::Serialize)]
        struct Item {
            body: &'static str,
            id: &'static str,
            title: &'static str,
        }
        Resp::new().json(
            200,
            &Item {
                body: "Synthetic item fetched after wake",
                id: DELIVERY_ITEM_ID,
                title: "Delivery check",
            },
        )
    }
}
