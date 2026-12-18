//! Embedded files have no modification time or ETag. Only `If-Match: *`,
//! `If-None-Match: *` and byte ranges change the response.

use axum::body::Body;
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode, header};
use axum::response::Response;

use std::sync::LazyLock;

use sha2::{Digest, Sha256};

use super::{respond, respond_body};

/// A web asset embedded in the server binary.
pub struct Asset {
    pub path: &'static str,
    pub content_type: &'static str,
    pub body: &'static [u8],
    /// Registered only when sign-in is on (`auth.register` in Go).
    pub needs_login: bool,
}

pub static ASSETS: &[Asset] = &[
    Asset {
        path: "/style.css",
        content_type: "text/css; charset=utf-8",
        body: include_bytes!("../../web/style.css"),
        needs_login: false,
    },
    Asset {
        path: "/app.js",
        content_type: "text/javascript; charset=utf-8",
        body: include_bytes!("../../web/app.js"),
        needs_login: true,
    },
    Asset {
        path: "/inbox.js",
        content_type: "text/javascript; charset=utf-8",
        body: include_bytes!("../../web/inbox.js"),
        needs_login: true,
    },
    Asset {
        path: "/code.js",
        content_type: "text/javascript; charset=utf-8",
        body: include_bytes!("../../web/code.js"),
        needs_login: true,
    },
    Asset {
        path: "/delivery-test.js",
        content_type: "text/javascript; charset=utf-8",
        body: include_bytes!("../../web/delivery-test.js"),
        needs_login: false,
    },
    Asset {
        path: "/favicon.ico",
        content_type: "image/x-icon",
        body: include_bytes!("../../web/favicon.ico"),
        needs_login: false,
    },
    Asset {
        path: "/icon.svg",
        content_type: "image/svg+xml",
        body: include_bytes!("../../web/icon.svg"),
        needs_login: false,
    },
    Asset {
        path: "/apple-touch-icon.png",
        content_type: "image/png",
        body: include_bytes!("../../web/apple-touch-icon.png"),
        needs_login: false,
    },
];

impl Asset {
    /// The first 12 hex digits of the SHA-256 of the body: pages link to
    /// `path?v=version`, which changes whenever the file does.
    pub fn version(&self) -> &'static str {
        static VERSIONS: LazyLock<Vec<String>> = LazyLock::new(|| {
            ASSETS
                .iter()
                .map(|a| {
                    Sha256::digest(a.body)[..6]
                        .iter()
                        .map(|b| format!("{b:02x}"))
                        .collect()
                })
                .collect()
        });
        let i = ASSETS
            .iter()
            .position(|a| a.path == self.path)
            .expect("asset in ASSETS");
        &VERSIONS[i]
    }
}

/// `html` with every quoted asset path (`"/style.css"`) replaced by its
/// versioned URL (`"/style.css?v=..."`).
pub fn version_links(html: &str) -> String {
    let mut out = html.to_string();
    for a in ASSETS {
        let quoted = format!("\"{}\"", a.path);
        if out.contains(&quoted) {
            out = out.replace(&quoted, &format!("\"{}?v={}\"", a.path, a.version()));
        }
    }
    out
}

/// Go's `textproto.TrimString`.
fn trim(s: &str) -> &str {
    s.trim_matches([' ', '\t', '\n', '\r'])
}

/// Go's `scanETag`: the entity tag at the start of `s` and what follows it.
fn scan_etag(s: &str) -> Option<(&str, &str)> {
    let s = trim(s);
    let start = if s.starts_with("W/") { 2 } else { 0 };
    let b = s.as_bytes();
    if b.len() - start < 2 || b[start] != b'"' {
        return None;
    }
    for i in start + 1..b.len() {
        match b[i] {
            0x21 | 0x23..=0x7e | 0x80..=0xff => {}
            b'"' => return Some((&s[..=i], &s[i + 1..])),
            _ => return None,
        }
    }
    None
}

#[derive(PartialEq)]
enum Cond {
    None,
    True,
    False,
}

fn etag_strong_match(a: &str, b: &str) -> bool {
    a == b && a.starts_with('"')
}

