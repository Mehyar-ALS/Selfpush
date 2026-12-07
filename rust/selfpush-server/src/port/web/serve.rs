//! Go's `http.Server` for the Rust server: HTTP/1.1 with the same limits as
//! cmd/server/main.go (5 s to read the headers, 15 s to read the whole
//! request, 15 s to write the response, 60 s idle between requests, 16 KiB of
//! headers), and per-connection deadlines a handler can move, as Go's
//! `http.ResponseController` does for uploads, downloads and the live stream.

use std::convert::Infallible;
use std::future::Future;
use std::io;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;

use axum::body::Body;
use axum::extract::ConnectInfo;
use axum::response::Response;
use hyper::body::{Frame, Incoming, SizeHint};
use hyper_util::rt::TokioIo;
use hyper_util::server::graceful::GracefulShutdown;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::net::TcpListener;
use tokio::time::{Instant, Sleep};

pub const READ_HEADER_TIMEOUT: Duration = Duration::from_secs(5);
pub const READ_TIMEOUT: Duration = Duration::from_secs(15);
pub const WRITE_TIMEOUT: Duration = Duration::from_secs(15);
pub const IDLE_TIMEOUT: Duration = Duration::from_secs(60);
/// `MaxHeaderBytes`, plus the 4096 bytes of slack Go's server allows.
const MAX_HEADER_BYTES: usize = (16 << 10) + 4096;
/// How long open requests may take to finish once shutdown starts.
pub const SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Clone, Copy, PartialEq)]
enum Phase {
    /// Reading a request's headers.
    Head,
    /// A handler has the request.
    Busy,
    /// Waiting for the next request.
    Idle,
}

struct State {
    phase: Phase,
    head_start: Instant,
    read: Option<Instant>,
    write: Option<Instant>,
}

/// One connection's deadlines, shared by its I/O and its requests. Handlers
/// reach it through `Req::conn`.
#[derive(Clone)]
pub struct ConnControl(Arc<Mutex<State>>);

impl ConnControl {
    fn new() -> Self {
        let now = Instant::now();
        ConnControl(Arc::new(Mutex::new(State {
            phase: Phase::Head,
            head_start: now,
            read: Some(now + READ_HEADER_TIMEOUT),
            write: None,
        })))
    }

    fn state(&self) -> std::sync::MutexGuard<'_, State> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// `SetReadDeadline`: `None` is Go's zero time, no deadline.
    pub fn set_read_deadline(&self, at: Option<Instant>) {
        self.state().read = at;
    }

    /// `SetWriteDeadline`.
    pub fn set_write_deadline(&self, at: Option<Instant>) {
        self.state().write = at;
    }

    /// The headers are read: the request has `ReadTimeout` from when its
    /// headers began, the response `WriteTimeout` from now.
    fn begin_request(&self) {
        let mut s = self.state();
        s.phase = Phase::Busy;
        s.read = Some(s.head_start + READ_TIMEOUT);
        s.write = Some(Instant::now() + WRITE_TIMEOUT);
    }

    /// The response is written: the connection may wait `IdleTimeout`.
    fn end_request(&self) {
        let mut s = self.state();
        if s.phase == Phase::Busy {
            s.phase = Phase::Idle;
            s.read = Some(Instant::now() + IDLE_TIMEOUT);
        }
    }

    /// Bytes arrived: on an idle connection they start the next request.
    fn bytes_read(&self) {
        let mut s = self.state();
        if s.phase == Phase::Idle {
            let now = Instant::now();
            s.phase = Phase::Head;
            s.head_start = now;
            s.read = Some(now + READ_HEADER_TIMEOUT);
        }
    }
}

fn timed_out() -> io::Error {
    io::Error::new(io::ErrorKind::TimedOut, "i/o timeout")
}

/// A connection whose reads and writes fail once their deadline passes.
struct DeadlineIo<T> {
    inner: T,
    ctl: ConnControl,
    read_timer: Pin<Box<Sleep>>,
    write_timer: Pin<Box<Sleep>>,
}

