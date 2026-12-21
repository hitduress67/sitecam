# SiteCam

![SiteCam logo](branding/logo.svg)

**Your site, your server.**

SiteCam is an Android app for documenting work on site that saves
straight to **your own server**: create a project for the job, capture
photos and video stamped with the date, time and GPS coordinates, add
notes and tags, tick off a checklist, and have every capture uploaded
automatically to a server you control — WebDAV, S3-compatible storage
(MinIO, Backblaze B2, AWS) or a plain HTTPS endpoint. No SiteCam
account, no default cloud, no subscription, no trackers.

It is inspired by job-site documentation tools, but built the opposite
way round: your footage goes to your server, not somebody else's. The
only network traffic SiteCam ever makes is to the server endpoint
you configure in Server settings, plus — only if you set one — a
webhook URL on your own server that gets a small signed
notification when an upload completes or a report is generated.
Until you configure either, everything stays on the phone and the
app works fully offline.

## Who it's for

Contractors, tradespeople, site managers, inspectors and anyone else
who has to prove what a job looked like, when, and where — and who
would rather keep that evidence on a server they control (a Nextcloud
box, a NAS, a MinIO/B2 bucket) than in a vendor's cloud on a
per-seat subscription. It suits one person or a small crew sharing
one server folder. It is not a hosted team platform: there are no
SiteCam accounts, no real-time collaboration, no integration
marketplace and no card payments (see [FEATURES.md](FEATURES.md) for
the honest equivalents and non-equivalents), and share links only
open for recipients your own server lets in.

## Install

Android 8.0 (API 26) or newer; release APKs are `arm64-v8a`.
Download `SiteCam-<version>-arm64-v8a.apk` from this repository's
GitHub Releases and open it on the phone (Android will ask you to
allow installs from your browser/files app once — normal for an APK
outside an app store; SiteCam is not currently on Google Play or
F-Droid). No server is needed to start: everything works offline,
and a server can be added later in **More → Server settings**.

Updates install in place over previous versions — with one
exception: coming from 1.1.0 or earlier, read the transition note
under [Signing](#signing) first (backup, uninstall, install,
restore), or Android will refuse the update. Common install and
update problems are covered in [docs/FAQ.md](docs/FAQ.md).

Honest status: 1.8.0 is verified by 113 Rust core tests, Java compile
checks, a clean APK build and CI, plus repeated fault-hunt audits.
The camera was reworked in 1.4.0 from real Galaxy S23 FE testing of
1.3.0 and redesigned in 1.8.0, which has **not yet had a real-device
pass**
(in-app camera lenses, GPS, sync against real servers, background
uploads, notifications, biometric unlock). Screenshots will be added
once that pass is done; placeholder images would not be honest.

## What it does (1.8.0)

- **Stay-in-camera capture** (1.4.0, camera redesigned 1.8.0
  "Lens" after a clean-room investigation of the CompanyCam
  camera's UX patterns): shoot photo after photo without leaving
  the camera — captures finalise (stamp/GPS/hash/upload queue)
  in the background and land in a session tray (tap the
  thumbnail to review, tag, markup or delete; Done finishes with
  an optional session tag/note). Full-width preview at the
  capture aspect (4:3 full sensor or 16:9, no fill-crop, so the
  framing is exactly what the photo gets) with floating chrome:
  Photo/Video/Scan/Walkthrough mode pills, 0.5x/1x/3x lens
  circles where the phone exposes those lenses, flash
  off/on/auto/torch, grid, tappable project pill to switch
  project mid-session, volume-key shutter, and optional
  voice-note dictation after each capture. Pinch zoom crosses
  lenses, tap-to-focus maps through the current crop, landscape
  works, and transient camera errors recover in place instead of
  ejecting you to the system camera.

- **Projects** — one per job, with client, site address and an
  optional due date (calendar intent / `.ics` share), shown as
  cover-photo cards. Bottom navigation: Projects, Activity, a centre
  camera button, Reports and More; each project has Photos,
  Checklists, Reports and Info tabs.
- **Your server, auto-upload** — configure a WebDAV, S3-compatible or
  HTTPS-PUT endpoint once; captures (original + stamped copy + metadata
  sidecar) upload automatically into `<Project>/<date>/` on your
  server, with a persistent retry queue, Wi-Fi-only option, per-capture
  upload state, manual upload/retry, and credentials encrypted with
  AndroidKeyStore. See "Server setup" below.
- **Stamped captures** — photos and video taken with SiteCam's own
  camera (torch, pinch/slider zoom, front/back, grid overlay,
  tap-to-focus) or your system camera app (settings choice, and the
  automatic fallback if the in-app camera ever fails), saved into
  the project with a metadata sidecar: timestamp, GPS (a live fix at
  capture time if you grant location permission), note, tags, and a
  SHA-256 hash pinning the original file's contents at capture time.
  The date/time + coordinates stamp is also burned into a copy of each
  photo; the original is left untouched.
- **Photo grid and viewer** — captures as thumbnails per project, with a
  full-screen pinch-zoom viewer, prev/next navigation, and edit or
  delete for each capture's note and tags.
- **Markup & measurements** — draw on a photo with pen, arrow,
  rectangle, circle and text labels (colours, stroke width, undo/redo,
  clear), or drag a dimension line and enter the value you measured
  (mm/cm/m/in/ft). Saved as a `<name>_markup.jpg` copy; the original
  is untouched. Grid, viewer, report and upload prefer the markup copy.
- **Before/after** — pair two captures manually in the viewer or from
  `before`/`after` tags, then compare side by side with synced pinch
  zoom. Pairs get their own section in the HTML report.
- **Voice notes** — record an audio note on any capture (microphone
  permission, only when you record), play it back in the viewer, and
  dictate a transcript with Android's speech recogniser (offline
  recognition requested; availability depends on the device — SiteCam
  itself sends nothing anywhere). Audio uploads with the capture.
