//! Go's `net/url`: `Parse`, `URL.String`, `Hostname`, `Port`, escaping and
//! `Values.Encode`, ported so parsed and re-serialized URLs match exactly.

use super::urltable::{self, TABLE};

fn should_escape(c: u8, mode: u8) -> bool {
    TABLE[c as usize] & mode == 0
}

fn ishex(c: u8) -> bool {
    c.is_ascii_hexdigit()
}

fn unhex(c: u8) -> u8 {
    (c as char).to_digit(16).unwrap_or(0) as u8
}

/// Go's `unescape` for a mode; Err on a bad escape or host character.
pub fn unescape(s: &str, mode: u8) -> Result<String, String> {
    let b = s.as_bytes();
    let mut n = 0;
    let mut has_plus = false;
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                n += 1;
                if i + 2 >= b.len() || !ishex(b[i + 1]) || !ishex(b[i + 2]) {
                    let rest = &s[i..];
                    let cut: String = rest.chars().take(3).collect();
                    return Err(format!(
                        "invalid URL escape {}",
                        super::auth::go_quote(&cut)
                    ));
                }
                if mode == urltable::HOST && unhex(b[i + 1]) < 8 && &s[i..i + 3] != "%25" {
                    return Err(format!(
                        "invalid URL escape {}",
                        super::auth::go_quote(&s[i..i + 3])
                    ));
                }
                i += 3;
            }
            b'+' => {
                has_plus = mode == urltable::QUERY_COMPONENT;
                i += 1;
            }
            c => {
                if mode == urltable::HOST && c < 0x80 && should_escape(c, mode) {
                    return Err(format!(
                        "invalid character {} in host name",
                        super::auth::go_quote(&s[i..i + 1])
                    ));
                }
                i += 1;
            }
        }
    }
    if n == 0 && !has_plus {
        return Ok(s.to_string());
    }
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        match b[i] {
            b'%' => {
                out.push(unhex(b[i + 1]) << 4 | unhex(b[i + 2]));
                i += 3;
                continue;
            }
            b'+' if mode == urltable::QUERY_COMPONENT => out.push(b' '),
            c => out.push(c),
        }
        i += 1;
    }
    // Go strings hold any bytes; these come from text and stay text.
    Ok(String::from_utf8_lossy(&out).into_owned())
}

/// Go's `escape` for a mode.
pub fn escape(s: &str, mode: u8) -> String {
    let mut out = String::with_capacity(s.len());
    for &c in s.as_bytes() {
        if c == b' ' && mode == urltable::QUERY_COMPONENT {
            out.push('+');
        } else if should_escape(c, mode) {
            out.push_str(&format!("%{c:02X}"));
        } else {
            out.push(c as char);
        }
    }
    out
}

pub fn query_escape(s: &str) -> String {
    escape(s, urltable::QUERY_COMPONENT)
}

/// Go's `url.Values.Encode`: keys sorted, values in order.
pub fn encode_values(values: &[(&str, &str)]) -> String {
    let mut v: Vec<&(&str, &str)> = values.iter().collect();
    v.sort_by(|a, b| a.0.cmp(b.0));
    v.iter()
        .map(|(k, val)| format!("{}={}", query_escape(k), query_escape(val)))
        .collect::<Vec<_>>()
        .join("&")
}

#[derive(Debug, Default, Clone)]
pub struct GoUrl {
    pub scheme: String,
    pub opaque: String,
    /// The user and password, when present.
    pub user: Option<(String, Option<String>)>,
    pub host: String,
    pub path: String,
    pub raw_path: String,
    pub raw_query: String,
    pub force_query: bool,
    pub fragment: String,
    pub raw_fragment: String,
    pub omit_host: bool,
}

fn get_scheme(raw: &str) -> Result<(String, &str), String> {
    for (i, c) in raw.bytes().enumerate() {
        match c {
            b'a'..=b'z' | b'A'..=b'Z' => {}
            b'0'..=b'9' | b'+' | b'-' | b'.' => {
                if i == 0 {
                    return Ok((String::new(), raw));
                }
            }
            b':' => {
                if i == 0 {
                    return Err("missing protocol scheme".into());
                }
                return Ok((raw[..i].to_string(), &raw[i + 1..]));
            }
            _ => return Ok((String::new(), raw)),
        }
    }
    Ok((String::new(), raw))
}

fn valid_optional_port(port: &str) -> bool {
    port.is_empty() || (port.starts_with(':') && port[1..].bytes().all(|b| b.is_ascii_digit()))
}

fn valid_userinfo(s: &str) -> bool {
    s.chars()
        .all(|r| r.is_ascii_alphanumeric() || "-._:~!$&'()*+,;=%@".contains(r))
}

