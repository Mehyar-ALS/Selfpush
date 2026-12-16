//! Time zones, page times, the top bar, the theme form, avatars and sizes.

use super::httpx::LogText;
use chrono::{DateTime, Datelike, TimeZone, Utc};
use chrono_tz::Tz;

use super::auth::User;
use super::gotmpl::{V, obj};
use super::httpx::{Cookie, Req, Resp};
use super::{App, DISPLAY_NAME};

pub const DEVICE_COLORS: &[&str] = &[
    "emerald", "blue", "purple", "pink", "red", "orange", "gold", "teal", "slate",
];

/// The browser's time zone from the `tz` cookie, or UTC.
#[derive(Clone, Copy)]
pub enum Zone {
    Utc,
    Tz(Tz),
    Local,
}

pub fn zone_of(r: &Req) -> Zone {
    match r.cookie("tz") {
        Some(v) if !v.is_empty() && v.len() <= 64 => zone_named(&v),
        _ => Zone::Utc,
    }
}

/// The zone a `tz` cookie names. The page writes it percent-encoded, as
/// `Europe%2FLondon`; an unknown name means UTC.
fn zone_named(v: &str) -> Zone {
    super::goenc::unescape(v, false)
        .and_then(|name| load_location(&name))
        .unwrap_or(Zone::Utc)
}

/// Go's `time.LoadLocation`.
fn load_location(name: &str) -> Option<Zone> {
    match name {
        "" | "UTC" => return Some(Zone::Utc),
        "Local" => return Some(Zone::Local),
        _ => {}
    }
    if name.contains("..") || name.starts_with('/') || name.contains('\\') {
        return None;
    }
    name.parse::<Tz>().ok().map(Zone::Tz)
}

/// Formats a Unix time in a zone with a chrono pattern.
fn fmt(t: i64, z: Zone, pattern: &str) -> String {
    let utc: DateTime<Utc> = super::goenc::utc(t);
    match z {
        Zone::Utc => utc.format(pattern).to_string(),
        Zone::Tz(tz) => tz
            .from_utc_datetime(&utc.naive_utc())
            .format(pattern)
            .to_string(),
        Zone::Local => chrono::Local
            .from_utc_datetime(&utc.naive_utc())
            .format(pattern)
            .to_string(),
    }
}

fn ymd(t: i64, z: Zone) -> (i32, u32, u32) {
    let utc = super::goenc::utc(t);
    let d = match z {
        Zone::Utc => utc.date_naive(),
        Zone::Tz(tz) => tz.from_utc_datetime(&utc.naive_utc()).date_naive(),
        Zone::Local => chrono::Local
            .from_utc_datetime(&utc.naive_utc())
            .date_naive(),
    };
    (d.year(), d.month(), d.day())
}

/// Go's `clock`.
pub fn clock(t: i64, z: Zone) -> String {
    match z {
        Zone::Utc => fmt(t, z, "%H:%M UTC"),
        _ => fmt(t, z, "%H:%M"),
    }
}

/// Go's `dateTime`.
pub fn date_time(t: i64, z: Zone) -> String {
    match z {
        Zone::Utc => fmt(t, z, "%-d %b %Y, %H:%M UTC"),
        _ => fmt(t, z, "%-d %b %Y, %H:%M"),
    }
}

/// Go's `displayTime` layout in UTC.
pub fn display_time(t: i64) -> String {
    fmt(t, Zone::Utc, "%Y-%m-%d %H:%M UTC")
}

/// RFC 3339 in UTC, as `t.UTC().Format(time.RFC3339)`.
pub fn rfc3339(t: i64) -> String {
    super::goenc::rfc3339(t)
}

/// Go's `ago`.
pub fn ago(t: i64, now: i64, z: Zone) -> String {
    let d = now - t;
    if d < 60 {
        "just now".into()
    } else if d < 3600 {
        format!("{} min ago", d / 60)
    } else if d < 86400 {
        let h = d / 3600;
        if h > 1 {
            format!("{h} hours ago")
        } else {
            "1 hour ago".into()
        }
    } else if d < 7 * 86400 {
        let n = d / 86400;
        if n > 1 {
            format!("{n} days ago")
        } else {
            "yesterday".into()
        }
    } else {
        format!("on {}", fmt(t, z, "%-d %b %Y"))
    }
}

/// Go's `dayName`.
pub fn day_name(t: i64, now: i64, z: Zone) -> String {
    let (y1, m1, d1) = ymd(t, z);
    let (y2, m2, d2) = ymd(now, z);
    let day = chrono::NaiveDate::from_ymd_opt(y1, m1, d1).unwrap_or_default();
    let today = chrono::NaiveDate::from_ymd_opt(y2, m2, d2).unwrap_or_default();
    match (today - day).num_days() {
        0 => return "Today".into(),
        1 => return "Yesterday".into(),
        _ => {}
    }
    if y1 == y2 {
        fmt(t, z, "%A %-d %B")
    } else {
        fmt(t, z, "%-d %B %Y")
    }
}