- **Document scanning** — photograph a document, drag the crop corners
  to the page, rotate, and save a grayscale/contrast-enhanced scan
  copy as a document capture. The crop is rectangular (no perspective
  correction) and no OCR engine is bundled, so document text is a
  manual field rather than faked recognition.
- **Barcode/QR codes** — scan with an installed scanner app (ZXing
  intent) or enter a code manually; codes are stored on the capture
  and shown in the viewer and report. No barcode engine is bundled.
- **Walkthroughs** — order captures into a named sequence and play it
  as a slideshow with stamps and notes.
- **Checklists** — per-project items you can tick off as the job goes.
- **Forms & templates** — First fix, Second fix and Snagging
  templates built in, plus your own (typed line-by-line, saved from
  a filled form, or saved from the project checklist). Required-
  photo items cannot be ticked until a photo is attached (taken now
  or picked from captures); required text/number/yes-no/date fields
  are validated, with completion % per form.
- **Reports, PDF and HTML** — branded (company name, logo, header
  colour) reports with Standard / Client update / Detailed
  templates, date-range and tag filters, and section toggles
  (checklist, before/after, transcripts, forms, sign-off). PDF
  embeds the photos; HTML references the capture files beside it.
  Share either, or queue it for upload to your server.
- **Estimates & invoices** — line items, tax/VAT, discount and
  totals computed exactly in integer pence/cents by the core;
  number, client, dates, status, bank details for payment
  instructions; branded PDF/HTML to share or upload. No card
  payments — the document is the equivalent, payment stays however
  you already take it.
- **Signature sign-off** — draw a signature, add the signer's name,
  attach it to the project or an invoice/estimate; it appears in
  reports and invoice documents.
- **Crew & roles** — local profiles (name, colour/initials, admin /
  crew / client-viewer) with a current-user switcher. Captures,
  comments, forms and invoices are stamped with their author;
  viewers are read-only, only admins manage crew/server settings
  and delete. There are no SiteCam accounts: profiles live on the
  phone and travel as a snapshot inside each project on your
  server. Roles gate the phone's screens, not server access —
  anyone who can write to your server folder can write files there.
- **Comments, @mentions & feed** — comment on captures or the
  project (edit/delete your own, admins any), `@Name` mentions
  resolve against the crew list, and every project has an activity
  feed: captures, comments, checklist ticks, forms completed,
  invoices sent, uploads, syncs and shares.
- **Two-way sync with your server** — WebDAV (PROPFIND/GET/PUT) and
  S3-compatible (ListObjectsV2 signed GET) sync `project.json` plus
  capture files through the same `<Project>/` folder uploads use.
  Download shared projects other phones put there, sync manually or
  automatically when a project opens, and see per-project sync
  status. Conflicts are last-write-wins by modification time,
  detected by content hash — and the losing copy is always
  preserved locally and in `<Project>/conflicts/` on the server,
  with a notice, never silently lost. When the winning copy has
  deleted captures the server copy still had, sync removes those
  capture files from the server too (after the new `project.json`
  is safely pushed) and says so. HTTPS-PUT endpoints are
  write-only, so sync needs WebDAV or S3 (uploads/share links
  still work over HTTPS PUT).