fn parse_host(scheme: &str, host: &str) -> Result<String, String> {
    match host.rfind('[') {
        Some(i) if i > 0 => return Err("invalid IP-literal".into()),
        Some(_) => {
            let close = host.rfind(']').ok_or("missing ']' in host")?;
            let colon_port = &host[close + 1..];
            if !valid_optional_port(colon_port) {
                return Err(format!(
                    "invalid port {} after host",
                    super::auth::go_quote(colon_port)
                ));
            }
            let colon_port = unescape(colon_port, urltable::HOST)?;
            let hostname = &host[1..close];
            let unescaped = match hostname.find("%25") {
                Some(z) => {
                    unescape(&hostname[..z], urltable::HOST)?
                        + &unescape(&hostname[z..], urltable::PATH)?
                }
                None => unescape(hostname, urltable::HOST)?,
            };
            let addr = unescaped.split('%').next().unwrap_or("");
            match addr.parse::<std::net::IpAddr>() {
                Ok(std::net::IpAddr::V6(_)) => {}
                Ok(_) => return Err("invalid IP-literal".into()),
                Err(_) => {
                    return Err(format!(
                        "invalid host: ParseAddr({})",
                        super::auth::go_quote(&unescaped)
                    ));
                }
            }
            return Ok(format!("[{unescaped}]{colon_port}"));
        }
        None => {}
    }
    if let Some(i) = host.find(':') {
        let last = host.rfind(':').unwrap_or(i);
        let i = if last != i && scheme != "http" && scheme != "https" {
            last
        } else {
            i
        };
        let colon_port = &host[i..];
        if !valid_optional_port(colon_port) {
            return Err(format!(
                "invalid port {} after host",
                super::auth::go_quote(colon_port)
            ));
        }
    }
    unescape(host, urltable::HOST)
}

impl GoUrl {
    /// Go's `url.Parse`.
    pub fn parse(raw: &str) -> Result<GoUrl, String> {
        let (u, frag) = match raw.split_once('#') {
            Some((a, b)) => (a, Some(b)),
            None => (raw, None),
        };
        let mut url = Self::parse_inner(u)?;
        if let Some(f) = frag
            && !f.is_empty()
        {
            url.fragment = unescape(f, urltable::FRAGMENT)?;
            url.raw_fragment = if escape(&url.fragment, urltable::FRAGMENT) == f {
                String::new()
            } else {
                f.to_string()
            };
        }
        Ok(url)
    }

    fn parse_inner(raw: &str) -> Result<GoUrl, String> {
        if raw.bytes().any(|b| b < b' ' || b == 0x7f) {
            return Err("net/url: invalid control character in URL".into());
        }
        let mut url = GoUrl::default();
        if raw == "*" {
            url.path = "*".into();
            return Ok(url);
        }
        let (scheme, rest) = get_scheme(raw)?;
        url.scheme = scheme.to_ascii_lowercase();
        let mut rest = rest.to_string();
        if rest.ends_with('?') && rest.matches('?').count() == 1 {
            url.force_query = true;
            rest.pop();
        } else if let Some((a, q)) = rest.clone().split_once('?') {
            rest = a.to_string();
            url.raw_query = q.to_string();
        }
        if !rest.starts_with('/') {
            if !url.scheme.is_empty() {
                url.opaque = rest;
                return Ok(url);
            }
            if rest.split('/').next().unwrap_or("").contains(':') {
                return Err("first path segment in URL cannot contain colon".into());
            }
        }
        if (!url.scheme.is_empty() || !rest.starts_with("///")) && rest.starts_with("//") {
            let mut authority = rest[2..].to_string();
            rest = String::new();
            if let Some(i) = authority.find('/') {
                rest = authority[i..].to_string();
                authority.truncate(i);
            }
            let (user, host) = match authority.rfind('@') {
                Some(i) => (Some(&authority[..i]), &authority[i + 1..]),
                None => (None, authority.as_str()),
            };
            url.host = parse_host(&url.scheme, host)?;
            if let Some(info) = user {
                if !valid_userinfo(info) {
                    return Err("net/url: invalid userinfo".into());
                }
                url.user = Some(match info.split_once(':') {
                    None => (unescape(info, urltable::USER_PASSWORD)?, None),
                    Some((u, p)) => (
                        unescape(u, urltable::USER_PASSWORD)?,
                        Some(unescape(p, urltable::USER_PASSWORD)?),
                    ),
                });
            }
        } else if !url.scheme.is_empty() && rest.starts_with('/') {
            url.omit_host = true;
        }
        url.path = unescape(&rest, urltable::PATH)?;
        url.raw_path = if escape(&url.path, urltable::PATH) == rest {
            String::new()
        } else {
            rest
        };
        Ok(url)
    }

