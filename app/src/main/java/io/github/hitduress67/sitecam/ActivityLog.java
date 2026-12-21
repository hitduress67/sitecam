package io.github.hitduress67.sitecam;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * The project activity log / feed (0.5.0). Events live in
 * project.json's "activity" array (newest 500 kept, mirroring the
 * Rust core cap) so they sync and export with the project.
 * Kinds: capture, comment, form, invoice, upload, sync, share,
 * checklist, project, backup.
 *
 * Accuracy rules: details are single-line (the feed renders one
 * line per event), an empty detail gets a plain-English fallback
 * for its kind instead of a blank feed row, an exact repeat by the
 * same person within two seconds (double-tap / retry) is logged
 * once, and every event carries a monotonic "seq" so events in
 * the same second still order the way they happened.
 */
final class ActivityLog {
    private ActivityLog() {}

    static final int MAX_EVENTS = 500;

    /** Plain-English fallback when a caller passes no detail. */
    static String fallbackDetail(String kind) {
        switch (kind == null ? "" : kind) {
            case "capture": return "Capture changed";
            case "comment": return "Comment added";
            case "form": return "Form changed";
            case "invoice": return "Invoice changed";
            case "upload": return "Uploaded to server";
            case "sync": return "Synced with server";
            case "share": return "Share link created";
            case "checklist": return "Checklist changed";
            case "backup": return "Backup changed";
            default: return "Project changed";
        }
    }

    /** Append an event to an in-memory project (caller saves). */
    static void append(Context context, JSONObject project, String kind,
                       String detail, String captureId) {
        if (project == null) return;
        try {
            String cleanKind = kind == null || kind.trim().isEmpty()
                    ? "project" : kind.trim();
            String cleanDetail = detail == null ? ""
                    : detail.replaceAll("\\s+", " ").trim();
            if (cleanDetail.isEmpty()) {
                cleanDetail = fallbackDetail(cleanKind);
            }
            if (cleanDetail.codePointCount(0, cleanDetail.length())
                    > 500) {
                cleanDetail = CrewStore.truncate(cleanDetail, 500)
                        + "\u2026";
            }
            String actorId = context == null ? ""
                    : CrewStore.currentId(context);
            String cleanCaptureId = captureId == null ? "" : captureId;
            long now = System.currentTimeMillis() / 1000;
            JSONArray activity = project.optJSONArray("activity");
            if (activity == null) {
                activity = new JSONArray();
                project.put("activity", activity);
            }
            long maxSeq = 0;
            for (int i = 0; i < activity.length(); i++) {
                JSONObject old = activity.optJSONObject(i);
                if (old == null) continue;
                maxSeq = Math.max(maxSeq, old.optLong("seq"));
                // Exact repeat by the same person inside two
                // seconds is a double-tap/retry, not two events.
                if (now - old.optLong("created_at") >= 0
                        && now - old.optLong("created_at") <= 2
                        && cleanKind.equals(old.optString("kind"))
                        && cleanDetail.equals(old.optString("detail"))
                        && cleanCaptureId.equals(
                                old.optString("capture_id"))
                        && actorId.equals(old.optString("actor_id"))) {
                    return;
                }
            }
            JSONObject event = new JSONObject();
            event.put("id", UUID.randomUUID().toString());
            event.put("kind", cleanKind);
            event.put("actor_id", actorId);
            event.put("actor_name", context == null ? "Me"
                    : CrewStore.currentName(context));
            event.put("detail", cleanDetail);
            event.put("capture_id", cleanCaptureId);
            event.put("created_at", now);
            event.put("seq", maxSeq + 1);
            activity.put(event);
            // Trim the OLDEST events by time, not by array position:
            // a synced/merged array is not guaranteed chronological,
            // so remove(0) could drop a recent event.
            while (activity.length() > MAX_EVENTS) {
                int oldest = 0;
                for (int i = 1; i < activity.length(); i++) {
                    JSONObject a = activity.optJSONObject(i);
                    JSONObject b = activity.optJSONObject(oldest);
                    if (a == null) { oldest = i; continue; }
                    if (b == null) continue;
                    if (a.optLong("created_at")
                                    < b.optLong("created_at")
                            || (a.optLong("created_at")
                                            == b.optLong("created_at")
                                    && a.optLong("seq")
                                            < b.optLong("seq"))) {
                        oldest = i;
                    }
                }
                activity.remove(oldest);
            }
        } catch (Exception ignored) {
        }
    }

    /** Load a project, append an event and save it. */
    static void log(Context context, String projectId, String kind,
                    String detail, String captureId) {
        if (context == null || projectId == null
                || projectId.trim().isEmpty()) {
            return;
        }
        // Serialised load-modify-save: a log event must never
        // overwrite a concurrent edit with a stale project copy.
        // saveRaw (no updated_at bump): merely logging an upload/
        // share is not a project edit and must not win sync
        // last-write-wins over real changes from another phone.
        synchronized (ProjectStore.LOCK) {
            JSONObject project = ProjectStore.load(context, projectId);
            if (project == null) return;
            append(context, project, kind, detail, captureId);
            try {
                ProjectStore.saveRaw(context, project);
            } catch (Exception ignored) {
            }
        }
    }
}
