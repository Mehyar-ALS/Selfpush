//! Pushes, recipients and events, the push API, the live stream and the Pushes page.

use super::httpx::LogText;
use std::collections::{HashMap, HashSet};
use std::sync::Arc;

use axum::body::Body;
use axum::response::Response;
use rusqlite::{Connection, OptionalExtension, params, params_from_iter, types::Value};
use serde::Serialize;

use super::auth::{Principal, User, bearer_token};
use super::goenc::{self, go_fields, go_trim_space, hash_secret, now_unix};
use super::gojson;
use super::gotmpl::{self, V, obj};
use super::httpx::{self, Req, Resp};
use super::ui::{self, Zone};
use super::urlx::{GoUrl, encode_values};
use super::{App, Bad};

pub const MAX_NOTE_REQUEST_BYTES: usize = 128 << 10;
const MAX_LINK_URL_LEN: usize = 2048;
const MAX_TITLE: usize = 200;
const MAX_BODY: usize = 10000;
const MAX_RECIPIENTS: usize = 64;
const DEFAULT_PAGE: i64 = 50;
const MAX_PAGE: i64 = 100;
pub const EVENT_RETENTION: i64 = 30 * 86400;
pub const IDEMPOTENCY_RETENTION: i64 = 7 * 86400;
const OP_CREATE_PUSH: &str = "push.create";
const INBOX_CSP: &str = "default-src 'none'; style-src 'self'; img-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

#[derive(Clone, Debug, Default)]
pub struct Attachment {
    pub id: String,
    pub name: String,
    pub media_type: String,
    pub size: i64,
    pub sha256: String,
    pub expires_at: i64,
    pub expired: bool,
}

#[derive(Clone, Debug, Default)]
pub struct Recipient {
    pub device_id: String,
    pub device_name: String,
    pub state: String,
    pub attempts: i64,
    pub last_error: String,
    pub sent_at: i64,
    pub fetched_at: i64,
}

#[derive(Clone, Debug, Default)]
pub struct Push {
    pub seq: i64,
    pub id: String,
    pub kind: String,
    pub title: String,
    pub body: String,
    pub url: String,
    pub file: Option<Attachment>,
    pub sender_kind: String,
    pub sender_device_id: String,
    pub sender_name: String,
    pub created_at: i64,
    pub recipients: Vec<Recipient>,
}

#[derive(Clone, Debug, Default)]
pub struct PushInput {
    pub kind: String,
    pub title: String,
    pub body: String,
    pub url: String,
    pub upload_id: String,
    pub all_devices: bool,
    pub device_ids: Vec<String>,
}

#[derive(Serialize)]
pub struct FileJson {
    pub id: String,
    pub name: String,
    pub media_type: String,
    pub size: i64,
    pub sha256: String,
    pub expires_at: String,
    pub expired: bool,
    pub content_url: String,
}

#[derive(Serialize)]
struct SenderJson {
    kind: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    device_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    device_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    name: String,
}

#[derive(Serialize)]
struct RecipientJson {
    device_id: String,
    device_name: String,
    state: String,
    attempts: i64,
    sent_at: Option<String>,
    fetched_at: Option<String>,
    last_error: Option<String>,
}

#[derive(Serialize)]
pub struct PushJson {
    id: String,
    #[serde(rename = "type")]
    kind: String,
    title: String,
    body: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    url: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    file: Option<FileJson>,
    created_at: String,
    sender: SenderJson,
    recipients: Vec<RecipientJson>,
}

#[derive(Serialize)]
struct EventJson {
    seq: i64,
    #[serde(rename = "type")]
    kind: String,
    push: PushJson,
}

pub fn attachment_url(id: &str) -> String {
    format!("/api/v1/attachments/{id}/content")
}

pub fn to_file_json(f: &Attachment) -> FileJson {
    FileJson {
        id: f.id.clone(),
        name: f.name.clone(),
        media_type: f.media_type.clone(),
        size: f.size,
        sha256: f.sha256.clone(),
        expires_at: goenc::rfc3339(f.expires_at),
        expired: f.expired,
        content_url: attachment_url(&f.id),
    }
}

fn opt_time(t: i64) -> Option<String> {
    (t != 0).then(|| goenc::rfc3339(t))
}

pub fn to_push_json(p: &Push) -> PushJson {
    let sender = if p.sender_kind == "automation" {
        SenderJson {
            kind: p.sender_kind.clone(),
            device_id: String::new(),
            device_name: String::new(),
            name: p.sender_name.clone(),
        }
    } else {
        SenderJson {
            kind: p.sender_kind.clone(),
            device_id: p.sender_device_id.clone(),
            device_name: p.sender_name.clone(),
            name: String::new(),
        }
    };
    PushJson {
        id: p.id.clone(),
        kind: p.kind.clone(),
        title: p.title.clone(),
        body: p.body.clone(),
        url: p.url.clone(),
        file: p.file.as_ref().map(to_file_json),
        created_at: goenc::rfc3339(p.created_at),
        sender,
        recipients: p
            .recipients
            .iter()
            .map(|r| RecipientJson {
                device_id: r.device_id.clone(),
                device_name: r.device_name.clone(),
                state: r.state.clone(),
                attempts: r.attempts,
                sent_at: opt_time(r.sent_at),
                fetched_at: opt_time(r.fetched_at),
                last_error: (!r.last_error.is_empty()).then(|| r.last_error.clone()),
            })
            .collect(),
    }
}

/// Go's `newPushID`: 16 random bytes, unpadded URL-safe base64.
pub fn new_push_id() -> String {
    use base64::Engine;
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(goenc::random_bytes(16))
}

/// `unicode.IsControl(r) || unicode.Is(unicode.Cf, r)`.
pub fn is_control_or_format(c: char) -> bool {
    (c as u32) < 0x20 || (0x7f..=0x9f).contains(&(c as u32)) || is_cf(c)
}

/// Unicode category Cf (format characters).
pub fn is_cf(c: char) -> bool {
    matches!(c as u32,
        0x00AD | 0x0600..=0x0605 | 0x061C | 0x06DD | 0x070F | 0x0890..=0x0891 | 0x08E2
        | 0x180E | 0x200B..=0x200F | 0x202A..=0x202E | 0x2060..=0x2064 | 0x2066..=0x206F
        | 0xFEFF | 0xFFF9..=0xFFFB | 0x110BD | 0x110CD | 0x13430..=0x1343F | 0x1BCA0..=0x1BCA3
        | 0x1D173..=0x1D17A | 0xE0001 | 0xE0020..=0xE007F)
}

/// Go's `cleanDeviceName`.
pub fn clean_device_name(name: &str) -> (String, bool) {
    let mapped: String = name
        .chars()
        .map(|c| if is_control_or_format(c) { ' ' } else { c })
        .collect();
    let name = go_fields(&mapped).join(" ");
    let n = name.chars().count();
    (name.clone(), (1..=64).contains(&n))
}

pub fn valid_upload_id(id: &str) -> bool {
    id.len() == 22
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}

/// Go's `normalizeLinkURL`.
fn normalize_link_url(raw: &str) -> Result<String, &'static str> {
    let raw = go_trim_space(raw);
    if raw.is_empty() {
        return Err("Enter a link to send.");
    }
    if raw.len() > MAX_LINK_URL_LEN {
        return Err("The link can be at most 2048 characters.");
    }
    if raw
        .chars()
        .any(|c| goenc::is_go_space(c) || is_control_or_format(c))
    {
        return Err("The link cannot contain spaces or control characters.");
    }
    let not_abs = "Enter a full link starting with https:// or http://.";
    let u = GoUrl::parse(raw).map_err(|_| not_abs)?;
    if (u.scheme != "http" && u.scheme != "https")
        || !u.opaque.is_empty()
        || u.hostname().is_empty()
    {
        return Err(not_abs);
    }
    if u.user.is_some() {
        return Err("The link cannot contain a username or password.");
    }
    let out = u.string();
    if out.len() > MAX_LINK_URL_LEN {
        return Err("The link can be at most 2048 characters.");
    }
    Ok(out)
}

