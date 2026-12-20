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

    private final List<Pin> pins = new ArrayList<>();
    private Pin selected;
    private LinearLayout root;
    private LinearLayout detail;
    private PlotView plot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);

        collectPins(projectId);
        root.addView(Ui.text(this, "Map", 26, Ui.TEXT));
        root.addView(Ui.text(this,
                (projectId == null ? "All projects" : "This project")
                        + " · " + pins.size() + " GPS capture(s). "
                        + "SiteCam plots coordinates itself and bundles "
                        + "no map tiles; use “Open in maps” for streets.",
                14, Ui.MUTED));

        if (pins.isEmpty()) {
            root.addView(Ui.text(this,
                    "No GPS-stamped captures yet. Captures taken with "
                            + "location permission and a fix will appear "
                            + "here automatically.",
                    15, Ui.MUTED));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }

        plot = new PlotView(this);
        plot.setContentDescription("Plotted map of " + pins.size()
                + " capture locations. The list below has the same pins.");
        plot.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 320)));
        root.addView(plot);

        detail = new LinearLayout(this);
        detail.setOrientation(LinearLayout.VERTICAL);
        root.addView(detail);
        showDetail(null);

        root.addView(Ui.text(this, "Locations", 19, Ui.TEXT));
        Location here = lastKnownLocation();
        boolean imperial = AppSettings.imperial(this);
        for (Pin pin : pins) {
            String distance = "";
            if (here != null) {
                String text = Native.distanceBearing(here.getLatitude(),
                        here.getLongitude(), pin.lat, pin.lon, imperial);
                if (!text.isEmpty()) distance = " · " + text + " from here";
            }
            String label = "📍 " + pin.label + "\n" + pin.projectName
                    + " · " + String.format(Locale.US, "%.6f, %.6f",
                            pin.lat, pin.lon)
                    + distance;
            root.addView(Ui.button(this, label, v -> select(pin)));
        }
        if (here == null) {
            root.addView(Ui.text(this,
                    "Distance/bearing from here needs location permission "
                            + "and a known position.",
                    13, Ui.MUTED));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private void collectPins(String onlyProjectId) {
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
                pin.takenAt = capture.optLong("taken_at");
                pin.label = capture.optString("note").trim().isEmpty()
                        ? capture.optString("file_name")
                        : capture.optString("note").trim();
                pins.add(pin);
            }
        }
        pins.sort((a, b) -> Long.compare(b.takenAt, a.takenAt));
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
