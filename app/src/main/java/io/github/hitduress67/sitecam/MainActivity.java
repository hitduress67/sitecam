package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
 */
public class MainActivity extends Activity {
    private static final int REQ_CAMERA = 1;
    private static final int REQ_LOCATION = 2;
    private static final int REQ_VIEWER = 3;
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
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
        }
        showProjects();
        UploadQueue.setChangeListener(() -> runOnUiThread(() -> {
            if (openProjectId != null && !isFinishing()) showProject(openProjectId);
        }));
        if (ServerSettings.load(this).autoUpload) {
            UploadQueue.process(this, false);
        }
    }

    @Override
    protected void onDestroy() {
        UploadQueue.setChangeListener(null);
        stopLiveFix();
        super.onDestroy();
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
        root.addView(button("+ New project", v -> newProjectDialog()));
        root.addView(button("⚙ Server settings", v -> serverSettingsDialog()));
        root.addView(text(ServerSettings.load(this).describe(), 13, MUTED));

        List<JSONObject> projects = listProjects();
        if (projects.isEmpty()) {
            root.addView(text("No projects yet. Create one for the job you're on, "
                    + "then capture stamped photos as you work.", 15, MUTED));
        }
        for (JSONObject p : projects) {
            String id = p.optString("id");
            int captures = p.optJSONArray("captures") == null
                    ? 0 : p.optJSONArray("captures").length();
            String sub = p.optString("client");
            if (!p.optString("address").isEmpty()) {
                sub = sub.isEmpty() ? p.optString("address")
                        : sub + " · " + p.optString("address");
            }
            root.addView(button(
                    p.optString("name") + "\n" + captures + " capture(s)"
                            + (sub.isEmpty() ? "" : " · " + sub),
                    v -> showProject(id)));
        }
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

        root.addView(button("📷 Capture photo", v -> capturePhoto(id, false)));
        root.addView(button("🎥 Record video", v -> capturePhoto(id, true)));
        root.addView(button("📄 Scan document", v -> captureDocument(id)));
        root.addView(button("Share HTML report", v -> shareReport(id)));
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
            box.setOnCheckedChangeListener((btn, checked) -> {
                JSONObject fresh = loadProject(id);
                if (fresh == null) return;
                try {
                    JSONObject it = fresh.getJSONArray("checklist").getJSONObject(index);
                    it.put("done", checked);
                    it.put("done_at", checked ? System.currentTimeMillis() / 1000
                            : JSONObject.NULL);
                    saveProject(fresh);
                } catch (Exception e) {
                    toast("Could not update checklist.");
                }
            });
            root.addView(box);
        }
        root.addView(button("+ Add checklist item", v -> {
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

        // Captures: photo grid, newest first.
        root.addView(text("Captures", 19, TEXT));
        JSONArray captures = p.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            root.addView(text("No captures yet.", 15, MUTED));
        } else {
            root.addView(text("Tap a photo to view it · long-press to edit, "
                    + "mark up or delete", 13, MUTED));
            List<JSONObject> newestFirst = new ArrayList<>();
            for (int i = captures.length() - 1; i >= 0; i--) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null) newestFirst.add(c);
            }
            java.util.Map<String, String> uploadStates =
                    UploadQueue.stateByCapture(this);
            for (int rowStart = 0; rowStart < newestFirst.size(); rowStart += 3) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int col = 0; col < 3; col++) {
                    int pos = rowStart + col;
                    if (pos < newestFirst.size()) {
                        row.addView(gridCell(id, newestFirst.get(pos), uploadStates));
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

    private View gridCell(String projectId, JSONObject capture,
                          java.util.Map<String, String> uploadStates) {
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
        thumb.setTag(captureId);
        cell.addView(thumb);

        boolean hasGps = !capture.isNull("latitude") && !capture.isNull("longitude");
        String stamp = Native.stamp(capture.optLong("taken_at"),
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
        String badges = (isVideo ? " 🎥" : "")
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
        new Thread(() -> {
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 360)
                    : PhotoFiles.decodeDownsampled(file, 360);
            if (bitmap != null) {
                runOnUiThread(() -> {
                    if (captureId.equals(thumb.getTag())) {
                        thumb.setImageBitmap(bitmap);
                    }
                });
            }
        }).start();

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
        Uri uri = ProofProvider.uriFor(projectId, pendingPhotoName);
        Intent intent = new Intent(video
                ? MediaStore.ACTION_VIDEO_CAPTURE
                : MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        if (video) {
            intent.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 180);
            intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
        }
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast(video ? "No video camera app found on this device."
                    : "No camera app found on this device.");
            pendingProjectId = null;
            pendingPhotoName = null;
            pendingIsDocument = false;
            return;
        }
        startLiveFix();
        startActivityForResult(intent, REQ_CAMERA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VIEWER) {
            if (openProjectId != null) showProject(openProjectId);
            return;
        }
        if (requestCode != REQ_CAMERA || pendingProjectId == null
                || pendingPhotoName == null) {
            return;
        }
        String projectId = pendingProjectId;
        String photoName = pendingPhotoName;
        boolean isVideo = pendingIsVideo;
        boolean isDocument = pendingIsDocument;
        pendingProjectId = null;
        pendingPhotoName = null;
        pendingIsDocument = false;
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
        // Note + tags prompt (the live fix keeps running meanwhile),
        // then the metadata sidecar and stamped copy are written.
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
                File dir = ProjectStore.projectDir(this, projectId);
                File photo = new File(dir, photoName);
                String stamp = Native.stamp(takenAt,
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
                // Hash pins the original; the stamped copy is derived.
                capture.put("sha256", Native.sha256Hex(ProjectStore.readBytes(photo)));

                JSONArray captures = p.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    p.put("captures", captures);
                }
                captures.put(capture);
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

        TextView status = text("Credentials are encrypted on this phone "
                + "(AndroidKeyStore) and sent only to your server.", 13, MUTED);
        form.addView(status);
        form.addView(button("Test connection", v -> {
            ServerSettings probe = collectSettings(types, typeSpinner, endpoint,
                    username, secret, bucket, region, autoUpload, wifiOnly);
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
                            autoUpload, wifiOnly);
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
            CheckBox autoUpload, CheckBox wifiOnly) {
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
        return settings;
    }


    // ---------- before/after pairs (0.3.0) ----------

    private String captureLabel(JSONObject capture) {
        if (capture == null) return "(missing capture)";
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        return Native.stamp(capture.optLong("taken_at"),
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

    // ---------- report ----------

    private void shareReport(String projectId) {
        JSONObject p = loadProject(projectId);
        if (p == null) return;
        try {
            String html = Native.reportHtml(p.toString());
            File report = new File(ProjectStore.projectDir(this, projectId), "report.html");
            ProjectStore.writeText(report, html);
            Uri uri = ProofProvider.uriFor(projectId, "report.html");
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/html");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT,
                    p.optString("name") + " — SiteCam report");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share report"));
        } catch (Exception e) {
            toast("Could not build report: " + e.getMessage());
        }
    }
}
