package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Estimates & invoices (0.4.0): line items, tax/VAT, discount and
 * totals computed by the Rust core in integer minor units; branded
 * PDF/HTML documents to share or upload to the user's own server.
 * No card payments — bank details are printed for payment however
 * the user already takes it.
 */
public class InvoicesActivity extends Activity {
    public static final String EXTRA_PROJECT_ID = "project_id";

    /** Stored status values (core-validated) and the plain
     *  English shown for them. Order is load-bearing: drafts
     *  persist the selected index. */
    private static final String[] STATUS_VALUES =
            {"draft", "sent", "paid", "accepted"};
    private static final String[] STATUS_LABELS = {
            "Draft — not sent yet",
            "Sent — waiting for payment / acceptance",
            "Paid",
            "Accepted (estimate agreed)"};

    /** Plain-English status for list rows. */
    private static String statusLabel(String status, String kind) {
        String value = status == null ? ""
                : status.trim().toLowerCase(java.util.Locale.US);
        boolean estimate = "estimate".equals(kind);
        switch (value) {
            case "sent":
                return estimate ? "Sent — awaiting acceptance"
                        : "Sent — awaiting payment";
            case "paid": return "Paid";
            case "accepted": return "Accepted";
            default: return "Draft — not sent yet";
        }
    }

    private LinearLayout root;
    private String projectId;
    private String openInvoiceId;   // null = list; "" = new unsaved

