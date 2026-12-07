//! The Rust server: answers exactly as the Go server in `internal/app` does.
//! `App::serve` is Go's `Handler`: base headers, the cross-origin check, the
//! `ServeMux` and the handlers. Routes not ported yet come back as
//! `Answer::Original`, for the front door to pass to the Go server.

mod account;
mod admin;
mod attachments;
pub mod auth;
mod bad;
pub mod config;
mod crypto;
mod devices;
mod files;
pub mod goenc;
pub mod gojson;
pub mod gotmpl;
pub mod httpx;
mod inbox;
mod limiter;
pub mod live;
mod migrations;
mod mime;
mod multipart;
mod mux;
mod oidc;
mod outbox;
mod qr;
pub mod serve;
mod store;
mod ui;
mod urltable;
pub mod urlx;

use std::sync::{Arc, Mutex, MutexGuard, OnceLock};

use axum::body::Body;
use axum::extract::{ConnectInfo, Request};
use axum::http::Method;
use axum::response::Response;

pub use bad::Bad;
pub use config::{Config, DISPLAY_NAME};
pub use files::{ASSETS, Asset};
use httpx::{Req, Resp};
use limiter::KeyedLimiter;
use mux::{Found, Pattern};

/// What `serve` decided.
pub enum Answer {
    Done(Response),
    /// Not ported yet: the Go server answers.
    Original(Request),
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum SetupKind {
    None,
    Bootstrap,
    Reset,
}

pub struct Setup {
    pub kind: SetupKind,
    pub user: String,
    pub hash: Vec<u8>,
}

/// Go's `Auth` and `Handler` state.
pub struct App {
    pub cfg: Config,
    pub version: String,
    db: Mutex<rusqlite::Connection>,
    /// Read-only connections for lookups, so reads do not queue behind one
    /// lock. WAL lets them read while the writer writes.
    readers: Vec<Mutex<rusqlite::Connection>>,
    /// Set when shutdown starts: the outbox stops, as Go cancels its context.
    stopping: std::sync::atomic::AtomicBool,
    stop_notify: tokio::sync::Notify,
    outbox_task: Mutex<Option<tokio::task::JoinHandle<()>>>,
    next_reader: std::sync::atomic::AtomicUsize,
    routes: Vec<Pattern>,
    /// False when `APP_LOGIN_MODE=disabled`: Go's `auth` is nil.
    pub auth_on: bool,
    pub cookie_name: String,
    pub secure: bool,
    pub hash_slots: tokio::sync::Semaphore,
    pub dummy_hash: OnceLock<String>,
    pub ip_limit: KeyedLimiter,
    pub user_limit: KeyedLimiter,
    pub enroll_limit: KeyedLimiter,
    pub exchange_limit: KeyedLimiter,
    pub send_limit: KeyedLimiter,
    pub setup: Mutex<Setup>,
    pub live: live::LiveHub,
    pub outbox_wake: tokio::sync::Notify,
    pub push_client: reqwest::Client,
    pub upload_slots: tokio::sync::Semaphore,
    pub download_slots: Arc<tokio::sync::Semaphore>,
    pub active_uploads: Mutex<std::collections::HashSet<String>>,
    pub oidc: Option<oidc::Oidc>,
}

/// Patterns the Rust handlers answer; the rest go to the original.
const PORTED: &[&str] = &[
    "/",
    "GET /healthz",
    "GET /readyz",
    "GET /favicon.ico",
    "GET /style.css",
    "GET /app.js",
    "GET /inbox.js",
    "GET /code.js",
    "GET /delivery-test.js",
    "GET /{$}",
    "GET /login",
    "POST /login",
    "POST /logout",
    "GET /setup",
    "POST /setup",
    "GET /api/v1/me",
    "POST /theme",
    "POST /api/v1/pushes",
    "GET /api/v1/pushes",
    "GET /api/v1/pushes/{id}",
    "DELETE /api/v1/pushes/{id}",
    "DELETE /api/v1/pushes",
    "POST /inbox/{id}/delete",
    "POST /inbox/clear",
    "GET /api/v1/devices/{id}/waiting",
    "GET /api/v1/events",
    "GET /api/v1/live",
    "GET /inbox",
    "POST /inbox",
    "PUT /api/v1/devices/{id}/push-endpoint",
    "DELETE /api/v1/devices/{id}/push-endpoint",
    "GET /devices",
    "GET /automation",
    "POST /devices/enrollments",
    "POST /devices/enrollments/{id}/cancel",
    "POST /devices/{id}/revoke",
    "POST /devices/tokens",
    "POST /devices/tokens/{id}/revoke",
    "POST /api/v1/enrollments",
    "DELETE /api/v1/enrollments/{id}",
    "POST /api/v1/enrollments/exchange",
    "GET /api/v1/devices",
    "GET /api/v1/devices/{id}",
    "DELETE /api/v1/devices/{id}",
    "PUT /api/v1/devices/{id}/color",
    "PUT /api/v1/devices/{id}/settings",
    "GET /api/v1/crypto/roster",
    "PUT /api/v1/devices/{id}/crypto-keys",
    "PUT /api/v1/crypto/vouches/{subject}",
    "POST /api/v1/crypto/pairing-messages",
    "GET /api/v1/crypto/pairing-messages",
    "POST /api/v1/crypto/envelopes",
    "GET /api/v1/crypto/envelopes",
    "DELETE /api/v1/crypto/envelopes/{id}",
    "POST /api/v1/uploads",
    "GET /api/v1/uploads/{id}",
    "PUT /api/v1/uploads/{id}/content",
    "POST /api/v1/uploads/{id}/completion",
    "GET /api/v1/attachments/{id}/content",
    "GET /api/v1/attachments/{id}/preview",
    "GET /account",
    "POST /account/password",
    "GET /delivery-test",
    "GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ",
    "GET /admin",
    "GET /admin/accounts/{id}",
    "POST /admin/accounts/{id}/invites/{invite}/cancel",
    "POST /admin/accounts/{id}/disable",
    "POST /admin/accounts/{id}/enable",
    "POST /admin/accounts/{id}/sessions/revoke",
    "POST /admin/accounts/{id}/devices/revoke",
    "POST /admin/accounts/{id}/devices/{device}/revoke",
    "POST /admin/accounts/{id}/unlink",
    "POST /admin/accounts/{id}/delete",
    "POST /admin/accounts",
    "POST /admin/accounts/{id}/password-invite",
    "POST /admin/accounts/{id}/link-invite",
    "GET /account/setup",
    "POST /account/setup",
    "GET /auth/oidc/callback",
    "GET /auth/oidc/login",
    "GET /auth/oidc/link",
    "GET /link",
    "POST /link",
];

impl App {
    /// Go's `main` up to serving: config, store, and `NewAuth`.
    pub fn from_env(version: &str) -> Result<Arc<App>, String> {
        goenc::start_clock();
        let cfg = config::load(&|k| std::env::var(k).unwrap_or_default())?;
        Self::start(cfg, version)
    }

