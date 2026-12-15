//! Accounts, invites, the audit log, and the admin, account setup and link pages.

use axum::response::Response;
use rusqlite::{Connection, OptionalExtension, Transaction, params};

use super::auth::{
    Actor, MAX_FORM_BYTES, MAX_SECRET_LEN, MAX_USERNAME_LEN, SESSION_IDLE, StartError, User,
    normalize_username, password_problem, valid_username,
};
use super::devices::revoke_devices_tx;
use super::goenc::{self, hash_secret, new_code, normalize_code, now_unix, rand_text};
use super::gotmpl::{self, V, obj};
use super::httpx::{self, Req, Resp};
use super::ui::display_time;
use super::{App, DISPLAY_NAME, not_found};

const PASSWORD_INVITE_LIFETIME: i64 = 24 * 3600;
const LINK_INVITE_LIFETIME: i64 = 3600;
const INVITE_RETENTION: i64 = 30 * 86400;
const AUDIT_PAGE_SIZE: i64 = 100;
pub const INVITE_PASSWORD: &str = "password";
pub const INVITE_LINK: &str = "link";

/// Allows code.js, which moves an invite code from the URL fragment into the form.
pub const CODE_PAGE_CSP: &str = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

/// Go's admin errors, and a database failure.
#[derive(Debug)]
pub enum AdminErr {
    SelfAction,
    NotFound,
    UsernameTaken,
    NotEmpty,
    Claimed,
    AlreadyLinked,
    Disabled,
    InviteInvalid,
    IdentityTaken,
    Db(String),
}

impl From<rusqlite::Error> for AdminErr {
    fn from(e: rusqlite::Error) -> Self {
        AdminErr::Db(super::store::go_sqlite_error(&e))
    }
}

impl std::fmt::Display for AdminErr {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AdminErr::Db(e) => f.write_str(e),
            other => write!(f, "{other:?}"),
        }
    }
}

/// Go's `adminProblem`: a status and message for a refused change.
fn admin_problem(err: &AdminErr) -> Option<(u16, &'static str)> {
    Some(match err {
        AdminErr::SelfAction => (409, "You cannot do this to your own account."),
        AdminErr::NotFound => (404, "That account or item no longer exists."),
        AdminErr::UsernameTaken => (409, "That username is already taken."),
        AdminErr::NotEmpty => (
            409,
            "Only accounts that never had pushes or devices can be deleted. Disable this account instead.",
        ),
        AdminErr::Claimed => (
            409,
            "This account is already set up or in use, so a setup code would let you take it over. For a forgotten password, the operator sets APP_PASSWORD_RESET_USER.",
        ),
        AdminErr::AlreadyLinked => (
            409,
            "This account is already linked to an Authelia identity. Unlink it first.",
        ),
        AdminErr::Disabled => (409, "Enable the account first."),
        _ => return None,
    })
}

/// Go's `Account`.
#[derive(Clone, Debug, Default)]
pub struct Account {
    pub id: String,
    pub username: String,
    pub is_admin: bool,
    pub has_password: bool,
    pub created_at: i64,
    pub disabled_at: i64,
    pub identities: i64,
    pub active_devices: i64,
    pub sessions: i64,
    pub pushes: i64,
}

pub struct Invite {
    pub id: String,
    pub kind: String,
    pub created_at: i64,
    pub expires_at: i64,
}

struct AuditEntry {
    at: i64,
    actor: String,
    action: String,
    target: String,
    detail: String,
    remote: String,
}

const ACCOUNT_COLUMNS: &str = "u.id, u.username, u.is_admin, u.password_hash != '', u.created_at, coalesce(u.disabled_at, 0),
	(SELECT COUNT(*) FROM identities i WHERE i.user_id = u.id),
	(SELECT COUNT(*) FROM devices d WHERE d.user_id = u.id AND d.revoked_at IS NULL),
	(SELECT COUNT(*) FROM sessions s WHERE s.user_id = u.id AND s.expires_at > ? AND s.last_seen_at > ?),
	(SELECT COUNT(*) FROM pushes p WHERE p.user_id = u.id AND p.deleted_at IS NULL)";

fn scan_account(r: &rusqlite::Row) -> rusqlite::Result<Account> {
    Ok(Account {
        id: r.get(0)?,
        username: r.get(1)?,
        is_admin: r.get(2)?,
        has_password: r.get(3)?,
        created_at: r.get(4)?,
        disabled_at: r.get(5)?,
        identities: r.get(6)?,
        active_devices: r.get(7)?,
        sessions: r.get(8)?,
        pushes: r.get(9)?,
    })
}

fn session_window() -> (i64, i64) {
    let now = now_unix();
    (now, now - SESSION_IDLE)
}

/// Go's `getAccount`.
pub fn get_account(db: &Connection, id: &str) -> Result<Account, AdminErr> {
    let (now, idle) = session_window();
    db.query_row(
        &format!("SELECT {ACCOUNT_COLUMNS} FROM users u WHERE u.id = ?"),
        params![now, idle, id],
        scan_account,
    )
    .optional()?
    .ok_or(AdminErr::NotFound)
}

