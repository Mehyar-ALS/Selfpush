//! The Rust port of `internal/app/`. `web` is the server and `cli` its
//! program; the functions here are the ones the Go bridge called.

pub mod cli;
pub mod web;

/// Port of `ValidateListenAddr` (`internal/app/config.go:209`).
pub fn validate_listen_addr(addr: String) -> Result<(), String> {
    let (host, port) = split_host_port(&addr)
        .map_err(|e| format!("APP_LISTEN_ADDR must be an IP address and port: {e}"))?;
    let valid = go_atoi(port).is_some_and(|n| (1..=65535).contains(&n))
        && (host.is_empty() || parse_ip(host));
    if valid {
        Ok(())
    } else {
        Err(
            "APP_LISTEN_ADDR must use a numeric port (1-65535) and an IP address or empty host"
                .to_string(),
        )
    }
}

/// Go's `net.SplitHostPort`, with its `AddrError` text.
pub fn split_host_port(hostport: &str) -> Result<(&str, &str), String> {
    let err = |why: &str| {
        if hostport.is_empty() {
            why.to_string()
        } else {
            format!("address {hostport}: {why}")
        }
    };
    let b = hostport.as_bytes();
    let Some(i) = hostport.rfind(':') else {
        return Err(err("missing port in address"));
    };
    let (host, j, k);
    if b[0] == b'[' {
        let Some(end) = hostport.find(']') else {
            return Err(err("missing ']' in address"));
        };
        if end + 1 == b.len() {
            return Err(err("missing port in address"));
        } else if end + 1 != i {
            if b[end + 1] == b':' {
                return Err(err("too many colons in address"));
            }
            return Err(err("missing port in address"));
        }
        host = &hostport[1..end];
        j = 1;
        k = end + 1;
    } else {
        host = &hostport[..i];
        if host.contains(':') {
            return Err(err("too many colons in address"));
        }
        j = 0;
        k = 0;
    }
    if hostport[j..].contains('[') {
        return Err(err("unexpected '[' in address"));
    }
    if hostport[k..].contains(']') {
        return Err(err("unexpected ']' in address"));
    }
    Ok((host, &hostport[i + 1..]))
}

/// Go's `strconv.Atoi`: an optional sign and decimal digits, within 64 bits.
pub fn go_atoi(s: &str) -> Option<i64> {
    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
    if digits.is_empty() || !digits.bytes().all(|c| c.is_ascii_digit()) {
        return None;
    }
    s.parse::<i64>().ok()
}

/// Go's `net.ParseIP`: IPv4 or IPv6, without a zone.
fn parse_ip(s: &str) -> bool {
    s.parse::<std::net::IpAddr>().is_ok()
}
