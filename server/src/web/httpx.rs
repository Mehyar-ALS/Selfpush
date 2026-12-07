//! The parts of Go's `net/http` the handlers lean on: responses, `http.Error`,
//! `http.Redirect`, cookies, forms and `path.Clean`.

use std::collections::HashMap;

use axum::body::Body;
use axum::http::{HeaderMap, HeaderName, HeaderValue, Method, StatusCode, header};
use axum::response::Response;
use serde::Serialize;

use super::goenc;

/// A request once routed: what the handlers read.
pub struct Req {
    pub method: Method,
    /// The escaped path, as `r.URL.EscapedPath()`.
    pub path: String,
    pub raw_query: String,
    pub headers: HeaderMap,
    pub params: HashMap<String, String>,
    /// The client's address without the port, as Go's `clientIP`.
    pub remote: String,
    /// The connection's deadlines, when the server is `serve::run`.
    pub conn: Option<super::serve::ConnControl>,
    pub body: Option<Body>,
}

impl Req {
    pub fn header(&self, name: &str) -> &str {
        self.headers
            .get(name)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("")
    }

    pub fn param(&self, name: &str) -> String {
        self.params.get(name).cloned().unwrap_or_default()
    }

    /// `r.URL.RequestURI()`.
    pub fn request_uri(&self) -> String {
        if self.raw_query.is_empty() {
            self.path.clone()
        } else {
            format!("{}?{}", self.path, self.raw_query)
        }
    }

    /// `r.URL.Query().Get(key)`.
    pub fn query(&self, key: &str) -> String {
        goenc::parse_query(&self.raw_query)
            .0
            .into_iter()
            .find(|(k, _)| k == key)
            .map(|(_, v)| v)
            .unwrap_or_default()
    }

    pub fn query_has(&self, key: &str) -> bool {
        goenc::parse_query(&self.raw_query)
            .0
            .iter()
            .any(|(k, _)| k == key)
    }

    /// `r.Cookie(name)`: the first valid cookie of that name.
    pub fn cookie(&self, name: &str) -> Option<String> {
        for line in self.headers.get_all(header::COOKIE) {
            let Ok(line) = line.to_str() else { continue };
            for part in line.split(';') {
                let part = part.trim_matches([' ', '\t']);
                if part.is_empty() {
                    continue;
                }
                let (n, v) = part.split_once('=').unwrap_or((part, ""));
                let n = n.trim_matches([' ', '\t']);
                if n != name || !is_token(n) {
                    continue;
                }
                let v = v.trim_matches([' ', '\t']);
                let v = if v.len() > 1 && v.starts_with('"') && v.ends_with('"') {
                    &v[1..v.len() - 1]
                } else {
                    v
                };
                if v.bytes()
                    .all(|b| (0x20..0x7f).contains(&b) && b != b'"' && b != b';' && b != b'\\')
                {
                    return Some(v.to_string());
                }
            }
        }
        None
    }

    /// Reads the whole body, failing once it passes `limit` bytes, as
    /// `http.MaxBytesReader` does.
    pub async fn body_bytes(&mut self, limit: usize) -> Result<Vec<u8>, BodyError> {
        let Some(body) = self.body.take() else {
            return Ok(Vec::new());
        };
        axum::body::to_bytes(body, limit)
            .await
            .map(|b| b.to_vec())
            .map_err(|_| BodyError)
    }

    /// Go's `r.ParseForm` for a POST: the body's form values (when the type is
    /// urlencoded) and the query's. Err when anything cannot be read.
    pub async fn parse_form(&mut self, limit: usize) -> Result<Form, BodyError> {
        let (query, query_bad) = goenc::parse_query(&self.raw_query);
        let mut post = Vec::new();
        let mut bad = false;
        if matches!(self.method, Method::POST | Method::PUT | Method::PATCH) {
            let ct = self.header("content-type");
            let ct = if ct.is_empty() {
                "application/octet-stream"
            } else {
                ct
            };
            match media_type(ct) {
                Some(t) if t == "application/x-www-form-urlencoded" => {
                    let body = self.body_bytes(limit).await?;
                    let text = String::from_utf8_lossy(&body);
                    let (v, b) = goenc::parse_query(&text);
                    post = v;
                    bad = b;
                }
                Some(_) => {}
                None => return Err(BodyError),
            }
        }
        let form = Form { post, query };
        if bad || query_bad {
            Err(BodyError)
        } else {
            Ok(form)
        }
    }

