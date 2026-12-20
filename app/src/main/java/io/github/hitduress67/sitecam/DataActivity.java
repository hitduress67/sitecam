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

    private String projectId;
    private LinearLayout root;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    private void show() {
        root.removeAllViews();
        root.addView(Ui.text(this, "Data & storage", 26, Ui.TEXT));
        boolean admin = CrewStore.isAdmin(this);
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
                root.addView(Ui.button(this, "Export this project (.zip)",
                        v -> createDocument(REQ_EXPORT_PROJECT,
                                "sitecam-" + project.optString("name")
                                        .replaceAll("[^A-Za-z0-9._-]", "-")
                                        + ".zip")));
                root.addView(Ui.button(this,
                        "✓ Integrity check (re-hash captures)",
                        v -> runAsync("Checking…", () ->
                                BackupManager.integrityCheck(
                                        this, projectId))));
                root.addView(Ui.button(this,
                        "Re-download deleted originals from my server",
                        v -> runAsync("Downloading…", () -> {
                            SyncEngine.Result result =
                                    SyncEngine.restoreOriginals(
                                            this, projectId);
                            return result.message;
                        })));
                if (admin) {
                    root.addView(Ui.button(this,
                            "Delete local originals already uploaded…",
                            v -> confirmDeleteOriginals(projectId,
                                    project.optString("name"))));
                }
            }
        }
        root.addView(Ui.text(this, "All projects", 19, Ui.TEXT));
        root.addView(Ui.button(this, "Import a project (.zip)",
                v -> openDocument(REQ_IMPORT_PROJECT)));
        root.addView(Ui.button(this, "Back up everything (.zip)",
                v -> createDocument(REQ_BACKUP, "sitecam-backup.zip")));
        root.addView(Ui.button(this, "Restore a backup (.zip)",
                v -> openDocument(REQ_RESTORE)));
        root.addView(Ui.text(this,
                "Backups contain projects, captures, crew profiles, "
                        + "form templates and your logo. Server "
                        + "credentials are never in a backup — they are "
                        + "encrypted with a key bound to this phone, so "
                        + "re-enter them after restoring elsewhere. "
                        + "Importing never overwrites: a project that "
                        + "is already here imports as a copy.",
                14, Ui.MUTED));

        root.addView(Ui.text(this, "Storage by project", 19, Ui.TEXT));
        List<BackupManager.StorageInfo> storage =
                BackupManager.storageByProject(this);
        if (storage.isEmpty()) {
            root.addView(Ui.text(this, "No projects yet.", 15, Ui.MUTED));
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
            root.addView(Ui.text(this, line, 15, Ui.TEXT));
            if (admin && info.deletableOriginals > 0) {
                String id = info.projectId;
                String name = info.name;
                root.addView(Ui.button(this,
                        "Delete uploaded originals in " + name + "…",
                        v -> confirmDeleteOriginals(id, name)));
            }
        }
        if (!storage.isEmpty()) {
            root.addView(Ui.text(this,
                    "Total: " + Native.formatBytes(total), 15, Ui.ACCENT));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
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
                .setPositiveButton("Delete originals", (d, w) ->
                        runAsync("Deleting…", () ->
                                BackupManager.deleteUploadedOriginals(
                                        this, id)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private interface Work {
        String run() throws Exception;
    }

    private void runAsync(String busy, Work work) {
        Toast.makeText(this, busy, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String message;
            try {
                message = work.run();
            } catch (Exception e) {
                message = "Failed: " + e.getMessage();
            }
            String result = message;
            runOnUiThread(() -> {
                new AlertDialog.Builder(this)
                        .setMessage(result)
                        .setPositiveButton("OK", null)
                        .show();
                show();
            });
        }).start();
    }

    private void createDocument(int request, String fileName) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        try {
            startActivityForResult(intent, request);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker available.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void openDocument(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        try {
            startActivityForResult(intent, request);
        } catch (Exception e) {
            Toast.makeText(this, "No file picker available.",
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
            default:
                break;
        }
    }
}