fn etag_weak_match(a: &str, b: &str) -> bool {
    a.strip_prefix("W/").unwrap_or(a) == b.strip_prefix("W/").unwrap_or(b)
}

/// Go's `checkIfMatch` against the response's ETag ("" for none).
fn check_if_match(value: Option<&str>, etag: &str) -> Cond {
    let Some(mut im) = value else {
        return Cond::None;
    };
    loop {
        im = trim(im);
        if im.is_empty() {
            break;
        }
        if let Some(rest) = im.strip_prefix(',') {
            im = rest;
            continue;
        }
        if im.starts_with('*') {
            return Cond::True;
        }
        let Some((tag, remain)) = scan_etag(im) else {
            break;
        };
        if etag_strong_match(tag, etag) {
            return Cond::True;
        }
        im = remain;
    }
    Cond::False
}

/// Go's `checkIfNoneMatch`.
fn check_if_none_match(value: Option<&str>, etag: &str) -> Cond {
    let Some(mut buf) = value else {
        return Cond::None;
    };
    loop {
        buf = trim(buf);
        if buf.is_empty() {
            break;
        }
        if let Some(rest) = buf.strip_prefix(',') {
            buf = rest;
            continue;
        }
        if buf.starts_with('*') {
            return Cond::False;
        }
        let Some((tag, remain)) = scan_etag(buf) else {
            break;
        };
        if etag_weak_match(tag, etag) {
            return Cond::False;
        }
        buf = remain;
    }
    Cond::True
}

fn header_str(h: &HeaderMap, name: header::HeaderName) -> Option<&str> {
    h.get(name)
        .and_then(|v| v.to_str().ok())
        .filter(|v| !v.is_empty())
}

/// Go's `strconv.ParseInt(s, 10, 64)`.
fn parse_int(s: &str) -> Option<i64> {
    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
    if digits.is_empty() || !digits.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

enum RangeError {
    Invalid,
    NoOverlap,
}

/// Go's `parseRange`: (start, length) pairs.
fn parse_range(s: &str, size: i64) -> Result<Vec<(i64, i64)>, RangeError> {
    if s.is_empty() {
        return Ok(Vec::new());
    }
    let Some(list) = s.strip_prefix("bytes=") else {
        return Err(RangeError::Invalid);
    };
    let mut ranges = Vec::new();
    let mut no_overlap = false;
    for ra in list.split(',') {
        let ra = trim(ra);
        if ra.is_empty() {
            continue;
        }
        let Some((start, end)) = ra.split_once('-') else {
            return Err(RangeError::Invalid);
        };
        let (start, end) = (trim(start), trim(end));
        if start.is_empty() {
            if end.is_empty() || end.starts_with('-') {
                return Err(RangeError::Invalid);
            }
            let Some(mut i) = parse_int(end).filter(|i| *i >= 0) else {
                return Err(RangeError::Invalid);
            };
            if i > size {
                i = size;
            }
            ranges.push((size - i, i));
        } else {
            let Some(i) = parse_int(start).filter(|i| *i >= 0) else {
                return Err(RangeError::Invalid);
            };
            if i >= size {
                no_overlap = true;
                continue;
            }
            if end.is_empty() {
                ranges.push((i, size - i));
            } else {
                let Some(mut e) = parse_int(end).filter(|e| i <= *e) else {
                    return Err(RangeError::Invalid);
                };
                if e >= size {
                    e = size - 1;
                }
                ranges.push((i, e - i + 1));
            }
        }
    }
    if no_overlap && ranges.is_empty() {
        return Err(RangeError::NoOverlap);
    }
    Ok(ranges)
}

fn content_range(start: i64, length: i64, size: i64) -> String {
    format!("bytes {}-{}/{}", start, start + length - 1, size)
}

fn value(s: &str) -> HeaderValue {
    HeaderValue::from_str(s).unwrap_or_else(|_| HeaderValue::from_static(""))
}

/// Go's `serveError` then `http.Error`: plain text, without Cache-Control.
fn serve_error(text: &str, status: StatusCode, mut h: HeaderMap) -> Response {
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/plain; charset=utf-8"),
    );
    h.remove(header::ETAG);
    h.remove(header::LAST_MODIFIED);
    h.remove(header::CONTENT_ENCODING);
    h.remove(header::CONTENT_LENGTH);
    let mut res = respond(h, status, format!("{text}\n").into_bytes());
    res.headers_mut().remove(header::CACHE_CONTROL);
    res
}

