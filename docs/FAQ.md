# SiteCam FAQ & troubleshooting

Short answers first, detail after. Server connection problems have
their own page: [SERVER-SETUP.md](SERVER-SETUP.md#troubleshooting).
What leaves the phone and why is in [PRIVACY.md](../PRIVACY.md).

## Installing and updating

### What do I need to run SiteCam?

An Android phone on **Android 8.0 (API 26) or newer**. Release APKs
are built for **arm64-v8a**, which covers effectively every phone
sold in the last decade. There is no account to create and no server
required to start — a server is optional and only adds upload/sync.

### How do I install it?

Download the APK (`SiteCam-<version>-arm64-v8a.apk`) from the
project's GitHub Releases and open it on the phone. Android will ask
you to allow installs from your browser/files app the first time —
that is normal for an APK installed outside an app store. SiteCam is
not currently on Google Play or F-Droid.

### Updating: will a new version install over the old one?

Yes, from the re-signed **1.2.0** onward. Every release is signed
with one permanent release key, so updates install in place and keep
your projects, settings and credentials. You can verify the signer
fingerprint against the one in the README's "Signing" section.

**One exception, once:** 1.0.0, 1.1.0 and the first 1.2.0 build were
each signed with different throwaway keys, so the re-signed 1.2.0
cannot install over them (Android refuses, usually with an
"app not installed" / signature-mismatch error). Do this instead:

1. In the old version: **More → Data, backup & storage → Back up
   everything (.zip)** and keep the file somewhere safe.
2. Uninstall the old version.
3. Install the re-signed 1.2.0.
4. **More → Data, backup & storage → Restore a backup (.zip)** and
   pick the file from step 1.
5. Re-enter your server settings (credentials are never in a backup
   — see below).

That is the last uninstall transition; every later update installs
in place.

### How do I know an APK really is SiteCam's release?

Check the signer fingerprint (README "Signing") with
`apksigner verify --print-certs SiteCam-<version>-arm64-v8a.apk`
on a computer, or simply install it over your existing SiteCam:
Android refuses an update signed by a different key, so a clean
in-place update from a previous permanent-signed release proves
the same signer. A first install has nothing to compare against —
download only from the project's GitHub Releases.

### "App not installed" for other reasons

- **Older version than the one installed:** Android will not
  downgrade in place. Uninstall first (back up first — uninstalling
  deletes the app's data).
- **Not enough storage**, or the download is incomplete — re-download
  and check the file size.
- **Wrong architecture:** an `x86_64` build is for emulators, not
  phones. Use the `arm64-v8a` APK.

## Your data: where it lives, backup, restore

### Where does SiteCam keep my projects?

In the app's private storage on the phone
(`projects/<project-id>/` inside SiteCam's files directory): a
`project.json` per project plus the capture files, stamped/markup
copies, voice notes and metadata sidecars beside them. Other apps
cannot read it, it does not appear in your gallery, and Android
backup of app data is disabled (`allowBackup=false`) so it is not
quietly copied to a cloud backup either. Data leaves the phone only
three ways: upload/sync to the server **you** configured, a share
you start, or an export/backup file you explicitly create.

The flip side: **uninstalling SiteCam, or clearing its storage,
deletes everything that is only on the phone.** Back up first.

### How do I back up, and what is in the backup?

**More → Data, backup & storage** (admin profile required for full
backup/restore/import; a crew profile can export a single project,
a viewer profile is read-only):

- **Back up everything (.zip)** — all projects and captures, crew
  profiles, form templates, and company branding (name, header
  colour, logo).
- **Export this project (.zip)** — one project, when a project is
  open.
- **Restore a backup (.zip)** / **Import a project (.zip)** — bring
  them back, here or on another phone.

You pick where the zip goes with the system file picker, so you
choose the storage. **Server credentials are never in a backup**:
they are encrypted with a key bound to the phone they were entered
on. After restoring elsewhere, re-enter them in **More → Server
settings**. The app lock PIN is likewise not in a backup.

Importing **never overwrites**: if a project with the same ID is
already on the phone, the imported one arrives as a copy. Zip
contents are validated before anything is extracted.

### I restored a backup and my uploads want to re-upload / states look reset

Upload state is tied to the configured server. On a new phone (or
after re-entering settings) SiteCam does not assume files already on
your server are the same ones, so a manual upload may re-send files
that are already there. That is safe — same names, same folders —
just possibly slow on video. Sync (**More → Sync now**, or
auto-sync on open) is the better tool for reconciling with a server
that already has the project.

### Two phones, same server: how does sync resolve conflicts?

Two-way sync (WebDAV/S3 only) shares `<Project>/project.json` plus
capture files through the server folder. It is whole-project,
**last-write-wins** by modification time, with changes detected by
content hash. The losing copy is always preserved — locally and in
`<Project>/conflicts/` on the server — and you get a notice; nothing
is silently lost. There is no per-field merge, so if two people edit
the same project's checklist at the same time, one version wins and
the other is in `conflicts/` to recover by hand. Capture files are additive when downloading; when a push wins,
captures deleted on that phone are removed from the server too
(and the sync result reports it), so a shared folder does not keep
photos you deleted.

### What is the integrity check?

**More → Data, backup & storage → ✓ Integrity check (re-hash
captures)** (with a project open) re-hashes each capture's original
file and compares it with the SHA-256 recorded at capture time. It
tells you if a file on the phone has been corrupted or altered since
it was taken. It does not repair anything and does not check the
server copy; a mismatch means "restore that capture from your
server/backup", and originals you deleted after upload are skipped
(they are no longer on the phone to hash).

### The phone is filling up. What can I delete safely?

**More → Data, backup & storage** shows usage per project. For
captures whose upload to your server is **confirmed done** (and
whose local hash still matches), an admin can **Delete local
originals already uploaded…**: the original file goes, metadata,
sidecars and a thumbnail/stamped copy stay, and
**Re-download deleted originals from my server** can fetch them back
(WebDAV/S3). If your server copy is your only copy, make sure the
server itself is backed up before doing this. SiteCam never deletes
originals on its own.

## Permissions, explained

SiteCam asks only for what a feature needs, when you use it, and
everything degrades gracefully if you say no. Full table in
[PRIVACY.md](../PRIVACY.md#permissions). In short:

- **Location** — GPS coordinates in the capture stamp. Denied:
  captures stamp date/time only.
- **Camera** — the in-app camera. Denied: SiteCam falls back to
  your system camera app, which needs no camera permission from
  SiteCam.
- **Microphone** — voice notes and video audio. Denied: voice notes
  are unavailable and video records silent.
- **Notifications** (Android 13+) — upload/sync results. Denied:
  uploads still run, silently.
- **Internet / network state** — reaching the server you configured,
  and the Wi-Fi-only upload gate. No server configured = no network
  traffic at all.

You can review or change these any time in **More → Settings**
(permission section) or Android's app settings.

## App lock

### I forgot my PIN. Can it be recovered?

There is no recovery code and no backdoor — that is the point of the
lock. Your options, in order:

1. **Biometrics**, if you enabled fingerprint/face unlock: that gets
   you into the app. Note that changing the PIN, toggling biometrics
   or changing the re-lock timeout still asks for the current PIN.
2. If the phone's KeyStore key was invalidated (for example after
   changing the phone's lock screen), the lock screen itself offers
   **Reset app lock…**, because the stored PIN hash can never verify
   again. Resetting removes the app lock only; projects and data are
   untouched.
3. Otherwise, the remaining route is the heavy one: your data is
   still in your backups/server, so back up via sync if you can,
   then uninstall/reinstall and restore. If you have no backup and
   no server copy, a forgotten PIN with no biometrics means the
   on-phone data is unreachable through the app.

Wrong PINs are rate-limited: after 5 failures, waits start at 30
seconds and double per failure, capped at 5 minutes. The PIN is
4–8 digits, is never stored (only a salted, iterated hash, itself
encrypted under AndroidKeyStore), and the lock is a privacy screen
for the app UI — it is not device encryption and does not encrypt
your project files. Use your phone's lock screen and storage
encryption for that.

## Capture problems

### How do the camera lenses / zoom work? Why no 0.5x or 3x?

Since 1.4.0 the camera stays open after each shot (captures
finalise in the background; close/back/gallery exits), the preview
is letterboxed at full field of view instead of fill-cropped, and
0.5x/1x/3x pills appear **where the phone exposes those lenses** to
apps — via logical multi-camera zoom or standalone physical
cameras, with honest digital-zoom steps as the fallback. If your
phone does not expose an ultra-wide/telephoto to third-party apps,
that pill simply is not there; depth/IR auxiliary cameras are
deliberately not offered. Pinch/slider zoom crosses lenses, and
lens/zoom survive switching between photo and video. The front
camera has no lens pills, and its "torch" is a screen light.

### The in-app camera fails / shows a black preview

SiteCam falls back to the system camera app automatically on camera
errors, and you can choose the system camera permanently in
**More → Settings** (camera choice). A capture in progress survives
the app being killed while the camera is open: the completed file is
offered for recovery on next launch rather than stranded or
duplicated. Honest status: the 1.4.0 camera rework came from real
Galaxy S23 FE testing of 1.3.0, but 1.5.0 (like GPS, background
uploads and biometric unlock) is verified by build/CI and code
audit, **not yet by a full real-device pass** — if it misbehaves on
your phone, the system-camera setting is the workaround and a bug
report with your phone model helps.

### Photos have no GPS / wrong place

Grant location permission, and give the phone a moment to get a fix
outdoors; a stale fix (older than 10 minutes) is deliberately not
stamped, and the stamp records accuracy when available. Indoors and
in basements, expect date/time-only stamps.

### Video has no stamp burned in / no sound

Video carries its date/time/GPS in metadata, sidecar and reports,
not burned into the frames (photos get a stamped copy). Silent video
means microphone permission was denied — grant it in Settings if
you want audio.

### Speech-to-text / barcode scanning does nothing

SiteCam bundles neither engine. Transcription uses Android's speech
recogniser with offline recognition requested; availability and
whether it stays on-device depend on your phone's recogniser
service. Barcode/QR scanning hands off to an installed scanner app
(ZXing intent) or manual entry. Document scanning is a rectangular
crop + enhance with a manual text field — there is no OCR.

### Uploads are waiting / stuck / failed — what do I check?

Auto-upload is off by default (**More → Server settings → Auto-upload
after capture**, then Save) and Wi-Fi-only is on by default, so on
mobile data uploads wait by design; a manual upload overrides the
Wi-Fi gate. Queued entries retry with backoff and honour the
server's `Retry-After`; permanent errors (bad credentials, no
permission, no space) are parked rather than retried forever — fix
the cause using the exact error text and
[SERVER-SETUP.md](SERVER-SETUP.md#troubleshooting), then retry
manually. Leaving the app does not stop the queue (background
foreground service, with an ongoing notification).

## Sharing and clients

### A client cannot open my share link / client update

The link points at **your** server. It opens only if your server
lets the recipient in (public/shared folder, bucket policy, or
their own login). SiteCam has no cloud to host it. Options: share
the folder in Nextcloud / adjust the bucket policy, or send the
branded PDF report instead, which needs no server at all.

### Can a client-viewer profile change things?

No: viewer profiles are read-only (no capture, edit, share, upload,
sync or settings changes). Crew can capture and edit; only admins
manage crew, server/branding settings, deletes, import/backup/
restore and storage cleanup. Profiles are local to the phone (no
SiteCam accounts) and travel as a snapshot inside each project on
your server. Roles gate the phone's screens, not server access —
anyone who can write to your server folder can write files there,
so protect the server account itself.

## Still stuck?

Quote the exact error text SiteCam shows (server errors include the
server's own code/message and never contain your credentials), your
SiteCam version (**More → About SiteCam**), Android version and
phone model, and which server type you use. SiteCam is maintained
by one person; there is no support desk, but a precise report is
the fastest route to a fix.