/// Go's `normalizePush`.
pub fn normalize_push(mut p: PushInput) -> Result<PushInput, String> {
    if p.kind != "note" && p.kind != "link" && p.kind != "file" {
        return Err("The type must be \"note\", \"link\", or \"file\".".into());
    }
    if p.kind == "file" {
        if !valid_upload_id(&p.upload_id) {
            return Err("Choose a file to send.".into());
        }
    } else if !p.upload_id.is_empty() {
        return Err("Only a file push can have an upload.".into());
    }
    if p.kind == "link" {
        p.url = normalize_link_url(&p.url)?;
    } else if !p.url.is_empty() {
        return Err("Only a link can have a URL; send it as a link instead.".into());
    }
    let mapped: String = p
        .title
        .chars()
        .map(|c| if is_control_or_format(c) { ' ' } else { c })
        .collect();
    p.title = go_fields(&mapped).join(" ");
    if p.title.chars().count() > MAX_TITLE {
        return Err("The title can be at most 200 characters.".into());
    }
    p.body = p.body.replace("\r\n", "\n").replace('\r', "\n");
    p.body = p
        .body
        .chars()
        .filter(|&c| {
            c == '\n' || c == '\t' || !((c as u32) < 0x20 || (0x7f..=0x9f).contains(&(c as u32)))
        })
        .collect();
    if go_trim_space(&p.body).is_empty() {
        if p.kind == "note" {
            return Err("Write a note to send.".into());
        }
        p.body = String::new();
    }
    if p.body.chars().count() > MAX_BODY {
        return Err("The note can be at most 10000 characters.".into());
    }
    if p.all_devices == !p.device_ids.is_empty() {
        return Err("Choose all devices or a list of device IDs.".into());
    }
    p.device_ids.sort();
    p.device_ids.dedup();
    if p.device_ids.len() > MAX_RECIPIENTS {
        return Err("A note can be addressed to at most 64 devices.".into());
    }
    Ok(p)
}

pub fn valid_idempotency_key(key: &str) -> bool {
    !key.is_empty() && key.len() <= 128 && key.bytes().all(|b| (0x21..=0x7e).contains(&b))
}

/// Go's `pushHash`: SHA-256 of the input as Go marshals its struct.
fn push_hash(p: &PushInput) -> Vec<u8> {
    #[derive(Serialize)]
    struct H<'a> {
        #[serde(rename = "Type")]
        kind: &'a str,
        #[serde(rename = "Title")]
        title: &'a str,
        #[serde(rename = "Body")]
        body: &'a str,
        #[serde(rename = "All")]
        all: bool,
        #[serde(rename = "Devices")]
        devices: Option<&'a Vec<String>>,
        #[serde(rename = "URL", skip_serializing_if = "str::is_empty")]
        url: &'a str,
        #[serde(rename = "Upload", skip_serializing_if = "str::is_empty")]
        upload: &'a str,
    }
    let h = H {
        kind: &p.kind,
        title: &p.title,
        body: &p.body,
        all: p.all_devices,
        // A nil slice marshals as null; the decoder leaves it nil unless sent.
        devices: (!p.device_ids.is_empty()).then_some(&p.device_ids),
        url: &p.url,
        upload: &p.upload_id,
    };
    let mut b = goenc::json_line(&h);
    b.pop();
    goenc::sha256(&b)
}

pub fn record_event(
    db: &Connection,
    user_id: &str,
    kind: &str,
    push_id: &str,
    now: i64,
) -> rusqlite::Result<()> {
    db.execute(
        "INSERT INTO events (user_id, type, push_id, created_at) VALUES (?, ?, ?, ?)",
        params![user_id, kind, push_id, now],
    )?;
    Ok(())
}

pub fn scan_strings(db: &Connection, sql: &str, args: &[Value]) -> rusqlite::Result<Vec<String>> {
    let mut st = db.prepare(sql)?;
    let rows = st.query_map(params_from_iter(args.iter()), |r| r.get::<_, String>(0))?;
    rows.collect()
}

/// Go's `cancelDeliveries`.
pub fn cancel_deliveries(
    db: &Connection,
    user_id: &str,
    device_id: &str,
    now: i64,
) -> rusqlite::Result<bool> {
    let ids = scan_strings(
        db,
        "UPDATE push_recipients SET state = 'cancelled', next_attempt_at = NULL
		WHERE device_id = ? AND state = 'pending' RETURNING push_id",
        &[device_id.to_string().into()],
    )?;
    for id in &ids {
        record_event(db, user_id, "push.updated", id, now)?;
    }
    Ok(!ids.is_empty())
}

/// Go's `visibleTo`.
pub fn visible_to(p: &Principal) -> (String, Vec<Value>) {
    match &p.device {
        None => ("p.user_id = ?".into(), vec![p.user.id.clone().into()]),
        Some(d) => (
            "p.user_id = ? AND (p.sender_device_id = ? OR EXISTS (
		SELECT 1 FROM push_recipients v WHERE v.push_id = p.id AND v.device_id = ?))"
                .into(),
            vec![
                p.user.id.clone().into(),
                d.id.clone().into(),
                d.id.clone().into(),
            ],
        ),
    }
}

/// Go's `queryPushes`: newest first, with recipients.
///
/// With `titles` off, every title reads as empty; the stored titles stay.
pub fn query_pushes(
    db: &Connection,
    titles: bool,
    cond: &str,
    limit: i64,
    mut args: Vec<Value>,
) -> rusqlite::Result<Vec<Push>> {
    let sql = format!(
        "SELECT p.seq, p.id, p.type, p.title, p.body, coalesce(p.url, ''), p.sender_kind,
		coalesce(p.sender_device_id, ''), coalesce(p.sender_name, d.name, ''), p.created_at,
		coalesce(u.id, ''), coalesce(u.file_name, ''), coalesce(u.media_type, ''), coalesce(u.size, 0),
		coalesce(u.sha256, ''), coalesce(u.state, ''), coalesce(u.expires_at, 0)
		FROM pushes p LEFT JOIN devices d ON d.id = p.sender_device_id LEFT JOIN uploads u ON u.id = p.attachment_id
		WHERE p.deleted_at IS NULL AND {cond} ORDER BY p.seq DESC LIMIT ?"
    );
    args.push(limit.into());
    let mut st = db.prepare(&sql)?;
    let mut pushes: Vec<Push> = st
        .query_map(params_from_iter(args.iter()), |r| {
            let file_id: String = r.get(10)?;
            let file = (!file_id.is_empty()).then(|| -> rusqlite::Result<Attachment> {
                Ok(Attachment {
                    id: file_id.clone(),
                    name: r.get(11)?,
                    media_type: r.get(12)?,
                    size: r.get(13)?,
                    sha256: r.get(14)?,
                    expired: r.get::<_, String>(15)? == "expired",
                    expires_at: r.get(16)?,
                })
            });
            Ok(Push {
                seq: r.get(0)?,
                id: r.get(1)?,
                kind: r.get(2)?,
                title: if titles { r.get(3)? } else { String::new() },
                body: r.get(4)?,
                url: r.get(5)?,
                sender_kind: r.get(6)?,
                sender_device_id: r.get(7)?,
                sender_name: r.get(8)?,
                created_at: r.get(9)?,
                file: file.transpose()?,
                recipients: Vec::new(),
            })
        })?
        .collect::<rusqlite::Result<_>>()?;
    if pushes.is_empty() {
        return Ok(pushes);
    }
    let index: HashMap<String, usize> = pushes
        .iter()
        .enumerate()
        .map(|(i, p)| (p.id.clone(), i))
        .collect();
    let ids: Vec<Value> = pushes.iter().map(|p| p.id.clone().into()).collect();
    let sql = format!(
        "SELECT r.push_id, r.device_id, d.name, r.state, r.attempts, coalesce(r.last_error, ''),
		coalesce(r.sent_at, 0), coalesce(r.fetched_at, 0)
		FROM push_recipients r JOIN devices d ON d.id = r.device_id
		WHERE r.push_id IN (?{}) ORDER BY d.name, d.id",
        ", ?".repeat(ids.len() - 1)
    );
    let mut st = db.prepare(&sql)?;
    let rows = st.query_map(params_from_iter(ids.iter()), |r| {
        Ok((
            r.get::<_, String>(0)?,
            Recipient {
                device_id: r.get(1)?,
                device_name: r.get(2)?,
                state: r.get(3)?,
                attempts: r.get(4)?,
                last_error: r.get(5)?,
                sent_at: r.get(6)?,
                fetched_at: r.get(7)?,
            },
        ))
    })?;
    for row in rows {
        let (push_id, rec) = row?;
        if let Some(&i) = index.get(&push_id) {
            pushes[i].recipients.push(rec);
        }
    }
    Ok(pushes)
}

