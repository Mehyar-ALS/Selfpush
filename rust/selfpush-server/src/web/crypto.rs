//! Go's crypto.go, crypto_http.go and envelopes.go: device keys, vouches,
//! pairing messages and end-to-end encrypted envelopes. The server stores
//! public keys and ciphertext only.

use super::httpx::LogText;
use std::collections::{HashMap, HashSet};

use axum::response::Response;
use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

use super::App;
use super::auth::Principal;
use super::goenc::{self, now_unix, rand_text};
use super::gojson;
use super::httpx::{self, Req, Resp};
use super::inbox::parse_int64;

const CRYPTO_KEY_SIZE: usize = 32;
const PAIRING_MESSAGE_LIFETIME: i64 = 600;
const PAIRING_MESSAGE_MAX_BYTES: usize = 2048;
const PAIRING_MESSAGES_PER_DEVICE: i64 = 8;
const VOUCH_SIGNATURE_SIZE: usize = 64;
const ENVELOPE_MESSAGE_ID_SIZE: usize = 16;
const ENVELOPE_MAX_BYTES: usize = 32 << 10;
const ENVELOPE_MAX_RECIPIENTS: usize = 64;
const ENVELOPE_LIST_LIMIT: i64 = 100;
const ENVELOPE_REQUEST_MAX_BYTES: usize = 4 << 20;

/// Why a crypto request was refused.
pub(super) enum Refused {
    NotFound,
    KeysRegistered,
    KeyInUse,
    KeysInvalid,
    NotReady,
    Invalid,
    MailboxFull,
    Duplicate,
    Conflict,
    Recipient(String),
    Db(rusqlite::Error),
}

impl From<rusqlite::Error> for Refused {
    fn from(e: rusqlite::Error) -> Self {
        Refused::Db(e)
    }
}

impl std::fmt::Display for Refused {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Refused::Db(e) => f.write_str(&super::store::go_sqlite_error(e)),
            Refused::Recipient(id) => write!(f, "device {id} can't receive encrypted envelopes"),
            _ => f.write_str("crypto request refused"),
        }
    }
}

fn b64(data: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(data)
}

/// Go's `decodeCanonicalBase64URL`.
fn decode_canonical(value: &str) -> Option<Vec<u8>> {
    let data = base64::engine::GeneralPurpose::new(
        &base64::alphabet::URL_SAFE,
        base64::engine::GeneralPurposeConfig::new()
            .with_encode_padding(false)
            .with_decode_padding_mode(base64::engine::DecodePaddingMode::RequireNone)
            .with_decode_allow_trailing_bits(false),
    )
    .decode(value)
    .ok()?;
    (b64(&data) == value).then_some(data)
}

fn decode_public_key(value: &str) -> Option<Vec<u8>> {
    decode_canonical(value).filter(|k| k.len() == CRYPTO_KEY_SIZE)
}

fn crypto_key_id(key: &[u8]) -> String {
    goenc::hex(&goenc::sha256(key))
}

/// Go's `activeCryptoDevice`: (active, ready).
fn active_crypto_device(
    tx: &Connection,
    user_id: &str,
    device_id: &str,
) -> rusqlite::Result<(bool, bool)> {
    let ready: Option<bool> = tx
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM device_crypto_keys WHERE device_id = d.id)
		FROM devices d WHERE d.id = ? AND d.user_id = ? AND d.revoked_at IS NULL",
            params![device_id, user_id],
            |r| r.get(0),
        )
        .optional()?;
    Ok(ready.map_or((false, false), |r| (true, r)))
}

/// Go's `envelopeRequestHash`.
fn envelope_request_hash(expires_at: i64, items: &[(String, Vec<u8>)]) -> Vec<u8> {
    let mut sorted: Vec<&(String, Vec<u8>)> = items.iter().collect();
    sorted.sort_by(|a, b| a.0.cmp(&b.0));
    let mut data = expires_at.to_be_bytes().to_vec();
    for (to, body) in sorted {
        data.extend_from_slice(&(to.len() as u32).to_be_bytes());
        data.extend_from_slice(to.as_bytes());
        data.extend_from_slice(&(body.len() as u32).to_be_bytes());
        data.extend_from_slice(body);
    }
    goenc::sha256(&data)
}

