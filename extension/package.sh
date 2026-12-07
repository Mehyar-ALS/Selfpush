#!/usr/bin/env bash
# Packs the extension for release: dist/selfpush-firefox.zip (upload it to
# addons.mozilla.org to have it signed) and dist/selfpush-chrome.zip (for Load
# unpacked in Chrome, Edge, Brave and other Chromium browsers). The Chrome copy
# drops the Firefox-only manifest keys, so Chrome shows no warnings.
set -euo pipefail
cd "$(dirname "$0")"
rm -rf dist && mkdir -p dist/firefox
cp -r manifest.json background.js extension.css options.html options.js popup.html popup.js lib icons ../LICENSE ../NOTICE dist/firefox/
(cd dist/firefox && zip -qr -X ../selfpush-firefox.zip .)
mv dist/firefox dist/chrome
node -e '
const fs = require("fs");
const m = JSON.parse(fs.readFileSync("dist/chrome/manifest.json", "utf8"));
delete m.browser_specific_settings;
delete m.background.scripts;
fs.writeFileSync("dist/chrome/manifest.json", JSON.stringify(m, null, 2) + "\n");
'
(cd dist/chrome && zip -qr -X ../selfpush-chrome.zip .)
rm -rf dist/chrome
ls -l dist