fn list_accounts(db: &Connection) -> rusqlite::Result<Vec<Account>> {
    let (now, idle) = session_window();
    let mut st = db.prepare(&format!(
        "SELECT {ACCOUNT_COLUMNS} FROM users u ORDER BY u.username"
    ))?;
    st.query_map(params![now, idle], scan_account)?.collect()
}

fn audit_entries(
    db: &Connection,
    target_id: &str,
    limit: i64,
) -> rusqlite::Result<Vec<AuditEntry>> {
    let map = |r: &rusqlite::Row| {
        Ok(AuditEntry {
            at: r.get(0)?,
            actor: r.get(1)?,
            action: r.get(2)?,
            target: r.get(3)?,
            detail: r.get(4)?,
            remote: r.get(5)?,
        })
    };
    let base = "SELECT at, actor_name, action, target_name, detail, remote
		FROM audit_log ";
    if target_id.is_empty() {
        let mut st = db.prepare(&format!("{base} ORDER BY seq DESC LIMIT ?"))?;
        st.query_map(params![limit], map)?.collect()
    } else {
        let mut st = db.prepare(&format!(
            "{base}WHERE target_id = ? ORDER BY seq DESC LIMIT ?"
        ))?;
        st.query_map(params![target_id, limit], map)?.collect()
    }
}

/// Go's `findInvite`: the valid invite of `kind` for `code`, its user's ID
/// and username. It does not consume the invite.
pub fn find_invite(
    db: &Connection,
    kind: &str,
    code: &str,
) -> Result<(Invite, String, String), AdminErr> {
    let code = normalize_code(code);
    if code.is_empty() || code.len() > MAX_SECRET_LEN {
        return Err(AdminErr::InviteInvalid);
    }
    db.query_row(
        "SELECT i.id, i.kind, i.created_at, i.expires_at, u.id, u.username
		FROM invites i JOIN users u ON u.id = i.user_id
		WHERE i.code_hash = ? AND i.kind = ? AND i.used_at IS NULL AND i.cancelled_at IS NULL AND i.expires_at > ?
		AND u.disabled_at IS NULL",
        params![hash_secret(&code), kind, now_unix()],
        |r| {
            Ok((
                Invite {
                    id: r.get(0)?,
                    kind: r.get(1)?,
                    created_at: r.get(2)?,
                    expires_at: r.get(3)?,
                },
                r.get(4)?,
                r.get(5)?,
            ))
        },
    )
    .optional()?
    .ok_or(AdminErr::InviteInvalid)
}

/// Go's `useInvite`: marks a still-valid invite used and returns its user.
pub fn use_invite(tx: &Connection, invite_id: &str, kind: &str) -> Result<String, AdminErr> {
    let now = now_unix();
    tx.query_row(
        "UPDATE invites SET used_at = ?
		WHERE id = ? AND kind = ? AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ?
		AND user_id IN (SELECT id FROM users WHERE disabled_at IS NULL)
		RETURNING user_id",
        params![now, invite_id, kind, now],
        |r| r.get(0),
    )
    .optional()?
    .ok_or(AdminErr::InviteInvalid)
}

/// Go's `listenLabel`, with `net.SplitHostPort`.
fn listen_label(addr: &str) -> String {
    match split_host_port(addr) {
        None => addr.into(),
        Some(("", port)) => {
            format!("Port {port} on every network interface")
        }
        Some((host, port)) => format!("Port {port} on {host}"),
    }
}

fn split_host_port(addr: &str) -> Option<(&str, &str)> {
    let i = addr.rfind(':')?;
    let (host, port) = if let Some(rest) = addr.strip_prefix('[') {
        let end = rest.find(']')?;
        if end + 2 != i + 1 {
            // "]" must come right before the last ":".
            return None;
        }
        (&rest[..end], &addr[i + 1..])
    } else {
        let host = &addr[..i];
        if host.contains(':') {
            return None;
        }
        (host, &addr[i + 1..])
    };
    if host.contains(['[', ']']) || port.contains(['[', ']']) {
        return None;
    }
    Some((host, port))
}

