package io.github.hitduress67.siteproof;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * SiteProof — proof of work, on site.
 * Offline-first job-site photo documentation. Projects, captures and
 * reports live in the app files directory; nothing leaves the device
 * except what the user shares explicitly. Stamp formatting, hashing
 * and report generation run in the Rust core via {@link Native}.
 */
public class MainActivity extends Activity {
    private static final int REQ_CAMERA = 1;
    private static final int REQ_LOCATION = 2;

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private LinearLayout root;
    private String openProjectId;      // null = project list
    private String pendingPhotoName;   // capture in flight

    // ---------- storage ----------

    private File projectsDir() {
        File dir = new File(getFilesDir(), "projects");
        dir.mkdirs();
        return dir;
    }

    private File projectDir(String id) {
        File dir = new File(projectsDir(), id);
        dir.mkdirs();
        return dir;
    }

    private JSONObject loadProject(String id) {
        try {
            File f = new File(projectDir(id), "project.json");
            return new JSONObject(readText(f));
        } catch (Exception e) {
            return null;
        }
    }

    private void saveProject(JSONObject project) {
        try {
            File f = new File(projectDir(project.getString("id")), "project.json");
            writeText(f, project.toString(2));
        } catch (Exception e) {
            toast("Could not save: " + e.getMessage());
        }
    }

    private List<JSONObject> listProjects() {
        List<JSONObject> out = new ArrayList<>();
        File[] dirs = projectsDir().listFiles();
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

    private static String readText(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void writeText(File f, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static byte[] readBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }

    // ---------- UI helpers ----------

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
        root.addView(text("SiteProof", 30, TEXT));
        root.addView(text("Proof of work, on site.", 16, ACCENT));
        root.addView(text(Native.version() + " · offline, no account, no cloud", 13, MUTED));
        root.addView(button("+ New project", v -> newProjectDialog()));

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

        root.addView(button("📷 Capture photo", v -> capturePhoto(id)));
        root.addView(button("Share HTML report", v -> shareReport(id)));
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

        // Captures
        root.addView(text("Captures", 19, TEXT));
        JSONArray captures = p.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            root.addView(text("No captures yet.", 15, MUTED));
        } else {
            for (int i = captures.length() - 1; i >= 0; i--) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                boolean hasGps = !c.isNull("latitude") && !c.isNull("longitude");
                String stamp = Native.stamp(
                        c.optLong("taken_at"),
                        hasGps ? c.optDouble("latitude") : 0,
                        hasGps ? c.optDouble("longitude") : 0,
                        hasGps);
                StringBuilder line = new StringBuilder();
                line.append(c.optString("file_name")).append("\n").append(stamp);
                if (!c.optString("note").isEmpty()) {
                    line.append("\n").append(c.optString("note"));
                }
                JSONArray tags = c.optJSONArray("tags");
                if (tags != null && tags.length() > 0) {
                    line.append("\n");
                    for (int t = 0; t < tags.length(); t++) {
                        line.append("#").append(tags.optString(t)).append(" ");
                    }
                }
                root.addView(text(line.toString(), 15, TEXT));
            }
        }
    }

    // ---------- capture ----------

    private Location lastKnownLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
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

    private void capturePhoto(String projectId) {
        pendingPhotoName = "IMG_" + System.currentTimeMillis() + ".jpg";
        Uri uri = ProofProvider.uriFor(projectId, pendingPhotoName);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast("No camera app found on this device.");
            pendingPhotoName = null;
            return;
        }
        startActivityForResult(intent, REQ_CAMERA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAMERA || openProjectId == null || pendingPhotoName == null) {
            return;
        }
        String photoName = pendingPhotoName;
        pendingPhotoName = null;
        File photo = new File(projectDir(openProjectId), photoName);
        if (resultCode != RESULT_OK || !photo.exists() || photo.length() == 0) {
            if (photo.exists()) photo.delete();
            toast("Capture cancelled.");
            return;
        }
        // Note + tags prompt, then the metadata sidecar is written.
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
                .setPositiveButton("Save", (d, w) -> finishCapture(
                        photoName, note.getText().toString().trim(),
                        tags.getText().toString()))
                .setNegativeButton("Skip", (d, w) -> finishCapture(photoName, "", ""))
                .setCancelable(false)
                .show();
    }

    private void finishCapture(String photoName, String note, String tagsCsv) {
        JSONObject p = loadProject(openProjectId);
        if (p == null) return;
        try {
            File photo = new File(projectDir(openProjectId), photoName);
            long takenAt = System.currentTimeMillis() / 1000;
            Location loc = lastKnownLocation();

            JSONObject capture = new JSONObject();
            capture.put("id", UUID.randomUUID().toString());
            capture.put("file_name", photoName);
            capture.put("taken_at", takenAt);
            capture.put("latitude", loc == null ? JSONObject.NULL : loc.getLatitude());
            capture.put("longitude", loc == null ? JSONObject.NULL : loc.getLongitude());
            capture.put("note", note);
            JSONArray tags = new JSONArray();
            for (String t : tagsCsv.split(",")) {
                String tag = t.trim();
                if (!tag.isEmpty()) tags.put(tag);
            }
            capture.put("tags", tags);
            capture.put("sha256", Native.sha256Hex(readBytes(photo)));

            JSONArray captures = p.optJSONArray("captures");
            if (captures == null) {
                captures = new JSONArray();
                p.put("captures", captures);
            }
            captures.put(capture);
            saveProject(p);
            // Sidecar beside the photo, so metadata travels with the file.
            writeText(new File(projectDir(openProjectId), photoName + ".json"),
                    capture.toString(2));
            toast("Saved · " + Native.stamp(takenAt,
                    loc == null ? 0 : loc.getLatitude(),
                    loc == null ? 0 : loc.getLongitude(),
                    loc != null));
            showProject(openProjectId);
        } catch (Exception e) {
            toast("Could not save capture metadata: " + e.getMessage());
        }
    }

    // ---------- report ----------

    private void shareReport(String projectId) {
        JSONObject p = loadProject(projectId);
        if (p == null) return;
        try {
            String html = Native.reportHtml(p.toString());
            File report = new File(projectDir(projectId), "report.html");
            writeText(report, html);
            Uri uri = ProofProvider.uriFor(projectId, "report.html");
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/html");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT,
                    p.optString("name") + " — SiteProof report");
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share report"));
        } catch (Exception e) {
            toast("Could not build report: " + e.getMessage());
        }
    }
}
