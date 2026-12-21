# SiteCam privacy

SiteCam is a job-site documentation app built around one rule:
**your site, your server.** There is no SiteCam account, no default
cloud, no subscription, no analytics and no trackers. This document
describes exactly what data the app holds, where it can go, and what
it never does. It describes the app as built (version 1.5.0); the
source is in this repository if you want to check.

## The short version

- Until you configure a server (or a webhook), SiteCam makes **no
  network traffic at all** and works fully offline.
- The only network destinations the app can contact are the endpoint
  **you** type into **More → Server settings** (WebDAV,
  S3-compatible storage, or an HTTPS PUT endpoint) and, if you set
  one, the webhook URL **you** type into Settings. There are no
  third-party endpoints, SDKs, ads or analytics in the code; the
  only HTTP client use in the app talks to that endpoint.
- Data otherwise leaves the phone only when you start a share, or
  create an export/backup file and choose where it goes.

## What data SiteCam holds, and where

Everything is stored in SiteCam's private app storage on your phone:

- **Projects**: name, client, site address, status, checklist,
  forms, comments, activity feed, estimates/invoices, signatures,
  and each capture's metadata (timestamp, GPS coordinates if
  granted, note, tags, barcode/document text, transcript, author,
  SHA-256 of the original file).
- **Capture files**: photos, videos, stamped/markup copies, voice
  notes and metadata sidecars, in `projects/<project-id>/`.
  On-device analysis values (perceptual hashes, sharpness/blur and
  exposure flags) are stored with the capture metadata; analysis
  itself never leaves the phone.
- **Crew profiles**: names, colours/initials and roles. These are
  local profiles, not accounts — no passwords, no registration.
- **Settings**: stamp format, units, camera choice, company
  branding (name, logo, header colour), form templates.
- **Server configuration**: type, endpoint, username/access key,
  bucket/region in app preferences; the secret (WebDAV password,
  S3 secret key or bearer token) only as ciphertext encrypted with
  an AndroidKeyStore AES-GCM key bound to this phone. The optional
  webhook URL is stored in app preferences and its signing secret
  the same encrypted way; the secret is never sent, it only signs
  webhook bodies, and the URL is never logged (it may carry a
  token in its query).
- **App lock**: never the PIN — a random salt and a salted, iterated
  hash of it, additionally encrypted under AndroidKeyStore.

Android backup of app data is disabled (`allowBackup=false`), so
none of this is copied into Android cloud/device backups. Other
apps cannot read SiteCam's private storage. Uninstalling the app
or clearing its storage deletes this data; keep your own backup
(**More → Data, backup & storage**) or server copy.

## Network data flows

| Flow | When | What is sent | To |
|---|---|---|---|
| Upload | Auto-upload on, or you tap upload/share | Capture files (original, stamped/markup copy, voice note, metadata sidecar), reports/invoices/client-update pages you choose | Your configured endpoint only |
| Two-way sync / download shared projects | You tap sync/download, or auto-sync on project open (WebDAV/S3) | `<Project>/project.json` (including crew snapshot and capture metadata), capture files, conflict copies | Your configured endpoint only |
| Connection test | You tap **Test connection** | A tiny `sitecam-connection-test.txt`, deleted again immediately | Your configured endpoint only |
| Share links | You share a link | Nothing new beyond the upload above; the link is a URL on your server, sent via the app you pick in the share sheet | Recipient's browser → your server |
| Webhook (optional, off until you set a URL) | An upload completes, a report is generated, or you tap send-test | A small JSON POST: event name, project id/name, a detail line and file name, with `X-SiteCam-Event`/`-Delivery` headers and, if you set a secret, an HMAC-SHA256 `X-SiteCam-Signature`. No capture files, GPS or notes | The webhook URL you configured only |

Details worth knowing:

- Credentials are sent only in the `Authorization` header (Basic,
  SigV4 signature, or Bearer) to your endpoint, never in the URL —
  SiteCam strips any credentials typed into the endpoint URL — and
  are never logged or included in error messages.
- Redirects are followed only to `https://`; a redirect that would
  downgrade to plain `http://` is refused. If you configure an
  `http://` endpoint yourself (LAN servers), the app warns that
  credentials and photos travel unencrypted.
- GPS coordinates, notes, transcripts and client details are part
  of capture/project metadata, so they go to your server when you
  upload/sync, and appear in reports you generate. Treat your
  server folder/bucket as containing client data and protect it
  accordingly: anyone who can read it can read the projects, and
  anyone who can write to it can write files there. Crew roles gate
  the phone's screens, not server access.
- Webhook delivery is best-effort with bounded retry on transient
  failures (network errors, HTTP 429/5xx); the same delivery id is
  reused so your receiver can de-duplicate. Redirects are not
  followed, so the signed body cannot be re-POSTed to a different
  host than the one you configured.