impl App {
    /// Go's `configSettings`: the Compose settings in words. Secrets are never shown.
    fn config_settings(&self) -> V {
        let cfg = &self.cfg;
        let days = |secs: i64| {
            let n = secs / 86400;
            if n == 1 {
                "1 day".to_string()
            } else {
                format!("{n} days")
            }
        };
        let groups = |g: &[String]| {
            if g.is_empty() {
                "None".to_string()
            } else {
                g.join(", ")
            }
        };
        let setting = |label: &str, value: String, source: &str| {
            obj([
                ("Label", label.into()),
                ("Value", value.into()),
                ("Source", source.into()),
            ])
        };
        let mode_label = match cfg.login_mode.as_str() {
            "oidc" => "Authelia only",
            "disabled" => "Off: nobody can sign in",
            _ if cfg.oidc.is_some() => "Username and password; accounts can be linked to Authelia",
            _ => "Username and password",
        };
        let mut sign_in = vec![setting(
            "How people sign in",
            mode_label.into(),
            "APP_LOGIN_MODE",
        )];
        if cfg.login_mode == "local" {
            let reset = if cfg.password_reset_user.is_empty() {
                "Off".to_string()
            } else {
                format!(
                    "On for {}: each start logs a new setup code and signs them out. Remove it once the password is set.",
                    cfg.password_reset_user
                )
            };
            sign_in.push(setting("Password reset", reset, "APP_PASSWORD_RESET_USER"));
        }
        if let Some(o) = &cfg.oidc {
            sign_in.push(setting(
                "Authelia server",
                o.issuer.clone(),
                "APP_OIDC_ISSUER",
            ));
            sign_in.push(setting(
                "Authelia client",
                format!("{}, secret set (not shown)", o.client_id),
                "APP_OIDC_CLIENT_ID",
            ));
            sign_in.push(setting(
                "Groups allowed to sign in",
                groups(&o.allowed_groups),
                "APP_OIDC_ALLOWED_GROUPS",
            ));
            sign_in.push(setting(
                "Administrator groups",
                groups(&o.admin_groups),
                "APP_OIDC_ADMIN_GROUPS",
            ));
        } else if cfg.login_mode != "disabled" {
            sign_in.push(setting("Authelia", "Not set up".into(), "APP_OIDC_ISSUER"));
        }
        let private_networks = if cfg.push_allow_private {
            "Allowed, including plain HTTP"
        } else {
            "Not allowed"
        };
        let group = |title: &str, settings: Vec<V>| {
            obj([("Title", title.into()), ("Settings", V::List(settings))])
        };
        V::List(vec![
            group("Sign-in", sign_in),
            group(
                "Files and messages",
                vec![
                    setting(
                        "Largest file",
                        format!("{} MB", cfg.upload_max_bytes >> 20),
                        "APP_UPLOAD_MAX_MB",
                    ),
                    setting(
                        "Files stay downloadable for",
                        days(cfg.upload_retention_secs),
                        "APP_UPLOAD_RETENTION_DAYS",
                    ),
                    setting(
                        "Encrypted items wait for their device for",
                        format!("Up to {}", days(cfg.envelope_retention_secs)),
                        "APP_ENVELOPE_RETENTION_DAYS",
                    ),
                    setting(
                        "Push servers on private networks",
                        private_networks.into(),
                        "APP_PUSH_ALLOW_PRIVATE_NETWORKS",
                    ),
                    setting(
                        "Push titles",
                        if cfg.push_titles {
                            "On"
                        } else {
                            "Off: titles are not saved, shown or asked for"
                        }
                        .into(),
                        "APP_PUSH_TITLES",
                    ),
                ],
            ),
            group(
                "Server",
                vec![
                    setting("Public address", cfg.public_url.clone(), "APP_PUBLIC_URL"),
                    setting(
                        "Listens on",
                        listen_label(&cfg.listen_addr),
                        "APP_LISTEN_ADDR",
                    ),
                    setting(
                        "Data folder",
                        cfg.data_dir.to_string_lossy().into_owned(),
                        "APP_DATA_DIR",
                    ),
                ],
            ),
        ])
    }

    /// Go's `adminUser`: everyone but an administrator gets the 404 of an
    /// unknown path, so the pages do not reveal themselves.
    fn admin_user(&self, r: &Req) -> Result<User, Response> {
        let user = self.web_user(r)?;
        if !user.is_admin {
            return Err(not_found());
        }
        Ok(user)
    }

    fn admin_actor(r: &Req, user: &User) -> Actor {
        Actor {
            id: user.id.clone(),
            name: user.username.clone(),
            remote: r.remote.clone(),
        }
    }

    fn account_view(acct: &Account, me: &User) -> V {
        obj([
            ("ID", acct.id.clone().into()),
            ("Username", acct.username.clone().into()),
            ("Created", display_time(acct.created_at).into()),
            (
                "Disabled",
                if acct.disabled_at == 0 {
                    String::new()
                } else {
                    display_time(acct.disabled_at)
                }
                .into(),
            ),
            ("IsAdmin", acct.is_admin.into()),
            ("HasPassword", acct.has_password.into()),
            ("Self", (me.id == acct.id).into()),
            ("Identities", acct.identities.into()),
            ("Devices", acct.active_devices.into()),
            ("Sessions", acct.sessions.into()),
            ("Pushes", acct.pushes.into()),
        ])
    }

    fn audit_views(entries: Vec<AuditEntry>) -> V {
        list_or_nil(
            entries
                .into_iter()
                .map(|e| {
                    obj([
                        ("At", display_time(e.at).into()),
                        ("Actor", e.actor.into()),
                        ("Action", e.action.into()),
                        ("Target", e.target.into()),
                        ("Detail", e.detail.into()),
                        ("Remote", e.remote.into()),
                    ])
                })
                .collect(),
        )
    }

    /// Go's `newInvite`.
    fn new_invite_view(&self, kind: &str, username: &str, code: &str, inv: &Invite) -> V {
        let path = if kind == INVITE_LINK {
            "/link#"
        } else {
            "/account/setup#"
        };
        obj([
            ("Kind", kind.into()),
            ("Username", username.into()),
            ("Code", code.into()),
            ("URL", format!("{}{path}{code}", self.cfg.public_url).into()),
            ("Expires", display_time(inv.expires_at).into()),
        ])
    }

