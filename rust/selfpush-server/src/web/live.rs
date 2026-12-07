//! Go's `liveHub`: change hints fanned out to open event streams. A hint
//! carries no data; a client that gets one reads /api/v1/events.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use tokio::sync::{Notify, watch};

const MAX_LIVE_PER_USER: usize = 16;

pub struct Sub {
    id: u64,
    pub user_id: String,
    pub device_id: String,
    pub session_hash: String,
    /// One pending hint at most, as Go's buffered channel of one.
    pub hint: Notify,
    done: watch::Sender<bool>,
}

impl Sub {
    fn close(&self) {
        self.done.send_replace(true);
    }

    /// Waits until the stream is closed.
    pub async fn closed(&self) {
        let mut rx = self.done.subscribe();
        let _ = rx.wait_for(|d| *d).await;
    }
}

#[derive(Default)]
struct State {
    closed: bool,
    users: HashMap<String, Vec<Arc<Sub>>>,
}

#[derive(Default)]
pub struct LiveHub {
    state: Mutex<State>,
    next: AtomicU64,
}

impl LiveHub {
    fn lock(&self) -> std::sync::MutexGuard<'_, State> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// None when the user has too many open streams or the server stops.
    pub fn subscribe(
        &self,
        user_id: &str,
        device_id: &str,
        session_hash: &str,
    ) -> Option<Arc<Sub>> {
        let mut s = self.lock();
        if s.closed || s.users.get(user_id).map_or(0, Vec::len) >= MAX_LIVE_PER_USER {
            return None;
        }
        let sub = Arc::new(Sub {
            id: self.next.fetch_add(1, Ordering::Relaxed),
            user_id: user_id.into(),
            device_id: device_id.into(),
            session_hash: session_hash.into(),
            hint: Notify::new(),
            done: watch::channel(false).0,
        });
        s.users.entry(user_id.into()).or_default().push(sub.clone());
        Some(sub)
    }

    pub fn unsubscribe(&self, sub: &Sub) {
        let mut s = self.lock();
        if let Some(subs) = s.users.get_mut(&sub.user_id) {
            subs.retain(|x| x.id != sub.id);
            if subs.is_empty() {
                s.users.remove(&sub.user_id);
            }
        }
        sub.close();
    }

    /// The user's devices that hold an open stream now.
    pub fn connected(&self, user_id: &str) -> std::collections::HashSet<String> {
        let s = self.lock();
        s.users
            .get(user_id)
            .into_iter()
            .flatten()
            .filter(|x| !x.device_id.is_empty())
            .map(|x| x.device_id.clone())
            .collect()
    }

    pub fn notify(&self, user_id: &str) {
        let s = self.lock();
        for sub in s.users.get(user_id).into_iter().flatten() {
            sub.hint.notify_one();
        }
    }

    fn close_where(&self, f: impl Fn(&Sub) -> bool) {
        let s = self.lock();
        for sub in s.users.values().flatten() {
            if f(sub) {
                sub.close();
            }
        }
    }

    pub fn close_device(&self, device_id: &str) {
        self.close_where(|s| s.device_id == device_id);
    }

    pub fn close_session(&self, hash: &str) {
        self.close_where(|s| !s.session_hash.is_empty() && s.session_hash == hash);
    }

    pub fn close_user(&self, user_id: &str, devices: bool) {
        self.close_where(|s| s.user_id == user_id && (devices || s.device_id.is_empty()));
    }

    pub fn close(&self) {
        self.lock().closed = true;
        self.close_where(|_| true);
    }
}
