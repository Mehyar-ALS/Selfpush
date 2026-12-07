//! Glue from the front door to `selfpush-server`: every request goes to the
//! Rust server, which hands back the ones it does not answer yet.

use std::collections::HashMap;
use std::sync::{Arc, OnceLock};

use axum::extract::{Request, State};
use axum::response::Response;
use selfpush_server::web::{self, Answer, App};

use crate::ORIGINAL;
use crate::original;

/// The Rust server, started on first use: the original has set up the data
/// directory by then.
fn app() -> Option<Arc<App>> {
    static APP: OnceLock<Result<Arc<App>, String>> = OnceLock::new();
    APP.get_or_init(|| App::from_env("dev").inspect_err(|e| eprintln!("selfpush-server: {e}")))
        .as_ref()
        .ok()
        .cloned()
}

/// `route` is the route as wired (`*` here), `params` its path parameters.
pub async fn handle(_route: &str, _params: HashMap<String, String>, req: Request) -> Response {
    let Some(app) = app() else {
        return web::not_found();
    };
    match app.serve(req).await {
        Answer::Done(res) => res,
        Answer::Original(req) => match ORIGINAL.get() {
            Some(o) => original::proxy(State(o.clone()), req).await,
            None => web::not_found(),
        },
    }
}
