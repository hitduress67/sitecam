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

## What it does (0.4.0 "Reports")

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

Known limits, honestly: HTML reports reference capture files by
name (PDF embeds them), uploads run while the app process is alive
(the queue persists across restarts and resumes on next open; there
is no background service yet), video captures carry their stamp in
metadata and reports rather than burned into frames, very large files
are hashed/uploaded from memory on the S3 path, document crop is
rectangular with no perspective correction or OCR, barcode scanning
needs an installed scanner app (or manual entry), speech-to-text
depends on the device's recogniser service, and capture still uses
your system camera app (in-app camera controls are planned).

Screenshots will be added once the first release has been used on a real
device; placeholder images would not be honest.

## How it's built

- `core/` — Rust crate (`sitecam-core`): domain model, stamp
  formatting, integrity hashing, SigV4 signing, upload paths,
  report filtering/templates and HTML generation, form validation,
  money/invoice totals, unit tests.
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
**0.4.0 "Reports"**. Android `versionCode` is derived from the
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
