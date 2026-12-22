package io.github.hitduress67.sitecam;

import android.content.Context;
import android.location.Location;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.UUID;

/**
 * Turns a captured file on disk into a saved capture: stamp copy,
 * hash, on-device analysis, project JSON append, sidecar and
 * auto-upload enqueue. Extracted from MainActivity (1.4.0) so the
 * in-app camera can finalise each shot in the background and stay
 * open for the next one, instead of finishing the activity and
 * kicking the user back to the project after every capture.
 *
 * Threading: {@link #finalise} does file IO and must be called off
 * the UI thread. It is safe to call concurrently for different
 * files of the same project: the project append is serialised on
 * {@link ProjectStore#LOCK} and re-read inside the lock.
 */
final class CaptureFinaliser {
    private CaptureFinaliser() {}

    static final class Result {
        final boolean ok;
        final boolean alreadySaved;
        final String message;
        final JSONObject capture;

        Result(boolean ok, boolean alreadySaved, String message,
               JSONObject capture) {
            this.ok = ok;
            this.alreadySaved = alreadySaved;
            this.message = message;
            this.capture = capture;
        }
    }

    static Result finalise(Context context, String projectId,
                           String photoName, String note, String tagsCsv,
                           long takenAt, Location loc, boolean isVideo) {
        File stampedTmp = null;
        try {
            if (context == null || projectId == null
                    || projectId.trim().isEmpty()
                    || photoName == null || photoName.trim().isEmpty()) {
                return new Result(false, false,
                        "Capture file missing.", null);
            }
            File dir = ProjectStore.projectDir(context, projectId);
            File photo = ProjectStore.childFile(dir, photoName);
            // Store the flat basename actually on disk, never the
            // caller's raw string (which may carry path parts from
            // a queue/import and then never match dedupe, sidecar
            // or upload names). Store machinery is not a capture.
            photoName = photo.getName();
            if (ProjectStore.isProtectedProjectFile(photoName)) {
                return new Result(false, false,
                        "Capture file missing.", null);
            }
            if (!photo.isFile() || photo.length() == 0) {
                return new Result(false, false,
                        "Capture file missing.", null);
            }
            // taken_at is epoch seconds everywhere; a missing value
            // falls back to the file time, and a milliseconds value
            // (year 2100+ as seconds) is converted instead of
            // stamping a capture in the far future.
            if (takenAt > 4102444800L) takenAt /= 1000;
            if (takenAt <= 0) {
                takenAt = photo.lastModified() / 1000;
                if (takenAt <= 0) {
                    takenAt = System.currentTimeMillis() / 1000;
                }
            }
            // A NaN/out-of-range fix made JSONObject.put throw and
            // lost the whole capture over a bad GPS sample.
            boolean hasGps = loc != null
                    && Double.isFinite(loc.getLatitude())
                    && Double.isFinite(loc.getLongitude())
                    && Math.abs(loc.getLatitude()) <= 90
                    && Math.abs(loc.getLongitude()) <= 180;
            String stamp = AppSettings.stamp(context, takenAt,
                    hasGps ? loc.getLatitude() : 0,
                    hasGps ? loc.getLongitude() : 0, hasGps);
            String stampedName = PhotoFiles.stampedName(photoName);
            if (stampedName.equals(photoName)
                    || ProjectStore.isProtectedProjectFile(stampedName)) {
                stampedName = photoName + "_stamped.jpg";
            }
            // Burn to a unique temp, renamed into place only when
            // the capture is appended: concurrent finalises of the
            // same name used to write the same stamped file at
            // once, and a duplicate/retry overwrote the stamped
            // copy of the already-saved capture.
            stampedTmp = new File(dir, stampedName + ".tmp-"
                    + System.nanoTime());
            // Stamp toggle (1.8.0 camera options): off means no
            // burned-in copy; the original, EXIF GPS, sidecar and
            // metadata stamp text are unchanged.
            boolean stampOn = AppSettings.stampEnabled(context);
            boolean stampedOk = stampOn && !isVideo
                    && PhotoFiles.burnStamp(photo, stampedTmp, stamp);
            if (!stampedOk && stampedTmp.exists()) {
                stampedTmp.delete();
            }
            String cleanNote = note == null ? ""
                    : CrewStore.truncate(note, 4000);

            JSONObject capture = new JSONObject();
            capture.put("id", UUID.randomUUID().toString());
            capture.put("file_name", photoName);
            capture.put("stamped_file", stampedOk ? stampedName : "");
            capture.put("taken_at", takenAt);
            capture.put("latitude",
                    hasGps ? loc.getLatitude() : JSONObject.NULL);
            capture.put("longitude",
                    hasGps ? loc.getLongitude() : JSONObject.NULL);
            capture.put("gps_accuracy_m", hasGps && loc.hasAccuracy()
                    && Float.isFinite(loc.getAccuracy())
                    && loc.getAccuracy() >= 0
                    ? (double) loc.getAccuracy() : JSONObject.NULL);
            capture.put("note", cleanNote);
            capture.put("tags", ProjectStore.parseTags(tagsCsv));
            capture.put("kind", isVideo ? "video" : "photo");
            capture.put("markup_file", "");
            capture.put("scan_file", "");
            capture.put("voice_file", "");
            capture.put("transcript", "");
            capture.put("document_text", "");
            capture.put("codes", new JSONArray());
            capture.put("measurements", new JSONArray());
            capture.put("thumbnail_file", "");
            capture.put("original_removed", false);
            capture.put("favourite", false);
            CrewStore.stampAuthor(context, capture);
            capture.put("sha256", ProjectStore.sha256File(photo));
            JSONObject analysis = null;
            if (!isVideo) {
                try {
                    analysis = ImageAnalysis.analyseFile(photo);
                } catch (Exception | OutOfMemoryError ignored) {
                    // Analysis is decoration; never lose a capture
                    // because a blur/hash pass ran out of memory.
                    analysis = null;
                }
            }
            String similarTo = null;
            if (analysis != null) {
                capture.put("phash", analysis.optString("phash"));
                capture.put("ahash", analysis.optString("ahash"));
                capture.put("sharpness", analysis.optDouble("sharpness"));
            }

            JSONObject savedCapture = capture;
            boolean alreadySaved = false;
            String warning = "";
            synchronized (ProjectStore.LOCK) {
                JSONObject p = ProjectStore.load(context, projectId);
                if (p == null) {
                    if (stampedTmp != null) stampedTmp.delete();
                    return new Result(false, false,
                            "Project not found — capture file kept "
                                    + "and will be offered for recovery.",
                            null);
                }
                if (analysis != null) {
                    similarTo = ImageAnalysis.nearestMatch(p,
                            analysis.optString("phash"),
                            capture.optString("id"));
                }
                JSONArray existing = p.optJSONArray("captures");
                JSONObject sameName = null;
                if (existing != null) {
                    for (int i = 0; i < existing.length(); i++) {
                        JSONObject c = existing.optJSONObject(i);
                        if (c != null && photoName.equals(
                                ProjectStore.childFile(dir,
                                        c.optString("file_name"))
                                        .getName())) {
                            sameName = c;
                            break;
                        }
                    }
                }
                if (sameName != null) {
                    String existingSha = sameName.optString("sha256");
                    if (existingSha.isEmpty() || existingSha.equals(
                            capture.optString("sha256"))) {
                        // Idempotent retry — and REPAIR: the first
                        // attempt may have died after the project
                        // save but before the sidecar/upload, and
                        // the old code then reported success here
                        // without ever redoing either, so the queue
                        // entry was dropped and both were lost.
                        alreadySaved = true;
                        savedCapture = sameName;
                        if (stampedTmp != null) stampedTmp.delete();
                        try {
                            ProjectStore.writeSidecar(context,
                                    projectId, sameName);
                        } catch (Exception sidecarFailed) {
                            warning += " · sidecar could not be "
                                    + "rewritten";
                        }
                    } else {
                        // Same name, different bytes: a reused name
                        // (restore/re-import), not this capture.
                        // Claiming "already saved" silently dropped
                        // the new photo; keep both under a fresh
                        // name instead.
                        String renamed = uniqueName(dir, existing,
                                photoName);
                        File target = ProjectStore.childFile(dir,
                                renamed);
                        if (!photo.renameTo(target)) {
                            if (stampedTmp != null) {
                                stampedTmp.delete();
                            }
                            return new Result(false, false,
                                    "A different capture already uses "
                                            + "that file name — "
                                            + "the file is kept and "
                                            + "will be offered for "
                                            + "recovery.", null);
                        }
                        photoName = renamed;
                        capture.put("file_name", renamed);
                        stampedName = PhotoFiles.stampedName(renamed);
                        capture.put("stamped_file",
                                stampedOk ? stampedName : "");
                        sameName = null;
                    }
                }
                if (!alreadySaved) {
                    if (stampedOk) {
                        try {
                            ProjectStore.moveReplacing(stampedTmp,
                                    ProjectStore.childFile(dir,
                                            stampedName));
                        } catch (Exception moveFailed) {
                            stampedOk = false;
                            capture.put("stamped_file", "");
                            if (stampedTmp != null) {
                                stampedTmp.delete();
                            }
                        }
                    }
                    JSONArray captures = p.optJSONArray("captures");
                    if (captures == null) {
                        captures = new JSONArray();
                        p.put("captures", captures);
                    }
                    captures.put(capture);
                    ActivityLog.append(context, p, "capture",
                            "Added a " + (isVideo ? "video" : "photo")
                                    + " capture"
                                    + (cleanNote.isEmpty()
                                            ? "" : ": " + cleanNote),
                            capture.optString("id"));
                    ProjectStore.save(context, p);
                    // Committed. A sidecar failure is a warning,
                    // not a failed capture (see repair path above).
                    try {
                        ProjectStore.writeSidecar(context, projectId,
                                capture);
                    } catch (Exception sidecarFailed) {
                        warning += " · sidecar could not be "
                                + "written";
                    }
                }
            }
            try {
                ServerSettings settings = ServerSettings.load(context);
                if (settings.autoUpload) {
                    UploadQueue.enqueueCapture(context, projectId,
                            savedCapture);
                    UploadQueue.process(context, false);
                }
            } catch (Exception uploadFailed) {
                warning += " · auto-upload could not be queued";
            }
            if (alreadySaved) {
                return new Result(true, true,
                        "That capture is already saved." + warning,
                        savedCapture);
            }
            String accuracy = hasGps && loc.hasAccuracy()
                    && Float.isFinite(loc.getAccuracy())
                    ? " · GPS ±"
                            + Math.round(loc.getAccuracy()) + " m"
                    : !hasGps ? " · no GPS fix" : "";
            String quality = "";
            if (analysis != null && analysis.optBoolean("blurry")) {
                quality += " · ⚠ may be blurry / low detail — "
                        + "consider retaking";
            }
            if (similarTo != null && !similarTo.isEmpty()) {
                quality += " · ≈ looks like earlier capture " + similarTo;
            }
            return new Result(true, false,
                    "Saved · " + stamp + accuracy + (isVideo
                            ? " · video"
                            : stampedOk ? " · stamped copy made"
                            : " · could not stamp, original kept")
                            + quality + warning,
                    capture);
        } catch (Exception e) {
            if (stampedTmp != null && stampedTmp.exists()) {
                stampedTmp.delete();
            }
            return new Result(false, false,
                    "Could not save capture metadata: " + e.getMessage()
                            + " — the file is kept and will be "
                            + "offered for recovery.",
                    null);
        }
    }

