//! Go's devices.go: reading devices. Enrollment and the device API follow.

use rusqlite::{OptionalExtension, Row, params};

use super::auth::{Device, DeviceSettings};
use super::{App, Bad};

pub const DEVICE_COLUMNS: &str = "id, name, created_at, last_seen_at, push_endpoint IS NOT NULL, coalesce(color, ''), coalesce(settings, '')";

/// Go's `scanDevice`.
pub fn scan_device(r: &Row<'_>) -> rusqlite::Result<Device> {
    let settings: String = r.get(6)?;
    Ok(Device {
        id: r.get(0)?,
        name: r.get(1)?,
        created_at: r.get(2)?,
        last_seen_at: r.get(3)?,
        push_registered: r.get(4)?,
        color: r.get(5)?,
        // The server wrote it, so it parses; a broken row only hides the summary.
        settings: if settings.is_empty() {
            None
        } else {
            serde_json::from_str::<DeviceSettings>(&settings).ok()
        },
    })
}

impl App {
    pub fn list_devices(&self, user_id: &str) -> rusqlite::Result<Vec<Device>> {
        let db = self.db();
        let mut st = db.prepare(&format!(
            "SELECT {DEVICE_COLUMNS} FROM devices WHERE user_id = ? AND revoked_at IS NULL ORDER BY created_at, id"
        ))?;
        st.query_map([user_id], scan_device)?.collect()
    }

    pub fn get_device(&self, user_id: &str, id: &str) -> Result<Device, Bad> {
        self.db()
            .query_row(
                &format!("SELECT {DEVICE_COLUMNS} FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL"),
                params![id, user_id],
                scan_device,
            )
            .optional()?
            .ok_or(Bad::NotFound)
    }
}
