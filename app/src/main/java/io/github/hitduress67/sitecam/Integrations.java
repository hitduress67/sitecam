package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.CalendarContract;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Iterator;

/**
 * Integrations without a marketplace: open export formats shared
 * through the Android share sheet (captures CSV, project JSON,
 * deadline .ics), a calendar intent for the project deadline,
 * and a webhook POST to a URL on the user's own server when an
 * upload completes or a report is generated.
 *
 * The Rust core builds every export document and the exact
 * webhook request (URL validation, JSON body, HMAC signature);
 * this class only stores the webhook settings, performs the
 * POST, and hands files/intents to Android. The webhook secret
 * is encrypted with the same AndroidKeyStore key as the server
 * secret and is never sent — it only signs the body. The webhook
 * URL is never logged (it may carry a token in its query).
 */
final class Integrations {
    private static final String PREFS = "integrations";
    private static final String KEY_URL = "webhook_url";
    private static final String KEY_SECRET_ENC = "webhook_secret_enc";

    static final String EVENT_UPLOAD_COMPLETE = "upload_complete";
    static final String EVENT_REPORT_GENERATED = "report_generated";
    static final String EVENT_TEST = "test";

    private Integrations() {}

    // ---------- webhook settings ----------

    static String webhookUrl(Context context) {
        return prefs(context).getString(KEY_URL, "").trim();
    }

    static boolean webhookConfigured(Context context) {
        return !webhookUrl(context).isEmpty();
    }

    /** True when a signing secret is stored (never its value). */
    static boolean webhookSecretSet(Context context) {
        return !prefs(context).getString(KEY_SECRET_ENC, "").isEmpty();
    }

    private static String webhookSecret(Context context) {
        return ServerSettings.decrypt(
                prefs(context).getString(KEY_SECRET_ENC, ""));
    }

