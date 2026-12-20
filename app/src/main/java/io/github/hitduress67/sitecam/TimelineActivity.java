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

    private static final class Entry {
        long at;
        String projectId;
        String projectName;
        String captureId = "";
        String label;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String onlyProjectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);

        root.addView(Ui.text(this, "Timeline", 26, Ui.TEXT));
        root.addView(Ui.text(this,
                onlyProjectId == null
                        ? "Captures and activity across all projects."
                        : "Captures and activity in this project.",
                14, Ui.MUTED));

        List<Entry> entries = collect(onlyProjectId);
        if (entries.isEmpty()) {
            root.addView(Ui.text(this,
                    "Nothing yet. Captures, comments, forms, invoices, "
                            + "uploads and syncs will land here by day.",
                    15, Ui.MUTED));
        }
        String currentDay = null;
        SimpleDateFormat dayFormat =
                new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat timeFormat =
                new SimpleDateFormat("HH:mm", Locale.US);
        for (Entry entry : entries) {
            String day = dayFormat.format(new Date(entry.at * 1000));
            if (!day.equals(currentDay)) {
                currentDay = day;
                root.addView(Ui.text(this, dayLabel(entry.at, day),
                        19, Ui.ACCENT));
            }
            String label = timeFormat.format(new Date(entry.at * 1000))
                    + " · " + entry.label
                    + (onlyProjectId == null
                            ? "\n" + entry.projectName : "");
            root.addView(Ui.button(this, label, v -> open(entry)));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private String dayLabel(long atSeconds, String day) {
        Calendar calendar = Calendar.getInstance();
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String today = format.format(calendar.getTime());
        calendar.add(Calendar.DAY_OF_YEAR, -1);
        String yesterday = format.format(calendar.getTime());
        if (day.equals(today)) return "Today · " + day;
        if (day.equals(yesterday)) return "Yesterday · " + day;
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
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject capture = captures.optJSONObject(i);
                    if (capture == null) continue;
                    Entry entry = new Entry();
                    entry.at = capture.optLong("taken_at");
                    entry.projectId = project.optString("id");
                    entry.projectName = project.optString("name");
                    entry.captureId = capture.optString("id");
                    String kind = capture.optString("kind", "photo");
                    String icon = "video".equals(kind) ? "🎥"
                            : "document".equals(kind) ? "📄" : "📷";
                    entry.label = icon + " "
                            + (capture.optBoolean("favourite") ? "★ " : "")
                            + (capture.optString("note").trim().isEmpty()
                                    ? capture.optString("file_name")
                                    : capture.optString("note").trim());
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
                    entry.captureId = event.optString("capture_id");
                    String actor = event.optString("actor_name");
                    entry.label = "• " + event.optString("detail")
                            + (actor.isEmpty() ? "" : " — " + actor);
                    entries.add(entry);
                }
            }
        }
        entries.sort((a, b) -> Long.compare(b.at, a.at));
        if (entries.size() > 500) {
            return new ArrayList<>(entries.subList(0, 500));
        }
        return entries;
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