    /// Go's `r.FormValue`/`PostFormValue` path: parse errors are ignored.
    pub async fn form_lenient(&mut self, limit: usize) -> Form {
        let (query, _) = goenc::parse_query(&self.raw_query);
        let mut post = Vec::new();
        if matches!(self.method, Method::POST | Method::PUT | Method::PATCH)
            && media_type(self.header("content-type")).as_deref()
                == Some("application/x-www-form-urlencoded")
            && let Ok(body) = self.body_bytes(limit).await
        {
            post = goenc::parse_query(&String::from_utf8_lossy(&body)).0;
        }
        Form { post, query }
    }
}

/// A request body or form that could not be read.
#[derive(Debug)]
pub struct BodyError;

/// Go's `mime.ParseMediaType`, the type only: None when it does not parse.
pub fn media_type(v: &str) -> Option<String> {
    let base = v.split(';').next().unwrap_or("");
    let t = base.trim().to_ascii_lowercase();
    let (a, b) = t.split_once('/')?;
    if !is_token(a) || !is_token(b) {
        return None;
    }
    for p in v.split(';').skip(1) {
        let p = p.trim();
        if p.is_empty() {
            continue;
        }
        let (k, _) = p.split_once('=')?;
        if !is_token(k.trim()) {
            return None;
        }
    }
    Some(t)
}

fn is_token(s: &str) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&b))
}

/// Parsed form values: `PostForm` and the query.
pub struct Form {
    pub post: Vec<(String, String)>,
    pub query: Vec<(String, String)>,
}

impl Form {
    /// `r.PostForm.Get(key)`.
    pub fn post(&self, key: &str) -> String {
        first(&self.post, key)
    }
    /// `r.FormValue(key)`: the body first, then the query.
    pub fn value(&self, key: &str) -> String {
        self.post
            .iter()
            .chain(self.query.iter())
            .find(|(k, _)| k == key)
            .map(|(_, v)| v.clone())
            .unwrap_or_default()
    }
    pub fn all(&self, key: &str) -> Vec<String> {
        self.post
            .iter()
            .chain(self.query.iter())
            .filter(|(k, _)| k == key)
            .map(|(_, v)| v.clone())
            .collect()
    }
    pub fn post_has(&self, key: &str) -> bool {
        self.post.iter().any(|(k, _)| k == key)
    }
}

fn first(v: &[(String, String)], key: &str) -> String {
    v.iter()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v.clone())
        .unwrap_or_default()
}

const CSP: &str = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

/// A response under construction, as Go's `ResponseWriter` header map.
pub struct Resp {
    pub status: StatusCode,
    pub headers: HeaderMap,
    pub body: Body,
}

impl Default for Resp {
    fn default() -> Self {
        Self::new()
    }
}

impl Resp {
    /// The headers the Go server sets on every response before routing.
    pub fn new() -> Self {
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
        Resp {
            status: StatusCode::OK,
            headers: h,
            body: Body::empty(),
        }
    }

    pub fn set(&mut self, name: &str, value: &str) -> &mut Self {
        if let (Ok(n), Ok(v)) = (HeaderName::try_from(name), HeaderValue::from_str(value)) {
            self.headers.insert(n, v);
        }
        self
    }

    pub fn add(&mut self, name: &str, value: &str) -> &mut Self {
        if let (Ok(n), Ok(v)) = (HeaderName::try_from(name), HeaderValue::from_str(value)) {
            self.headers.append(n, v);
        }
        self
    }

    pub fn del(&mut self, name: &str) -> &mut Self {
        self.headers.remove(name);
        self
    }

