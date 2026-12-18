//! A small interpreter for the subset of Go's `html/template` the pages use:
//! fields, `if`/`else if`/`else`, `with`, `range`, `template`, `define`,
//! comments, `eq`/`ne`/`not`/`or`/`and`, whitespace trimming, and the
//! contextual escaping html/template applies in text, attributes and URLs.

use std::collections::{BTreeMap, HashMap};

/// A value handed to a template.
#[derive(Clone, Debug, PartialEq)]
pub enum V {
    Nil,
    Bool(bool),
    Int(i64),
    Str(String),
    /// `template.HTML`: trusted markup, printed as is in text.
    Html(String),
    /// `template.URL`: a trusted URL, not filtered for its scheme.
    Url(String),
    List(Vec<V>),
    /// A struct (always true) with its fields.
    Map(BTreeMap<String, V>),
}

impl V {
    fn truth(&self) -> bool {
        match self {
            V::Nil => false,
            V::Bool(b) => *b,
            V::Int(i) => *i != 0,
            V::Str(s) | V::Html(s) | V::Url(s) => !s.is_empty(),
            V::List(l) => !l.is_empty(),
            V::Map(_) => true,
        }
    }
    fn field(&self, name: &str) -> V {
        match self {
            V::Map(m) => m.get(name).cloned().unwrap_or(V::Nil),
            _ => V::Nil,
        }
    }
    fn text(&self) -> String {
        match self {
            V::Nil => String::new(),
            V::Bool(b) => b.to_string(),
            V::Int(i) => i.to_string(),
            V::Str(s) | V::Html(s) | V::Url(s) => s.clone(),
            V::List(_) | V::Map(_) => String::new(),
        }
    }
}

impl From<&str> for V {
    fn from(s: &str) -> Self {
        V::Str(s.to_string())
    }
}
impl From<String> for V {
    fn from(s: String) -> Self {
        V::Str(s)
    }
}
impl From<&String> for V {
    fn from(s: &String) -> Self {
        V::Str(s.clone())
    }
}
impl From<bool> for V {
    fn from(b: bool) -> Self {
        V::Bool(b)
    }
}
impl From<i64> for V {
    fn from(i: i64) -> Self {
        V::Int(i)
    }
}
impl<T: Into<V>> From<Option<T>> for V {
    fn from(o: Option<T>) -> Self {
        o.map_or(V::Nil, Into::into)
    }
}
impl<T: Into<V>> From<Vec<T>> for V {
    fn from(l: Vec<T>) -> Self {
        V::List(l.into_iter().map(Into::into).collect())
    }
}

/// A struct value from its fields.
pub fn obj<const N: usize>(fields: [(&str, V); N]) -> V {
    V::Map(
        fields
            .into_iter()
            .map(|(k, v)| (k.to_string(), v))
            .collect(),
    )
}

#[derive(Debug, Clone)]
enum Expr {
    Dot(Vec<String>),
    Root(Vec<String>),
    Lit(String),
    Call(String, Vec<Expr>),
}

#[derive(Debug, Clone)]
enum Node {
    Text(String),
    Print(Expr),
    If(Vec<(Expr, Vec<Node>)>, Vec<Node>),
    With(Expr, Vec<Node>, Vec<Node>),
    Range(Expr, Vec<Node>, Vec<Node>),
    Template(String, Option<Expr>),
}

#[derive(Debug)]
enum Tok {
    Text(String),
    Action(String),
}

/// A set of parsed templates; the first file names the one to execute.
pub struct Template {
    main: String,
    defs: HashMap<String, Vec<Node>>,
}

