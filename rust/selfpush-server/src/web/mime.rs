//! Go's `mime.ParseMediaType` and `mime.FormatMediaType`, ported from
//! mime/mediatype.go and grammar.go (Go 1.27).

use std::collections::{BTreeMap, HashMap};

use super::goenc::{GoCase, go_trim_space, is_go_space};

/// Go's `isTokenChar`, which also admits `{` and `}`.
pub fn is_token_char(c: u8) -> bool {
    c.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`{|}~".contains(&c)
}

fn is_tspecial(c: u8) -> bool {
    b"()<>@,;:\\\"/[]?=".contains(&c)
}

pub fn is_token(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(is_token_char)
}

fn consume_token(v: &str) -> (&str, &str) {
    let i = v.bytes().position(|c| !is_token_char(c)).unwrap_or(v.len());
    (&v[..i], &v[i..])
}

fn consume_value(v: &str) -> (String, &str) {
    if v.is_empty() {
        return (String::new(), v);
    }
    if !v.starts_with('"') {
        let (t, rest) = consume_token(v);
        return (t.to_string(), rest);
    }
    let b = v.as_bytes();
    let mut out = Vec::new();
    let mut i = 1;
    while i < b.len() {
        let r = b[i];
        if r == b'"' {
            return (String::from_utf8_lossy(&out).into_owned(), &v[i + 1..]);
        }
        if r == b'\\' && i + 1 < b.len() && is_tspecial(b[i + 1]) {
            out.push(b[i + 1]);
            i += 2;
            continue;
        }
        if r == b'\r' || r == b'\n' {
            return (String::new(), v);
        }
        out.push(r);
        i += 1;
    }
    (String::new(), v)
}

fn trim_left_space(s: &str) -> &str {
    s.trim_start_matches(is_go_space)
}

/// (param, value, rest); an empty param means none was found.
fn consume_media_param(v: &str) -> (String, String, &str) {
    let rest = trim_left_space(v);
    let Some(rest) = rest.strip_prefix(';') else {
        return (String::new(), String::new(), v);
    };
    let rest = trim_left_space(rest);
    let (param, rest) = consume_token(rest);
    let param = param.to_ascii_lowercase();
    if param.is_empty() {
        return (String::new(), String::new(), v);
    }
    let rest = trim_left_space(rest);
    let Some(rest) = rest.strip_prefix('=') else {
        return (String::new(), String::new(), v);
    };
    let rest = trim_left_space(rest);
    let (value, rest2) = consume_value(rest);
    if value.is_empty() && rest2.len() == rest.len() {
        return (String::new(), String::new(), v);
    }
    (param, value, rest2)
}

fn check_media_type_disposition(s: &str) -> bool {
    let (typ, rest) = consume_token(s);
    if typ.is_empty() {
        return false;
    }
    if rest.is_empty() {
        return true;
    }
    let Some(rest) = rest.strip_prefix('/') else {
        return false;
    };
    let (sub, rest) = consume_token(rest);
    !sub.is_empty() && rest.is_empty()
}

fn percent_hex_unescape(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] != b'%' {
            out.push(b[i]);
            i += 1;
            continue;
        }
        if i + 2 >= b.len() || !b[i + 1].is_ascii_hexdigit() || !b[i + 2].is_ascii_hexdigit() {
            return None;
        }
        let hex = |c: u8| (c as char).to_digit(16).unwrap_or(0) as u8;
        out.push(hex(b[i + 1]) << 4 | hex(b[i + 2]));
        i += 3;
    }
    // Go builds a string from the bytes as they are.
    Some(String::from_utf8_lossy(&out).into_owned())
}

fn decode_2231(v: &str) -> Option<String> {
    let (charset, v) = v.split_once('\'')?;
    let (_, ext) = v.split_once('\'')?;
    match charset.to_ascii_lowercase().as_str() {
        "us-ascii" | "utf-8" => percent_hex_unescape(ext),
        _ => None,
    }
}

/// What `ParseMediaType` returned: the type, and the parameters when there
/// was no error. A bad parameter still returns the type, as Go does.
pub struct MediaType {
    pub mediatype: String,
    pub params: Option<HashMap<String, String>>,
}

/// Go's `mime.ParseMediaType`.
pub fn parse_media_type(v: &str) -> MediaType {
    let fail = MediaType {
        mediatype: String::new(),
        params: None,
    };
    let base = v.split(';').next().unwrap_or("");
    let mediatype = go_trim_space(&base.to_lowercase_go()).to_string();
    if !check_media_type_disposition(&mediatype) {
        return fail;
    }
    let mut params: HashMap<String, String> = HashMap::new();
    let mut continuation: HashMap<String, HashMap<String, String>> = HashMap::new();
    let mut v = &v[base.len()..];
    while !v.is_empty() {
        v = trim_left_space(v);
        if v.is_empty() {
            break;
        }
        let (key, value, rest) = consume_media_param(v);
        if key.is_empty() {
            if go_trim_space(rest) == ";" {
                break;
            }
            return MediaType {
                mediatype,
                params: None,
            };
        }
        let pmap = match key.split_once('*') {
            Some((base_name, _)) => continuation.entry(base_name.to_string()).or_default(),
            None => &mut params,
        };
        if pmap.get(&key).is_some_and(|old| *old != value) {
            return fail;
        }
        pmap.insert(key, value);
        v = rest;
    }
    for (key, pieces) in &continuation {
        if let Some(v) = pieces.get(&format!("{key}*")) {
            if let Some(d) = decode_2231(v) {
                params.insert(key.clone(), d);
            }
            continue;
        }
        let mut buf = String::new();
        let mut valid = false;
        for n in 0.. {
            let simple = format!("{key}*{n}");
            if let Some(v) = pieces.get(&simple) {
                valid = true;
                buf.push_str(v);
                continue;
            }
            let Some(v) = pieces.get(&format!("{simple}*")) else {
                break;
            };
            valid = true;
            if n == 0 {
                if let Some(d) = decode_2231(v) {
                    buf.push_str(&d);
                }
            } else {
                buf.push_str(&percent_hex_unescape(v).unwrap_or_default());
            }
        }
        if valid {
            params.insert(key.clone(), buf);
        }
    }
    MediaType {
        mediatype,
        params: Some(params),
    }
}

fn needs_encoding(s: &str) -> bool {
    s.chars().any(|c| !(' '..='~').contains(&c) && c != '\t')
}

/// Go's `mime.FormatMediaType`: "" when the type or a name is not a token.
pub fn format_media_type(t: &str, param: &BTreeMap<String, String>) -> String {
    let mut b = String::new();
    match t.split_once('/') {
        None => {
            if !is_token(t) {
                return String::new();
            }
            b.push_str(&t.to_ascii_lowercase());
        }
        Some((major, sub)) => {
            if !is_token(major) || !is_token(sub) {
                return String::new();
            }
            b.push_str(&major.to_ascii_lowercase());
            b.push('/');
            b.push_str(&sub.to_ascii_lowercase());
        }
    }
    for (attribute, value) in param {
        b.push_str("; ");
        if !is_token(attribute) {
            return String::new();
        }
        b.push_str(&attribute.to_ascii_lowercase());
        if needs_encoding(value) {
            b.push_str("*=utf-8''");
            for &ch in value.as_bytes() {
                if ch <= b' '
                    || ch >= 0x7f
                    || ch == b'*'
                    || ch == b'\''
                    || ch == b'%'
                    || is_tspecial(ch)
                {
                    b.push_str(&format!("%{ch:02X}"));
                } else {
                    b.push(ch as char);
                }
            }
            continue;
        }
        b.push('=');
        if is_token(value) {
            b.push_str(value);
            continue;
        }
        b.push('"');
        for ch in value.chars() {
            if ch == '"' || ch == '\\' {
                b.push('\\');
            }
            b.push(ch);
        }
        b.push('"');
    }
    b
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_formats_like_go() {
        let m = parse_media_type("Multipart/Form-Data; boundary=\"a b\"");
        assert_eq!(m.mediatype, "multipart/form-data");
        assert_eq!(m.params.unwrap()["boundary"], "a b");
        let m = parse_media_type("text/plain; ;");
        assert_eq!(m.mediatype, "text/plain");
        assert!(m.params.is_none());
        assert_eq!(parse_media_type("form-data; name=x").mediatype, "form-data");
        let m = parse_media_type("attachment; filename*=UTF-8''%E2%82%AC.txt");
        assert_eq!(m.params.unwrap()["filename"], "€.txt");
        let p = BTreeMap::from([("filename".to_string(), "a \"b\".txt".to_string())]);
        assert_eq!(
            format_media_type("attachment", &p),
            "attachment; filename=\"a \\\"b\\\".txt\""
        );
        let p = BTreeMap::from([("filename".to_string(), "é x.txt".to_string())]);
        assert_eq!(
            format_media_type("inline", &p),
            "inline; filename*=utf-8''%C3%A9%20x.txt"
        );
    }
}
