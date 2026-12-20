# SiteCam

**Your site, your server.**

SiteCam is an Android app for documenting work on site that saves
straight to **your own server**: create a project for the job, capture
photos and video stamped with the date, time and GPS coordinates, add
notes and tags, tick off a checklist, and have every capture uploaded
automatically to a server you control — WebDAV, S3-compatible storage
(MinIO, Backblaze B2, AWS) or a plain HTTPS endpoint. No account with
us, no default cloud, no subscription, no trackers.

It is inspired by job-site documentation tools, but built the opposite
way round: your footage goes to your server, not somebody else's. The
only network traffic SiteCam ever makes is to the endpoint you
configure in Server settings. Until you configure one, everything
stays on the phone and the app works fully offline.

## What it does (0.2.0 "Capture")

- **Projects** — one per job, with client and site address.
- **Your server, auto-upload** — configure a WebDAV, S3-compatible or
  HTTPS-PUT endpoint once; captures (original + stamped copy + metadata
  sidecar) upload automatically into `<Project>/<date>/` on your
  server, with a persistent retry queue, Wi-Fi-only option, per-capture
  upload state, manual upload/retry, and credentials encrypted with
  AndroidKeyStore. See "Server setup" below.
- **Stamped captures** — photos and video taken through your camera app, saved into
  the project with a metadata sidecar: timestamp, GPS (a live fix at
  capture time if you grant location permission), note, tags, and a
  SHA-256 hash pinning the original file's contents at capture time.
  The date/time + coordinates stamp is also burned into a copy of each
  photo; the original is left untouched.
- **Photo grid and viewer** — captures as thumbnails per project, with a
  full-screen pinch-zoom viewer, prev/next navigation, and edit or
  delete for each capture's note and tags.
- **Checklists** — per-project items you can tick off as the job goes.
- **HTML reports** — one self-contained report file per project with
  stamps, notes, tags, checklist state and hashes, shareable through
  Android's share sheet.
- **No middleman** — no sign-up, no subscription, no tracking, no
  default cloud. The `INTERNET` permission exists solely to reach the
  server you configure.

## Server setup

Open **⚙ Server settings** and pick one:

- **WebDAV** — endpoint URL of a folder on your server (Nextcloud,
  ownCloud, Apache/nginx DAV, …), username and password. SiteCam
  creates `<Project>/<date>/` folders with MKCOL and PUTs each file.
- **S3-compatible** — endpoint (e.g. `https://minio.example.com:9000`
  or your Backblaze/AWS regional endpoint), bucket, region, access
  key and secret key. Uploads are path-style PUTs signed with AWS
  Signature Version 4 (signing lives in the Rust core, unit-tested).
- **HTTPS PUT** — any endpoint that accepts `PUT /<project>/<date>/<file>`
  with an `Authorization: Bearer <token>` header.

Use **Test connection** before saving. Prefer `https://` endpoints:
`http://` is accepted for LAN servers but sends credentials
unencrypted, and the app warns when you save one. Credentials are
stored encrypted via AndroidKeyStore (AES-GCM) and are never logged.

Known 0.2.0 limits, honestly: uploads run while the app process is
alive (the queue persists across restarts and resumes on next open;
there is no background service yet), video captures carry their stamp
in metadata and reports rather than burned into frames, and very
large files are hashed/uploaded from memory on the S3 path.

Screenshots will be added once the first release has been used on a real
device; placeholder images would not be honest.

## How it's built

- `core/` — Rust crate (`sitecam-core`): domain model, stamp
  formatting, integrity hashing, SigV4 signing, upload paths, HTML
  report generation, unit tests.
- `app/` — thin Android shell (Java, programmatic UI)
  calling the Rust core over JNI.
- No Gradle. `build.sh` runs cargo → aapt2 → javac → d8 → zipalign →
  apksigner, the same pipeline as its sibling project Pavise.

### Building

You need a JDK 17, the Android SDK + NDK, and Rust with the Android
target:

```sh
rustup target add aarch64-linux-android
./build.sh                 # arm64-v8a APK in dist/
ABI=x86_64 ./build.sh      # emulator ABI
SIGN=0 ./build.sh          # unsigned smoke build
cd core && cargo test      # core unit tests
```

Without a `release.keystore`, `build.sh` generates a throwaway CI
keystore (documented throwaway password, never publish with it). Real
releases supply `KEYSTORE`, `KS_PASS` and `KS_ALIAS` via the environment.

## Versioning

Semantic versioning with a codename per minor release, e.g.
**0.2.0 "Capture"**. Android `versionCode` is derived from the
version: `major*10000 + minor*100 + patch` (0.1.0 → 100 going forward;
the initial 0.1.0 build shipped with versionCode 1 before the scheme
was written down, and codes only ever increase from there).

See [CHANGELOG.md](CHANGELOG.md), [docs/ROADMAP.md](docs/ROADMAP.md)
and [FEATURES.md](FEATURES.md) — the honest parity matrix against
CompanyCam-style feature sets: what is done, what is planned for
which release, what has an own-server/on-device equivalent, and what
is not equivalent and why. Parity is claimed only for shipped
features.

## Licence

MIT — see [LICENSE](LICENSE). SiteCam is a single-maintainer project
by [hitduress67](https://github.com/hitduress67).