fn lex(src: &str) -> Vec<Tok> {
    let mut out = Vec::new();
    let mut rest = src;
    let mut trim_next = false;
    while let Some(start) = rest.find("{{") {
        let mut text = &rest[..start];
        if trim_next {
            text = text.trim_start_matches([' ', '\t', '\r', '\n']);
        }
        let after = &rest[start + 2..];
        let trim_prev = after.starts_with("- ");
        if trim_prev {
            text = text.trim_end_matches([' ', '\t', '\r', '\n']);
        }
        out.push(Tok::Text(text.to_string()));
        let body_start = if trim_prev { 2 } else { 0 };
        let after = &after[body_start..];
        let end = if after.trim_start().starts_with("/*") {
            after
                .find("*/")
                .map(|i| i + 2 + after[i + 2..].find("}}").unwrap_or(0))
        } else {
            after.find("}}")
        }
        // INFALLIBLE: the templates are embedded in the binary and Go parses them with template.Must, which panics on the same error.
        .expect("unclosed action");
        let mut body = &after[..end];
        trim_next = body.ends_with(" -");
        if trim_next {
            body = &body[..body.len() - 2];
        }
        out.push(Tok::Action(body.trim().to_string()));
        rest = &after[end + 2..];
    }
    let mut text = rest;
    if trim_next {
        text = text.trim_start_matches([' ', '\t', '\r', '\n']);
    }
    out.push(Tok::Text(text.to_string()));
    out
}

fn words(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut cur = String::new();
    let mut quoted = false;
    for c in s.chars() {
        if quoted {
            cur.push(c);
            if c == '"' {
                quoted = false;
            }
        } else if c == '"' {
            quoted = true;
            cur.push(c);
        } else if c.is_whitespace() {
            if !cur.is_empty() {
                out.push(std::mem::take(&mut cur));
            }
        } else {
            cur.push(c);
        }
    }
    if !cur.is_empty() {
        out.push(cur);
    }
    out
}

fn operand(w: &str) -> Expr {
    if let Some(s) = w.strip_prefix('"') {
        return Expr::Lit(s.trim_end_matches('"').to_string());
    }
    let path = |s: &str| -> Vec<String> {
        s.split('.')
            .filter(|p| !p.is_empty())
            .map(str::to_string)
            .collect()
    };
    if let Some(r) = w.strip_prefix('$') {
        return Expr::Root(path(r));
    }
    Expr::Dot(path(w))
}

fn expr(s: &str) -> Expr {
    let w = words(s);
    match w.first().map(String::as_str) {
        Some("eq" | "ne" | "not" | "or" | "and") => {
            Expr::Call(w[0].clone(), w[1..].iter().map(|x| operand(x)).collect())
        }
        _ => operand(&w[0]),
    }
}

enum Stop {
    End,
    Else(Option<String>),
    Eof,
}

struct Parser {
    toks: Vec<Tok>,
    pos: usize,
    defs: HashMap<String, Vec<Node>>,
}

impl Parser {
    fn list(&mut self) -> (Vec<Node>, Stop) {
        let mut nodes = Vec::new();
        while self.pos < self.toks.len() {
            let tok = std::mem::replace(&mut self.toks[self.pos], Tok::Text(String::new()));
            self.pos += 1;
            match tok {
                Tok::Text(t) => {
                    if !t.is_empty() {
                        nodes.push(Node::Text(t));
                    }
                }
                Tok::Action(a) => {
                    if a.starts_with("/*") {
                        continue;
                    }
                    let (kw, rest) = a.split_once(' ').unwrap_or((a.as_str(), ""));
                    match kw {
                        "end" => return (nodes, Stop::End),
                        "else" => {
                            let rest = rest.trim();
                            return (
                                nodes,
                                Stop::Else((!rest.is_empty()).then(|| rest.to_string())),
                            );
                        }
                        "if" => nodes.push(self.if_chain(rest)),
                        "with" => {
                            let (body, stop) = self.list();
                            let alt = self.alt(stop);
                            nodes.push(Node::With(expr(rest), body, alt));
                        }
                        "range" => {
                            let (body, stop) = self.list();
                            let alt = self.alt(stop);
                            nodes.push(Node::Range(expr(rest), body, alt));
                        }
                        "define" => {
                            let name = rest.trim().trim_matches('"').to_string();
                            let (body, _) = self.list();
                            self.defs.insert(name, body);
                        }
                        "template" => {
                            let w = words(rest);
                            let name = w[0].trim_matches('"').to_string();
                            let arg = w.get(1).map(|x| operand(x));
                            nodes.push(Node::Template(name, arg));
                        }
                        _ => nodes.push(Node::Print(expr(&a))),
                    }
                }
            }
        }
        (nodes, Stop::Eof)
    }