    pub fn start(cfg: Config, version: &str) -> Result<Arc<App>, String> {
        let db = store::open(&cfg.data_dir)?;
        let readers = store::open_readers(&cfg.data_dir)?
            .into_iter()
            .map(Mutex::new)
            .collect();
        let secure = cfg.public_url.starts_with("https://");
        let auth_on = cfg.login_mode != "disabled";
        let routes = routes(&cfg).into_iter().map(Pattern::new).collect();
        let app = App {
            version: version.to_string(),
            db: Mutex::new(db),
            readers,
            stopping: std::sync::atomic::AtomicBool::new(false),
            stop_notify: tokio::sync::Notify::new(),
            outbox_task: Mutex::new(None),
            next_reader: std::sync::atomic::AtomicUsize::new(0),
            routes,
            auth_on,
            cookie_name: if secure {
                "__Host-selfpush_session".into()
            } else {
                "selfpush_session".into()
            },
            secure,
            hash_slots: tokio::sync::Semaphore::new(2),
            dummy_hash: OnceLock::new(),
            ip_limit: KeyedLimiter::new(6.0, 20, 10000),
            user_limit: KeyedLimiter::new(60.0, 5, 10000),
            enroll_limit: KeyedLimiter::new(30.0, 5, 10000),
            exchange_limit: KeyedLimiter::new(6.0, 10, 10000),
            send_limit: KeyedLimiter::new(2.0, 30, 10000),
            setup: Mutex::new(Setup {
                kind: SetupKind::None,
                user: String::new(),
                hash: Vec::new(),
            }),
            live: live::LiveHub::default(),
            outbox_wake: tokio::sync::Notify::new(),
            push_client: outbox::push_client(cfg.push_allow_private),
            upload_slots: tokio::sync::Semaphore::new(attachments::MAX_UPLOAD_SLOTS),
            download_slots: Arc::new(tokio::sync::Semaphore::new(attachments::MAX_DOWNLOAD_SLOTS)),
            active_uploads: Mutex::new(std::collections::HashSet::new()),
            oidc: cfg
                .oidc
                .clone()
                .map(|o| oidc::Oidc::new(o, &cfg.public_url, secure)),
            cfg,
        };
        if auth_on {
            app.new_auth()?;
        }
        let app = Arc::new(app);
        if auth_on && let Ok(rt) = tokio::runtime::Handle::try_current() {
            let task = rt.spawn(app.clone().run_outbox());
            *app.outbox_task.lock().unwrap_or_else(|e| e.into_inner()) = Some(task);
            rt.spawn(app.clone().check_oidc_provider());
        }
        Ok(app)
    }

