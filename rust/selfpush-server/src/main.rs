//! The Rust Selfpush server: cmd/server/main.go. It loads the settings from the
//! environment, opens the store, serves until SIGINT or SIGTERM, and then
//! drains open requests for up to 10 seconds.

use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::{Request, State};
use axum::response::Response;
use selfpush_server::web::{self, Answer, App, httpx};

/// The release, set at build time with `SELFPUSH_VERSION`.
const VERSION: &str = match option_env!("SELFPUSH_VERSION") {
    Some(v) => v,
    None => "dev",
};

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("a Tokio runtime");
    let result = runtime.block_on(async {
        match args.as_slice() {
            [] => run().await,
            [a] if a == "healthcheck" => healthcheck().await,
            _ => Err("usage: app [healthcheck]".to_string()),
        }
    });
    if let Err(e) = result {
        httpx::log("ERROR", "application stopped", &[("error", &e)]);
        std::process::exit(1);
    }
}

async fn run() -> Result<(), String> {
    let app = App::from_env(VERSION)?;
    let listener = tokio::net::TcpListener::bind(bind_addr(&app.cfg.listen_addr))
        .await
        .map_err(|e| format!("listen: {e}"))?;
    let local = listener.local_addr().map_err(|e| format!("listen: {e}"))?;
    httpx::log(
        "INFO",
        "server started",
        &[
            ("name", web::DISPLAY_NAME),
            ("version", VERSION),
            ("listen", &local.to_string()),
            ("login", &app.cfg.login_mode),
        ],
    );
    let router = axum::Router::new()
        .fallback(answer)
        .with_state(app.clone());
    let serving = axum::serve(
        listener,
        router.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal(app.clone()));
    tokio::select! {
        served = std::future::IntoFuture::into_future(serving) => {
            served.map_err(|e| e.to_string())?;
        }
        () = async {
            shutdown_signal(app.clone()).await;
            tokio::time::sleep(Duration::from_secs(10)).await;
        } => {
            return Err("shutdown: context deadline exceeded".into());
        }
    }
    httpx::log("INFO", "server stopped", &[]);
    Ok(())
}

async fn answer(State(app): State<Arc<App>>, req: Request) -> Response {
    match app.serve(req).await {
        Answer::Done(res) => res,
        // Every route is answered in Rust; this would be a route Go has and Rust lacks.
        Answer::Original(_) => web::not_found(),
    }
}

/// Waits for SIGINT or SIGTERM, then ends the live streams, as Go's
/// `RegisterOnShutdown(auth.CloseLive)`.
async fn shutdown_signal(app: Arc<App>) {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{SignalKind, signal};
        let mut term = signal(SignalKind::terminate()).expect("a SIGTERM handler");
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = term.recv() => {}
        }
    }
    #[cfg(not(unix))]
    let _ = tokio::signal::ctrl_c().await;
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
    selfpush_server::port::validate_listen_addr(addr.clone())?;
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
