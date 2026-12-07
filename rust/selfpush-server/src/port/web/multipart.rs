//! Go's `mime/multipart.Reader` over a request body capped like
//! `http.MaxBytesReader`, ported from mime/multipart/multipart.go and the MIME
//! header reader of net/textproto (Go 1.27). Parts stream: a file is never
//! held in memory, except one sent as quoted-printable.

use std::collections::HashMap;

use axum::body::{Body, BodyDataStream};
use futures_util::StreamExt;

use super::mime::parse_media_type;

/// bufio's buffer: a boundary or preamble line longer than this fails.
const PEEK_BUFFER_SIZE: usize = 4096;
const MAX_MIME_HEADER_SIZE: i64 = 10 << 20;
const MAX_MIME_HEADERS: i64 = 10000;

/// Why reading stopped.
#[derive(Clone, Debug, PartialEq)]
pub enum MpErr {
    /// The body passed its limit: Go's `*http.MaxBytesError`.
    TooLarge,
    /// The body ended early or the form is malformed.
    Broken,
}

/// The body, read in chunks, keeping the first error as `stickyErrorReader`.
struct Src {
    body: BodyDataStream,
    buf: Vec<u8>,
    left: u64,
    err: Option<MpErr>,
    eof: bool,
}

impl Src {
    /// Reads one more chunk; false once nothing more will come.
    async fn fill(&mut self) -> bool {
        if self.err.is_some() || self.eof {
            return false;
        }
        match self.body.next().await {
            None => {
                self.eof = true;
                false
            }
            Some(Err(_)) => {
                self.err = Some(MpErr::Broken);
                false
            }
            Some(Ok(chunk)) => {
                if chunk.len() as u64 > self.left {
                    self.buf.extend_from_slice(&chunk[..self.left as usize]);
                    self.left = 0;
                    self.err = Some(MpErr::TooLarge);
                } else {
                    self.left -= chunk.len() as u64;
                    self.buf.extend_from_slice(&chunk);
                }
                true
            }
        }
    }

    /// The error a read past the data gives: EOF is None.
    fn read_err(&self) -> Option<MpErr> {
        self.err.clone()
    }

    fn done(&self) -> bool {
        self.err.is_some() || self.eof
    }

    async fn peek_byte(&mut self) -> Option<u8> {
        while self.buf.is_empty() {
            if !self.fill().await {
                return None;
            }
        }
        Some(self.buf[0])
    }

    /// bufio's `ReadSlice('\n')`: the line with its newline; at the end the
    /// rest with Err(None) for EOF.
    async fn read_slice(&mut self) -> Result<Vec<u8>, (Vec<u8>, Option<MpErr>)> {
        loop {
            if let Some(i) = self
                .buf
                .iter()
                .take(PEEK_BUFFER_SIZE)
                .position(|&c| c == b'\n')
            {
                return Ok(self.buf.drain(..=i).collect());
            }
            if self.buf.len() >= PEEK_BUFFER_SIZE {
                let line = self.buf.drain(..PEEK_BUFFER_SIZE).collect();
                return Err((line, Some(MpErr::Broken)));
            }
            if !self.fill().await {
                let line = std::mem::take(&mut self.buf);
                return Err((line, self.read_err()));
            }
        }
    }

    /// bufio's `ReadLine` joined over long lines: the line without "\n" or
    /// "\r\n", or an error when nothing is left.
    async fn read_line(&mut self) -> Result<Vec<u8>, MpErr> {
        loop {
            if let Some(i) = self.buf.iter().position(|&c| c == b'\n') {
                let mut line: Vec<u8> = self.buf.drain(..=i).collect();
                line.pop();
                if line.last() == Some(&b'\r') {
                    line.pop();
                }
                return Ok(line);
            }
            if !self.fill().await {
                if self.buf.is_empty() {
                    return Err(self.read_err().unwrap_or(MpErr::Broken));
                }
                return Ok(std::mem::take(&mut self.buf));
            }
        }
    }
}

/// A part's headers, by canonical key.
pub struct Part {
    header: HashMap<String, Vec<String>>,
    quoted_printable: bool,
}

