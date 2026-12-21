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
- [x] Background upload service (shipped in 0.5.0 as a dataSync
      foreground service with in-process fallback).
- [x] Stream large files on the S3 path instead of loading them in
      memory (shipped in 1.0.0).
- [ ] Real-device pass over camera intents, GPS and server types —
      still outstanding (see Next).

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

## 0.5 — Crew ✓ done (0.5.0, 2026-12-20)
- [x] Crew profiles + roles (local; snapshot shared via the same
      WebDAV/S3 folder, viewer read-only), comments/@mentions,
      activity log/feed.
- [x] Client updates: shareable page on your own server; share
      links to captures/reports/invoices/project folder; local
      notifications.
- [x] Two-way sync/download of shared projects (WebDAV + S3),
      hash-detected last-write-wins with conflict copies preserved,
      manual + auto-on-open, per-project status.
- [x] Background upload foreground service.
- [x] Export/import project zip, backup/restore, integrity check,
      storage usage + optional cleanup after confirmed upload.

## 0.6 — Find ✓ done (0.6.0, 2026-12-20)
- [x] Search across projects/captures/notes/tags/comments/invoices;
      capture filters/sort; cross-project + per-project timeline;
      favourites; archive (project status); duplicate detection
      by SHA-256.
- [x] Map equivalent: plotted lat/lon canvas with tappable pins,
      coordinate list with distance/bearing, open-in-maps
      (no bundled offline tiles — see FEATURES.md).
- [x] In-app Camera2 camera: photo/video, torch, pinch/slider
      zoom, front/back, grid overlay, tap-to-focus; system camera
      remains a settings choice and the automatic error fallback.
- [x] Project status/cover, settings hub (stamp format, units,
      camera, server/branding/crew/data links), onboarding,
      help/about, accessibility pass (48dp targets, content
      descriptions, empty states, thumbnail cache), app lock
      (PIN + framework biometrics). (Integrity verify shipped
      early in 0.5.0.)

## 1.0 — Site Ready ✓ done (1.0.0, 2026-12-20)
- [x] Every FEATURES.md row Done or honestly
      Equivalent/Not-equivalent (65 rows; at 1.5.0: 55 Done
      outright, 8 Done as Equivalent, 2 Not equivalent).
- [x] Rotation/process-death hardening (pending-capture
      recovery, markup/invoice drafts), atomic JSON writes with
      backup/quarantine, streaming S3 uploads and hashing,
      permission-denial paths, final docs.
- [ ] Real-device verification — still outstanding at 1.0 and
      stated as such: camera, GPS, sync against real WebDAV/S3
      servers, background uploads, notifications, biometric
      unlock. Screenshots from a real device wait for this too.

## 1.1 / 1.2 — Look / Fixes ✓ done (1.1.0, 1.2.0, 2026-12-20)
- [x] Light, photo-first UI redesign, new logo (1.1.0).
- [x] Full fault audit of every feature, everything found fixed
      (1.2.0).
- [x] A long-lived release signing key and a documented upgrade
      path, replacing the throwaway CI keystore (1.2.0 re-signed;
      one backup/uninstall/restore transition from 1.1.0 and
      earlier, in-place updates after that).

## 1.3 — Hive ✓ done (1.3.0, 2026-12-20)
- [x] Second fault hunt (~60 faults), plain-English UX pass,
      CSV/JSON/.ics export + signed webhook + due dates, on-device
      blur/near-duplicate/auto-tag/smart-summary, large-project
      performance, server-setup/FAQ/privacy docs, verification
      scripts in CI. 93 Rust tests.

## 1.4 — Camera ✓ done (1.4.0, 2026-12-21)
- [x] Stay-in-camera rapid capture (background finalisation),
      full-FOV letterboxed preview, 0.5x/1x/3x lens pills,
      gallery-thumbnail clipping fix — from Galaxy S23 FE testing
      of 1.3.0.

## 1.5 — Forge ✓ done (1.5.0, 2026-12-21)
- [x] Swarm loop: camera deep QA, UX polish, sync/upload fault
      hunt (incl. deletion propagation, S3 multipart over 4.5 GB),
      reports/data hardening, performance/memory, 113 Rust tests.

## Next — candidates, in rough order
- Full real-device pass at 1.5.0 and fixes from it (camera
  lenses, GPS, sync against real Nextcloud/MinIO servers,
  background uploads, notifications, biometric unlock);
  screenshots once it passes. This is the top item: CI-green is
  not device-proven.
- Bundled barcode engine and/or OCR if a licence-compatible,
  size-sane engine can be shipped and device-tested — the two
  documented equivalents most worth closing.
- Perspective correction for document scans; walkthrough export
  to a video file; per-field sync merge if whole-project
  last-write-wins ever bites in practice.
- F-Droid / Play distribution only if it can be done without
  compromising the own-server, no-tracker model.

Explicitly not planned: accounts with us, subscriptions, a
proprietary cloud, a third-party integration marketplace, cloud AI,
card payments, or uploading anywhere except the server the user
configures. Your site, your server is the point. See
[FEATURES.md](../FEATURES.md) for the full parity matrix.