/// Go's `sizeText`.
pub fn size_text(n: i64) -> String {
    if n < 1024 {
        return format!("{n} bytes");
    }
    let mut value = n as f64;
    let mut suffix = "";
    for s in ["KiB", "MiB", "GiB"] {
        value /= 1024.0;
        suffix = s;
        if value < 1024.0 {
            break;
        }
    }
    format!("{value:.1} {suffix}")
}

/// Go's `avatarView`.
pub fn avatar(kind: &str, initial: &str, color: &str) -> V {
    obj([
        ("Kind", kind.into()),
        ("Initial", initial.into()),
        ("Color", color.into()),
    ])
}

/// Go's `deviceAvatar`.
pub fn device_avatar(name: &str, color: &str) -> V {
    let initial = super::goenc::go_trim_space(name)
        .chars()
        .next()
        .map_or_else(|| "?".to_string(), |c| c.to_string().to_uppercase_go_str());
    let color = if DEVICE_COLORS.contains(&color) {
        color
    } else {
        DEVICE_COLORS[0]
    };
    avatar("device", &initial, color)
}

trait UpperGo {
    fn to_uppercase_go_str(&self) -> String;
}

impl UpperGo for String {
    fn to_uppercase_go_str(&self) -> String {
        super::goenc::GoCase::to_uppercase_go(self.as_str())
    }
}

/// Go's `themeOf`.
pub fn theme_of(r: &Req) -> String {
    match r.cookie("theme") {
        Some(v) if v == "light" || v == "dark" => v,
        _ => String::new(),
    }
}

/// Go's `localPath`.
pub fn local_path(path: &str) -> String {
    if !path.starts_with('/') || path.starts_with("//") || path.contains(['\\', '\r', '\n']) {
        "/".into()
    } else {
        path.into()
    }
}

impl App {
    /// Go's `linkState`.
    pub fn link_state(&self, user: Option<&User>) -> Result<String, String> {
        let (Some(oidc), Some(user)) = (&self.cfg.oidc, user) else {
            return Ok(String::new());
        };
        if self.cfg.login_mode != "local" {
            return Ok(String::new());
        }
        let linked: Result<bool, _> = self.db().query_row(
            "SELECT EXISTS(SELECT 1 FROM identities WHERE issuer = ? AND user_id = ?)",
            rusqlite::params![oidc.issuer, user.id],
            |r| r.get(0),
        );
        match linked {
            Ok(true) => Ok("linked".into()),
            Ok(false) => Ok("available".into()),
            Err(e) => Err(e.log_text()),
        }
    }

    /// Go's `nav`: the shared top bar of a signed-in page.
    pub fn nav(&self, r: &Req, user: &User, tab: &str) -> V {
        let back = if r.method == axum::http::Method::GET {
            r.request_uri()
        } else {
            match tab {
                "pushes" => "/inbox",
                "devices" => "/devices",
                "automation" => "/automation",
                "admin" => "/admin",
                "account" => "/account",
                _ => "",
            }
            .to_string()
        };
        let link = self.link_state(Some(user)).unwrap_or_else(|e| {
            super::httpx::log_error("load link state", &e);
            "available".into()
        });
        let theme = theme_of(r);
        let initial = match device_avatar(&user.username, "") {
            V::Map(m) => m.get("Initial").cloned().unwrap_or(V::Nil),
            _ => V::Nil,
        };
        obj([
            ("Name", DISPLAY_NAME.into()),
            ("Version", super::release_name(&self.version).into()),
            ("Tab", tab.into()),
            ("Theme", theme.clone().into()),
            ("Back", back.into()),
            ("Link", link.into()),
            (
                "User",
                obj([
                    ("ID", user.id.clone().into()),
                    ("Username", user.username.clone().into()),
                    ("IsAdmin", user.is_admin.into()),
                ]),
            ),
            ("Initial", initial),
            (
                "ColorScheme",
                if theme.is_empty() {
                    "light dark".into()
                } else {
                    theme.into()
                },
            ),
        ])
    }

    /// `POST /theme`.
    pub(super) async fn theme(&self, mut r: Req) -> axum::response::Response {
        let form = r.form_lenient(10 << 20).await;
        let mut c = Cookie {
            name: "theme".into(),
            value: String::new(),
            max_age: -1,
            http_only: true,
            secure: self.secure,
        };
        let theme = form.value("theme");
        if theme == "light" || theme == "dark" {
            c.value = theme;
            c.max_age = 400 * 24 * 60 * 60;
        }
        let mut resp = Resp::new();
        resp.cookie(&c);
        resp.redirect(&r.method, &local_path(&form.value("back")), 303)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn zone_cookie_is_percent_decoded() {
        let t = 1_765_900_800; // 2025-12-16 16:00 UTC
        assert_eq!(clock(t, zone_named("Europe%2FBerlin")), "17:00");
        assert_eq!(clock(t, zone_named("Europe/Berlin")), "17:00");
        assert_eq!(clock(t, zone_named("Nowhere%2FAtAll")), "16:00 UTC");
        assert_eq!(clock(t, zone_named("%zz")), "16:00 UTC");
    }
}