    fn alt(&mut self, stop: Stop) -> Vec<Node> {
        match stop {
            Stop::Else(None) => self.list().0,
            _ => Vec::new(),
        }
    }

    fn if_chain(&mut self, cond: &str) -> Node {
        let mut arms = Vec::new();
        let mut cond = cond.to_string();
        loop {
            let (body, stop) = self.list();
            arms.push((expr(&cond), body));
            match stop {
                Stop::Else(Some(next)) => {
                    cond = next.strip_prefix("if ").unwrap_or(&next).to_string();
                }
                Stop::Else(None) => {
                    let (alt, _) = self.list();
                    return Node::If(arms, alt);
                }
                _ => return Node::If(arms, Vec::new()),
            }
        }
    }
}

impl Template {
    /// Parses files as `template.ParseFS` does: the first one is executed.
    pub fn parse(files: &[(&str, &str)]) -> Self {
        let mut defs = HashMap::new();
        for (name, src) in files {
            let mut p = Parser {
                toks: lex(src),
                pos: 0,
                defs: HashMap::new(),
            };
            let (body, _) = p.list();
            defs.extend(p.defs);
            defs.insert((*name).to_string(), body);
        }
        Template {
            main: files[0].0.to_string(),
            defs,
        }
    }

    pub fn execute(&self, data: &V) -> String {
        let mut out = Out::default();
        self.run(&self.defs[&self.main], data, data, &mut out);
        out.buf
    }

    fn run(&self, nodes: &[Node], dot: &V, root: &V, out: &mut Out) {
        for n in nodes {
            match n {
                Node::Text(t) => out.raw(t),
                Node::Print(e) => {
                    let v = eval(e, dot, root);
                    out.value(&v);
                }
                Node::If(arms, alt) => {
                    match arms.iter().find(|(c, _)| eval(c, dot, root).truth()) {
                        Some((_, body)) => self.run(body, dot, root, out),
                        None => self.run(alt, dot, root, out),
                    }
                }
                Node::With(e, body, alt) => {
                    let v = eval(e, dot, root);
                    if v.truth() {
                        self.run(body, &v, root, out);
                    } else {
                        self.run(alt, dot, root, out);
                    }
                }
                Node::Range(e, body, alt) => match eval(e, dot, root) {
                    V::List(items) if !items.is_empty() => {
                        for item in &items {
                            self.run(body, item, root, out);
                        }
                    }
                    _ => self.run(alt, dot, root, out),
                },
                Node::Template(name, arg) => {
                    let v = arg.as_ref().map_or(V::Nil, |a| eval(a, dot, root));
                    if let Some(body) = self.defs.get(name) {
                        self.run(body, &v, &v, out);
                    }
                }
            }
        }
    }
}

