package io.github.hitduress67.sitecam;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Export / import / backup / restore, integrity check and storage
 * management (0.5.0). Files move through the Android Storage Access
 * Framework, so the user chooses where zips live — SiteCam needs no
 * storage permission.
 *
 * Project zip: sitecam-manifest.json + project.json + the project
 * folder's files. Backup zip: sitecam-backup.json +
 * projects/<id>/... + crew.json + form_templates.json + branding
 * logo. Server credentials are NOT in a backup: they are encrypted
 * with a device-bound AndroidKeyStore key and must be re-entered on
 * a new phone (stated in the UI). Upload queue and sync state are
 * device-local and also excluded.
 *
 * Imports are validated in the Rust core (entry list: no absolute
 * paths, no traversal, no duplicates, required entries present)
 * before anything is extracted, and extraction double-checks
 * canonical paths. A project id that already exists imports as a
 * copy under a fresh id — import never overwrites.
 */
final class BackupManager {
    private BackupManager() {}

    private static final long MAX_EXTRACT_BYTES = 2_000_000_000L;

    // ---------- export ----------

    static String exportProject(Context context, String projectId, Uri target)
            throws Exception {
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File dir = ProjectStore.projectDir(context, projectId);
        JSONObject manifest = new JSONObject();
        manifest.put("format", "sitecam-project");
        manifest.put("version", 1);
        manifest.put("app_version", Native.version());
        manifest.put("exported_at", System.currentTimeMillis() / 1000);
        manifest.put("project_id", projectId);
        manifest.put("project_name", project.optString("name"));
        int files = 0;
        try (OutputStream raw = context.getContentResolver()
                     .openOutputStream(target, "wt");
             ZipOutputStream zip = new ZipOutputStream(raw)) {
            if (raw == null) throw new Exception("Could not open that file.");
            writeEntry(zip, "sitecam-manifest.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            File[] entries = dir.listFiles();
            if (entries != null) {
                for (File f : entries) {
                    if (!f.isFile()) continue;
                    writeFileEntry(zip, f.getName(), f);
                    files++;
                }
            }
        }
        ActivityLog.log(context, projectId, "backup",
                "Project exported to a zip (" + files + " files)", "");
        return "Exported " + project.optString("name") + " (" + files
                + " files) to the zip you chose.";
    }

    static String backupAll(Context context, Uri target) throws Exception {
        JSONObject manifest = new JSONObject();
        manifest.put("format", "sitecam-backup");
        manifest.put("version", 1);
        manifest.put("app_version", Native.version());
        manifest.put("exported_at", System.currentTimeMillis() / 1000);
        manifest.put("note", "Server credentials are not included "
                + "(device-bound encryption); re-enter them after "
                + "restoring on a new phone.");
        int projects = 0;
        int files = 0;
        try (OutputStream raw = context.getContentResolver()
                     .openOutputStream(target, "wt");
             ZipOutputStream zip = new ZipOutputStream(raw)) {
            if (raw == null) throw new Exception("Could not open that file.");
            writeEntry(zip, "sitecam-backup.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            File[] dirs = ProjectStore.projectsDir(context).listFiles();
            if (dirs != null) {
                for (File d : dirs) {
                    if (!d.isDirectory()) continue;
                    if (ProjectStore.load(context, d.getName()) == null) {
                        continue;
                    }
                    projects++;
                    File[] entries = d.listFiles();
                    if (entries == null) continue;
                    for (File f : entries) {
                        if (!f.isFile()) continue;
                        writeFileEntry(zip,
                                "projects/" + d.getName() + "/" + f.getName(),
                                f);
                        files++;
                    }
                }
            }
            for (String name : new String[]{"crew.json",
                    "form_templates.json"}) {
                File f = new File(context.getFilesDir(), name);
                if (f.exists()) {
                    writeFileEntry(zip, name, f);
                    files++;
                }
            }
            File logo = BrandingSettings.logoFile(context);
            if (logo.exists()) {
                writeFileEntry(zip, "branding/company_logo.png", logo);
                files++;
            }
        }
        if (projects == 0) {
            throw new Exception("No projects to back up yet.");
        }
        return "Backed up " + projects + " project(s), " + files
                + " files. Server credentials are not in the backup "
                + "(device-bound encryption) — re-enter them after "
                + "restoring on a new phone.";
    }

    private static void writeEntry(ZipOutputStream zip, String name,
                                   byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zip, String name,
                                       File file) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) zip.write(chunk, 0, n);
        }
        zip.closeEntry();
    }

    // ---------- import / restore ----------

    private static File stageZip(Context context, Uri source)
            throws Exception {
        File temp = new File(context.getCacheDir(),
                "import-" + System.currentTimeMillis() + ".zip");
        try (InputStream in = context.getContentResolver()
                     .openInputStream(source);
             FileOutputStream out = new FileOutputStream(temp)) {
            if (in == null) throw new Exception("Could not open that file.");
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
        return temp;
    }

    private static void validate(Context context, ZipFile zip, String kind)
            throws Exception {
        JSONArray names = new JSONArray();
        java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (!entry.isDirectory()) names.put(entry.getName());
        }
        JSONObject verdict = new JSONObject(
                Native.zipValidationJson(names.toString(), kind));
        if (!verdict.optBoolean("ok")) {
            throw new Exception(verdict.optString("error",
                    "That zip is not a SiteCam export."));
        }
    }

    private static byte[] readEntry(ZipFile zip, String name)
            throws Exception {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return null;
        try (InputStream in = zip.getInputStream(entry);
             java.io.ByteArrayOutputStream buf =
                     new java.io.ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }

    /** Extract one entry under dir, refusing anything escaping it. */
    private static long extractEntry(ZipFile zip, ZipEntry entry, File dir,
                                     String relativeName, long budget)
            throws Exception {
        File target = new File(dir, relativeName);
        String dirPath = dir.getCanonicalPath();
        if (!target.getCanonicalPath().startsWith(dirPath + File.separator)) {
            throw new Exception("Unsafe zip entry: " + entry.getName());
        }
        if (target.getParentFile() != null) {
            target.getParentFile().mkdirs();
        }
        long written = 0;
        try (InputStream in = zip.getInputStream(entry);
             FileOutputStream out = new FileOutputStream(target)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) {
                written += n;
                if (written > budget) {
                    out.close();
                    target.delete();
                    throw new Exception("That zip expands to more than "
                            + Native.formatBytes(MAX_EXTRACT_BYTES)
                            + " — refusing to extract it.");
                }
                out.write(chunk, 0, n);
            }
        }
        return written;
    }

    static String importProject(Context context, Uri source)
            throws Exception {
        File staged = stageZip(context, source);
        try (ZipFile zip = new ZipFile(staged)) {
            validate(context, zip, "project");
            JSONObject manifest = new JSONObject(new String(
                    readEntry(zip, "sitecam-manifest.json"),
                    StandardCharsets.UTF_8));
            if (!"sitecam-project".equals(manifest.optString("format"))) {
                throw new Exception("That zip's manifest is not a "
                        + "SiteCam project export.");
            }
            JSONObject project = new JSONObject(new String(
                    readEntry(zip, "project.json"), StandardCharsets.UTF_8));
            String originalId = project.optString("id");
            if (originalId.isEmpty()
                    || project.optString("name").isEmpty()) {
                throw new Exception("That export's project.json has no "
                        + "id/name — not importing it.");
            }
            boolean collision = ProjectStore.load(context, originalId) != null;
            String id = collision ? UUID.randomUUID().toString() : originalId;
            project.put("id", id);
            File dir = ProjectStore.projectDir(context, id);
            long budget = MAX_EXTRACT_BYTES;
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()
                        || "sitecam-manifest.json".equals(entry.getName())
                        || entry.getName().contains("/")) {
                    continue;
                }
                budget -= extractEntry(zip, entry, dir,
                        entry.getName(), budget);
            }
            CrewStore.mergeWithProject(context, project);
            ActivityLog.append(context, project, "backup",
                    collision ? "Imported from a project zip (as a copy; "
                                    + "the original was already here)"
                              : "Imported from a project zip", "");
            ProjectStore.saveRaw(context, project);
            return "Imported " + project.optString("name")
                    + (collision
                            ? " as a copy (a project with the same id "
                                    + "was already here; nothing was "
                                    + "overwritten)."
                            : ".");
        } finally {
            staged.delete();
        }
    }

    static String restoreBackup(Context context, Uri source)
            throws Exception {
        File staged = stageZip(context, source);
        try (ZipFile zip = new ZipFile(staged)) {
            validate(context, zip, "backup");
            JSONObject manifest = new JSONObject(new String(
                    readEntry(zip, "sitecam-backup.json"),
                    StandardCharsets.UTF_8));
            if (!"sitecam-backup".equals(manifest.optString("format"))) {
                throw new Exception("That zip's manifest is not a "
                        + "SiteCam backup.");
            }
            // Decide id mapping first: existing ids import as copies.
            java.util.Map<String, String> idMap = new java.util.HashMap<>();
            java.util.Enumeration<? extends ZipEntry> scan = zip.entries();
            while (scan.hasMoreElements()) {
                String name = scan.nextElement().getName();
                String[] parts = name.split("/");
                if (parts.length == 3 && "projects".equals(parts[0])
                        && "project.json".equals(parts[2])) {
                    String oldId = parts[1];
                    idMap.put(oldId,
                            ProjectStore.load(context, oldId) != null
                                    ? UUID.randomUUID().toString() : oldId);
                }
            }
            long budget = MAX_EXTRACT_BYTES;
            int projects = 0;
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if ("sitecam-backup.json".equals(name)) continue;
                if (name.startsWith("projects/")) {
                    String[] parts = name.split("/", 3);
                    if (parts.length < 3) continue;
                    String newId = idMap.get(parts[1]);
                    if (newId == null) continue;
                    File dir = ProjectStore.projectDir(context, newId);
                    budget -= extractEntry(zip, entry, dir, parts[2], budget);
                } else if ("crew.json".equals(name)
                        || "form_templates.json".equals(name)) {
                    // Only restore these when missing locally (or,
                    // for crew, when only the untouched default
                    // profile exists), so a restore never clobbers
                    // current crew/templates.
                    File target = new File(context.getFilesDir(), name);
                    boolean replaceable = !target.exists()
                            || ("crew.json".equals(name)
                                    && onlyDefaultCrew(context));
                    if (replaceable) {
                        budget -= extractEntry(zip, entry,
                                context.getFilesDir(), name, budget);
                    }
                } else if ("branding/company_logo.png".equals(name)) {
                    File logo = BrandingSettings.logoFile(context);
                    if (!logo.exists()) {
                        budget -= extractEntry(zip, entry,
                                context.getFilesDir(), name, budget);
                    }
                }
            }
            for (java.util.Map.Entry<String, String> mapping
                    : idMap.entrySet()) {
                JSONObject project = ProjectStore.load(
                        context, mapping.getValue());
                if (project == null) continue;
                project.put("id", mapping.getValue());
                CrewStore.mergeWithProject(context, project);
                ActivityLog.append(context, project, "backup",
                        "Restored from a SiteCam backup"
                                + (mapping.getKey().equals(mapping.getValue())
                                        ? "" : " (as a copy)"), "");
                ProjectStore.saveRaw(context, project);
                projects++;
            }
            return "Restored " + projects + " project(s) from the "
                    + "backup. Projects already on this phone were "
                    + "kept; restored copies sit beside them. "
                    + "Re-enter your server credentials in Server "
                    + "settings — they are never in a backup.";
        } finally {
            staged.delete();
        }
    }

    private static boolean onlyDefaultCrew(Context context) {
        List<JSONObject> members = CrewStore.members(context);
        return members.size() == 1
                && "Me".equals(members.get(0).optString("name"));
    }

    // ---------- integrity ----------

    static String sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) digest.update(chunk, 0, n);
        }
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) {
            out.append(String.format("%02x", b & 0xFF));
        }
        return out.toString();
    }

    /**
     * Re-hash every capture original still on the phone and compare
     * against the hash pinned at capture time (statuses decided in
     * the Rust core). Returns a human summary; problems are listed.
     */
    static String integrityCheck(Context context, String projectId)
            throws Exception {
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File dir = ProjectStore.projectDir(context, projectId);
        JSONObject hashes = new JSONObject();
        JSONArray captures = project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null || c.optBoolean("original_removed")) continue;
                File original = new File(dir, c.optString("file_name"));
                if (original.exists()) {
                    hashes.put(c.optString("file_name"),
                            sha256File(original));
                }
            }
        }
        JSONObject report = new JSONObject(Native.integrityReportJson(
                project.toString(), hashes.toString()));
        StringBuilder out = new StringBuilder();
        out.append("Integrity: ").append(report.optInt("ok"))
                .append(" ok · ").append(report.optInt("mismatch"))
                .append(" changed · ").append(report.optInt("missing"))
                .append(" missing · ").append(report.optInt("no_hash"))
                .append(" without a recorded hash · ")
                .append(report.optInt("removed"))
                .append(" original(s) removed after upload");
        JSONArray entries = report.optJSONArray("entries");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null) continue;
                String status = e.optString("status");
                if ("mismatch".equals(status) || "missing".equals(status)) {
                    out.append("\n⚠ ").append(e.optString("file_name"))
                            .append(": ").append(
                                    "mismatch".equals(status)
                                            ? "contents differ from the "
                                                    + "capture-time hash"
                                            : "file missing on this phone");
                }
            }
        }
        ActivityLog.log(context, projectId, "backup",
                "Integrity check: " + report.optInt("ok") + " ok, "
                        + report.optInt("mismatch") + " changed, "
                        + report.optInt("missing") + " missing", "");
        return out.toString();
    }

    // ---------- storage ----------

    static final class StorageInfo {
        String projectId;
        String name;
        long bytes;
        int captures;
        int deletableOriginals;
        long deletableBytes;
    }

    static List<StorageInfo> storageByProject(Context context) {
        List<StorageInfo> out = new ArrayList<>();
        File[] dirs = ProjectStore.projectsDir(context).listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (!d.isDirectory()) continue;
            JSONObject project = ProjectStore.load(context, d.getName());
            if (project == null) continue;
            StorageInfo info = new StorageInfo();
            info.projectId = d.getName();
            info.name = project.optString("name");
            info.bytes = ProjectStore.projectBytes(context, d.getName());
            JSONArray captures = project.optJSONArray("captures");
            info.captures = captures == null ? 0 : captures.length();
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c == null || c.optBoolean("original_removed")) {
                        continue;
                    }
                    File original = new File(d, c.optString("file_name"));
                    if (original.exists() && UploadQueue.isDone(context,
                            d.getName(), c.optString("file_name"))) {
                        info.deletableOriginals++;
                        info.deletableBytes += original.length();
                    }
                }
            }
            out.add(info);
        }
        out.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        return out;
    }

    /**
     * Delete local originals whose upload is confirmed done,
     * keeping metadata, sidecars and a thumbnail (generated first
     * when no stamped/markup/scan copy exists). The original stays
     * on the user's server; it can be re-downloaded explicitly.
     */
    static String deleteUploadedOriginals(Context context, String projectId)
            throws Exception {
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File dir = ProjectStore.projectDir(context, projectId);
        JSONArray captures = project.optJSONArray("captures");
        int deleted = 0;
        long freed = 0;
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null || c.optBoolean("original_removed")) continue;
                String name = c.optString("file_name");
                File original = new File(dir, name);
                if (!original.exists()
                        || !UploadQueue.isDone(context, projectId, name)) {
                    continue;
                }
                boolean hasCopy = false;
                for (String key : new String[]{"markup_file", "scan_file",
                        "stamped_file", "thumbnail_file"}) {
                    String copy = c.optString(key);
                    if (!copy.trim().isEmpty()
                            && new File(dir, copy).exists()) {
                        hasCopy = true;
                        break;
                    }
                }
                if (!hasCopy) {
                    String thumbName = thumbName(name);
                    File thumb = new File(dir, thumbName);
                    boolean isVideo = "video".equals(c.optString("kind"))
                            || name.toLowerCase(java.util.Locale.US)
                                    .endsWith(".mp4");
                    Bitmap bitmap = isVideo
                            ? PhotoFiles.videoFrame(original, 720)
                            : PhotoFiles.decodeDownsampled(original, 720);
                    if (bitmap == null
                            || !PhotoFiles.writeJpeg(bitmap, thumb, 80)) {
                        continue; // Never delete without a visual copy.
                    }
                    c.put("thumbnail_file", thumbName);
                }
                long length = original.length();
                if (original.delete()) {
                    c.put("original_removed", true);
                    ProjectStore.writeSidecar(context, projectId, c);
                    deleted++;
                    freed += length;
                }
            }
        }
        ActivityLog.append(context, project, "backup",
                "Deleted " + deleted + " local original(s) after "
                        + "confirmed upload (freed "
                        + Native.formatBytes(freed) + ")", "");
        ProjectStore.save(context, project);
        return deleted == 0
                ? "No originals could be deleted — only captures whose "
                        + "upload is confirmed done qualify."
                : "Deleted " + deleted + " local original(s), freed "
                        + Native.formatBytes(freed)
                        + ". Metadata and thumbnails stay; originals "
                        + "remain on your server and can be "
                        + "re-downloaded from Data & storage.";
    }

    private static String thumbName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) + "_thumb.jpg"
                : fileName + "_thumb.jpg";
    }
}
