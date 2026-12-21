package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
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
        String kind = "photo";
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
        root.addView(Ui.loadingState(this, "Loading places…"));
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
            root.addView(Ui.emptyState(this, "📍",
                    "That project is gone",
                    "It is no longer on this phone. Places from "
                            + "your other projects are still here.",
                    "Show all projects", v -> {
                        projectId = null;
                        show();
                    }));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        Ui.screenHeader(this, root, "Map", v -> finish());
        root.addView(Ui.text(this,
                pins.size()
                        + (pins.size() == 1 ? " location" : " locations")
                        + " from your photos, videos and documents"
                        + (projectId == null
                                ? " across all projects."
                                : " in this project.")
                        + " Tap a numbered pin to see it, or choose "
                        + "from the list below.",
                14, Ui.MUTED));

        if (pins.isEmpty()) {
            boolean permitted = checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(
                            Manifest.permission.ACCESS_COARSE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED;
            root.addView(Ui.emptyState(this, "📍",
                    "No places yet",
                    permitted
                            ? "Photos taken from now on will appear "
                                    + "here with the place they were "
                                    + "taken. Open a project and take "
                                    + "the first one."
                            : "SiteCam needs location permission to "
                                    + "stamp where a photo was taken. "
                                    + "Allow it and new photos will "
                                    + "appear here.",
                    permitted ? "Go to projects" : "Allow location",
                    v -> {
                        if (permitted) {
                            Intent intent = new Intent(this,
                                    MainActivity.class);
                            intent.addFlags(
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            startActivity(intent);
                            finish();
                        } else {
                            requestPermissions(new String[]{
                                    Manifest.permission
                                            .ACCESS_FINE_LOCATION},
                                    REQ_LOCATION);
                        }
                    }));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }

        plot = new PlotView(this);
        // Summary only: reciting up to 200 pins here duplicated
        // the list below and buried the actual controls.
        plot.setContentDescription("Map plot of " + pins.size()
                + " locations, numbered as in the list below. "
                + "Choose a place from the Locations list.");
        plot.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        plot.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 320)));
        root.addView(plot);

        detail = Ui.card(this);
        root.addView(detail);
        showDetail(null);

        Location here = lastKnownLocation();
        boolean imperial = AppSettings.imperial(this);
        if (here == null) {
            // Above the list, not after up to 200 rows where
            // nobody would ever reach it.
            boolean permitted = checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(
                            Manifest.permission.ACCESS_COARSE_LOCATION)
                            == PackageManager.PERMISSION_GRANTED;
            root.addView(Ui.text(this, permitted
                    ? "Distances from where you are now will appear "
                            + "once this phone has a fresh position."
                    : "Allow location to see how far each place is "
                            + "from where you are now.",
                    13, Ui.MUTED));
            if (!permitted) {
                root.addView(Ui.button(this, "Allow location",
                        v -> requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION},
                                REQ_LOCATION)));
            }
        }
        root.addView(Ui.sectionTitle(this, "Locations"));
        if (pins.size() > MAX_LISTED) {
            root.addView(Ui.text(this,
                    "Showing the latest " + MAX_LISTED + " of "
                            + pins.size() + " places; every pin is "
                            + "on the plot above.",
                    14, Ui.MUTED));
        }
        for (int i = 0; i < Math.min(pins.size(), MAX_LISTED); i++) {
            Pin pin = pins.get(i);
            String distance = "";
            if (here != null) {
                String text = Native.distanceBearing(here.getLatitude(),
                        here.getLongitude(), pin.lat, pin.lon, imperial);
                if (!text.isEmpty()) distance = " · " + text + " from here";
            }
            // Same number as the pin on the plot, in the icon
            // circle. Raw coordinates moved to the detail card
            // above; the list stays scannable.
            String subtitle = pin.projectName + distance;
            root.addView(Ui.listRow(this, String.valueOf(i + 1),
                    pin.label, subtitle, v -> {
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
                pin.kind = capture.optString("kind", "photo");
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
                        ? capture.optString("file_name").trim()
                        : capture.optString("note").trim();
                if (pin.label.isEmpty()) {
                    pin.label = "video".equals(pin.kind) ? "Video"
                            : "document".equals(pin.kind) ? "Document"
                            : "Photo";
                }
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
                    "Tap a numbered pin, or choose a place below, "
                            + "to see it here.",
                    14, Ui.MUTED));
            return;
        }
        TextView name = Ui.text(this, pin.label, 16, Ui.TEXT);
        name.setTypeface(Typeface.create(
                "sans-serif-medium", Typeface.BOLD));
        detail.addView(name);
        detail.addView(Ui.text(this,
                pin.projectName + " · "
                        + AppSettings.stamp(this, pin.takenAt,
                                pin.lat, pin.lon, true),
                14, Ui.MUTED));
        String viewLabel = "video".equals(pin.kind) ? "View video"
                : "document".equals(pin.kind) ? "View document"
                : "View photo";
        detail.addView(Ui.primaryButton(this, viewLabel, v -> {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, pin.projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID, pin.captureId);
            startActivity(intent);
        }));
        detail.addView(Ui.button(this, "Open in maps app",
                v -> openInMaps(pin)));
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
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<float[]> points = new ArrayList<>();

        PlotView(Context context) {
            super(context);
            bg.setColor(Ui.CARD);
            grid.setColor(Color.argb(255, 0xE6, 0xE8, 0xEB));
            grid.setStrokeWidth(1f);
            pinPaint.setColor(Ui.ACCENT);
            selectedPaint.setColor(Ui.AMBER);
            labelPaint.setColor(Ui.NAVY);
            labelPaint.setTypeface(Typeface.create(
                    "sans-serif-medium", Typeface.BOLD));
            labelPaint.setTextSize(Ui.dp(MapActivity.this, 12));
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(Ui.dp(MapActivity.this, 2));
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
                float r = isSelected ? radius * 1.4f : radius;
                canvas.drawCircle(point[0], point[1], r,
                        isSelected ? selectedPaint : pinPaint);
                // White ring separates overlapping pins; the
                // selected amber pin also gets a navy ring, as
                // amber alone is ~2:1 on white.
                ringPaint.setColor(Color.WHITE);
                canvas.drawCircle(point[0], point[1], r, ringPaint);
                if (isSelected) {
                    ringPaint.setColor(Ui.NAVY);
                    canvas.drawCircle(point[0], point[1],
                            r + Ui.dp(MapActivity.this, 2), ringPaint);
                }
                String number = String.valueOf(i + 1);
                float textX = Math.min(point[0] + r + Ui.dp(
                                MapActivity.this, 3),
                        getWidth() - labelPaint.measureText(number)
                                - Ui.dp(MapActivity.this, 4));
                canvas.drawText(number, Math.max(Ui.dp(
                                MapActivity.this, 4), textX),
                        point[1] + radius / 2, labelPaint);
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