    fn render_admin(
        &self,
        r: &Req,
        status: u16,
        user: &User,
        error: &str,
        username: &str,
        new: V,
    ) -> Response {
        let loaded = {
            let db = self.db();
            list_accounts(&db)
                .map_err(|e| ("list accounts", e))
                .and_then(|a| {
                    audit_entries(&db, "", AUDIT_PAGE_SIZE)
                        .map(|e| (a, e))
                        .map_err(|e| ("list audit log", e))
                })
        };
        let (accounts, entries) = match loaded {
            Ok(v) => v,
            Err((action, e)) => return Resp::new().server_error(action, e),
        };
        let data = obj([
            ("Nav", self.nav(r, user, "admin")),
            ("Version", self.version.clone().into()),
            ("Error", error.into()),
            ("LocalMode", (self.cfg.login_mode == "local").into()),
            ("Username", username.into()),
            ("New", new),
            (
                "Accounts",
                list_or_nil(
                    accounts
                        .iter()
                        .map(|a| Self::account_view(a, user))
                        .collect(),
                ),
            ),
            ("Settings", self.config_settings()),
            ("Audit", Self::audit_views(entries)),
        ]);
        Resp::new().html(status, gotmpl::page("admin.html", true).execute(&data))
    }

    /// `GET /admin`.
    pub(super) fn page_admin(&self, r: &Req) -> Response {
        match self.admin_user(r) {
            Ok(user) => self.render_admin(r, 200, &user, "", "", V::Nil),
            Err(resp) => resp,
        }
    }

    /// `POST /admin/accounts`: the setup code shows in this response only.
    pub(super) async fn page_admin_create_account(&self, mut r: Req) -> Response {
        let user = match self.admin_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let Ok(form) = r.parse_form(MAX_FORM_BYTES).await else {
            return self.render_admin(&r, 400, &user, "The form could not be read.", "", V::Nil);
        };
        let username = normalize_username(&form.post("username"));
        if !valid_username(&username) {
            let shown = if username.len() > MAX_USERNAME_LEN {
                String::from_utf8_lossy(&username.as_bytes()[..MAX_USERNAME_LEN]).into_owned()
            } else {
                username
            };
            return self.render_admin(
                &r,
                400,
                &user,
                "Use 1-64 lowercase letters, digits, dots, hyphens, or underscores, starting with a letter or digit.",
                &shown,
                V::Nil,
            );
        }
        match self.create_local_account(&Self::admin_actor(&r, &user), &username) {
            Ok((acct, inv, code)) => {
                let new = self.new_invite_view(INVITE_PASSWORD, &acct.username, &code, &inv);
                self.render_admin(&r, 201, &user, "", "", new)
            }
            Err(e) => match admin_problem(&e) {
                Some((status, msg)) => self.render_admin(&r, status, &user, msg, &username, V::Nil),
                None => Resp::new().server_error("create account", e),
            },
        }
    }

    fn render_admin_account(
        &self,
        r: &Req,
        status: u16,
        user: &User,
        id: &str,
        error: &str,
        new: V,
    ) -> Response {
        let loaded = get_account(&self.db(), id);
        let acct = match loaded {
            Ok(a) => a,
            Err(AdminErr::NotFound) => {
                return self.render_admin(
                    r,
                    404,
                    user,
                    "That account no longer exists.",
                    "",
                    V::Nil,
                );
            }
            Err(e) => return Resp::new().server_error("load account", e),
        };
        let identities = match self.account_identities(id) {
            Ok(v) => v,
            Err(e) => return Resp::new().server_error("load identities", e),
        };
        let devices = match self.list_devices(id) {
            Ok(v) => v,
            Err(e) => return Resp::new().server_error("list devices", e),
        };
        let invites = match self.pending_invites(id) {
            Ok(v) => v,
            Err(e) => return Resp::new().server_error("list invites", e),
        };
        let entries = audit_entries(&self.db(), id, 20);
        let entries = match entries {
            Ok(v) => v,
            Err(e) => return Resp::new().server_error("list audit log", e),
        };
        let ever_had_devices: Result<bool, _> = self.db().query_row(
            "SELECT EXISTS(SELECT 1 FROM devices WHERE user_id = ?)",
            [id],
            |r| r.get(0),
        );
        let ever_had_devices = match ever_had_devices {
            Ok(v) => v,
            Err(e) => return Resp::new().server_error("count devices", e),
        };
        let oidc_mode = self.cfg.login_mode == "oidc";
        let me = acct.id == user.id;
        let enabled = acct.disabled_at == 0;
        let can_password_invite = self.cfg.login_mode == "local"
            && !me
            && enabled
            && !acct.is_admin
            && !acct.has_password
            && acct.identities == 0
            && acct.pushes == 0
            && acct.active_devices == 0;
        let can_link_invite = self.cfg.oidc.is_some() && enabled && acct.identities == 0;
        let can_unlink = acct.identities > 0 && !(me && oidc_mode);
        let can_delete = !me && acct.pushes == 0 && !ever_had_devices;
        let data = obj([
            ("Nav", self.nav(r, user, "admin")),
            ("Error", error.into()),
            ("Account", Self::account_view(&acct, user)),
            ("Identities", list_or_nil(identities)),
            (
                "Devices",
                list_or_nil(
                    devices
                        .iter()
                        .map(|d| {
                            obj([
                                ("ID", d.id.clone().into()),
                                ("Name", d.name.clone().into()),
                                ("Added", display_time(d.created_at).into()),
                                ("LastSeen", display_time(d.last_seen_at).into()),
                                ("PushRegistered", d.push_registered.into()),
                            ])
                        })
                        .collect(),
                ),
            ),
            (
                "Invites",
                list_or_nil(
                    invites
                        .iter()
                        .map(|i| {
                            obj([
                                ("ID", i.id.clone().into()),
                                ("Kind", i.kind.clone().into()),
                                ("Created", display_time(i.created_at).into()),
                                ("Expires", display_time(i.expires_at).into()),
                            ])
                        })
                        .collect(),
                ),
            ),
            ("New", new),
            ("Audit", Self::audit_views(entries)),
            ("CanPasswordInvite", can_password_invite.into()),
            ("CanLinkInvite", can_link_invite.into()),
            ("CanDelete", can_delete.into()),
            ("CanUnlink", can_unlink.into()),
            ("OIDCMode", oidc_mode.into()),
        ]);
        Resp::new().html(
            status,
            gotmpl::page("admin-account.html", true).execute(&data),
        )
    }

