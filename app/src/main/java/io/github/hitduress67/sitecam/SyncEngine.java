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

    private static void recordState(Context context, String projectId,
                                    String localHash, String remoteHash,
                                    String status) {
        state(context).edit()
                .putString("local_hash_" + projectId, localHash)
                .putString("remote_hash_" + projectId, remoteHash)
                .putLong("at_" + projectId, System.currentTimeMillis() / 1000)
                .putString("status_" + projectId, status)
                .apply();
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
                String original = c.optString("file_name");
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
        String segment = projectSegment(projectName);
        Map<String, RemoteFile> out = new HashMap<>();
        if (ServerSettings.TYPE_S3.equals(settings.type)) {
            JSONArray entries = Uploader.list(settings, segment + "/", false);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null || e.optBoolean("is_dir")) continue;
                RemoteFile file = new RemoteFile();
                file.key = e.optString("path");
                file.size = e.optLong("size", -1);
                out.put(e.optString("name"), file);
            }
            return out;
        }
        // WebDAV
        try {
            JSONArray entries = Uploader.list(settings, segment, false);
            collectWebDav(settings, segment, entries, out);
            if (!out.isEmpty()) return out;
        } catch (Exception ignored) {
            // Fall through to the Depth: 1 walk.
        }
        JSONArray top;
        try {
            top = Uploader.list(settings, segment, true);
        } catch (Exception e) {
            // Folder does not exist yet: first push creates it.
            if (Uploader.friendly(e).contains("404")) return out;
            throw e;
        }
        collectWebDav(settings, segment, top, out);
        for (int i = 0; i < top.length(); i++) {
            JSONObject e = top.optJSONObject(i);
            if (e == null || !e.optBoolean("is_dir")) continue;
            String dirName = e.optString("name");
            if (dirName.isEmpty() || dirName.equals(segment)) continue;
            try {
                JSONArray entries = Uploader.list(
                        settings, segment + "/" + dirName, true);
                collectWebDav(settings, segment, entries, out);
            } catch (Exception ignored) {
                // One unreadable folder should not sink the sync.
            }
        }
        return out;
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
            if (!key.startsWith(segment + "/")) continue;
            RemoteFile file = new RemoteFile();
            file.key = key;
            file.size = e.optLong("size", -1);
            out.put(e.optString("name"), file);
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
            File local = new File(dir, name);
            boolean want = !local.exists()
                    || (overwriteChanged && remoteFile.size >= 0
                            && local.length() != remoteFile.size);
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
            File local = new File(dir, name);
            if (!local.exists()) continue;
            RemoteFile remoteFile = remote.get(name);
            if (remoteFile != null && remoteFile.size == local.length()) {
                continue;
            }
            String key = Native.uploadKey(projectName, entry.getValue(), name);
            Uploader.putKey(settings, key, local);
            uploaded++;
        }
        return uploaded;
    }

    private static void preserveConflictCopy(Context context,
            ServerSettings settings, String projectId, String projectName,
            byte[] loserBytes, String loserLabel) {
        String name = Native.conflictFileName("project.json",
                System.currentTimeMillis() / 1000,
                CrewStore.currentName(context) + "-" + loserLabel);
        try {
            File dir = ProjectStore.projectDir(context, projectId);
            File local = new File(dir, name);
            try (java.io.FileOutputStream out =
                         new java.io.FileOutputStream(local)) {
                out.write(loserBytes);
            }
            Uploader.putBytes(settings,
                    projectSegment(projectName) + "/conflicts/" + name,
                    loserBytes, context.getCacheDir());
        } catch (Exception ignored) {
            // The local copy above is the important one; the upload
            // of the copy is best effort and retried next sync only
            // in the sense that the file stays in the project folder.
        }
    }

    // ---------- sync one project (blocking) ----------

    static Result syncProject(Context context, String projectId) {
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
            SharedPreferences prefs = state(context);
            String decision = Native.syncDecisionState(localHash, remoteHash,
                    prefs.getString("local_hash_" + projectId, ""),
                    prefs.getString("remote_hash_" + projectId, ""),
                    project.optLong("updated_at"), remoteUpdated);
            Map<String, RemoteFile> remote = listRemote(settings, projectName);
            boolean conflict = decision.startsWith("conflict");
            StringBuilder message = new StringBuilder();

            if ("pull".equals(decision)
                    || "conflict_pull_wins".equals(decision)) {
                if (conflict) {
                    preserveConflictCopy(context, settings, projectId,
                            projectName, localBytes, "local");
                    message.append("Conflict: the server copy was newer, "
                            + "so it won. Your local copy was preserved "
                            + "as a conflict file in the project and in "
                            + "conflicts/ on the server. ");
                }
                // Keep the local folder id even if the remote document
                // somehow carries a different one.
                remoteProject.put("id", projectId);
                CrewStore.mergeWithProject(context, remoteProject);
                ProjectStore.saveRaw(context, remoteProject);
                int downloaded = downloadMissing(context, settings,
                        remoteProject, remote, true);
                ActivityLog.append(context, remoteProject, "sync",
                        conflict ? "Sync conflict: server copy won, "
                                        + "local copy preserved"
                                 : "Synced from your server (downloaded "
                                        + downloaded + " file(s))", "");
                ProjectStore.saveRaw(context, remoteProject);
                String newLocalHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, projectId));
                recordState(context, projectId, newLocalHash, remoteHash,
                        conflict ? "conflict, server won" : "downloaded");
                message.append("Downloaded the server copy; ")
                        .append(downloaded).append(" file(s) fetched.");
            } else if ("push".equals(decision)
                    || "conflict_push_wins".equals(decision)) {
                if (conflict && remoteBytes != null) {
                    preserveConflictCopy(context, settings, projectId,
                            projectName, remoteBytes, "server");
                    message.append("Conflict: your copy was newer, so it "
                            + "won. The server copy was preserved as a "
                            + "conflict file in the project and in "
                            + "conflicts/ on the server. ");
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
                recordState(context, projectId, hash, hash,
                        conflict ? "conflict, this phone won" : "uploaded");
                message.append("Uploaded project; ")
                        .append(uploaded).append(" file(s) sent.");
            } else {
                int downloaded = downloadMissing(context, settings,
                        project, remote, false);
                ActivityLog.append(context, project, "sync",
                        "Sync check: already up to date"
                                + (downloaded > 0
                                        ? ", fetched " + downloaded
                                                + " missing file(s)"
                                        : ""), "");
                ProjectStore.saveRaw(context, project);
                String newLocalHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, projectId));
                recordState(context, projectId, newLocalHash, remoteHash,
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
                    if (e != null && e.optBoolean("is_dir")) {
                        folders.add(e.optString("name"));
                    }
                }
            } else {
                JSONArray entries = Uploader.list(settings, "", true);
                String endpointTail = settings.endpoint.substring(
                        settings.endpoint.lastIndexOf('/') + 1);
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e == null || !e.optBoolean("is_dir")) continue;
                    String name = e.optString("name");
                    if (!name.isEmpty() && !name.equals(endpointTail)) {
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
            for (String folder : folders) {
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
                if (id.isEmpty()) continue;
                if (knownIds.contains(id)) {
                    alreadyHere++;
                    continue;
                }
                CrewStore.mergeWithProject(context, remoteProject);
                ProjectStore.saveRaw(context, remoteProject);
                Map<String, RemoteFile> remote = listRemote(
                        settings, remoteProject.optString("name"));
                downloadMissing(context, settings, remoteProject,
                        remote, false);
                ActivityLog.append(context, remoteProject, "sync",
                        "Imported from your server (shared project)", "");
                ProjectStore.saveRaw(context, remoteProject);
                String localHash = Native.sha256Hex(
                        ProjectStore.projectJsonBytes(context, id));
                recordState(context, id, localHash,
                        Native.sha256Hex(bytes), "imported");
                knownIds.add(id);
                imported++;
                names.add(remoteProject.optString("name"));
            }
            String message = imported == 0
                    ? "No new shared projects on your server"
                            + (alreadyHere > 0
                                    ? " (" + alreadyHere
                                            + " already on this phone)."
                                    : ".")
                    : "Imported " + imported + " shared project(s): "
                            + String.join(", ", names);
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
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            return new Result(false, false,
                    "Configure your server first (Server settings).");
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
                            new File(dir, name))) {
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
        synchronized (AUTO_SYNCED) {
            if (!AUTO_SYNCED.add(projectId)) return;
        }
        Context app = context.getApplicationContext();
        new Thread(() -> {
            syncProject(app, projectId);
            if (onDone != null) onDone.run();
        }).start();
    }
}
