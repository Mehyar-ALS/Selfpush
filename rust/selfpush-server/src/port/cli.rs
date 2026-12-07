//! cmd/server/main.go, shared by `selfpush-rs` and the app's front door. It
//! loads the settings from the environment, opens the store, serves until
//! SIGINT or SIGTERM, and then drains open requests for up to 10 seconds.

use std::future::Future;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::Request;
use axum::response::Response;

use super::web::{self, Answer, App, httpx};

/// Answers a request with the Rust server alone.
pub async fn answer(app: Arc<App>, req: Request) -> Response {
    match app.serve(req).await {
        Answer::Done(res) => res,
        // Every route is answered in Rust; this would be a route Go has and Rust lacks.
        Answer::Original(_) => web::not_found(),
    }
}

/// Runs the program with its command-line arguments: no argument serves,
/// `healthcheck` asks a running server. `handle` answers each request.
pub fn main<H, F>(version: &'static str, handle: H)
where
    H: Fn(Arc<App>, Request) -> F + Clone + Send + Sync + 'static,
    F: Future<Output = Response> + Send + 'static,
{
    let args: Vec<String> = std::env::args().skip(1).collect();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build();
    // INFALLIBLE: building a runtime fails only when the OS refuses threads.
    let runtime = runtime.expect("a Tokio runtime");
    let result = runtime.block_on(async {
        match args.as_slice() {
            [] => run(version, handle).await,
            [a] if a == "healthcheck" => healthcheck().await,
            _ => Err("usage: app [healthcheck]".to_string()),
        }
    });
    if let Err(e) = result {
        httpx::log("ERROR", "application stopped", &[("error", &e)]);
        std::process::exit(1);
    }
}

async fn run<H, F>(version: &str, handle: H) -> Result<(), String>
where
    H: Fn(Arc<App>, Request) -> F + Clone + Send + Sync + 'static,
    F: Future<Output = Response> + Send + 'static,
{
    let app = App::from_env(version)?;
    let listener = tokio::net::TcpListener::bind(bind_addr(&app.cfg.listen_addr))
        .await
        .map_err(|e| format!("listen: {e}"))?;
    let local = listener.local_addr().map_err(|e| format!("listen: {e}"))?;
    httpx::log(
        "INFO",
        "server started",
        &[
            ("name", web::DISPLAY_NAME),
            ("version", version),
            ("listen", &local.to_string()),
            ("login", &app.cfg.login_mode),
        ],
    );
    let handler = {
        let app = app.clone();
        move |req: Request| {
            let app = app.clone();
            handle(app, req)
        }
    };
    let finished = web::serve::run(listener, handler, shutdown_signal(app.clone())).await;
    // Deliveries use the database, so let the outbox stop first.
    app.begin_shutdown();
    app.wait_outbox().await;
    if !finished {
        return Err("shutdown: context deadline exceeded".into());
    }
    httpx::log("INFO", "server stopped", &[]);
    Ok(())
}

/// Waits for SIGINT or SIGTERM, then stops the outbox (Go cancels its
/// context) and ends the live streams, as `RegisterOnShutdown(auth.CloseLive)`.
async fn shutdown_signal(app: Arc<App>) {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        let term = signal(SignalKind::terminate());
        // INFALLIBLE: installing a SIGTERM handler fails only outside a runtime.
        let mut term = term.expect("a SIGTERM handler");
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = term.recv() => {}
        }
    }
    #[cfg(not(unix))]
    let _ = tokio::signal::ctrl_c().await;
    app.begin_shutdown();
    app.live.close();
}

/// `net.Listen("tcp", addr)`: an empty host listens on every interface.
fn bind_addr(addr: &str) -> String {
    match addr.rsplit_once(':') {
        Some(("", port)) => format!("[::]:{port}"),
        _ => addr.to_string(),
    }
}

/// `app healthcheck`: asks /readyz on the listen address, for container checks.
async fn healthcheck() -> Result<(), String> {
    let mut addr = std::env::var("APP_LISTEN_ADDR").unwrap_or_default();
    if addr.is_empty() {
        addr = ":8080".into();
    }
    super::validate_listen_addr(addr.clone())?;
    let (host, port) = addr.rsplit_once(':').unwrap_or(("", ""));
    let host = host.trim_start_matches('[').trim_end_matches(']');
    let ip: Option<std::net::IpAddr> = host.parse().ok();
    let host = if host.is_empty() || ip.is_some_and(|i| i.is_unspecified()) {
        if !host.is_empty() && ip.is_some_and(|i| i.is_ipv6()) {
            "[::1]".to_string()
        } else {
            "127.0.0.1".to_string()
        }
    } else if host.contains(':') {
        format!("[{host}]")
    } else {
        host.to_string()
    };
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(3))
        .no_proxy()
        .build()
        .map_err(|e| e.to_string())?;
    let resp = client
        .get(format!("http://{host}:{port}/readyz"))
        .send()
        .await
        .map_err(|e| format!("healthcheck: {e}"))?;
    if resp.status() != reqwest::StatusCode::OK {
        return Err(format!(
            "healthcheck returned HTTP {}",
            resp.status().as_u16()
        ));
    }
    Ok(())
}