    /// The database writer: one connection, as Go's `SetMaxOpenConns(1)`.
    pub fn db(&self) -> MutexGuard<'_, rusqlite::Connection> {
        self.db.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Starts shutdown: background work stops at its next step.
    pub fn begin_shutdown(&self) {
        self.stopping
            .store(true, std::sync::atomic::Ordering::SeqCst);
        self.stop_notify.notify_waiters();
    }

    pub fn is_stopping(&self) -> bool {
        self.stopping.load(std::sync::atomic::Ordering::SeqCst)
    }

    /// Resolves once shutdown has started.
    pub async fn stopped(&self) {
        loop {
            let notified = self.stop_notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self.is_stopping() {
                return;
            }
            notified.await;
        }
    }

    /// Waits for the outbox to stop, as Go's main waits on `outboxDone`
    /// before it closes the database.
    pub async fn wait_outbox(&self) {
        let task = self
            .outbox_task
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        if let Some(t) = task {
            let _ = t.await;
        }
    }

    /// A read-only connection: the first free reader, or the next in turn.
    /// It sees every write the writer has committed.
    pub fn read_db(&self) -> MutexGuard<'_, rusqlite::Connection> {
        let n = self.readers.len();
        if n == 0 {
            return self.db();
        }
        let start = self
            .next_reader
            .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        for i in 0..n {
            if let Ok(g) = self.readers[(start + i) % n].try_lock() {
                return g;
            }
        }
        self.readers[start % n]
            .lock()
            .unwrap_or_else(|e| e.into_inner())
    }

