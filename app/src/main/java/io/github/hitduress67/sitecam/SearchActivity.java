package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Search (0.6.0) across every project on the phone: project
 * name/client/address, capture notes/tags/codes/transcripts/document
 * text/authors, comments and invoices. Scoring and AND-token
 * matching live in the Rust core; this screen groups the ranked hits
 * and taps through to the project or capture.
 */
public class SearchActivity extends Activity {
    private LinearLayout root;
    private EditText queryField;
    private LinearLayout results;
    /** Only the newest search may paint results. */
    private int searchGeneration;
    private boolean searched;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        AppLock.install(getApplication());

        Ui.screenHeader(this, root, "Search", v -> finish());
        root.addView(Ui.text(this,
                "Projects, clients, addresses, notes, tags, codes, "
                        + "transcripts, comments and invoices — on this "
                        + "phone, nothing leaves it.",
                14, Ui.MUTED));
        queryField = Ui.field(this, root,
                "Search (e.g. boiler, before, INV-7, a client name)", "");
        queryField.setSingleLine(true);
        queryField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        queryField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch();
                return true;
            }
            return false;
        });
        root.addView(Ui.primaryButton(this, "🔍 Search", v -> runSearch()));
        root.addView(Ui.button(this, "✕ Clear search", v -> {
            searchGeneration++;
            searched = false;
            queryField.setText("");
            results.removeAllViews();
            results.addView(Ui.text(this,
                    "Type a word or two. Every word must match; the "
                            + "best matches come first.",
                    15, Ui.MUTED));
            queryField.requestFocus();
        }));
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        root.addView(results);
        results.addView(Ui.text(this,
                "Type a word or two. Every word must match; the best "
                        + "matches come first.",
                15, Ui.MUTED));
        root.addView(Ui.button(this, "← Back", v -> finish()));
        if (savedInstanceState != null) {
            String restored = savedInstanceState.getString("query", "");
            if (!restored.isEmpty()) {
                queryField.setText(restored);
                runSearch();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (queryField != null) {
            outState.putString("query",
                    queryField.getText().toString());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Data may have changed while a hit was open (capture
        // edited/deleted, comment added): re-run rather than show
        // stale results.
        if (searched && queryField != null
                && !queryField.getText().toString().trim().isEmpty()) {
            runSearch();
        }
    }

    private void runSearch() {
        String query = queryField.getText().toString().trim();
        int generation = ++searchGeneration;
        results.removeAllViews();
        if (query.isEmpty()) {
            searched = false;
            results.addView(Ui.text(this,
                    "Type something to search for first.", 15, Ui.MUTED));
            return;
        }
        searched = true;
        results.addView(Ui.text(this, "Searching…", 15, Ui.MUTED));
        new Thread(() -> {
            String json;
            String failure = null;
            try {
                json = Native.searchJson(
                        ProjectStore.allProjectsJson(this), query);
            } catch (Exception e) {
                json = null;
                failure = e.getMessage();
            }
            String resultJson = json;
            String resultFailure = failure;
            runOnUiThread(() -> {
                // A slower earlier search must not overwrite a
                // newer one's results.
                if (generation != searchGeneration
                        || isFinishing() || isDestroyed()) {
                    return;
                }
                if (resultJson == null) {
                    results.removeAllViews();
                    results.addView(Ui.text(this,
                            "Search failed"
                                    + (resultFailure == null ? "."
                                            : ": " + resultFailure),
                            15, Ui.DESTRUCTIVE));
                    return;
                }
                showResults(query, resultJson);
            });
        }).start();
    }

    private void showResults(String query, String json) {
        results.removeAllViews();
        JSONArray hits;
        try {
            hits = new JSONArray(json);
        } catch (Exception e) {
            hits = new JSONArray();
        }
        if (hits.length() == 0) {
            results.addView(Ui.text(this,
                    "No matches for “" + query + "”. Try fewer words, "
                            + "or check the spelling.",
                    15, Ui.MUTED));
            return;
        }
        Map<String, List<JSONObject>> grouped = new LinkedHashMap<>();
        grouped.put("project", new ArrayList<>());
        grouped.put("capture", new ArrayList<>());
        grouped.put("comment", new ArrayList<>());
        grouped.put("invoice", new ArrayList<>());
        List<JSONObject> other = new ArrayList<>();
        int shown = 0;
        for (int i = 0; i < hits.length(); i++) {
            JSONObject hit = hits.optJSONObject(i);
            if (hit == null) continue;
            List<JSONObject> bucket = grouped.get(hit.optString("kind"));
            // Unknown kinds are shown under Other, never counted
            // in the header and then silently dropped.
            if (bucket == null) bucket = other;
            bucket.add(hit);
            shown++;
        }
        results.addView(Ui.text(this,
                shown + (shown == 1 ? " match" : " matches")
                            + " for “" + query + "”",
                15, Ui.ACCENT));
        addGroup("Projects", grouped.get("project"));
        addGroup("Captures", grouped.get("capture"));
        addGroup("Comments", grouped.get("comment"));
        addGroup("Estimates & invoices", grouped.get("invoice"));
        addGroup("Other", other);
    }

    private void addGroup(String heading, List<JSONObject> hits) {
        if (hits == null || hits.isEmpty()) return;
        results.addView(Ui.sectionTitle(this, heading));
        for (JSONObject hit : hits) {
            String label = hit.optString("title")
                    + "\n" + hit.optString("project_name")
                    + (hit.optString("snippet").isEmpty() ? ""
                            : " · " + hit.optString("snippet"));
            results.addView(Ui.button(this, label, v -> open(hit)));
        }
    }

    private void open(JSONObject hit) {
        String projectId = hit.optString("project_id");
        String captureId = hit.optString("capture_id");
        String kind = hit.optString("kind");
        if (projectId == null || projectId.isEmpty()
                || ProjectStore.load(this, projectId) == null) {
            // No dead end: say so and land on the project list.
            android.widget.Toast.makeText(this,
                    "That project is no longer on this phone.",
                    android.widget.Toast.LENGTH_LONG).show();
            Intent intent = new Intent(this, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
            return;
        }
        if ("comment".equals(kind)) {
            // A comment hit opens the comments, not the viewer.
            Intent intent = new Intent(this, FeedActivity.class);
            intent.putExtra(FeedActivity.EXTRA_PROJECT_ID, projectId);
            if (!captureId.isEmpty()) {
                intent.putExtra(FeedActivity.EXTRA_CAPTURE_ID, captureId);
            }
            startActivity(intent);
            return;
        }
        if (!captureId.isEmpty() && "capture".equals(kind)) {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID, captureId);
            startActivity(intent);
            return;
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(MainActivity.EXTRA_OPEN_PROJECT, projectId);
        if ("invoice".equals(kind)) {
            intent.putExtra(MainActivity.EXTRA_OPEN_INVOICES, true);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }
}
