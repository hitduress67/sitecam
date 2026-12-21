package io.github.hitduress67.sitecam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * PDF reports and invoice documents via Android's PdfDocument
 * (A4, paginated, branded header, downsampled images embedded).
 * Capture filtering is decided by the Rust core
 * (Native.reportCaptureIds) so PDF and HTML agree.
 *
 * Report presets (below) are the gallery the report dialog
 * should offer: each preset is a plain-English name and
 * description over the core's three templates
 * (standard/client/detailed) plus section choices, expressed as
 * the same options JSON the core already understands — so a
 * preset works identically for PDF and HTML with no core change.
 */
final class PdfReports {
    private static final int PAGE_W = 595;   // A4 at 72dpi
    private static final int PAGE_H = 842;
    private static final int MARGIN = 36;
    private static final int CONTENT_W = PAGE_W - 2 * MARGIN;
    private static final int HEADER_H = 64;
    private static final int FOOTER_H = 28;
    /** Hard safety cap: PdfDocument holds every page until
     *  writeTo, so an unbounded report can OOM the app and lose
     *  the previous report.pdf with it. Content past the capture
     *  cap is omitted with an explicit notice in the PDF (never
     *  silently); past the page cap generation fails with
     *  guidance and the previous file is untouched. */
    static final int MAX_PAGES = 600;
    static final int MAX_CAPTURES_RENDERED = 400;
    private static final int MAX_TEXT_CHARS = 12000;

    /** Progress for large reports; called on the worker thread. */
    interface Progress {
        void onProgress(int done, int total, String stage);
    }

    /** Thrown when the caller's cancel flag / thread interrupt
     *  fires; no output file is written or replaced. */
    static final class Cancelled extends Exception {
        Cancelled() { super("Report generation cancelled."); }
    }

    private static void checkCancelled(
            java.util.concurrent.atomic.AtomicBoolean cancel)
            throws Cancelled {
        if ((cancel != null && cancel.get())
                || Thread.currentThread().isInterrupted()) {
            throw new Cancelled();
        }
    }

    private PdfReports() {}

    // ---------- report template presets (gallery) ----------

    /**
     * Built-in report presets for a gallery picker. Each entry:
     * {id, name, description, options:{template, include_*}}.
     * The options object is ready to merge into a report run
     * (see applyPreset); date/tag/branding stay the caller's.
     * Order is the order a gallery should show them: the common
     * client-facing one first.
     */
    static JSONArray reportPresets() {
        JSONArray presets = new JSONArray();
        try {
            presets.put(preset("client-progress",
                    "Client progress update",
                    "Short, friendly summary for the client: "
                            + "photos, checklist and forms. No "
                            + "hashes, codes, transcripts or "
                            + "activity log.",
                    "client", true, true, false, true, true,
                    true, false));
            presets.put(preset("standard-record",
                    "Standard site record",
                    "The everyday record: everything ticked in "
                            + "the report options, with capture "
                            + "details but no file hashes.",
                    "standard", true, true, true, true, true,
                    true, true));
            presets.put(preset("detailed-evidence",
                    "Detailed evidence pack",
                    "Everything, plus walkthroughs, document "
                            + "text and SHA-256 hashes — for "
                            + "disputes, handovers and audits.",
                    "detailed", true, true, true, true, true,
                    true, true));
            presets.put(preset("photos-only",
                    "Photos only",
                    "Just the captures and their notes/tags — "
                            + "no checklist, forms or sign-off. "
                            + "Good for a quick visual update.",
                    "standard", false, false, false, false,
                    false, false, false));
            presets.put(preset("forms-signoff",
                    "Forms & sign-off pack",
                    "Checklist, completed forms and signatures "
                            + "with the photos. No transcripts or "
                            + "activity log.",
                    "standard", true, false, false, true, true,
                    false, false));
            presets.put(preset("before-after",
                    "Before / after showcase",
                    "Before-and-after pairs front and centre "
                            + "with the captures; no forms, "
                            + "transcripts or activity log.",
                    "client", false, true, false, false, false,
                    true, false));
        } catch (Exception ignored) {
            // Static data; cannot fail in practice.
        }
        return presets;
    }

    private static JSONObject preset(String id, String name,
            String description, String template,
            boolean checklist, boolean pairs, boolean transcripts,
            boolean forms, boolean signoff, boolean comments,
            boolean activity) throws Exception {
        JSONObject options = new JSONObject();
        options.put("template", template);
        options.put("include_checklist", checklist);
        options.put("include_pairs", pairs);
        options.put("include_transcripts", transcripts);
        options.put("include_forms", forms);
        options.put("include_signoff", signoff);
        options.put("include_comments", comments);
        options.put("include_activity", activity);
        JSONObject preset = new JSONObject();
        preset.put("id", id);
        preset.put("name", name);
        preset.put("description", description);
        preset.put("options", options);
        return preset;
    }

    /** One preset by id, or null. */
    static JSONObject reportPreset(String presetId) {
        if (presetId == null) return null;
        JSONArray presets = reportPresets();
        for (int i = 0; i < presets.length(); i++) {
            JSONObject preset = presets.optJSONObject(i);
            if (preset != null && presetId.equals(
                    preset.optString("id"))) {
                return preset;
            }
        }
        return null;
    }

