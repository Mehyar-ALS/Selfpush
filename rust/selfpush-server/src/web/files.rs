//! Go's `http.ServeFileFS` for an embedded file: no modification time and no
//! ETag, so only `If-Match: *`, `If-None-Match: *` and byte ranges change the
//! answer. Ported from net/http/fs.go.

use axum::http::{HeaderMap, HeaderValue, Method, StatusCode, header};
use axum::response::Response;

use super::respond;

/// A file the Go server embeds from `internal/app/web`.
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
];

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

/// Go's `checkIfMatch` and `checkIfNoneMatch` with no ETag of our own:
/// only `*` matches. `star` is what `*` means for the header.
fn check_etag_list(value: Option<&str>, star: Cond, otherwise: Cond) -> Cond {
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
            return star;
        }
        match scan_etag(buf) {
            Some((_, remain)) => buf = remain,
            None => break,
        }
    }
    otherwise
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
pub fn serve(method: &Method, rh: &HeaderMap, asset: &Asset) -> Response {
    let get_or_head = method == Method::GET || method == Method::HEAD;
    let mut h = HeaderMap::new();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static(asset.content_type),
    );

    // checkPreconditions, with a zero modification time and no ETag.
    if check_etag_list(header_str(rh, header::IF_MATCH), Cond::True, Cond::False) == Cond::False {
        return respond(h, StatusCode::PRECONDITION_FAILED, Vec::new());
    }
    if check_etag_list(
        header_str(rh, header::IF_NONE_MATCH),
        Cond::False,
        Cond::True,
    ) == Cond::False
    {
        if get_or_head {
            return respond(HeaderMap::new(), StatusCode::NOT_MODIFIED, Vec::new());
        }
        return respond(h, StatusCode::PRECONDITION_FAILED, Vec::new());
    }
    let mut range = header_str(rh, header::RANGE).unwrap_or("");
    // checkIfRange: without a modification time or ETag, any If-Range fails.
    if !range.is_empty() && get_or_head && header_str(rh, header::IF_RANGE).is_some() {
        range = "";
    }

    let size = asset.body.len() as i64;
    let mut ranges = match parse_range(range, size) {
        Ok(r) => r,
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
    let (status, body) = match ranges.as_slice() {
        [] => (StatusCode::OK, asset.body.to_vec()),
        [(start, length)] => {
            h.insert(
                header::CONTENT_RANGE,
                value(&content_range(*start, *length, size)),
            );
            (
                StatusCode::PARTIAL_CONTENT,
                asset.body[*start as usize..(*start + *length) as usize].to_vec(),
            )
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
                        asset.content_type
                    )
                    .as_bytes(),
                );
                out.extend_from_slice(&asset.body[*start as usize..(*start + *length) as usize]);
            }
            out.extend_from_slice(format!("\r\n--{b}--\r\n").as_bytes());
            h.insert(
                header::CONTENT_TYPE,
                value(&format!("multipart/byteranges; boundary={b}")),
            );
            (StatusCode::PARTIAL_CONTENT, out)
        }
    };
    h.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    h.insert(header::CONTENT_LENGTH, value(&body.len().to_string()));
    let body = if method == Method::HEAD {
        Vec::new()
    } else {
        body
    };
    respond(h, status, body)
}
