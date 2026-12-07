//! The Selfpush server: every request is answered by the Rust units.

mod units;

use std::sync::{Arc, LazyLock, OnceLock};

use selfpush_server::port::web::App;
use tower::ServiceExt;

/// The server, set when it starts; the units answer with it.
pub static APP: OnceLock<Arc<App>> = OnceLock::new();

/// The routes of every unit.
static ROUTER: LazyLock<axum::Router> = LazyLock::new(units::router);

/// The release, set at build time with `SELFPUSH_VERSION`.
const VERSION: &str = match option_env!("SELFPUSH_VERSION") {
    Some(v) => v,
    None => "dev",
};

fn main() {
    report_fallbacks();
    port_fallback();
    selfpush_server::port::cli::main(VERSION, |app, req| async move {
        let _ = APP.set(app);
        match ROUTER.clone().oneshot(req).await {
            Ok(res) => res,
            Err(never) => match never {},
        }
    });
}

/// Test runners start the app with only `PORT`. When `APP_LISTEN_ADDR` is not
/// set, `PORT` gives the listen address and the default public URL, on the
/// loopback interface. The Go server ignores `PORT`.
fn port_fallback() {
    let Ok(port) = std::env::var("PORT") else {
        return;
    };
    if std::env::var_os("APP_LISTEN_ADDR").is_some() {
        return;
    }
    // SAFETY: this runs first in `main`, before the runtime starts any thread.
    unsafe {
        std::env::set_var("APP_LISTEN_ADDR", format!("127.0.0.1:{port}"));
        if std::env::var_os("APP_PUBLIC_URL").is_none() {
            std::env::set_var("APP_PUBLIC_URL", format!("http://127.0.0.1:{port}"));
        }
    }
}

/// Tells `rust-anything app replay` that this build counts its fallbacks: it
/// has none, so the log it names stays empty.
fn report_fallbacks() {
    if let Some(path) = std::env::var_os("RUST_ANYTHING_FALLBACK_LOG") {
        let _ = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path);
    }
}