    fn account_identities(&self, user_id: &str) -> rusqlite::Result<Vec<V>> {
        let db = self.db();
        let mut st = db.prepare(
            "SELECT issuer, subject, created_at, coalesce(last_login_at, 0)
		FROM identities WHERE user_id = ? ORDER BY issuer",
        )?;
        st.query_map([user_id], |r| {
            let last: i64 = r.get(3)?;
            Ok(obj([
                ("Issuer", r.get::<_, String>(0)?.into()),
                ("Subject", r.get::<_, String>(1)?.into()),
                ("Linked", display_time(r.get(2)?).into()),
                (
                    "LastLogin",
                    if last == 0 {
                        "never".to_string()
                    } else {
                        display_time(last)
                    }
                    .into(),
                ),
            ]))
        })?
        .collect()
    }

    fn pending_invites(&self, user_id: &str) -> rusqlite::Result<Vec<Invite>> {
        let db = self.db();
        let mut st = db.prepare(
            "SELECT id, kind, created_at, expires_at FROM invites
		WHERE user_id = ? AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ? ORDER BY created_at",
        )?;
        st.query_map(params![user_id, now_unix()], |r| {
            Ok(Invite {
                id: r.get(0)?,
                kind: r.get(1)?,
                created_at: r.get(2)?,
                expires_at: r.get(3)?,
            })
        })?
        .collect()
    }

    /// `GET /admin/accounts/{id}`.
    pub(super) fn page_admin_account(&self, r: &Req) -> Response {
        match self.admin_user(r) {
            Ok(user) => self.render_admin_account(r, 200, &user, &r.param("id"), "", V::Nil),
            Err(resp) => resp,
        }
    }

    /// `POST /admin/accounts/{id}/password-invite` and `/link-invite`.
    pub(super) fn page_admin_invite(&self, r: &Req, kind: &str) -> Response {
        let user = match self.admin_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        let who = Self::admin_actor(r, &user);
        let issued = if kind == INVITE_LINK {
            self.issue_link_invite(&who, &id)
        } else {
            self.issue_password_invite(&who, &id)
        };
        match issued {
            Ok((acct, inv, code)) => {
                let new = self.new_invite_view(kind, &acct.username, &code, &inv);
                self.render_admin_account(r, 201, &user, &id, "", new)
            }
            Err(e) => match admin_problem(&e) {
                Some((status, msg)) => {
                    self.render_admin_account(r, status, &user, &id, msg, V::Nil)
                }
                None => Resp::new().server_error("create invite", e),
            },
        }
    }

    /// `POST /admin/accounts/{id}/invites/{invite}/cancel`.
    pub(super) fn page_admin_cancel_invite(&self, r: &Req) -> Response {
        let user = match self.admin_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let id = r.param("id");
        let res = self.cancel_invite(&Self::admin_actor(r, &user), &id, &r.param("invite"));
        self.finish_admin_action(r, &user, &id, res, "cancel invite")
    }

