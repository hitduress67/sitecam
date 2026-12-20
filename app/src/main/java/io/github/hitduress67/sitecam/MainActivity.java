package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ArrayAdapter;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * SiteCam — your site, your server.
 * Job-site photo/video documentation that saves straight to the
 * user's own server (WebDAV, S3-compatible or HTTPS PUT) when they
 * configure one. No account, no default cloud, no trackers: the only
 * network traffic is to the endpoint the user sets. Stamp formatting,
 * hashing, SigV4 signing and report generation run in the Rust core
 * via {@link Native}.
 *
 * 0.2.0 "Capture": the stamp is burned into a copy of each photo (the
 * original is untouched), a live GPS fix is requested while the camera
 * runs, captures show as a photo grid with a full-screen pinch-zoom
 * viewer, and note/tags can be edited or a capture deleted afterwards.
 *
 * 0.3.0 "Markup": annotation/measurement (MarkupActivity), voice notes
 * and speech-to-text, before/after pairing + compare, document
 * scanning (rectangular crop + enhance, manual document text — no
 * bundled OCR), barcode/QR codes, and walkthrough sequences.
 *
 * 0.4.0 "Reports": PDF + HTML reports with templates/filters and
 * company branding, form templates with required photos/fields,
 * estimates/invoices with core-computed totals, and signature
 * sign-off.
 *
 * 0.5.0 "Crew": local crew profiles/roles (viewer read-only),
 * comments with @mentions, project feed/activity log, two-way sync
 * with the user's WebDAV/S3 server (last-write-wins, conflict
 * copies preserved), client-update pages and share links on the
 * user's server, local notifications, foreground-service uploads,
 * export/import/backup/restore, integrity check and storage
 * cleanup.
 *
 * 0.6.0 "Find": in-app Camera2 camera (system camera fallback),
 * search, project status/cover/archive, favourites, capture
 * filters/sort, duplicate detection, map + timeline, settings hub,
 * onboarding and app lock (PIN/biometric).
 *
 * 1.0.0 "Site Ready": hardening — pending captures survive process
 * death (persisted + orphan recovery), atomic JSON writes with
 * backup/quarantine, streaming hashes and S3 uploads, markup and
 * invoice drafts, permission-denial paths.
 */
public class MainActivity extends Activity {
    static final String EXTRA_OPEN_PROJECT = "open_project_id";
    static final String EXTRA_OPEN_INVOICES = "open_invoices";
    static final String EXTRA_OPEN_SERVER = "open_server";
    static final String EXTRA_OPEN_BRANDING = "open_branding";

    private static final int REQ_CAMERA = 1;
    private static final int REQ_INAPP_CAMERA = 6;
    private static final int REQ_LOCATION = 2;
    private static final int REQ_VIEWER = 3;
    private static final int REQ_LOGO = 4;
    private static final int REQ_NOTIFICATIONS = 5;
    private static final long GPS_WAIT_MS = 8000;

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private LinearLayout root;
    private String openProjectId;      // null = project list
    private String pendingProjectId;   // capture in flight
    private String pendingPhotoName;
    private boolean pendingIsVideo;
    private boolean pendingIsDocument;
    private long pendingTakenAt;

    // 0.6.0 list/filter state.
    private String projectFilter = "all";
    private JSONObject captureFilter; // null = no filter
    private String captureFilterLabel = "";

    // Live GPS fix state.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Location pendingLiveLocation;
    private boolean liveFixActive;
    private boolean waitingForFix;
    private AlertDialog gpsDialog;
    private Runnable fixTimeout;
    private String waitProjectId;
    private String waitPhotoName;
    private String waitNote;
    private String waitTags;
    private long waitTakenAt;
    private boolean waitIsVideo;

