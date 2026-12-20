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
        // Corrupt/empty project.json (e.g. process death mid-write in
        // older versions) falls back to the .bak copy kept by
        // writeText; if both are unreadable the corrupt file is
        // quarantined, never silently overwritten.
        return readJsonObject(new File(projectDir(context, id), "project.json"));
    }

    /**
     * Parse a JSON object file with backup recovery (1.0.0). Returns
     * null when the file is absent, or when neither it nor its
     * {@code .bak} sibling parses (the corrupt file is then renamed
     * to {@code <name>.corrupt-<millis>} so the data is not lost).
     * A successful backup read heals the main file.
     */
    static JSONObject readJsonObject(File f) {
        String text = readJsonText(f);
        if (text == null) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** JSONArray twin of {@link #readJsonObject(File)}; null if absent/corrupt. */
    static JSONArray readJsonArray(File f) {
        String text = readJsonText(f);
        if (text == null) return null;
        try {
            return new JSONArray(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static String readJsonText(File f) {
        if (!f.exists()) return null;
        String text = tryReadJson(f);
        if (text != null) return text;
        File bak = new File(f.getParentFile(), f.getName() + ".bak");
        String bakText = bak.exists() ? tryReadJson(bak) : null;
        if (bakText != null) {
            try {
                writeText(f, bakText); // heal the main file
            } catch (Exception ignored) {
            }
            return bakText;
        }
        quarantine(f);
        return null;
    }

    /** File text if it is non-empty and parses as JSON, else null. */
    private static String tryReadJson(File f) {
        try {
            String text = readText(f);
            if (text.trim().isEmpty()) return null;
            String trimmed = text.trim();
            if (trimmed.startsWith("{")) new JSONObject(trimmed);
            else if (trimmed.startsWith("[")) new JSONArray(trimmed);
            else return null;
            return text;
        } catch (Exception e) {
            return null;
        }
    }

    /** Move a corrupt file aside instead of destroying it. */
    static void quarantine(File f) {
        try {
            if (f.exists() && f.length() > 0) {
                File aside = new File(f.getParentFile(), f.getName()
                        + ".corrupt-" + System.currentTimeMillis());
                if (!f.renameTo(aside)) {
                    // Leave it in place rather than delete user data.
                }
            } else if (f.exists()) {
                f.delete(); // empty file carries no data
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Save a locally-modified project: bumps updated_at (sync's
     * last-write-wins clock) and refreshes the crew snapshot.
     */
    static void save(Context context, JSONObject project) throws Exception {
        try {
            project.put("updated_at", System.currentTimeMillis() / 1000);
        } catch (Exception ignored) {
        }
        CrewStore.mergeWithProject(context, project);
        saveRaw(context, project);
    }

    /**
     * Save without touching updated_at or the crew snapshot — for
     * sync pulls and imports, where the file must stay byte-close
     * to what the server/other phone produced.
     */
    static void saveRaw(Context context, JSONObject project) throws Exception {
        File f = new File(projectDir(context, project.getString("id")), "project.json");
        writeText(f, project.toString(2));
    }

    /** Canonical bytes of project.json as stored (sync hashing). */
    static byte[] projectJsonBytes(Context context, String id) {
        try {
            return readBytes(new File(projectDir(context, id), "project.json"));
        } catch (Exception e) {
            return new byte[0];
        }
    }

    /** Total bytes of every file in a project folder. */
    static long projectBytes(Context context, String id) {
        long total = 0;
        File[] files = projectDir(context, id).listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) total += f.length();
            }
        }
        return total;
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

    /**
     * Atomic text write (1.0.0): write to a temp file in the same
     * folder, fsync, keep the previous contents of a {@code .json}
     * file as {@code .bak}, then rename over the target. Process
     * death or power loss mid-write can no longer leave a truncated
     * project.json/queue/crew file behind.
     */
    static void writeText(File f, String text) throws Exception {
        File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        File tmp = new File(dir, f.getName() + ".tmp-"
                + System.identityHashCode(Thread.currentThread()) + "-"
                + System.nanoTime());
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                out.getFD().sync();
            } catch (Exception ignored) {
                // fsync unsupported on some filesystems; rename is
                // still atomic.
            }
        }
        if (f.getName().endsWith(".json") && f.exists() && f.length() > 0
                && tryReadJson(f) != null) {
            File bak = new File(dir, f.getName() + ".bak");
            try {
                java.nio.file.Files.copy(f.toPath(), bak.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
                // Backup is best-effort; the atomic rename still runs.
            }
        }
        if (!tmp.renameTo(f)) {
            // Same-folder rename should not fail; fall back to a
            // direct write rather than losing the update.
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } finally {
                tmp.delete();
            }
        }
    }

    /**
     * Streaming SHA-256 of a file (1.0.0) — large videos are hashed
     * in 64 KiB chunks instead of being loaded into memory. Same
     * lowercase hex the Rust core produces.
     */
    static String sha256File(File f) throws Exception {
        java.security.MessageDigest digest =
                java.security.MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) digest.update(chunk, 0, n);
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest.digest()) {
            sb.append(String.format(java.util.Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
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

    /**
     * Display priority (mirrors the Rust core): markup copy, document
     * scan, stamped copy, original — each only if it exists on disk.
     */
    static File displayFile(Context context, String projectId, JSONObject capture) {
        File dir = projectDir(context, projectId);
        for (String key : new String[]{"markup_file", "scan_file", "stamped_file",
                "thumbnail_file"}) {
            String name = capture.optString(key);
            if (!name.trim().isEmpty()) {
                File f = new File(dir, name);
                if (f.exists()) return f;
            }
        }
        return new File(dir, capture.optString("file_name"));
    }

    /** Base image for new markup: stamped copy if any, else original
     *  (never the previous markup, so annotations don't stack). */
    static File markupBaseFile(Context context, String projectId, JSONObject capture) {
        File dir = projectDir(context, projectId);
        for (String key : new String[]{"scan_file", "stamped_file"}) {
            String name = capture.optString(key);
            if (!name.trim().isEmpty()) {
                File f = new File(dir, name);
                if (f.exists()) return f;
            }
        }
        return new File(dir, capture.optString("file_name"));
    }

    /**
     * Merge {@code patch} keys into a capture in project.json and its
     * sidecar. Returns the updated capture, or null if not found.
     */
    static JSONObject updateCapture(Context context, String projectId,
                                    String captureId, JSONObject patch) {
        JSONObject project = load(context, projectId);
        if (project == null) return null;
        JSONObject capture = findCapture(project, captureId);
        if (capture == null) return null;
        try {
            java.util.Iterator<String> keys = patch.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                capture.put(key, patch.get(key));
            }
            save(context, project);
            writeSidecar(context, projectId, capture);
            return capture;
        } catch (Exception e) {
            return null;
        }
    }

    /** Enqueue a capture's files for upload if auto-upload is on. */
    static void maybeAutoUpload(Context context, String projectId, JSONObject capture) {
        if (capture == null) return;
        if (ServerSettings.load(context).autoUpload) {
            UploadQueue.enqueueCapture(context, projectId, capture);
            UploadQueue.process(context, false);
        }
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
            // Prune before/after pairs and walkthroughs referencing it.
            try {
                JSONArray pairs = project.optJSONArray("pairs");
                if (pairs != null) {
                    for (int j = pairs.length() - 1; j >= 0; j--) {
                        JSONObject pair = pairs.optJSONObject(j);
                        if (pair != null && (captureId.equals(pair.optString("before_id"))
                                || captureId.equals(pair.optString("after_id")))) {
                            pairs.remove(j);
                        }
                    }
                }
                JSONArray sequences = project.optJSONArray("sequences");
                if (sequences != null) {
                    for (int j = 0; j < sequences.length(); j++) {
                        JSONObject seq = sequences.optJSONObject(j);
                        JSONArray ids = seq == null ? null
                                : seq.optJSONArray("capture_ids");
                        if (ids != null) {
                            for (int k = ids.length() - 1; k >= 0; k--) {
                                if (captureId.equals(ids.optString(k))) ids.remove(k);
                            }
                        }
                    }
                }
                JSONArray forms = project.optJSONArray("forms");
                if (forms != null) {
                    for (int j = 0; j < forms.length(); j++) {
                        JSONObject form = forms.optJSONObject(j);
                        JSONArray items = form == null ? null
                                : form.optJSONArray("items");
                        if (items == null) continue;
                        for (int k = 0; k < items.length(); k++) {
                            JSONObject item = items.optJSONObject(k);
                            if (item != null && captureId.equals(
                                    item.optString("photo_capture_id"))) {
                                item.put("photo_capture_id", "");
                                if (item.optBoolean("required_photo")) {
                                    item.put("done", false);
                                    item.put("done_at", JSONObject.NULL);
                                }
                            }
                        }
                    }
                }
                JSONArray comments = project.optJSONArray("comments");
                if (comments != null) {
                    for (int j = comments.length() - 1; j >= 0; j--) {
                        JSONObject comment = comments.optJSONObject(j);
                        if (comment != null && captureId.equals(
                                comment.optString("capture_id"))) {
                            comments.remove(j);
                        }
                    }
                }
                save(context, project);
            } catch (Exception ignored) {
                // Capture entry is already removed; pruning is best effort.
            }
            File dir = projectDir(context, projectId);
            deleteQuietly(new File(dir, c.optString("file_name")));
            for (String key : new String[]{"stamped_file", "markup_file",
                    "scan_file", "voice_file", "thumbnail_file"}) {
                String name = c.optString(key);
                if (!name.trim().isEmpty()) deleteQuietly(new File(dir, name));
            }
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
    /** Every project on this phone, newest created first (0.6.0). */
    static java.util.List<JSONObject> allProjects(Context context) {
        java.util.List<JSONObject> out = new java.util.ArrayList<>();
        File[] dirs = projectsDir(context).listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (d.isDirectory()) {
                    JSONObject project = load(context, d.getName());
                    if (project != null) out.add(project);
                }
            }
        }
        out.sort((a, b) -> Long.compare(b.optLong("created_at"),
                a.optLong("created_at")));
        return out;
    }

    /** All projects as one JSON array, for the Rust search/duplicates. */
    static String allProjectsJson(Context context) {
        JSONArray array = new JSONArray();
        for (JSONObject project : allProjects(context)) array.put(project);
        return array.toString();
    }

    /** Normalised project status (mirrors the Rust core, 0.6.0). */
    static String statusOf(JSONObject project) {
        String status = project == null ? ""
                : project.optString("status").trim().toLowerCase(java.util.Locale.US)
                        .replace(' ', '_').replace('-', '_');
        switch (status) {
            case "on_hold": case "hold": case "paused": return "on_hold";
            case "complete": case "completed": case "done": return "complete";
            case "archived": case "archive": return "archived";
            default: return "active";
        }
    }

    static String statusLabel(String status) {
        switch (status == null ? "active" : status) {
            case "on_hold": return "On hold";
            case "complete": return "Complete";
            case "archived": return "Archived";
            default: return "Active";
        }
    }

    /** Cover capture: the chosen one, else the newest capture (0.6.0). */
    static JSONObject coverCapture(JSONObject project) {
        if (project == null) return null;
        String coverId = project.optString("cover_capture_id");
        if (!coverId.isEmpty()) {
            JSONObject chosen = findCapture(project, coverId);
            if (chosen != null) return chosen;
        }
        JSONArray captures = project.optJSONArray("captures");
        JSONObject newest = null;
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null && (newest == null
                        || c.optLong("taken_at") >= newest.optLong("taken_at"))) {
                    newest = c;
                }
            }
        }
        return newest;
    }
}
