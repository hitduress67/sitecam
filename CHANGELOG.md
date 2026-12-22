# Changelog

All notable changes to SiteCam are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/),
and versions follow semantic versioning with a codename per minor
release. Android `versionCode = major*10000 + minor*100 + patch`
going forward (the initial 0.1.0 build used versionCode 1).

## [Unreleased]

## [1.8.1 "Lens"] - 2026-12-22

Fix-only release from a code-trace audit of the 1.8.0 camera.
No new features, no UI redesign. Not yet device-tested — the
1.8.0 camera still awaits its first real-device pass, and these
fixes are verified by code trace, compile, tests and CI only.

### Fixed
- **Wrong-project finalisation**: a capture's project is now
  captured when the shot is taken and threaded through the
  JPEG write, the recovery queue and background finalisation.
  Switching project with the pill before finalisation ran
  could previously finalise the capture into the new project.
  Session notes are keyed by project + file name, and the
  recovery queue dequeues by project + name.
- **Scan-exit misroute**: leaving the camera while merely in
  Scan mode no longer reports a document capture. The document
  result is set only when a scan was actually captured (with
  its real file name), and MainActivity additionally requires
  the scan file to exist before opening the document screen —
  a normal session photo can no longer be adopted as a scan.
- **Done race**: pressing Finish now closes the camera for
  business while the session tag/note merge runs — shutter,
  mode pills, flip, project picker, tray, back/exit and repeat
  Done are blocked, so it cannot finish mid-recording, orphan
  a video, leave a capture untagged or double-append the
  session note.
- **Delete resurrection**: deleting a capture whose
  finalisation failed now deletes the raw file and drops its
  recovery-queue entry instead of only removing it from the
  tray (it previously reappeared on next launch). Captures
  that fail to delete stay in the tray and are counted
  honestly; Delete all on an empty session says so.
- **Voice note identity**: dictation is single-flight and
  bound to the capture it was armed for; switching project
  while the recogniser is up no longer attaches the note to
  whatever capture is current. A dictation that would launch
  after leaving/backgrounding the camera is dropped.
- **Tray during save**: the session tray no longer opens
  while a capture is still writing (it previously hid the
  in-flight shot from review and bulk actions).
- **Flash preference clobbering**: video torch and the front
  screen light no longer overwrite the saved photo flash
  preference (flash on/auto survives a trip through video or
  the front camera, and is restored on return). Front camera
  with flash on/auto now uses the screen light instead of
  showing armed and doing nothing; turning it off stays off
  across camera reopens.
- **Note chip retargeting**: after a tray delete, the note
  chip only reassigns to a capture in the current project.
- **Standalone tele zoom**: `CONTROL_ZOOM_RATIO` is now
  relative to the open lens, so a standalone 3x tele no
  longer gets ratio 3 stacked on 3x (~9x) while labelled 3x.
  Recording zoom limits follow the same maths.
- **Honest counts and wording**: Tag all and the Done merge
  report how many captures they actually applied to; the
  Done summary says when session captures span projects; a
  camera failure after captures were saved no longer claims
  the system camera is opening.
- **Upload re-queue**: note/tag edits (bulk tag, session
  note, dictated voice note) now re-queue auto-upload so the
  updated sidecar reaches the server.
- **Walkthrough**: creation is single-flight and no longer
  launches the player after the camera has finished.
- Viewer button renamed from "Edit" to "Note/tags" — it only
  ever opened note/tags. FEATURES.md now lists general photo
  editing (crop/rotate/adjust/redact) as planned, not done.

## [1.8.0 "Lens"] - 2026-12-21