impl<T> DeadlineIo<T> {
    fn new(inner: T, ctl: ConnControl) -> Self {
        let far = Instant::now() + Duration::from_secs(86400 * 365);
        DeadlineIo {
            inner,
            ctl,
            read_timer: Box::pin(tokio::time::sleep_until(far)),
            write_timer: Box::pin(tokio::time::sleep_until(far)),
        }
    }
}

/// Fails at once past the deadline; otherwise arms `timer` for it, so a
/// pending operation wakes when it passes.
fn check(deadline: Option<Instant>, timer: &mut Pin<Box<Sleep>>, cx: &mut Context<'_>) -> bool {
    let Some(d) = deadline else {
        return false;
    };
    if Instant::now() >= d {
        return true;
    }
    if timer.deadline() != d {
        timer.as_mut().reset(d);
    }
    timer.as_mut().poll(cx).is_ready()
}

impl<T: AsyncRead + Unpin> AsyncRead for DeadlineIo<T> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let before = buf.filled().len();
        let this = &mut *self;
        match Pin::new(&mut this.inner).poll_read(cx, buf) {
            Poll::Ready(Ok(())) => {
                if buf.filled().len() > before {
                    this.ctl.bytes_read();
                }
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(e)) => Poll::Ready(Err(e)),
            Poll::Pending => {
                let deadline = this.ctl.state().read;
                if check(deadline, &mut this.read_timer, cx) {
                    Poll::Ready(Err(timed_out()))
                } else {
                    Poll::Pending
                }
            }
        }
    }
}