    pub fn finish(self, status: u16, body: impl Into<Body>) -> Response {
        let mut res = Response::new(body.into());
        *res.status_mut() = StatusCode::from_u16(status).unwrap_or(StatusCode::OK);
        *res.headers_mut() = self.headers;
        res
    }

    /// `writeJSON`.
    pub fn json<T: Serialize + ?Sized>(mut self, status: u16, body: &T) -> Response {
        self.set("content-type", "application/json");
        self.finish(status, goenc::json_line(body))
    }

    /// `writeError`.
    pub fn error(self, status: u16, code: &str, message: &str) -> Response {
        self.json(
            status,
            &serde_json::json!({"error": {"code": code, "message": message}}),
        )
    }

    /// `http.Error`.
    pub fn http_error(mut self, status: u16, text: &str) -> Response {
        self.del("content-length");
        self.set("content-type", "text/plain; charset=utf-8");
        self.set("x-content-type-options", "nosniff");
        self.finish(status, format!("{text}\n"))
    }

    /// `w.WriteHeader(status)` with no body.
    pub fn status(self, status: u16) -> Response {
        self.finish(status, Body::empty())
    }

    /// `http.Redirect` for a URL on this site.
    pub fn redirect(mut self, method: &Method, url: &str, code: u16) -> Response {
        let mut url = url.to_string();
        if url.starts_with('/') {
            let (p, q) = match url.find('?') {
                Some(i) => (url[..i].to_string(), url[i..].to_string()),
                None => (url.clone(), String::new()),
            };
            let trailing = p.ends_with('/');
            let mut p = path_clean(&p);
            if trailing && !p.ends_with('/') {
                p.push('/');
            }
            url = p + &q;
        }
        let had_ct = self.headers.contains_key(header::CONTENT_TYPE);
        self.set("location", &hex_escape_non_ascii(&url));
        if !had_ct && (method == Method::GET || method == Method::HEAD) {
            self.set("content-type", "text/html; charset=utf-8");
        }
        let status = StatusCode::from_u16(code).unwrap_or(StatusCode::SEE_OTHER);
        let body = if method == Method::GET {
            format!(
                "<a href=\"{}\">{}</a>.\n\n",
                goenc::html_escape_redirect(&url),
                status.canonical_reason().unwrap_or("")
            )
        } else {
            String::new()
        };
        self.finish(code, body)
    }

    /// `render`: an HTML page.
    pub fn html(mut self, status: u16, body: String) -> Response {
        self.set("content-type", "text/html; charset=utf-8");
        self.finish(status, body)
    }

    /// `serverError`.
    pub fn server_error(self, action: &str, err: impl LogText) -> Response {
        log_error(action, &err.log_text());
        self.http_error(500, "Internal server error")
    }

    /// `http.SetCookie`.
    pub fn cookie(&mut self, c: &Cookie) -> &mut Self {
        let mut s = format!("{}={}", c.name, cookie_value(&c.value));
        s.push_str("; Path=/");
        if c.max_age > 0 {
            s.push_str(&format!("; Max-Age={}", c.max_age));
        } else if c.max_age < 0 {
            s.push_str("; Max-Age=0");
        }
        if c.http_only {
            s.push_str("; HttpOnly");
        }
        if c.secure {
            s.push_str("; Secure");
        }
        s.push_str("; SameSite=Lax");
        self.add("set-cookie", &s);
        self
    }
}

fn cookie_value(v: &str) -> String {
    let clean: String = v
        .chars()
        .filter(|&c| (' '..='~').contains(&c) && c != '"' && c != ';' && c != '\\')
        .collect();
    if clean.contains(' ') || clean.contains(',') {
        format!("\"{clean}\"")
    } else {
        clean
    }
}

/// A cookie with `Path=/` and `SameSite=Lax`, as every cookie of the server.
pub struct Cookie {
    pub name: String,
    pub value: String,
    pub max_age: i64,
    pub http_only: bool,
    pub secure: bool,
}