    /// Go's `adminAction`: the account changes that need no form fields.
    pub(super) fn page_admin_action(&self, r: &Req, action: &str) -> Response {
        let user = match self.admin_user(r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let who = Self::admin_actor(r, &user);
        let id = r.param("id");
        let res = match action {
            "disable" | "enable" => self.set_disabled(&who, &id, action == "disable"),
            "sessions" => self.revoke_sessions(&who, &id),
            "devices" => self.admin_revoke_devices(&who, &id, ""),
            "device" => self.admin_revoke_devices(&who, &id, &r.param("device")),
            "unlink" => self.unlink_identities(&who, &id),
            "delete" => match self.delete_account(&who, &id) {
                Ok(()) => return Resp::new().redirect(&r.method, "/admin", 303),
                Err(e) => Err(e),
            },
            _ => Ok(()),
        };
        self.finish_admin_action(r, &user, &id, res, action)
    }

    fn finish_admin_action(
        &self,
        r: &Req,
        user: &User,
        id: &str,
        res: Result<(), AdminErr>,
        action: &str,
    ) -> Response {
        match res {
            Ok(()) => Resp::new().redirect(&r.method, &format!("/admin/accounts/{id}"), 303),
            Err(e) => match admin_problem(&e) {
                Some((status, msg)) => self.render_admin_account(r, status, user, id, msg, V::Nil),
                None => Resp::new().server_error(&format!("admin {action}"), e),
            },
        }
    }

    /// Go's `adminTx`: runs `change` on the loaded account in a transaction,
    /// refusing administrators acting on themselves unless `allow_self`.
    fn admin_tx<T>(
        &self,
        who: &Actor,
        target_id: &str,
        allow_self: bool,
        change: impl FnOnce(&Transaction, &Account) -> Result<T, AdminErr>,
    ) -> Result<(Account, T), AdminErr> {
        if !allow_self && who.id == target_id {
            return Err(AdminErr::SelfAction);
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        let acct = get_account(&tx, target_id)?;
        let out = change(&tx, &acct)?;
        tx.commit()?;
        Ok((acct, out))
    }

    /// Go's `createInvite`: replaces the account's pending invites of `kind`
    /// and returns the new invite and its code, shown once.
    fn create_invite(
        &self,
        tx: &Connection,
        who: &Actor,
        acct: &Account,
        kind: &str,
    ) -> Result<(Invite, String), AdminErr> {
        let now = now_unix();
        let lifetime = if kind == INVITE_LINK {
            LINK_INVITE_LIFETIME
        } else {
            PASSWORD_INVITE_LIFETIME
        };
        let (code, grouped) = new_code();
        let inv = Invite {
            id: rand_text(),
            kind: kind.into(),
            created_at: now,
            expires_at: now + lifetime,
        };
        tx.execute(
            "DELETE FROM invites WHERE expires_at <= ?",
            [now - INVITE_RETENTION],
        )?;
        tx.execute(
            "UPDATE invites SET cancelled_at = ? WHERE user_id = ? AND kind = ?
			AND used_at IS NULL AND cancelled_at IS NULL AND expires_at > ?",
            params![now, acct.id, kind, now],
        )?;
        tx.execute(
            "INSERT INTO invites (id, kind, user_id, code_hash, created_by, created_at, expires_at)
			VALUES (?, ?, ?, ?, ?, ?, ?)",
            params![
                inv.id,
                kind,
                acct.id,
                hash_secret(&code),
                who.id,
                now,
                inv.expires_at
            ],
        )?;
        self.audit(
            tx,
            who,
            &format!("invite.{kind}.create"),
            &acct.id,
            &acct.username,
            &format!("expires {}", display_time(inv.expires_at)),
        )?;
        Ok((inv, grouped))
    }

    /// Go's `createLocalAccount`: an ordinary account without a password, and
    /// a password invite for it.
    fn create_local_account(
        &self,
        who: &Actor,
        username: &str,
    ) -> Result<(Account, Invite, String), AdminErr> {
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let taken: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM users WHERE username = ?)",
            [username],
            |r| r.get(0),
        )?;
        if taken {
            return Err(AdminErr::UsernameTaken);
        }
        let acct = Account {
            id: rand_text(),
            username: username.into(),
            created_at: now,
            ..Default::default()
        };
        tx.execute(
            "INSERT INTO users (id, username, password_hash, is_admin, created_at, updated_at)
		VALUES (?, ?, '', 0, ?, ?)",
            params![acct.id, username, now, now],
        )?;
        self.audit(
            &tx,
            who,
            "account.create",
            &acct.id,
            username,
            "local account",
        )?;
        let (inv, code) = self.create_invite(&tx, who, &acct, INVITE_PASSWORD)?;
        tx.commit()?;
        Ok((acct, inv, code))
    }

    /// Go's `issuePasswordInvite`: only for an account nobody uses yet, so an
    /// administrator cannot take one over.
    fn issue_password_invite(
        &self,
        who: &Actor,
        target_id: &str,
    ) -> Result<(Account, Invite, String), AdminErr> {
        let (acct, (inv, code)) = self.admin_tx(who, target_id, false, |tx, acct| {
            if acct.has_password
                || acct.identities > 0
                || acct.pushes > 0
                || acct.active_devices > 0
                || acct.is_admin
            {
                return Err(AdminErr::Claimed);
            }
            if acct.disabled_at != 0 {
                return Err(AdminErr::Disabled);
            }
            self.create_invite(tx, who, acct, INVITE_PASSWORD)
        })?;
        Ok((acct, inv, code))
    }

    /// Go's `issueLinkInvite`.
    fn issue_link_invite(
        &self,
        who: &Actor,
        target_id: &str,
    ) -> Result<(Account, Invite, String), AdminErr> {
        let (acct, (inv, code)) = self.admin_tx(who, target_id, true, |tx, acct| {
            if acct.identities > 0 {
                return Err(AdminErr::AlreadyLinked);
            }
            if acct.disabled_at != 0 {
                return Err(AdminErr::Disabled);
            }
            self.create_invite(tx, who, acct, INVITE_LINK)
        })?;
        Ok((acct, inv, code))
    }