fn get_push_tx(db: &Connection, titles: bool, p: &Principal, id: &str) -> Result<Push, Bad> {
    let (cond, mut args) = visible_to(p);
    args.push(id.to_string().into());
    query_pushes(db, titles, &format!("{cond} AND p.id = ?"), 1, args)?
        .into_iter()
        .next()
        .ok_or(Bad::NotFound)
}

fn last_event_seq(db: &Connection) -> rusqlite::Result<i64> {
    db.query_row(
        "SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name = 'events'), 0)",
        [],
        |r| r.get(0),
    )
}

/// Go's `pushFilter`.
#[derive(Default, Clone)]
pub struct PushFilter {
    pub kind: String,
    pub device_id: String,
}

impl PushFilter {
    fn cond(&self) -> (String, Vec<Value>) {
        match self.kind.as_str() {
            "web" | "automation" => (
                " AND p.sender_kind = ?".into(),
                vec![self.kind.clone().into()],
            ),
            "device" => (
                " AND (p.sender_device_id = ? OR EXISTS (
			SELECT 1 FROM push_recipients f WHERE f.push_id = p.id AND f.device_id = ?))"
                    .into(),
                vec![self.device_id.clone().into(), self.device_id.clone().into()],
            ),
            _ => (String::new(), Vec::new()),
        }
    }
}

/// Events with their sequence and type, the next cursor, and whether more wait.
type EventPage = (Vec<(i64, String, Push)>, i64, bool);

pub struct Selection {
    pub id: String,
    pub until: i64,
}

/// Go's `liveWriteTimeout`: how long one write to a live stream may take.
const LIVE_WRITE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);

