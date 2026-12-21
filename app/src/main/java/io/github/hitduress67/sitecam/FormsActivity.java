package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Forms & checklists (0.4.0): instances from built-in templates
 * (first fix, second fix, snagging) or the user's own saved
 * templates. Required-photo items cannot be ticked until a photo is
 * attached (taken now or picked from the project's captures);
 * required text/number/yes-no/date fields are validated by the Rust
 * core, which also reports completion %.
 */
public class FormsActivity extends Activity {
    public static final String EXTRA_PROJECT_ID = "project_id";
    private static final int REQ_CAMERA = 1;
    private static final int REQ_IMPORT_TEMPLATES = 2;
    /** True while the template gallery is the visible screen
     *  (Back returns to the form list, not out of the screen). */
    private boolean showingGallery;

    private LinearLayout root;
    private String projectId;
    private String openFormId;
    private String pendingFormId;
    private String pendingItemId;
    private String pendingPhotoName;
    /** Unsaved edits, keyed by form id + item id: two forms from
     *  one template share item ids and must not share drafts. */
    private final java.util.Map<String, String> drafts =
            new java.util.HashMap<>();
    private boolean suppressCheckListener;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        if (savedInstanceState != null) {
            openFormId = savedInstanceState.getString("open_form_id");
            pendingFormId = savedInstanceState.getString(
                    "pending_form_id");
            pendingItemId = savedInstanceState.getString(
                    "pending_item_id");
            pendingPhotoName = savedInstanceState.getString(
                    "pending_photo_name");
            Bundle draftBundle = savedInstanceState.getBundle("drafts");
            if (draftBundle != null) {
                for (String key : draftBundle.keySet()) {
                    drafts.put(key, draftBundle.getString(key, ""));
                }
            }
        }
        if (openFormId != null) showForm(openFormId);
        else showList();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("open_form_id", openFormId);
        outState.putString("pending_form_id", pendingFormId);
        outState.putString("pending_item_id", pendingItemId);
        outState.putString("pending_photo_name", pendingPhotoName);
        Bundle draftBundle = new Bundle();
        for (java.util.Map.Entry<String, String> e
                : drafts.entrySet()) {
            draftBundle.putString(e.getKey(), e.getValue());
        }
        outState.putBundle("drafts", draftBundle);
    }

    @Override
    public void onBackPressed() {
        if (openFormId != null || showingGallery) showList();
        else super.onBackPressed();
    }

    private JSONObject loadProject() {
        return ProjectStore.load(this, projectId);
    }

    private boolean saveProject(JSONObject project) {
        try {
            ProjectStore.save(this, project);
            return true;
        } catch (Exception e) {
            toast("Could not save: " + e.getMessage());
            return false;
        }
    }

    private JSONObject findForm(JSONObject project, String formId) {
        JSONArray forms = project == null ? null : project.optJSONArray("forms");
        if (forms == null) return null;
        for (int i = 0; i < forms.length(); i++) {
            JSONObject form = forms.optJSONObject(i);
            if (form != null && formId != null
                    && formId.equals(form.optString("id"))) return form;
        }
        return null;
    }

    private JSONObject findItem(JSONObject form, String itemId) {
        JSONArray items = form == null ? null : form.optJSONArray("items");
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && itemId != null
                    && itemId.equals(item.optString("id"))) return item;
        }
        return null;
    }

    private JSONObject validation(JSONObject form) {
        try {
            return new JSONObject(Native.formValidationJson(form.toString()));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ---------- list ----------

    private void showList() {
        openFormId = null;
        showingGallery = false;
        JSONObject project = loadProject();
        root.removeAllViews();
        Ui.screenHeader(this, root, "Forms & checklists", v -> finish());
        if (project == null) {
            root.addView(Ui.text(this, "Project not found.", 15, Ui.MUTED));
            return;
        }
        root.addView(Ui.text(this, project.optString("name"), 15, Ui.MUTED));
        if (!CrewStore.canWrite(this)) {
            root.addView(Ui.text(this,
                    "Client viewer is read-only — forms cannot be "
                            + "changed.", 14, Ui.ACCENT));
        }
        JSONArray forms = project.optJSONArray("forms");
        if (forms == null || forms.length() == 0) {
            root.addView(Ui.emptyState(this, "☑", "No forms yet",
                    "Start one from a ready-made template — first "
                            + "fix, second fix, snagging — or make "
                            + "your own below.",
                    CrewStore.canWrite(this)
                            ? "+ New form from template" : null,
                    v -> pickTemplate()));
        } else {
            for (int i = 0; i < forms.length(); i++) {
                JSONObject form = forms.optJSONObject(i);
                if (form == null) continue;
                String formId = form.optString("id");
                JSONObject v = validation(form);
                root.addView(Ui.button(this,
                        form.optString("name") + "\n" + v.optInt("percent")
                                + "% complete"
                                + (v.optBoolean("complete") ? " · complete ✓" : ""),
                        view -> showForm(formId)));
            }
        }
        if (CrewStore.canWrite(this)) {
            if (forms != null && forms.length() > 0) {
                root.addView(Ui.primaryButton(this,
                        "+ New form from template",
                        v -> pickTemplate()));
            }
            root.addView(Ui.button(this, "+ New custom template",
                    v -> customTemplateDialog()));
            root.addView(Ui.button(this,
                    "Template gallery — preview, duplicate, "
                            + "import & export",
                    v -> showTemplateGallery()));
        }
        JSONArray checklist = project.optJSONArray("checklist");
        if (CrewStore.canWrite(this) && checklist != null
                && checklist.length() > 0) {
            root.addView(Ui.button(this, "Save project checklist as template",
                    v -> saveChecklistAsTemplate()));
        }
        root.addView(Ui.button(this, "← Back to project", v -> finish()));
    }

    /** Starting a form goes through the gallery: names alone
     *  ("First fix (6 items)") told the user nothing about what
     *  a template asks for. */
    private void pickTemplate() {
        showTemplateGallery();
    }

    /**
     * Template gallery: ready-made templates first, then the
     * user's own, each with a plain-English description and an
     * item summary. Tapping one previews its items before
     * anything is started; duplicate / export / delete live in
     * the preview. Import and export-all sit at the top.
     */
    private void showTemplateGallery() {
        openFormId = null;
        showingGallery = true;
        root.removeAllViews();
        Ui.screenHeader(this, root, "Template gallery",
                v -> showList());
        root.addView(Ui.text(this,
                "Pick a template to see exactly what it asks, "
                        + "then start a form from it. Duplicate a "
                        + "ready-made template to make your own "
                        + "version of it.",
                14, Ui.MUTED));
        boolean canWrite = CrewStore.canWrite(this);
        if (!canWrite) {
            root.addView(Ui.text(this,
                    "Client viewer is read-only — templates "
                            + "cannot be changed or started.",
                    14, Ui.ACCENT));
        }
        List<JSONObject> templates = FormTemplates.all(this);
        List<JSONObject> builtin = new ArrayList<>();
        List<JSONObject> custom = new ArrayList<>();
        for (JSONObject t : templates) {
            if (FormTemplates.isCustom(this, t.optString("id"))) {
                custom.add(t);
            } else {
                builtin.add(t);
            }
        }
        if (canWrite) {
            root.addView(Ui.button(this, "+ New custom template",
                    v -> customTemplateDialog()));
            root.addView(Ui.button(this,
                    "Import templates from a JSON file…",
                    v -> importTemplatesDialog()));
            if (!custom.isEmpty()) {
                root.addView(Ui.button(this,
                        "Export my templates as JSON…",
                        v -> exportTemplates(custom,
                                "My SiteCam form templates")));
            }
        }
        if (!builtin.isEmpty()) {
            root.addView(Ui.sectionTitle(this,
                    "Ready-made templates"));
            for (JSONObject t : builtin) addTemplateRow(t, false);
        }
        root.addView(Ui.sectionTitle(this, "Your templates"));
        if (custom.isEmpty()) {
            root.addView(Ui.text(this,
                    "None yet. Make one with \u201c+ New custom "
                            + "template\u201d, duplicate a ready-made "
                            + "one, save a finished form as a "
                            + "template, or import a JSON file "
                            + "someone shared with you.",
                    14, Ui.MUTED));
        } else {
            for (JSONObject t : custom) addTemplateRow(t, true);
        }
        root.addView(Ui.button(this, "← All forms",
                v -> showList()));
    }

    private void addTemplateRow(JSONObject template, boolean custom) {
        String description = FormTemplates.descriptionOf(template);
        String subtitle = (description.isEmpty() ? ""
                : description + "\n")
                + FormTemplates.summaryLine(template)
                + (custom ? " · your template" : " · ready-made");
        root.addView(Ui.listRow(this, custom ? "★" : "☑",
                template.optString("name"), subtitle,
                v -> previewTemplate(template, custom)));
    }

    /** Preview: every item in plain English, then the actions. */
    private void previewTemplate(JSONObject template,
                                 boolean custom) {
        StringBuilder sb = new StringBuilder();
        String description = FormTemplates.descriptionOf(template);
        if (!description.isEmpty()) {
            sb.append(description).append("\n\n");
        }
        sb.append(FormTemplates.summaryLine(template))
                .append(custom ? " · your template"
                        : " · ready-made template")
                .append("\n");
        JSONArray items = template.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                sb.append("\n• ").append(item.optString("label"))
                        .append(" — ")
                        .append(FormTemplates.kindLabel(
                                item.optString("kind")));
                if (item.optBoolean("required")) {
                    sb.append(", required");
                }
                if (item.optBoolean("required_photo")) {
                    sb.append(", photo required");
                }
            }
        }
        boolean canWrite = CrewStore.canWrite(this);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(template.optString("name"))
                .setMessage(sb.toString())
                .setNegativeButton("Back", null);
        if (canWrite) {
            dialog.setPositiveButton("Start form",
                    (d, w) -> createForm(template));
            dialog.setNeutralButton("More…",
                    (d, w) -> templateActions(template, custom));
        }
        dialog.show();
    }

    private void templateActions(JSONObject template,
                                 boolean custom) {
        List<String> actions = new ArrayList<>();
        actions.add("Duplicate template");
        actions.add("Export as JSON…");
        if (custom) actions.add("Delete template");
        new AlertDialog.Builder(this)
                .setTitle(template.optString("name"))
                .setItems(actions.toArray(new String[0]),
                        (d, which) -> {
                            String action = actions.get(which);
                            if (action.startsWith("Duplicate")) {
                                duplicateTemplate(template);
                            } else if (action.startsWith("Export")) {
                                List<JSONObject> one =
                                        new ArrayList<>();
                                one.add(template);
                                exportTemplates(one,
                                        "SiteCam form template: "
                                                + template
                                                        .optString(
                                                                "name"));
                            } else {
                                confirmDeleteTemplate(template);
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void duplicateTemplate(JSONObject template) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        JSONObject copy = FormTemplates.duplicate(this, template);
        if (copy == null) {
            toast("That template has nothing usable to copy.");
            return;
        }
        if (FormTemplates.saveCustom(this, copy)) {
            toast("Copied as \u201c" + copy.optString("name")
                    + "\u201d — it is in Your templates.");
        } else {
            toast("Could not save the copy. You may have reached "
                    + "the saved-template limit; delete one "
                    + "you no longer need.");
        }
        showTemplateGallery();
    }

    private void confirmDeleteTemplate(JSONObject template) {
        new AlertDialog.Builder(this)
                .setTitle("Delete template?")
                .setMessage("\u201c" + template.optString("name")
                        + "\u201d will be removed. Forms already "
                        + "started from it are not affected.")
                .setPositiveButton("Delete", (d, w) -> {
                    toast(FormTemplates.deleteCustom(this,
                            template.optString("id"))
                            ? "Template deleted."
                            : "Could not delete template.");
                    showTemplateGallery();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Share templates as JSON text (any app that takes text:
     *  mail, messages, files). Import accepts this exact text
     *  pasted back or saved as a .json file. */
    private void exportTemplates(List<JSONObject> templates,
                                 String subject) {
        String json = FormTemplates.exportJson(templates);
        if (json.isEmpty()) {
            toast("Nothing usable to export.");
            return;
        }
        if (json.length() > 400_000) {
            // ACTION_SEND text rides the Binder transaction
            // (~1 MB shared limit); a huge export would fail
            // with a misleading "no app found".
            toast("That export is too large to share as text "
                    + "(" + (json.length() / 1024) + " KB). "
                    + "Export templates one at a time from "
                    + "their preview instead.");
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, subject);
        send.putExtra(Intent.EXTRA_TEXT, json);
        try {
            AppLock.beginExternalActivity();
            startActivity(Intent.createChooser(send,
                    "Export templates as JSON"));
        } catch (Exception e) {
            toast("No app found to share with.");
        }
    }

    private void importTemplatesDialog() {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Import templates")
                .setMessage("Templates are JSON exported from "
                        + "SiteCam (Template gallery → Export). "
                        + "Imported templates are added alongside "
                        + "yours — nothing existing is replaced.")
                .setPositiveButton("Choose JSON file…",
                        (d, w) -> pickImportFile())
                .setNeutralButton("Paste JSON…",
                        (d, w) -> pasteImportDialog())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickImportFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Exported files arrive as .json, .txt, or whatever the
        // sharing app called them; accept any file and let the
        // JSON validation in FormTemplates judge it.
        intent.setType("*/*");
        try {
            AppLock.beginExternalActivity();
            startActivityForResult(intent, REQ_IMPORT_TEMPLATES);
        } catch (Exception e) {
            toast("No file picker found — use Paste JSON instead.");
        }
    }

    private void pasteImportDialog() {
        EditText input = new EditText(this);
        input.setHint("Paste exported template JSON here");
        input.setMinLines(6);
        input.setGravity(android.view.Gravity.TOP);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(input);
        new AlertDialog.Builder(this)
                .setTitle("Paste template JSON")
                .setView(scroll)
                .setPositiveButton("Import",
                        (d, w) -> runImport(
                                input.getText().toString()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Read a picked file (size-capped) and import it. */
    private void importFromUri(Uri uri) {
        new Thread(() -> {
            String text = null;
            String failure = null;
            try (java.io.InputStream in =
                    getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException(
                        "could not open that file");
                java.io.ByteArrayOutputStream buffer =
                        new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = in.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                    if (buffer.size()
                            > FormTemplates.MAX_IMPORT_CHARS) {
                        throw new java.io.IOException(
                                "that file is too large to be a "
                                        + "template export");
                    }
                }
                text = buffer.toString(
                        java.nio.charset.StandardCharsets.UTF_8
                                .name());
            } catch (Exception e) {
                failure = e.getMessage();
            }
            final String importText = text;
            final String importFailure = failure;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (importText == null) {
                    toast("Could not read that file"
                            + (importFailure == null ? "."
                                    : ": " + importFailure));
                    return;
                }
                runImport(importText);
            });
        }).start();
    }

    private void runImport(String text) {
        JSONObject result = FormTemplates.importJson(this, text);
        int imported = result.optInt("imported");
        JSONArray errors = result.optJSONArray("errors");
        StringBuilder sb = new StringBuilder();
        if (imported > 0) {
            sb.append("Imported ").append(imported)
                    .append(imported == 1 ? " template: "
                            : " templates: ");
            JSONArray names = result.optJSONArray("names");
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(names.optString(i));
                }
            }
            sb.append(". Find them under Your templates.");
        } else {
            sb.append("No templates were imported.");
        }
        if (errors != null) {
            for (int i = 0; i < errors.length(); i++) {
                sb.append("\n• ").append(errors.optString(i));
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(imported > 0 ? "Import done"
                        : "Import problem")
                .setMessage(sb.toString())
                .setPositiveButton("OK",
                        (d, w) -> showTemplateGallery())
                .show();
    }

    private void createForm(JSONObject template) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        JSONObject project = loadProject();
        if (project == null) return;
        JSONArray templateItems = template == null
                ? null : template.optJSONArray("items");
        if (templateItems == null || templateItems.length() == 0) {
            toast("That template has no items — pick another, "
                    + "or delete it from the gallery.");
            return;
        }
        try {
            JSONObject form = FormTemplates.instantiate(template);
            JSONArray forms = project.optJSONArray("forms");
            if (forms == null) {
                forms = new JSONArray();
                project.put("forms", forms);
            }
            CrewStore.stampAuthor(this, form);
            forms.put(form);
            ActivityLog.append(this, project, "form",
                    "Started form: " + form.optString("name"), "");
            if (!saveProject(project)) return;
            toast("Form started: " + form.optString("name"));
            showForm(form.optString("id"));
        } catch (Exception e) {
            toast("Could not create form: " + e.getMessage());
        }
    }

    private void customTemplateDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText name = Ui.field(this, form, "Template name (e.g. Boiler swap)", "");
        EditText description = Ui.field(this, form,
                "What is it for? (optional, shown in the gallery)",
                "");
        form.addView(Ui.text(this,
                "One item per line. After the item name you can "
                        + "add: the answer type (check = tick box, "
                        + "text, number, yesno, date), then "
                        + "\u201crequired\u201d if it must be answered, then "
                        + "\u201cphoto\u201d if a photo must be attached. "
                        + "Separate each part with | .",
                13, Ui.MUTED));
        EditText lines = new EditText(this);
        lines.setHint("Old boiler removed | check | required | photo\n"
                + "Serial number | text | required\n"
                + "Pressure (bar) | number\n"
                + "Customer happy | yesno | required\n"
                + "Completion | date | required");
        lines.setMinLines(6);
        lines.setGravity(android.view.Gravity.TOP);
        form.addView(lines);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AlertDialog.Builder(this)
                .setTitle("Custom template")
                .setView(scroll)
                .setPositiveButton("Save template", (d, w) -> {
                    try {
                        JSONObject template = new JSONObject(
                                Native.parseTemplateJson(
                                        name.getText().toString(),
                                        lines.getText().toString()));
                        if (!template.optString("error").isEmpty()) {
                            toast(template.optString("error"));
                            return;
                        }
                        String descriptionText = description
                                .getText().toString().trim();
                        if (!descriptionText.isEmpty()) {
                            template.put("description",
                                    descriptionText);
                        }
                        if (FormTemplates.saveCustom(this, template)) {
                            toast("Template saved: "
                                    + template.optString("name"));
                            createForm(template);
                        } else {
                            toast("Could not save template.");
                        }
                    } catch (Exception e) {
                        toast("Could not save template: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void saveChecklistAsTemplate() {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        JSONObject project = loadProject();
        JSONArray checklist = project == null
                ? null : project.optJSONArray("checklist");
        if (checklist == null || checklist.length() == 0) return;
        EditText name = new EditText(this);
        name.setHint("Template name");
        name.setText(project.optString("name") + " checklist");
        new AlertDialog.Builder(this)
                .setTitle("Save checklist as template")
                .setView(name)
                .setPositiveButton("Save", (d, w) -> {
                    String templateName = name.getText().toString().trim();
                    if (templateName.isEmpty()) {
                        toast("Give the template a name.");
                        return;
                    }
                    try {
                        JSONObject template = new JSONObject();
                        template.put("id", UUID.randomUUID().toString());
                        template.put("name", templateName);
                        JSONArray items = new JSONArray();
                        for (int i = 0; i < checklist.length(); i++) {
                            JSONObject item = checklist.optJSONObject(i);
                            if (item == null
                                    || item.optString("label")
                                            .trim().isEmpty()) {
                                continue;
                            }
                            JSONObject def = new JSONObject();
                            def.put("id", item.optString("id",
                                    UUID.randomUUID().toString()));
                            def.put("label",
                                    item.optString("label").trim());
                            def.put("kind", "check");
                            def.put("required", false);
                            def.put("required_photo", false);
                            items.put(def);
                        }
                        template.put("items", items);
                        toast(FormTemplates.saveCustom(this, template)
                                ? "Template saved: " + templateName
                                : "Could not save template.");
                    } catch (Exception e) {
                        toast("Could not save template.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------- one form ----------

    private void showForm(String formId) {
        JSONObject project = loadProject();
        JSONObject form = findForm(project, formId);
        if (form == null) {
            toast("Form not found.");
            showList();
            return;
        }
        openFormId = formId;
        showingGallery = false;
        root.removeAllViews();
        root.addView(Ui.text(this, form.optString("name"), 24, Ui.TEXT));
        JSONObject v = validation(form);
        root.addView(Ui.text(this, v.optInt("percent") + "% complete"
                + (v.optBoolean("complete") ? " · complete ✓" : ""),
                15, Ui.ACCENT));
        JSONArray errors = v.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            StringBuilder sb = new StringBuilder("Still needed:");
            for (int i = 0; i < errors.length(); i++) {
                sb.append("\n• ").append(errors.optString(i));
            }
            root.addView(Ui.text(this, sb.toString(), 13, Ui.MUTED));
        }

        JSONArray items = form.optJSONArray("items");
        if (items == null || items.length() == 0) {
            root.addView(Ui.text(this,
                    "This form has no items. It may have been "
                            + "started from a damaged template — "
                            + "delete it and start again from the "
                            + "template gallery.",
                    14, Ui.ACCENT));
        } else {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) addItemView(project, formId, item);
            }
        }

        root.addView(Ui.button(this, "Check completion", view -> {
            JSONObject fresh = findForm(loadProject(), formId);
            if (fresh == null) return;
            JSONObject result = validation(fresh);
            JSONArray errs = result.optJSONArray("errors");
            if (result.optBoolean("complete")) {
                if (CrewStore.canWrite(this)
                        && fresh.optLong("completed_logged_at") == 0) {
                    JSONObject freshProject = loadProject();
                    JSONObject freshForm = findForm(freshProject,
                            formId);
                    if (freshProject != null && freshForm != null) {
                        try {
                            freshForm.put("completed_logged_at",
                                    System.currentTimeMillis() / 1000);
                        } catch (Exception ignored) {
                        }
                        ActivityLog.append(this, freshProject, "form",
                                "Form completed: "
                                        + fresh.optString("name")
                                        + " (" + result.optInt("percent")
                                        + "%)", "");
                        saveProject(freshProject);
                    }
                }
                toast("Form complete ✓ (" + result.optInt("percent") + "%)");
            } else if (errs != null && errs.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < errs.length(); i++) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append("• ").append(errs.optString(i));
                }
                new AlertDialog.Builder(this)
                        .setTitle("Not complete yet")
                        .setMessage(sb.toString())
                        .setPositiveButton("OK", null)
                        .show();
            } else {
                toast(result.optInt("percent") + "% complete.");
            }
            showForm(formId);
        }));
        if (CrewStore.canWrite(this)) {
            root.addView(Ui.button(this, "Save as template",
                    view -> saveFormAsTemplate(formId)));
        }
        if (CrewStore.isAdmin(this)) {
            root.addView(Ui.destructiveButton(this, "Delete form",
                    view -> confirmDeleteForm(formId)));
        }
        root.addView(Ui.button(this, "← All forms", view -> showList()));
    }

    private void addItemView(JSONObject project, String formId, JSONObject item) {
        String itemId = item.optString("id");
        String kind = item.optString("kind", "check");
        boolean required = item.optBoolean("required");
        boolean requiredPhoto = item.optBoolean("required_photo");
        String label = item.optString("label")
                + (required ? " (required)" : "")
                + (requiredPhoto ? " 📷 photo required" : "");

        if ("check".equals(kind)) {
            CheckBox box = new CheckBox(this);
            box.setText(label);
            box.setTextColor(Ui.TEXT);
            box.setTextSize(16);
            box.setChecked(item.optBoolean("done"));
            box.setEnabled(CrewStore.canWrite(this));
            box.setOnCheckedChangeListener((btn, checked) -> {
                if (suppressCheckListener) return;
                if (checked && requiredPhoto
                        && !photoAttached(project, item)) {
                    suppressCheckListener = true;
                    btn.setChecked(false);
                    suppressCheckListener = false;
                    toast("Attach a photo first — this item requires one.");
                    attachPhotoDialog(formId, itemId);
                    return;
                }
                mutateItem(formId, itemId, fresh -> {
                    fresh.put("done", checked);
                    fresh.put("done_at", checked
                            ? System.currentTimeMillis() / 1000
                            : JSONObject.NULL);
                });
                showForm(formId);
            });
            root.addView(box);
        } else {
            root.addView(Ui.text(this, label, 16, Ui.TEXT));
            if ("yesno".equals(kind)) {
                Spinner spinner = new Spinner(this);
                // Display labels; position 0 still means "no
                // answer yet" and is saved as "".
                String[] options = {"Not answered yet", "Yes", "No"};
                spinner.setAdapter(new ArrayAdapter<>(this,
                        android.R.layout.simple_spinner_dropdown_item, options));
                String value = drafts.containsKey(formId + "\u0001" + itemId)
                        ? drafts.get(formId + "\u0001" + itemId) : item.optString("value");
                spinner.setSelection("Yes".equalsIgnoreCase(value) ? 1
                        : "No".equalsIgnoreCase(value) ? 2 : 0);
                spinner.setEnabled(CrewStore.canWrite(this));
                final boolean[] firstSelection = {true};
                spinner.setOnItemSelectedListener(
                        new android.widget.AdapterView
                                .OnItemSelectedListener() {
                            @Override
                            public void onItemSelected(
                                    android.widget.AdapterView<?> parent,
                                    View view, int position, long id) {
                                // The initial callback is Android
                                // reporting the current value, not
                                // an edit — planting it as a draft
                                // made an untouched field look
                                // changed (and could clear an
                                // unrecognised stored value).
                                if (firstSelection[0]) {
                                    firstSelection[0] = false;
                                    return;
                                }
                                drafts.put(formId + "\u0001" + itemId,
                                        position == 0 ? ""
                                                : options[position]);
                            }

                            @Override
                            public void onNothingSelected(
                                    android.widget.AdapterView<?> parent) {
                            }
                        });
                root.addView(spinner);
                if (CrewStore.canWrite(this)) {
                    root.addView(Ui.button(this, "Save answer", view -> {
                        int chosenPosition =
                                spinner.getSelectedItemPosition();
                        String chosen = chosenPosition == 0 ? ""
                                : options[chosenPosition];
                        drafts.remove(formId + "\u0001" + itemId);
                        mutateItem(formId, itemId,
                                fresh -> fresh.put("value", chosen));
                        showForm(formId);
                    }));
                }
            } else {
                EditText input = new EditText(this);
                input.setText(drafts.containsKey(formId + "\u0001" + itemId)
                        ? drafts.get(formId + "\u0001" + itemId)
                        : item.optString("value"));
                input.setEnabled(CrewStore.canWrite(this));
                input.addTextChangedListener(
                        new android.text.TextWatcher() {
                            @Override
                            public void beforeTextChanged(CharSequence s,
                                    int start, int count, int after) {
                            }

                            @Override
                            public void onTextChanged(CharSequence s,
                                    int start, int before, int count) {
                                drafts.put(formId + "\u0001" + itemId, s.toString());
                            }

                            @Override
                            public void afterTextChanged(
                                    android.text.Editable s) {
                            }
                        });
                input.setTextColor(Ui.TEXT);
                input.setHint("number".equals(kind)
                        ? "Type a number (e.g. 2.5)"
                        : "date".equals(kind)
                        ? "Date as YYYY-MM-DD (e.g. 2026-12-21)"
                        : "Type your answer");
                if ("number".equals(kind)) {
                    input.setInputType(InputType.TYPE_CLASS_NUMBER
                            | InputType.TYPE_NUMBER_FLAG_DECIMAL
                            | InputType.TYPE_NUMBER_FLAG_SIGNED);
                }
                root.addView(input);
                if (CrewStore.canWrite(this)) root.addView(
                        Ui.button(this, "Save answer", view -> {
                    String value = input.getText().toString().trim();
                    // Refuse a malformed number/date here and keep
                    // the draft for fixing, instead of saving it
                    // and leaving the form permanently invalid.
                    if (!value.isEmpty() && "number".equals(kind)) {
                        try {
                            double parsed = Double.parseDouble(value);
                            if (!Double.isFinite(parsed)) {
                                throw new NumberFormatException();
                            }
                        } catch (NumberFormatException e) {
                            toast("\u201c" + item.optString("label")
                                    + "\u201d must be a number.");
                            return;
                        }
                    }
                    if (!value.isEmpty() && "date".equals(kind)
                            && !Integrations.validDueDate(value)) {
                        toast("\u201c" + item.optString("label")
                                + "\u201d must be a date "
                                + "(YYYY-MM-DD).");
                        return;
                    }
                    drafts.remove(formId + "\u0001" + itemId);
                    mutateItem(formId, itemId,
                            fresh -> fresh.put("value", value));
                    JSONObject freshForm = findForm(loadProject(), formId);
                    JSONObject freshItem = findItem(freshForm, itemId);
                    if (freshItem != null) {
                        // Surface core validation for this field at once.
                        JSONObject result = validation(freshForm);
                        JSONArray errs = result.optJSONArray("errors");
                        if (errs != null) {
                            for (int i = 0; i < errs.length(); i++) {
                                // Core errors read "\"Label\" must
                                // be a number" — the old
                                // label+":" prefix never matched,
                                // so this toast never fired.
                                if (errs.optString(i).contains(
                                        "\"" + item.optString("label")
                                                + "\"")) {
                                    toast(errs.optString(i));
                                    break;
                                }
                            }
                        }
                    }
                    showForm(formId);
                }));
            }
        }

        // Photo attachment (required-photo items, or already attached).
        String photoId = item.optString("photo_capture_id");
        if (requiredPhoto || !photoId.trim().isEmpty()) {
            JSONObject photo = ProjectStore.findCapture(project, photoId);
            if (photo != null) {
                ImageView thumb = new ImageView(this);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackgroundColor(Ui.DIVIDER);
                thumb.setLayoutParams(new LinearLayout.LayoutParams(
                        Ui.dp(this, 160), Ui.dp(this, 110)));
                root.addView(thumb);
                File file = ProjectStore.displayFile(this, projectId, photo);
                new Thread(() -> {
                    Bitmap bitmap = PhotoFiles.decodeDownsampled(file, 360);
                    if (bitmap != null) {
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) {
                                bitmap.recycle();
                            } else {
                                thumb.setImageBitmap(bitmap);
                            }
                        });
                    }
                }).start();
                root.addView(Ui.text(this,
                        "Photo attached: " + photo.optString("file_name"),
                        12, Ui.MUTED));
            } else if (requiredPhoto) {
                root.addView(Ui.text(this, "Photo required — none attached yet.",
                        13, Ui.ACCENT));
            }
            if (photo != null && !ProjectStore.displayFile(
                    this, projectId, photo).isFile()) {
                root.addView(Ui.text(this,
                        "Attached photo file is missing on this phone.",
                        13, Ui.ACCENT));
            }
            if (CrewStore.canWrite(this)) {
                root.addView(Ui.button(this,
                        photo == null ? "📷 Attach photo"
                                : "Change photo",
                        view -> attachPhotoDialog(formId, itemId)));
            }
        }
        View divider = new View(this);
        divider.setBackgroundColor(Ui.DIVIDER);
        divider.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 2));
        root.addView(divider);
    }

    /** Attached photo must still exist as a capture with a file. */
    private boolean photoAttached(JSONObject project, JSONObject item) {
        String photoId = item.optString("photo_capture_id").trim();
        if (photoId.isEmpty()) return false;
        JSONObject photo = ProjectStore.findCapture(project, photoId);
        return photo != null && ProjectStore.displayFile(
                this, projectId, photo).isFile();
    }

    private interface ItemMutation {
        void apply(JSONObject item) throws Exception;
    }

    private void mutateItem(String formId, String itemId, ItemMutation mutation) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        JSONObject project = loadProject();
        JSONObject item = findItem(findForm(project, formId), itemId);
        if (project == null || item == null) return;
        try {
            mutation.apply(item);
            JSONObject form = findForm(project, formId);
            if (form != null) {
                CrewStore.stampAuthor(this, form);
                if (!validation(form).optBoolean("complete")) {
                    form.put("completed_logged_at", 0);
                }
            }
            saveProject(project);
        } catch (Exception e) {
            toast("Could not update item.");
        }
    }

    private void attachPhotoDialog(String formId, String itemId) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Attach photo")
                .setItems(new String[]{"Take photo now",
                        "Pick an existing capture"}, (d, which) -> {
                    if (which == 0) takeFormPhoto(formId, itemId);
                    else pickExistingCapture(formId, itemId);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickExistingCapture(String formId, String itemId) {
        JSONObject project = loadProject();
        JSONArray captures = project == null
                ? null : project.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            toast("No captures in this project yet — take one instead.");
            return;
        }
        List<JSONObject> list = new ArrayList<>();
        // Cap the picker at the 100 most recent photos: an
        // unbounded dialog list is unusable (and slow to build)
        // on a thousand-capture project.
        for (int i = captures.length() - 1; i >= 0
                && list.size() < 100; i--) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null && !"video".equals(c.optString("kind"))
                    && ProjectStore.displayFile(this, projectId, c)
                            .isFile()) {
                list.add(c);
            }
        }
        if (list.isEmpty()) {
            toast("No photo captures to pick.");
            return;
        }
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            JSONObject c = list.get(i);
            labels[i] = c.optString("file_name")
                    + (c.optString("note").isEmpty() ? ""
                            : " · " + c.optString("note"));
        }
        new AlertDialog.Builder(this)
                .setTitle(captures.length() > list.size()
                        ? "Pick a capture (100 most recent photos)"
                        : "Pick a capture")
                .setItems(labels, (d, which) -> {
                    String captureId = list.get(which).optString("id");
                    mutateItem(formId, itemId, fresh -> {
                        fresh.put("photo_capture_id", captureId);
                        if ("check".equals(fresh.optString("kind"))) {
                            fresh.put("done", true);
                            fresh.put("done_at",
                                    System.currentTimeMillis() / 1000);
                        }
                    });
                    toast("Photo attached.");
                    showForm(formId);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void takeFormPhoto(String formId, String itemId) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        pendingFormId = formId;
        pendingItemId = itemId;
        pendingPhotoName = "FORM_" + System.currentTimeMillis()
                + "_" + UUID.randomUUID().toString().substring(0, 8)
                + ".jpg";
        Uri uri = ProofProvider.uriFor(projectId, pendingPhotoName);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast("No camera app found on this device.");
            pendingFormId = null;
            pendingItemId = null;
            pendingPhotoName = null;
            return;
        }
        try {
            startActivityForResult(intent, REQ_CAMERA);
        } catch (android.content.ActivityNotFoundException e) {
            toast("No camera app found on this device.");
            pendingFormId = null;
            pendingItemId = null;
            pendingPhotoName = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_TEMPLATES) {
            if (resultCode == RESULT_OK && data != null
                    && data.getData() != null) {
                importFromUri(data.getData());
            }
            return;
        }
        if (requestCode != REQ_CAMERA || pendingFormId == null) return;
        String formId = pendingFormId;
        String itemId = pendingItemId;
        String photoName = pendingPhotoName;
        pendingFormId = null;
        pendingItemId = null;
        pendingPhotoName = null;
        File photo = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), photoName);
        android.graphics.BitmapFactory.Options bounds =
                new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(photo.getPath(),
                bounds);
        if (resultCode != RESULT_OK || !photo.isFile()
                || photo.length() == 0 || bounds.outWidth <= 0
                || bounds.outHeight <= 0) {
            if (photo.exists()) photo.delete();
            toast("Photo cancelled.");
            return;
        }
        // The form photo becomes a real project capture (stamped,
        // hashed, sidecar, upload queue) and is attached to the item.
        new Thread(() -> {
            try {
                JSONObject project = loadProject();
                JSONObject item = findItem(findForm(project, formId),
                        itemId);
                if (project == null || item == null) {
                    photo.delete();
                    return;
                }
                String itemLabel = item.optString("label");
                long takenAt = System.currentTimeMillis() / 1000;
                Location loc = lastKnownLocation();
                String stamp = AppSettings.stamp(this, takenAt,
                        loc == null ? 0 : loc.getLatitude(),
                        loc == null ? 0 : loc.getLongitude(), loc != null);
                String stampedName = PhotoFiles.stampedName(photoName);
                boolean stampedOk = PhotoFiles.burnStamp(photo,
                        ProjectStore.childFile(ProjectStore.projectDir(this, projectId), stampedName), stamp);
                JSONObject capture = new JSONObject();
                String captureId = UUID.randomUUID().toString();
                capture.put("id", captureId);
                capture.put("file_name", photoName);
                capture.put("stamped_file", stampedOk ? stampedName : "");
                capture.put("taken_at", takenAt);
                capture.put("latitude",
                        loc == null ? JSONObject.NULL : loc.getLatitude());
                capture.put("longitude",
                        loc == null ? JSONObject.NULL : loc.getLongitude());
                capture.put("note", "Form photo: " + itemLabel);
                capture.put("tags", new JSONArray().put("form"));
                capture.put("kind", "photo");
                capture.put("markup_file", "");
                capture.put("scan_file", "");
                capture.put("voice_file", "");
                capture.put("transcript", "");
                capture.put("document_text", "");
                capture.put("codes", new JSONArray());
                capture.put("measurements", new JSONArray());
                capture.put("thumbnail_file", "");
                capture.put("original_removed", false);
                CrewStore.stampAuthor(this, capture);
                capture.put("sha256", ProjectStore.sha256File(photo));
                JSONObject analysis = ImageAnalysis.analyseFile(photo);
                ImageAnalysis.putAnalysis(capture, analysis);
                JSONArray captures = project.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    project.put("captures", captures);
                }
                // Reload before the final save so edits made
                // while stamping/hashing are not overwritten by
                // the copy loaded at the start.
                JSONObject freshProject = loadProject();
                JSONObject freshItem = findItem(
                        findForm(freshProject, formId), itemId);
                if (freshProject == null || freshItem == null) {
                    photo.delete();
                    return;
                }
                project = freshProject;
                item = freshItem;
                captures = project.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    project.put("captures", captures);
                }
                captures.put(capture);
                ActivityLog.append(this, project, "capture",
                        "Added a form photo: " + itemLabel,
                        captureId);
                item.put("photo_capture_id", captureId);
                if ("check".equals(item.optString("kind"))) {
                    item.put("done", true);
                    item.put("done_at", takenAt);
                }
                ProjectStore.save(this, project);
                ProjectStore.writeSidecar(this, projectId, capture);
                if (ServerSettings.load(this).autoUpload) {
                    UploadQueue.enqueueCapture(this, projectId, capture);
                    UploadQueue.process(this, false);
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    toast("Photo attached · " + stamp
                            + (analysis != null
                                    && analysis.optBoolean("blurry")
                                    ? " · ⚠ may be blurry / low detail"
                                    : ""));
                    showForm(formId);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        toast("Could not attach photo: "
                                + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private Location lastKnownLocation() {
        try {
            LocationManager lm = (LocationManager)
                    getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null
                        || loc.getTime() > best.getTime())) {
                    best = loc;
                }
            }
            // A stale last-known fix stamps the wrong place:
            // only use recent, reasonably accurate locations.
            if (best != null
                    && System.currentTimeMillis() - best.getTime()
                            <= 10 * 60 * 1000
                    && (!best.hasAccuracy()
                            || best.getAccuracy() <= 100)) {
                return best;
            }
            return null;
        } catch (Exception e) {
            return null; // permission denied etc. — photo still attaches
        }
    }

    private void saveFormAsTemplate(String formId) {
        JSONObject form = findForm(loadProject(), formId);
        if (form == null) return;
        EditText name = new EditText(this);
        name.setHint("Template name");
        name.setText(form.optString("name"));
        new AlertDialog.Builder(this)
                .setTitle("Save as template")
                .setView(name)
                .setPositiveButton("Save", (d, w) -> {
                    String templateName = name.getText().toString().trim();
                    if (templateName.isEmpty()) {
                        toast("Give the template a name.");
                        return;
                    }
                    try {
                        JSONObject template = FormTemplates.asTemplate(
                                form, templateName);
                        toast(FormTemplates.saveCustom(this, template)
                                ? "Template saved: " + templateName
                                : "Could not save template.");
                    } catch (Exception e) {
                        toast("Could not save template.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDeleteForm(String formId) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this form?")
                .setMessage("Captures and photos are kept; only the form "
                        + "instance is removed.")
                .setPositiveButton("Delete", (d, w) -> {
                    if (!CrewStore.isAdmin(this)) {
                        toast("Only an admin can delete forms.");
                        showForm(formId);
                        return;
                    }
                    JSONObject project = loadProject();
                    JSONArray forms = project == null
                            ? null : project.optJSONArray("forms");
                    if (forms != null) {
                        for (int i = forms.length() - 1; i >= 0; i--) {
                            JSONObject form = forms.optJSONObject(i);
                            if (form != null && formId.equals(
                                    form.optString("id"))) {
                                forms.remove(i);
                            }
                        }
                        if (!saveProject(project)) return;
                    }
                    toast("Form deleted.");
                    showList();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