    fn cancel_invite(&self, who: &Actor, target_id: &str, invite_id: &str) -> Result<(), AdminErr> {
        self.admin_tx(who, target_id, true, |tx, acct| {
            let kind: String = tx
                .query_row(
                    "UPDATE invites SET cancelled_at = ? WHERE id = ? AND user_id = ?
			AND used_at IS NULL AND cancelled_at IS NULL RETURNING kind",
                    params![now_unix(), invite_id, acct.id],
                    |r| r.get(0),
                )
                .optional()?
                .ok_or(AdminErr::NotFound)?;
            self.audit(
                tx,
                who,
                &format!("invite.{kind}.cancel"),
                &acct.id,
                &acct.username,
                "",
            )?;
            Ok(())
        })
        .map(|_| ())
    }

    /// Go's `setDisabled`: disabling ends sessions and live streams, cancels
    /// pending keys and invites, and blocks device credentials.
    fn set_disabled(&self, who: &Actor, target_id: &str, disable: bool) -> Result<(), AdminErr> {
        let now = now_unix();
        self.admin_tx(who, target_id, false, |tx, acct| {
            if disable == (acct.disabled_at != 0) {
                return Ok(());
            }
            if !disable {
                tx.execute(
                    "UPDATE users SET disabled_at = NULL, updated_at = ? WHERE id = ?",
                    params![now, acct.id],
                )?;
                self.audit(tx, who, "account.enable", &acct.id, &acct.username, "")?;
                return Ok(());
            }
            tx.execute(
                "UPDATE users SET disabled_at = ?, updated_at = ? WHERE id = ?",
                params![now, now, acct.id],
            )?;
            tx.execute("DELETE FROM sessions WHERE user_id = ?", [&acct.id])?;
            tx.execute(
                "UPDATE enrollments SET cancelled_at = ?
				WHERE user_id = ? AND consumed_at IS NULL AND cancelled_at IS NULL",
                params![now, acct.id],
            )?;
            tx.execute(
                "UPDATE invites SET cancelled_at = ?
				WHERE user_id = ? AND used_at IS NULL AND cancelled_at IS NULL",
                params![now, acct.id],
            )?;
            // Pending encrypted envelopes are cancelled, not restored on re-enable.
            tx.execute(
                "DELETE FROM envelopes WHERE recipient_device_id IN (SELECT id FROM devices WHERE user_id = ?)",
                [&acct.id],
            )?;
            tx.execute(
                "DELETE FROM pairing_messages WHERE recipient_device_id IN (SELECT id FROM devices WHERE user_id = ?)",
                [&acct.id],
            )?;
            self.audit(
                tx,
                who,
                "account.disable",
                &acct.id,
                &acct.username,
                &format!(
                    "ended {} sessions; {} devices blocked",
                    acct.sessions, acct.active_devices
                ),
            )?;
            Ok(())
        })?;
        if disable {
            self.live.close_user(target_id, true);
        }
        Ok(())
    }

    /// Go's `revokeSessions`: signs the account out everywhere; devices stay.
    fn revoke_sessions(&self, who: &Actor, target_id: &str) -> Result<(), AdminErr> {
        self.admin_tx(who, target_id, false, |tx, acct| {
            let n = tx.execute("DELETE FROM sessions WHERE user_id = ?", [&acct.id])?;
            self.audit(
                tx,
                who,
                "account.sessions.revoke",
                &acct.id,
                &acct.username,
                &format!("{n} sessions"),
            )?;
            Ok(())
        })?;
        self.live.close_user(target_id, false);
        Ok(())
    }

    /// Go's `adminRevokeDevices`: one device, or all when `device_id` is empty.
    fn admin_revoke_devices(
        &self,
        who: &Actor,
        target_id: &str,
        device_id: &str,
    ) -> Result<(), AdminErr> {
        let (_, (ids, cancelled)) = self.admin_tx(who, target_id, true, |tx, acct| {
            let mut name = String::new();
            if !device_id.is_empty() {
                name = tx
                    .query_row(
                        "SELECT name FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
                        params![device_id, acct.id],
                        |r| r.get(0),
                    )
                    .optional()?
                    .ok_or(AdminErr::NotFound)?;
            }
            let (ids, cancelled) = revoke_devices_tx(tx, &acct.id, device_id)?;
            if device_id.is_empty() {
                self.audit(
                    tx,
                    who,
                    "account.devices.revoke",
                    &acct.id,
                    &acct.username,
                    &format!("{} devices", ids.len()),
                )?;
            } else {
                self.audit(tx, who, "device.revoke", &acct.id, &acct.username, &name)?;
            }
            Ok((ids, cancelled))
        })?;
        self.after_revoke(target_id, &ids, cancelled);
        Ok(())
    }