    /// Go's `Handler(...).ServeHTTP`.
    pub async fn serve(self: &Arc<Self>, req: Request) -> Answer {
        let method = req.method().clone();
        let path = req.uri().path().to_string();
        let raw_query = req.uri().query().unwrap_or("").to_string();
        let has_auth = req
            .headers()
            .get("authorization")
            .is_some_and(|v| !v.is_empty());
        let exempt = has_auth || (method == Method::POST && path == "/api/v1/enrollments/exchange");
        if !exempt && let Some(msg) = self.cross_origin(&req) {
            return Answer::Done(Resp::new().http_error(403, msg));
        }
        let (pattern, params) = match mux::find(&self.routes, method.as_str(), &path, &raw_query) {
            Found::Redirect(url) => {
                return Answer::Done(Resp::new().redirect(&method, &url, 307));
            }
            Found::Nothing => return Answer::Done(not_found()),
            Found::Route(p, params) => (p.text, params),
        };
        if !PORTED.contains(&pattern) {
            return Answer::Original(req);
        }
        let remote = req
            .extensions()
            .get::<ConnectInfo<std::net::SocketAddr>>()
            .map(|c| c.0.ip().to_string())
            .unwrap_or_else(|| "127.0.0.1".into());
        let (parts, body) = req.into_parts();
        let r = Req {
            method: parts.method,
            path,
            raw_query,
            headers: parts.headers,
            params,
            remote,
            conn: parts.extensions.get::<serve::ConnControl>().cloned(),
            body: Some(body),
        };
        Answer::Done(self.handle(pattern, r).await)
    }

