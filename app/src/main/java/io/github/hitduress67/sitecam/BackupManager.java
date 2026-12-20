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
    private static final long MAX_JSON_ENTRY_BYTES = 64L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 20000;

    /** Temp/corrupt/partial artifacts never belong in an export. */
    private static boolean exportable(File f) {
        if (!f.isFile()) return false;
        String name = f.getName();
        return !name.endsWith(".bak")
                && !name.contains(".corrupt-")
                && !name.contains(".tmp-")
                && !name.contains(".part")
                && !name.startsWith(".");
    }

    /**
     * Build the zip in cache first, then copy it to the SAF
     * target: a failed export must not truncate the user's
     * previous backup at that target.
     */
    private interface ZipBuilder {
        void build(ZipOutputStream zip) throws Exception;
    }

    private static void writeZipToTarget(Context context, Uri target,
                                         ZipBuilder builder)
            throws Exception {
        File temp = new File(context.getCacheDir(),
                "export-" + System.nanoTime() + ".zip");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(
                    new FileOutputStream(temp))) {
                builder.build(zip);
            }
            try (InputStream in = new FileInputStream(temp);
                 OutputStream out = context.getContentResolver()
                         .openOutputStream(target, "wt")) {
                if (out == null) {
                    throw new Exception("Could not open that file.");
                }
                byte[] chunk = new byte[65536];
                int n;
                while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
                out.flush();
            }
        } finally {
            temp.delete();
        }
    }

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
        int[] files = {0};
        writeZipToTarget(context, target, zip -> {
            writeEntry(zip, "sitecam-manifest.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            File[] entries = dir.listFiles();
            if (entries != null) {
                for (File f : entries) {
                    if (!exportable(f)) continue;
                    writeFileEntry(zip, f.getName(), f);
                    files[0]++;
                }
            }
        });
        ActivityLog.log(context, projectId, "backup",
                "Project exported to a zip (" + files[0] + " files)", "");
        return "Exported " + project.optString("name") + " (" + files[0]
                + " files) to the zip you chose.";
    }

    static String backupAll(Context context, Uri target) throws Exception {
        // Check there is something to back up BEFORE touching the
        // target file.
        java.util.List<File> projectDirs = new ArrayList<>();
        File[] dirs = ProjectStore.projectsDir(context).listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (d.isDirectory() && !d.getName().startsWith(".")
                        && ProjectStore.load(context, d.getName())
                                != null) {
                    projectDirs.add(d);
                }
            }
        }
        if (projectDirs.isEmpty()) {
            throw new Exception("No projects to back up yet.");
        }
        JSONObject manifest = new JSONObject();
        manifest.put("format", "sitecam-backup");
        manifest.put("version", 1);
        manifest.put("app_version", Native.version());
        manifest.put("exported_at", System.currentTimeMillis() / 1000);
        manifest.put("note", "Server credentials are not included "
                + "(device-bound encryption); re-enter them after "
                + "restoring on a new phone.");
        int[] files = {0};
        writeZipToTarget(context, target, zip -> {
            writeEntry(zip, "sitecam-backup.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            for (File d : projectDirs) {
                File[] entries = d.listFiles();
                if (entries == null) continue;
                for (File f : entries) {
                    if (!exportable(f)) continue;
                    writeFileEntry(zip,
                            "projects/" + d.getName() + "/" + f.getName(),
                            f);
                    files[0]++;
                }
            }
            for (String name : new String[]{"crew.json",
                    "form_templates.json"}) {
                File f = new File(context.getFilesDir(), name);
                if (f.isFile()) {
                    writeFileEntry(zip, name, f);
                    files[0]++;
                }
            }
            BrandingSettings branding = BrandingSettings.load(context);
            JSONObject brandingJson = new JSONObject();
            brandingJson.put("company_name", branding.companyName);
            brandingJson.put("header_colour", branding.headerColour);
            writeEntry(zip, "branding/branding.json",
                    brandingJson.toString(2)
                            .getBytes(StandardCharsets.UTF_8));
            files[0]++;
            File logo = BrandingSettings.logoFile(context);
            if (logo.isFile()) {
                writeFileEntry(zip, "branding/company_logo.png", logo);
                files[0]++;
            }
        });
        return "Backed up " + projectDirs.size() + " project(s), "
                + files[0] + " files. Server credentials are not in "
                + "the backup (device-bound encryption) — re-enter "
                + "them after restoring on a new phone.";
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
                "import-" + System.nanoTime() + ".zip");
        long cap = Math.min(MAX_EXTRACT_BYTES,
                Math.max(16L * 1024 * 1024,
                        context.getCacheDir().getUsableSpace() - 1024));
        try (InputStream in = context.getContentResolver()
                     .openInputStream(source);
             FileOutputStream out = new FileOutputStream(temp)) {
            if (in == null) throw new Exception("Could not open that file.");
            byte[] chunk = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > cap) {
                    throw new Exception("That file is too large to "
                            + "import (over "
                            + Native.formatBytes(cap) + ").");
                }
                out.write(chunk, 0, n);
            }
        } catch (Exception e) {
            temp.delete();
            throw e;
        }
        return temp;
    }

    private static void validate(Context context, ZipFile zip, String kind)
            throws Exception {
        JSONArray names = new JSONArray();
        java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
        int totalEntries = 0;
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            totalEntries++;
            if (!entry.isDirectory()) names.put(entry.getName());
            if (totalEntries > MAX_ZIP_ENTRIES) {
                throw new Exception("That zip has too many entries "
                        + "to be a SiteCam export.");
            }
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
            long total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > MAX_JSON_ENTRY_BYTES) {
                    throw new Exception("That zip's " + name
                            + " is implausibly large — not importing.");
                }
                buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        }
    }

    private static byte[] readRequiredEntry(ZipFile zip, String name)
            throws Exception {
        byte[] bytes = readEntry(zip, name);
        if (bytes == null) {
            throw new Exception("That zip is missing " + name
                    + " — not importing it.");
        }
        return bytes;
    }

    private static long extractBudget(Context context) {
        long usable = context.getFilesDir().getUsableSpace();
        long reserve = 32L * 1024 * 1024;
        return Math.min(MAX_EXTRACT_BYTES,
                Math.max(0L, usable - reserve));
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
                    throw new Exception("That zip expands beyond "
                            + "the extraction limit or the free "
                            + "space on this phone — refusing to "
                            + "extract it.");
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
                    readRequiredEntry(zip, "sitecam-manifest.json"),
                    StandardCharsets.UTF_8));
            if (!"sitecam-project".equals(manifest.optString("format"))
                    || manifest.optInt("version", 0) < 1
                    || manifest.optInt("version", 0) > 1) {
                throw new Exception("That zip's manifest is not a "
                        + "SiteCam project export this version can read.");
            }
            JSONObject project = new JSONObject(new String(
                    readRequiredEntry(zip, "project.json"), StandardCharsets.UTF_8));
            String originalId = project.optString("id");
            if (originalId.isEmpty()
                    || project.optString("name").isEmpty()) {
                throw new Exception("That export's project.json has no "
                        + "id/name — not importing it.");
            }
            String manifestId = manifest.optString("project_id");
            if (!manifestId.isEmpty()
                    && !manifestId.equals(originalId)) {
                throw new Exception("That zip's manifest and "
                        + "project.json disagree on the project id — "
                        + "not importing it.");
            }
            // Collision includes an orphan folder with files but
            // no loadable project.json: never overwrite either.
            File existingDir = ProjectStore.projectDir(context,
                    originalId);
            boolean collision = !ProjectStore.safeProjectId(originalId)
                            .equals(originalId)
                    || ProjectStore.load(context, originalId) != null
                    || (existingDir.isDirectory()
                            && existingDir.list() != null
                            && existingDir.list().length > 0);
            String id = collision ? UUID.randomUUID().toString()
                    : originalId;
            project.put("id", id);
            // Extract to staging, rename into place only when
            // complete: a failed import leaves nothing half-done.
            File staging = new File(ProjectStore.projectsDir(context),
                    ".import-" + System.nanoTime());
            try {
                long budget = extractBudget(context);
                java.util.Enumeration<? extends ZipEntry> entries =
                        zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()
                            || "sitecam-manifest.json"
                                    .equals(entry.getName())
                            || "project.json".equals(entry.getName())) {
                        continue;
                    }
                    budget -= extractEntry(zip, entry, staging,
                            entry.getName(), budget);
                }
                File dir = ProjectStore.projectDir(context, id);
                if (!staging.renameTo(dir)) {
                    throw new Exception("Could not finish the import "
                            + "(storage error).");
                }
            } catch (Exception e) {
                deleteRecursively(staging);
                throw e;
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
                    readRequiredEntry(zip, "sitecam-backup.json"),
                    StandardCharsets.UTF_8));
            if (!"sitecam-backup".equals(manifest.optString("format"))
                    || manifest.optInt("version", 0) < 1
                    || manifest.optInt("version", 0) > 1) {
                throw new Exception("That zip's manifest is not a "
                        + "SiteCam backup this version can read.");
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
                    File existing = ProjectStore.projectDir(context,
                            oldId);
                    boolean collision = !ProjectStore
                                    .safeProjectId(oldId).equals(oldId)
                            || ProjectStore.load(context, oldId) != null
                            || (existing.isDirectory()
                                    && existing.list() != null
                                    && existing.list().length > 0);
                    idMap.put(oldId, collision
                            ? UUID.randomUUID().toString() : oldId);
                }
            }
            long budget = extractBudget(context);
            int projects = 0;
            java.util.Map<String, File> stagingDirs =
                    new java.util.HashMap<>();
            for (String newId : idMap.values()) {
                stagingDirs.put(newId, new File(
                        ProjectStore.projectsDir(context),
                        ".restore-" + newId + "-" + System.nanoTime()));
            }
            try {
            java.util.List<ZipEntry> sideEntries = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if ("sitecam-backup.json".equals(name)) continue;
                if (!name.startsWith("projects/")) {
                    // Crew/templates/branding apply only after every
                    // project restored, so a failed restore does
                    // not half-apply them.
                    sideEntries.add(entry);
                    continue;
                }
                if (name.startsWith("projects/")) {
                    String[] parts = name.split("/", 3);
                    if (parts.length < 3) continue;
                    String newId = idMap.get(parts[1]);
                    if (newId == null) continue;
                    if ("project.json".equals(parts[2])) continue;
                    budget -= extractEntry(zip, entry,
                            stagingDirs.get(newId), parts[2], budget);
                }
            }
            for (java.util.Map.Entry<String, String> mapping
                    : idMap.entrySet()) {
                File staging = stagingDirs.get(mapping.getValue());
                File dir = ProjectStore.projectDir(context,
                        mapping.getValue());
                if (staging != null && staging.isDirectory()
                        && !staging.renameTo(dir)) {
                    throw new Exception("Could not finish restoring "
                            + "a project (storage error).");
                }
                // project.json comes from the zip entry itself,
                // written last via the normal atomic save below.
                byte[] projectBytes = readEntry(zip,
                        "projects/" + mapping.getKey()
                                + "/project.json");
                if (projectBytes == null) {
                    throw new Exception("Backup is missing "
                            + "project.json for a project — "
                            + "restore stopped.");
                }
                JSONObject restoredProject = new JSONObject(new String(
                        projectBytes, StandardCharsets.UTF_8));
                restoredProject.put("id", mapping.getValue());
                ProjectStore.saveRaw(context, restoredProject);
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
            for (ZipEntry entry : sideEntries) {
                String name = entry.getName();
                if ("crew.json".equals(name)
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
                        budget -= extractToFile(zip, entry, target,
                                budget);
                    }
                } else if ("branding/company_logo.png".equals(name)) {
                    File logo = BrandingSettings.logoFile(context);
                    if (!logo.exists()) {
                        budget -= extractToFile(zip, entry, logo,
                                budget);
                    }
                } else if ("branding/branding.json".equals(name)) {
                    BrandingSettings current =
                            BrandingSettings.load(context);
                    if (current.companyName.trim().isEmpty()) {
                        byte[] bytes = readEntry(zip, name);
                        if (bytes != null) {
                            JSONObject restored = new JSONObject(
                                    new String(bytes,
                                            StandardCharsets.UTF_8));
                            current.companyName = restored
                                    .optString("company_name");
                            String colour = BrandingSettings
                                    .validColour(restored
                                            .optString("header_colour"));
                            if (colour != null) {
                                current.headerColour = colour;
                            }
                            current.save(context);
                        }
                    }
                }
            }
            } catch (Exception e) {
                for (File staging : stagingDirs.values()) {
                    deleteRecursively(staging);
                }
                throw e;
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

    /** Extract to a temp sibling then rename over target. */
    private static long extractToFile(ZipFile zip, ZipEntry entry,
                                      File target, long budget)
            throws Exception {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File temp = new File(parent, target.getName() + ".tmp-"
                + System.nanoTime());
        try {
            long written = extractEntry(zip, entry, parent,
                    temp.getName(), budget);
            ProjectStore.moveReplacing(temp, target);
            return written;
        } catch (Exception e) {
            temp.delete();
            throw e;
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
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
                String name = c.optString("file_name");
                if (name.trim().isEmpty() || hashes.has(name)) continue;
                File original = ProjectStore.childFile(dir, name);
                if (original.isFile()) {
                    try {
                        hashes.put(name, sha256File(original));
                    } catch (Exception e) {
                        // Unreadable counts as missing in the
                        // report rather than aborting the check.
                        android.util.Log.e("SiteCam",
                                "integrity hash failed: " + name, e);
                    }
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
            // One queue pass per project; isDoneCurrent per capture
            // re-parsed the whole queue per file.
            java.util.Set<String> verifiedDone =
                    UploadQueue.verifiedDoneFiles(context, d.getName(), d);
            if (captures != null) {
                java.util.Set<String> counted = new java.util.HashSet<>();
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c == null || c.optBoolean("original_removed")) {
                        continue;
                    }
                    File original = ProjectStore.childFile(d,
                            c.optString("file_name"));
                    if (!counted.add(original.getName())) continue;
                    if (original.isFile()
                            && verifiedDone.contains(
                                    c.optString("file_name"))
                            && hashMatches(c, original)) {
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
        java.util.Set<String> verifiedDone =
                UploadQueue.verifiedDoneFiles(context, projectId, dir);
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null || c.optBoolean("original_removed")) continue;
                String name = c.optString("file_name");
                File original = ProjectStore.childFile(dir, name);
                if (!original.isFile()
                        || !verifiedDone.contains(name)
                        || !hashMatches(c, original)) {
                    continue;
                }
                boolean hasCopy = false;
                String originalBase = original.getName();
                for (String key : new String[]{"markup_file", "scan_file",
                        "stamped_file", "thumbnail_file"}) {
                    String copy = c.optString(key);
                    if (!copy.trim().isEmpty()
                            && !ProjectStore.childFile(dir, copy)
                                    .getName().equals(originalBase)
                            && ProjectStore.childFile(dir, copy)
                                    .isFile()) {
                        hasCopy = true;
                        break;
                    }
                }
                if (!hasCopy) {
                    String thumbName = thumbName(name);
                    File thumb = ProjectStore.childFile(dir, thumbName);
                    boolean isVideo = "video".equals(c.optString("kind"))
                            || name.toLowerCase(java.util.Locale.US)
                                    .endsWith(".mp4");
                    if (thumbName.equals(name)) continue;
                    Bitmap bitmap = isVideo
                            ? PhotoFiles.videoFrame(original, 720)
                            : PhotoFiles.decodeDownsampled(original, 720);
                    boolean wrote;
                    try {
                        wrote = bitmap != null && PhotoFiles.writeJpeg(
                                bitmap, thumb, 80);
                    } finally {
                        if (bitmap != null) bitmap.recycle();
                    }
                    if (!wrote) {
                        continue; // Never delete without a visual copy.
                    }
                    c.put("thumbnail_file", thumbName);
                }
                long length = original.length();
                if (original.delete()) {
                    c.put("original_removed", true);
                    // Duplicate captures sharing this file are now
                    // equally without a local original.
                    for (int j = 0; j < captures.length(); j++) {
                        JSONObject other = captures.optJSONObject(j);
                        if (other != null && originalBase.equals(
                                ProjectStore.childFile(dir,
                                        other.optString("file_name"))
                                        .getName())) {
                            other.put("original_removed", true);
                        }
                    }
                    try {
                        ProjectStore.writeSidecar(context, projectId, c);
                    } catch (Exception ignored) {
                        // project.json save below is authoritative.
                    }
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

    /**
     * When a capture-time hash is recorded, the local file must
     * still match it before its original may be deleted: the
     * server copy is of the file as uploaded, and a corrupted or
     * replaced local file must not be treated as safely backed up.
     */
    private static boolean hashMatches(JSONObject capture, File file) {
        String recorded = capture.optString("sha256").trim();
        if (recorded.isEmpty()) return false;
        try {
            return recorded.equalsIgnoreCase(sha256File(file));
        } catch (Exception e) {
            return false;
        }
    }

    private static String thumbName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) + "_thumb.jpg"
                : fileName + "_thumb.jpg";
    }
}