    /**
     * Save webhook settings. An empty URL turns the webhook off
     * (and clears the secret). A null secret keeps the stored
     * one; an empty secret clears it. Returns an error message,
     * or null on success.
     */
    static String saveWebhook(Context context, String url, String secret) {
        String cleanUrl = url == null ? "" : url.trim();
        SharedPreferences.Editor editor = prefs(context).edit();
        if (cleanUrl.isEmpty()) {
            editor.putString(KEY_URL, "").putString(KEY_SECRET_ENC, "");
            return editor.commit() ? null : "Could not save webhook settings.";
        }
        String problem = Native.webhookUrlError(cleanUrl);
        if (!problem.isEmpty()) return problem;
        editor.putString(KEY_URL, cleanUrl);
        if (secret != null) {
            if (secret.isEmpty()) {
                editor.putString(KEY_SECRET_ENC, "");
            } else {
                String encrypted = ServerSettings.encrypt(secret);
                if (encrypted.isEmpty()) {
                    return "Could not encrypt the webhook secret; "
                            + "settings were not saved.";
                }
                editor.putString(KEY_SECRET_ENC, encrypted);
            }
        }
        return editor.commit() ? null : "Could not save webhook settings.";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------- webhook delivery ----------

    /**
     * Fire-and-forget webhook notification. No-op when no webhook
     * is configured; failures are logged without the URL and
     * never block or fail the upload/report that triggered them.
     * Delivery is best-effort single-shot: the deterministic
     * X-SiteCam-Delivery header lets a receiver de-duplicate if
     * the same event is ever sent twice.
     */
    static void fireWebhook(Context context, String event,
                            String projectId, String projectName,
                            String detail, String fileName) {
        Context app = context.getApplicationContext();
        if (!webhookConfigured(app)) return;
        new Thread(() -> {
            String result = deliver(app, event, projectId, projectName,
                    detail, fileName);
            if (result != null) {
                android.util.Log.w("SiteCam",
                        "webhook " + event + " failed: " + result);
            }
        }).start();
    }

    /**
     * Synchronous variant for callers already on a background
     * thread whose lifetime matters (the upload foreground
     * service stops when its drain returns, which could kill a
     * spawned webhook thread mid-POST).
     */
    static void fireWebhookBlocking(Context context, String event,
                                    String projectId, String projectName,
                                    String detail, String fileName) {
        Context app = context.getApplicationContext();
        if (!webhookConfigured(app)) return;
        String result = deliver(app, event, projectId, projectName,
                detail, fileName);
        if (result != null) {
            android.util.Log.w("SiteCam",
                    "webhook " + event + " failed: " + result);
        }
    }

    /** Send a test webhook now; returns null or an error message. */
    static String sendTestWebhook(Context context) {
        if (!webhookConfigured(context)) {
            return "No webhook URL is saved yet.";
        }
        return deliver(context, EVENT_TEST, "", "",
                "SiteCam test webhook — if you can read this, "
                        + "your endpoint works.", "");
    }

    /** POST the core-built request. Null on 2xx, else the problem. */
    private static String deliver(Context context, String event,
                                  String projectId, String projectName,
                                  String detail, String fileName) {
        HttpURLConnection conn = null;
        try {
            String requestJson = Native.webhookRequestJson(
                    webhookUrl(context), event,
                    projectId == null ? "" : projectId,
                    projectName == null ? "" : projectName,
                    detail == null ? "" : detail,
                    fileName == null ? "" : fileName,
                    System.currentTimeMillis() / 1000,
                    webhookSecret(context));
            JSONObject request = new JSONObject(requestJson);
            if (!request.optBoolean("ok")) {
                return request.optString("error", "bad webhook request");
            }
            conn = (HttpURLConnection) new URL(
                    request.optString("url")).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            // A redirect would re-POST the body (and signature) to
            // a different host than the user configured.
            conn.setInstanceFollowRedirects(false);
            JSONObject headers = request.optJSONObject("headers");
            if (headers != null) {
                Iterator<String> names = headers.keys();
                while (names.hasNext()) {
                    String name = names.next();
                    conn.setRequestProperty(name, headers.optString(name));
                }
            }
            byte[] body = request.optString("body")
                    .getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(body.length);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) return null;
            return "your server answered HTTP " + code;
        } catch (Exception e) {
            // Message only: exception text can embed the URL.
            return e.getClass().getSimpleName()
                    + " (check the URL and that your server is reachable)";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------- export sharing ----------

    /**
     * Write an export document into the project folder and share
     * it as a file attachment. The summary text rides along as
     * the message body so mail/chat recipients see the digest
     * even without opening the file.
     */
    private static void shareExportFile(Activity activity, String projectId,
                                        String fileName, String mimeType,
                                        String content, String subject,
                                        String message) {
        if (content == null || content.isEmpty()) {
            Toast.makeText(activity,
                    "Could not generate that export.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        try {
            File file = ProjectStore.childFile(
                    ProjectStore.projectDir(activity, projectId), fileName);
            ProjectStore.writeText(file, content);
            Uri uri = ProofProvider.uriFor(projectId, file.getName());
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mimeType);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, subject);
            if (message != null && !message.isEmpty()) {
                send.putExtra(Intent.EXTRA_TEXT, message);
            }
            // ClipData + grant flag together: some share targets
            // only honour the grant when the URI is in ClipData.
            send.setClipData(ClipData.newRawUri(subject, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            AppLock.beginExternalActivity();
            activity.startActivity(Intent.createChooser(send, subject));
        } catch (Exception e) {
            Toast.makeText(activity,
                    "No app found to share with, or the export "
                            + "could not be written: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private static String safeStem(String name) {
        String stem = name == null ? "project"
                : name.replaceAll("[^A-Za-z0-9._-]", "-");
        return stem.isEmpty() ? "project" : stem;
    }

    /** Share the project's captures as CSV (spreadsheet import). */
    static void shareCapturesCsv(Activity activity, String projectId) {
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Project not found.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String name = project.optString("name");
        shareExportFile(activity, projectId,
                safeStem(name) + "-captures.csv", "text/csv",
                Native.capturesCsv(project.toString()),
                name + " — captures (CSV)",
                summaryText(activity, project));
        ActivityLog.log(activity, projectId, "share",
                "Shared captures CSV export", "");
    }

    /** Share the structured JSON export of the whole project. */
    static void shareProjectJson(Activity activity, String projectId) {
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Project not found.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String name = project.optString("name");
        shareExportFile(activity, projectId,
                safeStem(name) + "-export.json", "application/json",
                Native.exportJson(project.toString(),
                        System.currentTimeMillis() / 1000),
                name + " — SiteCam JSON export",
                summaryText(activity, project));
        ActivityLog.log(activity, projectId, "share",
                "Shared project JSON export", "");
    }

    /** Share the deadline as an .ics calendar file. */
    static void shareDeadlineIcs(Activity activity, String projectId) {
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Project not found.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String ics = Native.deadlineIcs(project.toString(),
                System.currentTimeMillis() / 1000);
        if (ics.isEmpty()) {
            Toast.makeText(activity,
                    "Set a project due date first (Edit project).",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String name = project.optString("name");
        shareExportFile(activity, projectId,
                safeStem(name) + "-deadline.ics", "text/calendar",
                ics, name + " — deadline",
                "SiteCam deadline for " + name + ": "
                        + project.optString("due_date"));
    }

    /** Generated summary text for a project ("" if unavailable). */
    static String summaryText(Context context, JSONObject project) {
        try {
            JSONObject summary = new JSONObject(Native.projectSummaryJson(
                    project.toString(),
                    System.currentTimeMillis() / 1000));
            return summary.optString("text");
        } catch (Exception e) {
            return "";
        }
    }

    /** Share the generated summary as plain text. */
    static void shareSummaryText(Activity activity, String projectId) {
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Project not found.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String text = summaryText(activity, project);
        if (text.isEmpty()) {
            Toast.makeText(activity, "Could not generate the summary.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT,
                project.optString("name") + " — SiteCam summary");
        send.putExtra(Intent.EXTRA_TEXT, text);
        AppLock.beginExternalActivity();
        try {
            activity.startActivity(Intent.createChooser(
                    send, "Share project summary"));
        } catch (Exception e) {
            Toast.makeText(activity, "No app found to share with.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Strict YYYY-MM-DD with a real calendar day (due dates). */
    static boolean validDueDate(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        if (!trimmed.matches("\\d{4}-\\d{2}-\\d{2}")) return false;
        try {
            LocalDate.parse(trimmed);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---------- calendar intent ----------

    /**
     * Open the user's calendar app with an all-day deadline event
     * prefilled. SiteCam asks for no calendar permission and
     * writes nothing itself — the user confirms in their app.
     */
    static void addDeadlineToCalendar(Activity activity, String projectId) {
        JSONObject project = ProjectStore.load(activity, projectId);
        if (project == null) {
            Toast.makeText(activity, "Project not found.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String due = project.optString("due_date").trim();
        LocalDate date;
        try {
            date = LocalDate.parse(due);
        } catch (Exception e) {
            Toast.makeText(activity,
                    "Set a project due date first (Edit project).",
                    Toast.LENGTH_LONG).show();
            return;
        }
        ZoneId zone = ZoneId.systemDefault();
        long begin = date.atStartOfDay(zone).toInstant().toEpochMilli();
        long end = date.plusDays(1).atStartOfDay(zone)
                .toInstant().toEpochMilli();
        StringBuilder description = new StringBuilder(
                "SiteCam project deadline.");
        if (!project.optString("client").trim().isEmpty()) {
            description.append(" Client: ")
                    .append(project.optString("client").trim()).append('.');
        }
        Intent intent = new Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
                .putExtra(CalendarContract.Events.TITLE,
                        "SiteCam deadline: " + project.optString("name"))
                .putExtra(CalendarContract.Events.DESCRIPTION,
                        description.toString())
                .putExtra(CalendarContract.Events.EVENT_LOCATION,
                        project.optString("address"));
        AppLock.beginExternalActivity();
        try {
            activity.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(activity,
                    "No calendar app found. Share the deadline "
                            + "as an .ics file instead.",
                    Toast.LENGTH_LONG).show();
        }
    }
}
