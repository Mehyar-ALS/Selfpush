//! Go's `http.ServeMux` (1.22 patterns) for the server's routes: path
//! cleaning with a 307 redirect, method trees tried in Go's order, literal
//! segments before wildcards, and wildcard values unescaped.

use std::collections::HashMap;

use super::goenc::unescape;
use super::httpx::path_clean;

pub struct Pattern {
    pub text: &'static str,
    method: Option<&'static str>,
    segs: Vec<Seg>,
}

enum Seg {
    Lit(String),
    Wild(String),
    /// `{$}`: matches the end of a path ending in a slash.
    End,
    /// A trailing slash: the rest of the path.
    Rest,
}

impl Pattern {
    pub fn new(text: &'static str) -> Self {
        let (method, path) = match text.split_once(' ') {
            Some((m, p)) => (Some(m), p),
            None => (None, text),
        };
        let mut segs = Vec::new();
        let body = &path[1..];
        if !body.is_empty() {
            for s in body.split('/') {
                segs.push(if s == "{$}" {
                    Seg::End
                } else if s.is_empty() {
                    Seg::Rest
                } else if let Some(n) = s.strip_prefix('{').and_then(|s| s.strip_suffix('}')) {
                    Seg::Wild(n.to_string())
                } else {
                    Seg::Lit(s.to_string())
                });
            }
        } else {
            segs.push(Seg::Rest);
        }
        Pattern { text, method, segs }
    }
}

pub enum Found<'a> {
    Route(&'a Pattern, HashMap<String, String>),
    Redirect(String),
    Nothing,
}

/// Splits an escaped, cleaned path into its segments, unescaped. A final
/// slash becomes an empty last segment.
fn segments(path: &str) -> Vec<String> {
    path[1..]
        .split('/')
        .map(|s| unescape(s, false).unwrap_or_else(|| s.to_string()))
        .collect()
}

/// Specificity at one position: literal (0) before wildcard (1) before rest (2).
fn rank(p: &Pattern) -> Vec<u8> {
    p.segs
        .iter()
        .map(|s| match s {
            Seg::Lit(_) | Seg::End => 0,
            Seg::Wild(_) => 1,
            Seg::Rest => 2,
        })
        .collect()
}

fn matches(p: &Pattern, segs: &[String]) -> Option<HashMap<String, String>> {
    let mut params = HashMap::new();
    let mut i = 0;
    for (k, s) in p.segs.iter().enumerate() {
        match s {
            Seg::Rest => return Some(params),
            Seg::End => {
                // `/{$}` and `/x/{$}`: the path ends with a slash here.
                return (i == segs.len() - 1 && segs[i].is_empty() && k == p.segs.len() - 1)
                    .then_some(params);
            }
            Seg::Lit(l) => {
                if segs.get(i)? != l {
                    return None;
                }
            }
            Seg::Wild(n) => {
                let v = segs.get(i)?;
                if v.is_empty() {
                    return None;
                }
                params.insert(n.clone(), v.clone());
            }
        }
        i += 1;
    }
    (i == segs.len()).then_some(params)
}

/// Go's `cleanPath`.
pub fn clean_path(p: &str) -> String {
    if p.is_empty() {
        return "/".into();
    }
    let p = if p.starts_with('/') {
        p.to_string()
    } else {
        format!("/{p}")
    };
    let mut np = path_clean(&p);
    if p.ends_with('/') && np != "/" {
        np.push('/');
    }
    np
}

pub fn find<'a>(routes: &'a [Pattern], method: &str, path: &str, raw_query: &str) -> Found<'a> {
    let clean = clean_path(path);
    let segs = segments(&clean);
    let try_method = |m: Option<&str>| -> Option<(&'a Pattern, HashMap<String, String>)> {
        let mut best: Option<(&Pattern, HashMap<String, String>, Vec<u8>)> = None;
        for p in routes.iter().filter(|p| p.method == m) {
            if let Some(params) = matches(p, &segs) {
                let r = rank(p);
                if best.as_ref().is_none_or(|(_, _, br)| r < *br) {
                    best = Some((p, params, r));
                }
            }
        }
        best.map(|(p, params, _)| (p, params))
    };
    let found = try_method(Some(method))
        .or_else(|| {
            (method == "HEAD")
                .then(|| try_method(Some("GET")))
                .flatten()
        })
        .or_else(|| try_method(None));
    if clean != path {
        let mut url = clean;
        if !raw_query.is_empty() {
            url.push('?');
            url.push_str(raw_query);
        }
        return Found::Redirect(url);
    }
    match found {
        Some((p, params)) => Found::Route(p, params),
        None => Found::Nothing,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn precedence() {
        let routes: Vec<Pattern> = [
            "/",
            "GET /{$}",
            "GET /api/v1/devices/{id}",
            "POST /admin/accounts/{id}/devices/revoke",
            "POST /admin/accounts/{id}/devices/{device}/revoke",
        ]
        .into_iter()
        .map(Pattern::new)
        .collect();
        let text = |m, p| match find(&routes, m, p, "") {
            Found::Route(p, _) => p.text.to_string(),
            Found::Redirect(u) => format!("-> {u}"),
            Found::Nothing => "none".into(),
        };
        assert_eq!(text("GET", "/"), "GET /{$}");
        assert_eq!(text("POST", "/"), "/");
        assert_eq!(
            text("HEAD", "/api/v1/devices/x"),
            "GET /api/v1/devices/{id}"
        );
        assert_eq!(text("GET", "/api/v1/devices/"), "/");
        assert_eq!(
            text("POST", "/admin/accounts/a/devices/revoke"),
            "POST /admin/accounts/{id}/devices/revoke"
        );
        assert_eq!(text("GET", "/api//x"), "-> /api/x");
    }
}
