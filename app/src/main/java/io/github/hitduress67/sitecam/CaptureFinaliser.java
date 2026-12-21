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
        try {
            File dir = ProjectStore.projectDir(context, projectId);
            File photo = ProjectStore.childFile(dir, photoName);
            if (!photo.exists() || photo.length() == 0) {
                return new Result(false, false,
                        "Capture file missing.", null);
            }
            String stamp = AppSettings.stamp(context, takenAt,
                    loc == null ? 0 : loc.getLatitude(),
                    loc == null ? 0 : loc.getLongitude(),
                    loc != null);
            String stampedName = PhotoFiles.stampedName(photoName);
            boolean stampedOk = !isVideo && PhotoFiles.burnStamp(
                    photo, ProjectStore.childFile(dir, stampedName), stamp);

            JSONObject capture = new JSONObject();
            capture.put("id", UUID.randomUUID().toString());
            capture.put("file_name", photoName);
            capture.put("stamped_file", stampedOk ? stampedName : "");
            capture.put("taken_at", takenAt);
            capture.put("latitude",
                    loc == null ? JSONObject.NULL : loc.getLatitude());
            capture.put("longitude",
                    loc == null ? JSONObject.NULL : loc.getLongitude());
            capture.put("gps_accuracy_m", loc != null && loc.hasAccuracy()
                    ? (double) loc.getAccuracy() : JSONObject.NULL);
            capture.put("note", note == null ? "" : note);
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
            JSONObject analysis = isVideo ? null
                    : ImageAnalysis.analyseFile(photo);
            String similarTo = null;
            if (analysis != null) {
                capture.put("phash", analysis.optString("phash"));
                capture.put("ahash", analysis.optString("ahash"));
                capture.put("sharpness", analysis.optDouble("sharpness"));
            }

            synchronized (ProjectStore.LOCK) {
                JSONObject p = ProjectStore.load(context, projectId);
                if (p == null) {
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
                if (existing != null) {
                    for (int i = 0; i < existing.length(); i++) {
                        JSONObject c = existing.optJSONObject(i);
                        if (c != null && photoName.equals(
                                c.optString("file_name"))) {
                            return new Result(true, true,
                                    "That capture is already saved.", c);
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
                                + (note == null || note.isEmpty()
                                        ? "" : ": " + note),
                        capture.optString("id"));
                ProjectStore.save(context, p);
                ProjectStore.writeSidecar(context, projectId, capture);
            }
            ServerSettings settings = ServerSettings.load(context);
            if (settings.autoUpload) {
                UploadQueue.enqueueCapture(context, projectId, capture);
                UploadQueue.process(context, false);
            }
            String accuracy = loc != null && loc.hasAccuracy()
                    ? " · GPS ±" + Math.round(loc.getAccuracy()) + " m"
                    : loc == null ? " · no GPS fix" : "";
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
                            + quality,
                    capture);
        } catch (Exception e) {
            return new Result(false, false,
                    "Could not save capture metadata: " + e.getMessage()
                            + " — the file is kept and will be "
                            + "offered for recovery.",
                    null);
        }
    }

    /**
     * Apply a note/tags edit to an already-finalised capture
     * (the camera's non-blocking "Add note" chip). Returns false
     * when the capture is not in the project yet.
     */
    static boolean updateNoteTags(Context context, String projectId,
                                  String photoName, String note,
                                  String tagsCsv) {
        try {
            synchronized (ProjectStore.LOCK) {
                JSONObject p = ProjectStore.load(context, projectId);
                if (p == null) return false;
                JSONArray captures = p.optJSONArray("captures");
                if (captures == null) return false;
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null && photoName.equals(
                            c.optString("file_name"))) {
                        c.put("note", note == null ? "" : note);
                        c.put("tags", ProjectStore.parseTags(tagsCsv));
                        ProjectStore.save(context, p);
                        ProjectStore.writeSidecar(context, projectId, c);
                        return true;
                    }
                }
                return false;
            }
        } catch (Exception e) {
            return false;
        }
    }
}
