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

    private static final java.util.Map<String, Long> AUTO_SYNCED =
            new java.util.HashMap<>();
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
        // Legacy (pre-fingerprint) hashes only migrate when no
        // fingerprint-keyed state exists for this project at all;
        // otherwise they may belong to a different server.
        for (String key : prefs.getAll().keySet()) {
            if (key.contains("_hash_") && key.endsWith("_" + projectId)
                    && !key.equals("local_hash_" + projectId)
                    && !key.equals("remote_hash_" + projectId)) {
                return "";
            }
        }
        return prefs.getString(which + "_hash_" + projectId, "");
    }

    private static void recordState(Context context,
                                    ServerSettings settings,
                                    String projectId,
                                    String localHash, String remoteHash,
                                    String status) {
        recordState(context, settings, projectId, localHash,
                remoteHash, status, null);
    }

    private static void recordState(Context context,
                                    ServerSettings settings,
                                    String projectId,
                                    String localHash, String remoteHash,
                                    String status, String segment) {
        SharedPreferences.Editor editor = state(context).edit()
                .putString(hashKey(settings, projectId, "local"),
                        localHash)
                .putString(hashKey(settings, projectId, "remote"),
                        remoteHash)
                .putLong("at_" + projectId,
                        System.currentTimeMillis() / 1000)
                .putString("status_" + projectId, status)
                .remove("local_hash_" + projectId)
                .remove("remote_hash_" + projectId);
        if (segment != null) {
            editor.putString("segment_" + settings.fingerprint()
                    + "_" + projectId, segment);
        }
        editor.commit();
    }

    private static String storedSegment(Context context,
                                        ServerSettings settings,
                                        String projectId) {
        return state(context).getString("segment_"
                + settings.fingerprint() + "_" + projectId, "");
    }

    // ---------- capture file inventory ----------

    /** file name -> taken_at (for its server date folder). */
    private static Map<String, Long> captureFiles(Context context,
                                                  JSONObject project) {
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
                if (!original.isEmpty() && !"__invalid__".equals(original)) {
                    out.putIfAbsent(original, takenAt);
                    out.putIfAbsent(original + ".json", takenAt);
                }
                for (String key : new String[]{"stamped_file", "markup_file",
                        "scan_file", "voice_file", "thumbnail_file"}) {
                    String name = ProjectStore.childFile(
                            new File("."), c.optString(key)).getName();
                    if (!name.isEmpty() && !"__invalid__".equals(name)) {
                        out.putIfAbsent(name, takenAt);
                    }
                }
            }
        }
        // Generated documents sync too, so a second phone (and the
        // server folder) has the same report/invoice files.
        File projectDir = ProjectStore.projectDir(context,
                project.optString("id"));
        out.putIfAbsent("report.html", mtimeSeconds(projectDir,
                "report.html"));
        out.putIfAbsent("report.pdf", mtimeSeconds(projectDir,
                "report.pdf"));
        JSONArray invoices = project.optJSONArray("invoices");
        if (invoices != null) {
            for (int i = 0; i < invoices.length(); i++) {
                JSONObject inv = invoices.optJSONObject(i);
                if (inv == null) continue;
                String stem = PdfReports.invoiceFileStem(inv);
                out.putIfAbsent(stem + ".html",
                        mtimeSeconds(projectDir, stem + ".html"));
                out.putIfAbsent(stem + ".pdf",
                        mtimeSeconds(projectDir, stem + ".pdf"));
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject s = signoffs.optJSONObject(i);
                if (s != null && !s.optString("signature_file").isEmpty()) {
                    String name = ProjectStore.childFile(new File("."),
                            s.optString("signature_file")).getName();
                    if (!"__invalid__".equals(name)) {
                        out.putIfAbsent(name, s.optLong("signed_at"));
                    }
                }
            }
        }
        return out;
    }

    private static long mtimeSeconds(File dir, String name) {
        File f = new File(dir, name);
        long mtime = f.isFile() ? f.lastModified() / 1000 : 0;
        return mtime > 0 ? mtime : System.currentTimeMillis() / 1000;
    }

    // ---------- remote listing ----------

    private static final class RemoteFile {
        String key;
        String name;
        long size;
    }

    /**
     * Find a capture file in the remote listing by its exact
     * server key. The listing used to be keyed by base name with
     * first-wins, so the same file name in two date folders (a
     * reused IMG_0001.jpg, a report in root and in a date folder)
     * silently resolved to whichever the server listed first —
     * sync could download the wrong photo or skip an upload it
     * thought was present. Exact key first (which also handles
     * uploadKey sanitising spaces/punctuation out of the server
     * name); a base-name match is only trusted when unique.
     */
    private static RemoteFile findRemote(
            Map<String, RemoteFile> remote, String projectName,
            String name, long takenAt) {
        RemoteFile exact = remote.get(
                Native.uploadKey(projectName, takenAt, name));
        if (exact != null) return exact;
        RemoteFile unique = null;
        for (RemoteFile file : remote.values()) {
            if (name.equals(file.name)) {
                if (unique != null) return null; // ambiguous
                unique = file;
            }
        }
        return unique;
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
                file.name = e.optString("name");
                file.size = e.optLong("size", -1);
                out.put(key, file);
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
        if (!visited.add(folder)) return;
        if (depth > 6) {
            // Acting on a silently partial listing could treat
            // present files as deleted. Project layout is two
            // levels deep; deeper means something is wrong.
            throw new java.io.IOException("Server folder tree is "
                    + "unexpectedly deep under " + segment
                    + " — sync stopped rather than act on a "
                    + "partial listing. Check the folder on "
                    + "your server.");
        }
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
        // Some servers return absolute-URL hrefs; without
        // stripping scheme+authority the root/project self-entry
        // was not recognised and the walk descended into a
        // phantom "<project>/<project>" folder.
        int schemeAt = key.indexOf("://");
        if (schemeAt >= 0) {
            int slash = key.indexOf('/', schemeAt + 3);
            key = slash >= 0 ? key.substring(slash) : "";
        }
        try {
            String endpointPath = new java.net.URI(settings.endpoint)
                    .getPath();
            if (endpointPath != null && !endpointPath.isEmpty()
                    && (key.equals(endpointPath)
                            || key.startsWith(endpointPath + "/"))) {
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
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null || e.optBoolean("is_dir")) continue;
            String key = webDavKey(settings, e.optString("path"));
            int segAt = key.indexOf("/" + segment + "/");
            if (segAt >= 0) key = key.substring(segAt + 1);
            if (!key.startsWith(segment + "/")
                    || key.startsWith(segment + "/conflicts/")) {
                continue;
            }
            RemoteFile file = new RemoteFile();
            file.key = key;
            file.name = e.optString("name");
            file.size = e.optLong("size", -1);
            out.put(key, file);
        }
    }

    // ---------- file transfer ----------

    /** Download capture files that are missing (or, when pulling,
     *  changed) locally. Returns how many were downloaded. */
    /** Files that can be regenerated in place (same name, new bytes). */
    private static java.util.Set<String> mutableNames(JSONObject project,
                                                      File dir) {
        java.util.Set<String> out = new HashSet<>();
        JSONArray caps = project.optJSONArray("captures");
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                JSONObject c = caps.optJSONObject(i);
                if (c == null) continue;
                for (String key : new String[]{"markup_file",
                        "scan_file", "voice_file", "thumbnail_file"}) {
                    out.add(ProjectStore.childFile(dir,
                            c.optString(key)).getName());
                }
            }
        }
        out.add("report.html");
        out.add("report.pdf");
        out.add("client-update.html");
        JSONArray invoices = project.optJSONArray("invoices");
        if (invoices != null) {
            for (int i = 0; i < invoices.length(); i++) {
                JSONObject invoice = invoices.optJSONObject(i);
                if (invoice == null) continue;
                String stem = PdfReports.invoiceFileStem(invoice);
                out.add(stem + ".html");
                out.add(stem + ".pdf");
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject signoff = signoffs.optJSONObject(i);
                if (signoff != null) {
                    out.add(ProjectStore.childFile(dir,
                            signoff.optString("signature_file"))
                            .getName());
                }
            }
        }
        out.remove("__invalid__");
        return out;
    }

    /**
     * Same-size content check for mutable files. Downloads the
     * remote copy (bounded); oversized files report "different"
     * so they are re-sent rather than silently stale.
     */
    private static boolean sameContent(ServerSettings settings,
                                       RemoteFile remoteFile,
                                       File local) throws Exception {
        if (remoteFile.size > 32L * 1024 * 1024
                || local.length() > 32L * 1024 * 1024) return false;
        byte[] remoteBytes = Uploader.getBytes(settings, remoteFile.key);
        return remoteBytes != null && Native.sha256Hex(remoteBytes)
                .equals(ProjectStore.sha256File(local));
    }

    /**
     * Download, verifying the recorded SHA-256 BEFORE the new
     * bytes replace the local file. Verifying after the replace
     * and deleting on mismatch destroyed the only local copy
     * when the server copy was corrupt.
     */
    private static boolean downloadVerified(ServerSettings settings,
            RemoteFile remoteFile, File local, String recordedHash,
            String name) throws Exception {
        if (recordedHash == null || recordedHash.isEmpty()) {
            return Uploader.downloadToFile(settings, remoteFile.key,
                    local);
        }
        File dir = local.getParentFile();
        File staging = new File(dir, local.getName() + ".verify-"
                + System.nanoTime());
        try {
            if (!Uploader.downloadToFile(settings, remoteFile.key,
                    staging)) {
                return false;
            }
            if (!recordedHash.equalsIgnoreCase(
                    ProjectStore.sha256File(staging))) {
                throw new Exception("Downloaded " + name
                        + " did not match its recorded SHA-256 — "
                        + "sync stopped and the local copy was "
                        + "left untouched. The server copy may be "
                        + "corrupt; check it before syncing again.");
            }
            ProjectStore.moveReplacing(staging, local);
            return true;
        } finally {
            staging.delete();
        }
    }

    private static int downloadMissing(Context context, ServerSettings settings,
                                       JSONObject project,
                                       Map<String, RemoteFile> remote,
                                       boolean overwriteChanged)
            throws Exception {
        String projectId = project.optString("id");
        File dir = ProjectStore.projectDir(context, projectId);
        int downloaded = 0;
        java.util.Set<String> removedOriginals = new HashSet<>();
        // Captures whose original was cleaned up, by file name, so
        // clearing the flag after a download is O(1) — scanning
        // every capture per downloaded file is O(captures^2) when
        // restoring a large project.
        java.util.Map<String, List<JSONObject>> removedByName =
                new HashMap<>();
        java.util.Map<String, String> recordedHashes = new HashMap<>();
        JSONArray caps = project.optJSONArray("captures");
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) {
                JSONObject c = caps.optJSONObject(i);
                if (c == null) continue;
                String base = ProjectStore.childFile(dir,
                        c.optString("file_name")).getName();
                if (c.optBoolean("original_removed")) {
                    removedOriginals.add(base);
                    removedByName.computeIfAbsent(base,
                            k -> new ArrayList<>()).add(c);
                }
                String hash = c.optString("sha256").trim();
                if (!hash.isEmpty()) recordedHashes.put(base, hash);
            }
        }
        java.util.Set<String> mutable = mutableNames(project, dir);
        String projectName = project.optString("name");
        for (Map.Entry<String, Long> inventory
                : captureFiles(context, project).entrySet()) {
            String name = inventory.getKey();
            // Storage cleanup is deliberate: sync must not silently
            // resurrect deleted originals. restoreOriginals() is
            // the explicit way back.
            if (removedOriginals.contains(name)) continue;
            RemoteFile remoteFile = findRemote(remote, projectName,
                    name, inventory.getValue());
            if (remoteFile == null) continue;
            File local = ProjectStore.childFile(dir, name);
            boolean want = !local.isFile()
                    || (overwriteChanged && remoteFile.size >= 0
                            && local.length() != remoteFile.size);
            if (!want && overwriteChanged && local.isFile()
                    && (name.endsWith(".json") || mutable.contains(name))
                    && (remoteFile.size == local.length()
                            // No size in the listing (some WebDAV
                            // servers omit getcontentlength): a
                            // stale mutable copy was never refreshed.
                            || remoteFile.size < 0)) {
                // Same-size edits to sidecars and regenerated
                // copies are invisible to a size check.
                if (!sameContent(settings, remoteFile, local)) {
                    want = true;
                }
            }
            if (!want) continue;
            if (downloadVerified(settings, remoteFile, local,
                    recordedHashes.get(name), name)) {
                downloaded++;
                // A downloaded original undoes storage cleanup.
                List<JSONObject> restored = removedByName.get(name);
                if (restored != null) {
                    for (JSONObject c : restored) {
                        try {
                            c.put("original_removed", false);
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }
        return downloaded;
    }

    /** Upload capture files missing/changed on the server. */
    private static int uploadChanged(Context context, ServerSettings settings,
                                     JSONObject project,
                                     Map<String, RemoteFile> remote)
            throws Exception {
        String projectId = project.optString("id");
        String projectName = project.optString("name");
        File dir = ProjectStore.projectDir(context, projectId);
        java.util.Set<String> mutable = mutableNames(project, dir);
        int uploaded = 0;
        for (Map.Entry<String, Long> entry : captureFiles(context, project).entrySet()) {
            String name = entry.getKey();
            File local = ProjectStore.childFile(dir, name);
            if (!local.isFile()) continue;
            RemoteFile remoteFile = findRemote(remote, projectName,
                    name, entry.getValue());
            if (remoteFile != null
                    && (remoteFile.size == local.length()
                            || remoteFile.size < 0)) {
                if (remoteFile.size == local.length()
                        && !name.endsWith(".json")
                        && !mutable.contains(name)) continue;
                if ((name.endsWith(".json")
                                || mutable.contains(name))
                        && sameContent(settings, remoteFile, local)) {
                    continue;
                }
                if (remoteFile.size < 0
                        && !name.endsWith(".json")
                        && !mutable.contains(name)) {
                    // Present but size unknown: re-uploading a
                    // large original every sync because the
                    // listing omitted sizes is worse than trusting
                    // presence for immutable files.
                    continue;
                }
            }
            String key = Native.uploadKey(projectName, entry.getValue(), name);
            Uploader.putKey(settings, key, local);
            uploaded++;
        }
        return uploaded;
    }

    /** Preserved conflict copy: file name + where it landed. */
    private static final class Preserved {
        final String name;
        /** 0 = local save failed, 1 = local only, 2 = local + server. */
        final int where;
        Preserved(String name, int where) {
            this.name = name;
            this.where = where;
        }
    }

    private static Preserved preserveConflictCopy(Context context,
            ServerSettings settings, String projectId, String projectName,
            byte[] loserBytes, String loserLabel) {
        String name = Native.conflictFileName("project.json",
                System.currentTimeMillis() / 1000,
                CrewStore.currentName(context) + "-" + loserLabel
                        + "-" + java.util.UUID.randomUUID()
                                .toString().substring(0, 8));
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
            return new Preserved(name, 0);
        }
        try {
            Uploader.putBytes(settings,
                    projectSegment(projectName) + "/conflicts/" + name,
                    loserBytes, context.getCacheDir());
            return new Preserved(name, 2);
        } catch (Exception e) {
            return new Preserved(name, 1);
        }
    }

    /**
     * Delete server files of captures present in the remote
     * project but gone from the local (winning) one. Returns
     * {deleted, failed}. A file name still referenced locally is
     * never touched (name reuse), and only the exact date-folder
     * keys uploadKey would have written are deleted.
     */
    private static int[] deleteRemovedCaptures(ServerSettings settings,
            JSONObject localProject, JSONObject remoteProject) {
        java.util.Set<String> localIds = new HashSet<>();
        java.util.Set<String> localNames = new HashSet<>();
        JSONArray localCaps = localProject.optJSONArray("captures");
        if (localCaps != null) {
            for (int i = 0; i < localCaps.length(); i++) {
                JSONObject c = localCaps.optJSONObject(i);
                if (c == null) continue;
                localIds.add(c.optString("id"));
                for (String field : new String[]{"file_name",
                        "stamped_file", "markup_file", "scan_file",
                        "voice_file", "thumbnail_file"}) {
                    String name = ProjectStore.childFile(new File("."),
                            c.optString(field)).getName();
                    localNames.add(name);
                    localNames.add(name + ".json");
                }
            }
        }
        int deleted = 0;
        int failed = 0;
        String projectName = localProject.optString("name");
        JSONArray remoteCaps = remoteProject.optJSONArray("captures");
        if (remoteCaps == null) return new int[]{0, 0};
        for (int i = 0; i < remoteCaps.length(); i++) {
            JSONObject c = remoteCaps.optJSONObject(i);
            if (c == null || localIds.contains(c.optString("id"))) {
                continue;
            }
            long takenAt = c.optLong("taken_at");
            java.util.Set<String> names = new HashSet<>();
            for (String field : new String[]{"file_name",
                    "stamped_file", "markup_file", "scan_file",
                    "voice_file", "thumbnail_file"}) {
                String name = ProjectStore.childFile(new File("."),
                        c.optString(field)).getName();
                if (!name.isEmpty() && !"__invalid__".equals(name)) {
                    names.add(name);
                    if ("file_name".equals(field)) {
                        names.add(name + ".json");
                    }
                }
            }
            for (String name : names) {
                if (localNames.contains(name)) continue;
                String key = Native.uploadKey(projectName, takenAt,
                        name);
                if (Uploader.deleteKey(settings, key)) {
                    deleted++;
                } else {
                    failed++;
                }
            }
        }
        return new int[]{deleted, failed};
    }

    /**
     * Conflict outcome in plain English: who won, by what times,
     * exactly where the losing copy is, and how to get it back.
     * "Preserved as a conflict file" alone left users unable to
     * find or use the copy that held their work.
     */
    private static String conflictText(String winner, String loser,
                                       long winnerAt, long loserAt,
                                       Preserved preserved) {
        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm", java.util.Locale.US);
        StringBuilder out = new StringBuilder();
        out.append("Conflict: both sides changed since the last "
                + "sync, so the newer copy won — ")
                .append(winner).append(" (edited ")
                .append(winnerAt > 0 ? format.format(
                        new java.util.Date(winnerAt * 1000))
                        : "time unknown")
                .append(") replaced ").append(loser)
                .append(" (edited ")
                .append(loserAt > 0 ? format.format(
                        new java.util.Date(loserAt * 1000))
                        : "time unknown")
                .append("). Times come from the phones that saved "
                        + "them, so a wrong clock can pick the "
                        + "wrong winner. Nothing was merged "
                        + "automatically. The losing copy is kept "
                        + "as ").append(preserved.name)
                .append(" in this project's folder on this phone")
                .append(preserved.where == 2
                        ? " and in conflicts/ on your server"
                        : " (uploading it to conflicts/ on the "
                                + "server failed — it is only on "
                                + "this phone)")
                .append(". To recover work from it, open that file "
                        + "from the server folder and re-apply the "
                        + "changes, or ask whoever edited the "
                        + "losing copy what they changed. ");
        return out.toString();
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
            // A renamed project syncs to a new server folder; the
            // old folder (with every capture) stays behind. There
            // is no generic WebDAV/S3 folder move SiteCam can do
            // safely, so say so instead of silently orphaning it.
            String previousSegment = storedSegment(context, settings,
                    projectId);
            String segmentWarning = !previousSegment.isEmpty()
                    && !previousSegment.equals(
                            projectSegment(projectName))
                    ? " Note: this project was renamed, so it now "
                            + "syncs to a new server folder; the old "
                            + "folder (\"" + previousSegment
                            + "\") still exists on your server — "
                            + "delete it there when you are sure "
                            + "nothing needs it."
                    : "";
            String settingsFingerprint = settings.fingerprint();

            if ("pull".equals(decision)
                    || "conflict_pull_wins".equals(decision)) {
                if (conflict) {
                    Preserved preserved = preserveConflictCopy(context,
                            settings, projectId, projectName,
                            localBytes, "local");
                    if (preserved.where == 0) {
                        return new Result(false, true,
                                "Sync conflict, but your local copy "
                                        + "could not be preserved, so "
                                        + "nothing was overwritten. "
                                        + "Check storage and sync again.");
                    }
                    message.append(conflictText(
                            "the server copy", "this phone's copy",
                            remoteUpdated,
                            project.optLong("updated_at"), preserved));
                }
                remoteProject.put("id", projectId);
                if (localChanged.getAsBoolean()) {
                    return new Result(false, conflict,
                            "The project changed on this phone during "
                                    + "sync, so the server copy was "
                                    + "not applied. Sync again to "
                                    + "resolve it.");
                }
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
                if (!ServerSettings.fingerprint(context)
                        .equals(settingsFingerprint)) {
                    return new Result(false, conflict,
                            "Server settings changed during sync, "
                                    + "so the server copy was not "
                                    + "applied. Sync again.");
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
                        conflict ? "conflict, server won" : "downloaded",
                        projectSegment(projectName));
                message.append("Downloaded the server copy; ")
                        .append(downloaded).append(" file(s) fetched.");
            } else if ("push".equals(decision)
                    || "conflict_push_wins".equals(decision)) {
                if (conflict && remoteBytes != null) {
                    Preserved preserved = preserveConflictCopy(context,
                            settings, projectId, projectName,
                            remoteBytes, "server");
                    if (preserved.where == 0) {
                        return new Result(false, true,
                                "Sync conflict, but the server copy "
                                        + "could not be preserved "
                                        + "locally, so nothing was "
                                        + "overwritten. Check storage "
                                        + "and sync again.");
                    }
                    message.append(conflictText(
                            "this phone's copy", "the server copy",
                            project.optLong("updated_at"),
                            remoteUpdated, preserved));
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
                int uploaded = 0;
                byte[] pushBytes = null;
                // Edits during the file upload must not publish a
                // project.json referencing files never sent: reload
                // and upload the new inventory, bounded.
                for (int attempt = 0; attempt < 3; attempt++) {
                    String savedHash = Native.sha256Hex(
                            ProjectStore.projectJsonBytes(
                                    context, projectId));
                    uploaded += uploadChanged(context, settings,
                            project, remote);
                    pushBytes = ProjectStore.projectJsonBytes(
                            context, projectId);
                    if (Native.sha256Hex(pushBytes).equals(savedHash)) {
                        break;
                    }
                    JSONObject fresh = ProjectStore.load(context,
                            projectId);
                    if (fresh == null || attempt == 2) {
                        return new Result(false, conflict,
                                "The project kept changing on this "
                                        + "phone during sync, so "
                                        + "project.json was not "
                                        + "pushed. Sync again.");
                    }
                    project = fresh;
                }
                if (!ServerSettings.fingerprint(context)
                        .equals(settingsFingerprint)) {
                    return new Result(false, conflict,
                            "Server settings changed during sync, "
                                    + "so project.json was not "
                                    + "pushed to the old server. "
                                    + "Sync again.");
                }
                Uploader.putBytes(settings, projectJsonKey(projectName),
                        pushBytes, context.getCacheDir());
                String hash = Native.sha256Hex(pushBytes);
                recordState(context, settings, projectId, hash, hash,
                        conflict ? "conflict, this phone won" : "uploaded",
                        projectSegment(projectName));
                message.append("Uploaded project; ")
                        .append(uploaded).append(" file(s) sent.");
                // Deletion propagation: captures the server copy
                // had that this (winning) copy no longer has were
                // deleted here; their files must not linger in a
                // folder the user may share. Only after the new
                // project.json is safely pushed, and never a name
                // the local project still references.
                if (remoteProject != null) {
                    int[] deleted = deleteRemovedCaptures(settings,
                            project, remoteProject);
                    if (deleted[0] > 0) {
                        message.append(" Removed ").append(deleted[0])
                                .append(" deleted capture file(s) "
                                        + "from the server.");
                    }
                    if (deleted[1] > 0) {
                        message.append(" ").append(deleted[1])
                                .append(" deleted file(s) could "
                                        + "not be removed from the "
                                        + "server — delete them "
                                        + "there manually.");
                    }
                }
            } else {
                int downloaded = downloadMissing(context, settings,
                        project, remote, false);
                // "Up to date" project.json does not mean every
                // file is on the server: one deleted server-side
                // (or whose queue upload failed) was never
                // re-sent by sync. Union means both directions.
                int uploaded = uploadChanged(context, settings,
                        project, remote);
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
                        "up to date", projectSegment(projectName));
                message.append("Already up to date")
                        .append(downloaded > 0
                                ? "; fetched " + downloaded
                                        + " missing file(s)" : "")
                        .append(uploaded > 0
                                ? "; sent " + uploaded
                                        + " missing file(s)" : "")
                        .append(".");
            }
            Result result = new Result(true, conflict,
                    message.toString() + segmentWarning);
            Notifications.syncResult(context, projectName,
                    result.message, conflict);
            return result;
        } catch (Exception e) {
            String reason = Uploader.friendly(e);
            return new Result(false, false,
                    "Sync failed: " + reason
                            + (reason.contains("left untouched")
                                    || reason.contains("sync stopped")
                                    ? ""
                                    : " Nothing was marked synced; "
                                            + "sync again when the "
                                            + "server is reachable, "
                                            + "or check More > "
                                            + "Server settings > "
                                            + "Test connection."));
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
                    if (!d.isDirectory()
                            || d.getName().startsWith(".")) continue;
                    JSONObject known = ProjectStore.load(context,
                            d.getName());
                    // An orphan folder from a failed import must
                    // not block retrying discovery forever.
                    if (known != null && d.getName().equals(
                            known.optString("id"))) {
                        knownIds.add(d.getName());
                    }
                }
            }
            int imported = 0;
            int alreadyHere = 0;
            List<String> names = new ArrayList<>();
            int failed = 0;
            String firstFailure = "";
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
                        Native.sha256Hex(bytes), "imported", folder);
                knownIds.add(id);
                imported++;
                names.add(remoteProject.optString("name"));
              } catch (Exception e) {
                // One unreadable folder must not sink discovery
                // of the rest.
                failed++;
                if (firstFailure.isEmpty()) {
                    firstFailure = folder + ": "
                            + Uploader.friendly(e);
                }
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
                        + " folder(s) could not be read — first: "
                        + firstFailure + ". Check those folders' "
                        + "permissions on your server.)";
            }
            Notifications.syncResult(context, "Shared projects",
                    message, false);
            return new Result(true, false, message);
        } catch (Exception e) {
            return new Result(false, false,
                    "Discovery failed: " + Uploader.friendly(e)
                            + " Check More > Server settings > "
                            + "Test connection, then try again.");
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
                    String name = ProjectStore.childFile(dir,
                            c.optString("file_name")).getName();
                    RemoteFile remoteFile = findRemote(remote,
                            project.optString("name"), name,
                            c.optLong("taken_at"));
                    if (remoteFile == null) {
                        missing++;
                        continue;
                    }
                    File target = ProjectStore.childFile(dir, name);
                    boolean downloaded;
                    try {
                        downloaded = downloadVerified(settings,
                                remoteFile, target,
                                c.optString("sha256").trim(), name);
                    } catch (Exception e) {
                        // Corrupt server copy: count as missing,
                        // keep restoring the rest.
                        downloaded = false;
                    }
                    if (downloaded) {
                        c.put("original_removed", false);
                        ProjectStore.writeSidecar(context, projectId, c);
                        restored++;
                    } else {
                        missing++;
                    }
                }
            }
            if (restored > 0) {
                ActivityLog.append(context, project, "sync",
                        "Re-downloaded " + restored
                                + " deleted original(s) from your "
                                + "server", "");
                // saveRaw: restoring files is not an edit and must
                // not win a later sync conflict by updated_at.
                ProjectStore.saveRaw(context, project);
            }
            return new Result(true, false,
                    "Re-downloaded " + restored + " original(s)"
                            + (missing > 0 ? "; " + missing
                                    + " not found on the server — "
                                    + "they may have been deleted "
                                    + "there or never uploaded; "
                                    + "check the project folder on "
                                    + "your server." : "."));
        } catch (Exception e) {
            return new Result(false, false,
                    "Restore failed: " + Uploader.friendly(e)
                            + " Originals already on this phone "
                            + "were left as they were.");
        }
    }

    /**
     * Auto-sync on open (when enabled in server settings): once per
     * project per app session, on a worker thread.
     */
    static void maybeAutoSync(Context context, String projectId,
                              Runnable onDone) {
        // Called on every project-screen build (UI thread): the
        // common auto-sync-off case must not decrypt the secret.
        if (!ServerSettings.prefFlag(context, "auto_sync", false)) return;
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.autoSync || !settings.isConfigured()) return;
        if (settings.wifiOnly && !UploadQueue.onWifi(context)) return;
        synchronized (AUTO_SYNCED) {
            Long last = AUTO_SYNCED.get(projectId);
            long now = System.currentTimeMillis();
            // Success: once per session. Failure: retry on a later
            // open, but not on the rebuild this attempt triggers
            // (that looped forever while offline).
            if (last != null && (last == Long.MAX_VALUE
                    || now - last < 5 * 60 * 1000L)) {
                return;
            }
            AUTO_SYNCED.put(projectId, now);
        }
        Context app = context.getApplicationContext();
        new Thread(() -> {
            Result result = syncProject(app, projectId);
            if (result.ok) {
                synchronized (AUTO_SYNCED) {
                    AUTO_SYNCED.put(projectId, Long.MAX_VALUE);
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