impl App {
    /// Go's `createPush`.
    pub fn create_push(
        &self,
        p: &Principal,
        key: &str,
        input: &PushInput,
    ) -> Result<(Push, bool), Bad> {
        let untitled;
        let input = if self.cfg.push_titles || input.title.is_empty() {
            input
        } else {
            untitled = PushInput {
                title: String::new(),
                ..input.clone()
            };
            &untitled
        };
        let hash = push_hash(input);
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let existing: Option<(Vec<u8>, String)> = tx
            .query_row(
                "SELECT request_hash, push_id FROM idempotency_keys
		WHERE user_id = ? AND operation = ? AND key = ?",
                params![p.user.id, OP_CREATE_PUSH, key],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        if let Some((stored, existing)) = existing {
            if stored != hash {
                return Err(Bad::IdempotencyReuse);
            }
            return Ok((get_push_tx(&tx, self.cfg.push_titles, p, &existing)?, true));
        }
        let mut targets: Vec<(String, bool)> = Vec::new();
        if input.all_devices {
            let sender = p.device.as_ref().map_or("", |d| d.id.as_str());
            let mut st = tx.prepare(
                "SELECT id, push_endpoint IS NOT NULL FROM devices
			WHERE user_id = ? AND revoked_at IS NULL AND id != ? ORDER BY id",
            )?;
            targets = st
                .query_map(params![p.user.id, sender], |r| Ok((r.get(0)?, r.get(1)?)))?
                .collect::<rusqlite::Result<_>>()?;
        } else {
            for id in &input.device_ids {
                let e: Option<bool> = tx
                    .query_row(
                        "SELECT push_endpoint IS NOT NULL FROM devices
				WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
                        params![id, p.user.id],
                        |r| r.get(0),
                    )
                    .optional()?;
                match e {
                    None => return Err(Bad::InvalidRecipient),
                    Some(e) => targets.push((id.clone(), e)),
                }
            }
        }
        let id = new_push_id();
        let (kind, sender, sender_name): (&str, Option<String>, Option<String>) =
            match (&p.device, &p.automation) {
                (Some(d), _) => ("device", Some(d.id.clone()), None),
                (None, Some(t)) => ("automation", None, Some(t.name.clone())),
                _ => ("web", None, None),
            };
        let link = (input.kind == "link").then(|| input.url.clone());
        let mut attachment = None;
        if input.kind == "file" {
            let n = tx.execute(
                "UPDATE uploads SET state = 'attached', expires_at = ?
			WHERE id = ? AND user_id = ? AND uploader = ? AND state = 'complete' AND expires_at > ?",
                params![
                    now + self.cfg.upload_retention_secs,
                    input.upload_id,
                    p.user.id,
                    uploader_id(p),
                    now
                ],
            )?;
            if n != 1 {
                return Err(Bad::UploadNotReady);
            }
            attachment = Some(input.upload_id.clone());
        }
        tx.execute(
            "INSERT INTO pushes (id, user_id, sender_kind, sender_device_id, sender_name, type, title, body, url, attachment_id, created_at)
		VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            params![id, p.user.id, kind, sender, sender_name, input.kind, input.title, input.body, link, attachment, now],
        )?;
        let mut queued = false;
        for (device, endpoint) in &targets {
            let (state, next) = if *endpoint {
                queued = true;
                ("pending", Some(now))
            } else {
                ("no_endpoint", None)
            };
            tx.execute(
                "INSERT INTO push_recipients (push_id, device_id, state, next_attempt_at)
			VALUES (?, ?, ?, ?)",
                params![id, device, state, next],
            )?;
        }
        record_event(&tx, &p.user.id, "push.created", &id, now)?;
        tx.execute(
            "INSERT INTO idempotency_keys (user_id, operation, key, request_hash, push_id, created_at)
		VALUES (?, ?, ?, ?, ?, ?)",
            params![p.user.id, OP_CREATE_PUSH, key, hash, id, now],
        )?;
        let push = get_push_tx(&tx, self.cfg.push_titles, p, &id)?;
        tx.commit()?;
        drop(db);
        self.live.notify(&p.user.id);
        if queued {
            self.wake_outbox();
        }
        Ok((push, false))
    }

    /// Go's `getPush`: a recipient's first fetch records `fetched_at`.
    fn get_push(&self, p: &Principal, id: &str) -> Result<Push, Bad> {
        let Some(device) = &p.device else {
            return get_push_tx(&self.db(), self.cfg.push_titles, p, id);
        };
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let push = get_push_tx(&tx, self.cfg.push_titles, p, id)?;
        let n = tx.execute(
            "UPDATE push_recipients SET fetched_at = ?
		WHERE push_id = ? AND device_id = ? AND fetched_at IS NULL",
            params![now, id, device.id],
        )?;
        if n == 0 {
            return Ok(push);
        }
        record_event(&tx, &p.user.id, "push.updated", id, now)?;
        let push = get_push_tx(&tx, self.cfg.push_titles, p, id)?;
        tx.commit()?;
        drop(db);
        self.live.notify(&p.user.id);
        Ok(push)
    }

    /// Go's `listPushes`.
    pub fn list_pushes(
        &self,
        p: &Principal,
        before: &str,
        limit: i64,
        f: &PushFilter,
    ) -> Result<(Vec<Push>, i64, bool), Bad> {
        let mut db = self.read_db();
        let tx = db.transaction()?;
        let (mut cond, mut args) = visible_to(p);
        let (extra, extra_args) = f.cond();
        cond.push_str(&extra);
        args.extend(extra_args);
        if !before.is_empty() {
            let seq: Option<i64> = tx
                .query_row(
                    "SELECT seq FROM pushes WHERE id = ? AND user_id = ?",
                    params![before, p.user.id],
                    |r| r.get(0),
                )
                .optional()?;
            let seq = seq.ok_or(Bad::NotFound)?;
            cond.push_str(" AND p.seq < ?");
            args.push(seq.into());
        }
        let mut pushes = query_pushes(&tx, self.cfg.push_titles, &cond, limit + 1, args)?;
        let cursor = last_event_seq(&tx)?;
        let more = pushes.len() as i64 > limit;
        pushes.truncate(limit as usize);
        tx.commit()?;
        Ok((pushes, cursor, more))
    }

    /// Go's `eventsSince`.
    fn events_since(&self, p: &Principal, cursor: i64, limit: i64) -> Result<EventPage, Bad> {
        let mut db = self.read_db();
        let tx = db.transaction()?;
        let value: Option<String> = tx
            .query_row(
                "SELECT value FROM settings WHERE key = ?",
                ["events_pruned_through"],
                |r| r.get(0),
            )
            .optional()?;
        let pruned = match value {
            Some(v) => v.parse::<i64>().map_err(|e| Bad::Other(e.to_string()))?,
            None => 0,
        };
        let last = last_event_seq(&tx)?;
        if cursor < pruned || cursor > last {
            return Err(Bad::CursorExpired);
        }
        let (cond, args) = visible_to(p);
        let mut all: Vec<Value> = vec![cursor.into(), p.user.id.clone().into()];
        all.extend(args);
        all.push((limit + 1).into());
        let sql = format!(
            "SELECT e.seq, e.type, e.push_id, p.created_at FROM events e JOIN pushes p ON p.id = e.push_id
		WHERE e.seq > ? AND e.user_id = ? AND {cond} ORDER BY e.seq LIMIT ?"
        );
        let mut events: Vec<(i64, String, Push)> = {
            let mut st = tx.prepare(&sql)?;
            st.query_map(params_from_iter(all.iter()), |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    Push {
                        id: r.get(2)?,
                        created_at: r.get(3)?,
                        kind: "note".into(),
                        sender_kind: "web".into(),
                        ..Default::default()
                    },
                ))
            })?
            .collect::<rusqlite::Result<_>>()?
        };
        let more = events.len() as i64 > limit;
        let mut next = last;
        if more {
            events.truncate(limit as usize);
            next = events.last().map_or(last, |e| e.0);
        }
        let mut ids: Vec<Value> = Vec::new();
        let mut seen = HashSet::new();
        for e in &events {
            if seen.insert(e.2.id.clone()) {
                ids.push(e.2.id.clone().into());
            }
        }
        if !ids.is_empty() {
            let n = ids.len() as i64;
            let cond = format!("p.id IN (?{})", ", ?".repeat(ids.len() - 1));
            let pushes = query_pushes(&tx, self.cfg.push_titles, &cond, n, ids)?;
            let by_id: HashMap<String, Push> =
                pushes.into_iter().map(|p| (p.id.clone(), p)).collect();
            for e in &mut events {
                match by_id.get(&e.2.id) {
                    Some(push) => e.2 = push.clone(),
                    None => e.1 = "push.deleted".into(),
                }
            }
        }
        tx.commit()?;
        Ok((events, next, more))
    }

    /// Go's `deletePushes`.
    pub fn delete_pushes(&self, p: &Principal, sel: &Selection) -> Result<usize, Bad> {
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let (mut cond, mut args) = visible_to(p);
        if !sel.id.is_empty() {
            cond.push_str(" AND p.id = ?");
            args.push(sel.id.clone().into());
        } else {
            cond.push_str(" AND p.created_at <= ?");
            args.push(sel.until.into());
        }
        let rows: Vec<(String, String, bool)> = {
            let mut st = tx.prepare(&format!(
                "SELECT p.id, coalesce(p.attachment_id, ''), p.deleted_at IS NOT NULL
		FROM pushes p WHERE {cond}"
            ))?;
            st.query_map(params_from_iter(args.iter()), |r| {
                Ok((r.get(0)?, r.get(1)?, r.get(2)?))
            })?
            .collect::<rusqlite::Result<_>>()?
        };
        if !sel.id.is_empty() && rows.is_empty() {
            return Err(Bad::NotFound);
        }
        let mut ids = Vec::new();
        let mut uploads = Vec::new();
        for (id, upload, deleted) in rows {
            if deleted {
                continue;
            }
            if !upload.is_empty() {
                uploads.push(upload);
            }
            ids.push(id);
        }
        for id in &ids {
            tx.execute(
                "UPDATE pushes SET deleted_at = ?, type = 'note', title = '', body = '', url = NULL, attachment_id = NULL
				WHERE id = ?",
                params![now, id],
            )?;
            tx.execute(
                "UPDATE push_recipients SET state = ?, next_attempt_at = NULL
				WHERE push_id = ? AND state = 'pending'",
                params!["cancelled", id],
            )?;
            tx.execute("DELETE FROM idempotency_keys WHERE push_id = ?", [id])?;
            record_event(&tx, &p.user.id, "push.deleted", id, now)?;
        }
        for id in &uploads {
            tx.execute("DELETE FROM uploads WHERE id = ?", [id])?;
        }
        tx.commit()?;
        drop(db);
        for id in &uploads {
            let _ = std::fs::remove_file(self.attachment_path(id));
        }
        if !ids.is_empty() {
            self.live.notify(&p.user.id);
        }
        Ok(ids.len())
    }

    pub fn attachment_path(&self, id: &str) -> std::path::PathBuf {
        self.cfg.data_dir.join("attachments").join(id)
    }

    fn rate_limited_send(&self, resp: &mut Resp, user_id: &str) -> bool {
        if self.send_limit.allow(user_id, goenc::now_nanos()) {
            return false;
        }
        resp.set("retry-after", "2");
        true
    }

    /// `POST /api/v1/pushes`.
    pub(super) async fn api_create_push(&self, mut r: Req) -> Response {
        let p = match self.authenticate_sender(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let key = r.header("idempotency-key").to_string();
        if !valid_idempotency_key(&key) {
            return Resp::new().error(
                400,
                "IDEMPOTENCY_KEY_REQUIRED",
                "Send an Idempotency-Key header of 1-128 visible ASCII characters",
            );
        }
        let body = r.body_bytes(MAX_NOTE_REQUEST_BYTES).await;
        let parsed = body.ok().and_then(|b| {
            let o = gojson::decode_object(&b).ok()?;
            Some(PushInput {
                kind: o.str("type").ok()?,
                title: o.str("title").ok()?,
                body: o.str("body").ok()?,
                url: o.str("url").ok()?,
                upload_id: o.str("upload_id").ok()?,
                device_ids: o.strings("device_ids").ok()?,
                all_devices: o.bool("all_devices").ok()?,
            })
        });
        let Some(input) = parsed else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send a JSON object with type, title, body, url or upload_id, and recipients",
            );
        };
        let input = match normalize_push(input) {
            Ok(i) => i,
            Err(problem) => return Resp::new().error(400, "INVALID_REQUEST", &problem),
        };
        let mut resp = Resp::new();
        if self.rate_limited_send(&mut resp, &p.user.id) {
            return resp.error(429, "RATE_LIMITED", "Too many notes; wait and try again");
        }
        match self.create_push(&p, &key, &input) {
            Err(Bad::InvalidRecipient) => Resp::new().error(
                400,
                "INVALID_RECIPIENT",
                "Every recipient must be an active device of your account",
            ),
            Err(Bad::IdempotencyReuse) => Resp::new().error(
                422,
                "IDEMPOTENCY_KEY_REUSED",
                "This Idempotency-Key was already used for a different note",
            ),
            Err(Bad::UploadNotReady) => Resp::new().error(
                409,
                "UPLOAD_NOT_READY",
                "The upload must be your own, completed, and not yet sent or expired",
            ),
            Err(e) => Resp::new().server_error("create push", e),
            Ok((push, replayed)) => {
                let mut resp = Resp::new();
                resp.set("location", &format!("/api/v1/pushes/{}", push.id));
                if replayed {
                    resp.set("idempotent-replayed", "true");
                    return resp.json(200, &to_push_json(&push));
                }
                httpx::log(
                    "INFO",
                    "push sent",
                    &[
                        ("user", &p.user.username),
                        ("push", &push.id),
                        ("type", &push.kind),
                        ("recipients", &push.recipients.len().to_string()),
                    ],
                );
                resp.json(201, &to_push_json(&push))
            }
        }
    }

    /// `GET /api/v1/pushes`.
    pub(super) fn api_list_pushes(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let mut limit = DEFAULT_PAGE;
        let v = r.query("limit");
        if !v.is_empty() {
            match crate::net::go_atoi(&v) {
                Some(n) if (1..=MAX_PAGE).contains(&n) => limit = n,
                _ => {
                    return Resp::new().error(
                        400,
                        "INVALID_REQUEST",
                        "limit must be between 1 and 100",
                    );
                }
            }
        }
        match self.list_pushes(&p, &r.query("before"), limit, &PushFilter::default()) {
            Err(Bad::NotFound) => Resp::new().error(
                400,
                "INVALID_REQUEST",
                "before must be the ID of one of your pushes",
            ),
            Err(e) => Resp::new().server_error("list pushes", e),
            Ok((pushes, cursor, more)) => {
                #[derive(Serialize)]
                struct Out {
                    cursor: i64,
                    has_more: bool,
                    pushes: Vec<PushJson>,
                }
                Resp::new().json(
                    200,
                    &Out {
                        cursor,
                        has_more: more,
                        pushes: pushes.iter().map(to_push_json).collect(),
                    },
                )
            }
        }
    }

    /// `GET /api/v1/pushes/{id}`.
    pub(super) fn api_get_push(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        match self.get_push(&p, &r.param("id")) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Push not found"),
            Err(e) => Resp::new().server_error("get push", e),
            Ok(push) => Resp::new().json(200, &to_push_json(&push)),
        }
    }

    /// `GET /api/v1/devices/{id}/waiting`.
    pub(super) fn api_waiting(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let Some(d) = p.device.as_ref().filter(|d| d.id == r.param("id")) else {
            return Resp::new().error(
                403,
                "FORBIDDEN",
                "Only the device itself can ask what waits for it",
            );
        };
        let n: Result<i64, _> = self.read_db().query_row(
            "SELECT COUNT(*) FROM push_recipients r JOIN pushes p ON p.id = r.push_id
		WHERE r.device_id = ? AND p.user_id = ? AND r.fetched_at IS NULL AND r.state != ?",
            params![d.id, p.user.id, "cancelled"],
            |r| r.get(0),
        );
        match n {
            Err(e) => Resp::new().server_error("count waiting pushes", e),
            Ok(n) => Resp::new().json(200, &serde_json::json!({"pushes": n})),
        }
    }

    /// `GET /api/v1/events`.
    pub(super) fn api_events(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let cursor = match parse_int64(&r.query("cursor")) {
            Some(c) if c >= 0 => c,
            _ => {
                return Resp::new().error(
                    400,
                    "INVALID_REQUEST",
                    "cursor must be the cursor from a push list or event page",
                );
            }
        };
        match self.events_since(&p, cursor, MAX_PAGE) {
            Err(Bad::CursorExpired) => Resp::new().error(
                410,
                "CURSOR_EXPIRED",
                "The cursor expired; reload the push list",
            ),
            Err(e) => Resp::new().server_error("list events", e),
            Ok((events, next, more)) => {
                #[derive(Serialize)]
                struct Out {
                    cursor: i64,
                    events: Vec<EventJson>,
                    has_more: bool,
                }
                let events = events
                    .iter()
                    .map(|(seq, kind, push)| EventJson {
                        seq: *seq,
                        kind: kind.clone(),
                        push: to_push_json(push),
                    })
                    .collect();
                Resp::new().json(
                    200,
                    &Out {
                        cursor: next,
                        events,
                        has_more: more,
                    },
                )
            }
        }
    }

    /// `GET /api/v1/live`: change hints as server-sent events.
    pub(super) fn api_live(self: &Arc<Self>, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let mut device_id = String::new();
        let mut session_hash = String::new();
        let mut token = String::new();
        if let Some(d) = &p.device {
            device_id = d.id.clone();
            token = bearer_token(r).unwrap_or_default();
        } else if let Some(c) = r.cookie(&self.cookie_name) {
            session_hash = goenc::hex(&hash_secret(&c));
            token = c;
        }
        let Some(sub) = self.live.subscribe(&p.user.id, &device_id, &session_hash) else {
            let mut resp = Resp::new();
            resp.set("retry-after", "30");
            return resp.error(
                429,
                "TOO_MANY_STREAMS",
                "Too many open live connections; close one and try again",
            );
        };
        // The server read timeout would otherwise end the stream.
        if let Some(c) = &r.conn {
            c.set_read_deadline(None);
        }
        let (tx, rx) = tokio::sync::mpsc::channel::<Result<String, std::io::Error>>(4);
        let app = self.clone();
        let is_device = p.device.is_some();
        tokio::spawn(async move {
            let send = |s: &'static str| {
                let tx = tx.clone();
                async move {
                    tokio::time::timeout(LIVE_WRITE_TIMEOUT, tx.send(Ok(s.to_string())))
                        .await
                        .is_ok_and(|r| r.is_ok())
                }
            };
            if send("retry: 5000\n: connected\n\n").await {
                let mut ping = tokio::time::interval(std::time::Duration::from_secs(25));
                ping.tick().await;
                loop {
                    tokio::select! {
                        () = tx.closed() => break,
                        () = sub.closed() => break,
                        () = sub.hint.notified() => {
                            if !send("event: changed\ndata: {}\n\n").await {
                                break;
                            }
                        }
                        _ = ping.tick() => {
                            let valid = if is_device {
                                matches!(app.device_for_token(&token), Ok(Some(_)))
                            } else {
                                matches!(app.user_for_token(&token), Ok(Some(_)))
                            };
                            if !valid || !send(": ping\n\n").await {
                                break;
                            }
                        }
                    }
                }
            }
            app.live.unsubscribe(&sub);
        });
        let stream =
            futures_util::stream::unfold(
                rx,
                |mut rx| async move { rx.recv().await.map(|v| (v, rx)) },
            );
        let mut resp = Resp::new();
        resp.set("content-type", "text/event-stream");
        resp.set("x-accel-buffering", "no");
        super::serve::rolling_write(
            resp.finish(200, Body::from_stream(stream)),
            r.conn.clone(),
            LIVE_WRITE_TIMEOUT,
        )
    }

    /// `DELETE /api/v1/pushes/{id}`.
    pub(super) fn api_delete_push(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        match self.delete_pushes(
            &p,
            &Selection {
                id: r.param("id"),
                until: 0,
            },
        ) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Push not found"),
            Err(e) => Resp::new().server_error("delete push", e),
            Ok(_) => Resp::new().status(204),
        }
    }

    /// `DELETE /api/v1/pushes`.
    pub(super) fn api_delete_pushes(&self, r: &Req) -> Response {
        let p = match self.authenticate_api(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let Some(until) = parse_rfc3339(&r.query("until")) else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "until must be an RFC 3339 time, such as the newest push's created_at",
            );
        };
        match self.delete_pushes(
            &p,
            &Selection {
                id: String::new(),
                until,
            },
        ) {
            Err(e) => Resp::new().server_error("delete pushes", e),
            Ok(n) => Resp::new().json(200, &serde_json::json!({"deleted": n})),
        }
    }

    /// `POST /inbox/{id}/delete`.
    pub(super) async fn page_delete_push(&self, mut r: Req) -> Response {
        let user = match self.web_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let form = r.form_lenient(10 << 20).await;
        let p = Principal {
            user: user.clone(),
            device: None,
            automation: None,
        };
        if let Err(e) = self.delete_pushes(
            &p,
            &Selection {
                id: r.param("id"),
                until: 0,
            },
        ) && !matches!(e, Bad::NotFound)
        {
            return Resp::new().server_error("delete push", e);
        }
        httpx::log("INFO", "push deleted", &[("user", &user.username)]);
        let mut q: Vec<(&str, String)> = Vec::new();
        for key in ["show", "q"] {
            let v = form.post(key);
            if !v.is_empty() {
                q.push((key, v));
            }
        }
        let back = if q.is_empty() {
            "/inbox".to_string()
        } else {
            let pairs: Vec<(&str, &str)> = q.iter().map(|(k, v)| (*k, v.as_str())).collect();
            format!("/inbox?{}", encode_values(&pairs))
        };
        Resp::new().redirect(&r.method, &back, 303)
    }

    /// `POST /inbox/clear`.
    pub(super) async fn page_clear_pushes(&self, mut r: Req) -> Response {
        let user = match self.web_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let form = r.form_lenient(10 << 20).await;
        let secs = match parse_int64(&form.post("until")) {
            Some(s) if s > 0 => s,
            _ => return Resp::new().redirect(&r.method, "/inbox", 303),
        };
        let p = Principal {
            user: user.clone(),
            device: None,
            automation: None,
        };
        match self.delete_pushes(
            &p,
            &Selection {
                id: String::new(),
                until: secs,
            },
        ) {
            Err(e) => Resp::new().server_error("clear pushes", e),
            Ok(n) => {
                httpx::log(
                    "INFO",
                    "pushes cleared",
                    &[("user", &user.username), ("count", &n.to_string())],
                );
                Resp::new().redirect(&r.method, "/inbox", 303)
            }
        }
    }

    /// Go's `renderInbox`.
    pub fn render_inbox(&self, r: &Req, status: u16, user: &User, page: InboxPage) -> Response {
        self.render_inbox_onto(Resp::new(), r, status, user, page)
    }

    /// `renderInbox` onto headers already set, such as Retry-After.
    pub fn render_inbox_onto(
        &self,
        mut resp: Resp,
        r: &Req,
        status: u16,
        user: &User,
        mut page: InboxPage,
    ) -> Response {
        if page.query.is_empty() {
            page.query = r.query("q");
        }
        let devices = match self.list_devices(&user.id) {
            Ok(d) => d,
            Err(e) => return resp.server_error("list devices", e),
        };
        let mut filters = vec![
            obj([("Value", "".into()), ("Label", "All pushes".into())]),
            obj([
                ("Value", "web".into()),
                ("Label", "From the website".into()),
            ]),
            obj([
                ("Value", "automation".into()),
                ("Label", "From automations".into()),
            ]),
        ];
        let mut colors: HashMap<String, String> = HashMap::new();
        let mut filter = PushFilter::default();
        let mut device_views = Vec::new();
        for d in &devices {
            colors.insert(d.id.clone(), d.color.clone());
            device_views.push(obj([
                ("ID", d.id.clone().into()),
                ("Name", d.name.clone().into()),
                ("PushRegistered", d.push_registered.into()),
            ]));
            filters.push(obj([
                ("Value", d.id.clone().into()),
                ("Label", d.name.clone().into()),
            ]));
            if page.show == d.id {
                filter = PushFilter {
                    kind: "device".into(),
                    device_id: d.id.clone(),
                };
            }
        }
        if page.show == "web" || page.show == "automation" {
            filter.kind = page.show.clone();
        } else if filter.kind.is_empty() {
            page.show = String::new();
        }
        let p = Principal {
            user: user.clone(),
            device: None,
            automation: None,
        };
        let (pushes, cursor, more) = match self.list_pushes(&p, "", DEFAULT_PAGE, &filter) {
            Ok(x) => x,
            Err(e) => return resp.server_error("list pushes", e),
        };
        let nav = self.nav(r, user, "pushes");
        let now = now_unix();
        let zone = ui::zone_of(r);
        let mut days: Vec<(String, Vec<V>)> = Vec::new();
        for push in &pushes {
            let day = ui::day_name(push.created_at, now, zone);
            if days.last().is_none_or(|(n, _)| *n != day) {
                days.push((day, Vec::new()));
            }
            if let Some(last) = days.last_mut() {
                last.1.push(push_view(push, &colors, zone));
            }
        }
        if page.key.is_empty() {
            page.key = goenc::rand_text();
        }
        if page.target.is_empty() {
            page.target = "all".into();
        }
        let data = obj([
            ("Nav", nav),
            ("Devices", V::List(device_views)),
            (
                "Days",
                V::List(
                    days.into_iter()
                        .map(|(name, pushes)| {
                            obj([("Name", name.into()), ("Pushes", V::List(pushes))])
                        })
                        .collect(),
                ),
            ),
            ("Cursor", cursor.into()),
            ("More", more.into()),
            ("Error", page.error.into()),
            ("Show", page.show.into()),
            ("Filters", V::List(filters)),
            ("MaxUploadBytes", self.cfg.upload_max_bytes.into()),
            ("MaxUpload", ui::size_text(self.cfg.upload_max_bytes).into()),
            ("Title", page.title.into()),
            ("Titles", self.cfg.push_titles.into()),
            ("Body", page.body.into()),
            ("URL", page.url.into()),
            ("Target", page.target.into()),
            ("Key", page.key.into()),
            ("Query", page.query.into()),
            ("Until", now.into()),
        ]);
        resp.set("content-security-policy", INBOX_CSP);
        resp.html(status, gotmpl::page("inbox.html", true).execute(&data))
    }

    /// `GET /inbox`.
    pub(super) fn page_inbox(&self, r: &Req) -> Response {
        match self.web_user(r) {
            Ok(user) => self.render_inbox(
                r,
                200,
                &user,
                InboxPage {
                    show: r.query("show"),
                    ..Default::default()
                },
            ),
            Err(resp) => resp,
        }
    }

    /// `POST /inbox` with a urlencoded form (a multipart form carries a file).
    pub(super) async fn page_send_note(&self, mut r: Req) -> Response {
        use super::attachments::UpErr;
        let user = match self.web_user(&r) {
            Ok(u) => u,
            Err(resp) => return resp,
        };
        let multipart = super::mime::parse_media_type(r.header("content-type")).mediatype
            == "multipart/form-data";
        let read = if multipart {
            self.read_send_form(&mut r).await
        } else {
            match r.parse_form(MAX_NOTE_REQUEST_BYTES).await {
                Ok(form) => {
                    let mut m = HashMap::new();
                    for (k, v) in &form.post {
                        m.entry(k.clone()).or_insert_with(|| v.clone());
                    }
                    Ok((m, None))
                }
                Err(_) => Err(UpErr::NoteTooLong),
            }
        };
        let (fields, upload) = match read {
            Ok(x) => x,
            Err(e) => {
                let mut resp = Resp::new();
                let (status, msg) = match e {
                    UpErr::NoteTooLong => (413, "The note is too long to send.".to_string()),
                    UpErr::TooLarge => (
                        413,
                        format!(
                            "The file is too large. Files can be at most {}.",
                            ui::size_text(self.cfg.upload_max_bytes)
                        ),
                    ),
                    UpErr::TooManyFiles => (400, "Choose one file at a time.".into()),
                    UpErr::Busy => {
                        resp.set("retry-after", "10");
                        (503, "The server is busy with other files. Choose the file and send again shortly.".into())
                    }
                    UpErr::Storage(err) => {
                        httpx::log_error(
                            "receive web upload",
                            &format!("upload could not be stored\n{err}"),
                        );
                        (507, "The server could not store the file.".into())
                    }
                    _ => (
                        400,
                        "The file did not arrive completely. Choose it and send again.".into(),
                    ),
                };
                // After a multipart read, Go's r.FormValue finds nothing.
                let (show, query) = if multipart {
                    (String::new(), String::new())
                } else {
                    let form = r.form_lenient(0).await;
                    (form.value("show"), form.value("q"))
                };
                let page = InboxPage {
                    error: msg,
                    show,
                    query,
                    ..Default::default()
                };
                return self.render_inbox_onto(resp, &r, status, &user, page);
            }
        };
        let upload = TempUpload(upload);
        let get = |k: &str| fields.get(k).cloned().unwrap_or_default();
        // `r.FormValue("q")`: the form's value first, then the query's; after a
        // multipart read it finds nothing.
        let query = if multipart {
            String::new()
        } else {
            fields.get("q").cloned().unwrap_or_else(|| r.query("q"))
        };
        let upload = &upload.0;
        let mut page = InboxPage {
            title: get("title"),
            body: get("body"),
            url: get("url"),
            target: get("target"),
            key: get("key"),
            show: get("show"),
            query,
            ..Default::default()
        };
        let mut params: Vec<(&str, &str)> = Vec::new();
        if !page.show.is_empty() {
            params.push(("show", &page.show));
        }
        if !page.query.is_empty() {
            params.push(("q", &page.query));
        }
        let back = if params.is_empty() {
            "/inbox".to_string()
        } else {
            format!("/inbox?{}", encode_values(&params))
        };
        let has_upload = upload.is_some();
        let reject = |page: InboxPage, status: u16, msg: &str| {
            let mut page = page;
            page.error = msg.to_string();
            if has_upload {
                page.error.push_str(" Choose the file again.");
            }
            self.render_inbox(&r, status, &user, page)
        };
        if !valid_idempotency_key(&page.key) {
            page.key = String::new();
            return reject(
                page,
                400,
                "The form expired. Check the note and send it again.",
            );
        }
        let mut input = PushInput {
            kind: "note".into(),
            title: page.title.clone(),
            body: page.body.clone(),
            all_devices: page.target == "all",
            ..Default::default()
        };
        if upload.is_some() && !go_trim_space(&page.url).is_empty() {
            return reject(page, 422, "Send a link or a file, not both.");
        } else if upload.is_some() {
            input.kind = "file".into();
            input.upload_id = new_push_id();
        } else if !go_trim_space(&page.url).is_empty() {
            input.kind = "link".into();
            input.url = page.url.clone();
        } else if let Some(link) = bare_link(&page.body) {
            input.kind = "link".into();
            input.url = link;
            input.body = String::new();
        }
        if !input.all_devices {
            input.device_ids = vec![page.target.clone()];
        }
        let input = match normalize_push(input) {
            Ok(i) => i,
            Err(problem) => return reject(page, 422, &problem),
        };
        let mut limited = Resp::new();
        if self.rate_limited_send(&mut limited, &user.id) {
            let mut resp = reject(page, 429, "Too many notes. Wait a moment and send again.");
            resp.headers_mut()
                .insert("retry-after", axum::http::HeaderValue::from_static("2"));
            return resp;
        }
        let p = Principal {
            user: user.clone(),
            device: None,
            automation: None,
        };
        if let Some(up) = &upload {
            let sent: Result<bool, _> = self.db().query_row(
                "SELECT EXISTS(SELECT 1 FROM idempotency_keys
			WHERE user_id = ? AND operation = ? AND key = ?)",
                params![user.id, OP_CREATE_PUSH, page.key],
                |r| r.get(0),
            );
            match sent {
                Err(e) => return Resp::new().server_error("check idempotency key", e),
                Ok(true) => return Resp::new().redirect(&r.method, &back, 303),
                Ok(false) => {}
            }
            if let Err(e) = self.store_web_upload(&user.id, &input.upload_id, up) {
                if matches!(e, Bad::Storage(_)) {
                    httpx::log_error("store web upload", &e.log_text());
                    return reject(page, 507, "The server could not store the file.");
                }
                return Resp::new().server_error("store web upload", e);
            }
        }
        let result = self.create_push(&p, &page.key, &input);
        if result.is_err() && upload.is_some() {
            self.discard_upload(&input.upload_id);
        }
        match result {
            Err(Bad::InvalidRecipient) => reject(
                page,
                422,
                "That device is no longer enrolled. Choose another recipient.",
            ),
            Err(Bad::IdempotencyReuse) => {
                page.key = String::new();
                reject(
                    page,
                    409,
                    "This form was already sent. Check the list below before sending again.",
                )
            }
            Err(e) => Resp::new().server_error("create push", e),
            Ok(_) => Resp::new().redirect(&r.method, &back, 303),
        }
    }
}

