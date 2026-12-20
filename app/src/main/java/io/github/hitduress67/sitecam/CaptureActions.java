package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Capture actions shared by the grid and viewer: comments, share
 * link, edit, markup and delete — gated by crew role (0.5.0):
 * viewers get comments (read-only) and share links, crew can edit
 * and mark up, only admins can delete.
 */
final class CaptureActions {
    private CaptureActions() {}

    /** Request code shared with MainActivity's REQ_VIEWER (3): the
     *  caller just refreshes on return. PhotoViewerActivity also
     *  treats 3 as "reload" for comments opened from there. */
    static final int REQ_REFRESH = 3;
    private static final java.util.concurrent.atomic.AtomicBoolean SHARING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static void longPressMenu(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        List<String> items = new ArrayList<>();
        items.add("💬 Comments");
        items.add("🔗 Share link (my server)");
        // Favourite is shared project metadata, not a personal
        // bookmark: viewers (read-only) do not get to change it.
        if (CrewStore.canWrite(activity)) {
            items.add(capture.optBoolean("favourite")
                    ? "★ Remove favourite" : "☆ Mark favourite");
        }
        if (CrewStore.canWrite(activity)) {
            items.add("🖼 Use as project cover");
        }
        if (!capture.isNull("latitude") && !capture.isNull("longitude")) {
            items.add("📍 Open in maps");
        }
        if (CrewStore.canWrite(activity)) {
            items.add("Edit note / tags");
            if (!isVideo) items.add("Markup / measure");
            if (!isVideo) items.add("🔍 Photo check (sharpness & similar)");
        }
        if (CrewStore.isAdmin(activity)) {
            items.add("Delete capture");
        }
        new AlertDialog.Builder(activity)
                .setTitle(capture.optString("file_name"))
                .setItems(items.toArray(new String[0]), (dialog, which) -> {
                    String chosen = items.get(which);
                    if (chosen.startsWith("💬")) {
                        openComments(activity, projectId, capture);
                    } else if (chosen.startsWith("🔗")) {
                        shareLink(activity, projectId, capture);
                    } else if (chosen.contains("favourite")) {
                        toggleFavourite(activity, projectId, capture, onChanged);
                    } else if (chosen.contains("cover")) {
                        setCover(activity, projectId, capture, onChanged);
                    } else if (chosen.contains("maps")) {
                        openInMaps(activity, capture);
                    } else if (chosen.startsWith("Edit")) {
                        editDialog(activity, projectId, capture, onChanged);
                    } else if (chosen.startsWith("🔍")) {
                        photoCheck(activity, projectId, capture,
                                onChanged);
                    } else if (chosen.startsWith("Markup")) {
                        Intent intent = new Intent(activity,
                                MarkupActivity.class);
                        intent.putExtra(MarkupActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(MarkupActivity.EXTRA_CAPTURE_ID,
                                capture.optString("id"));
                        activity.startActivityForResult(intent, REQ_REFRESH);
                    } else {
                        confirmDelete(activity, projectId, capture,
                                onChanged);
                    }
                })
                .show();
    }

    static void openComments(Activity activity, String projectId,
                             JSONObject capture) {
        Intent intent = new Intent(activity, FeedActivity.class);
        intent.putExtra(FeedActivity.EXTRA_PROJECT_ID, projectId);
        intent.putExtra(FeedActivity.EXTRA_CAPTURE_ID,
                capture.optString("id"));
        activity.startActivityForResult(intent, REQ_REFRESH);
    }

    /** Upload (if needed) and share the capture's server URL. */
    static void shareLink(Activity activity, String projectId,
                          JSONObject capture) {
        if (!SHARING.compareAndSet(false, true)) {
            Toast.makeText(activity, "Already preparing a share link…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "Uploading to your server…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String link = ShareManager.captureLink(
                        activity, projectId, capture);
                activity.runOnUiThread(() -> {
                    SHARING.set(false);
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    new AlertDialog.Builder(activity)
                            .setTitle("Share link")
                            .setMessage(link + "\n\n" + ShareManager.HONESTY)
                            .setPositiveButton("Share link", (d, w) ->
                                    activity.startActivity(
                                            ShareManager.shareIntent(
                                                    capture.optString("file_name")
                                                            + " — SiteCam",
                                                    link)))
                            .setNegativeButton("Close", null)
                            .show();
                });
            } catch (Exception e) {
                String message = e.getMessage() == null
                        ? "Could not create a share link." : e.getMessage();
                activity.runOnUiThread(() -> {
                    SHARING.set(false);
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        Toast.makeText(activity, message,
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    static void editDialog(Activity activity, String projectId,
                           JSONObject capture, Runnable onChanged) {
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText note = new EditText(activity);
        note.setHint("Note (e.g. Before: old boiler still in)");
        note.setText(capture.optString("note"));
        EditText tags = new EditText(activity);
        tags.setHint("Tags, comma separated (e.g. before, boiler)");
        tags.setText(ProjectStore.tagsCsv(capture));
        form.addView(note);
        form.addView(tags);
        // On-device tag suggestions (GPS cluster, same-day tags,
        // trade words, quality flags) with reasons. Tapping the
        // button only fills the field — Save still decides.
        JSONObject project = ProjectStore.load(activity, projectId);
        JSONArray suggestions = new JSONArray();
        if (project != null) {
            try {
                suggestions = new JSONArray(Native.suggestTagsJson(
                        project.toString(), capture.optString("id")));
            } catch (Exception ignored) {
            }
        }
        if (suggestions.length() > 0) {
            StringBuilder label = new StringBuilder("Suggested tags: ");
            List<String> suggestedTags = new ArrayList<>();
            for (int i = 0; i < suggestions.length(); i++) {
                JSONObject suggestion = suggestions.optJSONObject(i);
                if (suggestion == null) continue;
                if (!suggestedTags.isEmpty()) label.append(", ");
                label.append(suggestion.optString("tag"))
                        .append(" (")
                        .append(suggestion.optString("reason"))
                        .append(")");
                suggestedTags.add(suggestion.optString("tag"));
            }
            android.widget.TextView suggestionText =
                    new android.widget.TextView(activity);
            suggestionText.setText(label.toString());
            suggestionText.setPadding(0, 16, 0, 8);
            form.addView(suggestionText);
            android.widget.Button addSuggested =
                    new android.widget.Button(activity);
            addSuggested.setText("Add suggested tags");
            addSuggested.setAllCaps(false);
            addSuggested.setMinHeight(48);
            addSuggested.setOnClickListener(v -> {
                String current = tags.getText().toString().trim();
                java.util.Set<String> present = new java.util.HashSet<>();
                for (String t : current.split(",")) {
                    present.add(t.trim().toLowerCase(
                            java.util.Locale.US));
                }
                StringBuilder merged = new StringBuilder(current);
                for (String tag : suggestedTags) {
                    if (present.add(tag.toLowerCase(
                            java.util.Locale.US))) {
                        if (merged.length() > 0) merged.append(", ");
                        merged.append(tag);
                    }
                }
                tags.setText(merged.toString());
            });
            form.addView(addSuggested);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Edit capture")
                .setView(form)
                .setPositiveButton("Save", (dialog, which) -> {
                    boolean ok = ProjectStore.updateNoteTags(activity, projectId,
                            capture.optString("id"),
                            note.getText().toString(), tags.getText().toString());
                    Toast.makeText(activity,
                            ok ? "Capture updated." : "Could not update capture.",
                            Toast.LENGTH_LONG).show();
                    if (ok && onChanged != null) onChanged.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * On-device photo check: sharpness/exposure verdict plus the
     * closest similar capture in the project, if any. Analysis
     * runs off the UI thread and is stored on the capture.
     */
    static void photoCheck(Activity activity, String projectId,
                           JSONObject capture, Runnable onChanged) {
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(activity, "Analysing on this phone…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            JSONObject analysis = ImageAnalysis.analyseAndStore(
                    activity, projectId, capture);
            String similarTo = null;
            if (analysis != null) {
                JSONObject project = ProjectStore.load(
                        activity, projectId);
                similarTo = ImageAnalysis.nearestMatch(project,
                        analysis.optString("phash"),
                        capture.optString("id"));
            }
            String message = ImageAnalysis.describe(analysis)
                    + (similarTo == null ? ""
                            : "\n\n≈ Looks like earlier capture "
                                    + similarTo
                                    + " (near-duplicate check).");
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                new AlertDialog.Builder(activity)
                        .setTitle("Photo check — "
                                + capture.optString("file_name"))
                        .setMessage(message)
                        .setPositiveButton("Done", null)
                        .show();
                if (analysis != null && onChanged != null) {
                    onChanged.run();
                }
            });
        }).start();
    }

    static void confirmDelete(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        if (!CrewStore.isAdmin(activity)) {
            Toast.makeText(activity,
                    "Only an admin profile can delete captures.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Delete this capture?")
                .setMessage(capture.optString("file_name")
                        + "\n\nThe photo, its stamped/markup/scan copies, "
                        + "voice note, comments and metadata "
                        + "will be removed from this project. "
                        + "This cannot be undone.")
                .setPositiveButton("Delete", (dialog, which) -> {
                    boolean ok = ProjectStore.deleteCapture(activity, projectId,
                            capture.optString("id"));
                    if (ok) {
                        ActivityLog.log(activity, projectId, "capture",
                                "Deleted capture "
                                        + capture.optString("file_name"), "");
                    }
                    Toast.makeText(activity,
                            ok ? "Capture deleted." : "Could not delete capture.",
                            Toast.LENGTH_LONG).show();
                    if (ok && onChanged != null) onChanged.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
    /** Star/unstar a capture (0.6.0); stored in project.json + sidecar. */
    static void toggleFavourite(Activity activity, String projectId,
                                JSONObject capture, Runnable onChanged) {
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean now = !capture.optBoolean("favourite");
        try {
            JSONObject patch = new JSONObject();
            patch.put("favourite", now);
            JSONObject updated = ProjectStore.updateCapture(
                    activity, projectId, capture.optString("id"), patch);
            Toast.makeText(activity, updated == null
                    ? "Could not update the capture."
                    : now ? "★ Marked favourite." : "Favourite removed.",
                    Toast.LENGTH_SHORT).show();
            if (updated != null && onChanged != null) onChanged.run();
        } catch (Exception e) {
            Toast.makeText(activity, "Could not update the capture.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Make this capture the project's cover photo (0.6.0). */
    static void setCover(Activity activity, String projectId,
                         JSONObject capture, Runnable onChanged) {
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        JSONObject project = projectId == null ? null
                : ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Could not set the cover photo.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        try {
            project.put("cover_capture_id", capture.optString("id"));
            ProjectStore.save(activity, project);
            Toast.makeText(activity, "Cover photo set.",
                    Toast.LENGTH_SHORT).show();
            if (onChanged != null) onChanged.run();
        } catch (Exception e) {
            Toast.makeText(activity, "Could not set the cover photo.",
                    Toast.LENGTH_LONG).show();
        }
    }

    static void openInMaps(Activity activity, JSONObject capture) {
        if (capture.isNull("latitude") || capture.isNull("longitude")) {
            Toast.makeText(activity, "No GPS location on this capture.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        double lat = capture.optDouble("latitude");
        double lon = capture.optDouble("longitude");
        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
            Toast.makeText(activity, "GPS location on this capture "
                    + "looks invalid.", Toast.LENGTH_LONG).show();
            return;
        }
        String uri = String.format(java.util.Locale.US,
                "geo:%f,%f?q=%f,%f(%s)", lat, lon, lat, lon,
                android.net.Uri.encode(capture.optString("file_name")));
        try {
            AppLock.beginExternalActivity();
            activity.startActivity(new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse(uri)));
        } catch (Exception e) {
            Toast.makeText(activity, "No maps app found on this device.",
                    Toast.LENGTH_LONG).show();
        }
    }
}
