mod original;
mod units;

use std::net::SocketAddr;

use axum::serve::ListenerExt;
use original::shutdown_signal;

/// The original server, for the requests the Rust units pass on.
pub static ORIGINAL: std::sync::OnceLock<original::Original> = std::sync::OnceLock::new();

#[tokio::main]
async fn main() {
    original::report_fallbacks();
    let original = original::Original::start().await;
    let _ = ORIGINAL.set(original.clone());
    // axum adds `Allow` when a method falls through to the original. The Go
    // server never sends it: its catch-all route answers every method.
    let app = axum::Router::new()
        .fallback_service(units::router().with_state(original.clone()))
        .layer(axum::middleware::map_response(
            |mut res: axum::response::Response| async move {
                res.headers_mut().remove(axum::http::header::ALLOW);
                res
            },
        ));
    let port = std::env::var("PORT")
        .ok()
        .and_then(|p| p.parse().ok())
        .unwrap_or(8080);
    let listener = tokio::net::TcpListener::bind(SocketAddr::from(([0, 0, 0, 0], port)))
        .await
        .expect("binding the port");
    let listener = listener.tap_io(|tcp| {
        let _ = tcp.set_nodelay(true);
    });
    let serving = axum::serve(
        listener,
        app.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal());
    tokio::select! {
        served = std::future::IntoFuture::into_future(serving) => served.expect("serving"),
        () = async {
            shutdown_signal().await;
            tokio::time::sleep(std::time::Duration::from_secs(10)).await;
        } => {}
    }
    original.stop();
}