/// The web form's file, removed when the request ends, as Go's deferred
/// `os.Remove(upload.tmp)`.
struct TempUpload(Option<super::attachments::WebUpload>);

impl Drop for TempUpload {
    fn drop(&mut self) {
        if let Some(u) = &self.0 {
            let _ = std::fs::remove_file(&u.tmp);
        }
    }
}

/// Go's `uploaderID`.
pub fn uploader_id(p: &Principal) -> String {
    match (&p.device, &p.automation) {
        (Some(d), _) => d.id.clone(),
        (None, Some(t)) => format!("automation:{}", t.id),
        _ => String::new(),
    }
}

#[derive(Default)]
pub struct InboxPage {
    pub error: String,
    pub show: String,
    pub title: String,
    pub body: String,
    pub url: String,
    pub target: String,
    pub key: String,
    pub query: String,
}

/// Go's `bareLink`.
fn bare_link(s: &str) -> Option<String> {
    let s = go_trim_space(s);
    if s.is_empty() || s.chars().any(goenc::is_go_space) {
        return None;
    }
    let u = GoUrl::parse(s).ok()?;
    ((u.scheme == "http" || u.scheme == "https") && !u.host.is_empty()).then(|| s.to_string())
}

/// `strconv.ParseInt(s, 10, 64)`.
pub fn parse_int64(s: &str) -> Option<i64> {
    let digits = s.strip_prefix(['+', '-']).unwrap_or(s);
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    s.parse().ok()
}