/// A random multipart boundary, as Go's `mime/multipart` makes one.
fn boundary() -> String {
    let mut buf = [0u8; 30];
    let _ = getrandom::fill(&mut buf);
    buf.iter().map(|b| format!("{b:02x}")).collect()
}

/// Answers `req` with `asset` as Go's `serveContent` would.
///
/// A request for the current version (`?v=` as `version_links` writes it) may
/// be kept for a year: a changed file gets a new URL. Any other request keeps
/// the server's default `no-store`, so an outdated version is never cached
/// under a URL that pages may still use.
pub fn serve(method: &Method, raw_query: &str, rh: &HeaderMap, asset: &Asset) -> Response {
    let mut h = HeaderMap::new();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static(asset.content_type),
    );
    if raw_query == format!("v={}", asset.version()) {
        h.insert(
            header::CACHE_CONTROL,
            HeaderValue::from_static("public, max-age=31536000, immutable"),
        );
    }
    serve_content(method, rh, h, Content::Bytes(asset.body))
}

/// What `serve_content` sends.
pub enum Content<'a> {
    Bytes(&'a [u8]),
    /// An open file, sent from disk.
    File(std::fs::File),
}

impl Content<'_> {
    fn size(&self) -> std::io::Result<i64> {
        match self {
            Content::Bytes(b) => Ok(b.len() as i64),
            Content::File(f) => Ok(f.metadata()?.len() as i64),
        }
    }

    fn read_range(&self, start: i64, length: i64) -> std::io::Result<Vec<u8>> {
        match self {
            Content::Bytes(b) => Ok(b[start as usize..(start + length) as usize].to_vec()),
            Content::File(f) => {
                use std::os::unix::fs::FileExt;
                let mut buf = vec![0u8; length as usize];
                f.read_exact_at(&mut buf, start as u64)?;
                Ok(buf)
            }
        }
    }

    /// The bytes from `start` on, `length` of them, as a body.
    fn body(self, start: i64, length: i64) -> std::io::Result<Body> {
        match self {
            Content::Bytes(b) => Ok(Body::from(
                b[start as usize..(start + length) as usize].to_vec(),
            )),
            Content::File(f) => {
                use std::io::{Seek, SeekFrom};
                let mut f = f;
                f.seek(SeekFrom::Start(start as u64))?;
                let file =
                    tokio::io::AsyncReadExt::take(tokio::fs::File::from_std(f), length as u64);
                Ok(Body::from_stream(
                    tokio_util::io::ReaderStream::with_capacity(file, 64 << 10),
                ))
            }
        }
    }
}

