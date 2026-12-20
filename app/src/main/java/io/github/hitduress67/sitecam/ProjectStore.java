package io.github.hitduress67.sitecam;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * On-disk layout shared by the activities: one folder per project under
 * filesDir/projects/&lt;id&gt;/ holding project.json, the photos, their
 * stamped copies and a metadata sidecar (&lt;photo&gt;.json) per capture.
 */
final class ProjectStore {
    private ProjectStore() {}

    static File projectsDir(Context context) {
        File dir = new File(context.getFilesDir(), "projects");
        dir.mkdirs();
        return dir;
    }

    static File projectDir(Context context, String id) {
        File dir = new File(projectsDir(context), id);
        dir.mkdirs();
        return dir;
    }

    static JSONObject load(Context context, String id) {
        try {
            return new JSONObject(readText(new File(projectDir(context, id), "project.json")));
        } catch (Exception e) {
            return null;
        }
    }

    static void save(Context context, JSONObject project) throws Exception {
        File f = new File(projectDir(context, project.getString("id")), "project.json");
        writeText(f, project.toString(2));
    }

    static String readText(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString(StandardCharsets.UTF_8.name());
        }
    }

    static void writeText(File f, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static byte[] readBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }

    /** Stamped copy when there is one (and it exists), else the original. */
    static File displayFile(Context context, String projectId, JSONObject capture) {
        File dir = projectDir(context, projectId);
        String stamped = capture.optString("stamped_file");
        if (!stamped.trim().isEmpty()) {
            File f = new File(dir, stamped);
            if (f.exists()) return f;
        }
        return new File(dir, capture.optString("file_name"));
    }

    static JSONObject findCapture(JSONObject project, String captureId) {
        JSONArray captures = project.optJSONArray("captures");
        if (captures == null) return null;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null && captureId.equals(c.optString("id"))) return c;
        }
        return null;
    }

    static JSONArray parseTags(String csv) {
        JSONArray tags = new JSONArray();
        if (csv != null) {
            for (String t : csv.split(",")) {
                String tag = t.trim();
                if (!tag.isEmpty()) tags.put(tag);
            }
        }
        return tags;
    }

    static String tagsCsv(JSONObject capture) {
        StringBuilder sb = new StringBuilder();
        JSONArray tags = capture.optJSONArray("tags");
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(tags.optString(i));
            }
        }
        return sb.toString();
    }

    static void writeSidecar(Context context, String projectId, JSONObject capture)
            throws Exception {
        File sidecar = new File(projectDir(context, projectId),
                capture.optString("file_name") + ".json");
        writeText(sidecar, capture.toString(2));
    }

    /** Update note/tags in project.json and the sidecar. False if not found. */
    static boolean updateNoteTags(Context context, String projectId, String captureId,
                                  String note, String tagsCsv) {
        JSONObject project = load(context, projectId);
        if (project == null) return false;
        JSONObject capture = findCapture(project, captureId);
        if (capture == null) return false;
        try {
            capture.put("note", note == null ? "" : note.trim());
            capture.put("tags", parseTags(tagsCsv));
            save(context, project);
            writeSidecar(context, projectId, capture);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Delete a capture completely: JSON entry, original photo, stamped
     * copy and sidecar. False if the capture was not found.
     */
    static boolean deleteCapture(Context context, String projectId, String captureId) {
        JSONObject project = load(context, projectId);
        if (project == null) return false;
        JSONArray captures = project.optJSONArray("captures");
        if (captures == null) return false;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null || !captureId.equals(c.optString("id"))) continue;
            captures.remove(i);
            try {
                save(context, project);
            } catch (Exception e) {
                return false;
            }
            File dir = projectDir(context, projectId);
            deleteQuietly(new File(dir, c.optString("file_name")));
            String stamped = c.optString("stamped_file");
            if (!stamped.trim().isEmpty()) deleteQuietly(new File(dir, stamped));
            deleteQuietly(new File(dir, c.optString("file_name") + ".json"));
            return true;
        }
        return false;
    }

    private static void deleteQuietly(File f) {
        try {
            if (f.exists()) f.delete();
        } catch (Exception ignored) {
            // Best effort: the JSON entry is already gone.
        }
    }
}