/// `time.Parse(time.RFC3339, s)` as Unix seconds.
pub fn parse_rfc3339(s: &str) -> Option<i64> {
    let b = s.as_bytes();
    let num = |i: usize, n: usize| -> Option<u32> {
        let t = s.get(i..i + n)?;
        t.bytes()
            .all(|c| c.is_ascii_digit())
            .then(|| t.parse().ok())?
    };
    let year = num(0, 4)? as i32;
    if b.get(4) != Some(&b'-')
        || b.get(7) != Some(&b'-')
        || b.get(10) != Some(&b'T')
        || b.get(13) != Some(&b':')
        || b.get(16) != Some(&b':')
    {
        return None;
    }
    let (mo, d, h, mi, se) = (
        num(5, 2)?,
        num(8, 2)?,
        num(11, 2)?,
        num(14, 2)?,
        num(17, 2)?,
    );
    let mut i = 19;
    if b.get(i) == Some(&b'.') || b.get(i) == Some(&b',') {
        i += 1;
        let start = i;
        while b.get(i).is_some_and(u8::is_ascii_digit) {
            i += 1;
        }
        if i == start {
            return None;
        }
    }
    let offset = match b.get(i) {
        Some(b'Z') if i + 1 == b.len() => 0,
        Some(sign @ (b'+' | b'-')) if i + 6 == b.len() && b[i + 3] == b':' => {
            let oh = num(i + 1, 2)? as i64;
            let om = num(i + 4, 2)? as i64;
            if oh > 23 || om > 59 {
                return None;
            }
            let o = oh * 3600 + om * 60;
            if *sign == b'-' { -o } else { o }
        }
        _ => return None,
    };
    if h > 23 || mi > 59 || se > 59 {
        return None;
    }
    let date = chrono::NaiveDate::from_ymd_opt(year, mo, d)?;
    let t = date.and_hms_opt(h, mi, se)?;
    Some(t.and_utc().timestamp() - offset)
}

