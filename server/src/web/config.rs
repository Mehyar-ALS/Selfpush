//! Go's `LoadConfig`: the settings from the environment, checked the same way
//! and failing with the same messages.

use super::goenc::go_trim_space;

pub const DISPLAY_NAME: &str = "Selfpush";

#[derive(Clone, Debug)]
pub struct OidcConfig {
    pub issuer: String,
    pub client_id: String,
    pub client_secret: String,
    pub allowed_groups: Vec<String>,
    pub admin_groups: Vec<String>,
}

#[derive(Clone, Debug)]
pub struct Config {
    pub listen_addr: String,
    pub public_url: String,
    pub data_dir: std::path::PathBuf,
    pub login_mode: String,
    pub password_reset_user: String,
    pub oidc: Option<OidcConfig>,
    pub push_allow_private: bool,
    /// Whether pushes carry a title. Off hides stored titles without deleting them.
    pub push_titles: bool,
    pub upload_max_bytes: i64,
    pub upload_retention_secs: i64,
    pub envelope_retention_secs: i64,
}

/// The parts of a URL that `LoadConfig` checks, as Go's `url.Parse` splits it.
pub struct Url {
    pub scheme: String,
    pub user: bool,
    pub host: String,
    pub path: String,
    pub query: Option<String>,
    pub fragment: Option<String>,
    pub opaque: bool,
}

impl Url {
    pub fn parse(s: &str) -> Option<Url> {
        if s.chars().any(|c| c.is_control() || c == ' ') {
            return None;
        }
        let (rest, fragment) = match s.split_once('#') {
            Some((a, b)) => (a, Some(b.to_string())),
            None => (s, None),
        };
        let (rest, query) = match rest.split_once('?') {
            Some((a, b)) => (a, Some(b.to_string())),
            None => (rest, None),
        };
        let (scheme, rest) = match rest.find(':') {
            Some(i)
                if i > 0
                    && rest[..i].starts_with(|c: char| c.is_ascii_alphabetic())
                    && rest[..i]
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || "+-.".contains(c)) =>
            {
                (rest[..i].to_ascii_lowercase(), &rest[i + 1..])
            }
            Some(0) => return None,
            _ => (String::new(), rest),
        };
        let (user, host, path, opaque) = if let Some(r) = rest.strip_prefix("//") {
            let (auth, path) = match r.find('/') {
                Some(i) => (&r[..i], &r[i..]),
                None => (r, ""),
            };
            let (user, host) = match auth.rfind('@') {
                Some(i) => (true, &auth[i + 1..]),
                None => (false, auth),
            };
            (user, host.to_string(), path.to_string(), false)
        } else {
            let opaque = !scheme.is_empty() && !rest.starts_with('/');
            (false, String::new(), rest.to_string(), opaque)
        };
        let u = Url {
            scheme,
            user,
            host,
            path,
            query,
            fragment,
            opaque,
        };
        // A port must be digits.
        if let Some(p) = u.port_raw()
            && !p.chars().all(|c| c.is_ascii_digit())
        {
            return None;
        }
        Some(u)
    }

    fn port_raw(&self) -> Option<&str> {
        let h = &self.host;
        if h.starts_with('[') {
            let end = h.find(']')?;
            return h[end + 1..].strip_prefix(':');
        }
        h.rfind(':').map(|i| &h[i + 1..])
    }

    pub fn hostname(&self) -> &str {
        let h = &self.host;
        if let Some(r) = h.strip_prefix('[') {
            return r.split(']').next().unwrap_or("");
        }
        match h.rfind(':') {
            Some(i) => &h[..i],
            None => h,
        }
    }

    pub fn port(&self) -> &str {
        self.port_raw().unwrap_or("")
    }
}

pub fn is_loopback(host: &str) -> bool {
    if host == "localhost" {
        return true;
    }
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(v4)) => v4.is_loopback(),
        Ok(std::net::IpAddr::V6(v6)) => {
            v6.is_loopback() || v6.to_ipv4_mapped().is_some_and(|v4| v4.is_loopback())
        }
        Err(_) => false,
    }
}