impl<T: AsyncWrite + Unpin> AsyncWrite for DeadlineIo<T> {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        let this = &mut *self;
        let deadline = this.ctl.state().write;
        if deadline.is_some_and(|d| Instant::now() >= d) {
            return Poll::Ready(Err(timed_out()));
        }
        match Pin::new(&mut this.inner).poll_write(cx, buf) {
            Poll::Pending if check(deadline, &mut this.write_timer, cx) => {
                Poll::Ready(Err(timed_out()))
            }
            other => other,
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        let this = &mut *self;
        let deadline = this.ctl.state().write;
        match Pin::new(&mut this.inner).poll_flush(cx) {
            Poll::Pending if check(deadline, &mut this.write_timer, cx) => {
                Poll::Ready(Err(timed_out()))
            }
            other => other,
        }
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

/// A response body that tells the connection when the response is done.
struct DoneBody {
    inner: Body,
    ctl: ConnControl,
}

impl hyper::body::Body for DoneBody {
    type Data = axum::body::Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Self::Data>, Self::Error>>> {
        Pin::new(&mut self.inner).poll_frame(cx)
    }

    fn is_end_stream(&self) -> bool {
        self.inner.is_end_stream()
    }

    fn size_hint(&self) -> SizeHint {
        self.inner.size_hint()
    }
}

impl Drop for DoneBody {
    fn drop(&mut self) {
        self.ctl.end_request();
    }
}

/// Serves `handler` on `listener` until `shutdown` resolves, then lets open
/// requests finish for up to `SHUTDOWN_TIMEOUT`, as Go's `Server.Shutdown`.
/// Returns false when they did not finish in time.
pub async fn run<H, F>(
    listener: TcpListener,
    handler: H,
    shutdown: impl Future<Output = ()>,
) -> bool
where
    H: Fn(axum::extract::Request) -> F + Clone + Send + Sync + 'static,
    F: Future<Output = Response> + Send + 'static,
{
    let mut builder = hyper::server::conn::http1::Builder::new();
    builder
        .max_buf_size(MAX_HEADER_BYTES)
        .timer(hyper_util::rt::TokioTimer::new())
        .header_read_timeout(None);
    let graceful = GracefulShutdown::new();
    tokio::pin!(shutdown);
    loop {
        let (tcp, addr) = tokio::select! {
            accepted = listener.accept() => match accepted {
                Ok(a) => a,
                // Go's Serve retries temporary accept errors after a pause.
                Err(_) => {
                    tokio::time::sleep(Duration::from_millis(5)).await;
                    continue;
                }
            },
            () = &mut shutdown => break,
        };
        let _ = tcp.set_nodelay(true);
        let ctl = ConnControl::new();
        let io = TokioIo::new(DeadlineIo::new(tcp, ctl.clone()));
        let handler = handler.clone();
        let service = hyper::service::service_fn(move |req: hyper::Request<Incoming>| {
            let ctl = ctl.clone();
            let handler = handler.clone();
            async move {
                ctl.begin_request();
                let mut req = req.map(Body::new);
                req.extensions_mut().insert(ConnectInfo::<SocketAddr>(addr));
                req.extensions_mut().insert(ctl.clone());
                let res = handler(req).await;
                Ok::<_, Infallible>(res.map(|b| DoneBody { inner: b, ctl }))
            }
        });
        let conn = graceful.watch(builder.serve_connection(io, service));
        tokio::spawn(async move {
            let _ = conn.await;
        });
    }
    tokio::time::timeout(SHUTDOWN_TIMEOUT, graceful.shutdown())
        .await
        .is_ok()
}

/// Go's `rollingWriter`: each chunk of `res` gets `idle` to be written.
pub fn rolling_write(res: Response, conn: Option<ConnControl>, idle: Duration) -> Response {
    let Some(ctl) = conn else {
        return res;
    };
    res.map(|inner| Body::new(RollingBody { inner, ctl, idle }))
}

struct RollingBody {
    inner: Body,
    ctl: ConnControl,
    idle: Duration,
}

impl hyper::body::Body for RollingBody {
    type Data = axum::body::Bytes;
    type Error = axum::Error;

    fn poll_frame(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<Frame<Self::Data>, Self::Error>>> {
        let frame = Pin::new(&mut self.inner).poll_frame(cx);
        if let Poll::Ready(Some(Ok(_))) = &frame {
            self.ctl
                .set_write_deadline(Some(Instant::now() + self.idle));
        }
        frame
    }

    fn is_end_stream(&self) -> bool {
        self.inner.is_end_stream()
    }

    fn size_hint(&self) -> SizeHint {
        self.inner.size_hint()
    }
}

/// Moves the read and write deadlines `idle` ahead on each `roll`, and
/// clears the read deadline when dropped, as Go's `rollingReader` with
/// `defer rc.SetReadDeadline(time.Time{})`. The write deadline moves too, so
/// the response can be written after a transfer longer than `WRITE_TIMEOUT`.
pub struct RollingRead(Option<ConnControl>, Duration);

impl RollingRead {
    pub fn new(conn: Option<ConnControl>, idle: Duration) -> Self {
        RollingRead(conn, idle)
    }

    pub fn roll(&self) {
        if let Some(c) = &self.0 {
            let deadline = Some(Instant::now() + self.1);
            c.set_read_deadline(deadline);
            c.set_write_deadline(deadline);
        }
    }
}

impl Drop for RollingRead {
    fn drop(&mut self) {
        if let Some(c) = &self.0 {
            c.set_read_deadline(None);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn rolling_read_moves_both_deadlines_and_clears_read() {
        let ctl = ConnControl::new();
        let before = Instant::now();
        {
            let roll = RollingRead::new(Some(ctl.clone()), Duration::from_secs(60));
            roll.roll();
            let s = ctl.state();
            for d in [s.read, s.write] {
                let d = d.expect("a deadline");
                assert!(d >= before + Duration::from_secs(60));
                assert!(d <= Instant::now() + Duration::from_secs(60));
            }
        }
        assert!(ctl.state().read.is_none());
    }

    #[tokio::test]
    async fn request_phases_set_go_timeouts() {
        let ctl = ConnControl::new();
        let head = ctl.state().head_start;
        assert_eq!(ctl.state().read, Some(head + READ_HEADER_TIMEOUT));
        ctl.begin_request();
        assert_eq!(ctl.state().read, Some(head + READ_TIMEOUT));
        assert!(ctl.state().write.is_some());
        ctl.end_request();
        assert!(ctl.state().phase == Phase::Idle);
        ctl.bytes_read();
        assert!(ctl.state().phase == Phase::Head);
    }
}