fn eval(e: &Expr, dot: &V, root: &V) -> V {
    match e {
        Expr::Lit(s) => V::Str(s.clone()),
        Expr::Dot(p) => p.iter().fold(dot.clone(), |v, f| v.field(f)),
        Expr::Root(p) => p.iter().fold(root.clone(), |v, f| v.field(f)),
        Expr::Call(f, args) => {
            let a: Vec<V> = args.iter().map(|x| eval(x, dot, root)).collect();
            let same = |x: &V, y: &V| {
                x.text() == y.text() && !matches!((x, y), (V::Nil, V::Str(_)) | (V::Str(_), V::Nil))
            };
            match f.as_str() {
                "eq" => V::Bool(a[1..].iter().any(|y| same(&a[0], y))),
                "ne" => V::Bool(!same(&a[0], &a[1])),
                "not" => V::Bool(!a[0].truth()),
                "or" => a
                    .iter()
                    .find(|v| v.truth())
                    .cloned()
                    .unwrap_or_else(|| a.last().cloned().unwrap_or(V::Nil)),
                "and" => a
                    .iter()
                    .find(|v| !v.truth())
                    .cloned()
                    .unwrap_or_else(|| a.last().cloned().unwrap_or(V::Nil)),
                _ => V::Nil,
            }
        }
    }
}

#[derive(Default, Clone, PartialEq)]
enum State {
    #[default]
    Text,
    TagOpen,
    TagName,
    InTag,
    AttrName(String),
    AfterAttrName(String),
    BeforeValue(String),
    Value {
        name: String,
        quote: char,
        value: String,
    },
}

#[derive(Default)]
struct Out {
    buf: String,
    state: State,
}

impl Out {
    fn raw(&mut self, s: &str) {
        self.buf.push_str(s);
        for c in s.chars() {
            self.step(c);
        }
    }

    fn step(&mut self, c: char) {
        let next = match std::mem::take(&mut self.state) {
            State::Text => {
                if c == '<' {
                    State::TagOpen
                } else {
                    State::Text
                }
            }
            State::TagOpen => {
                if c.is_ascii_alphabetic() || c == '/' {
                    State::TagName
                } else {
                    State::Text
                }
            }
            State::TagName => match c {
                '>' => State::Text,
                c if c.is_whitespace() => State::InTag,
                _ => State::TagName,
            },
            State::InTag => match c {
                '>' => State::Text,
                c if c.is_whitespace() || c == '/' => State::InTag,
                c => State::AttrName(c.to_ascii_lowercase().to_string()),
            },
            State::AttrName(mut n) => match c {
                '>' => State::Text,
                '=' => State::BeforeValue(n),
                c if c.is_whitespace() => State::AfterAttrName(n),
                c => {
                    n.push(c.to_ascii_lowercase());
                    State::AttrName(n)
                }
            },
            State::AfterAttrName(n) => match c {
                '>' => State::Text,
                '=' => State::BeforeValue(n),
                c if c.is_whitespace() => State::AfterAttrName(n),
                c => State::AttrName(c.to_ascii_lowercase().to_string()),
            },
            State::BeforeValue(n) => match c {
                '"' | '\'' => State::Value {
                    name: n,
                    quote: c,
                    value: String::new(),
                },
                c if c.is_whitespace() => State::BeforeValue(n),
                _ => State::InTag,
            },
            State::Value {
                name,
                quote,
                mut value,
            } => {
                if c == quote {
                    State::InTag
                } else {
                    value.push(c);
                    State::Value { name, quote, value }
                }
            }
        };
        self.state = next;
    }

    fn value(&mut self, v: &V) {
        let s = v.text();
        let escaped = match &self.state {
            State::Value { name, value, .. } if is_url_attr(name) => {
                let filtered = if value.is_empty() && !matches!(v, V::Url(_)) && !safe_url(&s) {
                    "#ZgotmplZ".to_string()
                } else {
                    s
                };
                html_escape(&url_normalize(&filtered))
            }
            State::Value { .. } => html_escape(&s),
            _ => match v {
                V::Html(h) => h.clone(),
                _ => html_escape(&s),
            },
        };
        self.raw(&escaped);
    }
}

fn is_url_attr(name: &str) -> bool {
    let n = name.strip_prefix("data-").unwrap_or(name);
    matches!(
        n,
        "action"
            | "archive"
            | "background"
            | "cite"
            | "classid"
            | "codebase"
            | "data"
            | "formaction"
            | "href"
            | "icon"
            | "longdesc"
            | "manifest"
            | "poster"
            | "profile"
            | "src"
            | "usemap"
            | "xmlns"
    ) || n.contains("src")
        || n.contains("uri")
        || n.contains("url")
}