impl Part {
    pub fn get(&self, key: &str) -> &str {
        self.header
            .get(key)
            .and_then(|v| v.first())
            .map_or("", String::as_str)
    }

    fn disposition(&self) -> (String, HashMap<String, String>) {
        let m = parse_media_type(self.get("Content-Disposition"));
        match m.params {
            Some(p) => (m.mediatype, p),
            None => (m.mediatype, HashMap::new()),
        }
    }

    /// Go's `FormName`.
    pub fn form_name(&self) -> String {
        let (d, p) = self.disposition();
        if d != "form-data" {
            return String::new();
        }
        p.get("name").cloned().unwrap_or_default()
    }

    /// Go's `FileName`: `filepath.Base` of the filename parameter.
    pub fn file_name(&self) -> String {
        let (_, p) = self.disposition();
        let name = p.get("filename").cloned().unwrap_or_default();
        if name.is_empty() {
            return name;
        }
        file_base(&name)
    }
}

/// Go's `filepath.Base` on Unix.
fn file_base(path: &str) -> String {
    let trimmed = path.trim_end_matches('/');
    if trimmed.is_empty() {
        return "/".into();
    }
    trimmed.rsplit('/').next().unwrap_or(trimmed).to_string()
}

fn valid_field_byte(c: u8) -> bool {
    c.is_ascii_alphanumeric() || b"!#$%&'*+-.^_`|~".contains(&c)
}

fn valid_value_byte(c: u8) -> bool {
    c >= 0x80 || c == b'\t' || (0x20..0x7f).contains(&c)
}

/// textproto's `canonicalMIMEHeaderKey`.
fn canonical_key(a: &[u8]) -> Option<String> {
    if a.is_empty() {
        return None;
    }
    let mut no_canon = false;
    for &c in a {
        if valid_field_byte(c) {
            continue;
        }
        if c == b' ' {
            no_canon = true;
            continue;
        }
        return None;
    }
    let s = String::from_utf8_lossy(a).into_owned();
    if no_canon {
        return Some(s);
    }
    let mut upper = true;
    Some(
        s.bytes()
            .map(|c| {
                let c = if upper {
                    c.to_ascii_uppercase()
                } else {
                    c.to_ascii_lowercase()
                };
                upper = c == b'-';
                c as char
            })
            .collect(),
    )
}

fn trim_lwsp(s: &[u8]) -> &[u8] {
    let start = s
        .iter()
        .position(|&c| c != b' ' && c != b'\t')
        .unwrap_or(s.len());
    let end = s
        .iter()
        .rposition(|&c| c != b' ' && c != b'\t')
        .map_or(start, |i| i + 1);
    &s[start..end.max(start)]
}

fn skip_lwsp(b: &[u8]) -> &[u8] {
    let i = b
        .iter()
        .position(|&c| c != b' ' && c != b'\t')
        .unwrap_or(b.len());
    &b[i..]
}

/// Go's `matchAfterPrefix`: -1 not a boundary, 0 need more, +1 a boundary.
fn match_after_prefix(buf: &[u8], prefix: &[u8], read_err: bool) -> i32 {
    if buf.len() == prefix.len() {
        return if read_err { 1 } else { 0 };
    }
    let c = buf[prefix.len()];
    if matches!(c, b' ' | b'\t' | b'\r' | b'\n') {
        return 1;
    }
    if c == b'-' {
        if buf.len() == prefix.len() + 1 {
            return if read_err { -1 } else { 0 };
        }
        if buf[prefix.len() + 1] == b'-' {
            return 1;
        }
    }
    -1
}

