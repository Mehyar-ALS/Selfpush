//! Glue from the app to `selfpush-server`, which answers every route.

use std::collections::HashMap;

use axum::extract::Request;
use axum::response::Response;
use selfpush_server::port::{cli, web};

/// `route` is the route as wired (`*` here), `params` its path parameters.
pub async fn handle(_route: &str, _params: HashMap<String, String>, req: Request) -> Response {
    match crate::APP.get() {
        Some(app) => cli::answer(app.clone(), req).await,
        None => web::not_found(),
    }
}