fn safe_url(s: &str) -> bool {
    match s.split_once(':') {
        Some((proto, _)) if !proto.contains('/') => ["http", "https", "mailto"]
            .iter()
            .any(|p| super::goenc::equal_fold(proto, p)),
        _ => true,
    }
}

/// html/template's `htmlReplacementTable`.
pub fn html_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\0' => out.push('\u{FFFD}'),
            '"' => out.push_str("&#34;"),
            '&' => out.push_str("&amp;"),
            '\'' => out.push_str("&#39;"),
            '+' => out.push_str("&#43;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            c => out.push(c),
        }
    }
    out
}

/// html/template's `urlNormalizer`.
fn url_normalize(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'!' | b'#' | b'$' | b'&' | b'*' | b'+' | b',' | b'/' | b':' | b';' | b'=' | b'?'
            | b'@' | b'[' | b']' | b'-' | b'.' | b'_' | b'~' | b'%' => out.push(b as char),
            b if b.is_ascii_alphanumeric() => out.push(b as char),
            b => out.push_str(&format!("%{b:02x}")),
        }
    }
    out
}

/// The web folder's files, embedded, with asset links versioned for caching
/// (`files::version_links`).
pub fn file(name: &str) -> &'static str {
    static FILES: std::sync::LazyLock<std::collections::HashMap<&'static str, String>> =
        std::sync::LazyLock::new(|| {
            FILE_NAMES
                .iter()
                .map(|&n| (n, super::files::version_links(embedded(n))))
                .collect()
        });
    FILES.get(name).map_or("", String::as_str)
}

const FILE_NAMES: &[&str] = &[
    "account.html",
    "account-setup.html",
    "admin-account.html",
    "admin.html",
    "automation.html",
    "delivery.html",
    "devices.html",
    "inbox.html",
    "index.html",
    "layout.html",
    "link.html",
    "login.html",
    "oidc-error.html",
    "setup.html",
];

fn embedded(name: &str) -> &'static str {
    match name {
        "account.html" => include_str!("../../web/account.html"),
        "account-setup.html" => include_str!("../../web/account-setup.html"),
        "admin-account.html" => include_str!("../../web/admin-account.html"),
        "admin.html" => include_str!("../../web/admin.html"),
        "automation.html" => include_str!("../../web/automation.html"),
        "delivery.html" => include_str!("../../web/delivery.html"),
        "devices.html" => include_str!("../../web/devices.html"),
        "inbox.html" => include_str!("../../web/inbox.html"),
        "index.html" => include_str!("../../web/index.html"),
        "layout.html" => include_str!("../../web/layout.html"),
        "link.html" => include_str!("../../web/link.html"),
        "login.html" => include_str!("../../web/login.html"),
        "oidc-error.html" => include_str!("../../web/oidc-error.html"),
        "setup.html" => include_str!("../../web/setup.html"),
        _ => "",
    }
}

/// A page template: the page file, with layout.html when `layout` is set.
pub fn page(name: &str, layout: bool) -> Template {
    if layout {
        Template::parse(&[(name, file(name)), ("layout.html", file("layout.html"))])
    } else {
        Template::parse(&[(name, file(name))])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trims_and_escapes() {
        let t = Template::parse(&[(
            "a",
            "<p title=\"{{.T}}\">{{- with .E}} x{{.}}{{end -}}  </p><a href=\"{{.U}}\">",
        )]);
        let out = t.execute(&obj([
            ("T", "a+b".into()),
            ("E", "<&>".into()),
            ("U", "javascript:x".into()),
        ]));
        assert_eq!(
            out,
            "<p title=\"a&#43;b\"> x&lt;&amp;&gt;</p><a href=\"#ZgotmplZ\">"
        );
    }
}
