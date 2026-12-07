//! Go's outbox.go: push hints sent to each device's push service, retried
//! with backoff, and the hourly pruning that runs in the same loop.

use super::httpx::LogText;
use std::collections::HashSet;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use rusqlite::{params, params_from_iter, types::Value};

use super::App;
use super::goenc::now_unix;
use super::inbox::{EVENT_RETENTION, IDEMPOTENCY_RETENTION, record_event};
use super::urlx::GoUrl;

const OUTBOX_BATCH: i64 = 16;
const OUTBOX_CONCURRENCY: usize = 4;
const OUTBOX_LEASE: i64 = 60;
const OUTBOX_IDLE: Duration = Duration::from_secs(60);
const OUTBOX_PRUNE: i64 = 3600;
const RETRY_BASE: i64 = 30;
const RETRY_MAX: i64 = 3600;
const DELIVERY_WINDOW: i64 = 86400;
const PUSH_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_ENDPOINT_LEN: usize = 2048;
const ERR_ENDPOINT_GONE: &str = "push endpoint no longer exists";
const ERR_ENDPOINT_DENIED: &str = "push endpoint address is not allowed";

fn v4(a: u8, b: u8, c: u8, d: u8, bits: u32) -> (IpAddr, u32) {
    (IpAddr::V4(Ipv4Addr::new(a, b, c, d)), bits)
}

fn v6(segs: [u16; 8], bits: u32) -> (IpAddr, u32) {
    (IpAddr::V6(Ipv6Addr::from(segs)), bits)
}

fn in_prefix(addr: IpAddr, (net, bits): (IpAddr, u32)) -> bool {
    match (addr, net) {
        (IpAddr::V4(a), IpAddr::V4(n)) => {
            let mask = if bits == 0 {
                0
            } else {
                u32::MAX << (32 - bits)
            };
            u32::from(a) & mask == u32::from(n) & mask
        }
        (IpAddr::V6(a), IpAddr::V6(n)) => {
            let mask = if bits == 0 {
                0
            } else {
                u128::MAX << (128 - bits)
            };
            u128::from(a) & mask == u128::from(n) & mask
        }
        _ => false,
    }
}

/// Go's `publicAddr`: a globally routable unicast address.
pub fn public_addr(addr: IpAddr) -> bool {
    let addr = match addr {
        IpAddr::V6(a) => a.to_ipv4_mapped().map_or(addr, IpAddr::V4),
        a => a,
    };
    let global_unicast = match addr {
        IpAddr::V4(a) => {
            !(a.is_unspecified()
                || a.is_loopback()
                || a.is_multicast()
                || a.is_link_local()
                || a.is_broadcast())
        }
        IpAddr::V6(a) => {
            !(a.is_unspecified()
                || a.is_loopback()
                || a.is_multicast()
                || in_prefix(addr, v6([0xfe80, 0, 0, 0, 0, 0, 0, 0], 10)))
        }
    };
    let private = match addr {
        IpAddr::V4(a) => a.is_private(),
        IpAddr::V6(_) => in_prefix(addr, v6([0xfc00, 0, 0, 0, 0, 0, 0, 0], 7)),
    };
    if !global_unicast || private {
        return false;
    }
    let blocked = [
        v4(0, 0, 0, 0, 8),
        v4(100, 64, 0, 0, 10),
        v4(192, 0, 0, 0, 24),
        v4(192, 0, 2, 0, 24),
        v4(198, 18, 0, 0, 15),
        v4(198, 51, 100, 0, 24),
        v4(203, 0, 113, 0, 24),
        v4(240, 0, 0, 0, 4),
        v6([0x64, 0xff9b, 0, 0, 0, 0, 0, 0], 96),
        v6([0x64, 0xff9b, 1, 0, 0, 0, 0, 0], 48),
        v6([0x2001, 0, 0, 0, 0, 0, 0, 0], 32),
        v6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 0], 32),
        v6([0x2002, 0, 0, 0, 0, 0, 0, 0], 16),
    ];
    !blocked.iter().any(|p| in_prefix(addr, *p))
}

/// Go's `pushEndpointProblem`.
pub fn push_endpoint_problem(raw: &str, allow_private: bool) -> &'static str {
    if raw.is_empty() || raw.len() > MAX_ENDPOINT_LEN {
        return "The push endpoint must be a URL of at most 2048 characters.";
    }
    let bad = "The push endpoint must be an absolute URL without credentials or fragment.";
    let Ok(u) = GoUrl::parse(raw) else {
        return bad;
    };
    if u.host.is_empty()
        || u.hostname().is_empty()
        || u.user.is_some()
        || !u.fragment.is_empty()
        || !u.opaque.is_empty()
    {
        return bad;
    }
    if u.scheme != "https" && !(allow_private && u.scheme == "http") {
        return "The push endpoint must use HTTPS.";
    }
    if allow_private {
        return "";
    }
    let host = u
        .hostname()
        .strip_suffix('.')
        .unwrap_or(u.hostname())
        .to_ascii_lowercase();
    if host == "localhost" || host.ends_with(".localhost") {
        return "The push endpoint must be on a public network address.";
    }
    if let Some(addr) = parse_addr(&host)
        && !public_addr(addr)
    {
        return "The push endpoint must be on a public network address.";
    }
    ""
}

