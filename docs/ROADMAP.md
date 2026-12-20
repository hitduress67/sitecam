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

## 0.3 — Markup ✓ done (0.3.0, 2026-12-20)
- [x] Markup/annotation: pen, arrow, rectangle, circle, text,
      colours, stroke width, undo/redo, clear; saved as a copy.
- [x] Before/after pairing (manual or tags) with side-by-side
      compare and synced pinch zoom.
- [x] Voice notes (record/playback) with speech-to-text via the
      Android recogniser, offline requested, graceful when absent.
- [x] Document scanning: rectangular corner crop, rotate,
      grayscale + contrast enhance. No OCR engine bundled — manual
      document-text field instead (see FEATURES.md).
- [x] Barcode/QR via installed scanner app (ZXing intent) or manual
      entry; no bundled engine.
- [x] Measurement dimension lines with manual value + unit.
- [x] Walkthrough sequences: named, ordered, slideshow player.
- In-app camera controls moved to 0.6.

## 0.4 — Reports ✓ done (0.4.0, 2026-12-20)
- [x] PDF reports alongside HTML, Standard/Client update/Detailed
      templates, date/tag filters, section toggles, company
      branding (name, logo, header colour).
- [x] Checklist/form templates (first fix, second fix, snagging,
      custom), required photos/fields, completion %.
- [x] Signature sign-off attached to project/invoice.
- [x] Estimates/invoices: line items, tax/VAT, discount, exact
      integer-minor-unit totals, branded PDF/HTML, share/upload
      (no card payments — documented in FEATURES.md).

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
- In-app camera controls: torch, zoom, front/back, grid overlay
  (deferred from 0.3).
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