fn int_setting(
    getenv: &dyn Fn(&str) -> String,
    key: &str,
    fallback: i64,
    lo: i64,
    hi: i64,
) -> Result<i64, String> {
    let v = getenv(key);
    if v.is_empty() {
        return Ok(fallback);
    }
    match crate::net::go_atoi(&v) {
        Some(n) if n >= lo && n <= hi => Ok(n),
        _ => Err(format!("{key} must be a whole number from {lo} to {hi}")),
    }
}

fn split_list(s: &str) -> Vec<String> {
    s.split(',')
        .map(go_trim_space)
        .filter(|i| !i.is_empty())
        .map(str::to_string)
        .collect()
}

fn parse_bool(v: &str) -> Option<bool> {
    match v {
        "1" | "t" | "T" | "TRUE" | "true" | "True" => Some(true),
        "0" | "f" | "F" | "FALSE" | "false" | "False" => Some(false),
        _ => None,
    }
}

pub fn load(getenv: &dyn Fn(&str) -> String) -> Result<Config, String> {
    let value = |k: &str, d: &str| {
        let v = getenv(k);
        if v.is_empty() { d.to_string() } else { v }
    };
    let mut cfg = Config {
        listen_addr: value("APP_LISTEN_ADDR", ":8080"),
        public_url: value("APP_PUBLIC_URL", "http://localhost:8080"),
        data_dir: value("APP_DATA_DIR", "data").into(),
        login_mode: value("APP_LOGIN_MODE", "local"),
        password_reset_user: String::new(),
        oidc: None,
        push_allow_private: false,
        push_titles: true,
        upload_max_bytes: 0,
        upload_retention_secs: 0,
        envelope_retention_secs: 0,
    };
    if !matches!(cfg.login_mode.as_str(), "local" | "oidc" | "disabled") {
        return Err("APP_LOGIN_MODE must be local, oidc, or disabled".into());
    }
    let reset = getenv("APP_PASSWORD_RESET_USER");
    if !reset.is_empty() {
        if cfg.login_mode != "local" {
            return Err("APP_PASSWORD_RESET_USER requires APP_LOGIN_MODE=local".into());
        }
        cfg.password_reset_user = super::auth::normalize_username(&reset);
        if !super::auth::valid_username(&cfg.password_reset_user) {
            return Err("APP_PASSWORD_RESET_USER is not a valid username".into());
        }
    }
    let v = getenv("APP_PUSH_ALLOW_PRIVATE_NETWORKS");
    if !v.is_empty() {
        cfg.push_allow_private =
            parse_bool(&v).ok_or("APP_PUSH_ALLOW_PRIVATE_NETWORKS must be true or false")?;
    }
    let v = getenv("APP_PUSH_TITLES");
    if !v.is_empty() {
        cfg.push_titles = parse_bool(&v).ok_or("APP_PUSH_TITLES must be true or false")?;
    }
    let max_mb = int_setting(getenv, "APP_UPLOAD_MAX_MB", 100, 1, 10240)?;
    let days = int_setting(getenv, "APP_UPLOAD_RETENTION_DAYS", 30, 1, 3650)?;
    cfg.upload_max_bytes = max_mb << 20;
    cfg.upload_retention_secs = days * 86400;
    let env_days = int_setting(getenv, "APP_ENVELOPE_RETENTION_DAYS", 7, 1, 30)?;
    cfg.envelope_retention_secs = env_days * 86400;
    crate::net::validate_listen_addr(cfg.listen_addr.clone())?;
    let bad = "APP_PUBLIC_URL must be an absolute http(s) origin without credentials, path, query, or fragment";
    let u = Url::parse(&cfg.public_url).ok_or(bad)?;
    if u.hostname().is_empty()
        || u.user
        || u.query.is_some()
        || u.fragment.as_deref().is_some_and(|f| !f.is_empty())
        || (!u.path.is_empty() && u.path != "/")
        || (u.scheme != "http" && u.scheme != "https")
        || u.opaque
    {
        return Err(bad.into());
    }
    let port = u.port();
    if !port.is_empty() {
        match crate::net::go_atoi(port) {
            Some(n) if (1..=65535).contains(&n) => {}
            _ => return Err("APP_PUBLIC_URL port must be between 1 and 65535".into()),
        }
    }
    if u.scheme == "http" && !is_loopback(u.hostname()) {
        return Err("APP_PUBLIC_URL requires HTTPS except on loopback".into());
    }
    cfg.public_url = format!("{}://{}", u.scheme, u.host);
    cfg.data_dir = std::path::absolute(&cfg.data_dir).map_err(|e| format!("APP_DATA_DIR: {e}"))?;
    cfg.oidc = load_oidc(getenv, &cfg.login_mode)?;
    Ok(cfg)
}