    fn valid_encoded(s: &str, mode: u8) -> bool {
        s.bytes().all(|c| {
            matches!(
                c,
                b'!' | b'$'
                    | b'&'
                    | b'\''
                    | b'('
                    | b')'
                    | b'*'
                    | b'+'
                    | b','
                    | b';'
                    | b'='
                    | b':'
                    | b'@'
                    | b'['
                    | b']'
                    | b'%'
            ) || !should_escape(c, mode)
        })
    }

    pub fn escaped_path(&self) -> String {
        if !self.raw_path.is_empty()
            && Self::valid_encoded(&self.raw_path, urltable::PATH)
            && unescape(&self.raw_path, urltable::PATH).is_ok_and(|p| p == self.path)
        {
            return self.raw_path.clone();
        }
        if self.path == "*" {
            return "*".into();
        }
        escape(&self.path, urltable::PATH)
    }

    fn escaped_fragment(&self) -> String {
        if !self.raw_fragment.is_empty()
            && Self::valid_encoded(&self.raw_fragment, urltable::FRAGMENT)
            && unescape(&self.raw_fragment, urltable::FRAGMENT).is_ok_and(|f| f == self.fragment)
        {
            return self.raw_fragment.clone();
        }
        escape(&self.fragment, urltable::FRAGMENT)
    }

    /// Go's `URL.String`.
    pub fn string(&self) -> String {
        let mut buf = String::new();
        if !self.scheme.is_empty() {
            buf.push_str(&self.scheme);
            buf.push(':');
        }
        if !self.opaque.is_empty() {
            buf.push_str(&self.opaque);
        } else {
            if (!self.scheme.is_empty() || !self.host.is_empty() || self.user.is_some())
                && !(self.omit_host && self.host.is_empty() && self.user.is_none())
            {
                if !self.host.is_empty() || !self.path.is_empty() || self.user.is_some() {
                    buf.push_str("//");
                }
                if let Some((u, p)) = &self.user {
                    buf.push_str(&escape(u, urltable::USER_PASSWORD));
                    if let Some(p) = p {
                        buf.push(':');
                        buf.push_str(&escape(p, urltable::USER_PASSWORD));
                    }
                    buf.push('@');
                }
                if !self.host.is_empty() {
                    buf.push_str(&escape(&self.host, urltable::HOST));
                }
            }
            let mut path = self.escaped_path();
            if self.omit_host
                && self.host.is_empty()
                && self.user.is_none()
                && path.starts_with("//")
            {
                buf.push_str("%2F");
                path.remove(0);
            }
            if !path.is_empty() && !path.starts_with('/') && !self.host.is_empty() {
                buf.push('/');
            }
            if buf.is_empty() && path.split('/').next().unwrap_or("").contains(':') {
                buf.push_str("./");
            }
            buf.push_str(&path);
        }
        if self.force_query || !self.raw_query.is_empty() {
            buf.push('?');
            buf.push_str(&self.raw_query);
        }
        if !self.fragment.is_empty() {
            buf.push('#');
            buf.push_str(&self.escaped_fragment());
        }
        buf
    }

    fn split_host_port(&self) -> (&str, &str) {
        let mut host = self.host.as_str();
        let mut port = "";
        if let Some(c) = host.rfind(':')
            && valid_optional_port(&host[c..])
        {
            port = &host[c + 1..];
            host = &host[..c];
        }
        if host.starts_with('[') && host.ends_with(']') && host.len() >= 2 {
            host = &host[1..host.len() - 1];
        }
        (host, port)
    }

    pub fn hostname(&self) -> &str {
        self.split_host_port().0
    }

    pub fn port(&self) -> &str {
        self.split_host_port().1
    }
}

#[cfg(test)]
mod tests {
    use super::GoUrl;

    fn round(s: &str) -> String {
        GoUrl::parse(s)
            .map(|u| u.string())
            .unwrap_or_else(|e| format!("err {e}"))
    }

    #[test]
    fn round_trips_like_go() {
        assert_eq!(
            round("https://Example.com/a b?x=1#f g"),
            "https://Example.com/a%20b?x=1#f%20g"
        );
        assert_eq!(round("HTTP://h/%7e"), "http://h/%7e");
        assert_eq!(round("http://h/ü"), "http://h/%C3%BC");
        assert_eq!(round("http://[::1]:80/"), "http://[::1]:80/");
        assert!(round("http://h:x/").starts_with("err"));
    }
}
