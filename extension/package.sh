#!/usr/bin/env bash
# Packs the extension for release: dist/selfpush-firefox-v<VERSION>.zip (upload
# it to addons.mozilla.org to have it signed) and
# dist/selfpush-chrome-v<VERSION>.zip (for Load unpacked in Chrome, Edge, Brave
# and other Chromium browsers). The Chrome copy drops the Firefox-only manifest
# keys, so Chrome shows no warnings. The Firefox copy drops the offscreen
# document, which only Chrome needs.
set -euo pipefail
cd "$(dirname "$0")"
# The release version from the repository's VERSION file, as in the APK's name.
version="$(tr -d '[:space:]' < ../VERSION)"
rm -rf dist && mkdir -p dist/firefox
cp -r manifest.json background.js extension.css options.html options.js popup.html popup.js \
  texts.html texts.js notifications.html notifications.js offscreen.html offscreen.js send.html send.js \
  lib icons ../LICENSE ../NOTICE dist/firefox/
cp -r dist/firefox dist/chrome
node -e '
const fs = require("fs");
const read = (f) => JSON.parse(fs.readFileSync(f, "utf8"));
const write = (f, m) => fs.writeFileSync(f, JSON.stringify(m, null, 2) + "\n");
const firefox = read("dist/firefox/manifest.json");
firefox.permissions = firefox.permissions.filter((p) => p !== "offscreen");
write("dist/firefox/manifest.json", firefox);
const chrome = read("dist/chrome/manifest.json");
delete chrome.browser_specific_settings;
delete chrome.background.scripts;
write("dist/chrome/manifest.json", chrome);
'
rm dist/firefox/offscreen.html dist/firefox/offscreen.js
(cd dist/firefox && zip -qr -X "../selfpush-firefox-v$version.zip" .)
(cd dist/chrome && zip -qr -X "../selfpush-chrome-v$version.zip" .)
rm -rf dist/firefox dist/chrome
ls -l dist
