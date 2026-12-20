# Changelog

All notable changes to SiteProof are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/),
and versions follow semantic versioning with a codename per minor
release. Android `versionCode = major*10000 + minor*100 + patch`
going forward (the initial 0.1.0 build used versionCode 1).

## [0.1.0 "Foundation"] - 2026-12-20

First release. The offline core of the app, end to end.

### Added
- Projects: create and list jobs with client and site address,
  stored as JSON in the app files directory.
- Photo capture through the system camera app into the project
  folder, with a metadata sidecar per photo: timestamp, last-known
  GPS coordinates (optional, permission-gated), note, tags and a
  SHA-256 integrity hash computed by the Rust core.
- Per-project checklists with tick-off state.
- Self-contained HTML report generation in the Rust core, shared
  through Android's share sheet.
- Rust core (`siteproof-core`) with unit tests covering the domain
  model, stamp formatting, hashing, JSON round-trip and reports.
- No-Gradle build pipeline (`build.sh`): cargo → aapt2 → javac →
  d8 → zipalign → apksigner, arm64-v8a by default, x86_64 optional.
- CI workflow: core tests plus an APK build on push and pull request.
- No `INTERNET` permission: offline-first by design.
