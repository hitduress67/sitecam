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
    /** Serialises load-modify-save cycles within this process. */
    static final Object LOCK = new Object();
    private static final long MAX_JSON_BYTES = 64L * 1024 * 1024;

    private ProjectStore() {}

    /**
     * A project id safe to use as one folder name. Ids come from
     * imported/synced JSON as well as from this phone, so anything
     * that is not a plain token (path separators, "..", empty) is
     * mapped deterministically to a hashed folder instead of ever
     * resolving outside filesDir/projects.
     */
    static String safeProjectId(String id) {
        if (id != null && id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                && !id.contains("..")) {
            return id;
        }
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    String.valueOf(id).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("invalid-");
            for (int i = 0; i < 12; i++) {
                sb.append(String.format(java.util.Locale.US, "%02x",
                        hash[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return "invalid-project";
        }
    }

    /**
     * A file directly inside {@code dir} for a stored file name.
     * Capture/report/signature names are flat by design; any path
     * components in a (possibly imported) name are stripped so the
     * result can never escape the project folder.
     */
    static File childFile(File dir, String name) {
        String base = name == null ? "" : name.trim();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            base = "__invalid__";
        }
        return new File(dir, base);
    }

    static File projectsDir(Context context) {
        File dir = new File(context.getFilesDir(), "projects");
        dir.mkdirs();
        return dir;
    }

    static File projectDir(Context context, String id) {
        File dir = new File(projectsDir(context), safeProjectId(id));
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
        Object parsed = readJson(f, true);
        return parsed instanceof JSONObject ? (JSONObject) parsed : null;
    }

    /** JSONArray twin of {@link #readJsonObject(File)}; null if absent/corrupt. */
    static JSONArray readJsonArray(File f) {
        Object parsed = readJson(f, false);
        return parsed instanceof JSONArray ? (JSONArray) parsed : null;
    }

    /**
     * Parse once and return the object. The previous shape parsed
     * the whole file to validate it, then parsed it again for the
     * caller — on a 1,000-capture project.json (or a multi-thousand
     * entry upload queue) that doubled the most expensive step of
     * every screen build and every queue state change.
     */
    private static Object readJson(File f, boolean object) {
        Object parsed = f.exists() ? tryParseJson(f, object) : null;
        if (parsed != null) return parsed;
        // Main file corrupt, wrong JSON type, or missing entirely
        // (deleted/quarantined): the .bak copy is the recovery path
        // in every case, not only when the main file exists.
        File bak = new File(f.getParentFile(), f.getName() + ".bak");
        String bakText = null;
        if (bak.exists()) {
            try {
                if (bak.length() <= MAX_JSON_BYTES) {
                    bakText = readText(bak);
                }
            } catch (Exception ignored) {
            }
        }
        if (bakText != null) {
            Object healed = parseJsonText(bakText, object);
            if (healed != null) {
                try {
                    writeText(f, bakText); // heal the main file
                } catch (Exception ignored) {
                }
                return healed;
            }
        }
        if (f.exists()) quarantine(f);
        return null;
    }

    private static Object tryParseJson(File f, boolean object) {
        try {
            if (f.length() > MAX_JSON_BYTES) return null;
            return parseJsonText(readText(f), object);
        } catch (Exception e) {
            return null;
        }
    }

    private static Object parseJsonText(String text, boolean object) {
        try {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) return null;
            if (trimmed.startsWith("{")) {
                return object ? new JSONObject(trimmed) : null;
            }
            if (trimmed.startsWith("[")) {
                return object ? null : new JSONArray(trimmed);
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Cheap "is this plausibly a complete JSON document" sniff for
     * the .bak refresh in writeText: first/last non-whitespace
     * bytes only. Fully parsing the previous project.json/queue
     * before every save cost as much as the save itself; the file
     * is only ever replaced atomically, so a matching head/tail
     * pair is enough to decide it is worth backing up, and a
     * truncated file (mismatched tail) still cannot overwrite a
     * good .bak.
     */
    private static boolean looksLikeJson(File f) {
        try (java.io.RandomAccessFile raf =
                     new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len < 2) return false;
            int head = -1;
            for (long i = 0; i < Math.min(len, 64); i++) {
                raf.seek(i);
                int b = raf.read();
                if (b > ' ') { head = b; break; }
            }
            int tail = -1;
            for (long i = len - 1; i >= Math.max(0, len - 64); i--) {
                raf.seek(i);
                int b = raf.read();
                if (b > ' ') { tail = b; break; }
            }
            return (head == '{' && tail == '}')
                    || (head == '[' && tail == ']');
        } catch (Exception e) {
            return false;
        }
    }

    /** Move a corrupt file aside instead of destroying it. */
    static void quarantine(File f) {
        try {
            if (f.exists() && f.length() > 0) {
                File aside = new File(f.getParentFile(), f.getName()
                        + ".corrupt-" + System.currentTimeMillis()
                        + "-" + System.nanoTime());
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
        synchronized (LOCK) {
            try {
                // Monotonic: two edits in the same second (or a
                // clock step backwards) must still order correctly
                // for sync last-write-wins.
                long now = System.currentTimeMillis() / 1000;
                long previous = project.optLong("updated_at");
                project.put("updated_at",
                        previous >= now ? previous + 1 : now);
            } catch (Exception ignored) {
            }
            CrewStore.mergeWithProject(context, project);
            saveRaw(context, project);
        }
    }

    /**
     * Save without touching updated_at or the crew snapshot — for
     * sync pulls and imports, where the file must stay byte-close
     * to what the server/other phone produced.
     */
    static void saveRaw(Context context, JSONObject project) throws Exception {
        synchronized (LOCK) {
            String id = project.optString("id");
            if (id.trim().isEmpty()) {
                throw new Exception("Project has no id — not saving.");
            }
            File f = new File(projectDir(context, id), "project.json");
            writeText(f, project.toString(2));
        }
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
        return dirBytes(projectDir(context, id));
    }

    private static long dirBytes(File dir) {
        long total = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                total += f.isDirectory() ? dirBytes(f) : f.length();
            }
        }
        return total;
    }

    static String readText(File f) throws Exception {
        // Pre-size to the file: a multi-MB project.json otherwise
        // re-copies through every ByteArrayOutputStream doubling.
        int capacity = (int) Math.min(
                Math.max(8192, f.length()), MAX_JSON_BYTES);
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream buf = new ByteArrayOutputStream(capacity)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_JSON_BYTES) {
                    throw new Exception("File too large to read as text: "
                            + f.getName());
                }
            }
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
        String suffix = ".tmp-" + System.identityHashCode(Thread.currentThread())
                + "-" + System.nanoTime();
        File tmp = new File(dir, f.getName() + suffix);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Exception ignored) {
                    // fsync unsupported on some filesystems; rename
                    // is still atomic.
                }
            }
            if (f.getName().endsWith(".json") && f.exists() && f.length() > 0
                    && looksLikeJson(f)) {
                // Refresh .bak atomically too: a crash while copying
                // must not destroy the previous good backup.
                File bak = new File(dir, f.getName() + ".bak");
                File bakTmp = new File(dir, bak.getName() + suffix);
                try {
                    java.nio.file.Files.copy(f.toPath(), bakTmp.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    moveReplacing(bakTmp, bak);
                } catch (Exception ignored) {
                    bakTmp.delete();
                    // Backup is best-effort; the atomic rename of
                    // the new contents still runs.
                }
            }
            moveReplacing(tmp, f);
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    /** Rename over the target; never falls back to a truncating
     *  direct write, which would destroy the old file on failure. */
    static void moveReplacing(File from, File to) throws Exception {
        if (from.renameTo(to)) return;
        try {
            java.nio.file.Files.move(from.toPath(), to.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            java.nio.file.Files.move(from.toPath(), to.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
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
        for (String key : new String[]{"markup_file", "scan_file",
                "stamped_file", "file_name", "thumbnail_file"}) {
            String name = capture.optString(key);
            if (!name.trim().isEmpty()) {
                File f = childFile(dir, name);
                if (f.isFile()) return f;
            }
        }
        return childFile(dir, capture.optString("file_name"));
    }

    /** Base image for new markup: stamped copy if any, else original
     *  (never the previous markup, so annotations don't stack). */
    static File markupBaseFile(Context context, String projectId, JSONObject capture) {
        File dir = projectDir(context, projectId);
        for (String key : new String[]{"scan_file", "stamped_file"}) {
            String name = capture.optString(key);
            if (!name.trim().isEmpty()) {
                File f = childFile(dir, name);
                if (f.isFile()) return f;
            }
        }
        return childFile(dir, capture.optString("file_name"));
    }

    /**
     * Merge {@code patch} keys into a capture in project.json and its
     * sidecar. Returns the updated capture, or null if not found.
     */
    static JSONObject updateCapture(Context context, String projectId,
                                    String captureId, JSONObject patch) {
        synchronized (LOCK) {
            return updateCaptureLocked(context, projectId, captureId, patch);
        }
    }

    private static JSONObject updateCaptureLocked(Context context,
            String projectId, String captureId, JSONObject patch) {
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
        if (project == null || captureId == null) return null;
        JSONArray captures = project.optJSONArray("captures");
        if (captures == null) return null;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null && captureId.equals(c.optString("id"))) return c;
        }
        return null;
    }

    /**
     * Capture id -> capture, built once. Loops that resolve many
     * ids (photo grid, PDF report, timeline, walkthrough) must use
     * this instead of findCapture per id, which is O(captures^2)
     * on a large project. First capture wins on duplicate ids,
     * matching findCapture.
     */
    static java.util.Map<String, JSONObject> captureIndex(JSONObject project) {
        java.util.Map<String, JSONObject> index = new java.util.HashMap<>();
        JSONArray captures = project == null
                ? null : project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null) index.putIfAbsent(c.optString("id"), c);
            }
        }
        return index;
    }

    static JSONArray parseTags(String csv) {
        JSONArray tags = new JSONArray();
        if (csv != null) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String t : csv.split(",")) {
                String tag = t.trim();
                if (!tag.isEmpty()
                        && seen.add(tag.toLowerCase(java.util.Locale.US))) {
                    tags.put(tag);
                }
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
        String fileName = capture.optString("file_name").trim();
        if (fileName.isEmpty()) return;
        File sidecar = childFile(projectDir(context, projectId),
                fileName + ".json");
        writeText(sidecar, capture.toString(2));
    }

    /** Update note/tags in project.json and the sidecar. False if not found. */
    static boolean updateNoteTags(Context context, String projectId, String captureId,
                                  String note, String tagsCsv) {
        synchronized (LOCK) {
            return updateNoteTagsLocked(context, projectId, captureId,
                    note, tagsCsv);
        }
    }

    private static boolean updateNoteTagsLocked(Context context,
            String projectId, String captureId, String note, String tagsCsv) {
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
    static boolean deleteCapture(Context context, String projectId,
                                 String captureId) {
        synchronized (LOCK) {
            JSONObject project = load(context, projectId);
            if (project == null || captureId == null) return false;
            JSONArray captures = project.optJSONArray("captures");
            if (captures == null) return false;
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null || !captureId.equals(c.optString("id"))) {
                    continue;
                }
                captures.remove(i);
                // Prune every reference BEFORE the single save, so a
                // failure cannot leave dangling pairs/forms/comments
                // pointing at a capture that no longer exists.
                try {
                    JSONArray pairs = project.optJSONArray("pairs");
                    if (pairs != null) {
                        for (int j = pairs.length() - 1; j >= 0; j--) {
                            JSONObject pair = pairs.optJSONObject(j);
                            if (pair != null && (captureId.equals(
                                            pair.optString("before_id"))
                                    || captureId.equals(
                                            pair.optString("after_id")))) {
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
                                    if (captureId.equals(ids.optString(k))) {
                                        ids.remove(k);
                                    }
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
                    if (captureId.equals(
                            project.optString("cover_capture_id"))) {
                        project.put("cover_capture_id", "");
                    }
                    save(context, project);
                } catch (Exception e) {
                    return false;
                }
                // Delete files only when no surviving capture still
                // references the same name (duplicate imports can
                // share a file name).
                File dir = projectDir(context, projectId);
                java.util.Set<String> stillUsed = new java.util.HashSet<>();
                for (int j = 0; j < captures.length(); j++) {
                    JSONObject other = captures.optJSONObject(j);
                    if (other == null) continue;
                    stillUsed.add(childFile(dir,
                            other.optString("file_name")).getName());
                    for (String key : new String[]{"stamped_file",
                            "markup_file", "scan_file", "voice_file",
                            "thumbnail_file"}) {
                        stillUsed.add(childFile(dir,
                                other.optString(key)).getName());
                    }
                }
                java.util.List<String> names = new java.util.ArrayList<>();
                names.add(c.optString("file_name"));
                for (String key : new String[]{"stamped_file",
                        "markup_file", "scan_file", "voice_file",
                        "thumbnail_file"}) {
                    names.add(c.optString(key));
                }
                for (String name : names) {
                    if (!name.trim().isEmpty() && !stillUsed.contains(
                            childFile(dir, name).getName())) {
                        deleteQuietly(childFile(dir, name));
                    }
                }
                String sidecar = c.optString("file_name") + ".json";
                if (!stillUsed.contains(childFile(dir,
                        c.optString("file_name")).getName())) {
                    deleteQuietly(childFile(dir, sidecar));
                    deleteQuietly(childFile(dir, sidecar + ".bak"));
                }
                return true;
            }
            return false;
        }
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
                if (d.isDirectory() && !d.getName().startsWith(".")) {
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
