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
| In-app camera (torch, zoom, front/back, grid overlay) | Planned 0.3 |
| Before/after pairing + side-by-side compare | Planned 0.3 |
| Markup/annotation (pen, arrows/shapes, text, colours, undo) | Planned 0.3 |
| Voice notes + on-device speech-to-text | Planned 0.3 (Equivalent: on-device recogniser, no cloud AI) |
| Document scanning (crop/enhance) | Planned 0.3 |
| On-device OCR of scanned docs | Planned 0.3 if a licence-compatible on-device engine fits; otherwise documented |
| Barcode/QR scanning | Planned 0.3 (ZXing core, Apache-2.0, if size/licence checks pass) |
| Measurement notes (manual dimensions on photo) | Planned 0.3 |
| Walkthrough video sequences | Planned 0.3 |

## Organise

| Feature | Status |
|---|---|
| Projects with client/address | Done 0.1.0 |
| Project status + cover photo | Planned 0.6 |
| Photo grid + full-screen pinch-zoom viewer | Done 0.2.0 |
| Edit note/tags, delete with confirmation | Done 0.2.0 |
| Tags | Done 0.1.0 |
| Favourites, archive | Planned 0.6 |
| Duplicate detection by SHA-256 | Planned 0.6 (hashes already recorded) |
| Search across projects/captures/notes/tags | Planned 0.6 |
| Filters (date/tag/type) | Planned 0.6 |
| Timeline per project | Planned 0.6 |
| Map view | Equivalent planned 0.6: coordinate list + plotted canvas + open-in-maps intent. Offline map tiles are not bundled (size/licensing), documented |
| Comments on captures/projects | Planned 0.5 |

## Team & share

| Feature | Status |
|---|---|
| Crew members + roles | Equivalent planned 0.5: local profiles, shared through the same WebDAV/S3 folder — no SiteCam accounts |
| Comments / @mentions in project data | Planned 0.5 (mentions resolve to local crew profiles) |
| Client updates | Equivalent planned 0.5: shareable report page uploaded to your server, link shared by intent |
| Share links | Equivalent planned 0.5: links to files on your own server |
| Local notifications (upload/sync) | Planned 0.5 |
| Activity log | Planned 0.5 |
| CompanyCam's 60+ third-party integrations | Not equivalent: no proprietary integration marketplace; WebDAV/S3/HTTPS + export formats are the integration surface |
| CompanyCam cloud AI (auto-tagging etc.) | Not equivalent: no cloud AI; on-device speech/OCR equivalents where feasible |

## Reports & documents

| Feature | Status |
|---|---|
| HTML report per project | Done 0.1.0 (video embedded 0.2.0) |
| PDF reports + templates | Planned 0.4 |
| Report filters, before/after sections | Planned 0.4 |
| Checklist results in report | Done 0.1.0 (HTML) |
| Checklist templates, required photos/fields | Planned 0.4 |
| Forms | Planned 0.4 |
| Signature sign-off | Planned 0.4 |
| Logo/header customisation | Planned 0.4 |
| Estimates/invoices (line items, totals, PDF) | Planned 0.4 |
| Card payments (e.g. Stripe) | Not equivalent: no payment processing; invoice PDF can be paid however you already take payment |

## Sync & storage

| Feature | Status |
|---|---|
| Auto-upload to own server (WebDAV) | Done 0.2.0 |
| Auto-upload to S3-compatible storage (SigV4) | Done 0.2.0 |
| Generic HTTPS PUT (bearer token) | Done 0.2.0 |
| Persistent offline queue, retry/backoff, Wi-Fi-only | Done 0.2.0 |
| Encrypted credentials (AndroidKeyStore) | Done 0.2.0 |
| Background upload service (app closed) | Planned 0.2.x |
| Two-way sync / download shared projects | Planned 0.5 |
| Conflict handling | Planned 0.5: last-write-wins + conflict copies, documented |
| Storage cleanup after confirmed upload (optional) | Planned 0.5 |
| Export/import project zip, backup/restore | Planned 0.5 |

## App

| Feature | Status |
|---|---|
| Dark UI | Done 0.1.0 |
| Server settings + test connection | Done 0.2.0 |
| Settings (stamp format, units, storage) | Planned 0.6 |
| Onboarding (own-server setup) | Planned 0.6 |
| Help/about | Planned 0.6 |
| Accessibility pass, rotation/process-death hardening | Planned 0.6 |
| Integrity verify (re-hash vs sidecars) | Planned 0.6 |
| App lock (biometric/PIN) | Planned 0.6 if platform APIs allow without heavy deps |

## Release plan

- **0.2 Capture** (shipped): rename, own-server upload, burned-in
  stamp, live GPS, grid/viewer, edit/delete, video.
- **0.3 Markup, voice & documents**: annotation, before/after,
  voice notes + speech-to-text, document scan, barcode/QR,
  measurements, walkthroughs, in-app camera controls.
- **0.4 Reports, forms & invoices**: PDF/templates/filters,
  checklist templates + required fields, forms, signatures,
  estimates/invoices.
- **0.5 Team, share & sync**: crew profiles/roles, comments,
  client-update pages, share links, notifications, activity log,
  two-way sync, export/import.
- **0.6 Search, map, timeline & polish**: search/filters, map
  equivalent, timeline, favourites/archive, settings, onboarding,
  help, accessibility, integrity verify, app lock.
- **1.0 Parity-complete**: every row above Done or honestly
  Equivalent/Not-equivalent, verified on a real device.
