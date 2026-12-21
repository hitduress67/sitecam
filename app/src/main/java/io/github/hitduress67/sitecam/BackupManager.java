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

    /** User cancelled via thread interrupt (Data screen). Work
     *  before the commit point leaves nothing behind; the commit
     *  phase itself is deliberately not interruptible. */
    static final class Cancelled extends Exception {
        Cancelled() { super("Cancelled — nothing was changed."); }
    }

    private static void checkCancelled() throws Cancelled {
        if (Thread.currentThread().isInterrupted()) {
            throw new Cancelled();
        }
    }

    /** One file destined for an export zip, with its size pinned
     *  before the manifest is written. */
    private static final class ExportFile {
        final String entry;
        final File file;
        final long size;
        ExportFile(String entry, File file) {
            this.entry = entry;
            this.file = file;
            this.size = file.length();
        }
    }

    /**
     * Exportable files directly inside dir, sorted for a stable
     * zip. A symlink (or other alias) whose canonical path leaves
     * the project folder is skipped: an export must never pull in
     * a file from elsewhere on the phone.
     */
    private static List<ExportFile> collectExportFiles(File dir,
            String entryPrefix) throws Exception {
        List<ExportFile> out = new ArrayList<>();
        File[] entries = dir.listFiles();
        if (entries == null) return out;
        java.util.Arrays.sort(entries,
                java.util.Comparator.comparing(File::getName));
        String dirPath = dir.getCanonicalPath();
        for (File f : entries) {
            if (!exportable(f)) continue;
            File canonical = f.getCanonicalFile();
            if (!dirPath.equals(canonical.getParent())) continue;
            out.add(new ExportFile(entryPrefix + f.getName(), f));
        }
        return out;
    }

    private static JSONArray manifestFiles(List<ExportFile> files,
            String extraEntry, long extraSize) throws Exception {
        JSONArray array = new JSONArray();
        for (ExportFile f : files) {
            JSONObject o = new JSONObject();
            o.put("name", f.entry);
            o.put("size", f.size);
            array.put(o);
        }
        if (extraEntry != null) {
            JSONObject o = new JSONObject();
            o.put("name", extraEntry);
            o.put("size", extraSize);
            array.put(o);
        }
        return array;
    }

    private static long totalSize(List<ExportFile> files) {
        long total = 0;
        for (ExportFile f : files) total += f.size;
        return total;
    }

    /**
     * When the manifest carries a file list (exports from this
     * version on), every listed entry must be present at the
     * listed size and no unlisted payload entry may ride along.
     * Older exports without the list are accepted as before.
     * This catches truncated/corrupted zips and tampered extras
     * before anything is extracted.
     */
    private static void verifyManifestFiles(ZipFile zip,
            JSONObject manifest, String manifestEntry)
            throws Exception {
        JSONArray listed = manifest.optJSONArray("files");
        if (listed == null) return;
        java.util.Set<String> expected = new java.util.HashSet<>();
        for (int i = 0; i < listed.length(); i++) {
            JSONObject o = listed.optJSONObject(i);
            if (o == null) {
                throw new Exception("That zip's manifest file list "
                        + "is damaged — not importing it.");
            }
            String name = o.optString("name");
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) {
                throw new Exception("That zip is incomplete: "
                        + name + " is listed in its manifest but "
                        + "missing from the zip — not importing it.");
            }
            long size = o.optLong("size", -1);
            if (size >= 0 && entry.getSize() >= 0
                    && entry.getSize() != size) {
                throw new Exception("That zip is damaged: " + name
                        + " is " + entry.getSize() + " bytes but "
                        + "its manifest says " + size
                        + " — not importing it.");
            }
            expected.add(name);
        }
        java.util.Enumeration<? extends ZipEntry> entries =
                zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()
                    || manifestEntry.equals(entry.getName())) {
                continue;
            }
            if (!expected.contains(entry.getName())) {
                throw new Exception("That zip contains an entry "
                        + "its manifest does not list ("
                        + entry.getName() + ") — not importing it.");
            }
        }
    }

    /** Capture files referenced by project.json but absent in dir. */
    private static int missingCaptureFiles(JSONObject project,
            File dir) {
        JSONArray captures = project.optJSONArray("captures");
        if (captures == null) return 0;
        java.util.Set<String> seen = new java.util.HashSet<>();
        int missing = 0;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null || c.optBoolean("original_removed")) {
                continue;
            }
            String name = c.optString("file_name").trim();
            if (name.isEmpty()) continue;
            File f = ProjectStore.childFile(dir, name);
            if (seen.add(f.getName()) && !f.isFile()) missing++;
        }
        return missing;
    }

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
                                         long estimatedBytes,
                                         ZipBuilder builder)
            throws Exception {
        long usable = context.getCacheDir().getUsableSpace();
        if (usable > 0 && estimatedBytes > usable) {
            throw new Exception("Not enough free space on this "
                    + "phone to build that zip (about "
                    + Native.formatBytes(estimatedBytes)
                    + " needed). Free up space, or export projects "
                    + "one at a time.");
        }
        File temp = new File(context.getCacheDir(),
                "export-" + System.nanoTime() + ".zip");
        try {
            try (ZipOutputStream zip = new ZipOutputStream(
                    new FileOutputStream(temp))) {
                builder.build(zip);
            }
            checkCancelled();
            // Reopen before touching the target: a zip that does
            // not parse must never replace the user's last good
            // backup at that destination.
            try (ZipFile verify = new ZipFile(temp)) {
                if (!verify.entries().hasMoreElements()) {
                    throw new Exception("The export came out empty "
                            + "— nothing was written.");
                }
            }
            try (InputStream in = new FileInputStream(temp);
                 OutputStream out = context.getContentResolver()
                         .openOutputStream(target, "wt")) {
                if (out == null) {
                    throw new Exception("Could not open that file.");
                }
                byte[] chunk = new byte[65536];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    checkCancelled();
                    out.write(chunk, 0, n);
                }
                out.flush();
            } catch (Cancelled e) {
                // The SAF copy is the one non-atomic step: say so.
                throw new Exception("Cancelled while copying to "
                        + "the file you chose — that file may be "
                        + "incomplete and should not be relied on "
                        + "as a backup.");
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
        List<ExportFile> files = collectExportFiles(dir, "");
        JSONObject manifest = new JSONObject();
        manifest.put("format", "sitecam-project");
        manifest.put("version", 1);
        manifest.put("app_version", Native.version());
        manifest.put("exported_at", System.currentTimeMillis() / 1000);
        manifest.put("project_id", projectId);
        manifest.put("project_name", project.optString("name"));
        manifest.put("files", manifestFiles(files, null, 0));
        manifest.put("file_count", files.size());
        manifest.put("total_bytes", totalSize(files));
        writeZipToTarget(context, target, totalSize(files), zip -> {
            writeEntry(zip, "sitecam-manifest.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            for (ExportFile f : files) {
                writeFileEntry(zip, f);
            }
        });
        ActivityLog.log(context, projectId, "backup",
                "Project exported to a zip (" + files.size() + " files)", "");
        return "Exported " + project.optString("name") + " (" + files.size()
                + " files, " + Native.formatBytes(totalSize(files))
                + ") to the zip you chose.";
    }

    static String backupAll(Context context, Uri target) throws Exception {
        // Check there is something to back up BEFORE touching the
        // target file.
        java.util.List<File> projectDirs = new ArrayList<>();
        File[] dirs = ProjectStore.projectsDir(context).listFiles();
        if (dirs != null) {
            java.util.Arrays.sort(dirs,
                    java.util.Comparator.comparing(File::getName));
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
        List<ExportFile> files = new ArrayList<>();
        for (File d : projectDirs) {
            files.addAll(collectExportFiles(d,
                    "projects/" + d.getName() + "/"));
        }
        for (String name : new String[]{"crew.json",
                "form_templates.json"}) {
            File f = new File(context.getFilesDir(), name);
            if (f.isFile()) files.add(new ExportFile(name, f));
        }
        BrandingSettings branding = BrandingSettings.load(context);
        JSONObject brandingJson = new JSONObject();
        brandingJson.put("company_name", branding.companyName);
        brandingJson.put("header_colour", branding.headerColour);
        byte[] brandingBytes = brandingJson.toString(2)
                .getBytes(StandardCharsets.UTF_8);
        File logo = BrandingSettings.logoFile(context);
        boolean hasLogo = logo.isFile();
        if (hasLogo) {
            files.add(new ExportFile("branding/company_logo.png", logo));
        }
        JSONObject manifest = new JSONObject();
        manifest.put("format", "sitecam-backup");
        manifest.put("version", 1);
        manifest.put("app_version", Native.version());
        manifest.put("exported_at", System.currentTimeMillis() / 1000);
        manifest.put("project_count", projectDirs.size());
        manifest.put("files", manifestFiles(files,
                "branding/branding.json", brandingBytes.length));
        manifest.put("file_count", files.size() + 1);
        manifest.put("total_bytes",
                totalSize(files) + brandingBytes.length);
        manifest.put("note", "Server credentials are not included "
                + "(device-bound encryption); re-enter them after "
                + "restoring on a new phone.");
        writeZipToTarget(context, target,
                totalSize(files) + brandingBytes.length, zip -> {
            writeEntry(zip, "sitecam-backup.json",
                    manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            for (ExportFile f : files) {
                writeFileEntry(zip, f);
            }
            writeEntry(zip, "branding/branding.json", brandingBytes);
        });
        return "Backed up " + projectDirs.size() + " project(s), "
                + (files.size() + 1) + " files ("
                + Native.formatBytes(totalSize(files)
                        + brandingBytes.length)
                + "). Server credentials are not in "
                + "the backup (device-bound encryption) — re-enter "
                + "them after restoring on a new phone.";
    }

    private static void writeEntry(ZipOutputStream zip, String name,
                                   byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static void writeFileEntry(ZipOutputStream zip,
                                       ExportFile export)
            throws Exception {
        checkCancelled();
        long modifiedBefore = export.file.lastModified();
        zip.putNextEntry(new ZipEntry(export.entry));
        long written = 0;
        try (FileInputStream in = new FileInputStream(export.file)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) {
                checkCancelled();
                zip.write(chunk, 0, n);
                written += n;
            }
        }
        zip.closeEntry();
        if (written != export.size
                || export.file.lastModified() != modifiedBefore) {
            // Changed under us (capture/sync running): the zip
            // would pair a new project.json with old media or
            // vice versa. Fail before the target is touched.
            throw new Exception(export.file.getName()
                    + " changed while exporting — try again when "
                    + "no capture or sync is running.");
        }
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
                checkCancelled();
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
                checkCancelled();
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
            verifyManifestFiles(zip, manifest,
                    "sitecam-manifest.json");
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
            ActivityLog.append(context, project, "backup",
                    collision ? "Imported from a project zip (as a copy; "
                                    + "the original was already here)"
                              : "Imported from a project zip", "");
            // Extract to staging and write project.json INTO
            // staging: the rename is then the single commit
            // point. Previously the rename happened first and a
            // failed save afterwards left an orphan folder of
            // media with no project.json.
            File staging = new File(ProjectStore.projectsDir(context),
                    ".import-" + System.nanoTime());
            int missing;
            try {
                staging.mkdirs();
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
                missing = missingCaptureFiles(project, staging);
                ProjectStore.writeText(
                        new File(staging, "project.json"),
                        project.toString(2));
                checkCancelled();
                // Commit is not interruptible from here.
                Thread.interrupted();
                File dir = ProjectStore.projectDir(context, id);
                // projectDir() mkdirs; an empty dir it just made
                // would block the rename on some filesystems.
                if (dir.isDirectory() && dir.list() != null
                        && dir.list().length == 0) {
                    dir.delete();
                }
                if (!staging.renameTo(dir)) {
                    throw new Exception("Could not finish the import "
                            + "(storage error). Nothing was imported.");
                }
            } catch (Exception e) {
                deleteRecursively(staging);
                throw e;
            }
            try {
                CrewStore.mergeWithProject(context, project);
            } catch (Exception ignored) {
                // Project is safely in; crew snapshot merge is
                // best-effort and re-runs on the next save.
            }
            return "Imported " + project.optString("name")
                    + (collision
                            ? " as a copy (a project with the same id "
                                    + "was already here; nothing was "
                                    + "overwritten)."
                            : ".")
                    + (missing > 0
                            ? " Warning: " + missing + " capture "
                                    + "file(s) listed in the project "
                                    + "were not in the zip."
                            : "");
        } finally {
            staged.delete();
        }
    }

    /** A crew/templates/logo file staged for the commit phase. */
    private static final class SideFile {
        File target;
        File staged;
        File backup;      // copy of the previous target, if any
        boolean existed;
        boolean applied;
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
            verifyManifestFiles(zip, manifest, "sitecam-backup.json");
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
            // Pre-parse and validate EVERY project before anything
            // is extracted or renamed. Previously projects were
            // renamed into place one by one, so a corrupt second
            // project left a half-finished restore behind while
            // the message said it had failed.
            java.util.Map<String, JSONObject> parsed =
                    new java.util.HashMap<>();
            for (java.util.Map.Entry<String, String> mapping
                    : idMap.entrySet()) {
                byte[] bytes = readEntry(zip,
                        "projects/" + mapping.getKey()
                                + "/project.json");
                if (bytes == null) {
                    throw new Exception("Backup is missing "
                            + "project.json for a project — "
                            + "nothing was restored.");
                }
                JSONObject project;
                try {
                    project = new JSONObject(new String(bytes,
                            StandardCharsets.UTF_8));
                } catch (Exception e) {
                    throw new Exception("A project.json in that "
                            + "backup is damaged — nothing was "
                            + "restored.");
                }
                if (!mapping.getKey().equals(project.optString("id"))
                        || project.optString("name").isEmpty()) {
                    throw new Exception("A project in that backup "
                            + "has a mismatched id or no name — "
                            + "nothing was restored.");
                }
                project.put("id", mapping.getValue());
                ActivityLog.append(context, project, "backup",
                        "Restored from a SiteCam backup"
                                + (mapping.getKey()
                                        .equals(mapping.getValue())
                                        ? "" : " (as a copy)"), "");
                parsed.put(mapping.getKey(), project);
            }
            // Pre-validate side files (crew/templates/branding)
            // the same way, and stage the ones that will apply.
            // They only ever fill gaps — a restore never clobbers
            // current crew/templates/logo/branding.
            long budget = extractBudget(context);
            java.util.List<SideFile> sideFiles = new ArrayList<>();
            JSONObject restoredBranding = null;
            BrandingSettings brandingBefore = null;
            try {
                for (String name : new String[]{"crew.json",
                        "form_templates.json"}) {
                    ZipEntry entry = zip.getEntry(name);
                    if (entry == null) continue;
                    byte[] bytes = readEntry(zip, name);
                    try {
                        if ("crew.json".equals(name)) {
                            new JSONObject(new String(bytes,
                                    StandardCharsets.UTF_8));
                        } else {
                            new JSONArray(new String(bytes,
                                    StandardCharsets.UTF_8));
                        }
                    } catch (Exception e) {
                        throw new Exception("The " + name + " in "
                                + "that backup is damaged — nothing "
                                + "was restored.");
                    }
                    File target = new File(context.getFilesDir(), name);
                    boolean replaceable = !target.exists()
                            || ("crew.json".equals(name)
                                    && onlyDefaultCrew(context));
                    if (replaceable) {
                        SideFile side = new SideFile();
                        side.target = target;
                        side.existed = target.exists();
                        side.staged = new File(context.getFilesDir(),
                                ".restore-side-" + System.nanoTime()
                                        + "-" + name);
                        budget -= extractEntry(zip, entry,
                                context.getFilesDir(),
                                side.staged.getName(), budget);
                        sideFiles.add(side);
                    }
                }
                ZipEntry logoEntry =
                        zip.getEntry("branding/company_logo.png");
                if (logoEntry != null) {
                    File logo = BrandingSettings.logoFile(context);
                    if (!logo.exists()) {
                        SideFile side = new SideFile();
                        side.target = logo;
                        side.existed = false;
                        File parent = logo.getParentFile();
                        if (parent != null) parent.mkdirs();
                        side.staged = new File(parent,
                                ".restore-side-" + System.nanoTime()
                                        + "-logo");
                        budget -= extractEntry(zip, logoEntry, parent,
                                side.staged.getName(), budget);
                        sideFiles.add(side);
                    }
                }
                if (zip.getEntry("branding/branding.json") != null) {
                    BrandingSettings current =
                            BrandingSettings.load(context);
                    if (current.companyName.trim().isEmpty()) {
                        byte[] bytes = readEntry(zip,
                                "branding/branding.json");
                        if (bytes != null) {
                            try {
                                restoredBranding = new JSONObject(
                                        new String(bytes,
                                                StandardCharsets.UTF_8));
                                brandingBefore = current;
                            } catch (Exception e) {
                                throw new Exception("The branding "
                                        + "in that backup is damaged "
                                        + "— nothing was restored.");
                            }
                        }
                    }
                }
            } catch (Exception e) {
                for (SideFile side : sideFiles) {
                    if (side.staged != null) side.staged.delete();
                }
                throw e;
            }

            java.util.Map<String, File> stagingDirs =
                    new java.util.HashMap<>();
            for (String newId : idMap.values()) {
                stagingDirs.put(newId, new File(
                        ProjectStore.projectsDir(context),
                        ".restore-" + newId + "-" + System.nanoTime()));
            }
            int missingTotal = 0;
            java.util.List<File> committed = new ArrayList<>();
            boolean brandingApplied = false;
            try {
                java.util.Enumeration<? extends ZipEntry> entries =
                        zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory()) continue;
                    String name = entry.getName();
                    if (!name.startsWith("projects/")) continue;
                    String[] parts = name.split("/", 3);
                    if (parts.length < 3) continue;
                    String newId = idMap.get(parts[1]);
                    if (newId == null
                            || "project.json".equals(parts[2])) {
                        continue;
                    }
                    budget -= extractEntry(zip, entry,
                            stagingDirs.get(newId), parts[2], budget);
                }
                for (java.util.Map.Entry<String, String> mapping
                        : idMap.entrySet()) {
                    File stagingDir = stagingDirs.get(mapping.getValue());
                    stagingDir.mkdirs();
                    JSONObject project = parsed.get(mapping.getKey());
                    missingTotal += missingCaptureFiles(project,
                            stagingDir);
                    ProjectStore.writeText(
                            new File(stagingDir, "project.json"),
                            project.toString(2));
                }
                checkCancelled();
                // ---- commit point: not interruptible, and any
                // failure rolls back everything already applied.
                Thread.interrupted();
                for (java.util.Map.Entry<String, String> mapping
                        : idMap.entrySet()) {
                    File stagingDir = stagingDirs.get(mapping.getValue());
                    File dir = ProjectStore.projectDir(context,
                            mapping.getValue());
                    if (dir.isDirectory() && dir.list() != null
                            && dir.list().length == 0) {
                        dir.delete();
                    }
                    if (!stagingDir.renameTo(dir)) {
                        throw new Exception("Could not finish "
                                + "restoring a project (storage "
                                + "error) — the restore was rolled "
                                + "back, nothing was changed.");
                    }
                    committed.add(dir);
                }
                for (SideFile side : sideFiles) {
                    if (side.existed) {
                        side.backup = new File(
                                side.target.getParentFile(),
                                ".restore-backup-"
                                        + System.nanoTime() + "-"
                                        + side.target.getName());
                        java.nio.file.Files.copy(
                                side.target.toPath(),
                                side.backup.toPath());
                    }
                    ProjectStore.moveReplacing(side.staged,
                            side.target);
                    side.applied = true;
                }
                if (restoredBranding != null
                        && brandingBefore != null) {
                    BrandingSettings applied =
                            BrandingSettings.load(context);
                    applied.companyName = restoredBranding
                            .optString("company_name");
                    String colour = BrandingSettings.validColour(
                            restoredBranding
                                    .optString("header_colour"));
                    if (colour != null) applied.headerColour = colour;
                    applied.save(context);
                    brandingApplied = true;
                }
            } catch (Exception e) {
                // Roll back: restored projects are new folders
                // (copies or previously-absent ids), so deleting
                // them cannot touch pre-existing data. Side files
                // go back to their backed-up contents.
                for (File dir : committed) deleteRecursively(dir);
                for (File stagingDir : stagingDirs.values()) {
                    deleteRecursively(stagingDir);
                }
                for (SideFile side : sideFiles) {
                    try {
                        if (side.applied) {
                            if (side.backup != null
                                    && side.backup.exists()) {
                                ProjectStore.moveReplacing(
                                        side.backup, side.target);
                            } else if (!side.existed) {
                                side.target.delete();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    if (side.staged != null) side.staged.delete();
                    if (side.backup != null) side.backup.delete();
                }
                if (brandingApplied && brandingBefore != null) {
                    try {
                        brandingBefore.save(context);
                    } catch (Exception ignored) {
                    }
                }
                throw e;
            }
            for (SideFile side : sideFiles) {
                if (side.backup != null) side.backup.delete();
            }
            for (JSONObject project : parsed.values()) {
                try {
                    CrewStore.mergeWithProject(context, project);
                } catch (Exception ignored) {
                    // Best-effort; re-runs on next save.
                }
            }
            return "Restored " + committed.size() + " project(s) from the "
                    + "backup. Projects already on this phone were "
                    + "kept; restored copies sit beside them."
                    + (missingTotal > 0
                            ? " Warning: " + missingTotal
                                    + " capture file(s) listed in "
                                    + "the backup were not in the zip."
                            : "")
                    + " Re-enter your server credentials in Server "
                    + "settings — they are never in a backup.";
        } finally {
            staged.delete();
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
                checkCancelled();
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
            int listed = 0;
            int problems = 0;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null) continue;
                String status = e.optString("status");
                if ("mismatch".equals(status) || "missing".equals(status)) {
                    problems++;
                    if (listed >= 100) continue;
                    listed++;
                    out.append("\n⚠ ").append(e.optString("file_name"))
                            .append(": ").append(
                                    "mismatch".equals(status)
                                            ? "contents differ from the "
                                                    + "capture-time hash"
                                            : "file missing on this phone");
                }
            }
            if (problems > listed) {
                out.append("\n… and ").append(problems - listed)
                        .append(" more problem file(s) not listed.");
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
        int unsavedDeletions = 0;
        java.util.Set<String> verifiedDone =
                UploadQueue.verifiedDoneFiles(context, projectId, dir);
        try {
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                checkCancelled();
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
                    // Persist progress as we go: if the process
                    // dies mid-batch, project.json must already
                    // know these originals are gone, or integrity
                    // checks report them as missing/damaged.
                    if (++unsavedDeletions >= 25) {
                        ProjectStore.saveRaw(context, project);
                        unsavedDeletions = 0;
                    }
                }
            }
        }
        } catch (Exception e) {
            if (unsavedDeletions > 0) {
                try {
                    ProjectStore.saveRaw(context, project);
                } catch (Exception ignored) {
                }
            }
            if (e instanceof Cancelled && deleted > 0) {
                throw new Exception("Cancelled after deleting "
                        + deleted + " original(s) — progress was "
                        + "saved, so the project stays consistent.");
            }
            throw e;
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
    /** path|size|mtime -> sha256, so re-opening Data & storage
     *  does not re-hash every uploaded video. Keyed on size and
     *  mtime, so a changed file always re-hashes. */
    private static final java.util.Map<String, String> HASH_CACHE =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, String>(
                            128, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                java.util.Map.Entry<String, String> e) {
                            return size() > 512;
                        }
                    });

    private static boolean hashMatches(JSONObject capture, File file) {
        String recorded = capture.optString("sha256").trim();
        if (recorded.isEmpty()) return false;
        try {
            String key = file.getAbsolutePath() + "|" + file.length()
                    + "|" + file.lastModified();
            String actual = HASH_CACHE.get(key);
            if (actual == null) {
                actual = sha256File(file);
                HASH_CACHE.put(key, actual);
            }
            return recorded.equalsIgnoreCase(actual);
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