fn load_oidc(getenv: &dyn Fn(&str) -> String, mode: &str) -> Result<Option<OidcConfig>, String> {
    let mut issuer = go_trim_space(&getenv("APP_OIDC_ISSUER")).to_string();
    if issuer.is_empty() {
        if mode == "oidc" {
            return Err("APP_LOGIN_MODE=oidc requires APP_OIDC_ISSUER".into());
        }
        return Ok(None);
    }
    if mode == "disabled" {
        return Err("APP_OIDC_ISSUER requires APP_LOGIN_MODE=local or oidc".into());
    }
    let bad =
        "APP_OIDC_ISSUER must be an absolute HTTPS URL without credentials, query, or fragment";
    let u = Url::parse(&issuer).ok_or(bad)?;
    if u.hostname().is_empty()
        || u.user
        || u.query.is_some()
        || u.fragment.as_deref().is_some_and(|f| !f.is_empty())
        || u.opaque
        || !(u.scheme == "https" || (u.scheme == "http" && is_loopback(u.hostname())))
    {
        return Err(bad.into());
    }
    if u.path == "/"
        && let Some(t) = issuer.strip_suffix('/')
    {
        issuer = t.to_string();
    }
    let mut o = OidcConfig {
        issuer,
        client_id: go_trim_space(&getenv("APP_OIDC_CLIENT_ID")).to_string(),
        client_secret: String::new(),
        allowed_groups: split_list(&getenv("APP_OIDC_ALLOWED_GROUPS")),
        admin_groups: split_list(&getenv("APP_OIDC_ADMIN_GROUPS")),
    };
    if o.client_id.is_empty() {
        return Err("APP_OIDC_CLIENT_ID is required with APP_OIDC_ISSUER".into());
    }
    let mut secret = getenv("APP_OIDC_CLIENT_SECRET");
    let file = getenv("APP_OIDC_CLIENT_SECRET_FILE");
    if !secret.is_empty() && !file.is_empty() {
        return Err(
            "set only one of APP_OIDC_CLIENT_SECRET and APP_OIDC_CLIENT_SECRET_FILE".into(),
        );
    }
    if !file.is_empty() {
        let b = std::fs::read(&file).map_err(|e| {
            format!(
                "APP_OIDC_CLIENT_SECRET_FILE: open {file}: {}",
                go_io_error(&e)
            )
        })?;
        secret = String::from_utf8_lossy(&b).into_owned();
    }
    o.client_secret = go_trim_space(&secret).to_string();
    if o.client_secret.is_empty() {
        return Err("APP_OIDC_CLIENT_SECRET or APP_OIDC_CLIENT_SECRET_FILE is required with APP_OIDC_ISSUER".into());
    }
    if o.allowed_groups.is_empty() && o.admin_groups.is_empty() {
        return Err(
            "APP_OIDC_ALLOWED_GROUPS or APP_OIDC_ADMIN_GROUPS must name at least one group".into(),
        );
    }
    Ok(Some(o))
}

/// The text Go gives an `os` error.
/// Go's syscall error strings are the C library's, starting in lower case.
pub fn go_io_error(e: &std::io::Error) -> String {
    match e.raw_os_error() {
        Some(n) => {
            let text = std::io::Error::from_raw_os_error(n).to_string();
            let text = text.split(" (os error").next().unwrap_or("").to_string();
            let mut chars = text.chars();
            match chars.next() {
                Some(c) => c.to_lowercase().chain(chars).collect(),
                None => text,
            }
        }
        None => e.to_string(),
    }
}