fn find(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

/// How the current part's data ends.
#[derive(Clone)]
enum End {
    /// At a boundary.
    Boundary,
    /// With a read error; the end of the body counts as one.
    Failed(MpErr),
}

/// Go's `scanUntilBoundary`: bytes of part data available, and whether the
/// part ends after them. `read_err` is set once the body can give no more.
fn scan_until_boundary(
    buf: &[u8],
    dash_boundary: &[u8],
    nl_dash_boundary: &[u8],
    total: u64,
    read_err: Option<&MpErr>,
) -> (usize, Option<End>) {
    let has_err = read_err.is_some();
    let failed = || read_err.map(|e| End::Failed(e.clone()));
    if total == 0 {
        if buf.starts_with(dash_boundary) {
            match match_after_prefix(buf, dash_boundary, has_err) {
                -1 => return (dash_boundary.len(), None),
                0 => return (0, None),
                _ => return (0, Some(End::Boundary)),
            }
        }
        if dash_boundary.starts_with(buf) {
            return (0, failed());
        }
    }
    if let Some(i) = find(buf, nl_dash_boundary) {
        match match_after_prefix(&buf[i..], nl_dash_boundary, has_err) {
            -1 => return (i + nl_dash_boundary.len(), None),
            0 => return (i, None),
            _ => return (i, Some(End::Boundary)),
        }
    }
    if nl_dash_boundary.starts_with(buf) {
        return (0, failed());
    }
    if let Some(i) = buf.iter().rposition(|&c| c == nl_dash_boundary[0])
        && nl_dash_boundary.starts_with(&buf[i..])
    {
        return (i, None);
    }
    (buf.len(), failed())
}

/// Go's `multipart.Reader`.
pub struct Reader {
    src: Src,
    nl: Vec<u8>,
    nl_dash_boundary: Vec<u8>,
    dash_boundary_dash: Vec<u8>,
    dash_boundary: Vec<u8>,
    parts_read: usize,
    /// Bytes of the current part read so far, while one is open.
    current: Option<u64>,
    /// How the current part's data ended, once it did.
    part_end: Option<End>,
    quoted_printable: bool,
}

/// Go's `Request.MultipartReader` for `multipart/form-data`, with the body
/// capped at `limit` bytes: None when the content type does not allow one.
pub fn reader(content_type: &str, body: Body, limit: u64) -> Option<Reader> {
    let m = parse_media_type(content_type);
    let params = m.params?;
    if m.mediatype != "multipart/form-data" && m.mediatype != "multipart/mixed" {
        return None;
    }
    let boundary = params.get("boundary")?;
    let b = format!("\r\n--{boundary}--").into_bytes();
    Some(Reader {
        src: Src {
            body: body.into_data_stream(),
            buf: Vec::new(),
            left: limit,
            err: None,
            eof: false,
        },
        nl: b[..2].to_vec(),
        nl_dash_boundary: b[..b.len() - 2].to_vec(),
        dash_boundary_dash: b[2..].to_vec(),
        dash_boundary: b[2..b.len() - 2].to_vec(),
        parts_read: 0,
        current: None,
        part_end: None,
        quoted_printable: false,
    })
}

impl Reader {
    fn is_final_boundary(&self, line: &[u8]) -> bool {
        let Some(rest) = line.strip_prefix(self.dash_boundary_dash.as_slice()) else {
            return false;
        };
        let rest = skip_lwsp(rest);
        rest.is_empty() || rest == self.nl.as_slice()
    }

    fn is_boundary_delimiter_line(&mut self, line: &[u8]) -> bool {
        let Some(rest) = line.strip_prefix(self.dash_boundary.as_slice()) else {
            return false;
        };
        let rest = skip_lwsp(rest).to_vec();
        if self.parts_read == 0 && rest == b"\n" {
            self.nl.remove(0);
            self.nl_dash_boundary.remove(0);
        }
        rest == self.nl
    }

    /// Go's `NextPart`: Ok(None) at the final boundary.
    pub async fn next_part(&mut self) -> Result<Option<Part>, MpErr> {
        if self.current.is_some() {
            while let Ok(Some(_)) = self.read().await {}
        }
        self.current = None;
        if self.dash_boundary == b"--" {
            return Err(MpErr::Broken);
        }
        let mut expect_new_part = false;
        loop {
            let line = match self.src.read_slice().await {
                Ok(line) => line,
                Err((line, None)) if self.is_final_boundary(&line) => return Ok(None),
                Err((_, e)) => return Err(e.unwrap_or(MpErr::Broken)),
            };
            if self.is_boundary_delimiter_line(&line) {
                self.parts_read += 1;
                let part = self.read_headers().await?;
                self.current = Some(0);
                self.part_end = None;
                self.quoted_printable = part.quoted_printable;
                return Ok(Some(part));
            }
            if self.is_final_boundary(&line) {
                return Ok(None);
            }
            if expect_new_part || self.parts_read != 0 && line != self.nl {
                return Err(MpErr::Broken);
            }
            if self.parts_read != 0 {
                expect_new_part = true;
            }
        }
    }

    /// textproto's `readMIMEHeader` with Go's limits.
    async fn read_headers(&mut self) -> Result<Part, MpErr> {
        let mut header: HashMap<String, Vec<String>> = HashMap::new();
        if matches!(self.src.peek_byte().await, Some(b' ' | b'\t')) {
            return Err(MpErr::Broken);
        }
        let mut max_memory = MAX_MIME_HEADER_SIZE;
        let mut max_headers = MAX_MIME_HEADERS;
        loop {
            let first = self.src.read_line().await?;
            if first.is_empty() {
                break;
            }
            if !first.contains(&b':') {
                return Err(MpErr::Broken);
            }
            let mut kv = trim_lwsp(&first).to_vec();
            // Continuation lines start with a space or a tab.
            while matches!(self.src.peek_byte().await, Some(b' ' | b'\t')) {
                while matches!(self.src.peek_byte().await, Some(b' ' | b'\t')) {
                    self.src.buf.remove(0);
                }
                kv.push(b' ');
                let line = self.src.read_line().await?;
                kv.extend_from_slice(trim_lwsp(&line));
            }
            let Some(colon) = kv.iter().position(|&c| c == b':') else {
                return Err(MpErr::Broken);
            };
            let (k, v) = (&kv[..colon], &kv[colon + 1..]);
            let key = canonical_key(k).ok_or(MpErr::Broken)?;
            if !v.iter().all(|&c| valid_value_byte(c)) {
                return Err(MpErr::Broken);
            }
            max_headers -= 1;
            if max_headers < 0 {
                return Err(MpErr::Broken);
            }
            let value = String::from_utf8_lossy(skip_lwsp(v)).into_owned();
            let entry = header.entry(key.clone());
            if matches!(entry, std::collections::hash_map::Entry::Vacant(_)) {
                max_memory -= key.len() as i64 + 200;
            }
            max_memory -= value.len() as i64;
            if max_memory < 0 {
                return Err(MpErr::Broken);
            }
            entry.or_default().push(value);
        }
        let cte = "Content-Transfer-Encoding";
        let qp = header
            .get(cte)
            .and_then(|v| v.first())
            .is_some_and(|v| v.eq_ignore_ascii_case("quoted-printable"));
        if qp {
            header.remove(cte);
        }
        Ok(Part {
            header,
            quoted_printable: qp,
        })
    }

    /// The raw data of the current part: Ok(None) at its end.
    async fn read_raw(&mut self) -> Result<Option<Vec<u8>>, MpErr> {
        let Some(total) = self.current else {
            return Ok(None);
        };
        loop {
            match &self.part_end {
                Some(End::Boundary) => return Ok(None),
                Some(End::Failed(e)) => return Err(e.clone()),
                None => {}
            }
            // Go's partReader turns the end of the body into ErrUnexpectedEOF.
            let read_err = self
                .src
                .done()
                .then(|| self.src.err.clone().unwrap_or(MpErr::Broken));
            let (n, end) = scan_until_boundary(
                &self.src.buf,
                &self.dash_boundary,
                &self.nl_dash_boundary,
                total,
                read_err.as_ref(),
            );
            if n > 0 {
                let data: Vec<u8> = self.src.buf.drain(..n).collect();
                self.current = Some(total + n as u64);
                // An end found after the data is seen again on the next call.
                return Ok(Some(data));
            }
            if end.is_some() {
                self.part_end = end;
                continue;
            }
            self.src.fill().await;
        }
    }

    /// The next piece of the current part: Ok(None) at its end.
    pub async fn read(&mut self) -> Result<Option<Vec<u8>>, MpErr> {
        if !self.quoted_printable {
            return self.read_raw().await;
        }
        let mut raw = Vec::new();
        while let Some(chunk) = self.read_raw().await? {
            raw.extend_from_slice(&chunk);
        }
        self.quoted_printable = false;
        self.part_end = Some(End::Boundary);
        if raw.is_empty() {
            return Ok(None);
        }
        let decoded = decode_quoted_printable(&raw).ok_or(MpErr::Broken)?;
        Ok(Some(decoded))
    }
}

/// Go's `quotedprintable.Reader`, on a whole part.
fn decode_quoted_printable(raw: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(raw.len());
    let mut lines = raw.split_inclusive(|&c| c == b'\n').peekable();
    while let Some(line) = lines.next() {
        let has_lf = line.ends_with(b"\n");
        let has_cr = line.ends_with(b"\r\n");
        let mut body = line;
        if has_lf {
            body = &body[..body.len() - 1];
        }
        if has_cr {
            body = &body[..body.len() - 1];
        }
        let trimmed_len = body
            .iter()
            .rposition(|&c| !matches!(c, b' ' | b'\t' | b'\r'))
            .map_or(0, |i| i + 1);
        let body = &body[..trimmed_len];
        let soft = body.ends_with(b"=");
        let body = if soft { &body[..body.len() - 1] } else { body };
        let mut i = 0;
        while i < body.len() {
            let c = body[i];
            if c == b'=' {
                let hex = |c: u8| (c as char).to_digit(16).map(|d| d as u8);
                let (Some(a), Some(b)) = (
                    body.get(i + 1).and_then(|&c| hex(c)),
                    body.get(i + 2).and_then(|&c| hex(c)),
                ) else {
                    // Go keeps a lone '=' followed by something other than hex.
                    let next = body.get(i + 1).copied();
                    if next.is_some_and(|n| n == b'\n' || n == b'\r') {
                        return None;
                    }
                    out.push(c);
                    i += 1;
                    continue;
                };
                out.push(a << 4 | b);
                i += 3;
                continue;
            }
            if c == b'\t' || c == b'\r' || c == b'\n' || (b' '..=b'~').contains(&c) || c >= 0x80 {
                out.push(c);
            } else {
                return None;
            }
            i += 1;
        }
        if has_lf && !soft {
            if has_cr {
                out.push(b'\r');
            }
            out.push(b'\n');
        }
        let _ = lines.peek();
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn parts(
        ct: &str,
        body: &'static str,
        limit: u64,
    ) -> Result<Vec<(String, String, Vec<u8>)>, MpErr> {
        let mut r = reader(ct, Body::from(body), limit).ok_or(MpErr::Broken)?;
        let mut out = Vec::new();
        while let Some(p) = r.next_part().await? {
            let mut data = Vec::new();
            while let Some(chunk) = r.read().await? {
                data.extend_from_slice(&chunk);
            }
            out.push((p.form_name(), p.file_name(), data));
        }
        Ok(out)
    }

    #[tokio::test]
    async fn reads_a_form_like_go() {
        let ct = "multipart/form-data; boundary=XyZ";
        let body = "preamble\r\n--XyZ\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nHello\r\n--XyZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"dir/a.txt\"\r\nContent-Type: text/plain\r\n\r\nline1\r\n--XyZnot\r\nend\r\n--XyZ--\r\n";
        let got = parts(ct, body, 1 << 20).await.unwrap();
        assert_eq!(got.len(), 2);
        assert_eq!(got[0], ("title".into(), "".into(), b"Hello".to_vec()));
        assert_eq!(got[1].0, "file");
        assert_eq!(got[1].1, "a.txt");
        assert_eq!(got[1].2, b"line1\r\n--XyZnot\r\nend".to_vec());
        assert_eq!(
            parts(ct, "--XyZ\r\n\r\nabc", 1 << 20).await.unwrap_err(),
            MpErr::Broken
        );
        assert_eq!(parts(ct, body, 40).await.unwrap_err(), MpErr::TooLarge);
    }
}
