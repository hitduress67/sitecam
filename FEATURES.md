# SiteCam feature parity matrix

Goal: functional parity with CompanyCam-style job-site documentation,
in SiteCam's model — your own server, no proprietary cloud, no
accounts, no subscriptions, no trackers. Where CompanyCam relies on
its cloud or third-party integrations, SiteCam provides the honest
equivalent (own-server sync/share, on-device processing) or says
plainly that it is not equivalent. Nothing here is claimed done
until it ships in a release; this file is updated every release.

Status key: **Done** (shipped, version noted) · **Planned** (version
targeted) · **Equivalent** (different mechanism, same job) ·
**Not equivalent** (cannot be done in SiteCam's model, why stated).

## Capture

| Feature | Status |
|---|---|
| Photo capture by project (system camera) | Done 0.1.0 |
| Video capture by project | Done 0.2.0 |
| Timestamp/GPS stamp in metadata + report | Done 0.1.0 |
| Stamp burned into a copy of the photo | Done 0.2.0 |
| Live GPS fix at capture | Done 0.2.0 |
| In-app camera (flash/torch, zoom, front/back, grid overlay) | Done 0.6.0, reworked 1.4.0–1.5.0, redesigned 1.8.0 "Lens" (clean-room CompanyCam camera UX patterns: full-width preview at capture aspect 4:3/16:9 with floating chrome, Photo/Video/Scan/Walkthrough mode pills, session tray with bulk tag/delete + Done summary, lens circles, flash off/on/auto/torch, project switching in-camera, volume-key shutter, voice-note dictation; Camera2 stay-in-camera rapid capture with background finalisation, pinch zoom, tap-to-focus, landscape; no capture-during-video — documented in CHANGELOG; system camera remains a settings choice and fallback; 1.8.0 not yet device-verified) |
| Before/after pairing + side-by-side compare | Done 0.3.0 (manual pairing or before/after tags; synced pinch zoom; report section) |
| Markup/annotation (pen, arrows/shapes, text, colours, undo) | Done 0.3.0 (pen, arrow, rectangle, circle, text, colours, stroke width, undo/redo, clear; `<name>_markup.jpg` copy) |
| General photo editing (crop/rotate/adjust/redact existing photos) | Planned (after 1.8.1): not yet implemented — markup annotation and document-scan crop/rotate/enhance exist today, but there is no general editor for existing photos and no remove-markup yet |
| Voice notes + speech-to-text | Done 0.3.0 as Equivalent: voice notes recorded/played in-app; transcript via Android speech recogniser with offline recognition requested — availability and on-device processing depend on the device's recogniser service, no cloud AI from SiteCam |
| Document scanning (crop/enhance) | Done 0.3.0 (rectangular corner crop, rotate, grayscale + contrast enhance; no perspective correction) |
| On-device OCR of scanned docs | Not equivalent at 1.3.0: evaluated again — Tesseract is licence-compatible but multi-MB native + build-system change, ML Kit is proprietary/Play-services with usage logging; neither fits the lean no-tracker model. Manual document-text field remains the equivalent; revisit as a deliberate optional flavour |
| Barcode/QR scanning | Done 0.3.0 as Equivalent: scan via an installed scanner app (ZXing intent) or manual entry, stored on the capture. ZXing core was not vendored — a bundled engine plus camera pipeline was judged too heavy/risky to ship untested; revisit later |
| Measurement notes (manual dimensions on photo) | Done 0.3.0 (dimension lines in markup, manual value + unit, stored in metadata, shown in viewer/report; no photo-based estimation) |
| Walkthrough sequences | Done 0.3.0 (named ordered sequences, reorder, slideshow player with auto-advance; not rendered to a video file) |

## Organise

| Feature | Status |
|---|---|
| Projects with client/address | Done 0.1.0 |
| Project status + cover photo | Done 0.6.0 (active/on hold/complete/archived, list filter, chosen or newest cover in the project list) |
| Photo grid + full-screen pinch-zoom viewer | Done 0.2.0 |
| Edit note/tags, delete with confirmation | Done 0.2.0 |
| Tags | Done 0.1.0 |
| Favourites, archive | Done 0.6.0 (star captures in grid/viewer, favourites filter/sort; archive is a project status, hidden until the Archived filter) |
| Duplicate detection by SHA-256 | Done 0.6.0 (grouped across projects or per project, tap to open a copy; nothing auto-deleted) |
| Search across projects/captures/notes/tags | Done 0.6.0 (also clients/addresses, codes, transcripts, document text, comments, invoices; core-scored, grouped results) |
| Filters (date/tag/type) | Done 0.6.0 (plus author, favourites-only, newest/oldest/favourites-first sort; project list filters by status) |
| Timeline per project | Done 0.6.0 (per project and cross-project, day-grouped; project feed day-grouped too) |
| Map view | Done 0.6.0 as Equivalent: plotted lat/lon canvas with tappable pins + coordinate list with distance/bearing from here + open-in-maps intent. Offline map tiles are not bundled (size/licensing), documented in-app |
| Comments on captures/projects | Done 0.5.0 (add/edit/delete, @mentions, in feed + reports) |

## Team & share

| Feature | Status |
|---|---|
| Crew members + roles | Done 0.5.0 as Equivalent: local profiles (admin/crew/client-viewer, viewer read-only, author stamping), snapshot shared through the same WebDAV/S3 folder — no SiteCam accounts; roles gate the phone UI, not server access (documented) |
| Comments / @mentions in project data | Done 0.5.0 (mentions resolve to local crew profiles in the Rust core) |
| Client updates | Done 0.5.0 as Equivalent: branded client-update page uploaded to `<Project>/client-update.html` on your server, link shared by intent; opens only if your server lets the recipient in (documented) |
| Share links | Done 0.5.0 as Equivalent: capture/report/invoice/project-folder links to files on your own server, same access honesty |
| Local notifications (upload/sync) | Done 0.5.0 (channels, POST_NOTIFICATIONS graceful) |
| Activity log | Done 0.5.0 (project feed: capture/comment/checklist/form/invoice/upload/sync/share; newest 500) |
| CompanyCam's 60+ third-party integrations | Done 1.3.0 as Equivalent: no proprietary marketplace; CSV/JSON/.ics export, calendar intent, signed webhook to your own server, WebDAV/S3/HTTPS are the integration surface |
| CompanyCam cloud AI (auto-tagging etc.) | Done 1.3.0 as Equivalent: no cloud; on-device blur warning, near-duplicate detection, auto-tag suggestions and smart project summary computed locally |

## Reports & documents

| Feature | Status |
|---|---|
| HTML report per project | Done 0.1.0 (video embedded 0.2.0) |
| PDF reports + templates | Done 0.4.0 (PdfDocument A4, paginated, embedded images; Standard/Client update/Detailed in PDF+HTML) |
| Report filters, before/after sections | Done 0.4.0 (date-range + tag filters, section toggles for checklist/pairs/transcripts/forms/sign-off; core decides included captures for both PDF and HTML) |
| Checklist results in report | Done 0.1.0 (HTML); PDF + form results 0.4.0 |
| Checklist templates, required photos/fields | Done 0.4.0 (first fix/second fix/snagging + custom templates; required-photo items cannot tick without an attached capture; required text/number/yes-no/date fields validated in core) |
| Forms | Done 0.4.0 (instances per project, completion %, validation errors, results in PDF/HTML reports) |
| Signature sign-off | Done 0.4.0 (drawn signature PNG + name/date, attached to project or invoice/estimate, shown in PDF/HTML) |
| Logo/header customisation | Done 0.4.0 (company name, logo picked and stored locally, header colour presets/custom hex; applied to reports + invoices) |
| Estimates/invoices (line items, totals, PDF) | Done 0.4.0 (integer minor units, tax/VAT + discount, status/dates/client, branded PDF+HTML, share/upload; bank-details field for payment instructions) |
| Card payments (e.g. Stripe) | Not equivalent: no payment processing; invoice PDF/HTML carries bank details and can be paid however you already take payment |

## Sync & storage

| Feature | Status |
|---|---|
| Auto-upload to own server (WebDAV) | Done 0.2.0 |
| Auto-upload to S3-compatible storage (SigV4) | Done 0.2.0 |
| Generic HTTPS PUT (bearer token) | Done 0.2.0 |
| Persistent offline queue, retry/backoff, Wi-Fi-only | Done 0.2.0 |
| Encrypted credentials (AndroidKeyStore) | Done 0.2.0 |
| Background upload service (app closed) | Done 0.5.0 (foreground service, dataSync type, ongoing notification, in-process fallback) |
| Two-way sync / download shared projects | Done 0.5.0 (WebDAV PROPFIND + S3 ListObjectsV2, discover/import shared projects, pull/push project.json + capture files, manual + auto-on-open, per-project status; deleted captures propagate to the server on a winning push since 1.5.0; HTTPS PUT is write-only, documented) |
| Conflict handling | Done 0.5.0: hash-detected change, last-write-wins by updated_at, losing copy preserved locally + `<Project>/conflicts/` on server, UI notice + notification |
| Storage cleanup after confirmed upload (optional) | Done 0.5.0 (usage per project, delete confirmed-uploaded originals with warning, metadata/thumbnail kept, explicit re-download) |
| Export/import project zip, backup/restore | Done 0.5.0 (SAF zips, core zip validation, collision imports as copy, credentials excluded as device-bound) |

## App

| Feature | Status |
|---|---|
| Light, photo-first UI with bottom navigation | Done 1.1.0 (redesigned from the 0.1.0 dark UI: project cards, centre camera button, project tabs; photo viewer/markup stay dark) |
| Server settings + test connection | Done 0.2.0 |
| Settings (stamp format, units, storage) | Done 0.6.0 (settings hub: stamp format, metric/imperial, camera choice/grid, links to server/branding/crew/data-storage) |
| Onboarding (own-server setup) | Done 0.6.0, redesigned 1.1.0 (three illustrated pages, skip-able, shown once, replayable from Settings) |
| Help/about | Done 0.6.0 (in Settings) |
| Accessibility pass | Done 0.6.0: 48dp targets, content descriptions, empty states, thumbnail LRU cache. A real-device accessibility pass is still outstanding (see 1.0 notes) |
| Rotation / process-death restore | Done 1.0.0: rotation via configChanges on every activity; pending capture persisted before the camera opens and restored on recreation, with a recovery offer for a completed file stranded by process death (duplicate-guarded); open project restored from instance state; markup shapes autosaved as a draft after every change; unsaved invoice/estimate editor autosaved on pause with resume/discard offer; forms/checklists already save every change. Not yet device-verified |
| Corrupt/empty data resilience | Done 1.0.0: all JSON writes atomic (temp file + fsync + rename) with the previous good copy kept as `.bak`; corrupt/empty project/crew/queue/template/draft JSON falls back to the backup and heals, or is quarantined as `.corrupt-<millis>` instead of being overwritten; core JSON entry points tested against empty/truncated/wrong-shape input |
| Large-file streaming | Done 1.0.0, multipart 1.5.0: S3 uploads hash then stream the body (WebDAV/HTTPS already streamed), files over 4.5 GB use S3 multipart in 64 MiB parts with abort-on-failure; capture hashing streamed; downloads to file streamed. WebDAV has no chunked/resume upload, so an interrupted huge PUT restarts. `project.json` sync still moves as bytes (small by design) |
| Integrity verify (re-hash vs sidecars) | Done 0.5.0 (streaming re-hash vs capture-time hash, core statuses) — pulled forward from 0.6 |
| App lock (biometric/PIN) | Done 0.6.0 (PIN salted/iterated hash encrypted under AndroidKeyStore; framework BiometricPrompt API 28+ when available, PIN fallback; re-lock timeout; privacy screen, not device encryption) |

## Release plan

- **0.2 Capture** (shipped): rename, own-server upload, burned-in
  stamp, live GPS, grid/viewer, edit/delete, video.
- **0.3 Markup** (shipped): annotation + measurements, before/after
  compare, voice notes + speech-to-text, document scan (rect crop +
  enhance, manual text — no OCR engine), barcode/QR via scanner app
  or manual entry, walkthrough sequences. In-app camera controls
  deferred to 0.6.
- **0.4 Reports** (shipped): PDF+HTML reports with
  templates/filters/branding, form templates + required
  photos/fields, signatures, estimates/invoices.
- **0.5 Crew** (shipped): crew profiles/roles, comments/@mentions,
  client-update pages, share links, notifications, activity log,
  two-way sync with conflict copies, background uploads,
  export/import/backup, integrity check, storage cleanup.
- **0.6 Find** (shipped): in-app Camera2 camera with system-camera
  fallback, search, filters/sort, project status/cover/archive,
  favourites, duplicate detection, map equivalent, timeline,
  settings hub, onboarding, help/about, accessibility pass,
  app lock (PIN/biometric).
- **1.0.0 "Site Ready"** (shipped 2026-12-20): rotation/
  process-death hardening, atomic JSON writes with backup/
  quarantine recovery, streaming S3 uploads and capture hashing,
  markup/invoice drafts, permission-denial paths, friendlier
  network errors, final docs. Verified by 50 Rust core tests, a
  clean APK build and CI — **not yet verified on a real device**;
  camera, GPS, sync against real WebDAV/S3 servers, background
  uploads, notifications and biometric unlock still need that
  pass, and screenshots wait for it too.
- **1.1.0 "Look"** (shipped 2026-12-20): light, photo-first UI
  redesign and new logo; every 1.0 feature retained.
- **1.2.0 "Fixes"** (shipped 2026-12-20): full fault audit of every
  feature with everything found fixed; permanent release signing
  (re-signed 2026-12-20, fingerprint in README "Signing"). Verified
  by 58 Rust core tests, Java compile checks, a clean APK build and
  CI — **not yet verified on a real device**; screenshots wait for
  that pass.
- **1.3.0 "Hive"** (shipped 2026-12-20): swarm release — second
  fault hunt (~60 more faults fixed), UX plain-English pass,
  CSV/JSON/.ics export + signed webhook + due dates, on-device
  blur/near-duplicate/auto-tag/smart-summary, large-project
  performance (grid pagination, single-parse JSON, upload
  batching), 93 Rust tests + verification scripts/CI, server
  setup/FAQ/privacy docs. Not yet verified on a real device.
- **1.4.0 "Camera"** (shipped 2026-12-21): stay-in-camera rapid
  capture with background finalisation, full-FOV letterboxed
  preview, 0.5x/1x/3x lens pills via logical multi-camera /
  physical cameras, gallery thumbnail clipping fix. Reported by
  John from Galaxy S23 FE device testing of 1.3.0.
- **1.5.0 "Forge"** (shipped 2026-12-21): swarm loop — camera
  deep QA, UX polish, sync/upload fault hunt, reports/data
  hardening, performance/memory, 113 Rust tests (incl.
  property/fuzz-style parser, money, stamp, search, XML, zip
  and SigV4 cases).
- Every row above is Done, Equivalent or honestly Not-equivalent
  (65 rows at 1.5.0: 55 Done outright, 8 Done as Equivalent —
  63 Done in total — and 2 Not equivalent; enforced by
  `scripts/check_features.py`). The non-equivalents are bundled
  OCR and card payments; the equivalents carry their own stated
  limits (barcode via scanner app, map without bundled tiles,
  voice transcription via the device recogniser, integrations/AI
  via open exports, your-server webhook and on-device analysis,
  crew/share/client updates via your server instead of
  accounts/cloud).
- **1.6.0 "Anvil"** (shipped 2026-12-21): swarm loop wave 2 —
  MainActivity, crew/security, capture/feed bulk actions, data
  store durability, build/size (R8, ~17% smaller APK, cleartext
  LAN fix), docs accuracy. 113 Rust tests.
- **1.8.1 "Lens"** (shipped 2026-12-22): fix-only camera audit
  release — wrong-project finalisation, scan-exit routing, Done/
  tray/delete/voice-note races, flash preference clobbering,
  standalone-tele zoom ratio, honest counts and upload re-queue
  on note/tag edits. Not yet device-verified.
- **1.8.0 "Lens"** (shipped 2026-12-21): camera redesign from a
  clean-room CompanyCam camera investigation — full-width
  preview, floating chrome, mode pills, session tray + Done,
  flash cycle, aspect toggle, volume-key shutter, voice-note
  dictation. 113 Rust tests; not yet device-verified.
- **1.7.0 "Harbour"** (shipped 2026-12-21): swarm wave 3 —
  template gallery/import-export, report presets, invoice
  templates, client-share GPS toggle + honesty, S3 multipart
  from 128MB, server error guidance. 113 Rust tests.