    async fn handle(self: &Arc<Self>, pattern: &str, r: Req) -> Response {
        match pattern {
            "GET /healthz" => Resp::new().json(200, &serde_json::json!({"status": "ok"})),
            "GET /readyz" => self.readyz(),
            "GET /favicon.ico" => Resp::new().status(204),
            "GET /style.css"
            | "GET /app.js"
            | "GET /inbox.js"
            | "GET /code.js"
            | "GET /delivery-test.js" => {
                let asset = ASSETS
                    .iter()
                    .find(|a| pattern.ends_with(a.path))
                    .expect("asset");
                files::serve(&r.method, &r.headers, asset)
            }
            "GET /{$}" => self.index(&r),
            "GET /login" => self.login_page(&r),
            "POST /login" => self.login(r).await,
            "POST /logout" => self.logout(&r),
            "GET /setup" => self.setup_page().await,
            "POST /setup" => self.setup_submit(r).await,
            "GET /api/v1/me" => self.me(&r),
            "POST /theme" => self.theme(r).await,
            "POST /api/v1/pushes" => self.api_create_push(r).await,
            "GET /api/v1/pushes" => self.api_list_pushes(&r),
            "GET /api/v1/pushes/{id}" => self.api_get_push(&r),
            "DELETE /api/v1/pushes/{id}" => self.api_delete_push(&r),
            "DELETE /api/v1/pushes" => self.api_delete_pushes(&r),
            "POST /inbox/{id}/delete" => self.page_delete_push(r).await,
            "POST /inbox/clear" => self.page_clear_pushes(r).await,
            "GET /api/v1/devices/{id}/waiting" => self.api_waiting(&r),
            "GET /api/v1/events" => self.api_events(&r),
            "GET /api/v1/live" => self.api_live(&r),
            "GET /inbox" => self.page_inbox(&r),
            "POST /inbox" => self.page_send_note(r).await,
            "PUT /api/v1/devices/{id}/push-endpoint" => self.api_put_push_endpoint(r).await,
            "DELETE /api/v1/devices/{id}/push-endpoint" => self.api_delete_push_endpoint(&r),
            "GET /devices" => self.page_devices(&r),
            "GET /automation" => self.page_automation(&r),
            "POST /devices/enrollments" => self.page_create_enrollment(&r),
            "POST /devices/enrollments/{id}/cancel" => self.page_cancel_enrollment(&r),
            "POST /devices/{id}/revoke" => self.page_revoke_device(&r),
            "POST /devices/tokens" => self.page_create_token(r).await,
            "POST /devices/tokens/{id}/revoke" => self.page_revoke_token(&r),
            "POST /api/v1/enrollments" => self.api_create_enrollment(&r),
            "DELETE /api/v1/enrollments/{id}" => self.api_cancel_enrollment(&r),
            "POST /api/v1/enrollments/exchange" => self.api_exchange(r).await,
            "GET /api/v1/devices" => self.api_list_devices(&r),
            "GET /api/v1/devices/{id}" => self.api_get_device(&r),
            "DELETE /api/v1/devices/{id}" => self.api_revoke_device(&r),
            "PUT /api/v1/devices/{id}/color" => self.api_put_device_color(r).await,
            "PUT /api/v1/devices/{id}/settings" => self.api_put_device_settings(r).await,
            "GET /api/v1/crypto/roster" => self.api_crypto_roster(&r),
            "PUT /api/v1/devices/{id}/crypto-keys" => self.api_register_crypto_keys(r).await,
            "PUT /api/v1/crypto/vouches/{subject}" => self.api_vouch(r).await,
            "POST /api/v1/crypto/pairing-messages" => self.api_send_pairing_message(r).await,
            "GET /api/v1/crypto/pairing-messages" => self.api_take_pairing_messages(&r),
            "POST /api/v1/crypto/envelopes" => self.api_send_envelopes(r).await,
            "GET /api/v1/crypto/envelopes" => self.api_list_envelopes(&r),
            "DELETE /api/v1/crypto/envelopes/{id}" => self.api_ack_envelope(&r),
            "POST /api/v1/uploads" => self.api_reserve_upload(r).await,
            "GET /api/v1/uploads/{id}" => self.api_get_upload(&r),
            "PUT /api/v1/uploads/{id}/content" => self.api_put_upload_content(r).await,
            "POST /api/v1/uploads/{id}/completion" => self.api_complete_upload(r).await,
            "GET /api/v1/attachments/{id}/content" => self.api_download_attachment(&r),
            "GET /api/v1/attachments/{id}/preview" => self.api_preview_attachment(&r),
            "GET /account" => self.page_account(&r),
            "POST /account/password" => self.page_change_password(r).await,
            "GET /delivery-test" => self.page_delivery_test(),
            "GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ" => self.api_delivery_item(&r),
            "GET /admin" => self.page_admin(&r),
            "GET /admin/accounts/{id}" => self.page_admin_account(&r),
            "POST /admin/accounts/{id}/invites/{invite}/cancel" => {
                self.page_admin_cancel_invite(&r)
            }
            "POST /admin/accounts/{id}/disable" => self.page_admin_action(&r, "disable"),
            "POST /admin/accounts/{id}/enable" => self.page_admin_action(&r, "enable"),
            "POST /admin/accounts/{id}/sessions/revoke" => self.page_admin_action(&r, "sessions"),
            "POST /admin/accounts/{id}/devices/revoke" => self.page_admin_action(&r, "devices"),
            "POST /admin/accounts/{id}/devices/{device}/revoke" => {
                self.page_admin_action(&r, "device")
            }
            "POST /admin/accounts/{id}/unlink" => self.page_admin_action(&r, "unlink"),
            "POST /admin/accounts/{id}/delete" => self.page_admin_action(&r, "delete"),
            "POST /admin/accounts" => self.page_admin_create_account(r).await,
            "POST /admin/accounts/{id}/password-invite" => {
                self.page_admin_invite(&r, admin::INVITE_PASSWORD)
            }
            "POST /admin/accounts/{id}/link-invite" => {
                self.page_admin_invite(&r, admin::INVITE_LINK)
            }
            "GET /account/setup" => self.page_account_setup(),
            "POST /account/setup" => self.page_account_setup_submit(r).await,
            "GET /auth/oidc/callback" => self.page_oidc_callback(r).await,
            "GET /auth/oidc/login" => self.page_oidc_login(r).await,
            "GET /auth/oidc/link" => self.page_oidc_link(r).await,
            "GET /link" => self.page_link(),
            "POST /link" => self.page_link_submit(r).await,
            _ => not_found(),
        }
    }

