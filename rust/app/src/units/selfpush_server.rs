//! Glue from the front door to `selfpush-server`'s HTTP handlers.

use std::collections::HashMap;
use std::sync::OnceLock;

use axum::extract::{Request, State};
use axum::response::Response;
use selfpush_server::web::{self, Server};

/// The settings and database, opened on first use (the original creates the database at start).
fn server() -> Option<Server> {
    static SERVER: OnceLock<Result<Server, String>> = OnceLock::new();
    SERVER.get_or_init(Server::from_env).as_ref().ok().cloned()
}

/// `route` is the route as wired (`GET /users/{id}`, or `*`), `params` its path parameters.
pub async fn handle(route: &str, _params: HashMap<String, String>, req: Request) -> Response {
    match route {
        "GET /healthz" => web::healthz().await,
        "GET /favicon.ico" => web::favicon().await,
        _ => match server() {
            Some(s) if route == "GET /readyz" => web::readyz(State(s)).await,
            Some(s) => web::asset(State(s), req).await,
            None => web::unavailable(),
        },
    }
}
