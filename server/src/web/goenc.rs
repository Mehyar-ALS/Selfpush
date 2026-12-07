//! Encodings the Go server gets from its standard library: `encoding/json`
//! output, `time` formats, `crypto/rand.Text`, base32 codes and SHA-256.

use chrono::{DateTime, Utc};
use serde::Serialize;
use sha2::{Digest, Sha256};

/// Go's `json.Encoder.Encode`: compact JSON with `<`, `>`, `&`, U+2028 and
/// U+2029 escaped, and a trailing newline.
pub fn json_line<T: Serialize + ?Sized>(value: &T) -> Vec<u8> {
    let raw = serde_json::to_string(value).unwrap_or_else(|_| "null".into());
    let mut out = String::with_capacity(raw.len() + 1);
    // These characters only occur inside strings, so replacing them is safe.
    for c in raw.chars() {
        match c {
            '<' => out.push_str("\\u003c"),
            '>' => out.push_str("\\u003e"),
            '&' => out.push_str("\\u0026"),
            '\u{2028}' => out.push_str("\\u2028"),
            '\u{2029}' => out.push_str("\\u2029"),
            c => out.push(c),
        }
    }
    out.push('\n');
    out.into_bytes()
}

/// A Unix time in seconds as Go marshals a `time.Time` in UTC.
pub fn rfc3339(unix: i64) -> String {
    utc(unix).format("%Y-%m-%dT%H:%M:%SZ").to_string()
}

pub fn utc(unix: i64) -> DateTime<Utc> {
    DateTime::from_timestamp(unix, 0).unwrap_or_default()
}

/// Seconds since the Unix epoch, as Go's `time.Now().Unix()`.
pub fn now_unix() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs() as i64)
}

/// Nanoseconds since the Unix epoch.
pub fn now_nanos() -> i128 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_nanos() as i128)
}

const BASE32: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

pub fn random_bytes(n: usize) -> Vec<u8> {
    let mut b = vec![0u8; n];
    getrandom::fill(&mut b).expect("random bytes");
    b
}

/// Go's `crypto/rand.Text`: 26 base32 characters, 130 random bits.
pub fn rand_text() -> String {
    random_bytes(26)
        .iter()
        .map(|b| BASE32[(b % 32) as usize] as char)
        .collect()
}