    /** First free "name-2.ext"-style variant, on disk and in JSON. */
    private static String uniqueName(File dir, JSONArray captures,
                                     String name) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        java.util.Set<String> used = new java.util.HashSet<>();
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null) {
                    used.add(ProjectStore.childFile(dir,
                            c.optString("file_name")).getName());
                }
            }
        }
        for (int n = 2; n < 10000; n++) {
            String candidate = stem + "-" + n + ext;
            if (!used.contains(candidate)
                    && !new File(dir, candidate).exists()
                    && !ProjectStore.isProtectedProjectFile(candidate)) {
                return candidate;
            }
        }
        return stem + "-" + System.nanoTime() + ext;
    }

    /**
     * Apply a note/tags edit to an already-finalised capture
     * (the camera's non-blocking "Add note" chip). Returns false
     * when the capture is not in the project yet.
     */
    static boolean updateNoteTags(Context context, String projectId,
                                  String photoName, String note,
                                  String tagsCsv) {
        if (context == null || projectId == null
                || photoName == null) return false;
        try {
            String wanted = ProjectStore.childFile(
                    ProjectStore.projectDir(context, projectId),
                    photoName).getName();
            JSONObject updated = null;
            synchronized (ProjectStore.LOCK) {
                JSONObject p = ProjectStore.load(context, projectId);
                if (p == null) return false;
                JSONArray captures = p.optJSONArray("captures");
                if (captures == null) return false;
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null && wanted.equals(
                            ProjectStore.childFile(
                                    ProjectStore.projectDir(context,
                                            projectId),
                                    c.optString("file_name"))
                                    .getName())) {
                        c.put("note", note == null ? ""
                                : CrewStore.truncate(note, 4000));
                        c.put("tags", ProjectStore.parseTags(tagsCsv));
                        ProjectStore.save(context, p);
                        try {
                            ProjectStore.writeSidecar(context,
                                    projectId, c);
                        } catch (Exception sidecarFailed) {
                            // Note is committed in project.json;
                            // reporting failure here made the camera
                            // claim a saved note was lost.
                            android.util.Log.e("SiteCam",
                                    "sidecar write failed",
                                    sidecarFailed);
                        }
                        updated = c;
                        break;
                    }
                }
            }
            if (updated != null) {
                // Sidecar changed: re-queue auto-upload so the
                // server copy gets the new note/tags.
                ProjectStore.maybeAutoUpload(context, projectId,
                        updated);
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