    private final LocationListener liveListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (pendingLiveLocation == null
                    || location.getTime() >= pendingLiveLocation.getTime()) {
                pendingLiveLocation = location;
            }
            if (waitingForFix) completeWaitingFix(location);
        }

        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}

        @SuppressWarnings("deprecation")
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    };

    // ---------- storage (delegates to ProjectStore) ----------

    private JSONObject loadProject(String id) {
        return ProjectStore.load(this, id);
    }

    private void saveProject(JSONObject project) {
        try {
            ProjectStore.save(this, project);
        } catch (Exception e) {
            toast("Could not save: " + e.getMessage());
        }
    }

    private List<JSONObject> listProjects() {
        List<JSONObject> out = new ArrayList<>();
        File[] dirs = ProjectStore.projectsDir(this).listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (d.isDirectory()) {
                    JSONObject p = loadProject(d.getName());
                    if (p != null) out.add(p);
                }
            }
        }
        out.sort((a, b) -> Long.compare(b.optLong("created_at"), a.optLong("created_at")));
        return out;
    }

    // ---------- UI helpers ----------

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, 6, 0, 6);
        return t;
    }

    private Button button(String label, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(dp(48));
        b.setContentDescription(label);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 8, 0, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);
        // Ask for location once (1.0.0): denied means captures stamp
        // date/time only, and re-asking every launch helps nobody.
        // It can be granted later in Android Settings > Apps >
        // SiteCam > Permissions.
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && !getSharedPreferences("app", MODE_PRIVATE)
                        .getBoolean("asked_location", false)) {
            getSharedPreferences("app", MODE_PRIVATE).edit()
                    .putBoolean("asked_location", true).apply();
            requestPermissions(
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
        }
        CrewStore.load(this);
        Notifications.ensureChannels(this);
        if (android.os.Build.VERSION.SDK_INT >= 33
                && !Notifications.permitted(this)
                && !getSharedPreferences("app", MODE_PRIVATE)
                        .getBoolean("asked_notifications", false)) {
            getSharedPreferences("app", MODE_PRIVATE).edit()
                    .putBoolean("asked_notifications", true).apply();
            requestPermissions(new String[]{
                    Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS);
        }
        AppLock.install(getApplication());
        restorePendingCapture();
        showProjects();
        handleOpenIntent(getIntent());
        if (savedInstanceState != null) {
            String restoredProject =
                    savedInstanceState.getString("open_project_id");
            if (restoredProject != null && openProjectId == null
                    && loadProject(restoredProject) != null) {
                showProject(restoredProject);
            }
            // Recreated after process death: a camera result may
            // still be delivered to onActivityResult, and the
            // restored pending fields make that work.
        } else {
            offerPendingRecovery();
        }
        if (!AppSettings.onboardingDone(this)) {
            Onboarding.show(this, () -> {
                if (CrewStore.isAdmin(this)) serverSettingsDialog();
            });
        }
        UploadQueue.setChangeListener(() -> runOnUiThread(() -> {
            if (openProjectId != null && !isFinishing()) showProject(openProjectId);
        }));
        if (ServerSettings.load(this).autoUpload) {
            UploadQueue.process(this, false);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // Rotation is handled via configChanges; this covers process
        // death while the app is backgrounded (1.0.0).
        outState.putString("open_project_id", openProjectId);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode == REQ_LOCATION
                && (grantResults.length == 0
                        || grantResults[0]
                                != PackageManager.PERMISSION_GRANTED)) {
            toast("No location permission — captures will stamp "
                    + "date/time only. You can grant it later in "
                    + "Android Settings > Apps > SiteCam > Permissions.");
        }
        // Notification denial needs no message: uploads still run,
        // there are just no notifications (documented in Settings).
    }

    // ---------- pending capture persistence (1.0.0) ----------

    /**
     * Persist the in-flight capture so process death while the
     * camera (in-app or system) is open does not orphan the file:
     * on recreation the fields are restored before the result is
     * delivered, and on a fresh launch a completed file is offered
     * for recovery instead of being silently stranded.
     */
    private void persistPendingCapture() {
        getSharedPreferences("pending_capture", MODE_PRIVATE).edit()
                .putString("project_id", pendingProjectId)
                .putString("file_name", pendingPhotoName)
                .putBoolean("is_video", pendingIsVideo)
                .putBoolean("is_document", pendingIsDocument)
                .putLong("started_at", System.currentTimeMillis())
                .commit();
    }

    private void clearPendingCapture() {
        pendingProjectId = null;
        pendingPhotoName = null;
        pendingIsDocument = false;
        getSharedPreferences("pending_capture", MODE_PRIVATE)
                .edit().clear().commit();
    }

    private void restorePendingCapture() {
        android.content.SharedPreferences prefs =
                getSharedPreferences("pending_capture", MODE_PRIVATE);
        String projectId = prefs.getString("project_id", null);
        String fileName = prefs.getString("file_name", null);
        if (projectId == null || fileName == null) return;
        pendingProjectId = projectId;
        pendingPhotoName = fileName;
        pendingIsVideo = prefs.getBoolean("is_video", false);
        pendingIsDocument = prefs.getBoolean("is_document", false);
    }

    /** Fresh launch with a stranded completed capture: offer it. */
    private void offerPendingRecovery() {
        if (pendingProjectId == null || pendingPhotoName == null) return;
        String projectId = pendingProjectId;
        String photoName = pendingPhotoName;
        boolean isVideo = pendingIsVideo;
        boolean isDocument = pendingIsDocument;
        File photo = new File(ProjectStore.projectDir(this, projectId),
                photoName);
        JSONObject project = loadProject(projectId);
        boolean alreadySaved = false;
        if (project != null) {
            JSONArray captures = project.optJSONArray("captures");
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null && photoName.equals(
                            c.optString("file_name"))) {
                        alreadySaved = true;
                    }
                }
            }
        }
        if (project == null || alreadySaved || !photo.exists()
                || photo.length() == 0) {
            // Nothing to recover: capture never happened, was
            // cancelled, or was already saved before the app died.
            if (photo.exists() && photo.length() == 0) photo.delete();
            clearPendingCapture();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Recover capture?")
                .setMessage("SiteCam was closed while a "
                        + (isVideo ? "video" : "photo")
                        + " capture was in progress, but the file was "
                        + "saved. Add it to \u201c"
                        + project.optString("name") + "\u201d?")
                .setPositiveButton("Add to project", (d, w) -> {
                    clearPendingCapture();
                    long takenAt = photo.lastModified() / 1000;
                    if (takenAt <= 0) {
                        takenAt = System.currentTimeMillis() / 1000;
                    }
                    if (isDocument) {
                        Intent intent = new Intent(this,
                                DocumentActivity.class);
                        intent.putExtra(DocumentActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(DocumentActivity.EXTRA_FILE_NAME,
                                photoName);
                        intent.putExtra(DocumentActivity.EXTRA_TAKEN_AT,
                                takenAt);
                        startActivityForResult(intent, REQ_VIEWER);
                    } else {
                        promptNoteTags(projectId, photoName, takenAt,
                                isVideo);
                    }
                })
                .setNegativeButton("Discard file", (d, w) -> {
                    photo.delete();
                    clearPendingCapture();
                })
                .setCancelable(false)
                .show();
    }

    @Override
    protected void onDestroy() {
        UploadQueue.setChangeListener(null);
        stopLiveFix();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleOpenIntent(intent);
    }

    /** Deep links from search/timeline/settings (0.6.0). */
    private void handleOpenIntent(Intent intent) {
        if (intent == null) return;
        String projectId = intent.getStringExtra(EXTRA_OPEN_PROJECT);
        if (projectId != null && loadProject(projectId) != null) {
            showProject(projectId);
            if (intent.getBooleanExtra(EXTRA_OPEN_INVOICES, false)) {
                Intent invoices = new Intent(this, InvoicesActivity.class);
                invoices.putExtra(InvoicesActivity.EXTRA_PROJECT_ID, projectId);
                startActivityForResult(invoices, REQ_VIEWER);
            }
            return;
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_SERVER, false)
                && CrewStore.isAdmin(this)) {
            serverSettingsDialog();
        } else if (intent.getBooleanExtra(EXTRA_OPEN_BRANDING, false)
                && CrewStore.isAdmin(this)) {
            brandingDialog();
        }
    }

    @Override
    public void onBackPressed() {
        if (openProjectId != null) {
            showProjects();
        } else {
            super.onBackPressed();
        }
    }

    // ---------- project list ----------

    private void showProjects() {
        openProjectId = null;
        root.removeAllViews();
        root.addView(text("SiteCam", 30, TEXT));
        root.addView(text("Your site, your server.", 16, ACCENT));
        root.addView(text(Native.version() + " · no account, no default cloud", 13, MUTED));
        root.addView(text("You are " + CrewStore.describeCurrent(this)
                + (CrewStore.isViewer(this) ? " · read-only" : ""), 14, ACCENT));

        // Find (0.6.0): search, map, timeline, settings.
        LinearLayout findRow = new LinearLayout(this);
        findRow.setOrientation(LinearLayout.HORIZONTAL);
        Button search = button("🔍 Search", v ->
                startActivityForResult(new Intent(this, SearchActivity.class),
                        REQ_VIEWER));
        search.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button map = button("📍 Map", v ->
                startActivityForResult(new Intent(this, MapActivity.class),
                        REQ_VIEWER));
        map.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button timeline = button("🕘 Timeline", v ->
                startActivityForResult(new Intent(this, TimelineActivity.class),
                        REQ_VIEWER));
        timeline.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        findRow.addView(search);
        findRow.addView(map);
        findRow.addView(timeline);
        root.addView(findRow);
        root.addView(button("⚙ Settings", v ->
                startActivityForResult(new Intent(this, SettingsActivity.class),
                        REQ_VIEWER)));
        root.addView(button("👥 Crew & roles", v -> {
            startActivityForResult(new Intent(this, CrewActivity.class),
                    REQ_VIEWER);
        }));
        if (CrewStore.canWrite(this)) {
            root.addView(button("+ New project", v -> newProjectDialog()));
        }
        if (CrewStore.isAdmin(this)) {
            root.addView(button("⚙ Server settings",
                    v -> serverSettingsDialog()));
        }
        root.addView(text(ServerSettings.load(this).describe(), 13, MUTED));
        if (CrewStore.isAdmin(this)) {
            root.addView(button("🏢 Company branding",
                    v -> brandingDialog()));
        }
        root.addView(text(BrandingSettings.load(this).describe(this), 13, MUTED));
        root.addView(button("⬇ Download shared projects from my server",
                v -> discoverShared()));
        root.addView(button("💾 Data, backup & storage", v -> {
            startActivityForResult(new Intent(this, DataActivity.class),
                    REQ_VIEWER);
        }));
        root.addView(button("⧉ Find duplicate captures", v -> duplicatesDialog(null)));

        // Project status filter (0.6.0). Archived projects are hidden
        // unless the Archived filter is picked.
        root.addView(text("Projects", 19, TEXT));
        final String[] filterValues = {"all", "active", "on_hold",
                "complete", "archived"};
        Spinner filterSpinner = new Spinner(this);
        filterSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"All (except archived)", "Active", "On hold",
                        "Complete", "Archived"}));
        filterSpinner.setContentDescription("Filter projects by status");
        filterSpinner.setMinimumHeight(dp(48));
        for (int i = 0; i < filterValues.length; i++) {
            if (filterValues[i].equals(projectFilter)) {
                filterSpinner.setSelection(i);
            }
        }
        filterSpinner.setOnItemSelectedListener(
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent, View view,
                            int position, long id) {
                        if (!filterValues[position].equals(projectFilter)) {
                            projectFilter = filterValues[position];
                            showProjects();
                        }
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {}
                });
        root.addView(filterSpinner);

        List<JSONObject> projects = listProjects();
        List<JSONObject> shown = new ArrayList<>();
        for (JSONObject project : projects) {
            String status = ProjectStore.statusOf(project);
            if ("all".equals(projectFilter)
                    ? !"archived".equals(status)
                    : projectFilter.equals(status)) {
                shown.add(project);
            }
        }
        if (projects.isEmpty()) {
            root.addView(text("No projects yet. Create one for the job you're on, "
                    + "then capture stamped photos as you work.", 15, MUTED));
        } else if (shown.isEmpty()) {
            root.addView(text("No projects with this status. "
                    + "Pick a different filter above.", 15, MUTED));
        }
        for (JSONObject p : shown) {
            String id = p.optString("id");
            JSONArray captures = p.optJSONArray("captures");
            int captureCount = captures == null ? 0 : captures.length();
            int favourites = 0;
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null && c.optBoolean("favourite")) favourites++;
                }
            }
            String sub = p.optString("client");
            if (!p.optString("address").isEmpty()) {
                sub = sub.isEmpty() ? p.optString("address")
                        : sub + " · " + p.optString("address");
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            ImageView cover = new ImageView(this);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundColor(CARD);
            cover.setContentDescription("Cover photo for "
                    + p.optString("name"));
            cover.setLayoutParams(new LinearLayout.LayoutParams(dp(64), dp(64)));
            JSONObject coverCapture = ProjectStore.coverCapture(p);
            if (coverCapture != null) {
                boolean coverVideo = "video".equals(coverCapture.optString("kind"))
                        || coverCapture.optString("file_name")
                                .toLowerCase().endsWith(".mp4");
                ThumbCache.loadInto(cover,
                        ProjectStore.displayFile(this, id, coverCapture),
                        192, coverVideo);
            }
            row.addView(cover);
            Button open = button(
                    p.optString("name") + "\n"
                            + ProjectStore.statusLabel(ProjectStore.statusOf(p))
                            + " · " + captureCount + " capture(s)"
                            + (favourites > 0 ? " · ★" + favourites : "")
                            + (sub.isEmpty() ? "" : " · " + sub),
                    v -> showProject(id));
            open.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(open);
            root.addView(row);
        }
    }

    /**
     * Duplicate captures by SHA-256 (0.6.0), across all projects or
     * one project. Tapping a copy opens it; deleting stays the
     * normal long-press/admin flow so nothing is removed by accident.
     */
    private void duplicatesDialog(String onlyProjectId) {
        toast("Checking capture hashes…");
        new Thread(() -> {
            String json = Native.duplicatesJson(
                    ProjectStore.allProjectsJson(this));
            runOnUiThread(() -> {
                try {
                    JSONArray groups = new JSONArray(json);
                    List<String> labels = new ArrayList<>();
                    List<String[]> targets = new ArrayList<>();
                    for (int i = 0; i < groups.length(); i++) {
                        JSONObject group = groups.optJSONObject(i);
                        if (group == null) continue;
                        JSONArray copies = group.optJSONArray("captures");
                        if (copies == null) continue;
                        boolean relevant = onlyProjectId == null;
                        for (int j = 0; j < copies.length() && !relevant; j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            relevant = copy != null && onlyProjectId.equals(
                                    copy.optString("project_id"));
                        }
                        if (!relevant) continue;
                        labels.add("⧉ " + copies.length()
                                + " identical captures · hash "
                                + group.optString("sha256").substring(0,
                                        Math.min(12,
                                                group.optString("sha256").length()))
                                + "…");
                        targets.add(null);
                        for (int j = 0; j < copies.length(); j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            if (copy == null) continue;
                            labels.add("   " + copy.optString("file_name")
                                    + " · " + copy.optString("project_name"));
                            targets.add(new String[]{
                                    copy.optString("project_id"),
                                    copy.optString("capture_id")});
                        }
                    }
                    if (labels.isEmpty()) {
                        new AlertDialog.Builder(this)
                                .setTitle("Duplicates")
                                .setMessage("No duplicate captures found. "
                                        + "Every hashed capture is unique.")
                                .setPositiveButton("Done", null)
                                .show();
                        return;
                    }
                    new AlertDialog.Builder(this)
                            .setTitle("Duplicate captures (same SHA-256)")
                            .setItems(labels.toArray(new String[0]),
                                    (dialog, which) -> {
                                        String[] target = targets.get(which);
                                        if (target == null) return;
                                        Intent intent = new Intent(this,
                                                PhotoViewerActivity.class);
                                        intent.putExtra(
                                                PhotoViewerActivity.EXTRA_PROJECT_ID,
                                                target[0]);
                                        intent.putExtra(
                                                PhotoViewerActivity.EXTRA_CAPTURE_ID,
                                                target[1]);
                                        startActivityForResult(intent, REQ_VIEWER);
                                    })
                            .setNegativeButton("Close", null)
                            .show();
                } catch (Exception e) {
                    toast("Could not check duplicates: " + e.getMessage());
                }
            });
        }).start();
    }

    private void newProjectDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText name = new EditText(this);
        name.setHint("Project name (e.g. Kitchen refit)");
        EditText client = new EditText(this);
        client.setHint("Client (optional)");
        EditText address = new EditText(this);
        address.setHint("Site address (optional)");
        form.addView(name);
        form.addView(client);
        form.addView(address);
        new AlertDialog.Builder(this)
                .setTitle("New project")
                .setView(form)
                .setPositiveButton("Create", (d, w) -> {
                    String projectName = name.getText().toString().trim();
                    if (projectName.isEmpty()) {
                        toast("Give the project a name first.");
                        return;
                    }
                    try {
                        JSONObject p = new JSONObject();
                        p.put("id", UUID.randomUUID().toString());
                        p.put("name", projectName);
                        p.put("client", client.getText().toString().trim());
                        p.put("address", address.getText().toString().trim());
                        p.put("created_at", System.currentTimeMillis() / 1000);
                        p.put("captures", new JSONArray());
                        p.put("checklist", new JSONArray());
                        p.put("pairs", new JSONArray());
                        p.put("sequences", new JSONArray());
                        p.put("forms", new JSONArray());
                        p.put("invoices", new JSONArray());
                        p.put("signoffs", new JSONArray());
                        p.put("updated_at", System.currentTimeMillis() / 1000);
                        p.put("crew", new JSONArray());
                        p.put("status", "active");
                        p.put("cover_capture_id", "");
                        p.put("comments", new JSONArray());
                        p.put("activity", new JSONArray());
                        ActivityLog.append(this, p, "project",
                                "Created the project", "");
                        saveProject(p);
                        showProject(p.getString("id"));
                    } catch (Exception e) {
                        toast("Could not create project: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- one project ----------

    private void showProject(String id) {
        JSONObject p = loadProject(id);
        if (p == null) {
            toast("Project not found.");
            showProjects();
            return;
        }
        openProjectId = id;
        root.removeAllViews();
        root.addView(text(p.optString("name"), 26, TEXT));
        String sub = p.optString("client");
        if (!p.optString("address").isEmpty()) {
            sub = sub.isEmpty() ? p.optString("address")
                    : sub + " · " + p.optString("address");
        }
        if (!sub.isEmpty()) root.addView(text(sub, 15, MUTED));
        root.addView(text("You are " + CrewStore.describeCurrent(this)
                + (CrewStore.isViewer(this)
                        ? " · read-only: capture and editing are off" : ""),
                13, ACCENT));
        // Project status + archive (0.6.0).
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView statusLabel = text("Status: "
                + ProjectStore.statusLabel(ProjectStore.statusOf(p)), 15, ACCENT);
        statusLabel.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        statusRow.addView(statusLabel);
        if (CrewStore.canWrite(this)) {
            Button changeStatus = button("Change…",
                    v -> projectStatusDialog(id, p));
            changeStatus.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            statusRow.addView(changeStatus);
        }
        root.addView(statusRow);
        SyncEngine.maybeAutoSync(this, id,
                () -> runOnUiThread(() -> {
                    if (id.equals(openProjectId) && !isFinishing()) {
                        showProject(id);
                    }
                }));

        if (CrewStore.canWrite(this)) {
            root.addView(button("📷 Capture photo",
                    v -> capturePhoto(id, false)));
            root.addView(button("🎥 Record video",
                    v -> capturePhoto(id, true)));
            root.addView(button("📄 Scan document",
                    v -> captureDocument(id)));
        }
        root.addView(button("💬 Feed, comments & activity", v -> {
            Intent intent = new Intent(this, FeedActivity.class);
            intent.putExtra(FeedActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        }));
        LinearLayout findRow = new LinearLayout(this);
        findRow.setOrientation(LinearLayout.HORIZONTAL);
        Button projectMap = button("📍 Map", v -> {
            Intent intent = new Intent(this, MapActivity.class);
            intent.putExtra(MapActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        });
        projectMap.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button projectTimeline = button("🕘 Timeline", v -> {
            Intent intent = new Intent(this, TimelineActivity.class);
            intent.putExtra(TimelineActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        });
        projectTimeline.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button projectDuplicates = button("⧉ Duplicates",
                v -> duplicatesDialog(id));
        projectDuplicates.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        findRow.addView(projectMap);
        findRow.addView(projectTimeline);
        findRow.addView(projectDuplicates);
        root.addView(findRow);
        root.addView(button("📋 Report options (PDF / HTML)…",
                v -> reportOptionsDialog(id)));
        root.addView(button("🔗 Client update & share links…",
                v -> shareDialog(id)));
        root.addView(text(SyncEngine.statusText(this, id), 13, MUTED));
        root.addView(button("⇅ Sync with my server now",
                v -> syncNow(id)));
        root.addView(button("💾 Export, integrity & storage", v -> {
            Intent intent = new Intent(this, DataActivity.class);
            intent.putExtra(DataActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        }));
        root.addView(button("☑ Forms & checklists", v -> {
            Intent intent = new Intent(this, FormsActivity.class);
            intent.putExtra(FormsActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        }));
        root.addView(button("🧾 Estimates & invoices", v -> {
            Intent intent = new Intent(this, InvoicesActivity.class);
            intent.putExtra(InvoicesActivity.EXTRA_PROJECT_ID, id);
            startActivityForResult(intent, REQ_VIEWER);
        }));
        if (CrewStore.canWrite(this)) root.addView(button("✍ Sign-off", v -> {
            Intent intent = new Intent(this, SignatureActivity.class);
            intent.putExtra(SignatureActivity.EXTRA_PROJECT_ID, id);
            intent.putExtra(SignatureActivity.EXTRA_CONTEXT,
                    p.optString("name"));
            startActivityForResult(intent, REQ_VIEWER);
        }));
        int[] counts = UploadQueue.counts(this, id);
        root.addView(text("Uploads: " + counts[2] + " done · " + counts[0]
                + " pending · " + counts[1] + " uploading · " + counts[3] + " failed",
                13, MUTED));
        root.addView(button("⬆ Upload now", v -> uploadNow(id)));
        if (counts[3] > 0) {
            root.addView(button("↻ Retry failed uploads", v -> {
                UploadQueue.retryFailed(this, id);
                UploadQueue.process(this, true);
                toast("Retrying failed uploads…");
            }));
        }
        root.addView(button("← All projects", v -> showProjects()));

        // Checklist
        root.addView(text("Checklist", 19, TEXT));
        JSONArray checklist = p.optJSONArray("checklist");
        if (checklist == null) checklist = new JSONArray();
        for (int i = 0; i < checklist.length(); i++) {
            JSONObject item = checklist.optJSONObject(i);
            if (item == null) continue;
            final int index = i;
            CheckBox box = new CheckBox(this);
            box.setText(item.optString("label"));
            box.setTextColor(TEXT);
            box.setChecked(item.optBoolean("done"));
            box.setEnabled(CrewStore.canWrite(this));
            box.setOnCheckedChangeListener((btn, checked) -> {
                JSONObject fresh = loadProject(id);
                if (fresh == null) return;
                try {
                    JSONObject it = fresh.getJSONArray("checklist").getJSONObject(index);
                    it.put("done", checked);
                    it.put("done_at", checked ? System.currentTimeMillis() / 1000
                            : JSONObject.NULL);
                    it.put("done_by", checked
                            ? CrewStore.currentName(this) : "");
                    ActivityLog.append(this, fresh, "checklist",
                            (checked ? "Ticked off: " : "Unticked: ")
                                    + it.optString("label"), "");
                    saveProject(fresh);
                } catch (Exception e) {
                    toast("Could not update checklist.");
                }
            });
            root.addView(box);
        }
        if (CrewStore.canWrite(this)) root.addView(
                button("+ Add checklist item", v -> {
            EditText input = new EditText(this);
            input.setHint("e.g. Isolate water supply");
            new AlertDialog.Builder(this)
                    .setTitle("Checklist item")
                    .setView(input)
                    .setPositiveButton("Add", (d, w) -> {
                        String label = input.getText().toString().trim();
                        if (label.isEmpty()) return;
                        JSONObject fresh = loadProject(id);
                        if (fresh == null) return;
                        try {
                            JSONArray list = fresh.optJSONArray("checklist");
                            if (list == null) {
                                list = new JSONArray();
                                fresh.put("checklist", list);
                            }
                            JSONObject item = new JSONObject();
                            item.put("id", UUID.randomUUID().toString());
                            item.put("label", label);
                            item.put("done", false);
                            item.put("done_at", JSONObject.NULL);
                            list.put(item);
                            saveProject(fresh);
                            showProject(id);
                        } catch (Exception e) {
                            toast("Could not add item.");
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }));

        addPairSection(id, p);
        addWalkthroughSection(id, p);

        // Captures: photo grid, filtered/sorted by the Rust core (0.6.0).
        root.addView(text("Captures", 19, TEXT));
        JSONArray captures = p.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            root.addView(text("No captures yet. Take the first photo, "
                    + "video or document scan above.", 15, MUTED));
        } else {
            LinearLayout filterRow = new LinearLayout(this);
            filterRow.setOrientation(LinearLayout.HORIZONTAL);
            Button filterButton = button(captureFilter == null
                    ? "⧩ Filter / sort captures…"
                    : "⧩ Filter: " + captureFilterLabel,
                    v -> captureFilterDialog(id));
            filterButton.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
            filterRow.addView(filterButton);
            if (captureFilter != null) {
                Button clear = button("Clear", v -> {
                    captureFilter = null;
                    captureFilterLabel = "";
                    showProject(id);
                });
                clear.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                filterRow.addView(clear);
            }
            root.addView(filterRow);
            List<JSONObject> newestFirst = new ArrayList<>();
            try {
                JSONArray ids = new JSONArray(Native.filterCaptureIdsJson(
                        p.toString(),
                        captureFilter == null ? "{}" : captureFilter.toString()));
                for (int i = 0; i < ids.length(); i++) {
                    JSONObject c = ProjectStore.findCapture(p, ids.optString(i));
                    if (c != null) newestFirst.add(c);
                }
            } catch (Exception e) {
                for (int i = captures.length() - 1; i >= 0; i--) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null) newestFirst.add(c);
                }
            }
            root.addView(text(newestFirst.size() + " of " + captures.length()
                    + " capture(s) · tap to view · long-press for "
                    + "favourite, cover, edit, markup or delete", 13, MUTED));
            if (newestFirst.isEmpty()) {
                root.addView(text("No captures match this filter. "
                        + "Clear it to see everything.", 15, MUTED));
            }
            java.util.Map<String, String> uploadStates =
                    UploadQueue.stateByCapture(this);
            java.util.Map<String, Integer> commentCounts =
                    new java.util.HashMap<>();
            JSONArray projectComments = p.optJSONArray("comments");
            if (projectComments != null) {
                for (int i = 0; i < projectComments.length(); i++) {
                    JSONObject cm = projectComments.optJSONObject(i);
                    if (cm == null) continue;
                    String cid = cm.optString("capture_id");
                    Integer n = commentCounts.get(cid);
                    commentCounts.put(cid, n == null ? 1 : n + 1);
                }
            }
            for (int rowStart = 0; rowStart < newestFirst.size(); rowStart += 3) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int col = 0; col < 3; col++) {
                    int pos = rowStart + col;
                    if (pos < newestFirst.size()) {
                        row.addView(gridCell(id, newestFirst.get(pos), uploadStates,
                                commentCounts));
                    } else {
                        View filler = new View(this);
                        filler.setLayoutParams(new LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                        row.addView(filler);
                    }
                }
                root.addView(row);
            }
        }
    }

    /** Change project status, including archive/unarchive (0.6.0). */
    private void projectStatusDialog(String projectId, JSONObject project) {
        String[] values = {"active", "on_hold", "complete", "archived"};
        String[] labels = {"Active", "On hold", "Complete",
                "Archived (hidden from the project list)"};
        new AlertDialog.Builder(this)
                .setTitle("Project status")
                .setItems(labels, (dialog, which) -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    try {
                        fresh.put("status", values[which]);
                        ActivityLog.append(this, fresh, "project",
                                "Status set to "
                                        + ProjectStore.statusLabel(values[which]),
                                "");
                        saveProject(fresh);
                        toast("Project is now "
                                + ProjectStore.statusLabel(values[which])
                                + ("archived".equals(values[which])
                                        ? ". Find it under the Archived filter."
                                        : "."));
                        if ("archived".equals(values[which])) {
                            showProjects();
                        } else {
                            showProject(projectId);
                        }
                    } catch (Exception e) {
                        toast("Could not change status: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Capture filter/sort dialog; the Rust core applies it (0.6.0). */
    private void captureFilterDialog(String projectId) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));

        form.addView(text("Type", 14, MUTED));
        Spinner typeSpinner = new Spinner(this);
        typeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"All types", "Photos", "Videos", "Documents"}));
        typeSpinner.setMinimumHeight(dp(48));
        form.addView(typeSpinner);

        form.addView(text("Date", 14, MUTED));
        Spinner dateSpinner = new Spinner(this);
        dateSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"All dates", "Today", "Last 7 days",
                        "Last 30 days"}));
        dateSpinner.setMinimumHeight(dp(48));
        form.addView(dateSpinner);

        EditText tag = new EditText(this);
        tag.setHint("Tag (exact, e.g. before)");
        tag.setMinHeight(dp(48));
        form.addView(tag);
        EditText author = new EditText(this);
        author.setHint("Author name contains…");
        author.setMinHeight(dp(48));
        form.addView(author);

        CheckBox favourites = new CheckBox(this);
        favourites.setText("Favourites only ★");
        favourites.setTextColor(TEXT);
        favourites.setMinHeight(dp(48));
        form.addView(favourites);

        form.addView(text("Sort", 14, MUTED));
        Spinner sortSpinner = new Spinner(this);
        sortSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Newest first", "Oldest first",
                        "Favourites first"}));
        sortSpinner.setMinimumHeight(dp(48));
        form.addView(sortSpinner);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AlertDialog.Builder(this)
                .setTitle("Filter / sort captures")
                .setView(scroll)
                .setPositiveButton("Apply", (dialog, which) -> {
                    try {
                        JSONObject filter = new JSONObject();
                        String[] kinds = {"", "photo", "video", "document"};
                        String kind = kinds[typeSpinner.getSelectedItemPosition()];
                        if (!kind.isEmpty()) filter.put("kind", kind);
                        long now = System.currentTimeMillis() / 1000;
                        int dateChoice = dateSpinner.getSelectedItemPosition();
                        if (dateChoice == 1) {
                            java.util.Calendar cal =
                                    java.util.Calendar.getInstance();
                            cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                            cal.set(java.util.Calendar.MINUTE, 0);
                            cal.set(java.util.Calendar.SECOND, 0);
                            filter.put("from_at", cal.getTimeInMillis() / 1000);
                        } else if (dateChoice == 2) {
                            filter.put("from_at", now - 7L * 86_400L);
                        } else if (dateChoice == 3) {
                            filter.put("from_at", now - 30L * 86_400L);
                        }
                        if (!tag.getText().toString().trim().isEmpty()) {
                            filter.put("tag", tag.getText().toString().trim());
                        }
                        if (!author.getText().toString().trim().isEmpty()) {
                            filter.put("author",
                                    author.getText().toString().trim());
                        }
                        if (favourites.isChecked()) {
                            filter.put("favourites_only", true);
                        }
                        String[] sorts = {"newest", "oldest", "favourites_first"};
                        filter.put("sort",
                                sorts[sortSpinner.getSelectedItemPosition()]);
                        captureFilter = filter;
                        StringBuilder label = new StringBuilder();
                        if (!kind.isEmpty()) label.append(kind).append(" ");
                        if (favourites.isChecked()) label.append("★ ");
                        if (filter.has("tag")) {
                            label.append("#").append(filter.optString("tag"))
                                    .append(" ");
                        }
                        if (filter.has("author")) {
                            label.append("by ").append(filter.optString("author"))
                                    .append(" ");
                        }
                        if (dateChoice > 0) {
                            label.append(new String[]{"", "today", "7 days",
                                    "30 days"}[dateChoice]).append(" ");
                        }
                        label.append(new String[]{"newest", "oldest",
                                "★ first"}[sortSpinner.getSelectedItemPosition()]);
                        captureFilterLabel = label.toString().trim();
                        showProject(projectId);
                    } catch (Exception e) {
                        toast("Could not apply filter: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private View gridCell(String projectId, JSONObject capture,
                          java.util.Map<String, String> uploadStates,
                          java.util.Map<String, Integer> commentCounts) {
        String captureId = capture.optString("id");
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(dp(3), dp(3), dp(3), dp(3));
        cell.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackgroundColor(CARD);
        thumb.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(104)));
        cell.addView(thumb);

        boolean hasGps = !capture.isNull("latitude") && !capture.isNull("longitude");
        String stamp = AppSettings.stamp(this, capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0,
                hasGps);
        String uploadState = uploadStates.get(captureId);
        String uploadLabel = uploadState == null ? ""
                : UploadQueue.DONE.equals(uploadState) ? "\n✓ uploaded"
                : UploadQueue.UPLOADING.equals(uploadState) ? "\n⬆ uploading"
                : UploadQueue.FAILED.equals(uploadState) ? "\n⚠ upload failed"
                : "\n… upload pending";
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name").toLowerCase().endsWith(".mp4");
        Integer countBoxed = commentCounts.get(captureId);
        int commentCount = countBoxed == null ? 0 : countBoxed;
        String badges = (capture.optBoolean("favourite") ? " ★" : "")
                + (isVideo ? " 🎥" : "")
                + (commentCount > 0 ? " 💬" + commentCount : "")
                + (capture.optBoolean("original_removed") ? " ☁" : "")
                + ("document".equals(capture.optString("kind")) ? " 📄" : "")
                + (!capture.optString("markup_file").trim().isEmpty() ? " ✏" : "")
                + (!capture.optString("voice_file").trim().isEmpty() ? " 🎙" : "")
                + (capture.optJSONArray("codes") != null
                        && capture.optJSONArray("codes").length() > 0 ? " ▦" : "");
        TextView caption = text((stamp.length() >= 10 ? stamp.substring(0, 10) : stamp)
                + badges + uploadLabel, 11, MUTED);
        caption.setGravity(android.view.Gravity.CENTER);
        cell.addView(caption);

        File file = ProjectStore.displayFile(this, projectId, capture);
        ThumbCache.loadInto(thumb, file, 360, isVideo);
        cell.setContentDescription((isVideo ? "Video" : "Photo") + " capture "
                + capture.optString("file_name") + ", " + stamp
                + (capture.optString("note").isEmpty() ? ""
                        : ", " + capture.optString("note")));
        cell.setMinimumHeight(dp(48));

        cell.setOnClickListener(v -> {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID, captureId);
            startActivityForResult(intent, REQ_VIEWER);
        });
        cell.setOnLongClickListener(v -> {
            CaptureActions.longPressMenu(this, projectId, capture,
                    () -> showProject(projectId));
            return true;
        });
        return cell;
    }

    // ---------- location ----------

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private Location lastKnownLocation() {
        if (!hasLocationPermission()) return null;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null || loc.getTime() > best.getTime())) {
                    best = loc;
                }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Start listening for a live fix. Called when the camera is launched
     * so the fix can arrive while the user frames the shot. No-op when
     * permission is denied or every provider is off — capture then
     * falls back to last-known, then to no GPS.
     */
    private void startLiveFix() {
        pendingLiveLocation = null;
        liveFixActive = false;
        if (!hasLocationPermission()) return;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 1000, 0,
                                liveListener, Looper.getMainLooper());
                        liveFixActive = true;
                    }
                } catch (Exception ignored) {
                    // Provider unavailable; the other one may still work.
                }
            }
        } catch (Exception ignored) {
            liveFixActive = false;
        }
    }

    private void stopLiveFix() {
        if (fixTimeout != null) {
            mainHandler.removeCallbacks(fixTimeout);
            fixTimeout = null;
        }
        waitingForFix = false;
        if (gpsDialog != null) {
            gpsDialog.dismiss();
            gpsDialog = null;
        }
        if (liveFixActive) {
            try {
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(liveListener);
            } catch (Exception ignored) {
            }
            liveFixActive = false;
        }
    }

    /**
     * Finish a capture with the best location available: the live fix
     * if one arrived, otherwise wait up to {@link #GPS_WAIT_MS} for one
     * (skippable), then fall back to last-known, then no GPS. Never
     * blocks capture for longer than the timeout.
     */
    private void awaitFixThenFinish(String projectId, String photoName,
                                    String note, String tagsCsv, long takenAt,
                                    boolean isVideo) {
        if (pendingLiveLocation != null) {
            Location loc = pendingLiveLocation;
            stopLiveFix();
            finishCapture(projectId, photoName, note, tagsCsv, takenAt, loc, isVideo);
            return;
        }
        if (!liveFixActive) {
            finishCapture(projectId, photoName, note, tagsCsv, takenAt,
                    lastKnownLocation(), isVideo);
            return;
        }
        waitingForFix = true;
        waitProjectId = projectId;
        waitPhotoName = photoName;
        waitNote = note;
        waitTags = tagsCsv;
        waitTakenAt = takenAt;
        waitIsVideo = isVideo;
        gpsDialog = new AlertDialog.Builder(this)
                .setTitle("Getting GPS fix…")
                .setMessage("Waiting up to 8 seconds for a live fix to stamp "
                        + "this photo. Skip to use the last known location instead.")
                .setNegativeButton("Skip GPS",
                        (d, w) -> completeWaitingFix(lastKnownLocation()))
                .setCancelable(false)
                .show();
        fixTimeout = () -> completeWaitingFix(lastKnownLocation());
        mainHandler.postDelayed(fixTimeout, GPS_WAIT_MS);
    }

    private void completeWaitingFix(Location loc) {
        if (!waitingForFix) return;
        String projectId = waitProjectId;
        String photoName = waitPhotoName;
        String note = waitNote;
        String tags = waitTags;
        long takenAt = waitTakenAt;
        boolean isVideo = waitIsVideo;
        stopLiveFix();
        finishCapture(projectId, photoName, note, tags, takenAt, loc, isVideo);
    }

    // ---------- capture ----------

    private void captureDocument(String projectId) {
        pendingIsDocument = true;
        capturePhoto(projectId, false);
        if (pendingProjectId == null) pendingIsDocument = false;
    }

    private void capturePhoto(String projectId, boolean video) {
        pendingProjectId = projectId;
        pendingIsVideo = video;
        if (!pendingIsDocument) {
            pendingPhotoName = (video ? "VID_" : "IMG_")
                    + System.currentTimeMillis() + (video ? ".mp4" : ".jpg");
        } else {
            pendingPhotoName = "DOC_" + System.currentTimeMillis() + ".jpg";
        }
        persistPendingCapture();
        startLiveFix();
        if (AppSettings.inAppCamera(this)) {
            Intent intent = new Intent(this, CameraActivity.class);
            intent.putExtra(CameraActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(CameraActivity.EXTRA_FILE_NAME, pendingPhotoName);
            intent.putExtra(CameraActivity.EXTRA_VIDEO, video);
            startActivityForResult(intent, REQ_INAPP_CAMERA);
        } else {
            launchSystemCamera();
        }
    }

    /**
     * System-camera capture for the pending file — the settings
     * choice, and the automatic fallback when the in-app camera
     * reports any error, so a shot is never lost to a camera bug.
     */
    private void launchSystemCamera() {
        if (pendingProjectId == null || pendingPhotoName == null) return;
        Uri uri = ProofProvider.uriFor(pendingProjectId, pendingPhotoName);
        Intent intent = new Intent(pendingIsVideo
                ? MediaStore.ACTION_VIDEO_CAPTURE
                : MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        if (pendingIsVideo) {
            intent.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 180);
            intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
        }
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast(pendingIsVideo ? "No video camera app found on this device."
                    : "No camera app found on this device.");
            clearPendingCapture();
            stopLiveFix();
            return;
        }
        startActivityForResult(intent, REQ_CAMERA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VIEWER) {
            if (openProjectId != null) showProject(openProjectId);
            return;
        }
        if (requestCode == REQ_LOGO) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                boolean ok = BrandingSettings.storeLogo(this, data.getData());
                toast(ok ? "Company logo saved."
                        : "That image could not be used as a logo.");
            }
            if (openProjectId != null) showProject(openProjectId);
            else showProjects();
            return;
        }
        if (requestCode == REQ_INAPP_CAMERA) {
            String cameraError = data == null ? null
                    : data.getStringExtra(CameraActivity.EXTRA_CAMERA_ERROR);
            if (resultCode != RESULT_OK && cameraError != null
                    && pendingProjectId != null && pendingPhotoName != null) {
                // In-app camera failed: same pending file, system camera.
                toast("SiteCam camera unavailable (" + cameraError
                        + ") — using the system camera.");
                launchSystemCamera();
                return;
            }
            // Success or user cancel: fall through to the shared path.
        } else if (requestCode != REQ_CAMERA) {
            return;
        }
        if (pendingProjectId == null || pendingPhotoName == null) {
            return;
        }
        String projectId = pendingProjectId;
        String photoName = pendingPhotoName;
        boolean isVideo = pendingIsVideo;
        boolean isDocument = pendingIsDocument;
        clearPendingCapture();
        pendingTakenAt = System.currentTimeMillis() / 1000;
        File photo = new File(ProjectStore.projectDir(this, projectId), photoName);
        if (resultCode != RESULT_OK || !photo.exists() || photo.length() == 0) {
            if (photo.exists()) photo.delete();
            stopLiveFix();
            toast("Capture cancelled.");
            return;
        }
        if (isDocument) {
            stopLiveFix();
            Intent intent = new Intent(this, DocumentActivity.class);
            intent.putExtra(DocumentActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(DocumentActivity.EXTRA_FILE_NAME, photoName);
            intent.putExtra(DocumentActivity.EXTRA_TAKEN_AT, pendingTakenAt);
            startActivityForResult(intent, REQ_VIEWER);
            return;
        }
        promptNoteTags(projectId, photoName, pendingTakenAt, isVideo);
    }

    /**
     * Note + tags prompt after a capture (or a recovered capture,
     * 1.0.0); the live fix keeps running meanwhile, then the
     * metadata sidecar and stamped copy are written.
     */
    private void promptNoteTags(String projectId, String photoName,
                                long takenAt, boolean isVideo) {
        pendingTakenAt = takenAt;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText note = new EditText(this);
        note.setHint("Note (e.g. Before: old boiler still in)");
        EditText tags = new EditText(this);
        tags.setHint("Tags, comma separated (e.g. before, boiler)");
        form.addView(note);
        form.addView(tags);
        new AlertDialog.Builder(this)
                .setTitle("Capture saved — add detail?")
                .setView(form)
                .setPositiveButton("Save", (d, w) -> awaitFixThenFinish(
                        projectId, photoName, note.getText().toString().trim(),
                        tags.getText().toString(), pendingTakenAt, isVideo))
                .setNegativeButton("Skip", (d, w) -> awaitFixThenFinish(
                        projectId, photoName, "", "", pendingTakenAt, isVideo))
                .setCancelable(false)
                .show();
    }

    private void finishCapture(String projectId, String photoName, String note,
                               String tagsCsv, long takenAt, Location loc,
                               boolean isVideo) {
        // Hashing and stamping a full-size photo belong off the UI thread.
        new Thread(() -> {
            try {
                JSONObject p = loadProject(projectId);
                if (p == null) return;
                // Duplicate guard (1.0.0): a recovered capture whose
                // save actually completed before process death must
                // not be added twice.
                JSONArray existing = p.optJSONArray("captures");
                if (existing != null) {
                    for (int i = 0; i < existing.length(); i++) {
                        JSONObject c = existing.optJSONObject(i);
                        if (c != null && photoName.equals(
                                c.optString("file_name"))) {
                            runOnUiThread(() -> toast(
                                    "That capture is already saved."));
                            return;
                        }
                    }
                }
                File dir = ProjectStore.projectDir(this, projectId);
                File photo = new File(dir, photoName);
                String stamp = AppSettings.stamp(this, takenAt,
                        loc == null ? 0 : loc.getLatitude(),
                        loc == null ? 0 : loc.getLongitude(),
                        loc != null);

                // Videos carry the stamp in metadata/report only; the
                // burned-in copy is a photo feature.
                String stampedName = PhotoFiles.stampedName(photoName);
                boolean stampedOk = !isVideo && PhotoFiles.burnStamp(
                        photo, new File(dir, stampedName), stamp);

                JSONObject capture = new JSONObject();
                capture.put("id", UUID.randomUUID().toString());
                capture.put("file_name", photoName);
                capture.put("stamped_file", stampedOk ? stampedName : "");
                capture.put("taken_at", takenAt);
                capture.put("latitude", loc == null ? JSONObject.NULL : loc.getLatitude());
                capture.put("longitude", loc == null ? JSONObject.NULL : loc.getLongitude());
                capture.put("note", note);
                capture.put("tags", ProjectStore.parseTags(tagsCsv));
                capture.put("kind", isVideo ? "video" : "photo");
                capture.put("markup_file", "");
                capture.put("scan_file", "");
                capture.put("voice_file", "");
                capture.put("transcript", "");
                capture.put("document_text", "");
                capture.put("codes", new JSONArray());
                capture.put("measurements", new JSONArray());
                capture.put("thumbnail_file", "");
                capture.put("original_removed", false);
                capture.put("favourite", false);
                CrewStore.stampAuthor(this, capture);
                // Hash pins the original; the stamped copy is derived.
                capture.put("sha256", ProjectStore.sha256File(photo));

                JSONArray captures = p.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    p.put("captures", captures);
                }
                captures.put(capture);
                ActivityLog.append(this, p, "capture",
                        "Added a " + (isVideo ? "video" : "photo")
                                + " capture"
                                + (note.isEmpty() ? "" : ": " + note),
                        capture.optString("id"));
                ProjectStore.save(this, p);
                // Sidecar beside the photo, so metadata travels with the file.
                ProjectStore.writeSidecar(this, projectId, capture);
                ServerSettings settings = ServerSettings.load(this);
                if (settings.autoUpload) {
                    UploadQueue.enqueueCapture(this, projectId, capture);
                    UploadQueue.process(this, false);
                }
                runOnUiThread(() -> {
                    toast("Saved · " + stamp + (isVideo
                            ? " · video"
                            : stampedOk ? " · stamped copy made"
                            : " · could not stamp, original kept"));
                    if (projectId.equals(openProjectId)) showProject(projectId);
                });
            } catch (Exception e) {
                runOnUiThread(() ->
                        toast("Could not save capture metadata: " + e.getMessage()));
            }
        }).start();
    }

    // ---------- own-server upload ----------

    private void uploadNow(String projectId) {
        ServerSettings settings = ServerSettings.load(this);
        if (!settings.isConfigured()) {
            toast("Configure your server first.");
            serverSettingsDialog();
            return;
        }
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null : project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject capture = captures.optJSONObject(i);
                if (capture != null) {
                    UploadQueue.enqueueCapture(this, projectId, capture);
                }
            }
        }
        UploadQueue.retryFailed(this, projectId);
        UploadQueue.process(this, true);
        toast("Uploading to " + settings.endpoint + " …");
        showProject(projectId);
    }

    private void serverSettingsDialog() {
        ServerSettings current = ServerSettings.load(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));

        Spinner typeSpinner = new Spinner(this);
        String[] labels = {"WebDAV", "S3-compatible (MinIO / Backblaze / AWS)",
                "HTTPS PUT (bearer token)"};
        String[] types = {ServerSettings.TYPE_WEBDAV, ServerSettings.TYPE_S3,
                ServerSettings.TYPE_HTTPS};
        typeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels));
        for (int i = 0; i < types.length; i++) {
            if (types[i].equals(current.type)) typeSpinner.setSelection(i);
        }
        form.addView(text("Server type", 14, MUTED));
        form.addView(typeSpinner);

        EditText endpoint = field(form, "Endpoint URL (https://…)",
                current.endpoint, false);
        EditText username = field(form, "Username / S3 access key",
                current.username, false);
        EditText secret = field(form, "Password / S3 secret key / bearer token",
                current.secret, true);
        EditText bucket = field(form, "Bucket (S3 only)", current.bucket, false);
        EditText region = field(form, "Region (S3 only)", current.region, false);

        CheckBox autoUpload = new CheckBox(this);
        autoUpload.setText("Auto-upload after capture");
        autoUpload.setChecked(current.autoUpload);
        form.addView(autoUpload);
        CheckBox wifiOnly = new CheckBox(this);
        wifiOnly.setText("Wi-Fi only (auto-upload)");
        wifiOnly.setChecked(current.wifiOnly);
        form.addView(wifiOnly);
        CheckBox autoSync = new CheckBox(this);
        autoSync.setText("Auto-sync a project when opened "
                + "(two-way, WebDAV/S3)");
        autoSync.setChecked(current.autoSync);
        form.addView(autoSync);
        form.addView(text("Two-way sync shares project.json plus "
                + "capture files through the same folder. Conflicts "
                + "are last-write-wins and the losing copy is always "
                + "preserved in conflicts/ — never silently lost.",
                13, MUTED));

        TextView status = text("Credentials are encrypted on this phone "
                + "(AndroidKeyStore) and sent only to your server.", 13, MUTED);
        form.addView(status);
        form.addView(button("Test connection", v -> {
            ServerSettings probe = collectSettings(types, typeSpinner, endpoint,
                    username, secret, bucket, region, autoUpload, wifiOnly,
                    autoSync);
            status.setText("Testing…");
            new Thread(() -> {
                String result = Uploader.testConnection(probe);
                runOnUiThread(() -> status.setText(result));
            }).start();
        }));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AlertDialog.Builder(this)
                .setTitle("Your server")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    ServerSettings settings = collectSettings(types, typeSpinner,
                            endpoint, username, secret, bucket, region,
                            autoUpload, wifiOnly, autoSync);
                    if (!settings.endpoint.startsWith("https://")
                            && !settings.endpoint.startsWith("http://")) {
                        toast("Endpoint must start with https:// (or http:// for a LAN server).");
                        return;
                    }
                    settings.save(this);
                    toast(settings.endpoint.startsWith("http://")
                            ? "Saved. Warning: http:// sends credentials unencrypted — prefer https://."
                            : "Server settings saved.");
                    if (settings.autoUpload) UploadQueue.process(this, false);
                    if (openProjectId != null) showProject(openProjectId);
                    else showProjects();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText field(LinearLayout form, String hint, String value,
                           boolean password) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value);
        input.setSingleLine(true);
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        form.addView(input);
        return input;
    }

    private ServerSettings collectSettings(String[] types, Spinner typeSpinner,
            EditText endpoint, EditText username, EditText secret,
            EditText bucket, EditText region,
            CheckBox autoUpload, CheckBox wifiOnly, CheckBox autoSync) {
        ServerSettings settings = new ServerSettings();
        settings.type = types[typeSpinner.getSelectedItemPosition()];
        settings.endpoint = endpoint.getText().toString().trim();
        while (settings.endpoint.endsWith("/")) {
            settings.endpoint = settings.endpoint.substring(
                    0, settings.endpoint.length() - 1);
        }
        settings.username = username.getText().toString().trim();
        settings.secret = secret.getText().toString();
        settings.bucket = bucket.getText().toString().trim();
        settings.region = region.getText().toString().trim();
        settings.autoUpload = autoUpload.isChecked();
        settings.wifiOnly = wifiOnly.isChecked();
        settings.autoSync = autoSync.isChecked();
        return settings;
    }


    // ---------- before/after pairs (0.3.0) ----------

    private String captureLabel(JSONObject capture) {
        if (capture == null) return "(missing capture)";
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        return AppSettings.stamp(this, capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0, hasGps)
                + (capture.optString("note").isEmpty() ? ""
                        : " · " + capture.optString("note"));
    }

    private void addPairSection(String projectId, JSONObject project) {
        JSONArray pairs = project.optJSONArray("pairs");
        JSONArray captures = project.optJSONArray("captures");
        JSONObject taggedBefore = latestTagged(captures, "before");
        JSONObject taggedAfter = latestTagged(captures, "after");
        boolean suggestion = taggedBefore != null && taggedAfter != null
                && !taggedBefore.optString("id")
                        .equals(taggedAfter.optString("id"))
                && !alreadyPaired(pairs, taggedBefore.optString("id"),
                        taggedAfter.optString("id"));
        if ((pairs == null || pairs.length() == 0) && !suggestion) return;
        root.addView(text("Before / after", 19, TEXT));
        if (pairs != null) {
            for (int i = 0; i < pairs.length(); i++) {
                JSONObject pair = pairs.optJSONObject(i);
                if (pair == null) continue;
                JSONObject before = ProjectStore.findCapture(project,
                        pair.optString("before_id"));
                JSONObject after = ProjectStore.findCapture(project,
                        pair.optString("after_id"));
                if (before == null || after == null) continue;
                String beforeId = pair.optString("before_id");
                String afterId = pair.optString("after_id");
                root.addView(button("⇋ Compare\nBefore: " + captureLabel(before)
                        + "\nAfter: " + captureLabel(after), v -> {
                    Intent intent = new Intent(this, CompareActivity.class);
                    intent.putExtra(CompareActivity.EXTRA_PROJECT_ID, projectId);
                    intent.putExtra(CompareActivity.EXTRA_BEFORE_ID, beforeId);
                    intent.putExtra(CompareActivity.EXTRA_AFTER_ID, afterId);
                    startActivity(intent);
                }));
            }
        }
        if (suggestion) {
            root.addView(button("Pair latest “before” / “after” tagged photos",
                    v -> {
                        JSONObject fresh = loadProject(projectId);
                        if (fresh == null) return;
                        try {
                            JSONArray freshPairs = fresh.optJSONArray("pairs");
                            if (freshPairs == null) {
                                freshPairs = new JSONArray();
                                fresh.put("pairs", freshPairs);
                            }
                            String beforeId = taggedBefore.optString("id");
                            String afterId = taggedAfter.optString("id");
                            for (int i = freshPairs.length() - 1; i >= 0; i--) {
                                JSONObject pair = freshPairs.optJSONObject(i);
                                if (pair != null
                                        && (beforeId.equals(pair.optString("before_id"))
                                        || beforeId.equals(pair.optString("after_id"))
                                        || afterId.equals(pair.optString("before_id"))
                                        || afterId.equals(pair.optString("after_id")))) {
                                    freshPairs.remove(i);
                                }
                            }
                            JSONObject pair = new JSONObject();
                            pair.put("id", UUID.randomUUID().toString());
                            pair.put("label", "");
                            pair.put("before_id", beforeId);
                            pair.put("after_id", afterId);
                            pair.put("created_at",
                                    System.currentTimeMillis() / 1000);
                            freshPairs.put(pair);
                            saveProject(fresh);
                            toast("Before/after pair saved from tags.");
                            showProject(projectId);
                        } catch (Exception e) {
                            toast("Could not save pair.");
                        }
                    }));
        }
    }

    private JSONObject latestTagged(JSONArray captures, String tag) {
        if (captures == null) return null;
        JSONObject best = null;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null) continue;
            JSONArray tags = c.optJSONArray("tags");
            if (tags == null) continue;
            for (int j = 0; j < tags.length(); j++) {
                if (tag.equalsIgnoreCase(tags.optString(j).trim())
                        && (best == null
                                || c.optLong("taken_at") >= best.optLong("taken_at"))) {
                    best = c;
                }
            }
        }
        return best;
    }

    private boolean alreadyPaired(JSONArray pairs, String a, String b) {
        if (pairs == null) return false;
        for (int i = 0; i < pairs.length(); i++) {
            JSONObject pair = pairs.optJSONObject(i);
            if (pair != null && a.equals(pair.optString("before_id"))
                    && b.equals(pair.optString("after_id"))) {
                return true;
            }
        }
        return false;
    }

    // ---------- walkthrough sequences (0.3.0) ----------

    private void addWalkthroughSection(String projectId, JSONObject project) {
        root.addView(text("Walkthroughs", 19, TEXT));
        JSONArray sequences = project.optJSONArray("sequences");
        if (sequences != null) {
            for (int i = 0; i < sequences.length(); i++) {
                JSONObject sequence = sequences.optJSONObject(i);
                if (sequence == null) continue;
                String sequenceId = sequence.optString("id");
                int count = sequence.optJSONArray("capture_ids") == null ? 0
                        : sequence.optJSONArray("capture_ids").length();
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                Button play = button("▶ " + sequence.optString("name")
                        + " (" + count + ")", v -> {
                    Intent intent = new Intent(this, WalkthroughActivity.class);
                    intent.putExtra(WalkthroughActivity.EXTRA_PROJECT_ID,
                            projectId);
                    intent.putExtra(WalkthroughActivity.EXTRA_SEQUENCE_ID,
                            sequenceId);
                    startActivity(intent);
                });
                play.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
                Button order = button("Order…",
                        v -> sequenceOrderDialog(projectId, sequenceId));
                order.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(play);
                row.addView(order);
                root.addView(row);
            }
        }
        root.addView(button("+ New walkthrough", v -> newWalkthroughDialog(projectId)));
    }

    private void newWalkthroughDialog(String projectId) {
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            toast("Take some captures first.");
            return;
        }
        EditText name = new EditText(this);
        name.setHint("Walkthrough name (e.g. Arrival to handover)");
        new AlertDialog.Builder(this)
                .setTitle("New walkthrough")
                .setView(name)
                .setPositiveButton("Pick captures", (d, w) -> {
                    String sequenceName = name.getText().toString().trim();
                    if (sequenceName.isEmpty()) {
                        toast("Give the walkthrough a name first.");
                        return;
                    }
                    pickWalkthroughCaptures(projectId, sequenceName);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickWalkthroughCaptures(String projectId, String sequenceName) {
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null) return;
        // Chronological order is the natural walkthrough order.
        List<JSONObject> chronological = new ArrayList<>();
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null) chronological.add(c);
        }
        chronological.sort((a, b) -> Long.compare(a.optLong("taken_at"),
                b.optLong("taken_at")));
        String[] labels = new String[chronological.size()];
        boolean[] checked = new boolean[chronological.size()];
        for (int i = 0; i < chronological.size(); i++) {
            labels[i] = captureLabel(chronological.get(i)) + "\n"
                    + chronological.get(i).optString("file_name");
            checked[i] = true;
        }
        new AlertDialog.Builder(this)
                .setTitle("Captures in “" + sequenceName + "”")
                .setMultiChoiceItems(labels, checked,
                        (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Create", (d, w) -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    try {
                        JSONArray ids = new JSONArray();
                        for (int i = 0; i < chronological.size(); i++) {
                            if (checked[i]) {
                                ids.put(chronological.get(i).optString("id"));
                            }
                        }
                        if (ids.length() == 0) {
                            toast("Pick at least one capture.");
                            return;
                        }
                        JSONArray sequences = fresh.optJSONArray("sequences");
                        if (sequences == null) {
                            sequences = new JSONArray();
                            fresh.put("sequences", sequences);
                        }
                        JSONObject sequence = new JSONObject();
                        sequence.put("id", UUID.randomUUID().toString());
                        sequence.put("name", sequenceName);
                        sequence.put("capture_ids", ids);
                        sequence.put("created_at",
                                System.currentTimeMillis() / 1000);
                        sequences.put(sequence);
                        saveProject(fresh);
                        toast("Walkthrough created.");
                        showProject(projectId);
                    } catch (Exception e) {
                        toast("Could not create walkthrough.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sequenceOrderDialog(String projectId, String sequenceId) {
        JSONObject project = loadProject(projectId);
        JSONObject sequence = findSequence(project, sequenceId);
        if (sequence == null) return;
        JSONArray ids = sequence.optJSONArray("capture_ids");
        if (ids == null || ids.length() == 0) {
            toast("This walkthrough is empty.");
            return;
        }
        String[] labels = new String[ids.length()];
        for (int i = 0; i < ids.length(); i++) {
            JSONObject capture = ProjectStore.findCapture(project,
                    ids.optString(i));
            labels[i] = (i + 1) + ". " + captureLabel(capture);
        }
        new AlertDialog.Builder(this)
                .setTitle("Order: " + sequence.optString("name")
                        + "\nTap an item to move it up")
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        sequenceOrderDialog(projectId, sequenceId);
                        return;
                    }
                    JSONObject fresh = loadProject(projectId);
                    JSONObject freshSequence = findSequence(fresh, sequenceId);
                    if (fresh == null || freshSequence == null) return;
                    try {
                        JSONArray freshIds =
                                freshSequence.optJSONArray("capture_ids");
                        String moved = freshIds.optString(which);
                        freshIds.put(which, freshIds.optString(which - 1));
                        freshIds.put(which - 1, moved);
                        saveProject(fresh);
                    } catch (Exception e) {
                        toast("Could not reorder.");
                    }
                    sequenceOrderDialog(projectId, sequenceId);
                })
                .setPositiveButton("Done", (d, w) -> showProject(projectId))
                .setNegativeButton("Delete walkthrough", (d, w) -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    JSONArray sequences = fresh.optJSONArray("sequences");
                    if (sequences != null) {
                        for (int i = sequences.length() - 1; i >= 0; i--) {
                            JSONObject seq = sequences.optJSONObject(i);
                            if (seq != null && sequenceId.equals(
                                    seq.optString("id"))) {
                                sequences.remove(i);
                            }
                        }
                    }
                    saveProject(fresh);
                    toast("Walkthrough deleted (captures kept).");
                    showProject(projectId);
                })
                .show();
    }

    private JSONObject findSequence(JSONObject project, String sequenceId) {
        JSONArray sequences = project == null ? null
                : project.optJSONArray("sequences");
        if (sequences == null) return null;
        for (int i = 0; i < sequences.length(); i++) {
            JSONObject sequence = sequences.optJSONObject(i);
            if (sequence != null
                    && sequenceId.equals(sequence.optString("id"))) {
                return sequence;
            }
        }
        return null;
    }

    // ---------- company branding (0.4.0) ----------

    private void brandingDialog() {
        BrandingSettings current = BrandingSettings.load(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText company = field(form, "Company name", current.companyName, false);
        String[] colourLabels = {"SiteCam orange #E08A3C", "Blue #0055AA",
                "Green #1E7A34", "Charcoal #222222", "Red #B3261E",
                "Purple #5E35B1", "Custom (hex below)"};
        String[] colourValues = {"#E08A3C", "#0055AA", "#1E7A34", "#222222",
                "#B3261E", "#5E35B1", ""};
        Spinner colourSpinner = new Spinner(this);
        colourSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, colourLabels));
        int selected = colourValues.length - 1;
        for (int i = 0; i < colourValues.length - 1; i++) {
            if (colourValues[i].equalsIgnoreCase(current.headerColour)) {
                selected = i;
            }
        }
        colourSpinner.setSelection(selected);
        form.addView(text("Report header colour", 14, MUTED));
        form.addView(colourSpinner);
        EditText customColour = field(form, "Custom colour #RRGGBB",
                current.headerColour, false);
        form.addView(text(BrandingSettings.hasLogo(this)
                ? "Logo: set (pick again to replace)"
                : "Logo: none picked yet", 13, MUTED));
        final AlertDialog[] dialogRef = new AlertDialog[1];
        form.addView(button("Pick logo image…", v -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("image/*");
            if (pick.resolveActivity(getPackageManager()) == null) {
                toast("No file picker found on this device.");
                return;
            }
            // Save name/colour first so picking a logo loses nothing.
            saveBranding(company, colourSpinner, colourValues, customColour);
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            startActivityForResult(pick, REQ_LOGO);
        }));
        if (BrandingSettings.hasLogo(this)) {
            form.addView(button("Remove logo", v -> {
                BrandingSettings.removeLogo(this);
                toast("Logo removed.");
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                if (openProjectId != null) showProject(openProjectId);
                else showProjects();
            }));
        }
        form.addView(text("Branding is stored on this phone and applied "
                + "to PDF/HTML reports and invoices.", 13, MUTED));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle("Company branding")
                .setView(scroll)
                .setPositiveButton("Save", (d, w) -> {
                    if (saveBranding(company, colourSpinner, colourValues,
                            customColour)) {
                        toast("Branding saved.");
                    }
                    if (openProjectId != null) showProject(openProjectId);
                    else showProjects();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean saveBranding(EditText company, Spinner colourSpinner,
                                 String[] colourValues, EditText customColour) {
        BrandingSettings branding = BrandingSettings.load(this);
        branding.companyName = company.getText().toString().trim();
        String chosen = colourValues[colourSpinner.getSelectedItemPosition()];
        if (chosen.isEmpty()) {
            String valid = BrandingSettings.validColour(
                    customColour.getText().toString());
            if (valid == null) {
                toast("Custom colour must look like #RRGGBB — keeping "
                        + branding.headerColour + ".");
                branding.save(this);
                return false;
            }
            branding.headerColour = valid;
        } else {
            branding.headerColour = chosen;
        }
        branding.save(this);
        return true;
    }

    // ---------- reports (0.4.0) ----------

    private void reportOptionsDialog(String projectId) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        String[] templateLabels = {"Standard", "Client update", "Detailed"};
        String[] templateValues = {"standard", "client", "detailed"};
        Spinner templateSpinner = new Spinner(this);
        templateSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, templateLabels));
        form.addView(text("Template", 14, MUTED));
        form.addView(templateSpinner);
        EditText from = field(form, "From date YYYY-MM-DD (optional)", "", false);
        EditText to = field(form, "To date YYYY-MM-DD (optional)", "", false);
        EditText tag = field(form, "Only tag (optional, e.g. after)", "", false);
        CheckBox checklist = checkBox(form, "Include checklist", true);
        CheckBox pairs = checkBox(form, "Include before/after pairs", true);
        CheckBox transcripts = checkBox(form,
                "Include voice notes & transcripts", true);
        CheckBox forms = checkBox(form, "Include forms", true);
        CheckBox signoff = checkBox(form, "Include sign-off", true);
        CheckBox comments = checkBox(form, "Include comments", true);
        CheckBox activity = checkBox(form,
                "Include activity (not in client update)", true);
        form.addView(text("PDF embeds the photos. HTML references the "
                + "capture files beside it, so share/upload it with the "
                + "project folder for images to show.", 13, MUTED));
        final AlertDialog[] dialogRef = new AlertDialog[1];
        form.addView(button("Share PDF report", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, false);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, true, false);
        }));
        form.addView(button("Share HTML report", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, true);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, false, false);
        }));
        form.addView(button("⬆ Upload PDF to my server", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, false);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, true, true);
        }));
        form.addView(button("⬆ Upload HTML to my server", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, true);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, false, true);
        }));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle("Report options")
                .setView(scroll)
                .setNegativeButton("Cancel", null)
                .show();
    }

    private CheckBox checkBox(LinearLayout form, String label, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setChecked(checked);
        form.addView(box);
        return box;
    }

    /** Report options JSON for the core; null + toast on a bad date. */
    private JSONObject collectReportOptions(Spinner templateSpinner,
            String[] templateValues, EditText from, EditText to, EditText tag,
            CheckBox checklist, CheckBox pairs, CheckBox transcripts,
            CheckBox forms, CheckBox signoff, CheckBox comments,
            CheckBox activity, boolean embedLogo) {
        try {
            JSONObject options = new JSONObject();
            options.put("template",
                    templateValues[templateSpinner.getSelectedItemPosition()]);
            String fromText = from.getText().toString().trim();
            String toText = to.getText().toString().trim();
            if (!fromText.isEmpty()) {
                options.put("from_at", java.time.LocalDate.parse(fromText)
                        .atStartOfDay(java.time.ZoneOffset.UTC)
                        .toEpochSecond());
            }
            if (!toText.isEmpty()) {
                options.put("to_at", java.time.LocalDate.parse(toText)
                        .atTime(23, 59, 59)
                        .toEpochSecond(java.time.ZoneOffset.UTC));
            }
            options.put("tag", tag.getText().toString().trim());
            options.put("include_checklist", checklist.isChecked());
            options.put("include_pairs", pairs.isChecked());
            options.put("include_transcripts", transcripts.isChecked());
            options.put("include_forms", forms.isChecked());
            options.put("include_signoff", signoff.isChecked());
            options.put("include_comments", comments.isChecked());
            options.put("include_activity", activity.isChecked());
            options.put("branding", BrandingSettings.load(this)
                    .toJson(this, embedLogo));
            return options;
        } catch (Exception e) {
            toast("Dates must look like YYYY-MM-DD.");
            return null;
        }
    }

    private void generateReport(String projectId, JSONObject options,
                                boolean pdf, boolean upload) {
        JSONObject project = loadProject(projectId);
        if (project == null) return;
        toast("Building " + (pdf ? "PDF" : "HTML") + " report…");
        new Thread(() -> {
            try {
                File file;
                if (pdf) {
                    file = PdfReports.writeProjectPdf(this, project, options);
                } else {
                    String html = Native.reportHtmlOptions(
                            project.toString(), options.toString());
                    file = new File(ProjectStore.projectDir(this, projectId),
                            "report.html");
                    ProjectStore.writeText(file, html);
                }
                String fileName = file.getName();
                ActivityLog.log(this, projectId, "share",
                        (pdf ? "PDF" : "HTML") + " report generated"
                                + (upload ? " and queued for upload"
                                          : " and shared"), "");
                runOnUiThread(() -> {
                    if (upload) {
                        UploadQueue.enqueueFile(this, projectId, fileName);
                        UploadQueue.process(this, true);
                        toast(ServerSettings.load(this).isConfigured()
                                ? "Queued for upload to your server: " + fileName
                                : "Queued: " + fileName
                                        + ". Configure your server in "
                                        + "Server settings to send it.");
                        if (projectId.equals(openProjectId)) {
                            showProject(projectId);
                        }
                    } else {
                        Uri uri = ProofProvider.uriFor(projectId, fileName);
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType(pdf ? "application/pdf" : "text/html");
                        send.putExtra(Intent.EXTRA_STREAM, uri);
                        send.putExtra(Intent.EXTRA_SUBJECT,
                                project.optString("name") + " — SiteCam report");
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(send, "Share report"));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() ->
                        toast("Could not build report: " + e.getMessage()));
            }
        }).start();
    }

    // ---------- crew, sync & share (0.5.0) ----------

    private void syncNow(String projectId) {
        toast("Syncing with your server…");
        new Thread(() -> {
            SyncEngine.Result result = SyncEngine.syncProject(this, projectId);
            runOnUiThread(() -> {
                new AlertDialog.Builder(this)
                        .setTitle(result.conflict
                                ? "Sync conflict — copy preserved"
                                : result.ok ? "Sync finished" : "Sync")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .show();
                if (projectId.equals(openProjectId)) showProject(projectId);
            });
        }).start();
    }

    private void discoverShared() {
        toast("Looking for shared projects on your server…");
        new Thread(() -> {
            SyncEngine.Result result = SyncEngine.discoverAndImport(this);
            runOnUiThread(() -> {
                new AlertDialog.Builder(this)
                        .setTitle("Shared projects")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .show();
                if (openProjectId == null) showProjects();
            });
        }).start();
    }

    private interface LinkWork {
        String run() throws Exception;
    }

    private void shareLinkAsync(String title, LinkWork work) {
        toast("Uploading to your server…");
        new Thread(() -> {
            try {
                String link = work.run();
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(link + "\n\n" + ShareManager.HONESTY)
                        .setPositiveButton("Share link", (d, w) ->
                                startActivity(ShareManager.shareIntent(
                                        title, link)))
                        .setNegativeButton("Close", null)
                        .show());
            } catch (Exception e) {
                runOnUiThread(() -> toast(e.getMessage()));
            }
        }).start();
    }

    private void shareDialog(String projectId) {
        JSONObject project = loadProject(projectId);
        String name = project == null ? "Project"
                : project.optString("name");
        String[] items = {
                "Client update page — upload & share link",
                "Project folder on my server — share link",
                "Latest PDF report — upload & share link",
                "Latest HTML report — upload & share link",
        };
        new AlertDialog.Builder(this)
                .setTitle("Client update & share links")
                .setMessage(ShareManager.HONESTY)
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            shareLinkAsync(name + " — client update",
                                    () -> ShareManager.clientUpdateLink(
                                            this, projectId));
                            break;
                        case 1:
                            shareLinkAsync(name + " — project folder",
                                    () -> ShareManager.projectLink(
                                            this, projectId));
                            break;
                        case 2:
                            shareLinkAsync(name + " — PDF report",
                                    () -> ShareManager.reportLink(
                                            this, projectId, "report.pdf"));
                            break;
                        default:
                            shareLinkAsync(name + " — HTML report",
                                    () -> ShareManager.reportLink(
                                            this, projectId, "report.html"));
                            break;
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