Camera redesign, highly inspired by the CompanyCam camera
patterns found in a clean-room REA investigation of its Android
app (layout/UX patterns only — no CompanyCam code, assets, icons
or text used; SiteCam's icons are original vector drawings).
The investigation found a custom native camera with a
full-screen preview, header close/flip/options, a
Photo/Video/Scan/Walkthrough/AI-note mode picker, a lens/zoom
selector, captures landing in a session tray with Done/Tag
instead of a forced per-shot review, flash off/on/auto/torch,
4:3/16:9 aspect, grid/level overlays, stamps, volume-button
capture and upload-pending counts, with minimal dark chrome
floating over the preview. SiteCam 1.7.0 instead had a navy
bottom sheet of six stacked rows stealing over half the screen,
a letterboxed ~255dp-wide preview that read as cropped, emoji
icons and under-button labels. Not yet device-tested — see the
release notes for the Galaxy S23 FE checklist.

### Changed
- **Full-width preview, floating chrome**: the navy sheet and
  its six rows (2-line status, zoom slider, reserved note row,
  labels under every button) are gone. The preview fills the
  screen width at the capture aspect ratio — exactly the
  framing the photo will have, full sensor field of view, no
  fill-crop — with controls floating on gradient scrims.
  16:9 fills more of the height; landscape is supported
  (preview fills the height, chrome floats, focus mapping
  follows rotation).
- **Canonical capture row**: session tray thumbnail bottom-left
  (56dp, clipped, count badge), big 80dp ring shutter centre
  (white disc photo, red disc/square video, no text label),
  flip bottom-right, Done pill above flip once the session has
  captures. Original outline vector icons replace all emoji/
  glyph icons; ripples, shutter/flip/thumbnail/focus animations
  and haptics added.
- **Mode pills** Photo | Video | Scan | Walkthrough directly
  above the shutter (sideways preview swipe also switches
  Photo/Video/Scan). Scan captures into the document screen;
  Walkthrough plays an existing walkthrough or builds one from
  this session. Small lens circles (0.5x/1x/3x where exposed)
  sit above the modes, only when there is more than one lens;
  pinch zoom shows a transient zoom pill (slider row removed).

### Added
- **Session tray**: tap the thumbnail for this session's
  captures — per-item viewer (voice note/tags), note/tags,
  markup and delete, plus bulk Tag all / Delete all and the
  waiting-to-upload count. Done shows a session summary with
  optional session tag/note applied to every capture.
- **Header**: close, tappable project pill (switch project
  without leaving the camera; session captures stay in their
  project), flash cycle off/on/auto/torch (video: off/torch;
  front camera: screen light), grid toggle, options (photo
  aspect 4:3/16:9, stamp on/off, volume-key shutter on/off,
  grid, voice note, flash). Tiny GPS/time stamp indicator.
- **Volume-key shutter** (default on, toggle in options) and
  **voice-note dictation after capture** when the Voice note
  chip is armed (device speech recogniser, note appended to
  the capture; recorded voice notes remain in the viewer).
- Accessibility: button roles and selected states on every
  segment/chip, content descriptions that name the current
  state, 48dp+ targets, recording/save announcements.

### Known limitations
- No capture-photo-during-video: the recording session carries
  preview + recorder surfaces only, and adding a still surface
  untested risked breaking video on real hardware — no dead
  button is shown for it.
- No self-timer or level overlay (none found in the CompanyCam
  camera evidence for a timer; level deferred).
- Flash on/auto, aspect switching, landscape focus mapping and
  the tray/Done flows are compile/CI-verified only until the
  S23 FE pass.

## [1.7.0 "Harbour"] - 2026-12-21

Swarm loop wave 3 (server/share + templates workers completed;
photo-editing and regression workers were interrupted by a
service restart and are deferred, not claimed).

### Added
- **Template gallery**: form templates with descriptions,
  preview, duplicate, import/export JSON with fresh ids and
  skip reasons; report preset gallery (Client progress update,
  Standard site record, Detailed evidence pack, Photos only,
  Forms & sign-off pack, Before/after showcase) wired into the
  report dialog; invoice starting templates, duplicate-as-draft,
  estimate-to-invoice.
- **Client share honesty**: links do not expire or revoke —
  stated plainly with how to cut access; client pages get
  noindex/referrer protection, lazy photos, no video preload;
  exact GPS on client pages is now a server-settings toggle
  (stamped photos may still show burned-in coordinates).

### Fixed
- Large S3 videos use multipart from 128MB with single-PUT
  fallback; large-upload timeout scales with size; plain-English
  server errors with next actions (Nextcloud/MinIO/B2 quirks,
  endpoint hints); dead folder share links checked first;
  crew sync conflict message names winner/loser/times/recovery.

## [1.6.0 "Anvil"] - 2026-12-21

Swarm loop wave 2: six parallel workstreams (MainActivity,
crew/security, capture/feed, docs, data store, build/size)
integrated. APK shrinks ~17% with R8 + stored/mmap dex and
native lib; cleartext LAN-server uploads actually work now
(manifest allowed it, targetSdk default had blocked it).

### Fixed
- **MainActivity**: camera finalise queue wiped before
  processing (captures stranded), dialog stacking, onboarding
  stranded, double-tap hazards, UI-thread delete/upload/summary,
  report cancel ignored, scroll/state loss, archived capture
  dead buttons, share-dialog dead ends.
- **Crew/security**: app-lock external-return grace never
  expired, unauthenticated lock reset, viewer could sign off,
  imported snapshot could remove every admin, profile downgrade
  trap, signature integrity hashes + recorder stamp, corrupt
  crew.json minting admin, transactional crew edits, weak PINs.
- **Data**: backup heal destroying the good .bak, unsynchronised
  heal vs save, capture named "project" overwriting project.json,
  finalise retry losing sidecar/upload, NaN GPS losing captures,
  prefs type crash loop, notification ID races, provider MIME.
- **Build**: compiling against android-36 (crash risk on
  Android 14), missing <queries> for speech/logo picker,
  store-filtering features, reproducible builds.

### Added
- Bulk capture actions (tag/favourite/walkthrough/delete),
  walkthrough reorder + ZIP/text export, feed filters and
  orphan comments, compare swap/reset-zoom/portrait stacking,
  documentation accuracy pass (webhook privacy disclosure,
  server/FAQ guides).

## [1.5.0 "Forge"] - 2026-12-21

Swarm loop release: six parallel workstreams (camera QA, UX,
sync/upload fault hunt, reports/data, performance, tests/core)
integrated. Roughly 150 further faults found and fixed.

### Fixed
- **Camera**: dead digital-zoom pills, lens-switch thrash at
  boundaries, tap-to-focus that never locked, front torch dead
  control (now screen light), recording failures ejecting to the
  system camera, double-tap Record races, rapid-fire shutter
  blocking on JPEG write, busy/disconnect recovery in place,
  depth/IR aux cameras offered as lenses, preview framing jumps.
- **Sync/upload/share**: cross-origin redirect leaked the photo
  body (now refused), sync listing keyed by basename picked the
  wrong photo, hash-mismatch download destroyed the local copy,
  deleted captures now propagate to the server, client updates
  no longer partially upload, S3 multipart above 4.5GB,
  virtual-host bucket duplication, Wi-Fi-only retry loop,
  stalled-upload watchdog, permanent errors parked not retried
  forever, queue pruning, credential/URL scrubbing in errors.
- **Reports/data**: PDF large-project caps with explicit
  omission notices, progress + Back-to-cancel, backup/restore
  atomicity with rollback, export manifest verification,
  invoice/form edge cases, custom template deletion.
- **Performance/memory**: pixel-area decode budget (square-photo
  OOM), thumbnail stale-skip + RGB_565, markup/document async
  load (was UI-thread decode), draft autosave off UI thread,
  analysis no longer rewrites project.json per capture.
- **Core**: SigV4 header injection, XML parser quote/entity
  faults, zip reserved names, money parsing, search diacritic
  folding, CSV formula guard, webhook URL validation, zoom
  maths extremes. 113 Rust tests (was 95).

### Added
- Bulk all-captures CSV and all-projects JSON export; webhook
  bounded retry; UX polish across search/timeline/map/settings/
  onboarding (empty/loading/error states, accessibility,
  plain-English labels).

## [1.4.0 "Camera"] - 2026-12-21

### Fixed
- **Camera stays open after capture** (reported on Galaxy S23 FE:
  "when I capture a picture I am kicked off the camera page").
  Photos and videos finalise in the background (stamp/GPS/hash/
  upload) while the camera stays ready for the next shot, with a
  session count badge on the gallery thumbnail and an optional
  non-blocking "Add note" chip instead of the forced note prompt.
  Only close/back/gallery exits. Rapid shutter presses, process
  death mid-finalisation (persistent queue, auto-recovered next
  launch) and sequence-safe file names handled.
- **Full field of view**: preview was fill-cropped to the tall
  screen, cutting roughly a third of the horizontal FOV versus
  the stock camera. Preview is now letterboxed at the capture
  aspect ratio between the bars, capture size matches the sensor
  native aspect, and tap-to-focus maps through the current
  lens/zoom crop.
- **Gallery thumbnail overflow**: bottom-left thumbnail bitmap
  drew outside its circular frame. Now a fixed 56dp rounded
  frame, centre-cropped and clipped, with margins and a session
  count badge; bottom row columns are fixed-width so nothing
  clips at narrow widths/display zoom.
- Transient camera errors retry in place instead of ejecting to
  the system camera; torch/flip/shutter explain on tap instead
  of being dead disabled buttons; window insets respected.

### Added
- **Wide/zoom lens options**: 0.5x ultra-wide | 1x main | 3x
  telephoto pills (where the hardware exposes them) via logical
  multi-camera zoom ratio, falling back to opening standalone
  physical cameras, then honest digital-zoom steps. Pinch and
  log-scale slider zoom across lenses; lens/zoom preserved across
  photo/video switch and captures. Generic focal-length
  discovery, nothing model-specific.


## [1.3.0 "Hive"] - 2026-12-20

Swarm release: six parallel workstreams integrated.

### Added
- CSV/JSON export, deadline due dates with calendar intent and
  .ics sharing, signed webhook to your own server on upload/report
  events, on-device blur warning, near-duplicate detection,
  auto-tag suggestions and smart project summary (all computed
  locally, no cloud).
- Server setup guide (Nextcloud/WebDAV/MinIO/S3/HTTPS), FAQ and
  PRIVACY.md; verification scripts and a CI verify job.

### Fixed
- Second adversarial fault hunt: ~60 more faults fixed across
  security (auth redirect leakage, path traversal, role/PIN
  lockout), crashes, sync/upload/backup data-loss paths and UX.
- Large projects: photo grid pagination, single-parse JSON,
  batched upload-state checks, WebDAV folder caching, thumbnail
  negative cache — 1,000-capture projects no longer build 1,000
  live cells or re-parse the queue per cell.

### Changed
- Plain-English UX pass: labelled camera button, top back
  headers, empty states with one clear action, progress dialogs,
  de-jargoned server setup, accessibility descriptions.
- 93 Rust core tests (was 58); native library ~10% smaller.

## [1.2.0 "Fixes"] - 2026-12-20


### Changed
- **Permanent release signing**: 1.2.0 re-signed with a single
  long-lived release key (cert SHA-256
  `d29099ba…e4b034`, full fingerprint in README "Signing"); CI
  signs with the same key via Actions secrets. 1.1.0-and-earlier
  users: export backup (More → Data, backup &
  storage), uninstall, install
  re-signed 1.2.0, import — the last uninstall transition.

A full fault audit of every feature (camera, projects, viewer,
markup, checklists/forms, reports/invoices, crew/roles, server
upload/sync/share, backup/import, search/map/timeline/feed,
settings/app lock, Rust core) with everything found fixed.
Includes the unreleased 1.1.1 camera-switch work. Verified by
58 Rust core tests, Java compile checks and a clean APK build
with CI. **Not yet verified on a real device.**

### Fixed
- **Camera**: Photo/Video pill switches in place both ways (was a
  toast in 1.1.0), obvious selected state, white photo shutter /
  red record-stop shutter, recording indicator with timer and
  silent-video labelling, mic permission asked once (silent video
  if denied, no loop), torch/zoom/focus genuinely apply while
  recording, gallery thumbnail + close button, document mode
  shows no dead Video button, camera open/session races and
  dead-preview paths fixed, capture watchdog, too-short/corrupt
  video discarded with retry, front/back/zoom/torch survive
  process death, stamp chip distinguishes photo stamp vs video
  GPS tag.
- **Projects & navigation**: edit and delete project added;
  dialogs no longer dismiss and lose typed input on validation
  errors; permission requests sequenced and no longer stack with
  onboarding/recovery/lock; deep links consumed once; screen,
  tab, search and per-project capture filter survive process
  death; bottom bar shows Activity/Reports selected; touch
  targets raised to 48dp; archived projects refuse capture;
  pending capture survives the note prompt and document flow;
  stale GPS (>10 min) no longer stamped, accuracy recorded;
  checklist ticks id-based with edit/delete and save-failure
  revert; manual before/after pairing reachable; report dates
  in local time with range validation.
- **Roles**: viewer role can no longer share/upload reports,
  sync, retry uploads, manage walkthroughs, pair captures, open
  server/branding settings, favourite, or edit forms/invoices;
  unknown crew role defaults to viewer; "act as" cannot
  escalate privilege; import/backup/restore are admin-only.
- **Viewer/markup/document/walkthrough**: stale image under new
  caption fixed, favourite state shown, voice-note re-record no
  longer destroys the old note on discard, speech/scan results
  pinned to the starting capture, markup tool/colour selection
  visible with undo/redo state, document double-save and
  cancel races fixed, walkthrough video slides playable,
  zoom preserved on resize, thumbnails never show the previous
  capture, JPEG writes atomic (temp + rename).
- **Upload/sync/share**: SigV4 correct for special characters
  and reverse-proxy prefixes, redirects re-signed and
  https-to-http refused, test-connection does a real probe and
  warns on plain http, queue no longer flips live uploads to
  pending, backoff with jitter and Retry-After, done-state tied
  to the configured server, sync detects project-ID collisions
  instead of overwriting, conflict copies atomic, client
  updates upload only referenced files (not originals/voice
  notes), credentials never ride in endpoint URLs.
- **Reports/forms/invoices**: PDF pagination with repeated
  headers, atomic report writes, form completion counts
  required items and required photos honestly, invoice money
  maths validated and saturating, duplicate invoice numbers
  blocked, stale editors cannot erase sign-offs, signature
  strokes survive rotation and blank signatures are rejected.
- **Data**: corrupt/partial JSON tolerated and recovered from
  backup, imported IDs/filenames cannot escape the project
  folder, zip import validation hardened (traversal, dupes,
  caps), storage cleanup only deletes originals whose hash
  still matches a confirmed upload, branding backed up.
- **Search/map/timeline/feed**: search race fixed, stale
  results refreshed, invalid coordinates filtered, map pins
  numbered to match rows, timeline handles unknown dates and
  reports its cap, feed comment delete/edit report honestly.
- **Settings/app lock**: consistent immediate-save settings,
  permission management section, PIN attempt lockout with
  backoff, biometric availability correct per Android version,
  returning from camera/share/picker no longer re-locks over
  the capture flow, single lock screen, FLAG_SECURE, recovery
  route if the keystore key is invalidated, lock installed
  from every activity.
- **Rust core**: tolerant JSON deserialisers, HTML escaping and
  URL encoding, strict form/invoice/zip/XML validation,
  Unicode-safe server paths and search, JNI boolean types
  corrected; 8 new audit tests (58 total).

## [1.1.0 "Look"] - 2026-12-20

A redesign release: new logo, new light UI, same features. The
shield-and-tick mark is gone, replaced by an original amber camera
under a roofline on deep navy (adaptive icon with monochrome
themed variant). The dark button-wall UI is replaced by a light,
photo-first layout: bottom navigation (Projects, Activity, centre
camera button, Reports, More), project cards with cover photos,
inline search and status chips, a server-setup banner when no
server is configured, and project screens organised into Photos /
Checklists / Reports / Info tabs. Camera, photo viewer and
onboarding were restyled to match. Every 1.0 feature remains
reachable; nothing was cut. Verified by the Rust core tests, a
clean APK build and CI. **Not yet verified on a real device** —
screenshots wait for that pass.

### Changed
- **New logo**: amber camera + roofline on navy, adaptive +
  monochrome icon layers, in-app mark, `branding/logo.svg`.
- **Light theme** throughout (white cards, slate text, blue
  primary actions); photo viewer/markup/compare stay dark.
- **Bottom navigation** with raised centre camera button;
  Activity and Reports tabs use a project picker when no project
  is open.
- **Projects home**: cover-photo cards, inline search, status
  chips, prominent New Project, server banner.
- **Project tabs**: Photos (date-headed grid, pairs,
  walkthroughs), Checklists (checklist, forms, sign-off),
  Reports (reports, client updates, invoices, branding), Info
  (feed, map, timeline, sync/uploads, export, status).
- **More tab** groups server/sync, crew, find, data and app
  settings; server setup is at most two taps from home.
- **Onboarding**: three illustrated pages (capture, your
  server, reports) with Skip/Next/Get started.

## [1.0.0 "Site Ready"] - 2026-12-20

The parity-complete release: every row of
[FEATURES.md](FEATURES.md) is Done, Equivalent or honestly
Not-equivalent (65 rows: 55 Done, 6 Done as Equivalent, 4 Not
equivalent — bundled OCR, the third-party integrations
marketplace, cloud AI and card payments). 1.0 is a hardening and
documentation release: no new feature surface, but the existing
one is made much harder to lose work in. Verified by 50 Rust
core tests, a clean APK build and CI. **Not yet verified on a
real device** — camera, GPS, sync against real WebDAV/S3
servers, background uploads, notifications and biometric unlock
still need that pass, and the release notes carry a checklist
for it. Nothing in this release claims otherwise.

### Added
- **Process-death capture recovery**: the in-flight capture is
  persisted before the camera (in-app or system) opens. If the
  app is killed while the camera is up, the pending fields are
  restored for the returning result; on a fresh launch a
  completed file stranded by process death is offered for
  recovery into its project (or discard), duplicate-guarded so
  a capture that did save is never added twice. The open
  project is restored from instance state; rotation was already
  handled via `configChanges` on every activity.
- **Markup drafts**: annotations autosave to a draft file after
  every change and are restored when the capture is reopened;
  Save and explicit Cancel delete the draft, leaving with Back
  keeps it.
- **Invoice/estimate drafts**: unsaved editor changes autosave
  on pause (exact field texts, including half-typed numbers)
  and reopening the documents screen offers resume/discard.
  Backgrounding mid-edit no longer rebuilds the editor over
  unsaved changes. Forms/checklists already saved every change.

### Changed
- **Atomic JSON writes with recovery**: `project.json`, crew,
  upload queue, form templates, drafts and sidecars are written
  to a temp file, fsynced and renamed over the target, keeping
  the previous good copy as `.bak`. A corrupt or empty JSON
  file falls back to its backup and heals; if both are
  unreadable the corrupt file is quarantined as
  `.corrupt-<millis>` instead of being silently overwritten.
- **Streaming large files**: S3 uploads now hash the file in
  chunks, sign, then stream the body (WebDAV/HTTPS already
  streamed), and capture SHA-256 hashing is streamed — very
  large videos never sit in memory. `project.json` sync still
  moves as bytes; it is small by design.
- **Permission-denial paths**: location is asked once, with a
  plain explanation when denied (date/time stamp only, where to
  grant it later) instead of re-asking every launch. Camera,
  microphone, notification and biometric denial already
  degraded gracefully and still do.
- **Friendlier network errors**: unknown host, connection
  refused, timeout, TLS/certificate and missing-file failures
  now say what to check instead of surfacing raw exceptions.
- **Android backup disabled** (`allowBackup=false`): server
  credentials are KeyStore-bound to the phone, and project data
  leaves only via your server or an export/backup you run.
- Rust core formatted with `cargo fmt`; corrupt/empty/
  wrong-shape JSON resilience tests added (50 tests total);
  dead imports removed. Remaining `javac -Xlint` warnings are
  deprecations kept for minSdk 26 compatibility.
- Docs finalised: FEATURES.md audited row by row, README
  own-server setup guide (Nextcloud WebDAV and MinIO S3
  walkthroughs), privacy/permissions table, post-1.0 roadmap.

### Notes
- Signing: as with every release so far, the published APK is
  signed with the throwaway CI keystore generated by
  `build.sh` — there is no long-lived release key yet, so
  install it as a fresh app / expect to uninstall before a
  future differently-signed build. This is stated, not hidden.
- Still not equivalent, by design or by licence/size: bundled
  OCR (manual document text instead), barcode engine (scanner
  app or manual entry), offline map tiles (plotted canvas +
  open-in-maps), third-party integrations marketplace, cloud
  AI, card payments (bank details on the invoice instead).

## [0.6.0 "Find"] - 2026-12-20

Finding things again, plus SiteCam's own camera. Search, map and
timeline run entirely on the phone over data already there; the
in-app camera writes into the same stamp/GPS/hash/upload pipeline
as the system camera, which remains a settings choice and the
automatic fallback if the in-app camera ever fails.

### Added
- **In-app camera** (Camera2, no AndroidX): photo and video
  (MediaRecorder, 3-minute cap) with torch toggle, pinch + slider
  zoom (digital crop region), front/back switch, rule-of-thirds
  grid overlay and tap-to-focus metering. The file lands in the
  project folder under the pending capture name, so stamping, live
  GPS, hashing, note/tags and auto-upload are unchanged. Any error
  — permission denied, no camera, session failure — falls back to
  the system camera app for the same capture; Settings can also
  choose the system camera permanently. Document scans use the
  same camera choice.
- **Search**: across projects (name/client/address/status),
  captures (note, tags, codes, transcript, document text, author,
  measurements, file name), comments and estimates/invoices
  (number, client, status, line items). Every word must match
  (AND), whole-word and phrase matches rank higher, scoring lives
  in the Rust core; results are grouped and tap through to the
  project, capture or invoice list.
- **Project status, cover, archive**: active / on hold / complete /
  archived per project, list filter by status (archived hidden
  until picked), cover photo per project (long-press a capture;
  newest is the default) shown in the project list.
- **Favourites**: star captures from the grid long-press menu or
  the viewer; favourite counts in the project list and timeline.
- **Capture filters/sort**: type, date (today/7/30 days), tag,
  author, favourites-only, and newest/oldest/favourites-first
  ordering — applied by the Rust core, with a showing-X-of-Y line
  and one-tap clear.
- **Duplicate detection**: captures sharing a SHA-256, across all
  projects or one project, grouped oldest-first; tapping a copy
  opens it. Nothing is auto-deleted.
- **Map**: GPS captures plotted on a lat/lon canvas (longitude
  scaled by cos(latitude), north marked, tap a pin), coordinate
  list with distance/bearing from here (Rust haversine, metric or
  imperial per settings), and open-in-maps via a `geo:` intent.
  No map tiles are bundled (size/licensing) — stated on screen.
- **Timeline**: captures + activity across all projects or one
  project, grouped by local day (Today/Yesterday/date), tapping
  through to captures/projects. Project feed activity is also
  day-grouped now.
- **Settings hub**: stamp format (date/time/GPS combinations for
  new burned-in stamps and on-screen stamps; reports keep the
  full stamp), distance units, camera choice + grid, and links to
  server, branding, crew and data/storage. Help and about live
  here too.
- **Onboarding**: first-run welcome explaining the own-server
  model (skip-able, shown once, replayable from Settings).
- **App lock**: optional 4-8 digit PIN — only a salted, iterated
  SHA-256 (Rust core) is kept, itself encrypted with an
  AndroidKeyStore key; the PIN is never stored. Optional
  fingerprint/face unlock via the framework BiometricPrompt
  (API 28+, availability checked, PIN always the fallback) and a
  re-lock timeout (immediately / 1 / 5 / 15 minutes / app start
  only). It is a privacy screen for the app UI, not device
  encryption, and Settings says so.
- **Polish/accessibility**: 48dp minimum touch targets on shared
  buttons/fields, content descriptions on controls, grid cells,
  covers and the map plot, empty states for search/map/timeline/
  filters, and an in-memory LRU thumbnail cache (keyed by path,
  size and mtime) so grid rebuilds stop re-decoding JPEGs.
- Rust core: search scoring, capture filter/sort, duplicate
  grouping, haversine/bearing/compass/distance formatting, PIN
  hashing/verification, project status normalisation, stamp
  formats, `status`/`cover_capture_id`/`favourite` model fields
  with serde defaults for old files. 48 tests total.

### Notes
- The in-app camera is the riskiest piece in this release and is
  **not device-tested**: verified by core tests, a clean APK build
  and CI only. That is exactly why every failure path falls back
  to the system camera and the system camera stays a settings
  choice. Camera, biometric prompt and app-lock timing all need a
  real-device pass before 1.0.
- Search covers data on this phone; projects only on your server
  appear after download/sync, as before.

## [0.5.0 "Crew"] - 2026-12-20

Team, share and sync — in SiteCam's model. No accounts, no
proprietary cloud: crew profiles are local, projects sync through
the same folder on your own WebDAV/S3 server that uploads already
use, and share links are URLs on that server.

### Added
- **Crew profiles & roles**: local profiles (name, avatar colour /
  initials, admin / crew / client-viewer) with current-user
  selection. Captures, comments, forms, invoices and checklist
  ticks are stamped with their author. Viewers are read-only
  (capture/edit/forms/invoices/sign-off disabled), crew can capture
  and comment, only admins manage crew/server settings/branding,
  delete captures/forms/invoices and clean up storage. The crew
  list travels as a snapshot inside `project.json` (deleted
  profiles are tombstoned so snapshots cannot resurrect them).
  Roles gate this phone's UI, not server access — stated in-app.
- **Comments & @mentions**: comment on captures or the project,
  edit/delete your own (admins any), `@Name` / `@"Full Name"` /
  first-name mentions resolved against the crew list in the Rust
  core. Comments appear in the feed, on the capture, and in
  reports (client update included).
- **Project feed / activity log**: captures, comments, checklist
  ticks, forms started/completed, invoices created/sent, sign-offs,
  uploads, syncs, shares, exports and integrity checks, newest
  first (newest 500 kept), stored in `project.json` so it syncs
  and exports with the project.
- **Two-way sync (WebDAV + S3)**: `project.json` syncs at
  `<Project>/project.json` beside the existing
  `<Project>/<date>/<file>` capture layout. WebDAV PROPFIND
  (Depth: infinity with a Depth: 1 walk fallback) and S3
  ListObjectsV2 (SigV4-signed GET with canonical query) listing
  parsers live in the Rust core. Discover and import shared
  projects from the server root, pull missing/changed capture
  files, push changes, manual sync per project with status, and
  optional auto-sync when a project opens. Conflict handling:
  change is detected by content hash against the last sync;
  last-write-wins by `updated_at`; the losing copy is always
  preserved in the project folder and uploaded to
  `<Project>/conflicts/`, with a dialog + notification. HTTPS-PUT
  endpoints are write-only, so sync explains it needs WebDAV/S3.
- **Client updates & share links**: branded client-update page
  uploaded to `<Project>/client-update.html` (image references
  rewritten to the server date folders so it renders in place),
  plus share links for captures, PDF/HTML reports, invoice PDFs
  and the project folder, shared via the share sheet. Every flow
  states the link only works if the user's server lets the
  recipient in.
- **Notifications**: local upload complete/failed and sync result
  notifications with channels; `POST_NOTIFICATIONS` requested
  once, gracefully optional.
- **Background uploads**: foreground service (`dataSync` type,
  `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` at
  targetSdk 34) drains the queue after leaving the app, with an
  ongoing notification; graceful in-process fallback if the
  service cannot start.
- **Export / import / backup / restore**: project zip and full
  backup zip (projects, crew, form templates, logo) via the
  Storage Access Framework. Zip entry validation (traversal,
  absolute paths, duplicates, required entries) in the Rust core
  before extraction; colliding project ids import as copies —
  import never overwrites. Server credentials are excluded
  (device-bound AndroidKeyStore encryption) and the UI says to
  re-enter them after restoring elsewhere.
- **Integrity check & storage management**: re-hash capture
  originals (streaming) against capture-time hashes with core
  statuses (ok / changed / missing / no hash / removed after
  upload); per-project storage usage; optional deletion of local
  originals whose upload is confirmed done (warning first,
  metadata/sidecar/thumbnail kept, explicit re-download from the
  server; normal sync does not resurrect them).
- Rust core: crew/roles/initials, comments, activity model,
  mention parsing, sync decision logic (single- and two-hash),
  conflict file naming, zip manifest/entry validation, integrity
  report, WebDAV/S3 listing parsers, SigV4 with canonical query,
  share-URL construction, byte formatting. 39 tests total.

### Notes
- Sync is whole-project last-write-wins; there is no per-field
  merge. Conflict copies are the safety net, and the result
  dialog says when one was preserved.
- Not device-tested: verified by core tests, a clean APK build and
  CI. Sync against real WebDAV/S3 servers, the foreground service
  and notifications need a real-device pass.

## [0.4.0 "Reports"] - 2026-12-20

Paperwork catches up with capture: branded PDF/HTML reports with
templates and filters, real forms with required photos and fields,
estimates/invoices with exact totals, and signature sign-off — all
on-device, shared or uploaded to your own server like everything
else.

### Added
- **PDF reports** (Android `PdfDocument`, A4, paginated): branded
  header with company name/logo/colour, project summary, checklist,
  form results with attached photos, before/after pairs side by
  side, captures with embedded downsampled images (video frame for
  video), stamps, notes, tags, transcripts, codes, measurements,
  hashes (Detailed), and sign-off signatures. Share through the
  share sheet or queue for upload to your server, alongside HTML.
- **Report options**: template (Standard / Client update /
  Detailed), date-range and tag filters, and include/exclude
  toggles for checklist, before/after pairs, voice
  notes/transcripts, forms and sign-off. Filtering and template
  logic live in the Rust core, so HTML and PDF include exactly the
  same captures. Client update hides hashes/codes/measurements;
  Detailed adds hashes, document text and walkthrough sections.
  (Standard no longer prints hashes/document text — use Detailed.)
- **Company branding**: company name, header colour (presets or
  custom `#RRGGBB`) and a logo image picked from your files and
  stored locally (downsampled PNG). Applied to HTML reports
  (logo embedded), PDF reports and invoices.
- **Forms & checklist templates**: built-in First fix, Second fix
  and Snagging templates; custom templates typed line-by-line
  (`Label | check|text|number|yesno|date | required | photo`),
  saved from a filled form, or saved from the project checklist.
  Form instances per project show completion % and what is still
  needed. Required-photo items cannot be ticked until a photo is
  attached — take one now (it becomes a stamped, hashed project
  capture) or pick an existing capture. Required fields are
  validated in the core (number, yes/no, real calendar dates).
  Results appear in reports.
- **Estimates & invoices**: line items (description, quantity,
  unit price), tax/VAT rate, discount, subtotal/tax/total computed
  in the Rust core in integer minor units with half-away-from-zero
  rounding (no floats near money). Number, client, issue/due
  dates, status (draft/sent/paid/accepted), currency symbol, notes
  and bank details for payment instructions. Branded PDF and HTML
  generation, share or upload to your server. No card payments —
  pay however you already take payment (see FEATURES.md).
- **Signature sign-off**: draw on a signing pad, add the signer's
  name; the PNG is saved in the project folder with name/date and
  attached to the project or to an invoice/estimate, shown in
  PDF/HTML reports and invoice documents, and queued for upload
  when auto-upload is on.
- Rust core: branding/report-options filtering and templates, form
  templates/validation/completion, money parsing/formatting,
  invoice model/totals/validation, invoice HTML, sign-offs — all
  with serde defaults so pre-0.4.0 project files keep working.
  30 tests total.
- Upload queue: generated documents (report/invoice PDF+HTML,
  signatures) can be queued for your server; regenerating a
  document re-queues it. Deleting a capture that a form item
  required unticks that item.

### Notes
- HTML reports still reference capture files by name (share/upload
  them with the project folder for images); PDF embeds images.
- Not device-tested: verified by core tests, a clean APK build and
  CI. PDF layout and the signing pad need a real-device pass.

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