struct CryptoDevice {
    id: String,
    name: String,
    created_at: i64,
    encryption: Option<Vec<u8>>,
    signing: Option<Vec<u8>>,
    vouches: Vec<(String, Vec<u8>)>,
}

#[derive(Serialize)]
struct VouchJson {
    by: String,
    signature: String,
}

#[derive(Serialize)]
struct CryptoDeviceJson {
    id: String,
    name: String,
    created_at: String,
    crypto_ready: bool,
    #[serde(skip_serializing_if = "String::is_empty")]
    encryption_key_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    encryption_public_key: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    signing_key_id: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    signing_public_key: String,
    vouches: Vec<VouchJson>,
}

impl App {
    /// Go's `cryptoDevicePrincipal`: only an enrolled device.
    fn crypto_device(&self, r: &Req) -> Result<Principal, Response> {
        let p = self.authenticate_api(r)?;
        if p.device.is_none() {
            return Err(Resp::new().error(
                403,
                "FORBIDDEN",
                "Use an enrolled device credential for this action",
            ));
        }
        Ok(p)
    }

    fn register_crypto_keys(
        &self,
        user_id: &str,
        device_id: &str,
        enc: &[u8],
        sig: &[u8],
    ) -> Result<(), Refused> {
        if enc == sig {
            return Err(Refused::KeysInvalid);
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        let active: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM devices WHERE id = ? AND user_id = ? AND revoked_at IS NULL)",
            params![device_id, user_id],
            |r| r.get(0),
        )?;
        if !active {
            return Err(Refused::NotFound);
        }
        let existing: Option<(Vec<u8>, Vec<u8>)> = tx
            .query_row(
                "SELECT encryption_public_key, signing_public_key
		FROM device_crypto_keys WHERE device_id = ?",
                [device_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        if let Some((e, s)) = existing {
            if e != enc || s != sig {
                return Err(Refused::KeysRegistered);
            }
            tx.commit()?;
            return Ok(());
        }
        let in_use: bool = tx.query_row(
            "SELECT EXISTS(
		SELECT 1 FROM device_crypto_keys
		WHERE device_id <> ? AND (
			encryption_public_key IN (?, ?) OR signing_public_key IN (?, ?)
		)
	)",
            params![device_id, enc, sig, enc, sig],
            |r| r.get(0),
        )?;
        if in_use {
            return Err(Refused::KeyInUse);
        }
        tx.execute(
            "INSERT INTO device_crypto_keys
		(device_id, encryption_public_key, signing_public_key, created_at) VALUES (?, ?, ?, ?)",
            params![device_id, enc, sig, now_unix()],
        )?;
        tx.commit()?;
        Ok(())
    }

