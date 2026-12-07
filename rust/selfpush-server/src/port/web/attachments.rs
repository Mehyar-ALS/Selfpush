//! Go's attachments.go: the parts the push code needs. Transfers follow.

use super::httpx::LogText;
use rusqlite::params;

use super::goenc::now_unix;
use super::{App, Bad};

pub const UPLOAD_RESERVATION_TTL: i64 = 86400;

/// A file the web form received in full, in a temporary file.
pub struct WebUpload {
    pub tmp: std::path::PathBuf,
    pub name: String,
    pub media_type: String,
    pub size: i64,
    pub sum: String,
}

/// Go's `previewable`.
pub fn previewable(media_type: &str) -> bool {
    matches!(
        media_type,
        "image/png" | "image/jpeg" | "image/gif" | "image/webp"
    )
}

impl App {
    /// Go's `storeWebUpload`.
    pub fn store_web_upload(&self, user_id: &str, id: &str, up: &WebUpload) -> Result<(), Bad> {
        let now = now_unix();
        self.db().execute(
            "INSERT INTO uploads (id, user_id, uploader, file_name, media_type, size, sha256, state, created_at, expires_at)
		VALUES (?, ?, '', ?, ?, ?, ?, 'complete', ?, ?)",
            params![id, user_id, up.name, up.media_type, up.size, up.sum, now, now + UPLOAD_RESERVATION_TTL],
        )?;
        if let Err(e) = std::fs::rename(&up.tmp, self.attachment_path(id)) {
            self.discard_upload(id);
            return Err(Bad::Storage(e.to_string()));
        }
        Ok(())
    }

    /// Go's `discardUpload`.
    pub fn discard_upload(&self, id: &str) {
        if let Err(e) = self.db().execute(
            "DELETE FROM uploads WHERE id = ? AND state != 'attached'",
            [id],
        ) {
            super::httpx::log(
                "ERROR",
                "discard upload",
                &[("upload", id), ("error", &e.log_text())],
            );
        }
        let _ = std::fs::remove_file(self.attachment_path(id));
    }
}

use std::collections::BTreeMap;

use axum::http::{HeaderMap, HeaderValue, header};
use axum::response::Response;

use super::serve::RollingRead;
use rusqlite::OptionalExtension;
use serde::Serialize;
use sha2::Digest;

use super::auth::Principal;
use super::files::{Content, serve_content};
use super::goenc::GoCase;
use super::gojson;
use super::httpx::{self, Req, Resp};
use super::inbox::{
    Attachment, new_push_id, record_event, uploader_id, valid_upload_id, visible_to,
};
use super::mime::{format_media_type, parse_media_type};
use super::multipart::{self, MpErr};
use super::ui;

const MAX_PENDING_UPLOADS: i64 = 16;
const MAX_FILE_NAME_LEN: usize = 255;
const MAX_MEDIA_TYPE_LEN: usize = 255;
const UPLOAD_TEMP_MAX_AGE: std::time::Duration = std::time::Duration::from_secs(3600);
pub const MAX_UPLOAD_SLOTS: usize = 4;
pub const MAX_DOWNLOAD_SLOTS: usize = 16;
const UPLOAD_TEMP_PREFIX: &str = ".upload-";
const DOWNLOAD_CSP: &str = "default-src 'none'; sandbox";

/// Go's upload errors.
#[derive(Debug)]
pub enum UpErr {
    TooLarge,
    SizeMismatch,
    Incomplete,
    Storage(String),
    State,
    Expired,
    TooMany,
    ChecksumMismatch,
    InProgress,
    Missing,
    NotFound,
    NoteTooLong,
    TooManyFiles,
    Busy,
    Db(rusqlite::Error),
}

impl From<rusqlite::Error> for UpErr {
    fn from(e: rusqlite::Error) -> Self {
        UpErr::Db(e)
    }
}

impl std::fmt::Display for UpErr {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            UpErr::Storage(e) => write!(f, "upload could not be stored\n{e}"),
            UpErr::Db(e) => f.write_str(&super::store::go_sqlite_error(e)),
            other => write!(f, "{other:?}"),
        }
    }
}

