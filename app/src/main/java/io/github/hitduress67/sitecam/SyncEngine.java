package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Two-way sync with the user's own server (0.5.0 "Crew").
 *
 * Layout on the server (same folder auto-upload already uses):
 *   <Project>/project.json            — the shared project document
 *   <Project>/<YYYY-MM-DD>/<file>     — captures and sidecars
 *   <Project>/conflicts/<copy>.json   — preserved conflict losers
 *   <Project>/client-update.html      — shareable client update
 *
 * WebDAV (PROPFIND/GET/PUT) and S3-compatible (ListObjectsV2 signed
 * GET, GET, PUT) are fully supported. HTTPS-PUT endpoints are
 * write-only, so sync explains that instead of pretending.
 *
 * Conflict rule, documented in the UI and README: last-write-wins
 * on project.json (by updated_at), detected by content hashes
 * against the hashes recorded at the last sync. The losing copy is
 * always preserved — locally in the project folder and uploaded to
 * <Project>/conflicts/ — and the user is told. Capture files are
 * unioned: missing files download, new/changed files upload.
 */
final class SyncEngine {
    private SyncEngine() {}

    static final class Result {
        final boolean ok;
        final boolean conflict;
        final String message;

        Result(boolean ok, boolean conflict, String message) {
            this.ok = ok;
            this.conflict = conflict;
            this.message = message;
        }
    }

    private static final Set<String> AUTO_SYNCED = new HashSet<>();
    private static final java.util.Map<String, Object> PROJECT_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static Object lockFor(String projectId) {
        return PROJECT_LOCKS.computeIfAbsent(
                String.valueOf(projectId), k -> new Object());
    }

    // ---------- keys & state ----------

    /** Sanitised project folder segment, exactly as uploads name it. */
    static String projectSegment(String projectName) {
        String key = Native.uploadKey(projectName, 0, "x");
        int slash = key.indexOf('/');
        return slash > 0 ? key.substring(0, slash) : key;
    }

    static String projectJsonKey(String projectName) {
        return projectSegment(projectName) + "/project.json";
    }

    private static SharedPreferences state(Context context) {
        return context.getSharedPreferences("sync_state", Context.MODE_PRIVATE);
    }

    static String statusText(Context context, String projectId) {
        SharedPreferences prefs = state(context);
        long at = prefs.getLong("at_" + projectId, 0);
        String status = prefs.getString("status_" + projectId, "");
        if (at == 0) return "Not synced yet.";
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm", java.util.Locale.US);
        return "Last sync " + format.format(new java.util.Date(at * 1000))
                + (status.isEmpty() ? "" : " · " + status);
    }

    /**
     * Hash state is keyed by server fingerprint as well as project:
     * hashes recorded against one server must never drive decisions
     * against a different server/bucket. Pre-fingerprint state is
     * migrated once (assumed to belong to the current server, which
     * is the only server it could have been recorded against
     * before the user next changes settings).
     */
    private static String hashKey(ServerSettings settings,
                                  String projectId, String which) {
        return which + "_hash_" + settings.fingerprint() + "_"
                + projectId;
    }

    private static String storedHash(Context context,
                                     ServerSettings settings,
                                     String projectId, String which) {
        SharedPreferences prefs = state(context);
        String value = prefs.getString(
                hashKey(settings, projectId, which), null);
        if (value != null) return value;
        return prefs.getString(which + "_hash_" + projectId, "");
    }

    private static void recordState(Context context,
                                    ServerSettings settings,
                                    String projectId,
                                    String localHash, String remoteHash,
                                    String status) {
        state(context).edit()
                .putString(hashKey(settings, projectId, "local"),
                        localHash)
                .putString(hashKey(settings, projectId, "remote"),
                        remoteHash)
                .putLong("at_" + projectId,
                        System.currentTimeMillis() / 1000)
                .putString("status_" + projectId, status)
                .commit();
    }

    // ---------- capture file inventory ----------

