package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.List;

/**
 * Data & storage (0.5.0): export/import project zips, backup and
 * restore everything, integrity check, per-project storage usage
 * and deleting local originals after confirmed upload. Files move
 * through the Storage Access Framework — no storage permission.
 * When opened for one project, that project's actions come first.
 */
public class DataActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";

    private static final int REQ_EXPORT_PROJECT = 1;
    private static final int REQ_IMPORT_PROJECT = 2;
    private static final int REQ_BACKUP = 3;
    private static final int REQ_RESTORE = 4;
    private static final int REQ_EXPORT_ALL_CSV = 5;
    private static final int REQ_EXPORT_ALL_CAPTURES_CSV = 6;
    private static final int REQ_EXPORT_ALL_JSON = 7;

    private String projectId;
    private LinearLayout root;
    private boolean busy;
    private int showGeneration;
    private Thread workThread;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    private void show() {
        root.removeAllViews();
        Ui.screenHeader(this, root, "Data & storage", v -> finish());
        boolean admin = CrewStore.isAdmin(this);
        boolean canWrite = CrewStore.canWrite(this);
        if (!canWrite) {
            root.addView(Ui.text(this,
                    "Viewer profile: storage is read-only. Export, "
                            + "import, backup and restore need a crew "
                            + "or admin profile.",
                    14, Ui.MUTED));
        }
        if (projectId != null) {
            JSONObject project = ProjectStore.load(this, projectId);
            if (project != null) {
                root.addView(Ui.text(this, project.optString("name"),
                        19, Ui.ACCENT));
                root.addView(Ui.text(this,
                        Native.formatBytes(ProjectStore.projectBytes(
                                this, projectId))
                                + " on this phone · "
                                + SyncEngine.statusText(this, projectId),
                        14, Ui.MUTED));
                if (canWrite) root.addView(Ui.button(this,
                        "Export this project (.zip)",
                        v -> createDocument(REQ_EXPORT_PROJECT,
                                exportFileName(project
                                        .optString("name")))));
                if (canWrite) root.addView(Ui.button(this,
                        "🧮 Share captures CSV (spreadsheet)",
                        v -> Integrations.shareCapturesCsv(
                                this, projectId)));
                if (canWrite) root.addView(Ui.button(this,
                        "🗂 Share project JSON (other tools)",
                        v -> Integrations.shareProjectJson(
                                this, projectId)));
                root.addView(Ui.button(this,
                        "✨ Project summary",
                        v -> {
                            String text = Integrations.summaryText(
                                    this, project);
                            new AlertDialog.Builder(this)
                                    .setTitle("Project summary")
                                    .setMessage(text.isEmpty()
                                            ? "Could not generate "
                                                    + "the summary."
                                            : text)
                                    .setPositiveButton("Share summary",
                                            (d, w) -> Integrations
                                                    .shareSummaryText(
                                                            this,
                                                            projectId))
                                    .setNegativeButton("Close", null)
                                    .show();
                        }));
                root.addView(Ui.button(this,
                        "📅 Add deadline to my calendar",
                        v -> Integrations.addDeadlineToCalendar(
                                this, projectId)));
                if (canWrite) root.addView(Ui.button(this,
                        "📅 Share deadline (.ics calendar file)",
                        v -> Integrations.shareDeadlineIcs(
                                this, projectId)));
                if (canWrite) root.addView(Ui.button(this,
                        "✓ Check captures are undamaged",
                        v -> runAsync("Checking…", () ->
                                BackupManager.integrityCheck(
                                        this, projectId))));
                if (canWrite) root.addView(Ui.button(this,
                        "Re-download deleted originals from my server",
                        v -> runAsync("Downloading…", () -> {
                            SyncEngine.Result result =
                                    SyncEngine.restoreOriginals(
                                            this, projectId);
                            return result.message;
                        })));
                if (admin) {
                    root.addView(Ui.destructiveButton(this,
                            "Delete local originals already uploaded…",
                            v -> confirmDeleteOriginals(projectId,
                                    project.optString("name"))));
                }
            }
        }
        root.addView(Ui.sectionTitle(this, "All projects"));
        if (admin) {
            root.addView(Ui.button(this, "Import a project (.zip)",
                    v -> openDocument(REQ_IMPORT_PROJECT)));
            root.addView(Ui.button(this, "Back up everything (.zip)",
                    v -> createDocument(REQ_BACKUP,
                            "sitecam-backup.zip")));
            root.addView(Ui.button(this, "Restore a backup (.zip)",
                    v -> openDocument(REQ_RESTORE)));
            root.addView(Ui.button(this,
                    "🧮 Export all projects CSV (spreadsheet)",
                    v -> createDocument(REQ_EXPORT_ALL_CSV,
                            "sitecam-projects.csv", "text/csv")));
            root.addView(Ui.button(this,
                    "🧮 Export all captures CSV (every project)",
                    v -> createDocument(REQ_EXPORT_ALL_CAPTURES_CSV,
                            "sitecam-all-captures.csv", "text/csv")));
            root.addView(Ui.button(this,
                    "🗂 Export all projects JSON (other tools)",
                    v -> createDocument(REQ_EXPORT_ALL_JSON,
                            "sitecam-all-projects.json",
                            "application/json")));
        } else if (canWrite) {
            root.addView(Ui.text(this,
                    "Import, full backup and restore need an admin "
                            + "profile.",
                    14, Ui.MUTED));
        }
        root.addView(Ui.text(this,
                "Backups contain projects, captures, crew profiles, "
                        + "form templates and your logo. Server "
                        + "credentials are never in a backup — they are "
                        + "encrypted with a key bound to this phone, so "
                        + "re-enter them after restoring elsewhere. "
                        + "Importing never overwrites: a project that "
                        + "is already here imports as a copy.",
                14, Ui.MUTED));

        root.addView(Ui.sectionTitle(this, "Storage by project"));
        final int generation = ++showGeneration;
        final android.widget.TextView loading =
                Ui.text(this, "Measuring…", 15, Ui.MUTED);
        root.addView(loading);
        new Thread(() -> {
            List<BackupManager.StorageInfo> storage =
                    BackupManager.storageByProject(
                            getApplicationContext());
            runOnUiThread(() -> {
                if (generation != showGeneration || isFinishing()
                        || isDestroyed()) {
                    return;
                }
                root.removeView(loading);
                showStorage(storage, admin);
            });
        }).start();
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private void showStorage(List<BackupManager.StorageInfo> storage,
                             boolean admin) {
        // Insert before the Back button.
        int insertAt = Math.max(0, root.getChildCount() - 1);
        if (storage.isEmpty()) {
            root.addView(Ui.text(this, "No projects yet.", 15,
                    Ui.MUTED), insertAt++);
        }
        long total = 0;
        for (BackupManager.StorageInfo info : storage) {
            total += info.bytes;
            String line = info.name + " · " + Native.formatBytes(info.bytes)
                    + " · " + info.captures + " capture(s)";
            if (info.deletableOriginals > 0) {
                line += "\n" + info.deletableOriginals
                        + " uploaded original(s) could free "
                        + Native.formatBytes(info.deletableBytes);
            }
            root.addView(Ui.text(this, line, 15, Ui.TEXT), insertAt++);
            if (admin && info.deletableOriginals > 0) {
                String id = info.projectId;
                String name = info.name;
                root.addView(Ui.button(this,
                        "Delete uploaded originals in " + name + "…",
                        v -> confirmDeleteOriginals(id, name)),
                        insertAt++);
            }
        }
        if (!storage.isEmpty()) {
            root.addView(Ui.text(this,
                    "Total: " + Native.formatBytes(total), 15,
                    Ui.ACCENT), insertAt);
        }
    }

    private void confirmDeleteOriginals(String id, String name) {
        new AlertDialog.Builder(this)
                .setTitle("Delete local originals in " + name + "?")
                .setMessage("Only captures whose upload to your server "
                        + "is confirmed done are touched. The original "
                        + "file is deleted from this phone; metadata, "
                        + "sidecars and a thumbnail/stamped copy stay, "
                        + "and the original remains on your server — "
                        + "the button below can re-download it. If "
                        + "your server copy "
                        + "is your only copy, make sure it is backed "
                        + "up before doing this.")
                .setPositiveButton("Delete originals", (d, w) -> {
                    if (!CrewStore.isAdmin(this)) {
                        Toast.makeText(this,
                                "Only an admin can delete originals.",
                                Toast.LENGTH_LONG).show();
                        show();
                        return;
                    }
                    runAsync("Deleting…", () ->
                            BackupManager.deleteUploadedOriginals(
                                    this, id));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** SAF title for a project zip: sanitised and length-capped
     *  (a very long project name made some file pickers reject
     *  the suggested name outright). */
    private static String exportFileName(String projectName) {
        String stem = projectName == null ? ""
                : projectName.replaceAll("[^A-Za-z0-9._-]", "-")
                        .replaceAll("^-+|-+$", "");
        if (stem.isEmpty() || stem.replace(".", "").isEmpty()) {
            stem = "project";
        }
        if (stem.length() > 60) stem = stem.substring(0, 60);
        return "sitecam-" + stem + ".zip";
    }

    private interface Work {
        String run() throws Exception;
    }

    private void runAsync(String busyText, Work work) {
        if (busy) {
            Toast.makeText(this, "Another data operation is still "
                    + "running.", Toast.LENGTH_LONG).show();
            return;
        }
        busy = true;
        // A spinner that stays until the result dialog, not a
        // toast that vanishes mid-backup. Back cancels: the
        // worker thread is interrupted and BackupManager /
        // Integrations check that at every chunk boundary
        // (restore's commit phase deliberately ignores it, so a
        // cancel can never half-apply a restore).
        android.app.AlertDialog progress = Ui.progressDialog(this,
                busyText, "Working… please keep SiteCam open. "
                        + "Press Back to cancel.");
        progress.setCancelable(true);
        progress.setCanceledOnTouchOutside(false);
        progress.setOnCancelListener(d -> {
            Thread t = workThread;
            if (t != null) t.interrupt();
            Toast.makeText(this, "Cancelling…",
                    Toast.LENGTH_SHORT).show();
        });
        workThread = new Thread(() -> {
            String message;
            try {
                message = work.run();
            } catch (Exception e) {
                message = "Failed: " + (e.getMessage() == null
                        ? e.getClass().getSimpleName()
                        : e.getMessage());
            }
            String result = message;
            runOnUiThread(() -> {
                busy = false;
                workThread = null;
                progress.setOnCancelListener(null);
                progress.dismiss();
                if (isFinishing() || isDestroyed()) return;
                new AlertDialog.Builder(this)
                        .setMessage(result)
                        .setPositiveButton("OK", null)
                        .show();
                show();
            });
        });
        workThread.start();
    }

    private void createDocument(int request, String fileName) {
        createDocument(request, fileName, "application/zip");
    }

    private void createDocument(int request, String fileName,
                                String mimeType) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        try {
            AppLock.beginExternalActivity();

            startActivityForResult(intent, request);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker app found. Install a "
                    + "files app, then try again.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void openDocument(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        try {
            AppLock.beginExternalActivity();

            startActivityForResult(intent, request);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker app found. Install a "
                    + "files app, then try again.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        // Re-check the role at action time: the profile may have
        // changed while the file picker was open.
        boolean admin = CrewStore.isAdmin(this);
        boolean canWrite = CrewStore.canWrite(this);
        if ((requestCode == REQ_IMPORT_PROJECT
                || requestCode == REQ_BACKUP
                || requestCode == REQ_RESTORE
                || requestCode == REQ_EXPORT_ALL_CSV
                || requestCode == REQ_EXPORT_ALL_CAPTURES_CSV
                || requestCode == REQ_EXPORT_ALL_JSON) && !admin) {
            Toast.makeText(this, "That needs an admin profile.",
                    Toast.LENGTH_LONG).show();
            show();
            return;
        }
        if (requestCode == REQ_EXPORT_PROJECT
                && (!canWrite || projectId == null)) {
            Toast.makeText(this, "Export needs a crew or admin "
                    + "profile.", Toast.LENGTH_LONG).show();
            show();
            return;
        }
        switch (requestCode) {
            case REQ_EXPORT_PROJECT:
                runAsync("Exporting…", () ->
                        BackupManager.exportProject(this, projectId, uri));
                break;
            case REQ_IMPORT_PROJECT:
                runAsync("Importing…", () ->
                        BackupManager.importProject(this, uri));
                break;
            case REQ_BACKUP:
                runAsync("Backing up…", () ->
                        BackupManager.backupAll(this, uri));
                break;
            case REQ_RESTORE:
                runAsync("Restoring…", () ->
                        BackupManager.restoreBackup(this, uri));
                break;
            case REQ_EXPORT_ALL_CSV:
                runAsync("Exporting…", () -> {
                    String csv = Native.projectsCsv(
                            ProjectStore.allProjectsJson(this),
                            System.currentTimeMillis() / 1000);
                    try (java.io.OutputStream out = getContentResolver()
                            .openOutputStream(uri, "wt")) {
                        if (out == null) {
                            throw new Exception(
                                    "Could not open that file.");
                        }
                        out.write(csv.getBytes(
                                java.nio.charset.StandardCharsets.UTF_8));
                    }
                    return "All-projects CSV exported.";
                });
                break;
            case REQ_EXPORT_ALL_CAPTURES_CSV:
                runAsync("Exporting…", () -> {
                    try (java.io.OutputStream out = getContentResolver()
                            .openOutputStream(uri, "wt")) {
                        if (out == null) {
                            throw new Exception(
                                    "Could not open that file.");
                        }
                        int rows = Integrations
                                .writeAllCapturesCsv(this, out);
                        return "All-captures CSV exported (" + rows
                                + " capture row(s) across every "
                                + "project).";
                    }
                });
                break;
            case REQ_EXPORT_ALL_JSON:
                runAsync("Exporting…", () -> {
                    try (java.io.OutputStream out = getContentResolver()
                            .openOutputStream(uri, "wt")) {
                        if (out == null) {
                            throw new Exception(
                                    "Could not open that file.");
                        }
                        int count = Integrations
                                .writeAllProjectsJson(this, out);
                        return "All-projects JSON exported ("
                                + count + " project(s)).";
                    }
                });
                break;
            default:
                break;
        }
    }
}