- Client-update pages upload only the files the page references
  (display copies and signatures), not originals or voice notes,
  because you may make that folder readable by a client.

## Permissions

Exactly the permissions declared in `AndroidManifest.xml` — no
others. Runtime permissions are requested only when the related
feature is used, and denying one disables that feature, not the app.

| Permission | Type | Why | If denied |
|---|---|---|---|
| `ACCESS_FINE_LOCATION` | Runtime, optional | GPS coordinates in the capture stamp; distance/bearing on the map | Captures stamp date/time only |
| `ACCESS_COARSE_LOCATION` | Runtime, optional | Approximate location fallback for the stamp/map | As above |
| `CAMERA` | Runtime, optional | In-app Camera2 camera | Falls back to the system camera app (which needs no camera permission from SiteCam) |
| `RECORD_AUDIO` | Runtime, optional | Voice notes; audio track for video | Voice notes unavailable; video records silent |
| `POST_NOTIFICATIONS` | Runtime (Android 13+), optional | Local upload/sync result notifications | Uploads still run, silently |
| `INTERNET` | Install-time | Reaching the server/webhook you configure — the only network use | — (core to the own-server model; unused until a server or webhook is configured) |
| `ACCESS_NETWORK_STATE` | Install-time | Wi-Fi-only upload gate (is this connection Wi-Fi/Ethernet?) | — |
| `FOREGROUND_SERVICE` | Install-time | Background upload queue service | — |
| `FOREGROUND_SERVICE_DATA_SYNC` | Install-time | Declares that service's type (dataSync), required at target SDK 34 | — |
| `USE_BIOMETRIC` | Install-time, optional | Fingerprint/face unlock for the optional app lock | PIN unlock still works |

SiteCam requests no contacts, calendar, SMS, phone, storage/media
library, or background-location permission. Photos are taken into
app-private storage, not your gallery; files you export/import go
through the system file picker, which grants access to only the
file you pick. Biometric data itself is handled by Android;
SiteCam never sees or stores fingerprint/face data.

## Hand-offs to other apps on your phone

A few features deliberately use apps/services already on the device
instead of bundling engines. What those do with data is governed by
them, so they are listed plainly:

- **Speech-to-text**: Android's speech recogniser, with offline
  recognition requested. Whether recognition stays on-device
  depends on the recogniser service your phone provides. SiteCam
  itself sends no audio anywhere; the voice note file stays on the
  phone (and your server, if you upload it).
- **Barcode/QR scanning**: an installed scanner app via the ZXing
  intent, or manual entry. No barcode engine is bundled.
- **System camera** (settings choice or fallback): your camera app
  takes the photo/video and hands the file back to SiteCam.
- **Open in maps**: a `geo:` intent to your maps app with the
  capture's coordinates.
- **Sharing**: the Android share sheet — a report, invoice, link,
  CSV/JSON export or `.ics` deadline file goes to the app/recipient
  you choose. A project due date can also be handed to your
  calendar app via a calendar intent (title/date only, when you
  tap it).

## Backups and exports

- **Back up everything (.zip)** contains projects, captures, crew
  profiles, form templates and branding. **Export this project**
  contains that project. You choose the destination with the system
  file picker; the zip is not encrypted by SiteCam, so store it
  somewhere you trust.
- **Server credentials and the app-lock PIN are never in a backup.**
  The credential encryption key is bound to the phone, so a backup
  cannot leak a usable secret; re-enter credentials after restoring
  on another phone.
- Import/restore validates the zip and never overwrites existing
  projects (collisions import as copies).

## Deleting your data

- Delete a capture or project in the app to remove it from the
  phone. Deleting locally does not by itself delete copies already
  uploaded to your server; the exception is two-way sync: when a
  sync push wins and captures were deleted on this phone, sync
  removes those capture files from the server and reports it.
  Otherwise remove server copies on the server itself.
- **Delete local originals already uploaded** (Data & storage)
  removes original files from the phone only; metadata and
  thumbnails stay, and the server copy remains.
- Uninstalling SiteCam (or clearing its storage in Android
  settings) deletes all on-phone app data, including stored
  credentials and the app lock. Backups/exports you created and
  files on your server are yours and remain until you delete them.

## What SiteCam does not do

No accounts or sign-up. No analytics, crash reporting, ads or
trackers. No default cloud and no uploading anywhere except the
server you configure. No selling or sharing of data — there is no
data collection to sell. No cloud AI; the only recognition features
are the on-device hand-offs listed above.

## Contact / changes

SiteCam is a single-maintainer open-source project (MIT licence) by
[hitduress67](https://github.com/hitduress67). Privacy questions or
corrections belong in the repository's issues. If a future version
changes any data flow described here, this file changes with it.