    // Editor fields (rebuilt each time the editor opens).
    private Spinner kindSpinner;
    private Spinner statusSpinner;
    private EditText numberField;
    private EditText clientField;
    private EditText issueField;
    private EditText dueField;
    private EditText currencyField;
    private EditText taxField;
    private EditText discountField;
    private EditText bankField;
    private EditText notesField;
    private LinearLayout linesBox;
    private TextView totalsView;
    private final List<EditText[]> lineFields = new ArrayList<>();
    private boolean editorDirty; // unsaved edits (1.0.0 draft)
    private String editorKind = "invoice";
    private String editorSignoffId = "";
    private long editorCreatedAt;
    private boolean buildingEditor;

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
        showList();
        offerDraftResume();
    }

    // ---------- unsaved-editor draft (1.0.0) ----------
    // Raw field texts are saved on pause when the editor is dirty,
    // so process death (or leaving unsaved) does not lose a
    // half-typed invoice. Saving clears the draft; reopening the
    // documents screen offers resume/discard. Forms and checklists
    // already save every change straight to project.json.

    private File draftFile() {
        File dir = new File(getFilesDir(), "drafts");
        dir.mkdirs();
        // Hashed: projectId comes from an intent extra and must
        // never become a path.
        String key = Native.sha256Hex(
                String.valueOf(projectId).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 32);
        return new File(dir, "invoice-" + key + ".json");
    }

    private final TextWatcher dirtyWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence s,
                int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s,
                int start, int before, int count) {}
        @Override public void afterTextChanged(Editable s) {
            editorDirty = true;
            if (totalsView != null && !buildingEditor) {
                refreshTotals();
            }
        }
    };

    private void watchDirty(EditText field) {
        if (field != null) field.addTextChangedListener(dirtyWatcher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (editorDirty && numberField != null
                && openInvoiceId != null
                && CrewStore.canWrite(this)) {
            saveDraft();
        }
    }

    private void saveDraft() {
        try {
            JSONObject draft = new JSONObject();
            draft.put("project_id", projectId);
            draft.put("open_invoice_id", openInvoiceId);
            draft.put("kind_index",
                    kindSpinner.getSelectedItemPosition());
            draft.put("status_index",
                    statusSpinner.getSelectedItemPosition());
            draft.put("number", numberField.getText().toString());
            draft.put("client", clientField.getText().toString());
            draft.put("issue_date", issueField.getText().toString());
            draft.put("due_date", dueField.getText().toString());
            draft.put("currency", currencyField.getText().toString());
            draft.put("tax", taxField.getText().toString());
            draft.put("discount", discountField.getText().toString());
            draft.put("bank_details", bankField.getText().toString());
            draft.put("notes", notesField.getText().toString());
            draft.put("signoff_id", editorSignoffId);
            draft.put("created_at", editorCreatedAt);
            JSONArray lines = new JSONArray();
            for (EditText[] fields : lineFields) {
                JSONObject line = new JSONObject();
                line.put("description", fields[0].getText().toString());
                line.put("qty", fields[1].getText().toString());
                line.put("unit_price", fields[2].getText().toString());
                lines.put(line);
            }
            draft.put("lines", lines);
            ProjectStore.writeText(draftFile(), draft.toString());
        } catch (Exception ignored) {
            // Draft is best-effort.
        }
    }

    private void clearDraft() {
        editorDirty = false;
        try {
            draftFile().delete();
            new File(draftFile().getParentFile(),
                    draftFile().getName() + ".bak").delete();
        } catch (Exception ignored) {
        }
    }

    private void offerDraftResume() {
        if (!CrewStore.canWrite(this)) return;
        JSONObject draft = ProjectStore.readJsonObject(draftFile());
        if (draft == null
                || !projectId.equals(draft.optString("project_id"))) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Resume unsaved document?")
                .setMessage("You left \u201c"
                        + draft.optString("number", "a document")
                        + "\u201d with unsaved changes. Resume editing "
                        + "it, or discard the draft?")
                .setPositiveButton("Resume", (d, w) -> resumeDraft(draft))
                .setNegativeButton("Discard draft",
                        (d, w) -> clearDraft())
                .setCancelable(false)
                .show();
    }

    private void resumeDraft(JSONObject draft) {
        try {
            JSONObject invoice = new JSONObject();
            String openId = draft.optString("open_invoice_id");
            invoice.put("id", openId);
            invoice.put("kind", draft.optInt("kind_index") == 1
                    ? "estimate" : "invoice");
            invoice.put("number", draft.optString("number"));
            invoice.put("client", draft.optString("client"));
            invoice.put("issue_date", draft.optString("issue_date"));
            invoice.put("due_date", draft.optString("due_date"));
            int statusIndex = draft.optInt("status_index");
            invoice.put("status", STATUS_VALUES[
                    Math.max(0, Math.min(STATUS_VALUES.length - 1,
                            statusIndex))]);
            invoice.put("currency", draft.optString("currency", "£"));
            invoice.put("items", new JSONArray());
            invoice.put("tax_rate_bps", 0);
            invoice.put("discount_minor", 0);
            invoice.put("bank_details",
                    draft.optString("bank_details"));
            invoice.put("notes", draft.optString("notes"));
            invoice.put("signoff_id", draft.optString("signoff_id"));
            invoice.put("created_at", draft.optLong("created_at",
                    System.currentTimeMillis() / 1000));
            openInvoiceId = openId;
            buildEditor(invoice);
            // Restore the exact texts typed (buildEditor formats
            // tax/discount from parsed values, which would lose a
            // half-typed number).
            taxField.setText(draft.optString("tax"));
            discountField.setText(draft.optString("discount"));
            linesBox.removeAllViews();
            lineFields.clear();
            JSONArray lines = draft.optJSONArray("lines");
            if (lines != null) {
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject line = lines.optJSONObject(i);
                    if (line != null) {
                        addLineRow(line.optString("description"),
                                line.optString("qty", "1"),
                                line.optString("unit_price"));
                    }
                }
            }
            if (lineFields.isEmpty()) addLineRow("", "1", "");
            editorDirty = true;
            refreshTotals();
            toast("Draft restored — Save to keep it.");
        } catch (Exception e) {
            toast("Draft could not be restored.");
            showList();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Returning from sign-off: refresh so the signature shows.
        // Never rebuild over unsaved edits (1.0.0): backgrounding
        // the app mid-edit must not discard them.
        if (!editorDirty && openInvoiceId != null
                && !openInvoiceId.isEmpty()) {
            showEditor(openInvoiceId);
        }
    }

    @Override
    public void onBackPressed() {
        if (openInvoiceId == null) {
            super.onBackPressed();
            return;
        }
        if (!editorDirty || !CrewStore.canWrite(this)) {
            showList();
            return;
        }
        // Back used to drop unsaved edits silently (the draft is
        // only written onPause, which a view swap never triggers).
        new AlertDialog.Builder(this)
                .setTitle("Unsaved changes")
                .setMessage("Save this document, keep a draft to "
                        + "resume later, or discard the changes?")
                .setPositiveButton("Save", (d, w) -> {
                    if (saveEditor(true)) showList();
                })
                .setNeutralButton("Keep draft", (d, w) -> {
                    saveDraft();
                    editorDirty = false;
                    toast("Draft kept — reopen Estimates & "
                            + "invoices to resume it.");
                    showList();
                })
                .setNegativeButton("Discard", (d, w) -> {
                    clearDraft();
                    showList();
                })
                .show();
    }

    private JSONObject loadProject() {
        return ProjectStore.load(this, projectId);
    }

    private JSONObject findInvoice(JSONObject project, String invoiceId) {
        JSONArray invoices = project == null
                ? null : project.optJSONArray("invoices");
        if (invoices == null) return null;
        for (int i = 0; i < invoices.length(); i++) {
            JSONObject invoice = invoices.optJSONObject(i);
            if (invoice != null && invoiceId.equals(invoice.optString("id"))) {
                return invoice;
            }
        }
        return null;
    }

    private JSONObject totals(JSONObject invoice) {
        try {
            return new JSONObject(Native.invoiceTotalsJson(invoice.toString()));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ---------- list ----------

    private void showList() {
        openInvoiceId = null;
        JSONObject project = loadProject();
        root.removeAllViews();
        Ui.screenHeader(this, root, "Estimates & invoices", v -> finish());
        if (project == null) {
            root.addView(Ui.text(this, "Project not found.", 15, Ui.MUTED));
            return;
        }
        root.addView(Ui.text(this, project.optString("name"), 15, Ui.MUTED));
        JSONArray invoices = project.optJSONArray("invoices");
        if (invoices == null || invoices.length() == 0) {
            root.addView(Ui.emptyState(this, "🧾",
                    "No estimates or invoices yet",
                    "Create one and SiteCam works out the totals, "
                            + "tax/VAT and discounts for you.",
                    CrewStore.canWrite(this) ? "+ New invoice" : null,
                    v -> newDocument("invoice")));
            if (CrewStore.canWrite(this)) {
                root.addView(Ui.button(this, "+ New estimate",
                        v -> newDocument("estimate")));
                root.addView(Ui.text(this,
                        "Tip: inside a new document, \u201cUse a "
                                + "starting template\u201d fills in "
                                + "common line items (labour + "
                                + "materials, call-out, day rate…) "
                                + "so you only type the amounts.",
                        13, Ui.MUTED));
            }
        } else {
            for (int i = invoices.length() - 1; i >= 0; i--) {
                JSONObject invoice = invoices.optJSONObject(i);
                if (invoice == null) continue;
                String invoiceId = invoice.optString("id");
                String currency = invoice.optString("currency", "£");
                root.addView(Ui.button(this,
                        ("estimate".equals(invoice.optString("kind"))
                                ? "Estimate " : "Invoice ")
                                + invoice.optString("number") + " · "
                                + statusLabel(
                                        invoice.optString("status",
                                                "draft"),
                                        invoice.optString("kind"))
                                + "\n"
                                + Native.formatMoney(
                                        totals(invoice).optLong("total_minor"),
                                        currency)
                                + (invoice.optString("client").isEmpty() ? ""
                                        : " · " + invoice.optString("client")),
                        v -> showEditor(invoiceId)));
            }
        }
        if (!CrewStore.canWrite(this)) {
            root.addView(Ui.text(this,
                    "Client viewer is read-only — documents cannot be "
                            + "changed.", 14, Ui.ACCENT));
        } else {
            if (invoices != null && invoices.length() > 0) {
                root.addView(Ui.primaryButton(this, "+ New invoice",
                        v -> newDocument("invoice")));
            }
            root.addView(Ui.button(this, "+ New estimate",
                    v -> newDocument("estimate")));
        }
        root.addView(Ui.button(this, "← Back to project", v -> finish()));
    }

    private void newDocument(String kind) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        JSONObject project = loadProject();
        if (project == null) return;
        try {
            JSONObject invoice = new JSONObject();
            invoice.put("id", "");
            invoice.put("kind", kind);
            invoice.put("number", nextNumber(project, kind));
            invoice.put("client", project.optString("client"));
            invoice.put("issue_date", LocalDate.now().toString());
            invoice.put("due_date", LocalDate.now().plusDays(14).toString());
            invoice.put("status", "draft");
            invoice.put("currency", "£");
            invoice.put("items", new JSONArray());
            invoice.put("tax_rate_bps", 2000);
            invoice.put("discount_minor", 0);
            invoice.put("bank_details", "");
            invoice.put("notes", "");
            invoice.put("signoff_id", "");
            invoice.put("created_at", System.currentTimeMillis() / 1000);
            openInvoiceId = "";
            buildEditor(invoice);
        } catch (Exception e) {
            toast("Could not start document.");
        }
    }

    /** Next document number for a kind: highest existing
     *  suffix + 1, so deleting a document does not make the
     *  next one reuse its number. */
    private String nextNumber(JSONObject project, String kind) {
        String prefix = "estimate".equals(kind) ? "EST-" : "INV-";
        int count = 0;
        JSONArray invoices = project == null
                ? null : project.optJSONArray("invoices");
        if (invoices != null) {
            for (int i = 0; i < invoices.length(); i++) {
                JSONObject inv = invoices.optJSONObject(i);
                if (inv == null || !kind.equals(inv.optString("kind"))) {
                    continue;
                }
                String number = inv.optString("number").trim();
                if (number.toUpperCase(java.util.Locale.US)
                        .startsWith(prefix)) {
                    try {
                        long parsed = Long.parseLong(
                                number.substring(prefix.length())
                                        .trim());
                        // Cap: INV-2147483647 made the next
                        // number overflow to a negative.
                        count = (int) Math.max(count,
                                Math.min(parsed, 999_999_998L));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return prefix + String.format(java.util.Locale.ROOT,
                "%03d", count + 1);
    }

    /**
     * Copy the open (saved) document as a new draft: new id and
     * number, today's dates, sign-off and author cleared, the
     * original untouched. With targetKind "invoice" on an
     * estimate this is the estimate-to-invoice conversion.
     * Unsaved edits are saved first so the copy includes them.
     */
    private void duplicateDocument(String targetKind) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        if (openInvoiceId == null || openInvoiceId.isEmpty()) {
            toast("Save this document first, then duplicate it.");
            return;
        }
        if (!saveEditor(false)) return;
        String sourceId = openInvoiceId;
        JSONObject project = loadProject();
        JSONObject source = findInvoice(project, sourceId);
        if (project == null || source == null) {
            toast("Document not found.");
            return;
        }
        try {
            JSONObject copy = new JSONObject(source.toString());
            copy.put("id", UUID.randomUUID().toString());
            copy.put("kind", targetKind);
            copy.put("number", nextNumber(project, targetKind));
            copy.put("status", "draft");
            copy.put("issue_date", LocalDate.now().toString());
            copy.put("due_date",
                    LocalDate.now().plusDays(14).toString());
            copy.put("signoff_id", "");
            copy.remove("author_id");
            copy.remove("author_name");
            copy.put("created_at",
                    System.currentTimeMillis() / 1000);
            CrewStore.stampAuthor(this, copy);
            JSONArray invoices = project.optJSONArray("invoices");
            if (invoices == null) {
                invoices = new JSONArray();
                project.put("invoices", invoices);
            }
            invoices.put(copy);
            boolean converted = !targetKind.equals(
                    source.optString("kind"));
            ActivityLog.append(this, project, "invoice",
                    (converted
                            ? "Created invoice "
                                    + copy.optString("number")
                                    + " from estimate "
                                    + source.optString("number")
                            : "Duplicated " + targetKind + " "
                                    + source.optString("number")
                                    + " as "
                                    + copy.optString("number")),
                    "");
            ProjectStore.save(this, project);
            clearDraft();
            toast((converted ? "Invoice " : "Copy ")
                    + copy.optString("number")
                    + " created as a draft — the original is "
                    + "unchanged. Check the amounts, then send it.");
            showEditor(copy.optString("id"));
        } catch (Exception e) {
            toast("Could not copy document: " + e.getMessage());
        }
    }

    // ---------- starting templates (line-item presets) ----------

    /** {name, description, notes, lines as "desc\tqty"} — unit
     *  prices are deliberately left blank: amounts are the one
     *  thing a template must never guess. */
    private static final String[][] DOCUMENT_PRESETS = {
            {"Labour + materials",
             "The usual job: your time, then parts/materials.",
             "Payment due within 14 days of the issue date. "
                     + "Thank you for your business.",
             "Labour	1", "Materials / parts	1"},
            {"Call-out / fixed price",
             "Attendance and diagnosis, then the agreed repair.",
             "Payment due on completion unless agreed "
                     + "otherwise in writing.",
             "Call-out & diagnosis	1",
             "Repair (fixed price as agreed)	1"},
            {"Day rate",
             "Whole days on site plus anything supplied.",
             "Payment due within 14 days of the issue date.",
             "Labour — day rate	1", "Materials / parts	1"},
            {"Deposit + balance",
             "Part payment up front, the rest on completion. "
                     + "Suits larger estimates.",
             "Deposit due on acceptance to book the work in; "
                     + "balance due on completion.",
             "Deposit (due on acceptance)	1",
             "Balance (due on completion)	1"},
            {"Supply only",
             "Goods supplied, no labour — delivery optional.",
             "Payment due within 14 days of the issue date.",
             "Goods supplied	1", "Delivery	1"},
    };

    private void documentPresetDialog() {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        String[] labels = new String[DOCUMENT_PRESETS.length];
        for (int i = 0; i < DOCUMENT_PRESETS.length; i++) {
            labels[i] = DOCUMENT_PRESETS[i][0] + "\n"
                    + DOCUMENT_PRESETS[i][1];
        }
        new AlertDialog.Builder(this)
                .setTitle("Use a starting template")
                .setMessage("Fills in common line items and "
                        + "payment wording. Amounts stay blank "
                        + "for you to type — a template never "
                        + "guesses your prices.")
                .setItems(labels, (d, which) ->
                        applyDocumentPreset(which))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean hasTypedLines() {
        for (EditText[] fields : lineFields) {
            for (EditText field : fields) {
                if (!field.getText().toString().trim().isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    private void applyDocumentPreset(int presetIndex) {
        if (!hasTypedLines()) {
            fillPresetLines(presetIndex, true);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(DOCUMENT_PRESETS[presetIndex][0])
                .setMessage("You already have line items typed. "
                        + "Add the template lines underneath "
                        + "them, or replace them?")
                .setPositiveButton("Add lines",
                        (d, w) -> fillPresetLines(presetIndex,
                                false))
                .setNeutralButton("Replace lines",
                        (d, w) -> fillPresetLines(presetIndex,
                                true))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void fillPresetLines(int presetIndex, boolean replace) {
        String[] preset = DOCUMENT_PRESETS[presetIndex];
        int lineCount = preset.length - 3;
        if (!replace
                && lineFields.size() + lineCount > 500) {
            toast("500 line items is the limit for one document.");
            return;
        }
        if (replace) {
            linesBox.removeAllViews();
            lineFields.clear();
        }
        for (int i = 3; i < preset.length; i++) {
            String[] parts = preset[i].split("\t", -1);
            addLineRow(parts[0],
                    parts.length > 1 ? parts[1] : "1", "");
        }
        // Payment wording: append once, never duplicate it on a
        // second application, never overwrite the user's notes.
        String presetNotes = preset[2];
        String currentNotes = notesField.getText().toString();
        if (!currentNotes.contains(presetNotes)) {
            notesField.setText(currentNotes.trim().isEmpty()
                    ? presetNotes
                    : currentNotes.trim() + "\n\n" + presetNotes);
        }
        editorDirty = true;
        refreshTotals();
        toast(preset[0] + " template added — type the amounts "
                + "and check the quantities.");
    }

    // ---------- editor ----------

    private void showEditor(String invoiceId) {
        JSONObject invoice = findInvoice(loadProject(), invoiceId);
        if (invoice == null) {
            toast("Document not found.");
            showList();
            return;
        }
        openInvoiceId = invoiceId;
        buildEditor(invoice);
    }

    private void buildEditor(JSONObject invoice) {
        buildingEditor = true;
        editorKind = invoice.optString("kind", "invoice");
        editorSignoffId = invoice.optString("signoff_id");
        editorCreatedAt = invoice.optLong("created_at",
                System.currentTimeMillis() / 1000);
        root.removeAllViews();
        root.addView(Ui.text(this,
                ("estimate".equals(editorKind) ? "Estimate " : "Invoice ")
                        + invoice.optString("number"), 24, Ui.TEXT));

        kindSpinner = spinner(new String[]{"Invoice", "Estimate"},
                "estimate".equals(editorKind) ? 1 : 0);
        root.addView(Ui.text(this, "Document type", 13, Ui.MUTED));
        root.addView(kindSpinner);
        numberField = Ui.field(this, root, "Number (e.g. INV-001)",
                invoice.optString("number"));
        clientField = Ui.field(this, root, "Client",
                invoice.optString("client"));
        issueField = Ui.field(this, root, "Issue date (YYYY-MM-DD)",
                invoice.optString("issue_date"));
        dueField = Ui.field(this, root,
                "estimate".equals(editorKind)
                        ? "Valid until (YYYY-MM-DD, optional)"
                        : "Payment due date (YYYY-MM-DD, optional)",
                invoice.optString("due_date"));
        int statusIndex = 0;
        for (int i = 0; i < STATUS_VALUES.length; i++) {
            if (STATUS_VALUES[i].equals(
                    invoice.optString("status"))) {
                statusIndex = i;
            }
        }
        statusSpinner = spinner(STATUS_LABELS, statusIndex);
        root.addView(Ui.text(this, "Status", 13, Ui.MUTED));
        root.addView(statusSpinner);
        currencyField = Ui.field(this, root, "Currency symbol (e.g. £, $, €)",
                invoice.optString("currency", "£"));
        long taxBps = invoice.optLong("tax_rate_bps");
        taxField = Ui.field(this, root, "Tax/VAT rate % (e.g. 20)",
                (taxBps / 100) + "."
                        + String.format(java.util.Locale.US, "%02d",
                                Math.abs(taxBps % 100)));
        taxField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        discountField = Ui.field(this, root, "Discount (e.g. 25.00)",
                Native.formatMoney(invoice.optLong("discount_minor"), ""));
        discountField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL);

        if (CrewStore.canWrite(this)) {
            root.addView(Ui.button(this,
                    "Use a starting template…",
                    v -> documentPresetDialog()));
        }
        root.addView(Ui.sectionTitle(this, "Line items"));
        linesBox = new LinearLayout(this);
        linesBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(linesBox);
        lineFields.clear();
        JSONArray items = invoice.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) {
                    addLineRow(item.optString("description"),
                            Native.formatQty(item.optLong("qty_milli")),
                            Native.formatMoney(
                                    item.optLong("unit_price_minor"), ""));
                }
            }
        }
        if (lineFields.isEmpty()) addLineRow("", "1", "");
        if (CrewStore.canWrite(this)) {
            root.addView(Ui.button(this, "+ Add line item", v -> {
                if (lineFields.size() >= 500) {
                    toast("500 line items is the limit for one "
                            + "document.");
                    return;
                }
                addLineRow("", "1", "");
                editorDirty = true;
            }));
        }

        totalsView = Ui.text(this, "", 15, Ui.ACCENT);
        root.addView(totalsView);
        root.addView(Ui.button(this, "Recalculate totals",
                v -> refreshTotals()));

        bankField = multiField("Bank details for payment "
                + "(sort code / account / IBAN…)",
                invoice.optString("bank_details"));
        notesField = multiField("Notes", invoice.optString("notes"));

        if (!invoice.optString("author_name").isEmpty()) {
            root.addView(Ui.text(this, "Raised by "
                    + invoice.optString("author_name"), 13, Ui.MUTED));
        }
        if (CrewStore.canWrite(this)) {
            root.addView(Ui.primaryButton(this, "Save", v -> saveEditor(true)));
        } else {
            root.addView(Ui.text(this,
                    "Client viewer is read-only.", 14, Ui.ACCENT));
        }

        if (openInvoiceId != null && !openInvoiceId.isEmpty()
                && CrewStore.canWrite(this)) {
            String invoiceId = openInvoiceId;
            root.addView(Ui.sectionTitle(this, "Copy this document"));
            if ("estimate".equals(editorKind)) {
                root.addView(Ui.primaryButton(this,
                        "Create invoice from this estimate",
                        v -> duplicateDocument("invoice")));
            }
            root.addView(Ui.button(this,
                    "Duplicate as a new draft",
                    v -> duplicateDocument(editorKind)));
            root.addView(Ui.sectionTitle(this, "Share / upload"));
            root.addView(Ui.primaryButton(this, "Share PDF (best for clients)",
                    v -> exportDocument(invoiceId, true, false)));
            root.addView(Ui.button(this, "Share HTML",
                    v -> exportDocument(invoiceId, false, false)));
            root.addView(Ui.button(this, "⬆ Upload PDF to my server",
                    v -> exportDocument(invoiceId, true, true)));
            root.addView(Ui.button(this, "⬆ Upload HTML to my server",
                    v -> exportDocument(invoiceId, false, true)));
            root.addView(Ui.button(this,
                    "🔗 Upload PDF & share link",
                    v -> shareInvoiceLink(invoiceId)));
            JSONObject project = loadProject();
            String signer = signerName(project, editorSignoffId);
            root.addView(Ui.button(this,
                    signer.isEmpty() ? "✍ Add sign-off"
                            : "✍ Signed by " + signer + " — sign again",
                    v -> {
                        if (!saveEditor(false)) return;
                        Intent intent = new Intent(this, SignatureActivity.class);
                        intent.putExtra(SignatureActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(SignatureActivity.EXTRA_INVOICE_ID,
                                invoiceId);
                        intent.putExtra(SignatureActivity.EXTRA_CONTEXT,
                                ("estimate".equals(editorKind)
                                        ? "Estimate " : "Invoice ")
                                        + numberField.getText().toString().trim());
                        startActivity(intent);
                    }));
            if (CrewStore.isAdmin(this)) {
                root.addView(Ui.destructiveButton(this, "Delete document",
                        v -> confirmDelete(invoiceId)));
            }
        }
        root.addView(Ui.button(this, "← All documents", v -> showList()));
        watchDirty(numberField);
        watchDirty(clientField);
        watchDirty(issueField);
        watchDirty(dueField);
        watchDirty(currencyField);
        watchDirty(taxField);
        watchDirty(discountField);
        watchDirty(bankField);
        watchDirty(notesField);
        // Spinner changes are edits too (skip the initial
        // selection callback fired while building).
        watchSpinner(kindSpinner);
        watchSpinner(statusSpinner);
        boolean canWrite = CrewStore.canWrite(this);
        kindSpinner.setEnabled(canWrite);
        statusSpinner.setEnabled(canWrite);
        for (EditText field : new EditText[]{numberField, clientField,
                issueField, dueField, currencyField, taxField,
                discountField, bankField, notesField}) {
            field.setEnabled(canWrite);
        }
        for (EditText[] fields : lineFields) {
            for (EditText field : fields) field.setEnabled(canWrite);
        }
        editorDirty = false;
        buildingEditor = false;
        refreshTotals();
    }

    private void watchSpinner(Spinner spinner) {
        final boolean[] first = {true};
        spinner.setOnItemSelectedListener(
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent,
                            android.view.View view, int position,
                            long id) {
                        if (first[0]) {
                            first[0] = false;
                            return;
                        }
                        editorDirty = true;
                        if (totalsView != null && !buildingEditor) {
                            refreshTotals();
                        }
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {
                    }
                });
    }

    private Spinner spinner(String[] options, int selected) {
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, options));
        spinner.setSelection(selected);
        return spinner;
    }

    private EditText multiField(String hint, String value) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value == null ? "" : value);
        input.setTextColor(Ui.TEXT);
        input.setHintTextColor(Ui.MUTED);
        input.setMinLines(2);
        input.setGravity(android.view.Gravity.TOP);
        root.addView(input);
        return input;
    }

    private void addLineRow(String description, String qty, String unitPrice) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        EditText desc = new EditText(this);
        desc.setHint("Description (e.g. Labour, 2.5 hours)");
        desc.setText(description);
        desc.setTextColor(Ui.TEXT);
        desc.setHintTextColor(Ui.MUTED);
        row.addView(desc);
        LinearLayout numbers = new LinearLayout(this);
        numbers.setOrientation(LinearLayout.HORIZONTAL);
        EditText qtyField = new EditText(this);
        qtyField.setHint("Qty");
        qtyField.setText(qty);
        qtyField.setTextColor(Ui.TEXT);
        qtyField.setHintTextColor(Ui.MUTED);
        qtyField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        qtyField.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        EditText priceField = new EditText(this);
        priceField.setHint("Unit price");
        priceField.setText(unitPrice);
        priceField.setTextColor(Ui.TEXT);
        priceField.setHintTextColor(Ui.MUTED);
        priceField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        priceField.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        numbers.addView(qtyField);
        numbers.addView(priceField);
        row.addView(numbers);
        EditText[] fields = {desc, qtyField, priceField};
        watchDirty(desc);
        watchDirty(qtyField);
        watchDirty(priceField);
        if (CrewStore.canWrite(this)) {
            Button remove = Ui.button(this, "Remove line", v -> {
                linesBox.removeView(row);
                lineFields.remove(fields);
                editorDirty = true;
                refreshTotals();
            });
            row.addView(remove);
        }
        linesBox.addView(row);
        lineFields.add(fields);
    }

    /** Build the invoice JSON from the editor; null + toast on bad input. */
    private JSONObject collectInvoice(boolean reportErrors) {
        try {
            JSONObject invoice = new JSONObject();
            invoice.put("id", openInvoiceId == null || openInvoiceId.isEmpty()
                    ? UUID.randomUUID().toString() : openInvoiceId);
            invoice.put("kind",
                    kindSpinner.getSelectedItemPosition() == 1
                            ? "estimate" : "invoice");
            invoice.put("number", numberField.getText().toString().trim());
            invoice.put("client", clientField.getText().toString().trim());
            invoice.put("issue_date", issueField.getText().toString().trim());
            invoice.put("due_date", dueField.getText().toString().trim());
            int statusPosition =
                    statusSpinner.getSelectedItemPosition();
            invoice.put("status", STATUS_VALUES[
                    Math.max(0, Math.min(STATUS_VALUES.length - 1,
                            statusPosition))]);
            // Whitespace/newlines in the symbol break the PDF
            // table layout; core validation caps it at 8 chars.
            String currency = currencyField.getText().toString()
                    .replaceAll("\\s+", "");
            if (currency.length() > 8) {
                if (reportErrors) {
                    toast("Currency symbol is too long — use a "
                            + "symbol like £, $ or € (8 characters "
                            + "at most).");
                }
                return null;
            }
            invoice.put("currency", currency.isEmpty() ? "£" : currency);
            long taxBps = Native.parsePercentBps(
                    taxField.getText().toString().trim().isEmpty()
                            ? "0" : taxField.getText().toString());
            if (taxBps == Long.MIN_VALUE) {
                if (reportErrors) toast("Tax/VAT rate is not a valid percent.");
                return null;
            }
            invoice.put("tax_rate_bps", taxBps);
            long discount = Native.parseMoneyMinor(
                    discountField.getText().toString().trim().isEmpty()
                            ? "0" : discountField.getText().toString());
            if (discount == Long.MIN_VALUE) {
                if (reportErrors) toast("Discount is not a valid amount.");
                return null;
            }
            invoice.put("discount_minor", discount);
            JSONArray items = new JSONArray();
            for (int i = 0; i < lineFields.size(); i++) {
                EditText[] fields = lineFields.get(i);
                String desc = fields[0].getText().toString().trim();
                String qtyText = fields[1].getText().toString().trim();
                String priceText = fields[2].getText().toString().trim();
                if (desc.isEmpty() && qtyText.isEmpty() && priceText.isEmpty()) {
                    continue; // blank row
                }
                long qty = Native.parseQtyMilli(qtyText.isEmpty() ? "1" : qtyText);
                long price = Native.parseMoneyMinor(
                        priceText.isEmpty() ? "0" : priceText);
                if (qty == Long.MIN_VALUE || price == Long.MIN_VALUE) {
                    if (reportErrors) {
                        toast("Line " + (i + 1)
                                + ": quantity or unit price is not a number.");
                    }
                    return null;
                }
                JSONObject item = new JSONObject();
                item.put("description", desc);
                item.put("qty_milli", qty);
                item.put("unit_price_minor", price);
                items.put(item);
            }
            invoice.put("items", items);
            invoice.put("bank_details", bankField.getText().toString().trim());
            invoice.put("notes", notesField.getText().toString().trim());
            invoice.put("signoff_id", editorSignoffId);
            invoice.put("created_at", editorCreatedAt);
            return invoice;
        } catch (Exception e) {
            if (reportErrors) toast("Could not read the form.");
            return null;
        }
    }

    private void refreshTotals() {
        JSONObject invoice = collectInvoice(false);
        if (invoice == null) {
            totalsView.setText("Totals: check the numbers entered.");
            return;
        }
        JSONObject t = totals(invoice);
        String currency = invoice.optString("currency", "£");
        StringBuilder sb = new StringBuilder()
                .append("Subtotal ")
                .append(Native.formatMoney(t.optLong("subtotal_minor"), currency));
        if (t.optLong("discount_minor") != 0) {
            sb.append(" · Discount ")
                    .append(t.optLong("discount_minor") > 0 ? "-" : "")
                    .append(Native.formatMoney(
                            t.optLong("discount_minor"), currency));
        }
        if (invoice.optLong("tax_rate_bps") != 0) {
            sb.append(" · Tax/VAT ")
                    .append(Native.formatMoney(t.optLong("tax_minor"), currency));
        }
        sb.append("\nTotal ")
                .append(Native.formatMoney(t.optLong("total_minor"), currency));
        // Surface core validation live (discount over subtotal,
        // due before issue, zero qty…) instead of only on Save.
        JSONArray errors = t.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            sb.append("\n⚠ ");
            for (int i = 0; i < errors.length() && i < 3; i++) {
                if (i > 0) sb.append(" · ");
                sb.append(errors.optString(i));
            }
            if (errors.length() > 3) {
                sb.append(" · +").append(errors.length() - 3)
                        .append(" more");
            }
        }
        totalsView.setText(sb.toString());
    }

    private boolean saveEditor(boolean announce) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return false;
        }
        JSONObject invoice = collectInvoice(true);
        if (invoice == null) return false;
        JSONObject t = totals(invoice);
        JSONArray errors = t.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < errors.length(); i++) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("• ").append(errors.optString(i));
            }
            new AlertDialog.Builder(this)
                    .setTitle("Fix these first")
                    .setMessage(sb.toString())
                    .setPositiveButton("OK", null)
                    .show();
            return false;
        }
        JSONObject project = loadProject();
        if (project == null) return false;
        // Duplicate kind+number makes documents indistinguishable
        // and their generated files collide.
        JSONArray existingInvoices = project.optJSONArray("invoices");
        if (existingInvoices != null) {
            for (int i = 0; i < existingInvoices.length(); i++) {
                JSONObject other = existingInvoices.optJSONObject(i);
                if (other != null
                        && !invoice.optString("id")
                                .equals(other.optString("id"))
                        && invoice.optString("kind")
                                .equals(other.optString("kind"))
                        && invoice.optString("number").trim()
                                .equalsIgnoreCase(
                                        other.optString("number")
                                                .trim())) {
                    toast("Another " + invoice.optString("kind")
                            + " already uses number "
                            + invoice.optString("number") + ".");
                    return false;
                }
            }
        }
        try {
            JSONArray invoices = project.optJSONArray("invoices");
            if (invoices == null) {
                invoices = new JSONArray();
                project.put("invoices", invoices);
            }
            boolean replaced = false;
            String previousStatus = "";
            for (int i = 0; i < invoices.length(); i++) {
                JSONObject existing = invoices.optJSONObject(i);
                if (existing != null && invoice.optString("id")
                        .equals(existing.optString("id"))) {
                    previousStatus = existing.optString("status", "draft");
                    // Keep the original author; the editor is in the
                    // activity log.
                    if (!existing.optString("author_name").isEmpty()) {
                        invoice.put("author_id",
                                existing.optString("author_id"));
                        invoice.put("author_name",
                                existing.optString("author_name"));
                    }
                    // A sign-off recorded after this editor opened
                    // must not be erased by the stale editor value.
                    if (!existing.optString("signoff_id").isEmpty()
                            && !existing.optString("signoff_id")
                                    .equals(invoice
                                            .optString("signoff_id"))) {
                        invoice.put("signoff_id",
                                existing.optString("signoff_id"));
                        editorSignoffId =
                                existing.optString("signoff_id");
                    }
                    invoices.put(i, invoice);
                    replaced = true;
                }
            }
            if (!replaced) {
                CrewStore.stampAuthor(this, invoice);
                invoices.put(invoice);
                ActivityLog.append(this, project, "invoice",
                        "Created " + invoice.optString("kind") + " "
                                + invoice.optString("number"), "");
            }
            if ("sent".equals(invoice.optString("status"))
                    && !"sent".equals(previousStatus)) {
                ActivityLog.append(this, project, "invoice",
                        "Invoice " + invoice.optString("number")
                                + " marked sent", "");
            }
            ProjectStore.save(this, project);
            clearDraft();
            openInvoiceId = invoice.optString("id");
            if (announce) {
                toast("Saved · Total " + Native.formatMoney(
                        t.optLong("total_minor"),
                        invoice.optString("currency", "£")));
            }
            showEditor(openInvoiceId);
            return true;
        } catch (Exception e) {
            toast("Could not save: " + e.getMessage());
            return false;
        }
    }

    private String signerName(JSONObject project, String signoffId) {
        JSONArray signoffs = project == null
                ? null : project.optJSONArray("signoffs");
        if (signoffs == null || signoffId == null || signoffId.isEmpty()) {
            return "";
        }
        for (int i = 0; i < signoffs.length(); i++) {
            JSONObject signoff = signoffs.optJSONObject(i);
            if (signoff != null && signoffId.equals(signoff.optString("id"))) {
                return signoff.optString("name");
            }
        }
        return "";
    }

    /** Generate PDF/HTML (saving first) then share or queue for upload. */
    private void exportDocument(String invoiceId, boolean pdf, boolean upload) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        // Never export the stale saved copy when the editor has
        // unsaved/invalid changes.
        if (!saveEditor(false)) return;
        if (openInvoiceId == null || openInvoiceId.isEmpty()) return;
        String savedId = openInvoiceId;
        new Thread(() -> {
            try {
                JSONObject project = loadProject();
                JSONObject invoice = findInvoice(project, savedId);
                if (project == null || invoice == null) {
                    throw new Exception("document not found");
                }
                File file;
                if (pdf) {
                    file = PdfReports.writeInvoicePdf(this, project, invoice);
                } else {
                    String html = Native.invoiceHtml(project.toString(), savedId,
                            BrandingSettings.load(this)
                                    .toJson(this, true).toString());
                    ShareManager.requireHtml(html, "invoice page");
                    file = new File(ProjectStore.projectDir(this, projectId),
                            PdfReports.invoiceFileStem(invoice) + ".html");
                    ProjectStore.writeText(file, html);
                }
                String fileName = file.getName();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (upload) {
                        UploadQueue.enqueueFile(this, projectId, fileName);
                        UploadQueue.process(this, true);
                        toast(ServerSettings.load(this).isConfigured()
                                ? "Queued for upload to your server: " + fileName
                                : "Queued: " + fileName
                                        + ". Configure your server in "
                                        + "Server settings to send it.");
                    } else {
                        shareFile(fileName, pdf ? "application/pdf" : "text/html",
                                ("estimate".equals(invoice.optString("kind"))
                                        ? "Estimate " : "Invoice ")
                                        + invoice.optString("number"));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        toast("Could not build document: "
                                + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private void shareFile(String fileName, String mime, String subject) {
        try {
            Uri uri = ProofProvider.uriFor(projectId, fileName);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, subject);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            AppLock.beginExternalActivity();
            startActivity(Intent.createChooser(send, "Share " + subject));
        } catch (Exception e) {
            toast("No app found to share with. The document is "
                    + "saved as " + fileName + " in the project.");
        }
    }

    /** Generate the PDF, upload it to the user's server, share its URL. */
    private void shareInvoiceLink(String invoiceId) {
        if (!CrewStore.canWrite(this)) {
            toast("Client viewer is read-only.");
            return;
        }
        if (!saveEditor(false)) return;
        String savedId = openInvoiceId;
        toast("Building PDF and uploading to your server…");
        new Thread(() -> {
            try {
                JSONObject project = loadProject();
                JSONObject invoice = findInvoice(project, savedId);
                if (project == null || invoice == null) {
                    throw new Exception("Document not found.");
                }
                java.io.File file = PdfReports.writeInvoicePdf(
                        this, project, invoice);
                String link = ShareManager.reportLink(
                        this, projectId, file.getName());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this)
                        .setTitle("Share link")
                        .setMessage(link + "\n\n" + ShareManager.HONESTY)
                        .setPositiveButton("Share link", (d, w) -> {
                            try {
                                AppLock.beginExternalActivity();
                                startActivity(ShareManager.shareIntent(
                                        invoice.optString("number")
                                                + " — SiteCam", link));
                            } catch (Exception e) {
                                toast("No app found to share with.");
                            }
                        })
                        .setNegativeButton("Close", null)
                        .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        toast(e.getMessage());
                    }
                });
            }
        }).start();
    }

    private void confirmDelete(String invoiceId) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this document?")
                .setPositiveButton("Delete", (d, w) -> {
                    if (!CrewStore.isAdmin(this)) {
                        toast("Only an admin can delete documents.");
                        return;
                    }
                    JSONObject project = loadProject();
                    JSONArray invoices = project == null
                            ? null : project.optJSONArray("invoices");
                    if (invoices != null) {
                        for (int i = invoices.length() - 1; i >= 0; i--) {
                            JSONObject invoice = invoices.optJSONObject(i);
                            if (invoice != null && invoiceId.equals(
                                    invoice.optString("id"))) {
                                invoices.remove(i);
                            }
                        }
                        try {
                            ProjectStore.save(this, project);
                        } catch (Exception e) {
                            toast("Could not delete: "
                                    + e.getMessage());
                            return;
                        }
                    }
                    toast("Document deleted.");
                    showList();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
