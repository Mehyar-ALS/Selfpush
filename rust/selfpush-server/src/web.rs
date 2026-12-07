//! The HTTP side of the Rust server: handlers that answer exactly as the Go
//! server in `internal/app` does. The front door in `rust/app` routes to them.

mod files;

use std::sync::{Arc, Mutex};

use axum::body::Body;
use axum::extract::{Request, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode, header};
use axum::response::Response;

pub use files::{ASSETS, Asset};

/// What the handlers share: the settings read at start and the database.
#[derive(Clone)]
pub struct Server {
    /// None when `APP_LOGIN_MODE=disabled`: the sign-in routes do not exist.
    pub login_mode: Option<String>,
    db: Arc<Mutex<rusqlite::Connection>>,
}

impl Server {
    /// Reads the settings the Go server reads (`APP_DATA_DIR`, `APP_LOGIN_MODE`) and opens the database.
    pub fn from_env() -> Result<Self, String> {
        let value = |key: &str, default: &str| match std::env::var(key) {
            Ok(v) if !v.is_empty() => v,
            _ => default.to_string(),
        };
        let mode = value("APP_LOGIN_MODE", "local");
        if !matches!(mode.as_str(), "local" | "oidc" | "disabled") {
            return Err("APP_LOGIN_MODE must be local, oidc, or disabled".to_string());
        }
        let path = std::path::Path::new(&value("APP_DATA_DIR", "data")).join("app.db");
        let db = rusqlite::Connection::open(path).map_err(|e| e.to_string())?;
        db.busy_timeout(std::time::Duration::from_secs(5))
            .map_err(|e| e.to_string())?;
        Ok(Self {
            login_mode: (mode != "disabled").then_some(mode),
            db: Arc::new(Mutex::new(db)),
        })
    }
}

const CSP: &str = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

/// The headers the Go server sets on every response before routing.
pub fn base_headers() -> HeaderMap {
    let mut h = HeaderMap::new();
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    h.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    h.insert(
        header::REFERRER_POLICY,
        HeaderValue::from_static("no-referrer"),
    );
    h.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(CSP),
    );
    h
}

/// A response with the base headers, the given extra headers, status and body.
pub(crate) fn respond(mut headers: HeaderMap, status: StatusCode, body: Vec<u8>) -> Response {
    let mut all = base_headers();
    for (k, v) in headers.drain().filter_map(|(k, v)| k.map(|k| (k, v))) {
        all.insert(k, v);
    }
    let mut res = Response::new(Body::from(body));
    *res.status_mut() = status;
    *res.headers_mut() = all;
    res
}

/// Go's `writeJSON`: the value as JSON with a trailing newline.
pub(crate) fn json(status: StatusCode, body: &serde_json::Value) -> Response {
    let mut h = HeaderMap::new();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/json"),
    );
    let mut bytes = serde_json::to_vec(body).unwrap_or_default();
    bytes.push(b'\n');
    respond(h, status, bytes)
}

/// Go's `notFound`.
pub fn not_found() -> Response {
    json(
        StatusCode::NOT_FOUND,
        &serde_json::json!({"error": {"code": "NOT_FOUND", "message": "Endpoint not available"}}),
    )
}

/// `GET /healthz`.
pub async fn healthz() -> Response {
    json(StatusCode::OK, &serde_json::json!({"status": "ok"}))
}

/// `GET /readyz`: the database answers.
pub async fn readyz(State(server): State<Server>) -> Response {
    let ok = server
        .db
        .lock()
        .map(|db| db.query_row("SELECT 1", [], |_| Ok(())).is_ok())
        .unwrap_or(false);
    if ok {
        json(StatusCode::OK, &serde_json::json!({"status": "ok"}))
    } else {
        json(
            StatusCode::SERVICE_UNAVAILABLE,
            &serde_json::json!({"status": "unavailable"}),
        )
    }
}

/// `GET /favicon.ico`.
pub async fn favicon() -> Response {
    respond(HeaderMap::new(), StatusCode::NO_CONTENT, Vec::new())
}

/// The embedded files: `/style.css` always; the scripts only when sign-in is on.
pub async fn asset(State(server): State<Server>, req: Request) -> Response {
    let Some(asset) = ASSETS.iter().find(|a| a.path == req.uri().path()) else {
        return not_found();
    };
    if asset.needs_login && server.login_mode.is_none() {
        return not_found();
    }
    files::serve(&req, asset)
}

/// What `/readyz` answers when the database cannot be opened.
pub fn unavailable() -> Response {
    json(
        StatusCode::SERVICE_UNAVAILABLE,
        &serde_json::json!({"status": "unavailable"}),
    )
}