    /** file name -> taken_at (for its server date folder). */
    private static Map<String, Long> captureFiles(JSONObject project) {
        Map<String, Long> out = new HashMap<>();
        JSONArray captures = project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                long takenAt = c.optLong("taken_at");
                String original = ProjectStore.childFile(
                        new File("."), c.optString("file_name"))
                        .getName();
                if (!original.isEmpty()) {
                    out.put(original, takenAt);
                    out.put(original + ".json", takenAt);
                }
                for (String key : new String[]{"stamped_file", "markup_file",
                        "scan_file", "voice_file", "thumbnail_file"}) {
                    String name = c.optString(key);
                    if (!name.trim().isEmpty()) out.put(name, takenAt);
                }
            }
        }
        // Generated documents sync too, so a second phone (and the
        // server folder) has the same report/invoice files.
        out.put("report.html", 0L);
        out.put("report.pdf", 0L);
        JSONArray invoices = project.optJSONArray("invoices");
        if (invoices != null) {
            for (int i = 0; i < invoices.length(); i++) {
                JSONObject inv = invoices.optJSONObject(i);
                if (inv == null) continue;
                String stem = PdfReports.invoiceFileStem(inv);
                out.put(stem + ".html", 0L);
                out.put(stem + ".pdf", 0L);
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject s = signoffs.optJSONObject(i);
                if (s != null && !s.optString("signature_file").isEmpty()) {
                    out.put(s.optString("signature_file"),
                            s.optLong("signed_at"));
                }
            }
        }
        return out;
    }

    // ---------- remote listing ----------

    private static final class RemoteFile {
        String key;
        long size;
    }

    /**
     * Every file under the project folder on the server, by base
     * name. WebDAV Depth: infinity first, with a Depth: 1 walk as
     * fallback for servers that refuse infinity.
     */
    private static Map<String, RemoteFile> listRemote(
            ServerSettings settings, String projectName) throws Exception {
        return listRemoteSegment(settings, projectSegment(projectName));
    }

    private static Map<String, RemoteFile> listRemoteSegment(
            ServerSettings settings, String segment) throws Exception {
        Map<String, RemoteFile> out = new HashMap<>();
        if (ServerSettings.TYPE_S3.equals(settings.type)) {
            JSONArray entries = Uploader.list(settings, segment + "/",
                    false);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null || e.optBoolean("is_dir")) continue;
                String key = e.optString("path");
                // Only this project's folder, and never let a
                // same-named file in conflicts/ shadow the real one.
                if (!key.startsWith(segment + "/")
                        || key.startsWith(segment + "/conflicts/")) {
                    continue;
                }
                RemoteFile file = new RemoteFile();
                file.key = key;
                file.size = e.optLong("size", -1);
                out.putIfAbsent(e.optString("name"), file);
            }
            return out;
        }
        // WebDAV: Depth infinity first; servers that refuse it get
        // a recursive Depth: 1 walk.
        try {
            JSONArray entries = Uploader.list(settings, segment, false);
            collectWebDav(settings, segment, entries, out);
            if (!out.isEmpty()) return out;
        } catch (Uploader.HttpException e) {
            if (e.code == 404) return out;
            // Fall through to the walk for 403/501-style refusals.
        }
        walkWebDav(settings, segment, segment, out, 0,
                new HashSet<>());
        return out;
    }

    private static void walkWebDav(ServerSettings settings,
                                   String segment, String folder,
                                   Map<String, RemoteFile> out,
                                   int depth, Set<String> visited)
            throws Exception {
        if (depth > 6 || !visited.add(folder)) return;
        JSONArray entries;
        try {
            entries = Uploader.list(settings, folder, true);
        } catch (Uploader.HttpException e) {
            if (e.code == 404 && depth == 0) return;
            if (depth == 0) throw e;
            return; // one unreadable subfolder must not sink sync
        }
        collectWebDav(settings, segment, entries, out);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null || !e.optBoolean("is_dir")) continue;
            String dirName = e.optString("name");
            if (dirName.isEmpty()) continue;
            String child = folder + "/" + dirName;
            // The listing includes the folder itself; skip only
            // that exact self entry, not a subfolder that happens
            // to share the project's name.
            if (child.equals(folder) || visited.contains(child)) {
                continue;
            }
            // Self entry: its key is exactly the folder being
            // listed. A subfolder sharing the project name has
            // key folder/name and is walked normally.
            String key = webDavKey(settings, e.optString("path"));
            if (key.equals(folder)) continue;
            if ("conflicts".equals(dirName) && depth == 0) continue;
            walkWebDav(settings, segment, child, out, depth + 1,
                    visited);
        }
    }

    /** Server-relative key for a WebDAV href. */
    private static String webDavKey(ServerSettings settings, String path) {
        String key = path == null ? "" : path;
        try {
            String endpointPath = new java.net.URI(settings.endpoint)
                    .getPath();
            if (endpointPath != null && !endpointPath.isEmpty()
                    && key.startsWith(endpointPath)) {
                key = key.substring(endpointPath.length());
            }
        } catch (Exception ignored) {
        }
        while (key.startsWith("/")) key = key.substring(1);
        while (key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return key;
    }

    private static void collectWebDav(ServerSettings settings, String segment,
                                      JSONArray entries,
                                      Map<String, RemoteFile> out) {
        String endpointPath = "";
        try {
            String path = new java.net.URI(settings.endpoint).getPath();
            if (path != null) endpointPath = path;
        } catch (Exception ignored) {
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null || e.optBoolean("is_dir")) continue;
            String path = e.optString("path");
            String key = path;
            if (!endpointPath.isEmpty() && key.startsWith(endpointPath)) {
                key = key.substring(endpointPath.length());
            }
            while (key.startsWith("/")) key = key.substring(1);
            int segAt = key.indexOf(segment + "/");
            if (segAt > 0) key = key.substring(segAt);
            if (!key.startsWith(segment + "/")
                    || key.startsWith(segment + "/conflicts/")) {
                continue;
            }
            RemoteFile file = new RemoteFile();
            file.key = key;
            file.size = e.optLong("size", -1);
            out.putIfAbsent(e.optString("name"), file);
        }
    }

    // ---------- file transfer ----------

    /** Download capture files that are missing (or, when pulling,
     *  changed) locally. Returns how many were downloaded. */
    private static int downloadMissing(Context context, ServerSettings settings,
                                       JSONObject project,
                                       Map<String, RemoteFile> remote,
                                       boolean overwriteChanged)
            throws Exception {
        String projectId = project.optString("id");
        File dir = ProjectStore.projectDir(context, projectId);
        int downloaded = 0;
        java.util.Set<String> removedOriginals = new HashSet<>();
        JSONArray caps = project.optJSONArray("captures");
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                JSONObject c = caps.optJSONObject(i);
                if (c != null && c.optBoolean("original_removed")) {
                    removedOriginals.add(c.optString("file_name"));
                }
            }
        }
        for (String name : captureFiles(project).keySet()) {
            // Storage cleanup is deliberate: sync must not silently
            // resurrect deleted originals. restoreOriginals() is
            // the explicit way back.
            if (removedOriginals.contains(name)) continue;
            RemoteFile remoteFile = remote.get(name);
            if (remoteFile == null) continue;
            File local = ProjectStore.childFile(dir, name);
            boolean want = !local.isFile()
                    || (overwriteChanged && remoteFile.size >= 0
                            && local.length() != remoteFile.size);
            if (!want && overwriteChanged && name.endsWith(".json")
                    && local.isFile()) {
                // Same-size sidecar edits are invisible to a size
                // check; sidecars are small, so compare content.
                byte[] remoteBytes = Uploader.getBytes(settings,
                        remoteFile.key);
                if (remoteBytes != null && !Native.sha256Hex(
                        remoteBytes).equals(
                        ProjectStore.sha256File(local))) {
                    want = true;
                }
            }
            if (!want) continue;
            if (Uploader.downloadToFile(settings, remoteFile.key, local)) {
                downloaded++;
                // A downloaded original undoes storage cleanup.
                markOriginalPresent(project, name);
            }
        }
        return downloaded;
    }

    private static void markOriginalPresent(JSONObject project, String name) {
        JSONArray captures = project.optJSONArray("captures");
        if (captures == null) return;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null && name.equals(c.optString("file_name"))
                    && c.optBoolean("original_removed")) {
                try {
                    c.put("original_removed", false);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Upload capture files missing/changed on the server. */
    private static int uploadChanged(Context context, ServerSettings settings,
                                     JSONObject project,
                                     Map<String, RemoteFile> remote)
            throws Exception {
        String projectId = project.optString("id");
        String projectName = project.optString("name");
        File dir = ProjectStore.projectDir(context, projectId);
        int uploaded = 0;
        for (Map.Entry<String, Long> entry : captureFiles(project).entrySet()) {
            String name = entry.getKey();
            File local = ProjectStore.childFile(dir, name);
            if (!local.isFile()) continue;
            RemoteFile remoteFile = remote.get(name);
            if (remoteFile != null && remoteFile.size == local.length()) {
                if (!name.endsWith(".json")) continue;
                byte[] remoteBytes = Uploader.getBytes(settings,
                        remoteFile.key);
                if (remoteBytes != null && Native.sha256Hex(
                        remoteBytes).equals(
                        ProjectStore.sha256File(local))) {
                    continue;
                }
            }
            String key = Native.uploadKey(projectName, entry.getValue(), name);
            Uploader.putKey(settings, key, local);
            uploaded++;
        }
        return uploaded;
    }

    /** True when the copy also reached the server conflicts/. */
    private static boolean preserveConflictCopy(Context context,
            ServerSettings settings, String projectId, String projectName,
            byte[] loserBytes, String loserLabel) {
        String name = Native.conflictFileName("project.json",
                System.currentTimeMillis() / 1000,
                CrewStore.currentName(context) + "-" + loserLabel
                        + "-" + (System.nanoTime() % 100000));
        try {
            File dir = ProjectStore.projectDir(context, projectId);
            File local = ProjectStore.childFile(dir, name);
            File tmp = new File(dir, name + ".tmp-" + System.nanoTime());
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(tmp)) {
                out.write(loserBytes);
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Exception ignored) {
                }
            }
            ProjectStore.moveReplacing(tmp, local);
        } catch (Exception e) {
            android.util.Log.e("SiteCam",
                    "conflict copy local save failed", e);
            return false;
        }
        try {
            Uploader.putBytes(settings,
                    projectSegment(projectName) + "/conflicts/" + name,
                    loserBytes, context.getCacheDir());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- sync one project (blocking) ----------

    static Result syncProject(Context context, String projectId) {
        // One sync per project at a time: auto-sync racing a manual
        // sync interleaved push/pull writes and hash state.
        synchronized (lockFor(projectId)) {
            return syncProjectLocked(context, projectId);
        }
    }

    private static Result syncProjectLocked(Context context,
                                            String projectId) {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            return new Result(false, false,
                    "Configure your server first (Server settings).");
        }
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            return new Result(false, false,
                    "HTTPS PUT endpoints are write-only, so two-way sync "
                            + "needs WebDAV or S3. Uploads and share links "
                            + "still work.");
        }
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) {
            return new Result(false, false, "Project not found.");
        }
        String projectName = project.optString("name");
        try {
            byte[] remoteBytes = Uploader.getBytes(
                    settings, projectJsonKey(projectName));
            JSONObject remoteProject = null;
            long remoteUpdated = 0;
            if (remoteBytes != null) {
                try {
                    remoteProject = new JSONObject(new String(
                            remoteBytes, StandardCharsets.UTF_8));
                    remoteUpdated = remoteProject.optLong("updated_at");
                    String remoteId = remoteProject.optString("id");
                    if (!remoteId.isEmpty()
                            && !remoteId.equals(projectId)) {
                        // Same project NAME, different project: the
                        // server folder belongs to another project.
                        // Pulling/pushing here would overwrite it.
                        return new Result(false, false,
                                "The server folder for \""
                                        + projectName
                                        + "\" belongs to a different "
                                        + "project with the same name. "
                                        + "Rename one of the projects, "
                                        + "then sync again. Nothing "
                                        + "was overwritten.");
                    }
                } catch (Exception e) {
                    return new Result(false, false,
                            "The project.json on your server is not "
                                    + "readable JSON, so nothing was "
                                    + "overwritten. Check "
                                    + projectJsonKey(projectName)
                                    + " on the server.");
                }
            }
            byte[] localBytes = ProjectStore.projectJsonBytes(context, projectId);
            String localHash = Native.sha256Hex(localBytes);
            String remoteHash = remoteBytes == null
                    ? "" : Native.sha256Hex(remoteBytes);
            String decision = Native.syncDecisionState(localHash, remoteHash,
                    storedHash(context, settings, projectId, "local"),
                    storedHash(context, settings, projectId, "remote"),
                    project.optLong("updated_at"), remoteUpdated);
            if (!decision.equals("up_to_date") && !decision.equals("push")
                    && !decision.equals("pull")
                    && !decision.equals("conflict_push_wins")
                    && !decision.equals("conflict_pull_wins")) {
                return new Result(false, false,
                        "Sync stopped: unexpected sync decision \""
                                + decision + "\". Nothing was changed.");
            }
            Map<String, RemoteFile> remote = listRemote(settings, projectName);
            // Guard against edits made on this phone while the
            // network work above was running: the in-memory copy
            // is stale and writing it would lose those edits.
            java.util.function.BooleanSupplier localChanged = () ->
                    !Native.sha256Hex(ProjectStore.projectJsonBytes(
                            context, projectId)).equals(localHash);
            boolean conflict = decision.startsWith("conflict");
            StringBuilder message = new StringBuilder();

            if ("pull".equals(decision)
                    || "conflict_pull_wins".equals(decision)) {
                if (conflict) {
                    boolean preserved = preserveConflictCopy(context,
                            settings, projectId, projectName,
                            localBytes, "local");
                    message.append("Conflict: the server copy was newer, "
                            + "so it won. Your local copy was preserved "
                            + "as a conflict file in the project"
                            + (preserved
                                    ? " and in conflicts/ on the server. "
                                    : " (the server copy of it could "
                                            + "not be uploaded). "));
                }
                remoteProject.put("id", projectId);
                // Files first, project.json last: a failed download
                // must not leave a project referencing missing
                // files with sync state claiming success.
                int downloaded = downloadMissing(context, settings,
                        remoteProject, remote, true);
                if (localChanged.getAsBoolean()) {
                    return new Result(false, conflict,
                            "The project changed on this phone during "
                                    + "sync, so the server copy was "
                                    + "not applied. Sync again to "
                                    + "resolve it.");
                }
                CrewStore.mergeWithProject(context, remoteProject);
                ActivityLog.append(context, remoteProject, "sync",
                        conflict ? "Sync conflict: server copy won, "
                                        + "local copy preserved"
                                 : "Synced from your server (downloaded "
                                        + downloaded + " file(s))", "");
                ProjectStore.saveRaw(context, remoteProject);
                String newLocalHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, projectId));
                recordState(context, settings, projectId, newLocalHash, remoteHash,
                        conflict ? "conflict, server won" : "downloaded");
                message.append("Downloaded the server copy; ")
                        .append(downloaded).append(" file(s) fetched.");
            } else if ("push".equals(decision)
                    || "conflict_push_wins".equals(decision)) {
                if (conflict && remoteBytes != null) {
                    boolean preserved = preserveConflictCopy(context,
                            settings, projectId, projectName,
                            remoteBytes, "server");
                    message.append("Conflict: your copy was newer, so it "
                            + "won. The server copy was preserved as a "
                            + "conflict file in the project"
                            + (preserved
                                    ? " and in conflicts/ on the server. "
                                    : " (the server copy of it could "
                                            + "not be uploaded). "));
                }
                if (localChanged.getAsBoolean()) {
                    // Re-read the fresh local copy so the push
                    // includes edits made during the network work
                    // instead of overwriting them with the stale
                    // in-memory project.
                    JSONObject fresh = ProjectStore.load(context,
                            projectId);
                    if (fresh != null) project = fresh;
                }
                ActivityLog.append(context, project, "sync",
                        conflict ? "Sync conflict: this phone's copy won, "
                                        + "server copy preserved"
                                 : "Synced to your server", "");
                // save() bumps updated_at + crew snapshot; push the
                // exact bytes that land on disk.
                ProjectStore.save(context, project);
                int uploaded = uploadChanged(context, settings, project, remote);
                byte[] pushBytes = ProjectStore.projectJsonBytes(
                        context, projectId);
                Uploader.putBytes(settings, projectJsonKey(projectName),
                        pushBytes, context.getCacheDir());
                String hash = Native.sha256Hex(pushBytes);
                recordState(context, settings, projectId, hash, hash,
                        conflict ? "conflict, this phone won" : "uploaded");
                message.append("Uploaded project; ")
                        .append(uploaded).append(" file(s) sent.");
            } else {
                int downloaded = downloadMissing(context, settings,
                        project, remote, false);
                if (localChanged.getAsBoolean()) {
                    return new Result(false, false,
                            "The project changed on this phone during "
                                    + "sync. Sync again to push it.");
                }
                ActivityLog.append(context, project, "sync",
                        "Sync check: already up to date"
                                + (downloaded > 0
                                        ? ", fetched " + downloaded
                                                + " missing file(s)"
                                        : ""), "");
                ProjectStore.saveRaw(context, project);
                String newLocalHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, projectId));
                recordState(context, settings, projectId, newLocalHash, remoteHash,
                        "up to date");
                message.append("Already up to date")
                        .append(downloaded > 0
                                ? "; fetched " + downloaded
                                        + " missing file(s)." : ".");
            }
            Result result = new Result(true, conflict, message.toString());
            Notifications.syncResult(context, projectName,
                    result.message, conflict);
            return result;
        } catch (Exception e) {
            return new Result(false, false,
                    "Sync failed: " + Uploader.friendly(e));
        }
    }

    // ---------- discover shared projects (blocking) ----------

    /**
     * List the server root, and import any project folders whose
     * project.json id is not on this phone yet (downloading their
     * capture files too). Known projects are left for per-project
     * sync, so discovery never overwrites local work.
     */
    static Result discoverAndImport(Context context) {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            return new Result(false, false,
                    "Configure your server first (Server settings).");
        }
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            return new Result(false, false,
                    "HTTPS PUT endpoints cannot be listed, so shared "
                            + "projects cannot be discovered. Use WebDAV "
                            + "or S3 for two-way sync.");
        }
        try {
            List<String> folders = new ArrayList<>();
            if (ServerSettings.TYPE_S3.equals(settings.type)) {
                JSONArray entries = Uploader.list(settings, "", true);
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e != null && e.optBoolean("is_dir")
                            && !e.optString("name").isEmpty()
                            && !folders.contains(e.optString("name"))) {
                        folders.add(e.optString("name"));
                    }
                }
            } else {
                JSONArray entries = Uploader.list(settings, "", true);
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e == null || !e.optBoolean("is_dir")) continue;
                    String name = e.optString("name");
                    // Skip only the root self-entry (key ""), not a
                    // project folder sharing the endpoint's tail.
                    if (!name.isEmpty()
                            && !webDavKey(settings,
                                    e.optString("path")).isEmpty()
                            && !folders.contains(name)) {
                        folders.add(name);
                    }
                }
            }
            Set<String> knownIds = new HashSet<>();
            File[] dirs = ProjectStore.projectsDir(context).listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (d.isDirectory()) knownIds.add(d.getName());
                }
            }
            int imported = 0;
            int alreadyHere = 0;
            List<String> names = new ArrayList<>();
            int failed = 0;
            for (String folder : folders) {
              try {
                byte[] bytes = Uploader.getBytes(
                        settings, folder + "/project.json");
                if (bytes == null) continue;
                JSONObject remoteProject;
                try {
                    remoteProject = new JSONObject(
                            new String(bytes, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    continue;
                }
                String id = remoteProject.optString("id");
                if (id.isEmpty()
                        || !ProjectStore.safeProjectId(id).equals(id)
                        || remoteProject.optString("name")
                                .trim().isEmpty()) {
                    continue;
                }
                if (knownIds.contains(id)) {
                    alreadyHere++;
                    continue;
                }
                // Download from the folder it was discovered in
                // (the name may sanitise differently), files
                // before project.json so a failure leaves no
                // half-imported project that discovery then
                // considers "already here".
                Map<String, RemoteFile> remote =
                        listRemoteSegment(settings, folder);
                downloadMissing(context, settings, remoteProject,
                        remote, false);
                CrewStore.mergeWithProject(context, remoteProject);
                ActivityLog.append(context, remoteProject, "sync",
                        "Imported from your server (shared project)", "");
                ProjectStore.saveRaw(context, remoteProject);
                String localHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, id));
                recordState(context, settings, id, localHash,
                        Native.sha256Hex(bytes), "imported");
                knownIds.add(id);
                imported++;
                names.add(remoteProject.optString("name"));
              } catch (Exception e) {
                // One unreadable folder must not sink discovery
                // of the rest.
                failed++;
              }
            }
            String message = imported == 0
                    ? "No new shared projects on your server"
                            + (alreadyHere > 0
                                    ? " (" + alreadyHere
                                            + " already on this phone)."
                                    : ".")
                    : "Imported " + imported + " shared project(s): "
                            + String.join(", ", names);
            if (failed > 0) {
                message += " (" + failed
                        + " folder(s) could not be read.)";
            }
            Notifications.syncResult(context, "Shared projects",
                    message, false);
            return new Result(true, false, message);
        } catch (Exception e) {
            return new Result(false, false,
                    "Discovery failed: " + Uploader.friendly(e));
        }
    }

    /**
     * Explicitly re-download originals deleted by storage cleanup.
     * Normal sync deliberately leaves them on the server only.
     */
    static Result restoreOriginals(Context context, String projectId) {
        synchronized (lockFor(projectId)) {
            return restoreOriginalsLocked(context, projectId);
        }
    }

    private static Result restoreOriginalsLocked(Context context,
                                                 String projectId) {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            return new Result(false, false,
                    "Configure your server first (Server settings).");
        }
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            return new Result(false, false,
                    "HTTPS PUT endpoints are write-only, so originals "
                            + "cannot be re-downloaded from one. "
                            + "Two-way sync needs WebDAV or S3.");
        }
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) {
            return new Result(false, false, "Project not found.");
        }
        try {
            Map<String, RemoteFile> remote = listRemote(
                    settings, project.optString("name"));
            File dir = ProjectStore.projectDir(context, projectId);
            int restored = 0;
            int missing = 0;
            JSONArray captures = project.optJSONArray("captures");
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c == null || !c.optBoolean("original_removed")) {
                        continue;
                    }
                    String name = c.optString("file_name");
                    RemoteFile remoteFile = remote.get(name);
                    if (remoteFile == null) {
                        missing++;
                        continue;
                    }
                    if (Uploader.downloadToFile(settings, remoteFile.key,
                            ProjectStore.childFile(dir, name))) {
                        c.put("original_removed", false);
                        ProjectStore.writeSidecar(context, projectId, c);
                        restored++;
                    } else {
                        missing++;
                    }
                }
            }
            ActivityLog.append(context, project, "sync",
                    "Re-downloaded " + restored
                            + " deleted original(s) from your server", "");
            ProjectStore.save(context, project);
            return new Result(true, false,
                    "Re-downloaded " + restored + " original(s)"
                            + (missing > 0 ? "; " + missing
                                    + " not found on the server." : "."));
        } catch (Exception e) {
            return new Result(false, false,
                    "Restore failed: " + Uploader.friendly(e));
        }
    }

    /**
     * Auto-sync on open (when enabled in server settings): once per
     * project per app session, on a worker thread.
     */
    static void maybeAutoSync(Context context, String projectId,
                              Runnable onDone) {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.autoSync || !settings.isConfigured()) return;
        if (settings.wifiOnly && !UploadQueue.onWifi(context)) return;
        synchronized (AUTO_SYNCED) {
            if (!AUTO_SYNCED.add(projectId)) return;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> {
            Result result = syncProject(app, projectId);
            if (!result.ok) {
                // Let a later open retry instead of marking the
                // project done for the whole session after one
                // offline failure.
                synchronized (AUTO_SYNCED) {
                    AUTO_SYNCED.remove(projectId);
                }
            }
            if (onDone != null) {
                try {
                    onDone.run();
                } catch (Exception ignored) {
                }
            }
        }).start();
    }
}