- **Client updates & share links** — generate a branded
  client-update page, upload it to `<Project>/client-update.html`
  on your server, and share its URL; same for individual captures,
  reports, invoices and the project folder. The link only opens
  for the recipient if your server lets them in (public/shared
  folder or their own login) — SiteCam has no cloud to host it.
- **Background uploads & notifications** — the upload queue drains
  in a foreground service (dataSync type, ongoing notification) so
  it survives leaving the app, with local notifications for upload
  complete/failed and sync results. Notification permission is
  optional; denied just means no notifications.
- **Export, backup & storage** — export a project zip or back up
  everything (projects, crew, templates, logo) through the system
  file picker; import/restore validates the zip in the core and
  never overwrites (colliding ids import as copies). Server
  credentials are never in a backup — they are encrypted with a
  key bound to the phone. Integrity check re-hashes captures
  against their capture-time hashes; storage view shows usage per
  project and can delete local originals whose upload is confirmed
  (metadata + thumbnail stay, original remains on your server and
  can be re-downloaded explicitly).
- **Exports & webhook, no marketplace** — captures/project CSV and
  project/all-projects JSON for spreadsheets and other tools,
  deadline `.ics`/calendar intent, and an optional signed webhook
  (HMAC-SHA256, `X-SiteCam-Event`/`-Delivery`/`-Signature` headers,
  bounded retry, de-duplication id) POSTed to a URL on your own
  server on upload-complete/report-generated. The signing secret
  is encrypted on the phone and never sent. See
  [docs/SERVER-SETUP.md](docs/SERVER-SETUP.md#webhook-optional).
- **On-device analysis, no cloud AI** — blur/low-detail warning,
  near-duplicate detection, auto-tag suggestions and a smart
  project summary, all computed locally from perceptual hashes
  stored with the capture. Nothing is uploaded for analysis.
- **Find it again** — search across projects, clients, addresses,
  notes, tags, codes, transcripts, comments and invoices; filter
  captures by type/date/tag/author/favourites and sort them; star
  favourites; set project status (active/on hold/complete/archived)
  and a cover photo; spot duplicate captures by SHA-256; see GPS
  captures on a plotted map with distance/bearing from here and
  open-in-maps; browse a day-grouped timeline across projects.
- **Settings, onboarding, app lock** — stamp format, metric/imperial
  units and camera choice in one settings hub; a skip-able first-run
  tour explaining the own-server model; optional PIN app lock
  (salted hash encrypted with AndroidKeyStore, PIN never stored)
  with fingerprint/face unlock where the device offers it and a
  re-lock timeout.
- **Hardened for site use (1.0.0)** — a capture in progress
  survives the app being killed while the camera is open (the
  completed file is offered for recovery, never silently stranded
  or duplicated); unsaved markup and invoice edits autosave as
  drafts; every JSON file is written atomically with the previous
  good copy kept as a backup, and a corrupt file is quarantined
  rather than overwritten; very large videos hash and upload
  (including S3) as a stream instead of loading into memory.
- **No middleman** — no sign-up, no subscription, no tracking, no
  default cloud. The `INTERNET` permission exists solely to reach the
  server (and optional webhook URL) you configure.

## Server setup

Step-by-step guides for Nextcloud, generic WebDAV, MinIO/other
S3-compatible storage and a bearer-token HTTPS endpoint — exact
fields, test connection, auto-upload/Wi-Fi-only and troubleshooting
(401/403, self-signed certificates, path mistakes) — are in
[docs/SERVER-SETUP.md](docs/SERVER-SETUP.md). The short version:

SiteCam works fully offline with no server at all. When you do
configure one, everything goes to that endpoint and nowhere else:
captures land in `<Project>/<YYYY-MM-DD>/`, sync uses
`<Project>/project.json` in the same folder, and client-update
pages and share links are URLs on that server. Open
**⚙ Server settings**, pick a type, and use **Test connection**
before saving.

### WebDAV — e.g. Nextcloud

- Create a folder for SiteCam in Nextcloud (say `SiteCam`) and,
  recommended, an **app password** (Nextcloud Settings → Security →
  Devices & sessions) so SiteCam never holds your main password
  and you can revoke it on its own.
- Endpoint: `https://your-nextcloud.example.com/remote.php/dav/files/<username>/SiteCam`
  (ownCloud uses the same shape; a plain Apache/nginx DAV folder
  is just its URL). Create the `SiteCam` folder first — SiteCam
  creates the project/date folders inside it, not the folder
  itself.
- Username: your Nextcloud username. Password: the app password.
- SiteCam creates `<Project>/<date>/` folders with MKCOL and PUTs
  each file; two-way sync reads them back with PROPFIND/GET.
  Share links only open for recipients your Nextcloud sharing
  lets in — SiteCam cannot make a private folder public.

### S3-compatible — e.g. MinIO

- Create a bucket (say `sitecam`) and a dedicated access key
  whose policy allows get/put/list on that bucket only.
- Endpoint: `https://minio.example.com:9000` (your MinIO, or a
  Backblaze B2 / AWS regional endpoint). Bucket: `sitecam`.
  Region: whatever your server reports (`us-east-1` is MinIO's
  default). Access key / secret key: the dedicated pair.
- Uploads are path-style PUTs signed with AWS Signature
  Version 4 (signing lives in the Rust core, unit-tested against
  known answers); sync lists with ListObjectsV2. Large files are
  hashed and streamed, not loaded into memory, and files over
  4.5 GB use S3 multipart upload (64 MiB parts, aborted on
  failure so orphaned parts do not fill the bucket). If your
  endpoint already names the bucket as a virtual host
  (`https://sitecam.s3.…`), SiteCam detects that and does not
  duplicate the bucket in the path.

### Generic HTTPS PUT

Any endpoint that accepts `PUT /<project>/<date>/<file>` with an
`Authorization: Bearer <token>` header. Uploads and share links
work; two-way sync needs WebDAV or S3 because a write-only
endpoint cannot be listed or read back.

Auto-upload and auto-sync are **off by default** (Wi-Fi-only
defaults on): tick **Auto-upload after capture** in Server settings
if you want captures to go up on their own; a manual upload ignores
the Wi-Fi-only gate. Prefer `https://` endpoints: `http://` is
accepted for LAN servers but sends credentials unencrypted, and the
app warns when you save one (the manifest therefore allows
cleartext traffic, but only ever to the endpoint you configured). Self-signed certificates are not
accepted (Android system trust only, no ignore-errors switch) —
use a publicly trusted certificate or LAN `http://`. Credentials
are stored encrypted via AndroidKeyStore (AES-GCM), are bound to this phone (never in
backups or exports), and are never logged.

## Privacy & permissions

No account, no analytics, no trackers, no default cloud, no
third-party endpoints in the code: the only network traffic is
to the server you configure (plus your optional webhook URL), and
until you configure either the app makes none. Android backup of app data is disabled; your data
leaves the phone only via your server, a share you start, or an
export/backup file you explicitly create. Full detail — data flows,
the exact permission list, credential storage, backup behaviour and
deletion — is in [PRIVACY.md](PRIVACY.md).

| Permission | Why | If denied |
|---|---|---|
| Location (fine/coarse) | GPS stamp on captures | Asked once; captures stamp date/time only |
| Camera | In-app camera | Falls back to the system camera app |
| Microphone | Voice notes, video audio | Voice notes unavailable; video records silent |
| Notifications | Upload/sync results | Uploads still run, silently |
| Internet / network state | Your server/webhook; Wi-Fi-only gate | — (core to the own-server model) |
| Foreground service (dataSync) | Background upload queue | — |
| Biometric | Optional app-lock unlock | PIN unlock still works |

Speech-to-text uses Android's recogniser with offline
recognition requested — whether that stays on-device depends on
the recogniser service your phone provides; SiteCam itself sends
no audio anywhere. Barcode scanning hands off to a scanner app
you installed, or manual entry.

Known limits, honestly: HTML reports reference capture files by
name (PDF embeds them; the client-update page rewrites references
to the server date folders), two-way sync is whole-project
last-write-wins (no per-field merge — conflict copies are the
safety net), share links depend on your server's access rules,
video captures carry their stamp in
metadata and reports rather than burned into frames, document crop is
rectangular with no perspective correction or OCR, barcode scanning
needs an installed scanner app (or manual entry), speech-to-text
depends on the device's recogniser service, the map is a plotted
coordinate canvas with no bundled tiles (open-in-maps hands off to
your maps app), WebDAV uploads have no chunked/resume protocol (a
huge video interrupted mid-PUT restarts and may hit your server's
size limit — S3 gets multipart instead), and the in-app camera,
biometric unlock and other device paths still need a full
real-device pass at 1.5.0 — the system camera fallback exists
precisely so a camera failure never loses a shot.

## How it's built

- `core/` — Rust crate (`sitecam-core`): domain model, stamp
  formatting, integrity hashing, SigV4 signing, upload paths,
  report filtering/templates and HTML generation, form validation,
  money/invoice totals, crew/mentions, sync conflict decisions,
  zip validation, WebDAV/S3 listing parsers, search scoring,
  capture filters, duplicate/near-duplicate grouping,
  haversine/bearing, PIN hashing, CSV/JSON/.ics export, webhook
  request building/signing, unit tests (113).
- `app/` — thin Android shell (Java, programmatic UI)
  calling the Rust core over JNI.
- No Gradle. `build.sh` runs cargo → aapt2 → javac → d8 → zipalign →
  apksigner, the same pipeline as its sibling project Pavise.

### Building

You need a JDK 17 (`javac`/`keytool` on `PATH`), the Android SDK
(build-tools with `aapt2`/`d8`/`zipalign`/`apksigner`, plus a
platform `android.jar`) and NDK, Rust with the Android target, and
`zip`. No Gradle. `build.sh` finds the SDK via `ANDROID_SDK_ROOT` /
`ANDROID_HOME` (default `~/android-sdk`), the newest build-tools,
platform and NDK under it unless `BUILD_TOOLS`, `PLATFORM_JAR` or
`ANDROID_NDK_HOME` say otherwise, and reads the version from the
manifest (`VERSION` / `VERSION_CODE` override it). The APK lands in
`dist/SiteCam-<version>-<abi>.apk`:

```sh
rustup target add aarch64-linux-android
./build.sh                 # arm64-v8a APK in dist/ (phones)
ABI=x86_64 ./build.sh      # emulator ABI (also: armeabi-v7a)
SIGN=0 ./build.sh          # unsigned smoke build
cd core && cargo test      # core unit tests (113, host-side)
```

Signing a build you intend to install over a release: see
[Signing](#signing) — without the permanent keystore, `build.sh`
falls back to a throwaway key with a loud warning, and that APK
will not update over a permanent-signed install. CI
(`.github/workflows/build.yml`) runs the core tests and the same
`./build.sh` on every push/PR.

## Signing

Since 1.2.0 (re-signed 2026-12-20) every SiteCam release is signed
with one permanent release key (RSA 4096, alias `sitecam`), so
updates install cleanly over previous versions. Certificate
SHA-256 fingerprint:

```
d2:90:99:ba:f3:77:a8:f1:2e:90:d4:76:24:60:d2:8a:63:f9:e4:87:bf:82:09:a6:43:37:9b:7b:0c:e4:b0:34
```

Verify an APK with
`apksigner verify --print-certs SiteCam-<version>-arm64-v8a.apk`
and check the signer SHA-256 digest matches. The keystore itself
is never in this repo; CI receives it via GitHub Actions secrets,
local builds via `KEYSTORE`/`KS_PASS`/`KS_ALIAS` environment
variables (or the maintainer's private keystore path, which
`build.sh` picks up automatically). Without a keystore, `build.sh`
generates a throwaway one with a loud warning — throwaway-signed
APKs cannot update over permanent-signed installs and must never
be published.

**Transition from 1.1.0 and earlier:** 1.0.0/1.1.0 and the first
1.2.0 build were each signed with different throwaway keys, so
the re-signed 1.2.0 cannot install over them. Export a backup
first (**More → Data, backup & storage**), uninstall the old
version, install the re-signed 1.2.0, then import the backup. This is the last
uninstall transition; every later update installs in place.

## Versioning

Semantic versioning with a codename per release, e.g.
**1.0.0 "Site Ready"**. Android `versionCode` is derived from the
version: `major*10000 + minor*100 + patch` (0.1.0 → 100 going forward;
the initial 0.1.0 build shipped with versionCode 1 before the scheme
was written down, and codes only ever increase from there).

## Documentation

- [docs/SERVER-SETUP.md](docs/SERVER-SETUP.md) — Nextcloud/WebDAV,
  MinIO/S3-compatible and HTTPS-PUT setup, the optional webhook,
  step by step, with troubleshooting.
- [docs/FAQ.md](docs/FAQ.md) — installing/updating/signing, camera
  lenses, uploads that wait, backup/restore, permissions, where
  data lives, integrity check, app-lock recovery limits, storage
  cleanup.
- [PRIVACY.md](PRIVACY.md) — data flows, exact permissions,
  credential storage, backup behaviour, deletion.
- [CHANGELOG.md](CHANGELOG.md) — what changed in each release.
- [docs/ROADMAP.md](docs/ROADMAP.md) — what shipped, what is next.
- [FEATURES.md](FEATURES.md) — the honest parity matrix against
CompanyCam-style feature sets: what is done, what is planned for
which release, what has an own-server/on-device equivalent, and what
is not equivalent and why. Parity is claimed only for shipped
features.

## Licence

MIT — see [LICENSE](LICENSE). SiteCam is a single-maintainer project
by [hitduress67](https://github.com/hitduress67).
