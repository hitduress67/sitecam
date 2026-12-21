package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Client updates and share links (0.5.0), the own-server equivalent
 * of cloud share links: the file is uploaded to the user's server
 * and the link is simply its URL there, shared through the Android
 * share sheet. Whether the link opens for the recipient depends
 * entirely on how the user has configured their server (public
 * folder, share link, login) — SiteCam cannot make a private
 * server public, and every share flow says so.
 */
final class ShareManager {
    private ShareManager() {}

    static final String HONESTY =
            "This link points at your own server. It will only open "
                    + "for the recipient if your server lets them in "
                    + "(public/shared folder or their own login) — "
                    + "SiteCam has no cloud to host it for you. "
                    + "The link does not expire and SiteCam cannot "
                    + "revoke it: anyone who has it can keep opening "
                    + "it while your server allows. To cut access, "
                    + "remove or rename the file/folder on your "
                    + "server, or change its sharing there — "
                    + "sharing the same file again reuses the same "
                    + "link.";

    private static ServerSettings requireServer(Context context)
            throws Exception {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            throw new Exception("Configure your server first "
                    + "(Server settings) — share links point at it.");
        }
        return settings;
    }

    private static String url(ServerSettings settings, String key) {
        // Virtual-host S3 endpoints already name the bucket in
        // the host; Native.serverFileUrl is path-style and would
        // add it again, producing a dead link.
        if (settings.s3VirtualHost()) {
            String base = settings.endpoint;
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            return base + "/" + encodePath(key);
        }
        return Native.serverFileUrl(settings.type, settings.endpoint,
                settings.bucket, key);
    }

    /**
     * Generate the client-update page (client report template with
     * comments, branded), upload it and the capture files it
     * references to <Project>/ on the server, and return its URL.
     * Image references are rewritten to the date folders the
     * captures already upload into, so the page renders in place.
     */
    static String clientUpdateLink(Context context, String projectId)
            throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        String projectName = project.optString("name");
        JSONObject options = new JSONObject();
        options.put("template", "client");
        // Client-facing: no voice notes or transcripts
        // (include_transcripts gates both in the core).
        options.put("include_transcripts", false);
        options.put("branding",
                BrandingSettings.load(context).toJson(context, true));
        // GPS disclosure control: with share GPS off, hand the
        // renderer a copy with coordinates removed so captions
        // show date/time only. The stored project is untouched.
        // Honest limit: a stamped photo may still show coordinates
        // burned into the image; that is the stamp-format choice,
        // and the activity log records which mode was shared.
        JSONObject renderProject = project;
        if (!settings.shareGps()) {
            renderProject = new JSONObject(project.toString());
            JSONArray caps = renderProject.optJSONArray("captures");
            if (caps != null) {
                for (int i = 0; i < caps.length(); i++) {
                    JSONObject c = caps.optJSONObject(i);
                    if (c != null) {
                        c.put("latitude", JSONObject.NULL);
                        c.put("longitude", JSONObject.NULL);
                    }
                }
            }
        }
        String html = Native.reportHtmlOptions(
                renderProject.toString(), options.toString());
        requireHtml(html, "client update");
        // Upload ONLY the files the page actually references
        // (display file per capture + signoff signatures).
        // Uploading every variant — originals, voice notes — put
        // unreferenced private files in a folder the user may
        // have made public for the client.
        File dir = ProjectStore.projectDir(context, projectId);
        // Collect and check every referenced file BEFORE uploading
        // any of them: the old flow uploaded as it went and then
        // reported "not uploaded" when a later file was missing,
        // having already put the earlier ones in a folder the
        // user may have made public for the client.
        java.util.List<String[]> toUpload =
                new java.util.ArrayList<>(); // {key, localName}
        int missingFiles = 0;
        java.util.Map<String, String> uploaded =
                new java.util.HashMap<>();
        // src value (raw and percent-encoded forms) -> rewritten
        // src, applied in ONE pass over the page below. Replacing
        // per capture rescanned the whole HTML per capture —
        // O(captures x page) — and isDoneCurrent per capture
        // re-parsed the whole upload queue per capture.
        java.util.Map<String, String> rewrites =
                new java.util.HashMap<>();
        java.util.Set<String> verifiedDone =
                UploadQueue.verifiedDoneFiles(context, projectId, dir);
        JSONArray captures = project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                String displayName = displayName(c);
                if (displayName.isEmpty()
                        || uploaded.containsKey(displayName)) {
                    continue;
                }
                String key = Native.uploadKey(projectName,
                        c.optLong("taken_at"), displayName);
                String relative = key.substring(
                        key.indexOf('/') + 1);
                String encodedRelative = encodePath(relative);
                rewrites.put(encodePath(displayName), encodedRelative);
                rewrites.put(displayName, encodedRelative);
                uploaded.put(displayName, relative);
                File local = ProjectStore.childFile(dir, displayName);
                if (!local.isFile()) {
                    missingFiles++;
                } else if (!verifiedDone.contains(displayName)) {
                    toUpload.add(new String[]{key, displayName});
                }
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject s = signoffs.optJSONObject(i);
                if (s == null) continue;
                String name = baseName(s.optString("signature_file"));
                if (name.isEmpty() || uploaded.containsKey(name)) {
                    continue;
                }
                String key = Native.uploadKey(projectName,
                        s.optLong("signed_at"), name);
                String encodedRelative = encodePath(
                        key.substring(key.indexOf('/') + 1));
                rewrites.put(encodePath(name), encodedRelative);
                rewrites.put(name, encodedRelative);
                uploaded.put(name, key);
                File local = ProjectStore.childFile(dir, name);
                if (!local.isFile()) {
                    missingFiles++;
                } else {
                    toUpload.add(new String[]{key, name});
                }
            }
        }
        if (missingFiles > 0) {
            throw new Exception(missingFiles + " file(s) this page "
                    + "references are not on this phone, so the "
                    + "client update was not uploaded. Sync or "
                    + "restore the project first.");
        }
        for (String[] upload : toUpload) {
            try {
                Uploader.putKey(settings, upload[0],
                        ProjectStore.childFile(dir, upload[1]));
            } catch (Exception e) {
                throw new Exception("Uploading " + upload[1]
                        + " for the client page failed: "
                        + Uploader.friendly(e)
                        + " The page was not shared; files already "
                        + "uploaded stay on your server. Fix the "
                        + "problem and share again.");
            }
        }
        html = polishClientPage(rewriteSrcs(html, rewrites));
        File page = new File(dir, "client-update.html");
        ProjectStore.writeText(page, html);
        String key = SyncEngine.projectSegment(projectName)
                + "/client-update.html";
        try {
            Uploader.putKey(settings, key, page);
        } catch (Exception e) {
            throw new Exception("Uploading the client page failed: "
                    + Uploader.friendly(e)
                    + " Nothing was shared yet — fix the problem "
                    + "and share again.");
        }
        ActivityLog.log(context, projectId, "share",
                "Client update page uploaded to your server"
                        + (settings.shareGps()
                                ? " (GPS coordinates included)"
                                : " (GPS coordinates left out of "
                                        + "captions)"), "");
        return url(settings, key);
    }

    /**
     * Client-page polish applied to the generated HTML only:
     * keep the page out of search indexes, do not leak its URL
     * as a referrer, lazy-load photos, and do not make the
     * client's phone fetch metadata for every (possibly huge)
     * video before they tap play. A footer states the
     * no-expiry reality on the page itself.
     */
    private static String polishClientPage(String html) {
        String out = html.replaceFirst("(?i)<head>",
                "<head><meta name=\"robots\" "
                        + "content=\"noindex,nofollow\">"
                        + "<meta name=\"referrer\" "
                        + "content=\"no-referrer\">");
        out = out.replace("<img src=",
                "<img loading=\"lazy\" decoding=\"async\" src=");
        out = out.replace("preload=\"metadata\"",
                "preload=\"none\" playsinline");
        String footer = "<p class=\"meta\">Shared from the "
                + "owner's own server via SiteCam. This link does "
                + "not expire automatically — ask the sender if "
                + "you need it taken down.</p>";
        int bodyEnd = out.lastIndexOf("</body>");
        if (bodyEnd >= 0) {
            out = out.substring(0, bodyEnd) + footer
                    + out.substring(bodyEnd);
        }
        return out;
    }

    /** Basename of a stored name, matching the Rust report refs. */
    private static String baseName(String name) {
        String base = ProjectStore.childFile(new File("."), name)
                .getName();
        return "__invalid__".equals(base) ? "" : base;
    }

    /** Display-file choice mirroring the Rust core. */
    private static String displayName(JSONObject capture) {
        for (String field : new String[]{"markup_file", "scan_file",
                "stamped_file"}) {
            String name = capture.optString(field);
            if (!name.trim().isEmpty()) return baseName(name);
        }
        if (!capture.optBoolean("original_removed")
                && !capture.optString("file_name").trim().isEmpty()) {
            return baseName(capture.optString("file_name"));
        }
        return baseName(capture.optString("thumbnail_file"));
    }

    /**
     * Rewrite every src="name" to its date-folder path in one
     * pass. Rust percent-encodes src values, so the map carries
     * both the encoded and raw forms of each name; replacement
     * paths are encoded segment by segment. Unknown srcs (logo
     * data URI, external links) pass through untouched.
     */
    private static String rewriteSrcs(
            String html, java.util.Map<String, String> rewrites) {
        if (rewrites.isEmpty()) return html;
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("src=\"([^\"]*)\"").matcher(html);
        StringBuffer out = new StringBuffer(html.length());
        while (matcher.find()) {
            String replacement = rewrites.get(matcher.group(1));
            matcher.appendReplacement(out,
                    java.util.regex.Matcher.quoteReplacement(
                            replacement == null ? matcher.group(0)
                                    : "src=\"" + replacement + "\""));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String encodePath(String path) {
        StringBuilder out = new StringBuilder();
        for (String segment : path.split("/", -1)) {
            if (out.length() > 0) out.append('/');
            for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xff;
                boolean unreserved = (c >= 'A' && c <= 'Z')
                        || (c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9')
                        || c == '-' || c == '.' || c == '_'
                        || c == '~';
                if (unreserved) {
                    out.append((char) c);
                } else {
                    out.append(String.format("%%%02X", c));
                }
            }
        }
        return out.toString();
    }

    /** Rust returns an HTML comment on failure, not a page. */
    static void requireHtml(String html, String what) throws Exception {
        if (html == null || html.startsWith("<!-- SiteCam:")) {
            throw new Exception("Could not generate the " + what
                    + ": " + (html == null ? "no output"
                            : html.replace("<!--", "")
                                    .replace("-->", "").trim()));
        }
    }

    /** Upload one capture's display file (if needed) and link to it. */
    static String captureLink(Context context, String projectId,
                              JSONObject capture) throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File display = ProjectStore.displayFile(context, projectId, capture);
        if (!display.exists()) {
            throw new Exception("That capture file is not on this phone "
                    + "(original deleted after upload?). Sync the "
                    + "project to fetch it back first.");
        }
        String key = Native.uploadKey(project.optString("name"),
                capture.optLong("taken_at"), display.getName());
        // Queue history alone does not prove the file is still
        // on the server (deleted there, bucket wiped): HEAD it
        // when the queue says done, re-upload on a definite 404.
        // An inconclusive HEAD (server refuses HEAD) keeps the
        // old behaviour rather than blocking the share.
        if (!UploadQueue.isDoneCurrent(context, projectId,
                        display.getName(), display)
                || Boolean.FALSE.equals(
                        Uploader.existsKey(settings, key))) {
            try {
                Uploader.putKey(settings, key, display);
            } catch (Exception e) {
                throw new Exception("Uploading " + display.getName()
                        + " for sharing failed: "
                        + Uploader.friendly(e)
                        + " No link was shared — fix the problem "
                        + "and try again.");
            }
        }
        ActivityLog.log(context, projectId, "share",
                "Shared a link to " + display.getName(),
                capture.optString("id"));
        return url(settings, key);
    }

    /** Upload a generated report/invoice file and link to it. */
    static String reportLink(Context context, String projectId,
                             String fileName) throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File file = ProjectStore.childFile(
                ProjectStore.projectDir(context, projectId), fileName);
        // Reports/invoices only: this path must never become a
        // way to publish project.json or a capture sidecar into
        // a client-facing folder.
        String lower = file.getName().toLowerCase(
                java.util.Locale.US);
        if (!lower.endsWith(".html") && !lower.endsWith(".pdf")) {
            throw new Exception("Only report/invoice documents "
                    + "can be shared this way.");
        }
        if (!file.isFile()) {
            throw new Exception("Generate the report first.");
        }
        String key = SyncEngine.projectSegment(project.optString("name"))
                + "/" + file.getName();
        try {
            Uploader.putKey(settings, key, file);
        } catch (Exception e) {
            throw new Exception("Uploading " + file.getName()
                    + " for sharing failed: " + Uploader.friendly(e)
                    + " No link was shared — fix the problem and "
                    + "try again.");
        }
        ActivityLog.log(context, projectId, "share",
                "Shared a link to " + file.getName(), "");
        return url(settings, key);
    }

    /** Link to the project folder on the server. */
    static String projectLink(Context context, String projectId)
            throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        String segment = SyncEngine.projectSegment(
                project.optString("name"));
        // Do not hand out a link to a folder that is not on the
        // server yet (never uploaded/synced): the recipient gets
        // a 404 and the sender hears about it from the client.
        // HTTPS-PUT endpoints cannot be listed, and an
        // inconclusive check (server refuses listing) still
        // returns the link rather than blocking the share.
        if (!ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            boolean missing = false;
            try {
                JSONArray entries = Uploader.list(settings,
                        segment + "/", true);
                // Any entry counts, including date subfolders:
                // auto-upload puts captures in <Project>/<date>/,
                // so the root may hold only folders.
                missing = entries.length() == 0
                        && ServerSettings.TYPE_S3.equals(settings.type);
            } catch (Uploader.HttpException e) {
                missing = e.code == 404;
            } catch (Exception e) {
                // Offline / listing refused: inconclusive, share
                // the link rather than block on the check itself.
            }
            if (missing) {
                throw new Exception("Nothing for this project is "
                        + "on your server yet, so a folder link "
                        + "would not open. Upload or sync the "
                        + "project first, then share.");
            }
        }
        return url(settings, segment + "/");
    }

    /** Share-sheet intent carrying title + link for the recipient. */
    static Intent shareIntent(String title, String link) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, title);
        send.putExtra(Intent.EXTRA_TITLE, title);
        // The recipient gets the title and link only. HONESTY is
        // for the sender (shown in the dialog before sharing);
        // sending the server-configuration lecture to the client
        // was confusing and disclosed how the sender hosts files.
        send.putExtra(Intent.EXTRA_TEXT, title + "\n" + link);
        // Some targets read the shared text from ClipData when
        // EXTRA_TEXT is present but empty-looking; provide both.
        send.setClipData(android.content.ClipData.newPlainText(
                title, title + "\n" + link));
        return Intent.createChooser(send, title);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
