//! Written by `rust-anything app lift`: every route is answered in Rust.

use std::collections::HashMap;

use axum::Router;
use axum::extract::Request;
use axum::response::Response;

mod selfpush_server;

pub fn router() -> Router {
    Router::new().fallback(fallback)
}

async fn fallback(req: Request) -> Response {
    selfpush_server::handle("*", HashMap::new(), req).await
}
