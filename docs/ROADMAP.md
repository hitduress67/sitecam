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

## 0.3 — Reports
- PDF report export alongside HTML.
- Report options: date range, tag filter, before/after pairing.
- Bundle report + photos into a single zip for sharing.

## 0.4 — Checklists
- Checklist templates (e.g. first fix, second fix, snagging).
- Photo required to tick an item off.
- Sign-off line with name and date in the report.

## 0.5 — Sync & export
- Export/import a whole project as a zip (backup, move phones).
- Integrity check command: re-hash captures against their sidecars.

## Later / maybe
- Voice notes attached to captures.
- Multi-photo "walkthrough" sequences.
- Play Store release once the app has real-device mileage.

Explicitly not planned: accounts with us, subscriptions, a
proprietary cloud, or uploading anywhere except the server the user
configures. Your site, your server is the point.
