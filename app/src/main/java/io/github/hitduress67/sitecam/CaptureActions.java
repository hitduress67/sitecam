package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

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

    static void longPressMenu(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        boolean isVideo = capture.optString("file_name")
                .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        List<String> items = new ArrayList<>();
        items.add("💬 Comments");
        items.add("🔗 Share link (my server)");
        items.add(capture.optBoolean("favourite")
                ? "★ Remove favourite" : "☆ Mark favourite");
        if (CrewStore.canWrite(activity)) {
            items.add("🖼 Use as project cover");
        }
        if (!capture.isNull("latitude") && !capture.isNull("longitude")) {
            items.add("📍 Open in maps");
        }
        if (CrewStore.canWrite(activity)) {
            items.add("Edit note / tags");
            if (!isVideo) items.add("Markup / measure");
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
                    } else if (chosen.startsWith("Markup")) {
                        Intent intent = new Intent(activity,
                                MarkupActivity.class);
                        intent.putExtra(MarkupActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(MarkupActivity.EXTRA_CAPTURE_ID,
                                capture.optString("id"));
                        activity.startActivityForResult(intent, 3);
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
        activity.startActivityForResult(intent, 3);
    }

    /** Upload (if needed) and share the capture's server URL. */
    static void shareLink(Activity activity, String projectId,
                          JSONObject capture) {
        Toast.makeText(activity, "Uploading to your server…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String link = ShareManager.captureLink(
                        activity, projectId, capture);
                activity.runOnUiThread(() -> new AlertDialog.Builder(activity)
                        .setTitle("Share link")
                        .setMessage(link + "\n\n" + ShareManager.HONESTY)
                        .setPositiveButton("Share link", (d, w) ->
                                activity.startActivity(
                                        ShareManager.shareIntent(
                                                capture.optString("file_name")
                                                        + " — SiteCam",
                                                link)))
                        .setNegativeButton("Close", null)
                        .show());
            } catch (Exception e) {
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        e.getMessage(), Toast.LENGTH_LONG).show());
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
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) return;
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
        double lat = capture.optDouble("latitude");
        double lon = capture.optDouble("longitude");
        String uri = String.format(java.util.Locale.US,
                "geo:%f,%f?q=%f,%f(%s)", lat, lon, lat, lon,
                android.net.Uri.encode(capture.optString("file_name")));
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse(uri)));
        } catch (Exception e) {
            Toast.makeText(activity, "No maps app found on this device.",
                    Toast.LENGTH_LONG).show();
        }
    }
}
