//! The Rust Selfpush server on its own: see `selfpush_server::port::cli`.

/// The release, set at build time with `SELFPUSH_VERSION`.
const VERSION: &str = match option_env!("SELFPUSH_VERSION") {
    Some(v) => v,
    None => "dev",
};

fn main() {
    selfpush_server::port::cli::main(VERSION, selfpush_server::port::cli::answer);
}