/// An upload before or after it is attached to a push.
pub struct Upload {
    pub file: Attachment,
    pub state: String,
}

#[derive(Serialize)]
struct UploadJson {
    id: String,
    file_name: String,
    media_type: String,
    size: i64,
    state: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    sha256: String,
    expires_at: String,
    content_url: String,
}

fn upload_json(u: &Upload) -> UploadJson {
    UploadJson {
        id: u.file.id.clone(),
        file_name: u.file.name.clone(),
        media_type: u.file.media_type.clone(),
        size: u.file.size,
        state: u.state.clone(),
        sha256: u.file.sha256.clone(),
        expires_at: super::goenc::rfc3339(u.file.expires_at),
        content_url: format!("/api/v1/uploads/{}/content", u.file.id),
    }
}

/// Go's `sanitizeFileName`: the name, or a problem for the client.
pub fn sanitize_file_name(name: &str) -> Result<String, &'static str> {
    let name = match name.rfind(['/', '\\']) {
        Some(i) => &name[i + 1..],
        None => name,
    };
    let kept: String = name
        .chars()
        .filter(|&c| !super::inbox::is_control_or_format(c))
        .collect();
    let mut name = super::goenc::go_trim_space(&kept).to_string();
    if name.is_empty() || name == "." || name == ".." {
        name = "file".into();
    }
    if name.chars().count() > MAX_FILE_NAME_LEN {
        return Err("The file name can be at most 255 characters.");
    }
    Ok(name)
}

/// Go's `normalizeMediaType`.
pub fn normalize_media_type(s: &str) -> String {
    let m = parse_media_type(s);
    if m.params.is_none() || m.mediatype.len() > MAX_MEDIA_TYPE_LEN || !m.mediatype.contains('/') {
        return "application/octet-stream".into();
    }
    m.mediatype
}

/// Go's `http.DetectContentType`, as far as it can name an image preview.
fn image_type(head: &[u8]) -> Option<&'static str> {
    if head.starts_with(b"GIF87a") || head.starts_with(b"GIF89a") {
        return Some("image/gif");
    }
    if head.len() >= 14 && &head[..4] == b"RIFF" && &head[8..14] == b"WEBPVP" {
        return Some("image/webp");
    }
    if head.starts_with(b"\x89PNG\x0D\x0A\x1A\x0A") {
        return Some("image/png");
    }
    if head.starts_with(b"\xFF\xD8\xFF") {
        return Some("image/jpeg");
    }
    None
}

/// Where the bytes of a transfer come from.
/// Each read moves the connection's read deadline a minute ahead.
pub enum Source<'a> {
    Body(&'a mut axum::body::BodyDataStream, &'a RollingRead),
    Part(&'a mut multipart::Reader, &'a RollingRead),
}

/// Go's `uploadIdleTimeout`: how long a transfer may stall.
pub const UPLOAD_IDLE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(60);

impl Source<'_> {
    async fn next(&mut self) -> Result<Option<Vec<u8>>, MpErr> {
        use futures_util::StreamExt;
        match self {
            Source::Body(b, roll) => {
                roll.roll();
                match b.next().await {
                    None => Ok(None),
                    Some(Ok(c)) => Ok(Some(c.to_vec())),
                    Some(Err(_)) => Err(MpErr::Broken),
                }
            }
            Source::Part(p, roll) => {
                roll.roll();
                p.read().await
            }
        }
    }
}

/// Holds a transfer's slot and removes the temporary file unless kept.
struct TempFile(Option<std::path::PathBuf>);

impl Drop for TempFile {
    fn drop(&mut self) {
        if let Some(p) = self.0.take() {
            let _ = std::fs::remove_file(p);
        }
    }
}

impl App {
    fn attach_dir(&self) -> std::path::PathBuf {
        self.cfg.data_dir.join("attachments")
    }

