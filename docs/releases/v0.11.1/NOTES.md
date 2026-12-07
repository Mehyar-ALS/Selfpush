Selfpush 0.11.1 fixes slow file uploads and adds a Rust server image.

## Highlights

* Slow uploads that take more than 15 seconds now get an answer. Before, the
  server could close the connection even though the file arrived.
* The Rust server is available as `ghcr.io/mehyar-als/selfpush:rust`. It behaves
  like the Go server, uses the same data folder and settings, and uses less
  memory while running faster. Set `APP_IMAGE=ghcr.io/mehyar-als/selfpush:rust`
  in `.env` and restart to switch. Set it to
  `APP_IMAGE=ghcr.io/mehyar-als/selfpush:latest` and restart to switch back.
* The Android app and browser extension do not change.

## What's Changed

### ✨ Features

* Add a Rust build of the server as an alternative image.

### 🐛 Fixes

* Return an answer for file uploads that take longer than 15 seconds.

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.11.0...v0.11.1

## Downloads

The Android app and browser extension are unchanged from v0.11.0.

Server image: `ghcr.io/mehyar-als/selfpush:v0.11.1` (amd64 and arm64). No database change.
