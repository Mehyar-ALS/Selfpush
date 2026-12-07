//! Go's attachments.go: the parts the push code needs. Transfers follow.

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
                &[("upload", id), ("error", &e.to_string())],
            );
        }
        let _ = std::fs::remove_file(self.attachment_path(id));
    }
}