    fn lock_upload(&self, id: &str) -> bool {
        self.active_uploads
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id.to_string())
    }

    fn unlock_upload(&self, id: &str) {
        self.active_uploads
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(id);
    }

    /// Go's `reserveUpload`.
    fn reserve_upload(
        &self,
        p: &Principal,
        name: &str,
        media_type: &str,
        size: i64,
    ) -> Result<Upload, UpErr> {
        if size > self.cfg.upload_max_bytes {
            return Err(UpErr::TooLarge);
        }
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let pending: i64 = tx.query_row(
            "SELECT COUNT(*) FROM uploads
		WHERE user_id = ? AND state IN ('reserved', 'uploaded', 'complete') AND expires_at > ?",
            params![p.user.id, now],
            |r| r.get(0),
        )?;
        if pending >= MAX_PENDING_UPLOADS {
            return Err(UpErr::TooMany);
        }
        let u = Upload {
            file: Attachment {
                id: new_push_id(),
                name: name.into(),
                media_type: media_type.into(),
                size,
                sha256: String::new(),
                expires_at: now + UPLOAD_RESERVATION_TTL,
                expired: false,
            },
            state: "reserved".into(),
        };
        tx.execute(
            "INSERT INTO uploads (id, user_id, uploader, file_name, media_type, size, state, created_at, expires_at)
		VALUES (?, ?, ?, ?, ?, ?, 'reserved', ?, ?)",
            params![u.file.id, p.user.id, uploader_id(p), name, media_type, size, now, u.file.expires_at],
        )?;
        tx.commit()?;
        Ok(u)
    }

    /// Go's `getUpload`.
    fn get_upload(&self, p: &Principal, id: &str) -> Result<Upload, UpErr> {
        let row = self
            .db()
            .query_row(
                "SELECT id, file_name, media_type, size, sha256, state, expires_at FROM uploads
		WHERE id = ? AND user_id = ? AND uploader = ?",
                params![id, p.user.id, uploader_id(p)],
                |r| {
                    let state: String = r.get(5)?;
                    Ok(Upload {
                        file: Attachment {
                            id: r.get(0)?,
                            name: r.get(1)?,
                            media_type: r.get(2)?,
                            size: r.get(3)?,
                            sha256: r.get::<_, Option<String>>(4)?.unwrap_or_default(),
                            expires_at: r.get(6)?,
                            expired: state == "expired",
                        },
                        state,
                    })
                },
            )
            .optional()?;
        let u = row.ok_or(UpErr::NotFound)?;
        if u.state != "attached" && now_unix() >= u.file.expires_at {
            return Err(UpErr::Expired);
        }
        Ok(u)
    }

    /// Go's `receiveFile`: into a new temporary file, at most `max` bytes.
    async fn receive_file(
        &self,
        src: &mut Source<'_>,
        max: i64,
    ) -> Result<(std::path::PathBuf, i64, String), UpErr> {
        use tokio::io::AsyncWriteExt;
        let (path, file) = loop {
            let n = u32::from_le_bytes(super::goenc::random_bytes(4).try_into().unwrap_or([0; 4]));
            let path = self.attach_dir().join(format!("{UPLOAD_TEMP_PREFIX}{n}"));
            match std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode_0600()
                .open(&path)
            {
                Ok(f) => break (path, f),
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(UpErr::Storage(e.to_string())),
            }
        };
        let mut guard = TempFile(Some(path.clone()));
        let mut f = tokio::fs::File::from_std(file);
        let mut h = sha2::Sha256::new();
        let mut size: i64 = 0;
        loop {
            let chunk = match src.next().await {
                Ok(Some(c)) => c,
                Ok(None) => break,
                Err(MpErr::TooLarge) => return Err(UpErr::TooLarge),
                Err(MpErr::Broken) => return Err(UpErr::Incomplete),
            };
            if size + chunk.len() as i64 > max {
                return Err(UpErr::TooLarge);
            }
            f.write_all(&chunk)
                .await
                .map_err(|e| UpErr::Storage(e.to_string()))?;
            h.update(&chunk);
            size += chunk.len() as i64;
        }
        f.sync_all()
            .await
            .map_err(|e| UpErr::Storage(e.to_string()))?;
        drop(f);
        guard.0 = None;
        Ok((path, size, super::goenc::hex(&h.finalize())))
    }

    /// Go's `putUploadContent`.
    async fn put_upload_content(
        &self,
        p: &Principal,
        id: &str,
        src: &mut Source<'_>,
    ) -> Result<Upload, UpErr> {
        let mut u = self.get_upload(p, id)?;
        if u.state != "reserved" && u.state != "uploaded" {
            return Err(UpErr::State);
        }
        if !self.lock_upload(id) {
            return Err(UpErr::InProgress);
        }
        let result = async {
            let (tmp, size, sum) = match self.receive_file(src, u.file.size).await {
                Err(UpErr::TooLarge) => return Err(UpErr::SizeMismatch),
                other => other?,
            };
            if size != u.file.size {
                let _ = std::fs::remove_file(&tmp);
                return Err(UpErr::Incomplete);
            }
            let final_path = self.attachment_path(id);
            if let Err(e) = std::fs::rename(&tmp, &final_path) {
                let _ = std::fs::remove_file(&tmp);
                return Err(UpErr::Storage(e.to_string()));
            }
            let n = self.db().execute(
                "UPDATE uploads SET state = 'uploaded', sha256 = ?
		WHERE id = ? AND state IN ('reserved', 'uploaded') AND expires_at > ?",
                params![sum, id, now_unix()],
            );
            match n {
                Ok(1) => {}
                Ok(_) => {
                    let _ = std::fs::remove_file(&final_path);
                    return Err(UpErr::Expired);
                }
                Err(e) => {
                    let _ = std::fs::remove_file(&final_path);
                    return Err(UpErr::Db(e));
                }
            }
            Ok(sum)
        }
        .await;
        self.unlock_upload(id);
        u.state = "uploaded".into();
        u.file.sha256 = result?;
        Ok(u)
    }

    /// Go's `completeUpload`.
    fn complete_upload(&self, p: &Principal, id: &str, sum: &str) -> Result<Upload, UpErr> {
        if !self.lock_upload(id) {
            return Err(UpErr::InProgress);
        }
        let result = (|| {
            let mut u = self.get_upload(p, id)?;
            if u.state == "complete" && u.file.sha256 == sum {
                return Ok(u);
            }
            if u.state != "uploaded" {
                return Err(UpErr::State);
            }
            if u.file.sha256 != sum {
                self.db().execute(
                    "UPDATE uploads SET state = 'reserved', sha256 = NULL
			WHERE id = ? AND state = 'uploaded'",
                    [id],
                )?;
                let _ = std::fs::remove_file(self.attachment_path(id));
                return Err(UpErr::ChecksumMismatch);
            }
            self.db().execute(
                "UPDATE uploads SET state = 'complete' WHERE id = ? AND state = 'uploaded'",
                [id],
            )?;
            u.state = "complete".into();
            Ok(u)
        })();
        self.unlock_upload(id);
        result
    }

    /// Go's `openAttachment`.
    fn open_attachment(
        &self,
        p: &Principal,
        id: &str,
    ) -> Result<(std::fs::File, Attachment), UpErr> {
        let (cond, args) = visible_to(p);
        let mut all: Vec<rusqlite::types::Value> = vec![id.to_string().into()];
        all.extend(args);
        let row = self
            .db()
            .query_row(
                &format!(
                    "SELECT u.id, u.file_name, u.media_type, u.size, u.sha256, u.state, u.expires_at
		FROM uploads u JOIN pushes p ON p.attachment_id = u.id WHERE u.id = ? AND {cond}"
                ),
                rusqlite::params_from_iter(all.iter()),
                |r| {
                    Ok((
                        Attachment {
                            id: r.get(0)?,
                            name: r.get(1)?,
                            media_type: r.get(2)?,
                            size: r.get(3)?,
                            sha256: r.get::<_, Option<String>>(4)?.unwrap_or_default(),
                            expires_at: r.get(6)?,
                            expired: false,
                        },
                        r.get::<_, String>(5)?,
                    ))
                },
            )
            .optional()?;
        let (f, state) = row.ok_or(UpErr::NotFound)?;
        if state != "attached" || now_unix() >= f.expires_at {
            return Err(UpErr::Expired);
        }
        match std::fs::File::open(self.attachment_path(id)) {
            Ok(file) => Ok((file, f)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Err(UpErr::Missing),
            Err(e) => Err(UpErr::Storage(e.to_string())),
        }
    }

    /// Go's `pruneUploads`.
    pub fn prune_uploads(&self) -> Result<(), UpErr> {
        let now = now_unix();
        let stale = super::inbox::scan_strings(
            &self.db(),
            "DELETE FROM uploads
		WHERE state IN ('reserved', 'uploaded', 'complete') AND expires_at <= ? RETURNING id",
            &[now.into()],
        )?;
        for id in &stale {
            let _ = std::fs::remove_file(self.attachment_path(id));
        }
        let (expired, users) = self.expire_attachments(now)?;
        for id in &expired {
            let _ = std::fs::remove_file(self.attachment_path(id));
        }
        for u in &users {
            self.live.notify(u);
        }
        let dir = self.attach_dir();
        let entries = std::fs::read_dir(&dir).map_err(|e| UpErr::Storage(e.to_string()))?;
        for e in entries.flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            if name.starts_with(UPLOAD_TEMP_PREFIX) {
                if let Ok(m) = e.metadata()
                    && let Ok(t) = m.modified()
                    && t.elapsed().unwrap_or_default() > UPLOAD_TEMP_MAX_AGE
                {
                    let _ = std::fs::remove_file(dir.join(&name));
                }
                continue;
            }
            if !valid_upload_id(&name) || !e.file_type().is_ok_and(|t| t.is_file()) {
                continue;
            }
            let live: bool = self.db().query_row(
                "SELECT EXISTS(SELECT 1 FROM uploads WHERE id = ? AND state != 'expired')",
                [&name],
                |r| r.get(0),
            )?;
            if !live {
                let _ = std::fs::remove_file(dir.join(&name));
            }
        }
        Ok(())
    }

    /// Go's `expireAttachments`.
    fn expire_attachments(&self, now: i64) -> rusqlite::Result<(Vec<String>, Vec<String>)> {
        let mut db = self.db();
        let tx = db.transaction()?;
        let ids = super::inbox::scan_strings(
            &tx,
            "UPDATE uploads SET state = 'expired'
		WHERE state = 'attached' AND expires_at <= ? RETURNING id",
            &[now.into()],
        )?;
        let mut users: Vec<String> = Vec::new();
        for id in &ids {
            let row: Option<(String, String)> = tx
                .query_row(
                    "SELECT id, user_id FROM pushes WHERE attachment_id = ?",
                    [id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            let Some((push_id, user_id)) = row else {
                continue;
            };
            record_event(&tx, &user_id, "push.updated", &push_id, now)?;
            if !users.contains(&user_id) {
                users.push(user_id);
            }
        }
        tx.commit()?;
        Ok((ids, users))
    }

    /// Go's `writeUploadError`.
    fn upload_error(&self, op: &str, err: UpErr) -> Response {
        let r = Resp::new();
        match err {
            UpErr::NotFound => r.error(404, "NOT_FOUND", "Upload not found"),
            UpErr::Expired => r.error(
                410,
                "UPLOAD_EXPIRED",
                "The upload expired; reserve it again",
            ),
            UpErr::InProgress => r.error(
                409,
                "UPLOAD_IN_PROGRESS",
                "Another transfer of this upload is running",
            ),
            UpErr::State => r.error(
                409,
                "UPLOAD_STATE",
                "The upload is not in a state that allows this",
            ),
            UpErr::SizeMismatch => r.error(
                400,
                "SIZE_MISMATCH",
                "Send exactly the number of bytes that was reserved",
            ),
            UpErr::Incomplete => r.error(
                400,
                "UPLOAD_INCOMPLETE",
                "The transfer ended early; send the content again",
            ),
            UpErr::ChecksumMismatch => r.error(
                422,
                "CHECKSUM_MISMATCH",
                "The content does not match the checksum and was deleted; send it again",
            ),
            UpErr::Storage(e) => {
                httpx::log_error(op, &format!("upload could not be stored\n{e}"));
                r.error(507, "STORAGE_FAILED", "The server could not store the file")
            }
            other => r.server_error(op, other),
        }
    }

    fn busy() -> Response {
        let mut r = Resp::new();
        r.set("retry-after", "10");
        r.error(
            503,
            "SERVER_BUSY",
            "Too many file transfers are running; try again shortly",
        )
    }

    /// `POST /api/v1/uploads`.
    pub(super) async fn api_reserve_upload(&self, mut r: Req) -> Response {
        let p = match self.authenticate_sender(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let req = body.ok().and_then(|b| {
            let o = gojson::decode_object(&b).ok()?;
            let size = o.opt_int("size").ok()??;
            Some((o.str("file_name").ok()?, o.str("media_type").ok()?, size)).filter(|x| x.2 >= 0)
        });
        let Some((name, media_type, size)) = req else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send a JSON object with file_name, media_type, and size",
            );
        };
        let name = match sanitize_file_name(&name) {
            Ok(n) => n,
            Err(problem) => return Resp::new().error(400, "INVALID_REQUEST", problem),
        };
        if size > self.cfg.upload_max_bytes {
            return Resp::new().error(
                413,
                "FILE_TOO_LARGE",
                &format!(
                    "Files can be at most {}",
                    ui::size_text(self.cfg.upload_max_bytes)
                ),
            );
        }
        let mut limited = Resp::new();
        if !self.send_limit.allow(&p.user.id, super::goenc::now_nanos()) {
            limited.set("retry-after", "2");
            return limited.error(429, "RATE_LIMITED", "Too many requests; wait and try again");
        }
        match self.reserve_upload(&p, &name, &normalize_media_type(&media_type), size) {
            Err(UpErr::TooMany) => Resp::new().error(
                429,
                "TOO_MANY_UPLOADS",
                "Finish or wait out your pending uploads before starting another",
            ),
            Err(e) => Resp::new().server_error("reserve upload", e),
            Ok(u) => {
                let mut resp = Resp::new();
                resp.set("location", &format!("/api/v1/uploads/{}", u.file.id));
                resp.json(201, &upload_json(&u))
            }
        }
    }

    /// `GET /api/v1/uploads/{id}`.
    pub(super) fn api_get_upload(&self, r: &Req) -> Response {
        let p = match self.authenticate_sender(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        match self.get_upload(&p, &r.param("id")) {
            Err(e) => self.upload_error("get upload", e),
            Ok(u) => Resp::new().json(200, &upload_json(&u)),
        }
    }

    /// `PUT /api/v1/uploads/{id}/content`.
    pub(super) async fn api_put_upload_content(&self, mut r: Req) -> Response {
        let p = match self.authenticate_sender(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let u = match self.get_upload(&p, &r.param("id")) {
            Ok(u) => u,
            Err(e) => return self.upload_error("upload content", e),
        };
        let length = content_length(&r.headers);
        if length >= 0 && length != u.file.size {
            return self.upload_error("upload content", UpErr::SizeMismatch);
        }
        let Ok(_slot) = self.upload_slots.try_acquire() else {
            return Self::busy();
        };
        let mut stream = r.body.take().unwrap_or_default().into_data_stream();
        let roll = RollingRead::new(r.conn.clone(), UPLOAD_IDLE_TIMEOUT);
        let mut src = Source::Body(&mut stream, &roll);
        match self.put_upload_content(&p, &u.file.id, &mut src).await {
            Err(e) => self.upload_error("upload content", e),
            Ok(u) => Resp::new().json(200, &upload_json(&u)),
        }
    }

    /// `POST /api/v1/uploads/{id}/completion`.
    pub(super) async fn api_complete_upload(&self, mut r: Req) -> Response {
        let p = match self.authenticate_sender(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        let sum = body
            .ok()
            .and_then(|b| gojson::decode_object(&b).ok()?.str("sha256").ok())
            .map(|s| s.to_lowercase_go())
            .filter(|s| {
                s.len() == 64
                    && s.bytes()
                        .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
            });
        let Some(sum) = sum else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send a JSON object with the content's sha256 in hexadecimal",
            );
        };
        match self.complete_upload(&p, &r.param("id"), &sum) {
            Err(e) => self.upload_error("complete upload", e),
            Ok(u) => Resp::new().json(200, &upload_json(&u)),
        }
    }

    /// The shared start of a download and a preview.
    fn open_for_download(
        &self,
        r: &Req,
    ) -> Result<(std::fs::File, Attachment, tokio::sync::OwnedSemaphorePermit), Response> {
        let p = self.authenticate_api(r)?;
        let Ok(slot) = self.download_slots.clone().try_acquire_owned() else {
            return Err(Self::busy());
        };
        match self.open_attachment(&p, &r.param("id")) {
            Err(UpErr::NotFound) => {
                Err(Resp::new().error(404, "NOT_FOUND", "Attachment not found"))
            }
            Err(UpErr::Expired | UpErr::Missing) => Err(Resp::new().error(
                410,
                "ATTACHMENT_EXPIRED",
                "This file is no longer stored on the server",
            )),
            Err(e) => Err(Resp::new().server_error("open attachment", e)),
            Ok((file, f)) => Ok((file, f, slot)),
        }
    }

    /// `GET /api/v1/attachments/{id}/content`: always a sandboxed download.
    pub(super) fn api_download_attachment(&self, r: &Req) -> Response {
        let (file, f, slot) = match self.open_for_download(r) {
            Ok(x) => x,
            Err(resp) => return resp,
        };
        let mut h = HeaderMap::new();
        h.insert(
            header::CONTENT_TYPE,
            HeaderValue::from_static("application/octet-stream"),
        );
        set(
            &mut h,
            header::CONTENT_DISPOSITION,
            &disposition("attachment", &f.name),
        );
        h.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static(DOWNLOAD_CSP),
        );
        set(&mut h, header::ETAG, &format!("\"{}\"", f.sha256));
        hold(
            super::serve::rolling_write(
                serve_content(&r.method, &r.headers, h, Content::File(file)),
                r.conn.clone(),
                UPLOAD_IDLE_TIMEOUT,
            ),
            slot,
        )
    }

    /// `GET /api/v1/attachments/{id}/preview`: an image shown inline.
    pub(super) fn api_preview_attachment(&self, r: &Req) -> Response {
        use std::io::{Read, Seek, SeekFrom};
        let (mut file, f, slot) = match self.open_for_download(r) {
            Ok(x) => x,
            Err(resp) => return resp,
        };
        let mut head = Vec::with_capacity(512);
        if let Err(e) = (&mut file).take(512).read_to_end(&mut head) {
            return Resp::new().server_error("read attachment", e);
        }
        let Some(kind) = image_type(&head) else {
            return Resp::new().error(415, "NO_PREVIEW", "This file has no preview");
        };
        if let Err(e) = file.seek(SeekFrom::Start(0)) {
            return Resp::new().server_error("rewind attachment", e);
        }
        let mut h = HeaderMap::new();
        h.insert(header::CONTENT_TYPE, HeaderValue::from_static(kind));
        set(
            &mut h,
            header::CONTENT_DISPOSITION,
            &disposition("inline", &f.name),
        );
        h.insert(
            header::CONTENT_SECURITY_POLICY,
            HeaderValue::from_static(DOWNLOAD_CSP),
        );
        h.insert(
            header::CACHE_CONTROL,
            HeaderValue::from_static("private, max-age=86400"),
        );
        set(&mut h, header::ETAG, &format!("\"{}\"", f.sha256));
        hold(
            super::serve::rolling_write(
                serve_content(&r.method, &r.headers, h, Content::File(file)),
                r.conn.clone(),
                UPLOAD_IDLE_TIMEOUT,
            ),
            slot,
        )
    }

    /// Go's `readSendForm` for a multipart form: the text fields and the
    /// file, which waits in a temporary file.
    pub async fn read_send_form(
        &self,
        r: &mut Req,
    ) -> Result<(std::collections::HashMap<String, String>, Option<WebUpload>), UpErr> {
        let limit = (self.cfg.upload_max_bytes
            + super::inbox::MAX_NOTE_REQUEST_BYTES as i64
            + (64 << 10)) as u64;
        let ct = r.header("content-type").to_string();
        let body = r.body.take().unwrap_or_default();
        let Some(mut mr) = multipart::reader(&ct, body, limit) else {
            return Err(UpErr::NoteTooLong);
        };
        let mut fields = std::collections::HashMap::new();
        let mut upload: Option<WebUpload> = None;
        let fail = |upload: Option<WebUpload>, e: UpErr| {
            if let Some(u) = upload {
                let _ = std::fs::remove_file(u.tmp);
            }
            Err(e)
        };
        let mut text_left = super::inbox::MAX_NOTE_REQUEST_BYTES as i64;
        let roll = RollingRead::new(r.conn.clone(), UPLOAD_IDLE_TIMEOUT);
        loop {
            roll.roll();
            let part = match mr.next_part().await {
                Ok(Some(p)) => p,
                Ok(None) => return Ok((fields, upload)),
                Err(MpErr::TooLarge) => return fail(upload, UpErr::TooLarge),
                Err(MpErr::Broken) => return fail(upload, UpErr::Incomplete),
            };
            let form_name = part.form_name();
            if form_name == "file" && !part.file_name().is_empty() {
                if upload.is_some() {
                    return fail(upload, UpErr::TooManyFiles);
                }
                let name = sanitize_file_name(&part.file_name()).unwrap_or_else(|_| "file".into());
                let Ok(slot) = self.upload_slots.try_acquire() else {
                    return fail(upload, UpErr::Busy);
                };
                let received = self
                    .receive_file(&mut Source::Part(&mut mr, &roll), self.cfg.upload_max_bytes)
                    .await;
                drop(slot);
                let (tmp, size, sum) = match received {
                    Ok(x) => x,
                    Err(e) => return fail(upload, e),
                };
                upload = Some(WebUpload {
                    tmp,
                    name,
                    media_type: normalize_media_type(part.get("Content-Type")),
                    size,
                    sum,
                });
                continue;
            }
            let mut b = Vec::new();
            loop {
                match mr.read().await {
                    Ok(Some(c)) => {
                        b.extend_from_slice(&c);
                        if b.len() as i64 > text_left {
                            b.truncate(text_left as usize + 1);
                            break;
                        }
                    }
                    Ok(None) => break,
                    Err(_) => return fail(upload, UpErr::Incomplete),
                }
            }
            text_left -= b.len() as i64;
            if text_left < 0 {
                return fail(upload, UpErr::NoteTooLong);
            }
            if !form_name.is_empty() && form_name != "file" {
                fields
                    .entry(form_name)
                    .or_insert_with(|| String::from_utf8_lossy(&b).into_owned());
            }
        }
    }
}

