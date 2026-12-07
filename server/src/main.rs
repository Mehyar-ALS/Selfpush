//! Entry point for the Selfpush server.

/// The release, set at build time with `SELFPUSH_VERSION`.
const VERSION: &str = match option_env!("SELFPUSH_VERSION") {
    Some(v) => v,
    None => "dev",
};

fn main() {
    selfpush_server::cli::main(VERSION, selfpush_server::cli::answer);
}
