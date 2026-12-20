package io.github.hitduress67.sitecam;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Persistent upload queue: one JSON file in the app files directory,
 * one entry per file (original, stamped copy, sidecar). Entries
 * survive process death; an entry left "uploading" by a dead process
 * is reset to "pending" on load. Failures retry with exponential
 * backoff (30s doubling, capped at 30 minutes) whenever the queue is
 * processed — after a capture, on app start, or manually. Since
 * 0.5.0 draining runs in a foreground service (dataSync type, with
 * a notification) so uploads survive leaving the app; if the
 * service cannot start, draining falls back to an in-process
 * thread. The queue itself is never lost either way.
 */
final class UploadQueue {
    static final String PENDING = "pending";
    static final String UPLOADING = "uploading";
    static final String DONE = "done";
    static final String FAILED = "failed";

    private static final Object LOCK = new Object();
    private static boolean workerRunning;
    private static Runnable changeListener;

    private UploadQueue() {}

    /** Called (on a worker thread) after any entry changes state. */
    static void setChangeListener(Runnable listener) {
        changeListener = listener;
    }

    private static File queueFile(Context context) {
        return new File(context.getFilesDir(), "upload_queue.json");
    }

    private static JSONArray load(Context context) {
        try {
            File f = queueFile(context);
            if (!f.exists()) return new JSONArray();
            JSONArray entries = ProjectStore.readJsonArray(f);
            if (entries == null) return new JSONArray();
            boolean reset = false;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && UPLOADING.equals(e.optString("state"))) {
                    e.put("state", PENDING);
                    reset = true;
                }
            }
            if (reset) save(context, entries);
            return entries;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void save(Context context, JSONArray entries) {
        try {
            ProjectStore.writeText(queueFile(context), entries.toString(2));
        } catch (Exception ignored) {
            // Queue will be rebuilt from captures on manual upload.
        }
    }