/// `r.ContentLength` as Go's server sets it: -1 when chunked, else 0
/// without a length.
fn content_length(h: &HeaderMap) -> i64 {
    if let Some(v) = h.get(header::CONTENT_LENGTH).and_then(|v| v.to_str().ok()) {
        return v.trim().parse().unwrap_or(-1);
    }
    if h.contains_key(header::TRANSFER_ENCODING) {
        return -1;
    }
    0
}

fn disposition(kind: &str, name: &str) -> String {
    format_media_type(
        kind,
        &BTreeMap::from([("filename".to_string(), name.to_string())]),
    )
}

fn set(h: &mut HeaderMap, name: header::HeaderName, v: &str) {
    if let Ok(v) = HeaderValue::from_str(v) {
        h.insert(name, v);
    }
}

/// Keeps a transfer slot until the response body is sent.
fn hold(res: Response, slot: tokio::sync::OwnedSemaphorePermit) -> Response {
    use axum::body::HttpBody as _;
    use futures_util::StreamExt;
    let (parts, body) = res.into_parts();
    // A body already in memory needs no slot; a streamed one keeps it.
    if body.size_hint().exact().is_some() {
        return Response::from_parts(parts, body);
    }
    let stream = body.into_data_stream().map(move |c| {
        let _ = &slot;
        c
    });
    Response::from_parts(parts, axum::body::Body::from_stream(stream))
}

trait Mode0600 {
    fn mode_0600(&mut self) -> &mut Self;
}

impl Mode0600 for std::fs::OpenOptions {
    fn mode_0600(&mut self) -> &mut Self {
        use std::os::unix::fs::OpenOptionsExt;
        self.mode(0o600)
    }
}