fn recipient_status(r: &Recipient) -> (&'static str, String) {
    if r.fetched_at != 0 {
        return ("Received by device", String::new());
    }
    match r.state.as_str() {
        "sent" => ("Sent to push service", String::new()),
        "pending" if r.attempts > 0 => ("Retrying", r.last_error.clone()),
        "pending" => ("Waiting to send", String::new()),
        "failed" => ("Push failed", r.last_error.clone()),
        "no_endpoint" => ("Waiting for the device", String::new()),
        _ => ("Cancelled (device revoked)", String::new()),
    }
}

fn chip_state(r: &Recipient) -> &'static str {
    if r.fetched_at != 0 {
        return "done";
    }
    match r.state.as_str() {
        "failed" => "problem",
        "pending" if r.attempts > 0 => "problem",
        "sent" | "pending" | "no_endpoint" => "waiting",
        _ => "off",
    }
}

fn delivery_summary(rs: &[(String, &'static str)]) -> (String, &'static str) {
    if rs.is_empty() {
        return (String::new(), "");
    }
    let count = |s: &str| rs.iter().filter(|r| r.1 == s).count();
    let first = |s: &str| {
        rs.iter()
            .find(|r| r.1 == s)
            .map(|r| r.0.clone())
            .unwrap_or_default()
    };
    let n = rs.len();
    let (problem, done, off) = (count("problem"), count("done"), count("off"));
    if problem == 1 {
        (
            format!("Problem delivering to {}", first("problem")),
            "problem",
        )
    } else if problem > 1 {
        (
            format!("Problem delivering to {problem} devices"),
            "problem",
        )
    } else if done == n && n == 1 {
        (format!("Received by {}", rs[0].0), "done")
    } else if done == n {
        (format!("Received by all {n} devices"), "done")
    } else if off == n {
        ("Not delivered: the device was removed".into(), "off")
    } else if done > 0 {
        (format!("Received by {done} of {n} devices"), "waiting")
    } else if n == 1 {
        (format!("Waiting for {}", rs[0].0), "waiting")
    } else {
        (format!("Waiting for {n} devices"), "waiting")
    }
}

/// Go's `toPushView`.
fn push_view(p: &Push, colors: &HashMap<String, String>, zone: Zone) -> V {
    let (from, avatar) = if p.sender_kind == "web" {
        ("Website".to_string(), ui::avatar("web", "", ""))
    } else if p.sender_kind == "automation" {
        (
            format!("{} (automation)", p.sender_name),
            ui::avatar("automation", "", ""),
        )
    } else if !p.sender_name.is_empty() {
        (
            p.sender_name.clone(),
            ui::device_avatar(
                &p.sender_name,
                colors.get(&p.sender_device_id).map_or("", String::as_str),
            ),
        )
    } else {
        (
            "A removed device".to_string(),
            ui::avatar("removed", "", ""),
        )
    };
    let mut host = String::new();
    if !p.url.is_empty()
        && let Ok(u) = GoUrl::parse(&p.url)
    {
        host = u
            .hostname()
            .strip_prefix("www.")
            .unwrap_or(u.hostname())
            .to_string();
    }
    let mut title = p.title.clone();
    let mut body = p.body.clone();
    if title.is_empty() {
        if p.kind == "file" && p.file.is_some() {
            title = p.file.as_ref().map(|f| f.name.clone()).unwrap_or_default();
        } else if !host.is_empty() {
            title = host.clone();
        } else if !go_trim_space(&p.body).is_empty() {
            let trimmed = go_trim_space(&p.body);
            let (first, rest) = trimmed.split_once('\n').unwrap_or((trimmed, ""));
            title = go_trim_space(first).to_string();
            let runes: Vec<char> = title.chars().collect();
            if runes.len() > 88 {
                title = runes[..85].iter().collect::<String>() + "…";
            } else {
                body = go_trim_space(rest).to_string();
            }
        } else {
            title = "Untitled push".into();
        }
    }
    let mut file_fields = [
        ("FileName", V::from("")),
        ("FileSize", V::from("")),
        ("FileURL", V::from("")),
        ("FileExpires", V::from("")),
        ("Preview", V::from("")),
        ("IsFile", V::from(false)),
        ("FileExpired", V::from(false)),
    ];
    if let Some(f) = &p.file {
        file_fields = [
            ("FileName", f.name.clone().into()),
            ("FileSize", ui::size_text(f.size).into()),
            ("FileURL", attachment_url(&f.id).into()),
            ("FileExpires", ui::date_time(f.expires_at, zone).into()),
            (
                "Preview",
                if !f.expired && super::attachments::previewable(&f.media_type) {
                    format!("/api/v1/attachments/{}/preview", f.id).into()
                } else {
                    "".into()
                },
            ),
            ("IsFile", true.into()),
            ("FileExpired", f.expired.into()),
        ];
    }
    let rs: Vec<(String, &'static str)> = p
        .recipients
        .iter()
        .map(|r| (r.device_name.clone(), chip_state(r)))
        .collect();
    let (delivery, delivery_state) = delivery_summary(&rs);
    let recipients: Vec<V> = p
        .recipients
        .iter()
        .map(|r| {
            let (status, detail) = recipient_status(r);
            obj([
                ("Name", r.device_name.clone().into()),
                ("Status", status.into()),
                ("Detail", detail.into()),
                ("State", chip_state(r).into()),
            ])
        })
        .collect();
    let mut m = match obj([
        ("ID", p.id.clone().into()),
        ("Title", title.into()),
        ("Body", body.into()),
        ("URL", p.url.clone().into()),
        ("From", from.into()),
        ("Host", host.into()),
        ("Sent", ui::date_time(p.created_at, zone).into()),
        ("Clock", ui::clock(p.created_at, zone).into()),
        ("At", ui::rfc3339(p.created_at).into()),
        ("Avatar", avatar),
        ("Recipients", V::List(recipients)),
        ("Delivery", delivery.into()),
        ("DeliveryState", delivery_state.into()),
    ]) {
        V::Map(m) => m,
        _ => unreachable!(),
    };
    for (k, v) in file_fields {
        m.insert(k.to_string(), v);
    }
    V::Map(m)
}

impl App {
    /// Go's `selfDevice`: only the device named in the path, with its own token.
    fn self_device(&self, r: &Req) -> Result<Principal, Response> {
        let p = self.authenticate_api(r)?;
        if p.device.as_ref().is_none_or(|d| d.id != r.param("id")) {
            return Err(Resp::new().error(
                403,
                "FORBIDDEN",
                "Only the device itself can change its push endpoint",
            ));
        }
        Ok(p)
    }

    /// `PUT /api/v1/devices/{id}/push-endpoint`.
    pub(super) async fn api_put_push_endpoint(&self, mut r: Req) -> Response {
        let p = match self.self_device(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let Some(endpoint) = body
            .ok()
            .and_then(|b| gojson::decode_object(&b).ok()?.str("endpoint").ok())
        else {
            return Resp::new().error(400, "INVALID_REQUEST", "Send a JSON object with endpoint");
        };
        let problem = super::outbox::push_endpoint_problem(&endpoint, self.cfg.push_allow_private);
        if !problem.is_empty() {
            return Resp::new().error(400, "INVALID_PUSH_ENDPOINT", problem);
        }
        self.update_push_endpoint(&p, &endpoint)
    }

    /// `DELETE /api/v1/devices/{id}/push-endpoint`.
    pub(super) fn api_delete_push_endpoint(&self, r: &Req) -> Response {
        match self.self_device(r) {
            Ok(p) => self.update_push_endpoint(&p, ""),
            Err(resp) => resp,
        }
    }

    fn update_push_endpoint(&self, p: &Principal, endpoint: &str) -> Response {
        let Some(d) = &p.device else {
            return Resp::new().status(204);
        };
        match self.set_push_endpoint(&p.user.id, &d.id, endpoint) {
            Err(Bad::NotFound) => Resp::new().error(404, "NOT_FOUND", "Device not found"),
            Err(e) => Resp::new().server_error("set push endpoint", e),
            Ok(()) => {
                httpx::log(
                    "INFO",
                    "push endpoint updated",
                    &[
                        ("user", &p.user.username),
                        ("device", &d.id),
                        (
                            "registered",
                            if endpoint.is_empty() { "false" } else { "true" },
                        ),
                    ],
                );
                Resp::new().status(204)
            }
        }
    }
}
