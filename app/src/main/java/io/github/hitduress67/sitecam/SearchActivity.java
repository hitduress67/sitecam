package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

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
    private Button searchButton;
    private Button clearButton;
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
                "Find projects, photos, notes, comments and invoices "
                        + "saved on this phone. Nothing leaves it.",
                14, Ui.MUTED));
        queryField = Ui.field(this, root, "Search", "");
        queryField.setHint("e.g. boiler, before, INV-7, a client name");
        queryField.setContentDescription("Search");
        queryField.setSingleLine(true);
        queryField.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        queryField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch();
                return true;
            }
            return false;
        });
        searchButton = Ui.primaryButton(this, "Search", v -> runSearch());
        root.addView(searchButton);
        clearButton = Ui.button(this, "Clear search", v -> clearSearch());
        // Nothing to clear yet: a Clear button that clears an
        // empty box is a dead control. It appears with the text.
        clearButton.setVisibility(View.GONE);
        root.addView(clearButton);
        queryField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence t,
                    int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence t,
                    int start, int before, int count) {
                clearButton.setVisibility(t.toString().trim().isEmpty()
                        && !searched ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(Editable t) {}
        });
        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        root.addView(results);
        showHint();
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

    /** Starting point; the field and Search button above are the
     *  one clear action, so the card needs no button of its own. */
    private void showHint() {
        results.removeAllViews();
        results.addView(Ui.emptyState(this, "🔍",
                "Search this phone",
                "Type a word or two, then tap Search. Every word "
                        + "must match; the best matches come first.",
                null, null));
    }

    private void clearSearch() {
        searchGeneration++;
        searched = false;
        queryField.setText("");
        clearButton.setVisibility(View.GONE);
        Ui.setButtonEnabled(this, searchButton, true, true);
        showHint();
        focusQuery(false);
    }

    private void focusQuery(boolean selectAll) {
        queryField.requestFocus();
        if (selectAll) queryField.selectAll();
        InputMethodManager keyboard = (InputMethodManager)
                getSystemService(Context.INPUT_METHOD_SERVICE);
        if (keyboard != null) {
            keyboard.showSoftInput(queryField,
                    InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void runSearch() {
        String query = queryField.getText().toString().trim();
        int generation = ++searchGeneration;
        results.removeAllViews();
        if (query.isEmpty()) {
            searched = false;
            results.addView(Ui.emptyState(this, "🔍",
                    "Type something first",
                    "For example a client name, a word from a note, "
                            + "or an invoice number.",
                    "Start typing", v -> focusQuery(false)));
            return;
        }
        searched = true;
        clearButton.setVisibility(View.VISIBLE);
        // One search at a time, and get the keyboard out of the
        // way so the results are actually visible.
        Ui.setButtonEnabled(this, searchButton, false, true);
        InputMethodManager keyboard = (InputMethodManager)
                getSystemService(Context.INPUT_METHOD_SERVICE);
        if (keyboard != null) {
            keyboard.hideSoftInputFromWindow(
                    queryField.getWindowToken(), 0);
        }
        results.addView(Ui.loadingState(this,
                "Searching for “" + query + "”…"));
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
                Ui.setButtonEnabled(this, searchButton, true, true);
                if (resultJson == null) {
                    results.removeAllViews();
                    results.addView(Ui.emptyState(this, "⚠",
                            "Search didn't work",
                            "Something went wrong searching this "
                                    + "phone. Your projects are "
                                    + "unchanged."
                                    + (resultFailure == null ? ""
                                            : "\n\nDetail: "
                                                    + resultFailure),
                            "Try again", v -> runSearch()));
                    results.announceForAccessibility(
                            "Search didn't work. Try again.");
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
            results.addView(Ui.emptyState(this, "🔍",
                    "No matches for “" + query + "”",
                    "Try fewer words, or check the spelling. Every "
                            + "word you type must match.",
                    "Edit search", v -> focusQuery(true)));
            results.announceForAccessibility(
                    "No matches for " + query);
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
        TextView count = Ui.text(this,
                shown + (shown == 1 ? " match" : " matches")
                            + " for “" + query + "”",
                15, Ui.NAVY);
        count.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        results.addView(count);
        results.announceForAccessibility(count.getText());
        addGroup("Projects", "🗂", grouped.get("project"));
        addGroup("Photos & videos", "📷", grouped.get("capture"));
        addGroup("Comments", "💬", grouped.get("comment"));
        addGroup("Estimates & invoices", "🧾", grouped.get("invoice"));
        addGroup("Other", "•", other);
    }

    private void addGroup(String heading, String icon,
                          List<JSONObject> hits) {
        if (hits == null || hits.isEmpty()) return;
        results.addView(Ui.sectionTitle(this, heading));
        for (JSONObject hit : hits) {
            // Same row language as the rest of the app: bold
            // title, muted project/snippet, chevron. Centred
            // multi-line button text was hard to scan.
            String title = hit.optString("title").trim();
            if (title.isEmpty()) title = "Untitled";
            String project = hit.optString("project_name").trim();
            String snippet = hit.optString("snippet").trim();
            String subtitle = project.isEmpty() ? snippet
                    : snippet.isEmpty() || snippet.equals(project)
                            ? project : project + " · " + snippet;
            results.addView(Ui.listRow(this, icon, title,
                    subtitle.isEmpty() ? null : subtitle,
                    v -> open(hit)));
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
