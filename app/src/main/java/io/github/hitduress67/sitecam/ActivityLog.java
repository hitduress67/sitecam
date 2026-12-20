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
 */
final class ActivityLog {
    private ActivityLog() {}

    /** Append an event to an in-memory project (caller saves). */
    static void append(Context context, JSONObject project, String kind,
                       String detail, String captureId) {
        if (project == null) return;
        try {
            JSONArray activity = project.optJSONArray("activity");
            if (activity == null) {
                activity = new JSONArray();
                project.put("activity", activity);
            }
            JSONObject event = new JSONObject();
            event.put("id", UUID.randomUUID().toString());
            event.put("kind", kind == null ? "project" : kind);
            event.put("actor_id", CrewStore.currentId(context));
            event.put("actor_name", CrewStore.currentName(context));
            String cleanDetail = detail == null ? "" : detail.trim();
            if (cleanDetail.codePointCount(0, cleanDetail.length())
                    > 500) {
                cleanDetail = CrewStore.truncate(cleanDetail, 500)
                        + "…";
            }
            event.put("detail", cleanDetail);
            event.put("capture_id", captureId == null ? "" : captureId);
            event.put("created_at", System.currentTimeMillis() / 1000);
            activity.put(event);
            while (activity.length() > 500) activity.remove(0);
        } catch (Exception ignored) {
        }
    }

    /** Load a project, append an event and save it. */
    static void log(Context context, String projectId, String kind,
                    String detail, String captureId) {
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