/// Standard base32 with padding, as Go's `base32.StdEncoding`.
pub fn base32_std(data: &[u8]) -> String {
    let mut out = String::new();
    for chunk in data.chunks(5) {
        let mut buf = [0u8; 5];
        buf[..chunk.len()].copy_from_slice(chunk);
        let n = u64::from_be_bytes([0, 0, 0, buf[0], buf[1], buf[2], buf[3], buf[4]]);
        let chars = match chunk.len() {
            1 => 2,
            2 => 4,
            3 => 5,
            4 => 7,
            _ => 8,
        };
        for i in 0..8 {
            if i < chars {
                out.push(BASE32[((n >> (35 - 5 * i)) & 31) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

/// Go's `newCode`: a random 160-bit base32 code, plain and grouped by four.
pub fn new_code() -> (String, String) {
    let plain = base32_std(&random_bytes(20));
    let grouped = plain
        .as_bytes()
        .chunks(4)
        .map(|c| std::str::from_utf8(c).unwrap_or_default())
        .collect::<Vec<_>>()
        .join("-");
    (plain, grouped)
}

/// Go's `normalizeCode`.
pub fn normalize_code(code: &str) -> String {
    go_trim_space(code)
        .replace(['-', ' '], "")
        .to_uppercase_go()
}

pub fn sha256(data: &[u8]) -> Vec<u8> {
    Sha256::digest(data).to_vec()
}

/// Go's `hashSecret`.
pub fn hash_secret(secret: &str) -> Vec<u8> {
    sha256(secret.as_bytes())
}

pub fn hex(data: &[u8]) -> String {
    data.iter().map(|b| format!("{b:02x}")).collect()
}

/// Go's `strings.TrimSpace`: Unicode white space at both ends.
pub fn go_trim_space(s: &str) -> &str {
    s.trim_matches(is_go_space)
}

/// Go's `unicode.IsSpace`.
pub fn is_go_space(c: char) -> bool {
    matches!(
        c,
        '\t' | '\n' | '\u{b}' | '\u{c}' | '\r' | ' ' | '\u{85}' | '\u{a0}'
    ) || (c as u32 > 0xff && c.is_whitespace())
}

/// Go's `strings.Fields`.
pub fn go_fields(s: &str) -> Vec<&str> {
    s.split(is_go_space).filter(|f| !f.is_empty()).collect()
}

pub trait GoCase {
    fn to_lowercase_go(&self) -> String;
    fn to_uppercase_go(&self) -> String;
}

impl GoCase for str {
    /// Go's `strings.ToLower`: one rune to one rune.
    fn to_lowercase_go(&self) -> String {
        self.chars().map(go_lower).collect()
    }
    fn to_uppercase_go(&self) -> String {
        self.chars().map(go_upper).collect()
    }
}

impl GoCase for String {
    fn to_lowercase_go(&self) -> String {
        self.as_str().to_lowercase_go()
    }
    fn to_uppercase_go(&self) -> String {
        self.as_str().to_uppercase_go()
    }
}

/// `unicode.ToLower` for one rune: Rust's mapping when it is a single rune.
pub fn go_lower(c: char) -> char {
    if c == '\u{130}' {
        return 'i';
    }
    let mut it = c.to_lowercase();
    match (it.next(), it.next()) {
        (Some(l), None) => l,
        _ => c,
    }
}

pub fn go_upper(c: char) -> char {
    let mut it = c.to_uppercase();
    match (it.next(), it.next()) {
        (Some(u), None) => u,
        _ => c,
    }
}

/// Go's `strings.EqualFold` (simple case folding).
pub fn equal_fold(a: &str, b: &str) -> bool {
    let mut x = a.chars();
    let mut y = b.chars();
    loop {
        match (x.next(), y.next()) {
            (None, None) => return true,
            (Some(p), Some(q)) => {
                if p != q && go_lower(p) != go_lower(q) && go_upper(p) != go_upper(q) {
                    return false;
                }
            }
            _ => return false,
        }
    }
}

/// Go's `html.EscapeString`-like replacement used by `http.Redirect` bodies.
pub fn html_escape_redirect(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&#34;"),
            '\'' => out.push_str("&#39;"),
            c => out.push(c),
        }
    }
    out
}

/// Go's `url.QueryEscape`.
pub fn query_escape(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            b' ' => out.push('+'),
            b => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Go's `url.PathUnescape`/`QueryUnescape`: None on a bad escape.
pub fn unescape(s: &str, plus_is_space: bool) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                let h = |c: u8| (c as char).to_digit(16);
                let (Some(&x), Some(&y)) = (b.get(i + 1), b.get(i + 2)) else {
                    return None;
                };
                let (Some(x), Some(y)) = (h(x), h(y)) else {
                    return None;
                };
                out.push((x * 16 + y) as u8);
                i += 3;
            }
            b'+' if plus_is_space => {
                out.push(b' ');
                i += 1;
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    Some(String::from_utf8_lossy(&out).into_owned())
}

/// Go's `url.ParseQuery`: the values in order, and whether any part failed.
pub fn parse_query(q: &str) -> (Vec<(String, String)>, bool) {
    let mut out = Vec::new();
    let mut bad = false;
    for part in q.split('&') {
        if part.is_empty() {
            continue;
        }
        if part.contains(';') {
            bad = true;
            continue;
        }
        let (k, v) = part.split_once('=').unwrap_or((part, ""));
        let (Some(k), Some(v)) = (unescape(k, true), unescape(v, true)) else {
            bad = true;
            continue;
        };
        out.push((k, v));
    }
    (out, bad)
}

/// Go's `strings.ToValidUTF8(s, "")` for bytes.
pub fn valid_utf8_lossless(b: &[u8]) -> String {
    let mut out = String::new();
    for chunk in b.utf8_chunks() {
        out.push_str(chunk.valid());
    }
    out
}

/// `subtle.ConstantTimeCompare(a, b) == 1`.
pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// When the process started: the base of Go's monotonic clock reading.
static PROCESS_START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();

/// Starts the monotonic clock that `go_time` reports; call it early.
pub fn start_clock() {
    PROCESS_START.get_or_init(std::time::Instant::now);
}

/// Go's `time.Local`: `TZ` when set (empty means UTC), else /etc/localtime.
fn go_local() -> Option<chrono_tz::Tz> {
    let name = match std::env::var("TZ") {
        Ok(tz) => tz.trim_start_matches(':').to_string(),
        Err(_) => {
            let target = std::fs::read_link("/etc/localtime").ok()?;
            let s = target.to_string_lossy().into_owned();
            s.split_once("zoneinfo/")?.1.to_string()
        }
    };
    if name.is_empty() || name == "UTC" {
        return None;
    }
    name.parse().ok()
}

/// Go's `Time.String` for a time in `time.Local`:
/// `2006-01-02 15:04:05.999999999 -0700 MST`, and ` m=+1.000000000` when the
/// time carries a monotonic reading (that is, came from `time.Now`).
pub fn go_time(unix: i64, nanos: u32, monotonic: bool) -> String {
    use chrono::TimeZone;
    let utc = DateTime::<Utc>::from_timestamp(unix, nanos).unwrap_or_default();
    let mut frac = String::new();
    if nanos > 0 {
        frac = format!(".{nanos:09}").trim_end_matches('0').to_string();
    }
    let mut s = match go_local() {
        Some(tz) => {
            let t = tz.from_utc_datetime(&utc.naive_utc());
            format!(
                "{}{frac} {} {}",
                t.format("%Y-%m-%d %H:%M:%S"),
                t.format("%z"),
                t.format("%Z")
            )
        }
        None => format!("{}{frac} +0000 UTC", utc.format("%Y-%m-%d %H:%M:%S")),
    };
    if monotonic {
        let m = PROCESS_START.get_or_init(std::time::Instant::now).elapsed();
        s.push_str(&format!(" m=+{}.{:09}", m.as_secs(), m.subsec_nanos()));
    }
    s
}

/// Go's zero `time.Time`, as `String` writes it.
pub const GO_ZERO_TIME: &str = "0001-01-01 00:00:00 +0000 UTC";

/// The JSON kind encoding/json names in "cannot unmarshal X into ...".
pub fn json_kind(v: &serde_json::Value) -> &'static str {
    use serde_json::Value;
    match v {
        Value::Null => "null",
        Value::Bool(_) => "bool",
        Value::Number(_) => "number",
        Value::String(_) => "string",
        Value::Array(_) => "array",
        Value::Object(_) => "object",
    }
}

/// Whether `s` is a JSON number literal, as encoding/json's `isValidNumber`.
pub fn is_json_number(s: &str) -> bool {
    let b = s.as_bytes();
    let mut i = 0;
    if b.get(i) == Some(&b'-') {
        i += 1;
    }
    match b.get(i) {
        Some(b'0') => i += 1,
        Some(b'1'..=b'9') => {
            while b.get(i).is_some_and(u8::is_ascii_digit) {
                i += 1;
            }
        }
        _ => return false,
    }
    if b.get(i) == Some(&b'.') {
        i += 1;
        if !b.get(i).is_some_and(u8::is_ascii_digit) {
            return false;
        }
        while b.get(i).is_some_and(u8::is_ascii_digit) {
            i += 1;
        }
    }
    if matches!(b.get(i), Some(b'e' | b'E')) {
        i += 1;
        if matches!(b.get(i), Some(b'+' | b'-')) {
            i += 1;
        }
        if !b.get(i).is_some_and(u8::is_ascii_digit) {
            return false;
        }
        while b.get(i).is_some_and(u8::is_ascii_digit) {
            i += 1;
        }
    }
    i == b.len()
}

/// The text Go's `http.Client` gives a request that got no response:
/// `Get "url": dial tcp: lookup host: no such host` and the like.
pub fn go_http_error(method: &str, url: &str, e: &reqwest::Error) -> String {
    let verb = match method {
        "GET" => "Get",
        "POST" => "Post",
        "PUT" => "Put",
        "DELETE" => "Delete",
        "HEAD" => "Head",
        "PATCH" => "Patch",
        m => m,
    };
    let parsed = reqwest::Url::parse(url).ok();
    let host = parsed
        .as_ref()
        .and_then(|u| u.host_str().map(str::to_string))
        .unwrap_or_default();
    let port = parsed
        .as_ref()
        .and_then(reqwest::Url::port_or_known_default)
        .unwrap_or(0);
    let mut inner = e.to_string();
    if e.is_timeout() {
        inner = "context deadline exceeded (Client.Timeout exceeded while awaiting headers)".into();
    } else {
        let mut src: Option<&(dyn std::error::Error + 'static)> = Some(e);
        while let Some(s) = src {
            if let Some(io) = s.downcast_ref::<std::io::Error>()
                && io.kind() == std::io::ErrorKind::ConnectionRefused
            {
                let addr = if host.contains(':') {
                    format!("[{}]:{port}", host.trim_matches(['[', ']']))
                } else {
                    format!("{host}:{port}")
                };
                inner = format!("dial tcp {addr}: connect: connection refused");
                break;
            }
            let text = s.to_string();
            if text.contains("dns error") || text.contains("failed to lookup address") {
                inner = format!("dial tcp: lookup {host}: no such host");
                break;
            }
            src = s.source();
        }
    }
    format!("{verb} {url:?}: {inner}")
}