/// `netip.ParseAddr`: dotted IPv4, or IPv6 with an optional zone.
fn parse_addr(s: &str) -> Option<IpAddr> {
    let s = s.split_once('%').map_or(s, |(a, _)| a);
    s.parse().ok()
}

#[derive(Debug)]
struct Blocked;

impl std::fmt::Display for Blocked {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("destination address is not allowed")
    }
}

impl std::error::Error for Blocked {}

/// Go's `guardDial`: only public addresses are dialled once DNS answers.
struct Guard;

impl reqwest::dns::Resolve for Guard {
    fn resolve(&self, name: reqwest::dns::Name) -> reqwest::dns::Resolving {
        let host = name.as_str().to_string();
        Box::pin(async move {
            let addrs: Vec<SocketAddr> = tokio::net::lookup_host((host.as_str(), 0))
                .await?
                .filter(|a| public_addr(a.ip()))
                .collect();
            if addrs.is_empty() {
                return Err(Box::new(Blocked) as Box<dyn std::error::Error + Send + Sync>);
            }
            Ok(Box::new(addrs.into_iter()) as reqwest::dns::Addrs)
        })
    }
}

pub fn push_client(allow_private: bool) -> reqwest::Client {
    let mut b = reqwest::Client::builder()
        .timeout(PUSH_TIMEOUT)
        .connect_timeout(PUSH_TIMEOUT)
        .tcp_keepalive(Duration::from_secs(30))
        .pool_idle_timeout(Duration::from_secs(90))
        .pool_max_idle_per_host(16)
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none());
    if !allow_private {
        b = b.dns_resolver(Arc::new(Guard));
    }
    b.build().unwrap_or_default()
}

#[derive(Clone)]
struct Delivery {
    push_id: String,
    device_id: String,
    user_id: String,
    endpoint: String,
    attempts: i64,
    created: i64,
}

enum Sent {
    Status(u16),
    Blocked,
    Timeout,
    Unreachable,
}

fn delivery_error(s: &Sent) -> String {
    match s {
        Sent::Blocked => ERR_ENDPOINT_DENIED.into(),
        Sent::Timeout => "push service timed out".into(),
        Sent::Unreachable => "push service unreachable".into(),
        Sent::Status(n) => format!("push service returned HTTP {n}"),
    }
}

