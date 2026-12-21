package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Timeline (0.6.0): captures and activity across every project (or
 * one project), newest first, grouped by local day. Tapping an entry
 * opens its capture when it has one, otherwise its project.
 */
public class TimelineActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    private static final int MAX_ENTRIES = 500;

    private LinearLayout root;
    private String onlyProjectId;
    private boolean built;
    private int loadGeneration;

    private static final class Entry {
        long at;
        String projectId;
        String projectName;
        String captureId = "";
        String icon = "•";
        String label;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        onlyProjectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        AppLock.install(getApplication());
        show();
        built = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (built) show();
    }

    private void show() {
        root.removeAllViews();
        Ui.screenHeader(this, root, "Timeline", v -> finish());
        if (onlyProjectId != null && !onlyProjectId.isEmpty()
                && ProjectStore.load(this, onlyProjectId) == null) {
            root.addView(Ui.emptyState(this, "🕘",
                    "That project is gone",
                    "It is no longer on this phone. Everything else "
                            + "is still here.",
                    "Show all projects", v -> {
                        onlyProjectId = null;
                        show();
                    }));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        root.addView(Ui.text(this,
                onlyProjectId == null
                        ? "Photos, videos and updates across all "
                                + "projects, newest first."
                        : "Photos, videos and updates in this "
                                + "project, newest first.",
                14, Ui.MUTED));
        root.addView(Ui.loadingState(this, "Loading your timeline…"));
        root.addView(Ui.button(this, "← Back", v -> finish()));
        // Collecting every project parses every project.json;
        // that belongs off the UI thread.
        int generation = ++loadGeneration;
        String projectId = onlyProjectId;
        new Thread(() -> {
            List<Entry> entries = collect(projectId);
            int total = entries.size();
            List<Entry> shown = total > MAX_ENTRIES
                    ? new ArrayList<>(entries.subList(0, MAX_ENTRIES))
                    : entries;
            runOnUiThread(() -> {
                if (generation != loadGeneration
                        || isFinishing() || isDestroyed()) {
                    return;
                }
                render(shown, total);
            });
        }).start();
    }

    private void render(List<Entry> entries, int total) {
        root.removeAllViews();
        Ui.screenHeader(this, root, "Timeline", v -> finish());
        root.addView(Ui.text(this,
                onlyProjectId == null
                        ? "Photos, videos and updates across all "
                                + "projects, newest first."
                        : "Photos, videos and updates in this "
                                + "project, newest first.",
                14, Ui.MUTED));
        if (total > entries.size()) {
            root.addView(Ui.text(this,
                    "Showing the latest " + entries.size() + " of "
                            + total + ". Older items are still in "
                            + "their projects.",
                    14, Ui.MUTED));
        }
        if (entries.isEmpty()) {
            boolean oneProject = onlyProjectId != null
                    && !onlyProjectId.isEmpty();
            root.addView(Ui.emptyState(this, "🕘", "Nothing yet",
                    "Take a photo in a project and it will show up "
                            + "here, newest first, with comments, "
                            + "forms and uploads.",
                    oneProject ? "Open the project" : "Go to projects",
                    v -> openProjects()));
        }
        String currentDay = null;
        SimpleDateFormat dayFormat =
                new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat timeFormat =
                new SimpleDateFormat("HH:mm", Locale.US);
        for (Entry entry : entries) {
            // taken_at/created_at of 0 (or negative) is "unknown",
            // not 1 January 1970.
            String day = entry.at > 0
                    ? dayFormat.format(new Date(entry.at * 1000))
                    : "unknown";
            if (!day.equals(currentDay)) {
                currentDay = day;
                root.addView(Ui.sectionTitle(this,
                        entry.at > 0 ? dayLabel(entry.at, day)
                                : "Date unknown"));
            }
            String time = entry.at > 0
                    ? timeFormat.format(new Date(entry.at * 1000)) : "";
            String subtitle = onlyProjectId == null
                    ? (time.isEmpty() ? entry.projectName
                            : time + " · " + entry.projectName)
                    : time;
            root.addView(Ui.listRow(this, entry.icon, entry.label,
                    subtitle.isEmpty() ? null : subtitle,
                    v -> open(entry)));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private String dayLabel(long atSeconds, String day) {
        Calendar calendar = Calendar.getInstance();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String today = format.format(calendar.getTime());
        calendar.add(Calendar.DAY_OF_YEAR, -1);
        String yesterday = format.format(calendar.getTime());
        if (day.equals(today)) return "Today";
        if (day.equals(yesterday)) return "Yesterday";
        return new SimpleDateFormat("EEEE d MMMM yyyy", Locale.US)
                .format(new Date(atSeconds * 1000));
    }

    private List<Entry> collect(String onlyProjectId) {
        List<Entry> entries = new ArrayList<>();
        for (JSONObject project : ProjectStore.allProjects(this)) {
            if (onlyProjectId != null
                    && !onlyProjectId.equals(project.optString("id"))) {
                continue;
            }
            JSONArray captures = project.optJSONArray("captures");
            // Id set built with the entries: findCapture per
            // activity event below is O(activity x captures).
            java.util.Set<String> captureIds = new java.util.HashSet<>();
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject capture = captures.optJSONObject(i);
                    if (capture == null) continue;
                    captureIds.add(capture.optString("id"));
                    Entry entry = new Entry();
                    entry.at = capture.optLong("taken_at");
                    entry.projectId = project.optString("id");
                    entry.projectName = project.optString("name");
                    entry.captureId = capture.optString("id");
                    String kind = capture.optString("kind", "photo");
                    entry.icon = "video".equals(kind) ? "🎥"
                            : "document".equals(kind) ? "📄" : "📷";
                    String name = capture.optString("note").trim()
                            .isEmpty()
                            ? capture.optString("file_name").trim()
                            : capture.optString("note").trim();
                    if (name.isEmpty()) {
                        name = "video".equals(kind) ? "Video"
                                : "document".equals(kind) ? "Document"
                                : "Photo";
                    }
                    entry.label =
                            (capture.optBoolean("favourite") ? "★ " : "")
                            + name;
                    entries.add(entry);
                }
            }
            JSONArray activity = project.optJSONArray("activity");
            if (activity != null) {
                for (int i = 0; i < activity.length(); i++) {
                    JSONObject event = activity.optJSONObject(i);
                    if (event == null) continue;
                    // Capture additions are already entries above.
                    if ("capture".equals(event.optString("kind"))
                            && event.optString("detail")
                                    .startsWith("Added a")) {
                        continue;
                    }
                    Entry entry = new Entry();
                    entry.at = event.optLong("created_at");
                    entry.projectId = project.optString("id");
                    entry.projectName = project.optString("name");
                    // An event for a since-deleted capture opens
                    // the project, not a dead viewer.
                    String eventCaptureId = event.optString("capture_id");
                    entry.captureId = !eventCaptureId.isEmpty()
                            && captureIds.contains(eventCaptureId)
                            ? eventCaptureId : "";
                    String actor = event.optString("actor_name");
                    entry.icon = "•";
                    String detail = event.optString("detail").trim();
                    entry.label = (detail.isEmpty() ? "Update" : detail)
                            + (actor.isEmpty() ? "" : " — " + actor);
                    entries.add(entry);
                }
            }
        }
        // Unknown dates (0) sort last, under "Date unknown".
        entries.sort((a, b) -> Long.compare(
                b.at > 0 ? b.at : Long.MIN_VALUE,
                a.at > 0 ? a.at : Long.MIN_VALUE));
        return entries;
    }

    private void openProjects() {
        Intent intent = new Intent(this, MainActivity.class);
        if (onlyProjectId != null && !onlyProjectId.isEmpty()) {
            intent.putExtra(MainActivity.EXTRA_OPEN_PROJECT,
                    onlyProjectId);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private void open(Entry entry) {
        if (!entry.captureId.isEmpty()) {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID,
                    entry.projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID,
                    entry.captureId);
            startActivity(intent);
            return;
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(MainActivity.EXTRA_OPEN_PROJECT, entry.projectId);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }
}
