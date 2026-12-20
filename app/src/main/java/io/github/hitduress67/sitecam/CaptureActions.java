package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;

/** Edit / delete dialogs for a capture, shared by the grid and viewer. */
final class CaptureActions {
    private CaptureActions() {}

    static void longPressMenu(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        new AlertDialog.Builder(activity)
                .setTitle(capture.optString("file_name"))
                .setItems(new String[]{"Edit note / tags", "Delete capture"},
                        (dialog, which) -> {
                            if (which == 0) {
                                editDialog(activity, projectId, capture, onChanged);
                            } else {
                                confirmDelete(activity, projectId, capture, onChanged);
                            }
                        })
                .show();
    }

    static void editDialog(Activity activity, String projectId,
                           JSONObject capture, Runnable onChanged) {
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
        new AlertDialog.Builder(activity)
                .setTitle("Delete this capture?")
                .setMessage(capture.optString("file_name")
                        + "\n\nThe photo, its stamped copy and its metadata "
                        + "will be removed from this project. "
                        + "This cannot be undone.")
                .setPositiveButton("Delete", (dialog, which) -> {
                    boolean ok = ProjectStore.deleteCapture(activity, projectId,
                            capture.optString("id"));
                    Toast.makeText(activity,
                            ok ? "Capture deleted." : "Could not delete capture.",
                            Toast.LENGTH_LONG).show();
                    if (ok && onChanged != null) onChanged.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