fn classify(e: &reqwest::Error) -> Sent {
    let mut src: Option<&(dyn std::error::Error + 'static)> = Some(e);
    while let Some(s) = src {
        if s.is::<Blocked>() {
            return Sent::Blocked;
        }
        src = s.source();
    }
    if e.is_timeout() {
        Sent::Timeout
    } else {
        Sent::Unreachable
    }
}

/// Go's `deliveryError(0, err)` for a send that failed.
pub fn send_problem(e: &reqwest::Error) -> String {
    delivery_error(&classify(e))
}

fn random_below(n: i64) -> i64 {
    if n <= 0 {
        return 0;
    }
    let b = super::goenc::random_bytes(8);
    (u64::from_le_bytes(b.try_into().unwrap_or([0; 8])) % n as u64) as i64
}

impl App {
    pub fn wake_outbox(&self) {
        self.outbox_wake.notify_one();
    }

    /// Go's `RunOutbox`.
    pub async fn run_outbox(self: Arc<Self>) {
        let mut last_prune = i64::MIN;
        loop {
            if self.is_stopping() {
                return;
            }
            let now = now_unix();
            if now.saturating_sub(last_prune) >= OUTBOX_PRUNE {
                if let Err(e) = self.prune_inbox() {
                    super::httpx::log_error("prune inbox", &e.log_text());
                }
                if let Err(e) = self.prune_uploads() {
                    super::httpx::log_error("prune uploads", &e.log_text());
                }
                if let Err(e) = self.prune_envelopes() {
                    super::httpx::log_error("prune envelopes", &e.log_text());
                }
                last_prune = now;
            }
            let result = self.deliver_due().await;
            if self.is_stopping() {
                return;
            }
            let wait = match result {
                Ok(w) => w,
                Err(e) => {
                    super::httpx::log_error("deliver push hints", &e.log_text());
                    Duration::from_secs(30)
                }
            };
            tokio::select! {
                () = self.outbox_wake.notified() => {}
                () = tokio::time::sleep(wait) => {}
                () = self.stopped() => return,
            }
        }
    }

    async fn deliver_due(self: &Arc<Self>) -> rusqlite::Result<Duration> {
        loop {
            let batch = self.claim_deliveries()?;
            let n = batch.len() as i64;
            let sem = Arc::new(tokio::sync::Semaphore::new(OUTBOX_CONCURRENCY));
            let mut tasks = Vec::new();
            for d in batch {
                let permit = sem.clone().acquire_owned().await;
                let app = self.clone();
                tasks.push(tokio::spawn(async move {
                    let _permit = permit;
                    // A send cut short by shutdown is not recorded; its lease
                    // runs out and it is retried after the restart.
                    let sent = tokio::select! {
                        sent = app.send_hint(&d) => sent,
                        () = app.stopped() => return,
                    };
                    if app.is_stopping() {
                        return;
                    }
                    if let Err(e) = app.record_delivery(&d, &sent) {
                        super::httpx::log(
                            "ERROR",
                            "record push delivery",
                            &[
                                ("push", &d.push_id),
                                ("device", &d.device_id),
                                ("error", &e.log_text()),
                            ],
                        );
                    }
                }));
            }
            for t in tasks {
                let _ = t.await;
            }
            if self.is_stopping() {
                return Ok(OUTBOX_IDLE);
            }
            if n < OUTBOX_BATCH {
                break;
            }
        }
        let next: Option<i64> = self.db().query_row(
            "SELECT min(next_attempt_at) FROM push_recipients WHERE state = 'pending'",
            [],
            |r| r.get(0),
        )?;
        let Some(next) = next else {
            return Ok(OUTBOX_IDLE);
        };
        let secs = (next - now_unix()).max(1);
        Ok(Duration::from_secs(secs as u64).min(OUTBOX_IDLE))
    }

    fn claim_deliveries(&self) -> rusqlite::Result<Vec<Delivery>> {
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let due: Vec<(Delivery, bool)> = {
            let mut st = tx.prepare(
                "SELECT r.push_id, r.device_id, p.user_id, coalesce(d.push_endpoint, ''),
		d.revoked_at IS NOT NULL, r.attempts, p.created_at
		FROM push_recipients r JOIN devices d ON d.id = r.device_id JOIN pushes p ON p.id = r.push_id
		WHERE r.state = 'pending' AND r.next_attempt_at <= ? ORDER BY r.next_attempt_at LIMIT ?",
            )?;
            st.query_map(params![now, OUTBOX_BATCH], |r| {
                Ok((
                    Delivery {
                        push_id: r.get(0)?,
                        device_id: r.get(1)?,
                        user_id: r.get(2)?,
                        endpoint: r.get(3)?,
                        attempts: r.get(5)?,
                        created: r.get(6)?,
                    },
                    r.get(4)?,
                ))
            })?
            .collect::<rusqlite::Result<_>>()?
        };
        let mut batch = Vec::new();
        let mut notify = HashSet::new();
        for (d, revoked) in due {
            let (update, mut args): (&str, Vec<Value>) = if revoked {
                ("state = 'cancelled', next_attempt_at = NULL", vec![])
            } else if d.endpoint.is_empty() {
                ("state = 'no_endpoint', next_attempt_at = NULL", vec![])
            } else {
                ("next_attempt_at = ?", vec![(now + OUTBOX_LEASE).into()])
            };
            args.push(d.push_id.clone().into());
            args.push(d.device_id.clone().into());
            tx.execute(
                &format!("UPDATE push_recipients SET {update} WHERE push_id = ? AND device_id = ?"),
                params_from_iter(args.iter()),
            )?;
            if revoked || d.endpoint.is_empty() {
                record_event(&tx, &d.user_id, "push.updated", &d.push_id, now)?;
                notify.insert(d.user_id.clone());
            } else {
                batch.push(d);
            }
        }
        tx.commit()?;
        drop(db);
        for u in notify {
            self.live.notify(&u);
        }
        Ok(batch)
    }

    /// Go's `sendHint`: the push ID only, never the note.
    async fn send_hint(&self, d: &Delivery) -> Sent {
        let body = format!(
            "{{\"push_id\":{}}}",
            serde_json::Value::String(d.push_id.clone())
        );
        let res = self
            .push_client
            .post(&d.endpoint)
            .header("content-type", "application/json")
            .header("ttl", DELIVERY_WINDOW.to_string())
            .header("urgency", "high")
            .body(body)
            .send()
            .await;
        match res {
            Ok(resp) => {
                let status = resp.status().as_u16();
                let _ = resp.bytes().await;
                Sent::Status(status)
            }
            Err(e) => classify(&e),
        }
    }

    fn record_delivery(&self, d: &Delivery, sent: &Sent) -> rusqlite::Result<()> {
        let now = now_unix();
        let attempts = d.attempts + 1;
        let mut clear_endpoint = false;
        let (update, args): (&str, Vec<Value>) = match sent {
            Sent::Status(s) if (200..300).contains(s) => (
                "state = 'sent', sent_at = ?, next_attempt_at = NULL, last_error = NULL",
                vec![now.into()],
            ),
            Sent::Status(404 | 410) => {
                clear_endpoint = true;
                (
                    "state = 'failed', next_attempt_at = NULL, last_error = ?",
                    vec![ERR_ENDPOINT_GONE.to_string().into()],
                )
            }
            Sent::Blocked => (
                "state = 'failed', next_attempt_at = NULL, last_error = ?",
                vec![delivery_error(sent).into()],
            ),
            Sent::Status(s) if *s != 429 && *s < 500 => (
                "state = 'failed', next_attempt_at = NULL, last_error = ?",
                vec![delivery_error(sent).into()],
            ),
            _ => {
                let mut delay = (RETRY_BASE << (attempts - 1).clamp(0, 10)).min(RETRY_MAX);
                delay += random_below(delay / 10);
                let next = now + delay;
                if next > d.created + DELIVERY_WINDOW {
                    (
                        "state = 'failed', next_attempt_at = NULL, last_error = ?",
                        vec![format!("{}; gave up after 24 hours", delivery_error(sent)).into()],
                    )
                } else {
                    (
                        "next_attempt_at = ?, last_error = ?",
                        vec![next.into(), delivery_error(sent).into()],
                    )
                }
            }
        };
        let mut db = self.db();
        let tx = db.transaction()?;
        let mut all: Vec<Value> = vec![attempts.into()];
        all.extend(args);
        all.push(d.push_id.clone().into());
        all.push(d.device_id.clone().into());
        let n = tx.execute(
            &format!(
                "UPDATE push_recipients SET attempts = ?, {update} WHERE push_id = ? AND device_id = ? AND state = 'pending'"
            ),
            params_from_iter(all.iter()),
        )?;
        if n == 0 {
            return Ok(());
        }
        if clear_endpoint {
            tx.execute(
                "UPDATE devices SET push_endpoint = NULL WHERE id = ? AND push_endpoint = ?",
                params![d.device_id, d.endpoint],
            )?;
        }
        record_event(&tx, &d.user_id, "push.updated", &d.push_id, now)?;
        tx.commit()?;
        drop(db);
        if !matches!(sent, Sent::Status(s) if *s < 300) {
            let status = match sent {
                Sent::Status(s) => s.to_string(),
                _ => "0".into(),
            };
            super::httpx::log(
                "WARN",
                "push hint not delivered",
                &[
                    ("push", &d.push_id),
                    ("device", &d.device_id),
                    ("attempt", &attempts.to_string()),
                    ("status", &status),
                    ("problem", &delivery_error(sent)),
                ],
            );
        }
        self.live.notify(&d.user_id);
        Ok(())
    }

    /// Go's `pruneInbox`.
    pub fn prune_inbox(&self) -> rusqlite::Result<()> {
        let now = now_unix();
        let mut db = self.db();
        let tx = db.transaction()?;
        let through: Option<i64> = tx.query_row(
            "SELECT max(seq) FROM events WHERE created_at <= ?",
            [now - EVENT_RETENTION],
            |r| r.get(0),
        )?;
        if let Some(through) = through {
            tx.execute("DELETE FROM events WHERE seq <= ?", [through])?;
            tx.execute(
                "INSERT INTO settings (key, value) VALUES (?, ?)
			ON CONFLICT (key) DO UPDATE SET value = excluded.value",
                params!["events_pruned_through", through.to_string()],
            )?;
        }
        tx.execute(
            "DELETE FROM pushes WHERE deleted_at <= ?",
            [now - EVENT_RETENTION],
        )?;
        tx.execute(
            "DELETE FROM idempotency_keys WHERE created_at <= ?",
            [now - IDEMPOTENCY_RETENTION],
        )?;
        tx.commit()
    }

    /// Go's `setPushEndpoint`.
    pub fn set_push_endpoint(
        &self,
        user_id: &str,
        device_id: &str,
        endpoint: &str,
    ) -> Result<(), super::Bad> {
        let value = (!endpoint.is_empty()).then_some(endpoint);
        let n = self.db().execute(
            "UPDATE devices SET push_endpoint = ?
		WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
            params![value, device_id, user_id],
        )?;
        if n == 0 {
            return Err(super::Bad::NotFound);
        }
        Ok(())
    }
}