    /// `CrossOriginProtection.Check`: the error text, or None when allowed.
    fn cross_origin(&self, req: &Request) -> Option<&'static str> {
        if matches!(*req.method(), Method::GET | Method::HEAD | Method::OPTIONS) {
            return None;
        }
        let h = |n: &str| {
            req.headers()
                .get(n)
                .and_then(|v| v.to_str().ok())
                .unwrap_or("")
        };
        let origin = h("origin");
        let trusted = self.auth_on && !origin.is_empty() && origin == self.cfg.public_url;
        match h("sec-fetch-site") {
            "" => {}
            "same-origin" | "none" => return None,
            _ => {
                return (!trusted)
                    .then_some("cross-origin request detected from Sec-Fetch-Site header");
            }
        }
        if origin.is_empty() {
            return None;
        }
        if origin_host(origin).is_some_and(|host| host == h("host")) {
            return None;
        }
        (!trusted).then_some(
            "cross-origin request detected, and/or browser is out of date: Sec-Fetch-Site is missing, and Origin does not match Host",
        )
    }

    fn readyz(&self) -> Response {
        let ok = self.db().query_row("SELECT 1", [], |_| Ok(())).is_ok();
        if ok {
            Resp::new().json(200, &serde_json::json!({"status": "ok"}))
        } else {
            httpx::log_error("readiness check failed", "database unavailable");
            Resp::new().json(503, &serde_json::json!({"status": "unavailable"}))
        }
    }

    /// `GET /{$}`: the landing page, or the inbox once signed in.
    fn index(&self, r: &Req) -> Response {
        use gotmpl::{V, obj};
        let mut setup = String::new();
        let mut oidc = false;
        if self.auth_on {
            let user = match self.current_user(r) {
                Ok(u) => u,
                Err(e) => {
                    httpx::log_error("load session", &e);
                    return Resp::new().http_error(500, "Unable to load session");
                }
            };
            if user.is_some() {
                return Resp::new().redirect(&r.method, "/inbox", 303);
            }
            setup = self.setup_name();
            oidc = self.cfg.login_mode == "oidc";
        }
        let data = obj([
            ("Name", DISPLAY_NAME.into()),
            ("Version", release_name(&self.version).into()),
            ("Setup", setup.into()),
            ("Link", V::from("")),
            ("LoginEnabled", self.auth_on.into()),
            ("OIDC", oidc.into()),
        ]);
        let body = gotmpl::page("index.html", false).execute(&data);
        Resp::new().html(200, body)
    }
}

/// Go's `releaseName`.
pub fn release_name(version: &str) -> String {
    if version.starts_with(|c: char| c.is_ascii_digit()) {
        format!("v{version}")
    } else {
        version.to_string()
    }
}

/// The host of an Origin value, as `url.Parse(origin).Host`.
fn origin_host(origin: &str) -> Option<String> {
    let u = config::Url::parse(origin)?;
    Some(u.host)
}

