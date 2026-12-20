# Changelog

All notable changes to SiteCam are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/),
and versions follow semantic versioning with a codename per minor
release. Android `versionCode = major*10000 + minor*100 + patch`
going forward (the initial 0.1.0 build used versionCode 1).

## [0.3.0 "Markup"] - 2026-12-20

Annotate, measure, dictate, scan and compare — on top of the same
own-server model. New copies (markup, scan, voice) upload through the
same persistent queue to the server you configure.

### Added
- **Markup/annotation.** Draw over a photo in the viewer (or by
  long-pressing in the grid): freehand pen, arrow, rectangle, circle
  and text labels, with a colour palette, three stroke widths,
  undo/redo and clear. Saving writes `<name>_markup.jpg` over the
  stamped/original base — the original is never modified — records
  `markup_file` in the capture metadata, and queues the copy for
  upload. Grid, viewer and HTML report prefer markup > document scan
  > stamped > original. Re-marking replaces the previous markup
  instead of stacking annotations.
- **Measurement notes.** The Measure tool drags a dimension line with
  end ticks and prompts for the value you measured on site
  (mm/cm/m/in/ft) plus an optional label. Measurements are stored in
  capture metadata (`measurements`, normalised coordinates) and shown
  in the viewer and report. SiteCam does not estimate dimensions from
  the photo.
- **Before/after pairing + compare.** Pair two captures in the viewer
  ("Pair as before/after…") or pair the latest `before`/`after`
  tagged photos from the project screen. The compare view shows both
  side by side with synced pinch zoom and pan; pairs are recorded in
  project data (`pairs`) and get a Before/after section in the HTML
  report. A capture belongs to at most one pair.
- **Voice notes.** Record an AAC voice note (`<name>_voice.m4a`) on
  any capture and play it back in the viewer; the file uploads with
  the capture and is embedded as an audio player in the HTML report.
  `RECORD_AUDIO` is requested only when you record, and denial leaves
  everything else working.
- **Speech-to-text.** "Dictate transcript" uses Android's speech
  recogniser with offline recognition requested; the transcript is
  stored on the capture and shown in the viewer and report. If no
  recogniser is available the app says so plainly. SiteCam itself
  sends no audio anywhere; whether recognition runs on-device depends
  on the device's recogniser service.
- **Document scanning.** "Scan document" photographs a page, then lets
  you drag the crop corners, rotate, and apply grayscale + contrast
  enhancement, saving a `document` capture with a `<name>_scan.jpg`
  copy beside the untouched original. Honest limits: the crop is
  rectangular (no perspective correction) and no OCR engine is
  bundled — Android has no built-in OCR API without ML Kit — so
  document text is a manual field, stored and reported, rather than
  faked recognition.
- **Barcode/QR codes.** Scan with an installed scanner app (ZXing
  intent) or enter a code manually; codes (`format`, `value`,
  `scanned_at`) are stored on the capture and shown in the viewer and
  report. ZXing core was not vendored: a bundled engine plus camera
  pipeline was judged too heavy and risky to ship untested.
- **Walkthrough sequences.** Create a named sequence from a project's
  captures (chronological by default), reorder it, and play it as a
  slideshow with auto-advance, prev/next, stamps and notes.
  Sequences are recorded in project data and listed in the report.
- Rust core: capture `kind`, `markup_file`, `scan_file`, `voice_file`,
  `transcript`, `document_text`, `codes` and `measurements`; project
  `pairs` and `sequences`; markup/scan/voice naming, display-file
  priority, pairing rules, tag suggestion, transcript appending, code
  de-duplication, measurement validation/display and sequence
  ordering — all with serde defaults so pre-0.3.0 project files keep
  working. 24 tests total.
- Upload queue now includes markup/scan/voice files, and mutable
  files (sidecar, markup, scan, voice) already marked uploaded are
  re-queued when they change, so updated copies reach your server.
  Deleting a capture also removes its markup/scan/voice files and
  prunes pairs and walkthroughs that referenced it.

