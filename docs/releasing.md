# Releasing

## Version number
Use `0.MINOR.PATCH` until the owner says it is 1.0. No release candidates.
- **MINOR**: the release adds something a user can newly do or see (feature,
  view, setting, integration), changes how results are calculated, or needs a
  newer server than the last app release worked with.
- **PATCH**: everything else (fixes, layout and wording tweaks, removed things,
  docs, build changes).
- Decide by what changes **for the user**, not by commit type.
- The release PR's description says which rule decided the number.

## The tag must match the version
- The version lives only in `VERSION` at the repository root. The Android
  build reads it for `versionName` and derives `versionCode` as
  `MAJOR*1000000 + MINOR*1000 + PATCH`. The tag is always `v` + `VERSION`.
- Every release starts with a PR that changes `VERSION`. The release workflow
  checks tag == version before building anything and fails if they differ. It
  never writes the version from the tag.

## One release PR
In a single PR titled `chore: release <version>`:
1. Change `VERSION`.
2. Write `docs/releases/v<version>/NOTES.md`, with any images saved next to it.

Merge when CI is green. Wait until the `Server` workflow for the merge commit
has published its image, then:
```
git tag v<version> && git push origin v<version>
```
The tag push starts the `Release` workflow. When the release is published, set
the notes:
```
gh release edit v<version> --notes-file docs/releases/v<version>/NOTES.md
```

## Release workflow (`.github/workflows/release.yml`)
- Runs only on a pushed `v*` tag, or on the manual **Run workflow** button with
  a `tag` input (the button creates the tag on that commit). Pull requests that
  touch the release build only build an unsigned APK as a check.
- Order: check tag == `VERSION`, then in parallel build the signed APK and wait
  for the commit's server image, then one publish job, the only job with write
  permission.
- Targets:
  - `selfpush-v<version>.apk`: the production Android app in `android/` (the `foss`
    flavor; package `mby.selfpush`, set by `selfpush.applicationId` in
    `android/gradle.properties`), a release build signed with the release key.
    The build fails unless the APK carries the release certificate, that
    package, and the expected version. Releases up to v0.1.1 shipped the
    delivery spike in `spikes/android-delivery` under the same package and key.
  - The server image: the image the `Server` workflow already published as
    `ghcr.io/mehyar-als/selfpush:sha-<commit>` gets the tag `v<version>`.
    Nothing is rebuilt.
- The publish job:
  - refuses if the release already exists or the tag points to another commit
  - refuses to move an existing `v<version>` image tag to a different image
  - writes `SHA256SUMS` for the files it names explicitly
  - creates the release as a draft titled `Selfpush v<version> (<short sha>)`,
    uploads everything, then un-drafts it and marks it latest
- Releases and image tags are never replaced. Only the three newest releases
  are kept on GitHub (owner, 2026-12-18); older ones are deleted, but their
  git tags and image tags stay.

## Browser extension files
From v0.11.0 a release also carries the browser extension (`extension/`):
- Raise `version` in `extension/manifest.json` when the extension changed;
  addons.mozilla.org never accepts the same version twice.
- Run `bash extension/package.sh`. It writes
  `extension/dist/selfpush-firefox-v<version>.zip` and
  `extension/dist/selfpush-chrome-v<version>.zip`, named with the release
  version (from `VERSION`) like the APK, not the extension's own version.
- The owner uploads the Firefox zip on addons.mozilla.org as **On your own**
  (unlisted) and downloads the signed `.xpi`. Attach it as
  `selfpush-firefox-v<version>.xpi`, and the Chrome zip under the name
  `package.sh` gave it. The Firefox zip is only for Mozilla: it is unsigned,
  so Firefox will not install it, and releases leave it out. From v0.13.3
  the names carry the version (owner, 2026-12-18), so the README's buttons
  open the latest release page instead of downloading a file.
- A release can be published before Mozilla signs: add the `.xpi` later with
  `gh release upload v<version> selfpush-firefox-v<version>.xpi` and
  regenerate `SHA256SUMS`.

## Signing key
The release key lives in the `release` GitHub environment as
`ANDROID_RELEASE_KEYSTORE_BASE64` and `ANDROID_RELEASE_KEYSTORE_PASSWORD`. Only
`v*` tags and `main` may use that environment, so pull request code cannot read
the key. The workflow pins the key's certificate SHA-256. The owner keeps an
offline backup of the keystore; GitHub secrets cannot be read back. If the key
is ever replaced, phones must uninstall the app once, and the pinned
certificate in the workflow changes in the same release PR.

## Notes layout
```
<One line: what this release is for.>

## Highlights
* <highlight 1>
* <highlight 2>

### <Highlight 1>
<Short paragraph in plain words: what changed for the user and why. Before -> now.>
![before and after](https://github.com/Mehyar-ALS/Selfpush/blob/v<version>/docs/releases/v<version>/<image>.png?raw=true)

## What's Changed
### ✨ Features
* feat(scope): ... in <PR link>
### 🐛 Fixes
* fix(scope): ... in <PR link>
### 📝 Docs
* docs: ... in <PR link>
### 🔧 Other
* chore: release <version> in <PR link>

**Full Changelog**: https://github.com/Mehyar-ALS/Selfpush/compare/v<prev>...v<version>

## Downloads
<The attached files, that SHA256SUMS holds their checksums, the image tag, how
to install, and anything the user must do.>
```
Rules:
- Build "What's Changed" from the conventional-commit types since the last
  tag. Each line links its PR. Leave out empty groups.
- Images link to the tagged blob URL with `?raw=true`, so they don't break.
- Images show demo or synthetic data only, never real user data.
- A patch release with nothing visual can leave out Highlights.
- Leave out GitHub's auto-generated notes, "New Contributors", and support or
  donation requests.