    fn crypto_roster(&self, user_id: &str) -> Result<(String, Vec<CryptoDevice>), Refused> {
        let mut db = self.db();
        let tx = db.transaction()?;
        let get = |tx: &Connection| -> rusqlite::Result<Option<String>> {
            tx.query_row(
                "SELECT value FROM settings WHERE key = 'crypto_server_instance_id'",
                [],
                |r| r.get(0),
            )
            .optional()
        };
        let instance = match get(&tx)? {
            Some(v) => v,
            None => {
                tx.execute(
                    "INSERT INTO settings (key, value) VALUES ('crypto_server_instance_id', ?)
			ON CONFLICT (key) DO NOTHING",
                    [rand_text()],
                )?;
                get(&tx)?.ok_or(Refused::Db(rusqlite::Error::QueryReturnedNoRows))?
            }
        };
        if instance.is_empty() {
            return Err(Refused::Db(rusqlite::Error::InvalidQuery));
        }
        let mut devices: Vec<CryptoDevice> = {
            let mut st = tx.prepare(
                "SELECT d.id, d.name, d.created_at,
		k.encryption_public_key, k.signing_public_key
		FROM devices d LEFT JOIN device_crypto_keys k ON k.device_id = d.id
		WHERE d.user_id = ? AND d.revoked_at IS NULL
		ORDER BY d.created_at, d.id",
            )?;
            st.query_map([user_id], |r| {
                Ok(CryptoDevice {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    created_at: r.get(2)?,
                    encryption: r.get(3)?,
                    signing: r.get(4)?,
                    vouches: Vec::new(),
                })
            })?
            .collect::<rusqlite::Result<_>>()?
        };
        let index: HashMap<String, usize> = devices
            .iter()
            .enumerate()
            .map(|(i, d)| (d.id.clone(), i))
            .collect();
        {
            let mut st = tx.prepare(
                "SELECT v.subject_device_id, v.voucher_device_id, v.signature
		FROM device_vouches v
		JOIN devices s ON s.id = v.subject_device_id
		JOIN devices b ON b.id = v.voucher_device_id
		WHERE s.user_id = ? AND b.user_id = s.user_id
			AND s.revoked_at IS NULL AND b.revoked_at IS NULL
		ORDER BY v.subject_device_id, v.voucher_device_id",
            )?;
            let rows = st.query_map([user_id], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Vec<u8>>(2)?,
                ))
            })?;
            for row in rows {
                let (subject, voucher, sig) = row?;
                if let Some(&i) = index.get(&subject) {
                    devices[i].vouches.push((voucher, sig));
                }
            }
        }
        tx.commit()?;
        Ok((instance, devices))
    }

    fn store_vouch(
        &self,
        user_id: &str,
        voucher: &str,
        subject: &str,
        sig: &[u8],
    ) -> Result<(), Refused> {
        if voucher == subject || sig.len() != VOUCH_SIGNATURE_SIZE {
            return Err(Refused::Invalid);
        }
        let mut db = self.db();
        let tx = db.transaction()?;
        for id in [voucher, subject] {
            let (active, ready) = active_crypto_device(&tx, user_id, id)?;
            if !active {
                return Err(Refused::NotFound);
            }
            if !ready {
                return Err(Refused::NotReady);
            }
        }
        tx.execute(
            "INSERT INTO device_vouches
		(subject_device_id, voucher_device_id, signature, created_at) VALUES (?, ?, ?, ?)
		ON CONFLICT (subject_device_id, voucher_device_id) DO UPDATE SET signature = excluded.signature",
            params![subject, voucher, sig, now_unix()],
        )?;
        tx.commit()?;
        Ok(())
    }

    fn send_pairing_message(
        &self,
        user_id: &str,
        sender: &str,
        recipient: &str,
        body: &[u8],
    ) -> Result<(), Refused> {
        if sender == recipient || body.is_empty() || body.len() > PAIRING_MESSAGE_MAX_BYTES {
            return Err(Refused::Invalid);
        }
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        tx.execute("DELETE FROM pairing_messages WHERE expires_at <= ?", [now])?;
        let (active, _) = active_crypto_device(&tx, user_id, recipient)?;
        if !active {
            return Err(Refused::NotFound);
        }
        let waiting: i64 = tx.query_row(
            "SELECT COUNT(*) FROM pairing_messages WHERE recipient_device_id = ?",
            [recipient],
            |r| r.get(0),
        )?;
        if waiting >= PAIRING_MESSAGES_PER_DEVICE {
            return Err(Refused::MailboxFull);
        }
        tx.execute(
            "INSERT INTO pairing_messages
		(sender_device_id, recipient_device_id, body, created_at, expires_at) VALUES (?, ?, ?, ?, ?)",
            params![sender, recipient, body, now, now + PAIRING_MESSAGE_LIFETIME],
        )?;
        tx.commit()?;
        Ok(())
    }

    fn take_pairing_messages(
        &self,
        device_id: &str,
    ) -> rusqlite::Result<Vec<(i64, String, Vec<u8>)>> {
        let mut db = self.db();
        let tx = db.transaction()?;
        tx.execute(
            "DELETE FROM pairing_messages WHERE expires_at <= ?",
            [now_unix()],
        )?;
        let mut messages: Vec<(i64, String, Vec<u8>)> = {
            let mut st = tx.prepare(
                "DELETE FROM pairing_messages WHERE recipient_device_id = ?
		RETURNING id, sender_device_id, body",
            )?;
            st.query_map([device_id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?
                .collect::<rusqlite::Result<_>>()?
        };
        tx.commit()?;
        messages.sort_by_key(|m| m.0);
        Ok(messages)
    }

    fn send_envelopes(
        &self,
        user_id: &str,
        sender: &str,
        message_id: &[u8],
        expires_at: i64,
        items: &[(String, Vec<u8>)],
    ) -> Result<Vec<String>, Refused> {
        let now = now_unix();
        if message_id.len() != ENVELOPE_MESSAGE_ID_SIZE
            || items.is_empty()
            || items.len() > ENVELOPE_MAX_RECIPIENTS
            || expires_at <= now
            || expires_at > now + self.cfg.envelope_retention_secs
        {
            return Err(Refused::Invalid);
        }
        let mut seen = HashSet::new();
        for (to, body) in items {
            if to == sender
                || !seen.insert(to.as_str())
                || body.is_empty()
                || body.len() > ENVELOPE_MAX_BYTES
            {
                return Err(Refused::Invalid);
            }
        }
        let hash = envelope_request_hash(expires_at, items);
        let mut db = self.db();
        let tx = db.transaction()?;
        tx.execute(
            "DELETE FROM envelope_sends WHERE sender_device_id = ? AND message_id = ? AND expires_at <= ?",
            params![sender, message_id, now],
        )?;
        let existing: Option<Vec<u8>> = tx
            .query_row(
                "SELECT request_sha256 FROM envelope_sends WHERE sender_device_id = ? AND message_id = ?",
                params![sender, message_id],
                |r| r.get(0),
            )
            .optional()?;
        match existing {
            Some(h) if h == hash => return Err(Refused::Duplicate),
            Some(_) => return Err(Refused::Conflict),
            None => {}
        }
        if !active_crypto_device(&tx, user_id, sender)?.1 {
            return Err(Refused::NotReady);
        }
        let mut endpoints = Vec::new();
        for (to, _) in items {
            let (active, ready) = active_crypto_device(&tx, user_id, to)?;
            if !active || !ready {
                return Err(Refused::Recipient(to.clone()));
            }
            let endpoint: String = tx.query_row(
                "SELECT coalesce(push_endpoint, '') FROM devices WHERE id = ?",
                [to],
                |r| r.get(0),
            )?;
            if !endpoint.is_empty() {
                endpoints.push(endpoint);
            }
        }
        tx.execute(
            "INSERT INTO envelope_sends (sender_device_id, message_id, request_sha256, expires_at)
		VALUES (?, ?, ?, ?)",
            params![sender, message_id, hash, expires_at],
        )?;
        for (to, body) in items {
            tx.execute(
                "INSERT INTO envelopes
			(sender_device_id, recipient_device_id, message_id, body, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
                params![sender, to, message_id, body, now, expires_at],
            )?;
        }
        tx.commit()?;
        Ok(endpoints)
    }

    fn crypto_wake_endpoints(&self, user_id: &str, except: &str) -> rusqlite::Result<Vec<String>> {
        let db = self.db();
        let mut st = db.prepare(
            "SELECT d.push_endpoint FROM devices d
		JOIN device_crypto_keys k ON k.device_id = d.id
		WHERE d.user_id = ? AND d.id != ? AND d.revoked_at IS NULL AND d.push_endpoint IS NOT NULL
		ORDER BY d.id",
        )?;
        st.query_map(params![user_id, except], |r| r.get(0))?
            .collect()
    }

    /// Go's `wakeDevices`: an empty push to each endpoint, in the background.
    fn wake_devices(&self, endpoints: Vec<String>) {
        let Ok(rt) = tokio::runtime::Handle::try_current() else {
            return;
        };
        for endpoint in endpoints {
            let client = self.push_client.clone();
            rt.spawn(async move {
                let res = client
                    .post(&endpoint)
                    .header("content-type", "application/json")
                    .header("ttl", "86400")
                    .header("urgency", "high")
                    .body("{}")
                    .send()
                    .await;
                if let Err(e) = res {
                    let problem = super::outbox::send_problem(&e);
                    httpx::log("WARN", "wake device for envelope", &[("error", &problem)]);
                }
            });
        }
    }

    /// Go's `pruneEnvelopes`.
    pub fn prune_envelopes(&self) -> rusqlite::Result<()> {
        let now = now_unix();
        let db = self.db();
        for q in [
            "DELETE FROM envelopes WHERE expires_at <= ?",
            "DELETE FROM envelope_sends WHERE expires_at <= ?",
            "DELETE FROM pairing_messages WHERE expires_at <= ?",
        ] {
            db.execute(q, [now])?;
        }
        Ok(())
    }

    /// `GET /api/v1/crypto/roster`.
    pub(super) fn api_crypto_roster(&self, r: &Req) -> Response {
        let p = match self.crypto_device(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let (instance, devices) = match self.crypto_roster(&p.user.id) {
            Ok(x) => x,
            Err(e) => return Resp::new().server_error("load crypto device roster", e),
        };
        let devices: Vec<CryptoDeviceJson> = devices
            .into_iter()
            .map(|d| {
                let mut item = CryptoDeviceJson {
                    id: d.id,
                    name: d.name,
                    created_at: goenc::rfc3339(d.created_at),
                    crypto_ready: false,
                    encryption_key_id: String::new(),
                    encryption_public_key: String::new(),
                    signing_key_id: String::new(),
                    signing_public_key: String::new(),
                    vouches: d
                        .vouches
                        .iter()
                        .map(|(by, sig)| VouchJson {
                            by: by.clone(),
                            signature: b64(sig),
                        })
                        .collect(),
                };
                if let (Some(e), Some(s)) = (&d.encryption, &d.signing)
                    && !e.is_empty()
                    && !s.is_empty()
                {
                    item.crypto_ready = true;
                    item.encryption_key_id = crypto_key_id(e);
                    item.encryption_public_key = b64(e);
                    item.signing_key_id = crypto_key_id(s);
                    item.signing_public_key = b64(s);
                }
                item
            })
            .collect();
        #[derive(Serialize)]
        struct Out {
            devices: Vec<CryptoDeviceJson>,
            server_instance_id: String,
        }
        Resp::new().json(
            200,
            &Out {
                devices,
                server_instance_id: instance,
            },
        )
    }

    /// Go's `decodeOneJSON` with the 8 KiB form limit.
    async fn one_json(r: &mut Req, message: &str) -> Result<gojson::Obj, Response> {
        let body = r.body_bytes(super::auth::MAX_FORM_BYTES).await;
        body.ok()
            .and_then(|b| gojson::decode_one(&b).ok())
            .ok_or_else(|| Resp::new().error(400, "INVALID_REQUEST", message))
    }

    /// `PUT /api/v1/devices/{id}/crypto-keys`.
    pub(super) async fn api_register_crypto_keys(&self, mut r: Req) -> Response {
        let p = match self.crypto_device(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        if device_id != r.param("id") {
            return Resp::new().error(
                403,
                "FORBIDDEN",
                "A device can register keys only for itself",
            );
        }
        let message = "Send one JSON object with both public keys as unpadded base64url";
        let o = match Self::one_json(&mut r, message).await {
            Ok(o) => o,
            Err(resp) => return resp,
        };
        let (Ok(e), Ok(s)) = (o.str("encryption_public_key"), o.str("signing_public_key")) else {
            return Resp::new().error(400, "INVALID_REQUEST", message);
        };
        let (Some(enc), Some(sig)) = (decode_public_key(&e), decode_public_key(&s)) else {
            return Resp::new().error(
                400,
                "INVALID_PUBLIC_KEY",
                "Each public key must be 32 bytes in unpadded base64url",
            );
        };
        match self.register_crypto_keys(&p.user.id, &device_id, &enc, &sig) {
            Err(Refused::KeysInvalid) => Resp::new().error(
                400,
                "INVALID_PUBLIC_KEY",
                "Encryption and signing keys must be different",
            ),
            Err(Refused::NotFound) => {
                Resp::new().error(404, "NOT_FOUND", "Active device not found")
            }
            Err(Refused::KeyInUse) => Resp::new().error(
                409,
                "CRYPTO_KEY_IN_USE",
                "A different device already registered one of these keys",
            ),
            Err(Refused::KeysRegistered) => Resp::new().error(
                409,
                "CRYPTO_KEYS_ALREADY_REGISTERED",
                "Revoke and re-enroll the device to replace its keys",
            ),
            Err(e) => Resp::new().server_error("register device crypto keys", e),
            Ok(()) => Resp::new().status(204),
        }
    }

    /// `PUT /api/v1/crypto/vouches/{subject}`.
    pub(super) async fn api_vouch(&self, mut r: Req) -> Response {
        let p = match self.crypto_device(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        let message = "Send one JSON object with the signature";
        let o = match Self::one_json(&mut r, message).await {
            Ok(o) => o,
            Err(resp) => return resp,
        };
        let Ok(sig) = o.str("signature") else {
            return Resp::new().error(400, "INVALID_REQUEST", message);
        };
        let Some(sig) = decode_canonical(&sig).filter(|s| s.len() == VOUCH_SIGNATURE_SIZE) else {
            return Resp::new().error(
                400,
                "INVALID_SIGNATURE",
                "The signature must be 64 bytes in unpadded base64url",
            );
        };
        match self.store_vouch(&p.user.id, &device_id, &r.param("subject"), &sig) {
            Err(Refused::Invalid) => {
                Resp::new().error(400, "INVALID_REQUEST", "A device can't vouch for itself")
            }
            Err(Refused::NotFound) => {
                Resp::new().error(404, "NOT_FOUND", "Active device not found")
            }
            Err(Refused::NotReady) => {
                Resp::new().error(409, "CRYPTO_NOT_READY", "Both devices need registered keys")
            }
            Err(e) => Resp::new().server_error("store device vouch", e),
            Ok(()) => {
                let endpoints = self
                    .crypto_wake_endpoints(&p.user.id, &device_id)
                    .unwrap_or_else(|e| {
                        httpx::log(
                            "WARN",
                            "find devices to wake for a vouch",
                            &[("error", &e.log_text())],
                        );
                        Vec::new()
                    });
                self.live.notify(&p.user.id);
                self.wake_devices(endpoints);
                Resp::new().status(204)
            }
        }
    }

    /// `POST /api/v1/crypto/pairing-messages`.
    pub(super) async fn api_send_pairing_message(&self, mut r: Req) -> Response {
        let p = match self.crypto_device(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        let message = "Send one JSON object with the recipient and body";
        let o = match Self::one_json(&mut r, message).await {
            Ok(o) => o,
            Err(resp) => return resp,
        };
        let (Ok(to), Ok(body)) = (o.str("to"), o.str("body")) else {
            return Resp::new().error(400, "INVALID_REQUEST", message);
        };
        let Some(body) = decode_canonical(&body)
            .filter(|b| !b.is_empty() && b.len() <= PAIRING_MESSAGE_MAX_BYTES)
        else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "The body must be 1 to 2048 bytes in unpadded base64url",
            );
        };
        match self.send_pairing_message(&p.user.id, &device_id, &to, &body) {
            Err(Refused::Invalid) => Resp::new().error(
                400,
                "INVALID_REQUEST",
                "A device can't send a pairing message to itself",
            ),
            Err(Refused::NotFound) => {
                Resp::new().error(404, "NOT_FOUND", "Active device not found")
            }
            Err(Refused::MailboxFull) => Resp::new().error(
                429,
                "PAIRING_MAILBOX_FULL",
                "Too many pairing messages are waiting for that device",
            ),
            Err(e) => Resp::new().server_error("send pairing message", e),
            Ok(()) => Resp::new().status(204),
        }
    }

    /// `GET /api/v1/crypto/pairing-messages`.
    pub(super) fn api_take_pairing_messages(&self, r: &Req) -> Response {
        let p = match self.crypto_device(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        match self.take_pairing_messages(&device_id) {
            Err(e) => Resp::new().server_error("take pairing messages", e),
            Ok(messages) => {
                #[derive(Serialize)]
                struct M {
                    from: String,
                    body: String,
                }
                #[derive(Serialize)]
                struct Out {
                    messages: Vec<M>,
                }
                let messages = messages
                    .into_iter()
                    .map(|(_, from, body)| M {
                        from,
                        body: b64(&body),
                    })
                    .collect();
                Resp::new().json(200, &Out { messages })
            }
        }
    }

    /// `POST /api/v1/crypto/envelopes`.
    pub(super) async fn api_send_envelopes(&self, mut r: Req) -> Response {
        let p = match self.crypto_device(&r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        let bad = || {
            Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send one JSON object with the message ID, expiry and envelopes",
            )
        };
        let body = r.body_bytes(ENVELOPE_REQUEST_MAX_BYTES).await;
        let parsed = body.ok().and_then(|b| {
            let o = gojson::decode_one(&b).ok()?;
            let items = o
                .objects("envelopes")
                .ok()?
                .iter()
                .map(|e| Some((e.str("to").ok()?, e.str("body").ok()?)))
                .collect::<Option<Vec<_>>>()?;
            Some((o.str("message_id").ok()?, o.int("expires_at").ok()?, items))
        });
        let Some((message_id, expires_at, raw_items)) = parsed else {
            return bad();
        };
        let Some(message_id) = decode_canonical(&message_id) else {
            return Resp::new().error(
                400,
                "INVALID_REQUEST",
                "The message ID must be 16 bytes in unpadded base64url",
            );
        };
        let mut items = Vec::with_capacity(raw_items.len());
        for (to, body) in raw_items {
            let Some(body) = decode_canonical(&body) else {
                return Resp::new().error(
                    400,
                    "INVALID_REQUEST",
                    "Each envelope body must be unpadded base64url",
                );
            };
            items.push((to, body));
        }
        match self.send_envelopes(&p.user.id, &device_id, &message_id, expires_at, &items) {
            Err(Refused::Duplicate) => Resp::new().status(204),
            Err(Refused::Invalid) => Resp::new().error(
                400,
                "INVALID_REQUEST",
                "Send 1 to 64 envelopes of up to 32 KiB to distinct other devices, expiring within the retention period",
            ),
            Err(Refused::Conflict) => Resp::new().error(
                409,
                "ENVELOPE_CONFLICT",
                "This message ID was already used for a different send",
            ),
            Err(Refused::NotReady) => Resp::new().error(409, "CRYPTO_NOT_READY", "This device has no registered keys"),
            Err(Refused::Recipient(id)) => Resp::new().error(
                409,
                "RECIPIENT_UNAVAILABLE",
                &format!("Device {id} is not an active device with registered keys; nothing was stored"),
            ),
            Err(e) => Resp::new().server_error("store envelopes", e),
            Ok(endpoints) => {
                self.live.notify(&p.user.id);
                self.wake_devices(endpoints);
                Resp::new().status(204)
            }
        }
    }

    /// `GET /api/v1/crypto/envelopes`.
    pub(super) fn api_list_envelopes(&self, r: &Req) -> Response {
        let p = match self.crypto_device(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        #[derive(Serialize)]
        struct E {
            id: i64,
            from: String,
            message_id: String,
            expires_at: i64,
            body: String,
        }
        let rows: rusqlite::Result<Vec<E>> = (|| {
            let db = self.db();
            let mut st = db.prepare(
                "SELECT id, sender_device_id, message_id, expires_at, body FROM envelopes
		WHERE recipient_device_id = ? AND expires_at > ? ORDER BY id LIMIT ?",
            )?;
            st.query_map(params![device_id, now_unix(), ENVELOPE_LIST_LIMIT], |r| {
                Ok(E {
                    id: r.get(0)?,
                    from: r.get(1)?,
                    message_id: b64(&r.get::<_, Vec<u8>>(2)?),
                    expires_at: r.get(3)?,
                    body: b64(&r.get::<_, Vec<u8>>(4)?),
                })
            })?
            .collect()
        })();
        match rows {
            Err(e) => Resp::new().server_error("list envelopes", e),
            Ok(envelopes) => {
                #[derive(Serialize)]
                struct Out {
                    envelopes: Vec<E>,
                }
                Resp::new().json(200, &Out { envelopes })
            }
        }
    }

    /// `DELETE /api/v1/crypto/envelopes/{id}`.
    pub(super) fn api_ack_envelope(&self, r: &Req) -> Response {
        let p = match self.crypto_device(r) {
            Ok(p) => p,
            Err(resp) => return resp,
        };
        let device_id = p.device.as_ref().map(|d| d.id.clone()).unwrap_or_default();
        let Some(id) = parse_int64(&r.param("id")).filter(|&id| id > 0) else {
            return Resp::new().error(404, "NOT_FOUND", "Envelope not found");
        };
        let n = self.db().execute(
            "DELETE FROM envelopes WHERE id = ? AND recipient_device_id = ?",
            params![id, device_id],
        );
        match n {
            Err(e) => Resp::new().server_error("acknowledge envelope", e),
            Ok(0) => Resp::new().error(404, "NOT_FOUND", "Envelope not found"),
            Ok(_) => Resp::new().status(204),
        }
    }
}