### Notes
- In-app camera controls (torch/zoom/grid) were planned for 0.3 and
  are deferred to 0.6; capture still uses your system camera app.
  FEATURES.md records this and the OCR/barcode equivalents honestly.

## [0.2.0 "Capture"] - 2026-12-20

Capture gets serious: the stamp lands on the photo itself, GPS is
live, captures can be browsed, edited and deleted — and footage now
saves straight to your own server.

### Changed
- **Renamed: SiteProof → SiteCam** ("Your site, your server."). The
  Android package changed from `io.github.hitduress67.siteproof` to
  `io.github.hitduress67.sitecam`, the Rust crate is now
  `sitecam-core` (`libsitecam.so`), and the GitHub repo moved to
  `hitduress67/sitecam`. Pre-1.0 breaking change: uninstall the old
  SiteProof build before installing SiteCam; projects do not carry
  over automatically.
- The app now holds `INTERNET` and `ACCESS_NETWORK_STATE`
  permissions, used only to upload to the server you configure and to
  honour the Wi-Fi-only setting. There is still no account, no
  default cloud and no tracking; with no server configured the app
  makes no network requests at all.

### Added
- Burned-in stamp: every capture gets a stamped copy
  (`<name>_stamped.jpg`) with the date/time + GPS stamp drawn into a
  bar along the bottom. The original photo is never modified and the
  recorded SHA-256 still pins the original. The grid, viewer and HTML
  report prefer the stamped copy; `stamped_file` is recorded in the
  capture metadata (empty for pre-0.2.0 captures, which keep working).
- Live GPS fix at capture time: location updates start when the
  camera launches and, if no fix has arrived by the time the note is
  saved, the app waits up to 8 seconds (skippable) before falling
  back to the last known location, then to no GPS. Denied permission
  or providers off never block a capture.
- Photo grid per project (downsampled thumbnails, newest first) and
  a full-screen viewer with pinch zoom, pan, double-tap zoom,
  swipe / prev-next navigation, and stamp, note and tags overlay.
- Edit note/tags after capture (viewer button or long-press in the
  grid), updating both `project.json` and the photo sidecar.
- Delete capture with confirmation, removing the photo, its stamped
  copy, its sidecar and its metadata entry.
- **Own-server upload.** Server settings for WebDAV (basic-auth PUT,
  MKCOL project/date folders), S3-compatible storage (path-style
  SigV4 PUT; MinIO / Backblaze B2 / AWS) and generic HTTPS PUT with a
  bearer token, with a test-connection probe and clear errors.
  Credentials are encrypted with AndroidKeyStore AES-GCM, never
  stored or logged in plaintext.
- **Auto-upload queue.** Optional auto-upload after capture with a
  Wi-Fi-only toggle; the queue is a JSON file that survives process
  death, retries with exponential backoff, shows per-capture state
  (pending / uploading / done / failed) in the grid, and supports
  manual retry and upload-now per project. Original, stamped copy
  and sidecar upload to `<Project>/<YYYY-MM-DD>/` on your server.
  Uploads run while the app process is alive and resume on next open
  (no background service yet).
- **Video capture** through the system camera app (up to 3 minutes),
  with the same metadata, GPS stamp, grid thumbnail, viewer playback
  hand-off, HTML report embedding and upload as photos. The stamp is
  not burned into video frames.
- Rust core: `Capture.stamped_file` (serde default for old files),
  `display_file()`, `stamped_file_name()`, newest-first / by-tag
  capture helpers, `remove_capture()`, HMAC-SHA256, SigV4 signing
  (known-answer tested) and upload-path building — 16 tests total.

## [0.1.0 "Foundation"] - 2026-12-20

First release, as SiteProof. The offline core of the app, end to end.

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
- Rust core with unit tests covering the domain
  model, stamp formatting, hashing, JSON round-trip and reports.
- No-Gradle build pipeline (`build.sh`): cargo → aapt2 → javac →
  d8 → zipalign → apksigner, arm64-v8a by default, x86_64 optional.
- CI workflow: core tests plus an APK build on push and pull request.
- No `INTERNET` permission: offline-first by design.