    /**
     * Apply a preset to report options being built: sets the
     * core template + section toggles and records preset_id /
     * preset_name so the finished document can say which style
     * was used in plain English. Date/tag/branding already in
     * the options are left alone. Unknown id = options returned
     * unchanged (never a half-applied preset).
     */
    static JSONObject applyPreset(JSONObject options,
                                  String presetId) {
        JSONObject preset = reportPreset(presetId);
        if (preset == null || options == null) return options;
        try {
            JSONObject presetOptions =
                    preset.optJSONObject("options");
            java.util.Iterator<String> keys =
                    presetOptions.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                options.put(key, presetOptions.opt(key));
            }
            options.put("preset_id", preset.optString("id"));
            options.put("preset_name", preset.optString("name"));
        } catch (Exception ignored) {
            // Options object is caller-owned JSON; a put failure
            // here leaves the previous values, still valid.
        }
        return options;
    }

    /** Plain-English name for a core report template value. */
    static String reportTemplateLabel(String template) {
        String t = template == null ? ""
                : template.trim().toLowerCase(java.util.Locale.US);
        switch (t) {
            case "client": return "Client progress update";
            case "detailed": return "Detailed evidence pack";
            default: return "Standard site record";
        }
    }

    /** Style line for a finished report: the preset's name when
     *  one was applied, else the plain template name. Never the
     *  raw core value ("standard template" meant nothing). */
    private static String reportStyleLabel(JSONObject options,
                                           String template) {
        String presetName = options == null ? ""
                : options.optString("preset_name")
                        .replaceAll("[\\u0000-\\u001F\\u007F]+",
                                " ").trim();
        if (presetName.length() > 80) {
            presetName = presetName.substring(0, 80).trim();
        }
        return presetName.isEmpty()
                ? reportTemplateLabel(template) : presetName;
    }

    // ---------- paginated canvas ----------

    private static final class Pager {
        final PdfDocument doc = new PdfDocument();
        final BrandingSettings branding;
        final Bitmap logo;
        final String title;
        PdfDocument.Page page;
        Canvas canvas;
        float y;
        int pageNo;
        final java.util.concurrent.atomic.AtomicBoolean cancel;

        Pager(Context context, BrandingSettings branding, String title) {
            this(context, branding, title, null);
        }

        Pager(Context context, BrandingSettings branding, String title,
              java.util.concurrent.atomic.AtomicBoolean cancel) {
            this.branding = branding;
            this.title = title;
            this.cancel = cancel;
            this.logo = BrandingSettings.hasLogo(context)
                    ? PhotoFiles.decodeDownsampled(
                            BrandingSettings.logoFile(context), 256)
                    : null;
            startPage();
        }

        void startPage() {
            // startPage is called from ensure()/text loops deep in
            // rendering; cancellation and the page cap are checked
            // here so every section honours them without each call
            // site threading checks through. The unchecked wrapper
            // is unwrapped by the write* entry points.
            try {
                checkCancelled(cancel);
            } catch (Cancelled e) {
                throw new IllegalStateException(e);
            }
            if (pageNo >= MAX_PAGES) {
                throw new IllegalStateException(new Exception(
                        "This report would exceed " + MAX_PAGES
                                + " pages. Narrow it with the date "
                                + "or tag options, or turn off "
                                + "sections (forms, pairs, comments), "
                                + "then try again. The previous "
                                + "report file was not changed."));
            }
            pageNo++;
            page = doc.startPage(new PdfDocument.PageInfo.Builder(
                    PAGE_W, PAGE_H, pageNo).create());
            canvas = page.getCanvas();
            canvas.drawColor(Color.WHITE);
            Paint band = new Paint();
            band.setColor(branding.colourInt());
            canvas.drawRect(0, 0, PAGE_W, HEADER_H, band);
            float textX = MARGIN;
            if (logo != null) {
                float h = HEADER_H - 16;
                float w = h * logo.getWidth() / Math.max(1, logo.getHeight());
                if (w > 140) { w = 140; h = w * logo.getHeight() / logo.getWidth(); }
                canvas.drawBitmap(logo, null,
                        new RectF(MARGIN, (HEADER_H - h) / 2, MARGIN + w,
                                (HEADER_H + h) / 2), null);
                textX = MARGIN + w + 12;
            }
            Paint white = new Paint(Paint.ANTI_ALIAS_FLAG);
            white.setColor(Color.WHITE);
            String company = branding.companyName.trim();
            if (!company.isEmpty()) {
                white.setTypeface(Typeface.DEFAULT_BOLD);
                white.setTextSize(15);
                canvas.drawText(ellipsize(white, company, PAGE_W - textX - MARGIN),
                        textX, 26, white);
            }
            white.setTypeface(Typeface.DEFAULT);
            white.setTextSize(13);
            canvas.drawText(ellipsize(white, title, PAGE_W - textX - MARGIN),
                    textX, company.isEmpty() ? 40 : 48, white);
            y = HEADER_H + 24;
        }

        private boolean closed;

        /** Idempotent: safe in a finally after writeTo. */
        void close() {
            if (closed) return;
            closed = true;
            try {
                if (page != null) {
                    doc.finishPage(page);
                    page = null;
                }
            } catch (Exception ignored) {
            }
            try {
                doc.close();
            } catch (Exception ignored) {
            }
            if (logo != null && !logo.isRecycled()) logo.recycle();
        }

        void finishPage() {
            if (page == null) return;
            Paint footer = new Paint(Paint.ANTI_ALIAS_FLAG);
            footer.setColor(Color.GRAY);
            footer.setTextSize(9);
            canvas.drawText("Page " + pageNo + " · Generated by "
                    + Native.version(), MARGIN, PAGE_H - 12, footer);
            doc.finishPage(page);
            page = null;
        }

        void ensure(float height) {
            if (y + height > PAGE_H - FOOTER_H) {
                finishPage();
                startPage();
            }
        }

        void heading(String s) {
            ensure(30);
            y += 10;
            Paint p = paint(16, true, Color.BLACK);
            canvas.drawText(ellipsize(p, s, CONTENT_W), MARGIN, y, p);
            y += 8;
            Paint rule = new Paint();
            rule.setColor(branding.colourInt());
            canvas.drawRect(MARGIN, y, PAGE_W - MARGIN, y + 2, rule);
            y += 16;
        }

        void text(String s, float size, boolean bold, int color) {
            if (s == null || s.isEmpty()) return;
            if (s.length() > MAX_TEXT_CHARS) {
                // One transcript/document-text field must not be
                // able to add hundreds of pages by itself.
                s = s.substring(0, MAX_TEXT_CHARS)
                        + "\n… [truncated in this PDF; full text "
                        + "is in the project]";
            }
            Paint p = paint(size, bold, color);
            float lineH = size * 1.35f;
            for (String paragraph : s.split("\n", -1)) {
                String rest = paragraph;
                if (rest.isEmpty()) {
                    ensure(lineH);
                    y += lineH;
                    continue;
                }
                while (!rest.isEmpty()) {
                    int count = p.breakText(rest, true, CONTENT_W, null);
                    if (count <= 0) count = 1;
                    // Prefer breaking at a space when wrapping mid-line.
                    if (count < rest.length()) {
                        int space = rest.lastIndexOf(' ', count);
                        if (space > count / 2) count = space;
                    }
                    ensure(lineH);
                    canvas.drawText(rest.substring(0, count).trim(),
                            MARGIN, y, p);
                    y += lineH;
                    rest = rest.substring(count).trim();
                }
            }
            y += 4;
        }

        void para(String s) { text(s, 12, false, Color.rgb(0x22, 0x22, 0x22)); }
        void small(String s) { text(s, 10, false, Color.GRAY); }

        /** Draw a bitmap fitted to maxW x maxH at x; returns height used. */
        float image(Bitmap bitmap, float x, float maxW, float maxH) {
            if (bitmap == null) return 0;
            float ratio = Math.min(maxW / bitmap.getWidth(),
                    maxH / bitmap.getHeight());
            float w = bitmap.getWidth() * ratio;
            float h = bitmap.getHeight() * ratio;
            canvas.drawBitmap(bitmap, null, new RectF(x, y, x + w, y + h), null);
            return h;
        }

        void imageBlock(Bitmap bitmap, float maxH) {
            if (bitmap == null) return;
            float ratio = Math.min((float) CONTENT_W / bitmap.getWidth(),
                    maxH / bitmap.getHeight());
            float h = bitmap.getHeight() * ratio;
            ensure(h + 8);
            image(bitmap, MARGIN, CONTENT_W, maxH);
            y += h + 8;
        }

        void writeTo(File file) throws Exception {
            checkCancelled(cancel);
            File parent = file.getParentFile();
            if (parent != null && parent.getUsableSpace() > 0
                    && parent.getUsableSpace() < 1024 * 1024) {
                throw new Exception("Not enough free space on this "
                        + "phone to write the PDF.");
            }
            if (page != null) finishPage();
            // Temp + rename: a failed write must not truncate the
            // previous report.pdf / invoice PDF.
            File temp = new File(file.getParentFile(),
                    file.getName() + ".tmp-" + System.nanoTime());
            try {
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    doc.writeTo(out);
                    out.flush();
                    try {
                        out.getFD().sync();
                    } catch (Exception ignored) {
                    }
                }
                ProjectStore.moveReplacing(temp, file);
            } catch (Exception e) {
                temp.delete();
                throw e;
            } finally {
                close();
            }
        }

        static Paint paint(float size, boolean bold, int color) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(size);
            p.setColor(color);
            p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            return p;
        }

        static String ellipsize(Paint p, String s, float maxW) {
            if (p.measureText(s) <= maxW) return s;
            String ellipsis = "…";
            int count = p.breakText(s, true,
                    maxW - p.measureText(ellipsis), null);
            return s.substring(0, Math.max(0, count)) + ellipsis;
        }
    }

    private static String dateOf(long unixSeconds) {
        long clamped = Math.max(-62167219200L,
                Math.min(253402300799L, unixSeconds));
        return DateTimeFormatter.ofPattern("yyyy-MM-dd")
                .withZone(ZoneOffset.UTC)
                .format(Instant.ofEpochSecond(clamped));
    }

    private static String stampOf(JSONObject capture) {
        double lat = capture.optDouble("latitude", Double.NaN);
        double lon = capture.optDouble("longitude", Double.NaN);
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude")
                && Double.isFinite(lat) && Double.isFinite(lon)
                && lat >= -90 && lat <= 90
                && lon >= -180 && lon <= 180;
        return Native.stamp(capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0, hasGps);
    }

    private static boolean isVideo(JSONObject capture) {
        String name = capture.optString("file_name")
                .toLowerCase(java.util.Locale.US);
        return "video".equals(capture.optString("kind"))
                || name.endsWith(".mp4") || name.endsWith(".mov")
                || name.endsWith(".mkv") || name.endsWith(".webm")
                || name.endsWith(".3gp");
    }

    private static Bitmap captureBitmap(Context context, String projectId,
                                        JSONObject capture, int maxDim) {
        File file = ProjectStore.displayFile(context, projectId, capture);
        String name = file.getName().toLowerCase(java.util.Locale.US);
        boolean displayIsImage = name.endsWith(".jpg")
                || name.endsWith(".jpeg") || name.endsWith(".png")
                || name.endsWith(".webp");
        // A video whose display file is its thumbnail/stamped
        // image must be decoded as an image, not fed to the
        // video frame extractor.
        return isVideo(capture) && !displayIsImage
                ? PhotoFiles.videoFrame(file, maxDim)
                : PhotoFiles.decodeDownsampled(file, maxDim);
    }

    // ---------- project report ----------

    private static Exception unwrap(Exception e) {
        if (e instanceof IllegalStateException
                && e.getCause() instanceof Exception) {
            return (Exception) e.getCause();
        }
        return e;
    }

    static File writeProjectPdf(Context context, JSONObject project,
                                JSONObject options) throws Exception {
        return writeProjectPdf(context, project, options, null, null);
    }

    static File writeProjectPdf(Context context, JSONObject project,
                                JSONObject options, Progress progress,
                                java.util.concurrent.atomic.AtomicBoolean
                                        cancel) throws Exception {
        try {
            return writeProjectPdfInner(context, project, options,
                    progress, cancel);
        } catch (Exception e) {
            throw unwrap(e);
        }
    }

    private static File writeProjectPdfInner(Context context,
            JSONObject project, JSONObject options, Progress progress,
            java.util.concurrent.atomic.AtomicBoolean cancel)
            throws Exception {
        if (project == null) {
            throw new Exception("Project not found — the report "
                    + "was not created.");
        }
        if (options == null) options = new JSONObject();
        String projectId = project.optString("id");
        String template = options.optString("template", "standard")
                .trim().toLowerCase(java.util.Locale.US);
        if (!"client".equals(template)
                && !"detailed".equals(template)) {
            template = "standard";
        }
        BrandingSettings branding = BrandingSettings.load(context);
        String title = "client".equals(template)
                ? project.optString("name") + " — client update"
                : project.optString("name") + " — report";
        Pager pager = new Pager(context, branding, title, cancel);
        try {
        checkCancelled(cancel);
        // Filtering decided by the Rust core, identical to HTML.
        Set<String> included = new HashSet<>();
        JSONArray ids = new JSONArray(Native.reportCaptureIds(
                project.toString(), options.toString()));
        for (int i = 0; i < ids.length(); i++) included.add(ids.optString(i));
        List<JSONObject> captures = new ArrayList<>();
        JSONArray all = project.optJSONArray("captures");
        // Rust order (chronological), matching the HTML report —
        // not raw project order.
        java.util.Set<String> seenIds = new HashSet<>();
        // Index once: findCapture per id (and per form photo, pair
        // and sequence entry below) is O(captures^2) on a large
        // report. Comments grouped once for the same reason — the
        // capture loop used to rescan every comment per capture.
        java.util.Map<String, JSONObject> byId =
                ProjectStore.captureIndex(project);
        java.util.Map<String, List<JSONObject>> commentsByCapture =
                new java.util.HashMap<>();
        JSONArray allComments = project.optJSONArray("comments");
        if (allComments != null) {
            for (int i = 0; i < allComments.length(); i++) {
                JSONObject comment = allComments.optJSONObject(i);
                if (comment != null) {
                    commentsByCapture
                            .computeIfAbsent(
                                    comment.optString("capture_id"),
                                    k -> new ArrayList<>())
                            .add(comment);
                }
            }
        }
        for (int i = 0; i < ids.length(); i++) {
            String id = ids.optString(i);
            if (!seenIds.add(id)) continue;
            JSONObject c = byId.get(id);
            if (c != null) captures.add(c);
        }

        String sub = project.optString("client");
        if (!project.optString("address").isEmpty()) {
            sub = sub.isEmpty() ? project.optString("address")
                    : sub + " · " + project.optString("address");
        }
        if (!sub.isEmpty()) pager.para(sub);
        pager.small("Created " + dateOf(project.optLong("created_at"))
                + " · " + captures.size() + " of "
                + (all == null ? 0 : all.length()) + " capture(s) · "
                + reportStyleLabel(options, template));
        int omittedCaptures = Math.max(0,
                captures.size() - MAX_CAPTURES_RENDERED);
        // Summary first: a client/standard reader gets the state
        // of the job without paging through every capture.
        pager.heading("client".equals(template)
                ? "Progress summary" : "Summary");
        long earliest = Long.MAX_VALUE;
        long latest = Long.MIN_VALUE;
        for (JSONObject c : captures) {
            long taken = c.optLong("taken_at");
            if (taken > 0) {
                earliest = Math.min(earliest, taken);
                latest = Math.max(latest, taken);
            }
        }
        StringBuilder summary = new StringBuilder();
        summary.append(captures.size()).append(" capture(s) in this "
                + "report");
        if (earliest != Long.MAX_VALUE) {
            summary.append(", ").append(dateOf(earliest));
            if (latest != earliest) {
                summary.append(" to ").append(dateOf(latest));
            }
        }
        summary.append('.');
        JSONArray summaryChecklist =
                project.optJSONArray("checklist");
        if (options.optBoolean("include_checklist", true)
                && summaryChecklist != null
                && summaryChecklist.length() > 0) {
            int done = 0;
            for (int i = 0; i < summaryChecklist.length(); i++) {
                JSONObject item = summaryChecklist.optJSONObject(i);
                if (item != null && item.optBoolean("done")) done++;
            }
            summary.append(" Checklist ").append(done).append('/')
                    .append(summaryChecklist.length())
                    .append(" done.");
        }
        JSONArray summaryForms = project.optJSONArray("forms");
        if (options.optBoolean("include_forms", true)
                && summaryForms != null && summaryForms.length() > 0) {
            int complete = 0;
            int counted = 0;
            for (int i = 0; i < summaryForms.length(); i++) {
                JSONObject form = summaryForms.optJSONObject(i);
                if (form == null) continue;
                counted++;
                JSONObject v = new JSONObject(
                        Native.formValidationJson(form.toString()));
                if (v.optBoolean("complete")) complete++;
            }
            if (counted > 0) {
                summary.append(" Forms ").append(complete)
                        .append('/').append(counted)
                        .append(" complete.");
            }
        }
        if (!project.optString("due_date").trim().isEmpty()) {
            summary.append(" Due ")
                    .append(project.optString("due_date").trim())
                    .append('.');
        }
        pager.para(summary.toString());
        if (omittedCaptures > 0) {
            pager.para("This is a large project: the first "
                    + MAX_CAPTURES_RENDERED + " matching captures "
                    + "are shown and " + omittedCaptures
                    + " more are omitted from this PDF so it stays "
                    + "a usable size. Use the date or tag report "
                    + "options to produce a PDF of the rest.");
        }
        if (progress != null) {
            progress.onProgress(0, captures.size(), "Preparing");
        }

        if (options.optBoolean("include_checklist", true)) {
            JSONArray checklist = project.optJSONArray("checklist");
            if (checklist != null && checklist.length() > 0) {
                pager.heading("Checklist");
                int checklistShown = Math.min(checklist.length(), 500);
                for (int i = 0; i < checklistShown; i++) {
                    JSONObject item = checklist.optJSONObject(i);
                    if (item == null) continue;
                    pager.para((item.optBoolean("done") ? "[x] " : "[ ] ")
                            + item.optString("label"));
                }
                if (checklist.length() > checklistShown) {
                    pager.small("… and "
                            + (checklist.length() - checklistShown)
                            + " more checklist item(s) omitted from "
                            + "this PDF.");
                }
            }
        }

        if (options.optBoolean("include_forms", true)) {
            JSONArray forms = project.optJSONArray("forms");
            if (forms != null) {
                for (int i = 0; i < forms.length(); i++) {
                    checkCancelled(cancel);
                    JSONObject form = forms.optJSONObject(i);
                    if (form == null) continue;
                    JSONObject validation = new JSONObject(
                            Native.formValidationJson(form.toString()));
                    pager.heading("Form: " + form.optString("name") + " ("
                            + validation.optInt("percent") + "% complete)");
                    JSONArray items = form.optJSONArray("items");
                    if (items == null) continue;
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject item = items.optJSONObject(j);
                        if (item == null) continue;
                        boolean satisfied = isSatisfied(item);
                        StringBuilder line = new StringBuilder()
                                .append(satisfied ? "[x] " : "[ ] ")
                                .append(item.optString("label"));
                        if (!"check".equals(item.optString("kind"))
                                && !item.optString("value").trim().isEmpty()) {
                            line.append(": ").append(item.optString("value").trim());
                        }
                        if (item.optBoolean("required")) line.append(" (required)");
                        if (item.optBoolean("required_photo")
                                && item.optString("photo_capture_id").isEmpty()) {
                            line.append(" — photo required, none attached");
                        }
                        pager.para(line.toString());
                        JSONObject photo = byId.get(
                                item.optString("photo_capture_id"));
                        if (photo != null) {
                            Bitmap bitmap = captureBitmap(
                                    context, projectId, photo, 640);
                            if (bitmap != null) {
                                pager.imageBlock(bitmap, 180);
                                bitmap.recycle();
                            }
                        }
                    }
                }
            }
        }

        if (options.optBoolean("include_pairs", true)) {
            JSONArray pairs = project.optJSONArray("pairs");
            boolean headingDone = false;
            if (pairs != null) {
                for (int i = 0; i < pairs.length(); i++) {
                    checkCancelled(cancel);
                    JSONObject pair = pairs.optJSONObject(i);
                    if (pair == null
                            || !included.contains(pair.optString("before_id"))
                            || !included.contains(pair.optString("after_id"))) {
                        continue;
                    }
                    JSONObject before = byId.get(
                            pair.optString("before_id"));
                    JSONObject after = byId.get(
                            pair.optString("after_id"));
                    if (before == null || after == null) continue;
                    if (!headingDone) {
                        pager.heading("Before / after");
                        headingDone = true;
                    }
                    if (!pair.optString("label").trim().isEmpty()) {
                        pager.text(pair.optString("label"), 13, true, Color.BLACK);
                    }
                    Bitmap b = captureBitmap(context, projectId, before, 640);
                    Bitmap a = captureBitmap(context, projectId, after, 640);
                    float half = (CONTENT_W - 12) / 2f;
                    float h = 0;
                    pager.ensure(230);
                    float top = pager.y;
                    if (b != null) h = Math.max(h, pager.image(b, MARGIN, half, 200));
                    pager.y = top;
                    if (a != null) {
                        h = Math.max(h, pager.image(a, MARGIN + half + 12, half, 200));
                    }
                    pager.y = top + h + 4;
                    if (b != null) b.recycle();
                    if (a != null) a.recycle();
                    pager.small("Before · " + stampOf(before));
                    pager.small("After · " + stampOf(after));
                }
            }
        }

        if ("detailed".equals(template)) {
            JSONArray sequences = project.optJSONArray("sequences");
            if (sequences != null) {
                for (int i = 0; i < sequences.length(); i++) {
                    JSONObject seq = sequences.optJSONObject(i);
                    if (seq == null) continue;
                    JSONArray seqIds = seq.optJSONArray("capture_ids");
                    if (seqIds == null || seqIds.length() == 0) continue;
                    pager.heading("Walkthrough: " + seq.optString("name"));
                    int n = 0;
                    for (int j = 0; j < seqIds.length(); j++) {
                        JSONObject c = byId.get(seqIds.optString(j));
                        if (c == null || !included.contains(c.optString("id"))) {
                            continue;
                        }
                        n++;
                        pager.para(n + ". " + c.optString("file_name")
                                + " — " + stampOf(c)
                                + (c.optString("note").isEmpty() ? ""
                                        : " · " + c.optString("note")));
                    }
                }
            }
        }

        pager.heading("Captures");
        if (captures.isEmpty()) {
            pager.para(all == null || all.length() == 0
                    ? "No captures yet." : "No captures match this report.");
        }
        int captureIndex = 0;
        // Smaller embeds on large reports: file size and the
        // in-memory page store grow with every capture.
        int embedDim = captures.size() > 150 ? 640
                : captures.size() > 50 ? 800 : 900;
        float embedH = captures.size() > 150 ? 240
                : captures.size() > 50 ? 280 : 320;
        for (JSONObject c : captures) {
            captureIndex++;
            if (captureIndex > MAX_CAPTURES_RENDERED) break;
            checkCancelled(cancel);
            if (progress != null
                    && (captureIndex % 10 == 1
                            || captureIndex == captures.size())) {
                progress.onProgress(captureIndex, captures.size(),
                        "Captures");
            }
            pager.small("Capture " + captureIndex + " of "
                    + Math.min(captures.size(),
                            MAX_CAPTURES_RENDERED)
                    + (c.optString("file_name").isEmpty() ? ""
                            : " · " + c.optString("file_name")));
            Bitmap bitmap = captureBitmap(context, projectId, c,
                    embedDim);
            if (bitmap != null) {
                pager.imageBlock(bitmap, embedH);
                bitmap.recycle();
            } else {
                pager.small("[image unavailable: "
                        + c.optString("file_name") + "]");
            }
            if (isVideo(c)) pager.small("Video capture (frame shown)");
            pager.text(stampOf(c), 11, false, branding.colourInt());
            if (!c.optString("note").isEmpty()) pager.para(c.optString("note"));
            if (options.optBoolean("include_comments", true)) {
                List<JSONObject> comments =
                        commentsByCapture.get(c.optString("id"));
                if (comments != null) {
                    for (JSONObject comment : comments) {
                        pager.small(comment.optString("author_name")
                                + " · " + dateOf(comment
                                        .optLong("created_at")));
                        pager.para(comment.optString("body"));
                    }
                }
            }
            String tags = ProjectStore.tagsCsv(c);
            if (!tags.isEmpty()) pager.small("Tags: " + tags);
            if (!"client".equals(template)
                    && options.optBoolean("include_transcripts", true)
                    && !c.optString("transcript").trim().isEmpty()) {
                pager.para("Transcript: " + c.optString("transcript").trim());
            }
            if ("detailed".equals(template)
                    && !c.optString("document_text").trim().isEmpty()) {
                pager.para("Document text: "
                        + c.optString("document_text").trim());
            }
            if (!"client".equals(template)) {
                JSONArray codes = c.optJSONArray("codes");
                if (codes != null) {
                    for (int i = 0; i < codes.length(); i++) {
                        JSONObject code = codes.optJSONObject(i);
                        if (code != null) {
                            pager.small("Code (" + code.optString("format")
                                    + "): " + code.optString("value"));
                        }
                    }
                }
                JSONArray measurements = c.optJSONArray("measurements");
                if (measurements != null) {
                    for (int i = 0; i < measurements.length(); i++) {
                        JSONObject m = measurements.optJSONObject(i);
                        if (m != null) {
                            pager.small("Measurement: "
                                    + (m.optString("label").isEmpty() ? ""
                                            : m.optString("label") + ": ")
                                    + Native.formatQty(Math.round(
                                            m.optDouble("value") * 1000))
                                    + " " + m.optString("unit"));
                        }
                    }
                }
            }
            if ("detailed".equals(template)
                    && !c.optString("sha256").isEmpty()) {
                pager.small("Original SHA-256 " + c.optString("sha256"));
            }
            pager.y += 10;
        }
        if (omittedCaptures > 0) {
            pager.para(omittedCaptures + " further matching "
                    + "capture(s) omitted from this PDF (large-"
                    + "project cap). Narrow the report by date or "
                    + "tag to include them.");
        }
        if (progress != null) {
            progress.onProgress(captures.size(), captures.size(),
                    "Finishing");
        }

        if (options.optBoolean("include_activity", true)
                && !"client".equals(template)) {
            JSONArray activity = project.optJSONArray("activity");
            if (activity != null && activity.length() > 0) {
                pager.heading("Activity");
                int shown = 0;
                for (int i = activity.length() - 1; i >= 0
                        && shown < 100; i--) {
                    JSONObject event = activity.optJSONObject(i);
                    if (event == null) continue;
                    shown++;
                    pager.small(dateOf(event.optLong("created_at"))
                            + " · " + event.optString("actor_name")
                            + " · " + event.optString("detail"));
                }
            }
        }

        if (options.optBoolean("include_signoff", true)) {
            JSONArray signoffs = project.optJSONArray("signoffs");
            if (signoffs != null) {
                for (int i = 0; i < signoffs.length(); i++) {
                    JSONObject signoff = signoffs.optJSONObject(i);
                    if (signoff != null) {
                        drawSignoff(context, projectId, pager, signoff);
                    }
                }
            }
        }

        File file = new File(ProjectStore.projectDir(context, projectId),
                "report.pdf");
        pager.writeTo(file);
        return file;
        } finally {
            pager.close();
        }
    }

    /** Mirrors the Rust core's satisfied rule for display. */
    private static boolean isSatisfied(JSONObject item) {
        boolean photoOk = !item.optBoolean("required_photo")
                || !item.optString("photo_capture_id").trim().isEmpty();
        if ("check".equals(item.optString("kind"))) {
            return item.optBoolean("done") && photoOk;
        }
        return !item.optString("value").trim().isEmpty() && photoOk;
    }

    private static void drawSignoff(Context context, String projectId,
                                    Pager pager, JSONObject signoff) {
        pager.heading("Sign-off");
        String sigFile = signoff.optString("signature_file");
        if (!sigFile.trim().isEmpty()) {
            Bitmap bitmap = PhotoFiles.decodeDownsampled(
                    ProjectStore.childFile(
                            ProjectStore.projectDir(context, projectId),
                            sigFile),
                    640);
            if (bitmap != null) {
                pager.imageBlock(bitmap, 120);
                bitmap.recycle();
            }
        }
        pager.para("Signed by " + signoff.optString("name") + " · "
                + dateOf(signoff.optLong("signed_at"))
                + (signoff.optString("context").trim().isEmpty() ? ""
                        : " · " + signoff.optString("context").trim()));
    }

    // ---------- invoice / estimate ----------

    static String invoiceFileStem(JSONObject invoice) {
        String number = invoice.optString("number").trim();
        String safe = number.replaceAll("[^A-Za-z0-9._-]", "-");
        if (safe.isEmpty()) safe = "document";
        // Short id suffix: two documents sharing a number must not
        // overwrite each other's PDF/HTML.
        String id = invoice.optString("id")
                .replaceAll("[^A-Za-z0-9]", "");
        String suffix = id.length() >= 6
                ? "-" + id.substring(0, 6) : "";
        return ("estimate".equals(invoice.optString("kind"))
                ? "estimate_" : "invoice_") + safe + suffix;
    }

    static File writeInvoicePdf(Context context, JSONObject project,
                                JSONObject invoice) throws Exception {
        return writeInvoicePdf(context, project, invoice, null);
    }

    static File writeInvoicePdf(Context context, JSONObject project,
                                JSONObject invoice,
                                java.util.concurrent.atomic.AtomicBoolean
                                        cancel) throws Exception {
        try {
            return writeInvoicePdfInner(context, project, invoice,
                    cancel);
        } catch (Exception e) {
            throw unwrap(e);
        }
    }

    private static File writeInvoicePdfInner(Context context,
            JSONObject project, JSONObject invoice,
            java.util.concurrent.atomic.AtomicBoolean cancel)
            throws Exception {
        if (project == null || invoice == null) {
            throw new Exception("Document not found — the PDF "
                    + "was not created.");
        }
        String projectId = project.optString("id");
        BrandingSettings branding = BrandingSettings.load(context);
        String title = ("estimate".equals(invoice.optString("kind"))
                ? "Estimate " : "Invoice ") + invoice.optString("number");
        JSONObject totals = new JSONObject(
                Native.invoiceTotalsJson(invoice.toString()));
        JSONArray errors = totals.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            StringBuilder message = new StringBuilder(
                    "This document cannot be generated yet:");
            for (int i = 0; i < errors.length(); i++) {
                message.append("\n• ").append(errors.optString(i));
            }
            throw new Exception(message.toString());
        }
        Pager pager = new Pager(context, branding, title, cancel);
        try {
        checkCancelled(cancel);
        // Whitespace/newlines or a long "symbol" from an imported
        // document would wreck the table's right-aligned money
        // columns; core validation caps it at 8 chars, mirror
        // that here so rendering is safe even if called direct.
        String currency = invoice.optString("currency", "£")
                .replaceAll("\\s+", "");
        if (currency.isEmpty()) currency = "£";
        if (currency.length() > 8) {
            currency = currency.substring(0, 8);
        }
        boolean estimate =
                "estimate".equals(invoice.optString("kind"));
        String status = invoice.optString("status", "draft")
                .trim().toLowerCase(java.util.Locale.US);

        pager.para("Project: " + project.optString("name")
                + " · Status: " + invoiceStatusLabel(status,
                        estimate));
        if (!invoice.optString("client").trim().isEmpty()) {
            pager.para("Client: " + invoice.optString("client").trim());
        }
        if (!project.optString("address").trim().isEmpty()) {
            pager.small(project.optString("address").trim());
        }
        String dueDate = invoice.optString("due_date").trim();
        pager.small("Issued: " + invoice.optString("issue_date")
                + (dueDate.isEmpty() ? ""
                        : " · " + (estimate ? "Valid until: "
                                : "Payment due: ") + dueDate
                                + overdueNote(status, estimate,
                                        dueDate)));
        pager.y += 8;

        // Table: description | qty | unit | amount (right aligned).
        float qtyX = MARGIN + 300;
        float unitX = MARGIN + 370;
        float amountRight = PAGE_W - MARGIN;
        Paint head = Pager.paint(11, true, Color.BLACK);
        pager.ensure(24);
        pager.canvas.drawText("Description", MARGIN, pager.y, head);
        drawRight(pager, "Qty", qtyX + 50, pager.y, head);
        drawRight(pager, "Unit price", unitX + 70, pager.y, head);
        drawRight(pager, "Amount", amountRight, pager.y, head);
        pager.y += 6;
        Paint rule = new Paint();
        rule.setColor(branding.colourInt());
        pager.canvas.drawRect(MARGIN, pager.y, amountRight, pager.y + 2, rule);
        pager.y += 18;

        JSONArray items = invoice.optJSONArray("items");
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                checkCancelled(cancel);
                long qty = item.optLong("qty_milli");
                long unit = item.optLong("unit_price_minor");
                // BigInteger: qty*unit overflows long on absurd
                // (or hostile imported) values.
                java.math.BigInteger product =
                        java.math.BigInteger.valueOf(qty)
                                .multiply(java.math.BigInteger
                                        .valueOf(unit));
                java.math.BigInteger rounded = product.signum() >= 0
                        ? product.add(java.math.BigInteger
                                .valueOf(500))
                        : product.subtract(java.math.BigInteger
                                .valueOf(500));
                java.math.BigInteger lineTotalBig = rounded.divide(
                        java.math.BigInteger.valueOf(1000));
                // Clamp, never truncate: longValue() on an
                // out-of-range value silently wraps to a small
                // or negative amount. (Core validation rejects
                // absurd lines before this, so this is a belt
                // to that braces for imported documents.)
                long lineTotal = lineTotalBig.compareTo(
                        java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0
                        ? Long.MAX_VALUE
                        : lineTotalBig.compareTo(java.math.BigInteger
                                .valueOf(Long.MIN_VALUE)) < 0
                        ? Long.MIN_VALUE : lineTotalBig.longValue();
                Paint p = Pager.paint(12, false, Color.rgb(0x22, 0x22, 0x22));
                String desc = item.optString("description").trim();
                if (desc.isEmpty()) desc = "(no description)";
                List<String> lines = wrap(p, desc, 290);
                float top = -1;
                for (String line : lines) {
                    int pageBefore = pager.pageNo;
                    pager.ensure(23);
                    if (pager.pageNo != pageBefore) {
                        // Repeat the table header on the new page.
                        pager.canvas.drawText("Description", MARGIN,
                                pager.y, head);
                        drawRight(pager, "Qty", qtyX + 50, pager.y,
                                head);
                        drawRight(pager, "Unit price", unitX + 70,
                                pager.y, head);
                        drawRight(pager, "Amount", amountRight,
                                pager.y, head);
                        pager.y += 6;
                        pager.canvas.drawRect(MARGIN, pager.y,
                                amountRight, pager.y + 2, rule);
                        pager.y += 18;
                        top = -1;
                    }
                    if (top < 0) top = pager.y;
                    pager.canvas.drawText(line, MARGIN, pager.y, p);
                    pager.y += 17;
                }
                if (top < 0) top = pager.y;
                drawRight(pager, Native.formatQty(qty), qtyX + 50, top, p);
                drawRight(pager, Native.formatMoney(unit, currency),
                        unitX + 70, top, p);
                drawRight(pager, Native.formatMoney(lineTotal, currency),
                        amountRight, top, p);
                pager.y += 6;
            }
        }

        pager.y += 4;
        totalLine(pager, "Subtotal",
                Native.formatMoney(totals.optLong("subtotal_minor"), currency),
                false);
        if (totals.optLong("discount_minor") != 0) {
            long discount = totals.optLong("discount_minor");
            totalLine(pager, "Discount",
                    (discount > 0 ? "-" : "")
                            + Native.formatMoney(discount, currency),
                    false);
        }
        if (invoice.optLong("tax_rate_bps") != 0) {
            long bps = invoice.optLong("tax_rate_bps");
            String percent = (bps / 100) + "."
                    + String.format("%02d", Math.abs(bps % 100));
            totalLine(pager, "Tax/VAT (" + percent + "%)",
                    Native.formatMoney(totals.optLong("tax_minor"), currency),
                    false);
        }
        totalLine(pager, "Total",
                Native.formatMoney(totals.optLong("total_minor"), currency), true);

        // The one number the reader came for, in words, with
        // what happens next — a bare totals table left clients
        // guessing whether anything was owed yet.
        pager.y += 6;
        pager.ensure(30);
        Paint duePaint = Pager.paint(14, true, Color.BLACK);
        String dueLine = amountDueLine(status, estimate,
                Native.formatMoney(totals.optLong("total_minor"),
                        currency), dueDate);
        pager.canvas.drawText(
                Pager.ellipsize(duePaint, dueLine, CONTENT_W),
                MARGIN, pager.y, duePaint);
        pager.y += 22;

        if (!invoice.optString("notes").trim().isEmpty()) {
            pager.heading("Notes");
            pager.para(invoice.optString("notes").trim());
        }
        if (!invoice.optString("bank_details").trim().isEmpty()) {
            pager.heading("Payment details");
            pager.para(invoice.optString("bank_details").trim());
        }

        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null && !invoice.optString("signoff_id").isEmpty()) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject signoff = signoffs.optJSONObject(i);
                if (signoff != null && invoice.optString("signoff_id")
                        .equals(signoff.optString("id"))) {
                    drawSignoff(context, projectId, pager, signoff);
                }
            }
        }

        File file = new File(ProjectStore.projectDir(context, projectId),
                invoiceFileStem(invoice) + ".pdf");
        pager.writeTo(file);
        return file;
        } finally {
            pager.close();
        }
    }

    /** Plain-English document status for the PDF. Estimates
     *  are "accepted", invoices are "paid" — say which. */
    static String invoiceStatusLabel(String status,
                                     boolean estimate) {
        String s = status == null ? ""
                : status.trim().toLowerCase(java.util.Locale.US);
        switch (s) {
            case "sent":
                return estimate ? "Sent — awaiting acceptance"
                        : "Sent — awaiting payment";
            case "paid": return "Paid";
            case "accepted": return "Accepted";
            default: return "Draft — not sent yet";
        }
    }

    /** " (overdue)" when a sent invoice's due date has passed.
     *  Drafts/paid/estimates are never called overdue. */
    private static String overdueNote(String status,
                                      boolean estimate,
                                      String dueDate) {
        if (estimate || !"sent".equals(status)) return "";
        try {
            java.time.LocalDate due =
                    java.time.LocalDate.parse(dueDate);
            return due.isBefore(java.time.LocalDate.now())
                    ? " (overdue)" : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** The amount-due sentence under the totals table. */
    private static String amountDueLine(String status,
            boolean estimate, String total, String dueDate) {
        if (estimate) {
            return "Estimated total: " + total
                    + (dueDate.isEmpty() ? ""
                            : " · valid until " + dueDate);
        }
        switch (status) {
            case "paid":
                return "Total: " + total + " — paid in full. "
                        + "Thank you.";
            case "sent":
                return "Amount due: " + total
                        + (dueDate.isEmpty() ? ""
                                : " by " + dueDate)
                        + overdueNote(status, false, dueDate)
                        + ".";
            case "accepted":
                return "Amount due: " + total
                        + (dueDate.isEmpty() ? ""
                                : " by " + dueDate) + ".";
            default:
                return "Draft total: " + total
                        + " — not sent yet, nothing to pay.";
        }
    }

    private static List<String> wrap(Paint p, String s, float maxW) {
        List<String> lines = new ArrayList<>();
        String rest = s == null ? "" : s.trim();
        if (rest.isEmpty()) {
            lines.add("");
            return lines;
        }
        while (!rest.isEmpty()) {
            int count = p.breakText(rest, true, maxW, null);
            if (count <= 0) count = 1;
            if (count < rest.length()) {
                int space = rest.lastIndexOf(' ', count);
                if (space > count / 2) count = space;
            }
            lines.add(rest.substring(0, count).trim());
            rest = rest.substring(count).trim();
        }
        return lines;
    }

    private static void drawRight(Pager pager, String s, float right,
                                  float y, Paint p) {
        pager.canvas.drawText(s, right - p.measureText(s), y, p);
    }

    private static void totalLine(Pager pager, String label, String amount,
                                  boolean bold) {
        pager.ensure(22);
        Paint p = Pager.paint(bold ? 14 : 12, bold, Color.BLACK);
        drawRight(pager, label, PAGE_W - MARGIN - 130, pager.y, p);
        drawRight(pager, amount, PAGE_W - MARGIN, pager.y, p);
        pager.y += bold ? 24 : 19;
    }
}
