Selfpush 0.11.2 fixes the SMS tab and makes the Rust server the only server.

## Highlights

* A phone you remove from your account now leaves the SMS tab on your other
  devices. Before, it stayed there as the only SMS phone and never answered.
* The server is now the Rust server only. `ghcr.io/mehyar-als/selfpush:latest`
  is the Rust server; it behaves the same, uses the same data and settings,
  and needs less than half the memory. If you set `APP_IMAGE` to `:rust` for
  0.11.1, set it back to `:latest`.

## What's Changed

### 🐛 Fixes

* Remove a deleted phone from the SMS tab.

### 🔧 Other

* Replace the Go server with the Rust server.

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v0.11.1...v0.11.2

## Downloads

Android app: `selfpush-v0.11.2.apk`. Browser extension: unchanged (0.3.1).

Server image: `ghcr.io/mehyar-als/selfpush:v0.11.2` (amd64 and arm64). No database change.
