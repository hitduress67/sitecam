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
    private static volatile Runnable changeListener;
    private static volatile boolean cancelRequested;

    /** Stop the current drain after the in-flight file (FGS timeout). */
    static void requestCancel() {
        cancelRequested = true;
    }
    private static final android.os.Handler RETRY_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static Runnable scheduledRetry;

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
            // Reset a dead process's "uploading" entries — but
            // never while this process's worker is mid-upload, or
            // every UI poll would flip the live entry back to
            // pending and it could be sent twice / marked done
            // over a newer version.
            boolean reset = false;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && !workerRunning
                        && UPLOADING.equals(e.optString("state"))) {
                    e.put("state", PENDING);
                    reset = true;
                }
            }
            // Prune old done entries. They are kept so the grid
            // can show "uploaded" and share/storage-cleanup can
            // verify the exact uploaded version, but keeping one
            // per file forever made every load/save/grid parse
            // grow without bound. Pruning is the safe direction:
            // a pruned capture simply shows no upload state, is
            // re-uploaded if re-queued, and its original is no
            // longer eligible for storage cleanup.
            boolean pruned = pruneDone(entries);
            if (reset || pruned) save(context, entries);
            return entries;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static final int MAX_DONE_ENTRIES = 2000;

    /** Drop the oldest done entries beyond the cap. True if any. */
    private static boolean pruneDone(JSONArray entries) {
        java.util.List<JSONObject> done = new ArrayList<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e != null && DONE.equals(e.optString("state"))) {
                done.add(e);
            }
        }
        if (done.size() <= MAX_DONE_ENTRIES) return false;
        done.sort((a, b) -> Long.compare(a.optLong("uploaded_at"),
                b.optLong("uploaded_at")));
        java.util.Set<JSONObject> drop = java.util.Collections
                .newSetFromMap(new java.util.IdentityHashMap<>());
        drop.addAll(done.subList(0, done.size() - MAX_DONE_ENTRIES));
        // Walk backwards so removals do not shift pending indexes.
        for (int i = entries.length() - 1; i >= 0; i--) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null || drop.contains(e)) entries.remove(i);
        }
        return true;
    }

    private static void save(Context context, JSONArray entries) {
        try {
            // Compact, not pretty-printed: the queue is rewritten
            // twice per uploaded file and re-parsed on every grid
            // build, and nobody reads it by hand. At 3,000 entries
            // pretty-printing added ~15% bytes to both.
            ProjectStore.writeText(queueFile(context), entries.toString());
        } catch (Exception e) {
            android.util.Log.e("SiteCam", "upload queue save failed", e);
        }
    }

    /**
     * Queue every file of a capture that is not already queued/done:
     * original, stamped/markup/scan copies, voice note and sidecar.
     * Mutable files (sidecar, markup, scan, voice) that were already
     * uploaded are reset to pending so the new version reaches the
     * server; the immutable original/stamped copy are not re-sent.
     */
    static void enqueueCapture(Context context, String projectId,
                               JSONObject capture) {
        if (capture == null || projectId == null) return;
        synchronized (LOCK) {
            JSONArray entries = load(context);
            // Mutability follows the capture field (role), not the
            // file name: a regenerated stamped/markup/scan/voice
            // copy must re-upload, and an original that merely
            // contains "_markup." in its name must not.
            java.util.Map<String, Boolean> files =
                    new java.util.LinkedHashMap<>();
            if (!capture.optString("file_name").trim().isEmpty()) {
                files.put(capture.optString("file_name"), false);
                files.put(capture.optString("file_name") + ".json", true);
            }
            for (String key : new String[]{"stamped_file", "markup_file",
                    "scan_file", "voice_file"}) {
                String name = capture.optString(key);
                if (!name.trim().isEmpty()) {
                    Boolean prev = files.get(name);
                    files.put(name, prev == null || prev);
                }
            }
            String fingerprint = ServerSettings.fingerprint(context);
            File projectDir = ProjectStore.projectDir(context, projectId);
            // Index once: find() per file is O(queue) each, and the
            // queue keeps a done entry per file ever uploaded.
            java.util.Map<String, JSONObject> byName = new HashMap<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && projectId.equals(e.optString("project_id"))) {
                    byName.putIfAbsent(e.optString("file_name"), e);
                }
            }
            for (java.util.Map.Entry<String, Boolean> file
                    : files.entrySet()) {
                String fileName = file.getKey();
                boolean mutable = file.getValue();
                JSONObject existing = byName.get(fileName);
                if (existing != null) {
                    try {
                        // Identity/date follow the current capture:
                        // a reused file name must not upload into
                        // the previous capture's date folder.
                        existing.put("capture_id",
                                capture.optString("id"));
                        existing.put("taken_at",
                                capture.optLong("taken_at"));
                        boolean otherServer = !existing
                                .optString("server_fingerprint")
                                .isEmpty()
                                && !fingerprint.equals(existing
                                        .optString("server_fingerprint"));
                        String state = existing.optString("state");
                        // A file replaced on disk under the same
                        // name (re-import, restore, edit) is a new
                        // version even for "immutable" originals:
                        // the done entry describes other bytes.
                        File onDisk = ProjectStore.childFile(
                                projectDir, fileName);
                        boolean changedOnDisk = onDisk.isFile()
                                && (!existing.has("uploaded_size")
                                        || existing.optLong(
                                                "uploaded_size")
                                            != onDisk.length()
                                        || existing.optLong(
                                                "uploaded_mtime")
                                            != onDisk.lastModified());
                        if ((mutable || otherServer || changedOnDisk)
                                && DONE.equals(state)) {
                            existing.put("state", PENDING);
                            existing.put("attempts", 0);
                            existing.put("next_retry_at", 0);
                        } else if ((mutable || otherServer)
                                && UPLOADING.equals(state)) {
                            // New version (or new server) arrived
                            // mid-upload: queue another pass instead
                            // of letting completion mark it done.
                            existing.put("requeue", true);
                        } else if ((mutable || otherServer
                                        || changedOnDisk)
                                && FAILED.equals(state)) {
                            if (otherServer || changedOnDisk) {
                                existing.put("attempts", 0);
                            }
                            existing.put("next_retry_at", 0);
                        }
                    } catch (Exception ignored) {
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
                    byName.put(fileName, e);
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
    static void enqueueFile(Context context, String projectId,
                            String fileName) {
        if (projectId == null || fileName == null
                || fileName.trim().isEmpty()
                || fileName.contains("/") || fileName.contains("\\")) {
            return;
        }
        synchronized (LOCK) {
            JSONArray entries = load(context);
            JSONObject existing = find(entries, projectId, fileName);
            try {
                if (existing != null) {
                    if (UPLOADING.equals(existing.optString("state"))) {
                        existing.put("requeue", true);
                    } else {
                        existing.put("state", PENDING);
                    }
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

    private static JSONObject find(JSONArray entries, String projectId,
                                   String fileName) {
        if (projectId == null || fileName == null) return null;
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
            if (captureId.isEmpty()) continue;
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

    /**
     * Make parked failures due again without resetting attempts
     * (server settings were just saved — see ServerSettings.save).
     */
    static void makeFailedDue(Context context) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            boolean changed = false;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e != null && FAILED.equals(e.optString("state"))
                        && e.optLong("next_retry_at")
                                > System.currentTimeMillis()) {
                    try {
                        e.put("next_retry_at", 0);
                        changed = true;
                    } catch (Exception ignored) {
                    }
                }
            }
            if (changed) save(context, entries);
        }
    }

    /** True when this exact file's upload is confirmed done. */
    static boolean isDone(Context context, String projectId, String fileName) {
        synchronized (LOCK) {
            JSONObject e = find(load(context), projectId, fileName);
            return e != null && DONE.equals(e.optString("state"));
        }
    }

    /**
     * True only when this exact file version is confirmed uploaded
     * to the currently configured server. A bare "done" from an
     * older version of the file, or from a previous server, must
     * not let share links point at a stale/missing copy or let
     * storage cleanup delete the only local original.
     */
    static boolean isDoneCurrent(Context context, String projectId,
                                 String fileName, File file) {
        synchronized (LOCK) {
            JSONObject e = find(load(context), projectId, fileName);
            if (e == null || !DONE.equals(e.optString("state"))) {
                return false;
            }
            if (!ServerSettings.fingerprint(context).equals(
                    e.optString("server_fingerprint"))) {
                return false;
            }
            return file != null && file.isFile()
                    && e.optLong("uploaded_size", -1) == file.length()
                    && e.optLong("uploaded_mtime", -1)
                            == file.lastModified();
        }
    }

    /**
     * Batch twin of isDoneCurrent: file names in one project whose
     * upload is confirmed done for the exact current file version
     * on the currently configured server. One queue parse and one
     * settings load (with its KeyStore decrypt) for the whole
     * project — calling isDoneCurrent per grid cell re-parsed the
     * entire queue per capture, O(captures x queue) on the UI
     * thread, which is the single worst large-project cost in the
     * app. Stats are per done entry in this project only. The
     * server fingerprint is read without decrypting the secret,
     * so a grid build never touches AndroidKeyStore.
     */
    static java.util.Set<String> verifiedDoneFiles(Context context,
                                                   String projectId,
                                                   File dir) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (projectId == null || dir == null) return out;
        JSONArray entries;
        synchronized (LOCK) {
            entries = load(context);
        }
        String fingerprint = ServerSettings.fingerprint(context);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null || !DONE.equals(e.optString("state"))
                    || !projectId.equals(e.optString("project_id"))
                    || !fingerprint.equals(
                            e.optString("server_fingerprint"))) {
                continue;
            }
            String fileName = e.optString("file_name");
            File file = ProjectStore.childFile(dir, fileName);
            if (file.isFile()
                    && e.optLong("uploaded_size", -1) == file.length()
                    && e.optLong("uploaded_mtime", -1)
                            == file.lastModified()) {
                out.add(fileName);
            }
        }
        return out;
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
            // Check every network, not just the active one: with
            // a VPN up the active network is the VPN (no Wi-Fi
            // transport) even though the traffic underneath rides
            // Wi-Fi, and "Wi-Fi only" blocked uploads forever.
            // Wi-Fi or wired ethernet both satisfy it (the point
            // is avoiding metered mobile data).
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps =
                        cm.getNetworkCapabilities(network);
                if (caps != null
                        && caps.hasCapability(NetworkCapabilities
                                .NET_CAPABILITY_INTERNET)
                        && (caps.hasTransport(NetworkCapabilities
                                    .TRANSPORT_WIFI)
                                || caps.hasTransport(
                                        NetworkCapabilities
                                                .TRANSPORT_ETHERNET))) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasDue(Context context) {
        synchronized (LOCK) {
            JSONArray entries = load(context);
            long now = System.currentTimeMillis();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                if (e == null) continue;
                String state = e.optString("state");
                if ((PENDING.equals(state) || FAILED.equals(state))
                        && e.optLong("next_retry_at") <= now) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * In-process retry timer for backoff/Wi-Fi waits. The queue is
     * persistent, so process death only delays the retry to the
     * next app start / capture / manual upload; while the process
     * lives, failed entries retry when due without user action.
     */
    private static void scheduleRetry(Context context, boolean force) {
        scheduleRetry(context, force, 0);
    }

    private static void scheduleRetry(Context context, boolean force,
                                      long minDelayMs) {
        Context app = context.getApplicationContext();
        long delayMs;
        synchronized (LOCK) {
            JSONArray entries = load(app);
            long now = System.currentTimeMillis();
            long earliest = Long.MAX_VALUE;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject e = entries.optJSONObject(i);
                String state = e == null ? "" : e.optString("state");
                if (!PENDING.equals(state) && !FAILED.equals(state)) {
                    continue;
                }
                earliest = Math.min(earliest,
                        e.optLong("next_retry_at"));
            }
            if (earliest == Long.MAX_VALUE) return;
            // Due-but-blocked (Wi-Fi-only while on mobile data)
            // must not re-check every few seconds forever: that
            // loop decrypted settings and re-parsed the queue on
            // a 5s timer for as long as the process lived.
            long floor = earliest <= now ? 5L * 60 * 1000 : 5_000L;
            delayMs = Math.max(Math.max(floor, minDelayMs),
                    Math.min(earliest - now, 30L * 60 * 1000));
            if (minDelayMs > 0) delayMs = Math.max(delayMs, minDelayMs);
            if (scheduledRetry != null) {
                RETRY_HANDLER.removeCallbacks(scheduledRetry);
            }
            // A manual "upload now" must not bypass Wi-Fi-only
            // minutes later when the backoff timer fires.
            boolean retryForce = force && earliest <= now;
            scheduledRetry = () -> process(app, retryForce);
        }
        RETRY_HANDLER.postDelayed(scheduledRetry, delayMs);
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
        // Callers include the UI thread (app start, settings
        // save); loading settings decrypts the secret via
        // AndroidKeyStore and hasOutstanding parses the queue, so
        // neither belongs there. The foreground-service start
        // decision is based on app state, not the calling thread.
        Context app = context.getApplicationContext();
        new Thread(() -> processBlocking(app, force)).start();
    }

    private static void processBlocking(Context app, boolean force) {
        ServerSettings settings = ServerSettings.load(app);
        if (!settings.isConfigured() || !hasOutstanding(app)) {
            return;
        }
        if (!force && settings.wifiOnly && !onWifi(app)) {
            scheduleRetry(app, force);
            return;
        }
        if (!hasDue(app)) {
            // Everything is in backoff: wake up when the first
            // entry is due instead of starting the service now
            // and then never retrying.
            scheduleRetry(app, force);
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
            cancelRequested = false;
        }
        int[] result = new int[]{0, 0};
        try {
            result = drain(app, force);
        } catch (Exception e) {
            android.util.Log.e("SiteCam", "upload drain failed", e);
        } finally {
            synchronized (LOCK) {
                workerRunning = false;
            }
            notifyChanged();
        }
        if (result[0] > 0 || result[1] > 0) {
            Notifications.uploadComplete(app, result[0], result[1]);
        }
        if (hasOutstanding(app)) {
            // After an FGS timeout the quota is exhausted;
            // restarting in seconds would just time out again.
            scheduleRetry(app, force,
                    cancelRequested ? 30L * 60 * 1000 : 0);
        }
        return result;
    }

    private static int[] drain(Context context, boolean force) {
        int[] result = new int[]{0, 0};
        java.util.Map<String, Integer> doneByProject = new HashMap<>();
        // Project names for the server folder, loaded once per
        // project per drain. Loading the whole project.json (every
        // capture) just to read its name, once per uploaded file,
        // made draining a 1,000-capture project parse ~500 KB of
        // JSON thousands of times. A rename mid-drain applies to
        // the next drain; files already queued keep the folder
        // they started in, which is also more consistent.
        java.util.Map<String, String> projectNames = new HashMap<>();
        while (true) {
            if (cancelRequested) break;
            // Reload per file: a server/credential change mid-drain
            // must apply to the remaining files, not keep sending
            // them to the old server with the old secret.
            ServerSettings settings = ServerSettings.load(context);
            if (!settings.isConfigured()) break;
            if (!force && settings.wifiOnly && !onWifi(context)) break;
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
            int outcome = uploadOne(context, settings, next,
                    projectNames);
            if (outcome > 0) {
                result[0]++;
                String pid = next.optString("project_id");
                Integer count = doneByProject.get(pid);
                doneByProject.put(pid, count == null ? 1 : count + 1);
            } else if (outcome < 0) {
                result[1]++;
            }
            // outcome == 0: entry pruned (local file deleted) —
            // neither an upload nor a failure worth notifying.
            notifyChanged();
        }
        for (java.util.Map.Entry<String, Integer> e
                : doneByProject.entrySet()) {
            ActivityLog.log(context, e.getKey(), "upload",
                    "Uploaded " + e.getValue()
                            + " file(s) to your server", "");
            // Webhook to the user's own server, if configured:
            // one notification per project per drain, not per file.
            JSONObject project = ProjectStore.load(context, e.getKey());
            Integrations.fireWebhookBlocking(context,
                    Integrations.EVENT_UPLOAD_COMPLETE,
                    e.getKey(),
                    project == null ? "" : project.optString("name"),
                    "Uploaded " + e.getValue()
                            + " file(s) to your server",
                    "");
        }
        return result;
    }

    /** 1 = uploaded, -1 = failed, 0 = pruned (file gone). */
    private static int uploadOne(Context context,
                                     ServerSettings settings,
                                     JSONObject entry,
                                     java.util.Map<String, String> projectNames) {
        String projectId = entry.optString("project_id");
        String fileName = entry.optString("file_name");
        String error = null;
        long retryAfterMs = 0;
        int httpCode = 0;
        boolean missing = false;
        File file = ProjectStore.childFile(
                ProjectStore.projectDir(context, projectId), fileName);
        long sizeBefore = file.isFile() ? file.length() : -1;
        long mtimeBefore = file.isFile() ? file.lastModified() : -1;
        try {
            String projectName = projectNames.get(projectId);
            if (projectName == null) {
                JSONObject project = ProjectStore.load(context, projectId);
                projectName = project == null ? projectId
                        : project.optString("name", projectId);
                projectNames.put(projectId, projectName);
            }
            if (!file.isFile()) {
                missing = true;
                error = "file missing on phone";
            } else {
                Uploader.upload(settings, projectName,
                        entry.optLong("taken_at"), file);
            }
        } catch (Uploader.HttpException e) {
            error = Uploader.friendly(e);
            retryAfterMs = e.retryAfterMs;
            httpCode = e.code;
        } catch (Exception e) {
            error = Uploader.friendly(e);
        }
        boolean changedDuring = error == null && file.isFile()
                && (file.length() != sizeBefore
                        || file.lastModified() != mtimeBefore);
        synchronized (LOCK) {
            JSONArray entries = load(context);
            JSONObject stored = find(entries, projectId, fileName);
            if (stored == null) return error == null ? 1 : -1;
            if (!entry.optString("id").isEmpty()
                    && !entry.optString("id")
                            .equals(stored.optString("id"))) {
                // Entry was deleted and recreated mid-upload; the
                // new entry still needs its own upload.
                return error == null ? 1 : -1;
            }
            try {
                if (missing) {
                    // The local file is gone (capture deleted):
                    // keeping the entry would fail forever and
                    // block "outstanding" state. Prune it.
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject e = entries.optJSONObject(i);
                        if (e != null && e != stored) kept.put(e);
                    }
                    save(context, kept);
                    return 0;
                }
                if (error == null
                        && (changedDuring
                                || stored.optBoolean("requeue"))) {
                    stored.put("state", PENDING);
                    stored.put("requeue", false);
                    stored.put("attempts", 0);
                    stored.put("next_retry_at", 0);
                    stored.put("last_error", "");
                } else if (error == null) {
                    stored.put("state", DONE);
                    stored.put("requeue", false);
                    stored.put("last_error", "");
                    stored.put("server_fingerprint",
                            settings.fingerprint());
                    stored.put("uploaded_size", sizeBefore);
                    stored.put("uploaded_mtime", mtimeBefore);
                    stored.put("uploaded_at",
                            System.currentTimeMillis() / 1000);
                } else {
                    int attempts = stored.optInt("attempts") + 1;
                    // 30s, 60s, 120s ... capped at 30 minutes, with
                    // jitter so many queued files do not all retry
                    // in the same second; honour Retry-After.
                    long backoffMs = Math.min(30 * 60 * 1000L,
                            30_000L << Math.min(attempts - 1, 6));
                    backoffMs += (long) (Math.random() * 10_000L);
                    // Permanent-looking failures (bad credentials,
                    // missing bucket/folder, file too large, server
                    // full) will not fix themselves in 30 minutes;
                    // retrying them all day only spams failure
                    // notifications. Park for 6h — a manual retry,
                    // a settings save, or a changed file wakes the
                    // entry immediately. shortcut: a server that
                    // recovers on its own (disk freed) is picked up
                    // at most 6h late.
                    if (httpCode == 401 || httpCode == 403
                            || httpCode == 404 || httpCode == 413
                            || httpCode == 507) {
                        backoffMs = Math.max(backoffMs,
                                6L * 60 * 60 * 1000);
                    }
                    if (retryAfterMs > backoffMs) {
                        backoffMs = Math.min(retryAfterMs,
                                24L * 60 * 60 * 1000);
                    }
                    stored.put("state", FAILED);
                    stored.put("attempts", attempts);
                    stored.put("next_retry_at",
                            System.currentTimeMillis() + backoffMs);
                    stored.put("last_error", error);
                }
            } catch (Exception ignored) {
            }
            save(context, entries);
        }
        return error == null ? 1 : -1;
    }

    private static void notifyChanged() {
        Runnable listener = changeListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Exception ignored) {
                // A UI listener must never break the queue.
            }
        }
    }
}
