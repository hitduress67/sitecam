package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Map equivalent (0.6.0): every GPS-stamped capture plotted on a
 * simple lat/lon canvas (no bundled map tiles — size and licensing —
 * stated on screen), a coordinate list with distance/bearing from
 * here (Rust haversine, metric/imperial per settings), tap a pin for
 * its capture, and an open-in-maps {@code geo:} intent for real maps.
 */
public class MapActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";

    private static final class Pin {
        String projectId;
        String projectName;
        String captureId;
        String label;
        double lat;
        double lon;
        long takenAt;
    }

    private static final int REQ_LOCATION = 42;

    private final List<Pin> pins = new ArrayList<>();
    private Pin selected;
    private LinearLayout root;
    private ScrollView scrollView;
    private LinearLayout detail;
    private PlotView plot;
    private String projectId;
    private boolean built;
    /** Only the newest pin collection may paint (see show()). */
    private int loadGeneration;
    /** Location buttons rendered; the plot still shows every pin. */
    private static final int MAX_LISTED = 200;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scrollView.addView(root);
        setContentView(scrollView);
        AppLock.install(getApplication());
        show();
        built = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Captures may have been added/deleted while a pin's
        // capture was open.
        if (built) show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode == REQ_LOCATION) show();
    }

    private void show() {
        root.removeAllViews();
        selected = null;
        Ui.screenHeader(this, root, "Map", v -> finish());
        root.addView(Ui.text(this, "Loading…", 15, Ui.MUTED));
        // Collecting pins parses every project.json; that belongs
        // off the UI thread (it froze opening the map on a phone
        // with large projects).
        int generation = ++loadGeneration;
        String onlyProjectId = projectId;
        new Thread(() -> {
            boolean missing = onlyProjectId != null
                    && !onlyProjectId.isEmpty()
                    && ProjectStore.load(this, onlyProjectId) == null;
            List<Pin> collected = missing
                    ? new ArrayList<>() : collectPins(onlyProjectId);
            runOnUiThread(() -> {
                if (generation != loadGeneration
                        || isFinishing() || isDestroyed()) {
                    return;
                }
                pins.clear();
                pins.addAll(collected);
                render(missing);
            });
        }).start();
    }

    private void render(boolean projectMissing) {
        root.removeAllViews();
        selected = null;
        if (projectMissing) {
            Ui.screenHeader(this, root, "Map", v -> finish());
            root.addView(Ui.text(this,
                    "That project is no longer on this phone.",
                    15, Ui.MUTED));
            root.addView(Ui.button(this, "Show all projects", v -> {
                projectId = null;
                show();
            }));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        Ui.screenHeader(this, root, "Map", v -> finish());
        root.addView(Ui.text(this,
                (projectId == null ? "All projects" : "This project")
                        + " · " + pins.size()
                        + (pins.size() == 1 ? " photo" : " photos")
                        + " with a location. Tap a numbered pin to "
                        + "see it, or “Open in maps” for streets.",
                14, Ui.MUTED));

        if (pins.isEmpty()) {
            root.addView(Ui.emptyState(this, "📍",
                    "No located photos yet",
                    "Photos taken with location allowed appear here "
                            + "automatically. Check Settings > "
                            + "Permissions if location is off.",
                    null, null));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }

        plot = new PlotView(this);
        StringBuilder plotDescription = new StringBuilder(
                "Plotted map of " + pins.size()
                        + " capture locations, numbered as in the "
                        + "list below:");
        for (int i = 0; i < Math.min(pins.size(), MAX_LISTED); i++) {
            plotDescription.append(" ").append(i + 1).append(" ")
                    .append(pins.get(i).label).append(";");
        }
        if (pins.size() > MAX_LISTED) {
            plotDescription.append(" and ")
                    .append(pins.size() - MAX_LISTED).append(" more;");
        }
        plot.setContentDescription(plotDescription.toString());
        plot.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        plot.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 320)));
        root.addView(plot);

        detail = new LinearLayout(this);
        detail.setOrientation(LinearLayout.VERTICAL);
        root.addView(detail);
        showDetail(null);

        root.addView(Ui.sectionTitle(this, "Locations"));
        if (pins.size() > MAX_LISTED) {
            root.addView(Ui.text(this,
                    "Showing the latest " + MAX_LISTED + " of "
                            + pins.size() + " locations; every pin is "
                            + "on the plot above.",
                    14, Ui.ACCENT));
        }
        Location here = lastKnownLocation();
        boolean imperial = AppSettings.imperial(this);
        for (int i = 0; i < Math.min(pins.size(), MAX_LISTED); i++) {
            Pin pin = pins.get(i);
            String distance = "";
            if (here != null) {
                String text = Native.distanceBearing(here.getLatitude(),
                        here.getLongitude(), pin.lat, pin.lon, imperial);
                if (!text.isEmpty()) distance = " · " + text + " from here";
            }
            // Same number as the pin on the plot.
            String label = (i + 1) + ". 📍 " + pin.label + "\n"
                    + pin.projectName
                    + " · " + String.format(Locale.US, "%.6f, %.6f",
                            pin.lat, pin.lon)
                    + distance;
            root.addView(Ui.button(this, label, v -> {
                select(pin);
                // The detail actions sit above the list; bring
                // them on screen instead of leaving the tap
                // apparently doing nothing.
                if (detail != null && scrollView != null) {
                    scrollView.post(() -> scrollView.smoothScrollTo(
                            0, Math.max(0, detail.getTop()
                                    - Ui.dp(this, 16))));
                }
            }));
        }
        if (here == null) {
            boolean permitted = checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(
                            Manifest.permission.ACCESS_COARSE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED;
            root.addView(Ui.text(this, permitted
                    ? "Distance/bearing from here needs a known "
                            + "position; none is available yet."
                    : "Distance/bearing from here needs location "
                            + "permission.",
                    13, Ui.MUTED));
            if (!permitted) {
                root.addView(Ui.button(this,
                        "Allow location permission",
                        v -> requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION},
                                REQ_LOCATION)));
            }
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private List<Pin> collectPins(String onlyProjectId) {
        List<Pin> collected = new ArrayList<>();
        for (JSONObject project : ProjectStore.allProjects(this)) {
            if (onlyProjectId != null
                    && !onlyProjectId.equals(project.optString("id"))) {
                continue;
            }
            JSONArray captures = project.optJSONArray("captures");
            if (captures == null) continue;
            for (int i = 0; i < captures.length(); i++) {
                JSONObject capture = captures.optJSONObject(i);
                if (capture == null || capture.isNull("latitude")
                        || capture.isNull("longitude")) {
                    continue;
                }
                Pin pin = new Pin();
                pin.projectId = project.optString("id");
                pin.projectName = project.optString("name");
                pin.captureId = capture.optString("id");
                pin.lat = capture.optDouble("latitude");
                pin.lon = capture.optDouble("longitude");
                // 0,0 (null island), NaN and out-of-range values
                // are missing/broken fixes, not places.
                if (!Double.isFinite(pin.lat) || !Double.isFinite(pin.lon)
                        || pin.lat < -90 || pin.lat > 90
                        || pin.lon < -180 || pin.lon > 180
                        || (pin.lat == 0 && pin.lon == 0)) {
                    continue;
                }
                pin.takenAt = capture.optLong("taken_at");
                pin.label = capture.optString("note").trim().isEmpty()
                        ? capture.optString("file_name")
                        : capture.optString("note").trim();
                collected.add(pin);
            }
        }
        collected.sort((a, b) -> Long.compare(b.takenAt, a.takenAt));
        return collected;
    }

    private void select(Pin pin) {
        selected = pin;
        if (plot != null) plot.invalidate();
        showDetail(pin);
    }

    private void showDetail(Pin pin) {
        detail.removeAllViews();
        if (pin == null) {
            detail.addView(Ui.text(this,
                    "Tap a pin or a location below for its capture.",
                    14, Ui.MUTED));
            return;
        }
        detail.addView(Ui.text(this,
                pin.label + "\n" + pin.projectName + " · "
                        + AppSettings.stamp(this, pin.takenAt,
                                pin.lat, pin.lon, true),
                15, Ui.ACCENT));
        detail.addView(Ui.button(this, "View capture", v -> {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, pin.projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID, pin.captureId);
            startActivity(intent);
        }));
        detail.addView(Ui.button(this, "Open in maps", v -> openInMaps(pin)));
    }

    private void openInMaps(Pin pin) {
        String uri = String.format(Locale.US, "geo:%f,%f?q=%f,%f(%s)",
                pin.lat, pin.lon, pin.lat, pin.lon,
                Uri.encode(pin.projectName));
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri));
        try {
            if (intent.resolveActivity(getPackageManager()) == null) {
                throw new Exception("no maps app");
            }
            AppLock.beginExternalActivity();
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "No maps app found on this device.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private Location lastKnownLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        try {
            LocationManager manager =
                    (LocationManager) getSystemService(LOCATION_SERVICE);
            if (manager == null) return null;
            Location best = null;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                Location location = manager.getLastKnownLocation(provider);
                if (location != null
                        && (best == null || location.getTime() > best.getTime())) {
                    best = location;
                }
            }
            // A stale position gives wrong distances; 10 minutes
            // is the same limit capture stamping uses.
            if (best != null && System.currentTimeMillis()
                    - best.getTime() > 10 * 60 * 1000L) {
                return null;
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    /** Lat/lon plot: longitude scaled by cos(mean latitude). */
    private final class PlotView extends View {
        private final Paint bg = new Paint();
        private final Paint grid = new Paint();
        private final Paint pinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint selectedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<float[]> points = new ArrayList<>();

        PlotView(Context context) {
            super(context);
            bg.setColor(Ui.CARD);
            grid.setColor(Color.argb(255, 0xE6, 0xE8, 0xEB));
            grid.setStrokeWidth(1f);
            pinPaint.setColor(Ui.ACCENT);
            selectedPaint.setColor(Ui.AMBER);
            labelPaint.setColor(Ui.TEXT);
            labelPaint.setTextSize(Ui.dp(MapActivity.this, 11));
            setFocusable(true);
        }

        private void projectPoints() {
            points.clear();
            if (pins.isEmpty() || getWidth() == 0) return;
            double minLat = Double.MAX_VALUE, maxLat = -Double.MAX_VALUE;
            double minLon = Double.MAX_VALUE, maxLon = -Double.MAX_VALUE;
            for (Pin pin : pins) {
                minLat = Math.min(minLat, pin.lat);
                maxLat = Math.max(maxLat, pin.lat);
                minLon = Math.min(minLon, pin.lon);
                maxLon = Math.max(maxLon, pin.lon);
            }
            double meanLat = (minLat + maxLat) / 2.0;
            double lonScale = Math.max(0.2, Math.cos(Math.toRadians(meanLat)));
            double spanLat = Math.max(0.001, maxLat - minLat);
            double spanLon = Math.max(0.001, (maxLon - minLon) * lonScale);
            double pad = Ui.dp(MapActivity.this, 28);
            double usableW = Math.max(1, getWidth() - 2 * pad);
            double usableH = Math.max(1, getHeight() - 2 * pad);
            double scale = Math.min(usableW / spanLon, usableH / spanLat);
            double drawnW = spanLon * scale;
            double drawnH = spanLat * scale;
            double originX = (getWidth() - drawnW) / 2.0;
            double originY = (getHeight() - drawnH) / 2.0;
            for (Pin pin : pins) {
                float x = (float) (originX + (pin.lon - minLon) * lonScale * scale);
                float y = (float) (originY + (maxLat - pin.lat) * scale);
                points.add(new float[]{x, y});
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawRect(0, 0, getWidth(), getHeight(), bg);
            for (int i = 1; i <= 3; i++) {
                canvas.drawLine(getWidth() * i / 4f, 0,
                        getWidth() * i / 4f, getHeight(), grid);
                canvas.drawLine(0, getHeight() * i / 4f,
                        getWidth(), getHeight() * i / 4f, grid);
            }
            canvas.drawText("N ↑", Ui.dp(MapActivity.this, 10),
                    Ui.dp(MapActivity.this, 20), labelPaint);
            projectPoints();
            float radius = Ui.dp(MapActivity.this, 9);
            for (int i = 0; i < points.size(); i++) {
                float[] point = points.get(i);
                boolean isSelected = pins.get(i) == selected;
                canvas.drawCircle(point[0], point[1],
                        isSelected ? radius * 1.4f : radius,
                        isSelected ? selectedPaint : pinPaint);
                canvas.drawText(String.valueOf(i + 1),
                        point[0] + radius + 2, point[1] + radius / 2,
                        labelPaint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                projectPoints();
                float bestDistance = Ui.dp(MapActivity.this, 48);
                Pin best = null;
                for (int i = 0; i < points.size(); i++) {
                    float dx = points.get(i)[0] - event.getX();
                    float dy = points.get(i)[1] - event.getY();
                    float distance = (float) Math.hypot(dx, dy);
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = pins.get(i);
                    }
                }
                if (best != null) {
                    select(best);
                    performClick();
                    return true;
                }
            }
            return super.onTouchEvent(event);
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }
    }
}
