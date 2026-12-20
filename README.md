# SiteProof

**Proof of work, on site.**

SiteProof is an offline-first Android app for documenting work on site:
create a project for the job, capture photos stamped with the date, time
and GPS coordinates, add notes and tags, tick off a checklist, and share
a clean HTML report — all from your phone, with no account and no cloud.

It is inspired by job-site documentation tools, but built the opposite
way round: your photos and records stay on your device unless you choose
to share them. The app does not even hold the `INTERNET` permission.

## What it does (0.1.0 "Foundation")

- **Projects** — one per job, with client and site address.
- **Stamped captures** — photos taken through your camera app, saved into
  the project with a metadata sidecar: timestamp, last-known GPS (if you
  grant location permission), note, tags, and a SHA-256 hash pinning the
  file's contents at capture time.
- **Checklists** — per-project items you can tick off as the job goes.
- **HTML reports** — one self-contained report file per project with
  stamps, notes, tags, checklist state and hashes, shareable through
  Android's share sheet.
- **Offline by design** — no sign-up, no subscription, no tracking,
  no network permission.

Screenshots will be added once the first release has been used on a real
device; placeholder images would not be honest.

## How it's built

- `core/` — Rust crate (`siteproof-core`): domain model, stamp
  formatting, integrity hashing, HTML report generation, unit tests.
- `app/` — thin Android shell (Java, single activity, programmatic UI)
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
**0.1.0 "Foundation"**. Android `versionCode` is derived from the
version: `major*10000 + minor*100 + patch` (0.1.0 → 100 going forward;
the initial 0.1.0 build shipped with versionCode 1 before the scheme
was written down, and codes only ever increase from there).

See [CHANGELOG.md](CHANGELOG.md) and [docs/ROADMAP.md](docs/ROADMAP.md).

## Licence

MIT — see [LICENSE](LICENSE). SiteProof is a single-maintainer project
by [hitduress67](https://github.com/hitduress67).