/// Go's `http.ServeContent` with no name and no modification time: `h`
/// holds the headers the handler set, its Content-Type and ETag among them.
pub fn serve_content(
    method: &Method,
    rh: &HeaderMap,
    mut h: HeaderMap,
    content: Content<'_>,
) -> Response {
    let get_or_head = method == Method::GET || method == Method::HEAD;
    let etag = h
        .get(header::ETAG)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();

    // checkPreconditions, with a zero modification time.
    if check_if_match(header_str(rh, header::IF_MATCH), &etag) == Cond::False {
        return respond(h, StatusCode::PRECONDITION_FAILED, Vec::new());
    }
    if check_if_none_match(header_str(rh, header::IF_NONE_MATCH), &etag) == Cond::False {
        if get_or_head {
            // writeNotModified.
            h.remove(header::CONTENT_TYPE);
            h.remove(header::CONTENT_LENGTH);
            h.remove(header::CONTENT_ENCODING);
            return respond(h, StatusCode::NOT_MODIFIED, Vec::new());
        }
        return respond(h, StatusCode::PRECONDITION_FAILED, Vec::new());
    }
    let mut range = header_str(rh, header::RANGE).unwrap_or("");
    // checkIfRange: an entity tag must match strongly; a date never can.
    if !range.is_empty()
        && get_or_head
        && let Some(ir) = header_str(rh, header::IF_RANGE)
        && !scan_etag(ir).is_some_and(|(tag, _)| etag_strong_match(tag, &etag))
    {
        range = "";
    }
    let ctype = h
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    let size = match content.size() {
        Ok(s) => s,
        Err(e) => return serve_error(&e.to_string(), StatusCode::INTERNAL_SERVER_ERROR, h),
    };
    let mut ranges = match parse_range(range, size) {
        Ok(r) => r,
        Err(RangeError::NoOverlap) if size == 0 => Vec::new(),
        Err(RangeError::Invalid) => {
            return serve_error("invalid range", StatusCode::RANGE_NOT_SATISFIABLE, h);
        }
        Err(RangeError::NoOverlap) => {
            h.insert(header::CONTENT_RANGE, value(&format!("bytes */{size}")));
            return serve_error(
                "invalid range: failed to overlap",
                StatusCode::RANGE_NOT_SATISFIABLE,
                h,
            );
        }
    };
    if ranges.iter().map(|r| r.1).sum::<i64>() > size {
        ranges.clear();
    }
    let (status, send_size, body) = match ranges.as_slice() {
        [] => (StatusCode::OK, size, None),
        [(start, length)] => {
            h.insert(
                header::CONTENT_RANGE,
                value(&content_range(*start, *length, size)),
            );
            (StatusCode::PARTIAL_CONTENT, *length, None)
        }
        many => {
            let b = boundary();
            let mut out = Vec::new();
            for (n, (start, length)) in many.iter().enumerate() {
                if n > 0 {
                    out.extend_from_slice(b"\r\n");
                }
                out.extend_from_slice(
                    format!(
                        "--{b}\r\nContent-Range: {}\r\nContent-Type: {}\r\n\r\n",
                        content_range(*start, *length, size),
                        ctype
                    )
                    .as_bytes(),
                );
                match content.read_range(*start, *length) {
                    Ok(data) => out.extend_from_slice(&data),
                    Err(e) => {
                        return serve_error(&e.to_string(), StatusCode::RANGE_NOT_SATISFIABLE, h);
                    }
                }
            }
            out.extend_from_slice(format!("\r\n--{b}--\r\n").as_bytes());
            h.insert(
                header::CONTENT_TYPE,
                value(&format!("multipart/byteranges; boundary={b}")),
            );
            (StatusCode::PARTIAL_CONTENT, out.len() as i64, Some(out))
        }
    };
    h.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    h.insert(header::CONTENT_LENGTH, value(&send_size.to_string()));
    if method == Method::HEAD {
        return respond(h, status, Vec::new());
    }
    let body = match body {
        Some(out) => Body::from(out),
        None => {
            let start = ranges.first().map_or(0, |r| r.0);
            match content.body(start, send_size) {
                Ok(b) => b,
                Err(e) => return serve_error(&e.to_string(), StatusCode::RANGE_NOT_SATISFIABLE, h),
            }
        }
    };
    respond_body(h, status, body)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cache_control(query: &str) -> String {
        let asset = ASSETS.iter().find(|a| a.path == "/style.css").unwrap();
        let res = serve(&Method::GET, query, &HeaderMap::new(), asset);
        res.headers()[header::CACHE_CONTROL]
            .to_str()
            .unwrap()
            .to_string()
    }

    #[test]
    fn only_the_current_version_is_cached() {
        let style = ASSETS.iter().find(|a| a.path == "/style.css").unwrap();
        let current = format!("v={}", style.version());
        assert_eq!(
            cache_control(&current),
            "public, max-age=31536000, immutable"
        );
        assert_eq!(cache_control(""), "no-store");
        assert_eq!(cache_control("v=000000000000"), "no-store");
    }

    #[test]
    fn links_name_the_current_version() {
        let style = ASSETS.iter().find(|a| a.path == "/style.css").unwrap();
        let html = version_links(r#"<link href="/style.css"><a href="/style.css-not">"#);
        assert_eq!(
            html,
            format!(
                r#"<link href="/style.css?v={}"><a href="/style.css-not">"#,
                style.version()
            )
        );
    }
}