    /**
     * Queue every file of a capture that is not already queued/done:
     * original, stamped/markup/scan copies, voice note and sidecar.
     * Mutable files (sidecar, markup, scan, voice) that were already
     * uploaded are reset to pending so the new version reaches the
     * server; the immutable original/stamped copy are not re-sent.
     */
    static void enqueueCapture(Context context, String projectId, JSONObject capture) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            List<String> files = new ArrayList<>();
            files.add(capture.optString("file_name"));
            for (String key : new String[]{"stamped_file", "markup_file",
                    "scan_file", "voice_file"}) {
                String name = capture.optString(key);
                if (!name.trim().isEmpty()) files.add(name);
            }
            files.add(capture.optString("file_name") + ".json");
            for (String fileName : files) {
                JSONObject existing = find(entries, projectId, fileName);
                if (existing != null) {
                    boolean mutable = fileName.endsWith(".json")
                            || fileName.contains("_markup.")
                            || fileName.contains("_scan.")
                            || fileName.contains("_voice.");
                    if (mutable && DONE.equals(existing.optString("state"))) {
                        try {
                            existing.put("state", PENDING);
                            existing.put("attempts", 0);
                            existing.put("next_retry_at", 0);
                        } catch (Exception ignored) {
                        }
                    }
                    continue;
                }
                try {
                    JSONObject e = new JSONObject();
                    e.put("id", UUID.randomUUID().toString());
                    e.put("project_id", projectId);
                    e.put("capture_id", capture.optString("id"));
                    e.put("file_name", fileName);
                    e.put("taken_at", capture.optLong("taken_at"));
                    e.put("state", PENDING);
                    e.put("attempts", 0);
                    e.put("next_retry_at", 0);
                    e.put("last_error", "");
                    entries.put(e);
                } catch (Exception ignored) {
                }
            }
            save(context, entries);
        }
        notifyChanged();
    }

    /**
     * Queue one project file (report PDF/HTML, invoice, signature) for
     * upload to the user's server. Re-queueing resets a done entry to
     * pending so regenerated documents are sent again.
     */
    static void enqueueFile(Context context, String projectId, String fileName) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            JSONObject existing = find(entries, projectId, fileName);
            try {
                if (existing != null) {
                    existing.put("state", PENDING);
                    existing.put("attempts", 0);
                    existing.put("next_retry_at", 0);
                    existing.put("taken_at", System.currentTimeMillis() / 1000);
                } else {
                    JSONObject e = new JSONObject();
                    e.put("id", UUID.randomUUID().toString());
                    e.put("project_id", projectId);
                    e.put("capture_id", "");
                    e.put("file_name", fileName);
                    e.put("taken_at", System.currentTimeMillis() / 1000);
                    e.put("state", PENDING);
                    e.put("attempts", 0);
                    e.put("next_retry_at", 0);
                    e.put("last_error", "");
                    entries.put(e);
                }
            } catch (Exception ignored) {
            }
            save(context, entries);
        }
        notifyChanged();
    }

    private static JSONObject find(JSONArray entries, String projectId, String fileName) {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e != null && projectId.equals(e.optString("project_id"))
                    && fileName.equals(e.optString("file_name"))) {
                return e;
            }
        }
        return null;
    }

    /** Aggregate state per capture id, for the grid captions. */
    static Map<String, String> stateByCapture(Context context) {
        Map<String, String> out = new HashMap<>();
        JSONArray entries;
        synchronized (LOCK) {
            entries = load(context);
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            String captureId = e.optString("capture_id");
            String state = e.optString("state");
            String current = out.get(captureId);
            out.put(captureId, worse(current, state));
        }
        return out;
    }

    /** uploading > failed > pending > done (most attention-worthy wins). */
    private static String worse(String a, String b) {
        if (a == null) return b;
        if (UPLOADING.equals(a) || UPLOADING.equals(b)) return UPLOADING;
        if (FAILED.equals(a) || FAILED.equals(b)) return FAILED;
        if (PENDING.equals(a) || PENDING.equals(b)) return PENDING;
        return DONE;
    }

    static int[] counts(Context context, String projectId) {
        int[] counts = new int[4]; // pending, uploading, done, failed
        JSONArray entries;
        synchronized (LOCK) {
            entries = load(context);
        }
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            if (projectId != null && !projectId.equals(e.optString("project_id"))) continue;
            switch (e.optString("state")) {
                case UPLOADING: counts[1]++; break;
                case DONE: counts[2]++; break;
                case FAILED: counts[3]++; break;
                default: counts[0]++; break;
            }
        }
        return counts;
    }

    /** Make every failed entry due again (manual retry). */
    static void retryFailed(Context context, String projectId) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null || !FAILED.equals(e.optString("state"))) continue;
                if (projectId != null && !projectId.equals(e.optString("project_id"))) {
                    continue;
                }
                try {
                    e.put("state", PENDING);
                    e.put("attempts", 0);
                    e.put("next_retry_at", 0);
                } catch (Exception ignored) {
                }
            }
            save(context, entries);
        }
        notifyChanged();
    }

    /** True when this exact file's upload is confirmed done. */
    static boolean isDone(Context context, String projectId, String fileName) {
        synchronized (LOCK) {
            JSONObject e = find(load(context), projectId, fileName);
            return e != null && DONE.equals(e.optString("state"));
        }
    }

    /** True when any entry is waiting or failed (service worth running). */
    static boolean hasOutstanding(Context context) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && !DONE.equals(e.optString("state"))) {
                    return true;
                }
            }
            return false;
        }
    }

    static boolean onWifi(Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network network = cm.getActiveNetwork();
            if (network == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Drain due entries. {@code force} (manual "upload now" / retry)
     * ignores the Wi-Fi-only setting; the auto-upload toggle is the
     * caller's concern. Prefers the foreground service so the queue
     * keeps draining after the user leaves the app; falls back to an
     * in-process thread when the service cannot start (background
     * start restrictions, permission problems).
     */
    static void process(Context context, boolean force) {
        Context app = context.getApplicationContext();
        ServerSettings settings = ServerSettings.load(app);
        if (!settings.isConfigured() || !hasOutstanding(app)
                || (!force && settings.wifiOnly && !onWifi(app))) {
            return;
        }
        if (UploadService.start(app, force)) return;
        synchronized (LOCK) {
            if (workerRunning) return;
        }
        new Thread(() -> drainBlocking(app, force)).start();
    }

    /**
     * Drain synchronously on the calling thread (foreground service
     * worker, sync engine). Returns {done, failed} for this run.
     * Only one drain runs at a time; a concurrent call is a no-op.
     */
    static int[] drainBlocking(Context context, boolean force) {
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            if (workerRunning) return new int[]{0, 0};
            workerRunning = true;
        }
        int[] result = new int[]{0, 0};
        try {
            result = drain(app, force);
        } finally {
            synchronized (LOCK) {
                workerRunning = false;
            }
            notifyChanged();
        }
        if (result[0] > 0 || result[1] > 0) {
            Notifications.uploadComplete(app, result[0], result[1]);
        }
        return result;
    }

    private static int[] drain(Context context, boolean force) {
        int[] result = new int[]{0, 0};
        java.util.Map<String, Integer> doneByProject = new HashMap<>();
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) return result;
        if (!force && settings.wifiOnly && !onWifi(context)) return result;
        while (true) {
            JSONObject next = null;
            synchronized (LOCK) {
                JSONArray entries = load(context);
                long now = System.currentTimeMillis();
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject e = entries.optJSONObject(i);
                    if (e == null) continue;
                    String state = e.optString("state");
                    if ((PENDING.equals(state) || FAILED.equals(state))
                            && e.optLong("next_retry_at") <= now) {
                        next = e;
                        break;
                    }
                }
                if (next != null) {
                    try {
                        next.put("state", UPLOADING);
                    } catch (Exception ignored) {
                    }
                    save(context, entries);
                }
            }
            if (next == null) break;
            notifyChanged();
            boolean ok = uploadOne(context, settings, next);
            if (ok) {
                result[0]++;
                String pid = next.optString("project_id");
                Integer count = doneByProject.get(pid);
                doneByProject.put(pid, count == null ? 1 : count + 1);
            } else {
                result[1]++;
            }
            notifyChanged();
            // Re-check Wi-Fi between files for long queues.
            if (!force && settings.wifiOnly && !onWifi(context)) break;
        }
        for (java.util.Map.Entry<String, Integer> e
                : doneByProject.entrySet()) {
            ActivityLog.log(context, e.getKey(), "upload",
                    "Uploaded " + e.getValue()
                            + " file(s) to your server", "");
        }
        return result;
    }

    private static boolean uploadOne(Context context, ServerSettings settings,
                                  JSONObject entry) {
        String projectId = entry.optString("project_id");
        String fileName = entry.optString("file_name");
        String error = null;
        try {
            JSONObject project = ProjectStore.load(context, projectId);
            String projectName = project == null ? projectId
                    : project.optString("name", projectId);
            File file = new File(ProjectStore.projectDir(context, projectId), fileName);
            if (!file.exists()) {
                error = "file missing on phone";
            } else {
                Uploader.upload(settings, projectName,
                        entry.optLong("taken_at"), file);
            }
        } catch (Exception e) {
            error = Uploader.friendly(e);
        }
        synchronized (LOCK) {
            JSONArray entries = load(context);
            JSONObject stored = find(entries, projectId, fileName);
            if (stored == null) return error == null;
            try {
                if (error == null) {
                    stored.put("state", DONE);
                    stored.put("last_error", "");
                } else {
                    int attempts = stored.optInt("attempts") + 1;
                    long backoffMs = Math.min(30 * 60 * 1000L,
                            30_000L << Math.min(attempts, 6));
                    stored.put("state", FAILED);
                    stored.put("attempts", attempts);
                    stored.put("next_retry_at", System.currentTimeMillis() + backoffMs);
                    stored.put("last_error", error);
                }
            } catch (Exception ignored) {
            }
            save(context, entries);
        }
        return error == null;
    }

    private static void notifyChanged() {
        Runnable listener = changeListener;
        if (listener != null) listener.run();
    }
}