    /// Go's `unlinkIdentities`. In OIDC mode this also ends the account's
    /// sessions, and administrators cannot unlink themselves.
    fn unlink_identities(&self, who: &Actor, target_id: &str) -> Result<(), AdminErr> {
        let oidc_mode = self.cfg.login_mode == "oidc";
        self.admin_tx(who, target_id, !oidc_mode, |tx, acct| {
            if acct.identities == 0 {
                return Err(AdminErr::NotFound);
            }
            tx.execute("DELETE FROM identities WHERE user_id = ?", [&acct.id])?;
            let mut detail = "";
            if oidc_mode {
                tx.execute("DELETE FROM sessions WHERE user_id = ?", [&acct.id])?;
                detail = "sessions ended";
            }
            self.audit(tx, who, "identity.unlink", &acct.id, &acct.username, detail)?;
            Ok(())
        })?;
        if oidc_mode {
            self.live.close_user(target_id, false);
        }
        Ok(())
    }

    /// Go's `deleteAccount`: only an account that never held pushes or devices.
    fn delete_account(&self, who: &Actor, target_id: &str) -> Result<(), AdminErr> {
        self.admin_tx(who, target_id, false, |tx, acct| {
            let devices: i64 = tx.query_row(
                "SELECT COUNT(*) FROM devices WHERE user_id = ?",
                [&acct.id],
                |r| r.get(0),
            )?;
            if devices > 0 || acct.pushes > 0 {
                return Err(AdminErr::NotEmpty);
            }
            tx.execute("DELETE FROM users WHERE id = ?", [&acct.id])?;
            self.audit(tx, who, "account.delete", &acct.id, &acct.username, "")?;
            Ok(())
        })?;
        self.live.close_user(target_id, true);
        Ok(())
    }

    fn render_account_setup(&self, resp: Resp, status: u16, error: &str) -> Response {
        let data = obj([("Name", DISPLAY_NAME.into()), ("Error", error.into())]);
        let mut resp = resp;
        resp.set("content-security-policy", CODE_PAGE_CSP);
        resp.html(
            status,
            gotmpl::page("account-setup.html", false).execute(&data),
        )
    }

    /// `GET /account/setup`.
    pub(super) fn page_account_setup(&self) -> Response {
        self.render_account_setup(Resp::new(), 200, "")
    }

    /// `POST /account/setup`: redeems a password invite; the person chooses
    /// the first password of the account and is signed in.
    pub(super) async fn page_account_setup_submit(&self, mut r: Req) -> Response {
        let Ok(form) = r.parse_form(MAX_FORM_BYTES).await else {
            return self.render_account_setup(Resp::new(), 400, "The form could not be read.");
        };
        let ip = r.remote.clone();
        if !self.ip_limit.allow(&ip, goenc::now_nanos()) {
            let mut resp = Resp::new();
            resp.set("retry-after", "60");
            return self.render_account_setup(
                resp,
                429,
                "Too many attempts. Wait a minute and try again.",
            );
        }
        const INVALID: &str = "This setup code is not valid. It may have expired, been cancelled, or been used. Ask your administrator for a new one.";
        let found = find_invite(&self.db(), INVITE_PASSWORD, &form.post("code"));
        let (inv, user_id, username) = match found {
            Ok(v) => v,
            Err(AdminErr::InviteInvalid) => {
                httpx::log("INFO", "account setup code rejected", &[("remote", &ip)]);
                return self.render_account_setup(Resp::new(), 400, INVALID);
            }
            Err(e) => return Resp::new().server_error("find invite", e),
        };
        let password = form.post("password");
        let problem = password_problem(&username, &password, &form.post("confirm"));
        if !problem.is_empty() {
            return self.render_account_setup(Resp::new(), 400, &problem);
        }
        let encoded = match self.hash(&password).await {
            Ok(e) => e,
            Err(e) => return Resp::new().server_error("hash password", e),
        };
        let mut resp = Resp::new();
        let started = self.start_session(&r, &mut resp, |tx| {
            let used = use_invite(tx, &inv.id, INVITE_PASSWORD)?;
            let n = tx.execute(
                "UPDATE users SET password_hash = ?, updated_at = ? WHERE id = ? AND password_hash = ''",
                params![encoded, now_unix(), used],
            )?;
            if n != 1 || used != user_id {
                return Err(AdminErr::InviteInvalid);
            }
            let who = Actor {
                id: used.clone(),
                name: username.clone(),
                remote: ip.clone(),
            };
            self.audit(tx, &who, "account.password.set", &used, &username, "setup code")?;
            Ok(used)
        });
        match started {
            Err(StartError::Prepare(AdminErr::InviteInvalid)) => {
                self.render_account_setup(Resp::new(), 400, INVALID)
            }
            Err(StartError::Prepare(e)) => Resp::new().server_error("set up account", e),
            Err(StartError::Db(e)) => Resp::new().server_error("set up account", e),
            Ok(()) => {
                httpx::log(
                    "INFO",
                    "account set up",
                    &[("user", &username), ("remote", &ip)],
                );
                resp.redirect(&r.method, "/", 303)
            }
        }
    }
}

fn list_or_nil(v: Vec<V>) -> V {
    if v.is_empty() { V::Nil } else { V::List(v) }
}