/// The routes Go registers for this configuration.
fn routes(cfg: &Config) -> Vec<&'static str> {
    let mut r = vec![
        "GET /delivery-test",
        "GET /delivery-test.js",
        "GET /v1/items/ZGVsaXZlcnktdGVzdC0wMQ",
    ];
    if cfg.login_mode != "disabled" {
        r.extend(["GET /login", "POST /logout"]);
        if cfg.login_mode == "local" {
            r.extend(["POST /login", "GET /setup", "POST /setup"]);
        }
        if cfg.oidc.is_some() {
            r.push("GET /auth/oidc/callback");
            r.push(if cfg.login_mode == "oidc" {
                "GET /auth/oidc/login"
            } else {
                "GET /auth/oidc/link"
            });
        }
        r.push("GET /api/v1/me");
        r.extend([
            "GET /devices",
            "GET /automation",
            "POST /devices/enrollments",
            "POST /devices/enrollments/{id}/cancel",
            "POST /devices/{id}/revoke",
            "POST /devices/tokens",
            "POST /devices/tokens/{id}/revoke",
            "POST /api/v1/enrollments",
            "DELETE /api/v1/enrollments/{id}",
            "POST /api/v1/enrollments/exchange",
            "GET /api/v1/devices",
            "GET /api/v1/devices/{id}",
            "DELETE /api/v1/devices/{id}",
            "PUT /api/v1/devices/{id}/color",
            "PUT /api/v1/devices/{id}/settings",
            "PUT /api/v1/devices/{id}/push-endpoint",
            "DELETE /api/v1/devices/{id}/push-endpoint",
            "GET /api/v1/crypto/roster",
            "PUT /api/v1/devices/{id}/crypto-keys",
            "PUT /api/v1/crypto/vouches/{subject}",
            "POST /api/v1/crypto/pairing-messages",
            "GET /api/v1/crypto/pairing-messages",
            "POST /api/v1/crypto/envelopes",
            "GET /api/v1/crypto/envelopes",
            "DELETE /api/v1/crypto/envelopes/{id}",
            "POST /api/v1/pushes",
            "GET /api/v1/pushes",
            "GET /api/v1/pushes/{id}",
            "DELETE /api/v1/pushes/{id}",
            "DELETE /api/v1/pushes",
            "POST /inbox/{id}/delete",
            "POST /inbox/clear",
            "GET /api/v1/devices/{id}/waiting",
            "GET /api/v1/events",
            "GET /api/v1/live",
            "GET /inbox",
            "POST /inbox",
            "GET /inbox.js",
            "POST /api/v1/uploads",
            "GET /api/v1/uploads/{id}",
            "PUT /api/v1/uploads/{id}/content",
            "POST /api/v1/uploads/{id}/completion",
            "GET /api/v1/attachments/{id}/content",
            "GET /admin",
            "GET /admin/accounts/{id}",
            "POST /admin/accounts/{id}/invites/{invite}/cancel",
            "POST /admin/accounts/{id}/disable",
            "POST /admin/accounts/{id}/enable",
            "POST /admin/accounts/{id}/sessions/revoke",
            "POST /admin/accounts/{id}/devices/revoke",
            "POST /admin/accounts/{id}/devices/{device}/revoke",
            "POST /admin/accounts/{id}/unlink",
            "POST /admin/accounts/{id}/delete",
            "GET /code.js",
        ]);
        if cfg.login_mode == "local" {
            r.extend([
                "POST /admin/accounts",
                "POST /admin/accounts/{id}/password-invite",
                "GET /account/setup",
                "POST /account/setup",
            ]);
        }
        if cfg.oidc.is_some() {
            r.extend([
                "POST /admin/accounts/{id}/link-invite",
                "GET /link",
                "POST /link",
            ]);
        }
        r.push("GET /account");
        if cfg.login_mode == "local" {
            r.push("POST /account/password");
        }
        r.extend([
            "POST /theme",
            "GET /app.js",
            "GET /api/v1/attachments/{id}/preview",
        ]);
    }
    r.extend([
        "GET /healthz",
        "GET /readyz",
        "GET /{$}",
        "GET /style.css",
        "GET /favicon.ico",
        "/",
    ]);
    r
}

/// Go's `notFound`.
pub fn not_found() -> Response {
    Resp::new().error(404, "NOT_FOUND", "Endpoint not available")
}

/// A response with `headers` over the base ones and a streamed body.
pub(crate) fn respond_body(
    headers: axum::http::HeaderMap,
    status: axum::http::StatusCode,
    body: Body,
) -> Response {
    let mut r = Resp::new();
    for (k, v) in headers.iter() {
        r.headers.insert(k.clone(), v.clone());
    }
    r.finish(status.as_u16(), body)
}

/// Kept for the asset handler's helpers in `files`.
pub(crate) fn respond(
    headers: axum::http::HeaderMap,
    status: axum::http::StatusCode,
    body: Vec<u8>,
) -> Response {
    let mut r = Resp::new();
    for (k, v) in headers.iter() {
        r.headers.insert(k.clone(), v.clone());
    }
    r.finish(status.as_u16(), Body::from(body))
}