pub fn log_error(action: &str, err: &str) {
    log("ERROR", action, &[("error", err)]);
}

/// Attributes Go logs as numbers or booleans rather than strings.
const TYPED_LOG_KEYS: &[&str] = &[
    "attempt",
    "by_device",
    "count",
    "created",
    "other_sessions_ended",
    "recipients",
    "registered",
    "status",
];

pub fn log(level: &str, msg: &str, attrs: &[(&str, &str)]) {
    let q = |s: &str| serde_json::to_string(s).unwrap_or_default();
    let mut line = format!(
        "{{\"time\":{},\"level\":{},\"msg\":{}",
        q(&log_time()),
        q(level),
        q(msg)
    );
    for (k, v) in attrs {
        let raw = TYPED_LOG_KEYS.contains(k)
            && (*v == "true" || *v == "false" || v.parse::<i64>().is_ok());
        let v = if raw { v.to_string() } else { q(v) };
        line.push_str(&format!(",{}:{v}", q(k)));
    }
    line.push('}');
    println!("{line}");
}

/// The time as slog's JSON handler writes it: RFC 3339 with nanoseconds,
/// trailing zeros dropped, and Z for UTC.
fn log_time() -> String {
    let now = chrono::Local::now();
    let mut s = now.format("%Y-%m-%dT%H:%M:%S%.9f").to_string();
    while s.ends_with('0') {
        s.pop();
    }
    if s.ends_with('.') {
        s.pop();
    }
    if now.offset().local_minus_utc() == 0 {
        s.push('Z');
    } else {
        s.push_str(&now.format("%:z").to_string());
    }
    s
}

fn hex_escape_non_ascii(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b >= 0x80 {
            out.push_str(&format!("%{b:02x}"));
        } else {
            out.push(b as char);
        }
    }
    out
}

/// Go's `path.Clean`.
pub fn path_clean(p: &str) -> String {
    if p.is_empty() {
        return ".".into();
    }
    let rooted = p.starts_with('/');
    let mut parts: Vec<&str> = Vec::new();
    for seg in p.split('/') {
        match seg {
            "" | "." => {}
            ".." => {
                if parts.last().is_some_and(|l| *l != "..") {
                    parts.pop();
                } else if !rooted {
                    parts.push("..");
                }
            }
            s => parts.push(s),
        }
    }
    let joined = parts.join("/");
    match (rooted, joined.is_empty()) {
        (true, _) => format!("/{joined}"),
        (false, true) => ".".into(),
        (false, false) => joined,
    }
}

#[cfg(test)]
mod tests {
    use super::path_clean;

    #[test]
    fn cleans() {
        assert_eq!(path_clean("/api//me"), "/api/me");
        assert_eq!(path_clean("/a/../.."), "/");
        assert_eq!(path_clean("/a/./b/"), "/a/b");
    }
}

/// An error as Go writes it in the log. SQLite errors take modernc.org/sqlite's
/// form; the rest are their `Display` text.
pub trait LogText {
    fn log_text(&self) -> String;
}

impl LogText for rusqlite::Error {
    fn log_text(&self) -> String {
        super::store::go_sqlite_error(self)
    }
}

impl LogText for str {
    fn log_text(&self) -> String {
        self.to_string()
    }
}

impl LogText for String {
    fn log_text(&self) -> String {
        self.clone()
    }
}

impl<T: LogText + ?Sized> LogText for &T {
    fn log_text(&self) -> String {
        (**self).log_text()
    }
}

/// Types whose `Display` already gives Go's text.
macro_rules! log_text_by_display {
    ($($t:ty),*) => {$(
        impl LogText for $t {
            fn log_text(&self) -> String {
                self.to_string()
            }
        }
    )*};
}

log_text_by_display!(
    super::bad::Bad,
    super::admin::AdminErr,
    super::crypto::Refused,
    super::attachments::UpErr,
    std::io::Error
);

impl<E: std::fmt::Display> LogText for super::auth::StartError<E> {
    fn log_text(&self) -> String {
        self.to_string()
    }
}
