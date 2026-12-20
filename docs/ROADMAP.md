# SiteCam roadmap

One maintainer, small releases, each one usable on a real job.
Codenames are assigned when a release is cut.

## 0.2 — Capture ✓ done (0.2.0, 2026-12-20)
- [x] Burn the stamp (date/time + coordinates) into a copy of the photo.
- [x] Live GPS fix at capture time instead of last-known location.
- [x] Photo grid per project with full-screen view and pinch zoom.
- [x] Edit note/tags after capture; delete capture with confirmation.
- [x] Renamed to SiteCam — "Your site, your server."
- [x] Own-server upload: WebDAV, S3-compatible (SigV4) and HTTPS PUT,
      auto-upload queue with retry, Wi-Fi-only, encrypted credentials.
- [x] Video capture with metadata, report embedding and upload.

## 0.2.x — Upload hardening
- Background upload service so the queue drains with the app closed.
- Stream large files on the S3 path instead of loading them in memory.
- Real-device pass over camera intents, GPS and server types.

## 0.3 — Markup, voice & documents
- Markup/annotation: pen, arrows/shapes, text, colours, undo.
- Before/after pairing with side-by-side compare.
- Voice notes with on-device speech-to-text (no cloud AI).
- Document scanning (crop/enhance; on-device OCR if a
  licence-compatible engine fits), barcode/QR (ZXing core).
- Measurement notes, walkthrough video sequences.
- In-app camera controls: torch, zoom, front/back, grid overlay.

## 0.4 — Reports, forms & invoices
- PDF reports alongside HTML, templates, date/tag/type filters,
  before/after sections, logo/header customisation.
- Checklist templates, required photos/fields, forms.
- Signature sign-off.
- Estimates/invoices: line items, totals, PDF (no card payments —
  documented in FEATURES.md).

## 0.5 — Team, share & sync
- Crew profiles + roles (local; shared via the same WebDAV/S3
  folder), comments/@mentions, activity log.
- Client updates: shareable report page on your own server;
  share links to your server's files; local notifications.
- Two-way sync/download of shared projects, last-write-wins with
  conflict copies, optional cleanup after confirmed upload.
- Export/import project zip, backup/restore.

## 0.6 — Search, map, timeline & polish
- Search across projects/captures/notes/tags; filters; timeline;
  favourites; archive; duplicate detection by hash.
- Map equivalent: coordinate list, plotted canvas, open-in-maps
  (no bundled offline tiles — see FEATURES.md).
- Project status/cover, settings (stamp, units, storage),
  onboarding, help/about, accessibility, integrity verify, app lock.

## 1.0 — Parity-complete
- Every FEATURES.md row Done or honestly Equivalent/Not-equivalent,
  verified on a real device.

Explicitly not planned: accounts with us, subscriptions, a
proprietary cloud, a third-party integration marketplace, cloud AI,
card payments, or uploading anywhere except the server the user
configures. Your site, your server is the point. See
[FEATURES.md](../FEATURES.md) for the full parity matrix.
