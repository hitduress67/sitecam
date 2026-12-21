package io.github.hitduress67.sitecam;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service that drains the upload queue (0.5.0), so
 * uploads to the user's own server survive leaving the app.
 * Declared with foregroundServiceType="dataSync" and the matching
 * FOREGROUND_SERVICE_DATA_SYNC permission (required on Android 14 /
 * targetSdk 34). Shows the ongoing upload notification while it
 * runs and stops itself when the queue is drained. If starting it
 * is refused (background-start restrictions), UploadQueue falls
 * back to draining in-process — uploads still work while the app
 * is open, and the persistent queue is never lost.
 */
public class UploadService extends Service {
    static final String EXTRA_FORCE = "force";
    // running/pendingForce/rerunRequested are guarded by LOCK:
    // onStartCommand (main thread) and the worker finishing a
    // drain raced on them, and a start arriving between the
    // worker's last rerun check and running=false was dropped —
    // its uploads waited for some unrelated future trigger.
    private final Object LOCK = new Object();
    private boolean running;
    private boolean pendingForce;
    private boolean rerunRequested;
    private volatile int latestStartId;
    private volatile boolean timedOut;

    /** Start the service; false when Android refuses (caller falls back). */
    static boolean start(Context context, boolean force) {
        try {
            Intent intent = new Intent(context, UploadService.class);
            intent.putExtra(EXTRA_FORCE, force);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean force = intent != null
                && intent.getBooleanExtra(EXTRA_FORCE, false);
        latestStartId = startId;
        // No queue parse on the main thread just for this label:
        // counts() reads and parses the whole queue JSON.
        String text = "Uploading to your server";
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(Notifications.ID_FOREGROUND,
                        Notifications.foreground(this, text),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(Notifications.ID_FOREGROUND,
                        Notifications.foreground(this, text));
            }
        } catch (Exception e) {
            // Foreground promotion refused: drain in-process instead
            // of crashing; the queue persists either way.
            new Thread(() -> UploadQueue.drainBlocking(this, force)).start();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        synchronized (LOCK) {
            if (!running) timedOut = false;
            if (running) {
                // A manual "upload now" (force) arriving mid-drain
                // must not be dropped just because a Wi-Fi-only
                // drain is already running: run once more with
                // the new flag.
                pendingForce = pendingForce || force;
                rerunRequested = true;
                return START_NOT_STICKY;
            }
            running = true;
            pendingForce = force;
        }
        new Thread(() -> {
            try {
                while (true) {
                    boolean runForce;
                    synchronized (LOCK) {
                        rerunRequested = false;
                        runForce = pendingForce;
                        pendingForce = false;
                    }
                    // A timeout that fired before this thread got
                    // going must not start a fresh drain against
                    // an exhausted foreground-service quota.
                    if (timedOut) break;
                    UploadQueue.drainBlocking(this, runForce);
                    synchronized (LOCK) {
                        if (!rerunRequested || timedOut) {
                            // Clearing running in the same lock as
                            // the rerun check is what closes the
                            // dropped-start race.
                            running = false;
                            break;
                        }
                    }
                }
            } finally {
                synchronized (LOCK) {
                    running = false;
                }
                stopForeground(STOP_FOREGROUND_REMOVE);
                // Only stop for the newest start request; a start
                // that arrived after this drain began keeps the
                // service alive via rerunRequested above.
                stopSelf(latestStartId);
            }
        }).start();
        return START_NOT_STICKY;
    }

    /**
     * Android 15 dataSync foreground-service time limit. No
     * @Override: Service.onTimeout arrived in API 35, and the
     * annotation would break compilation against older SDKs; the
     * framework still dispatches it on API 35+.
     */
    public void onTimeout(int startId, int fgsType) {
        onTimeout(startId);
    }

    public void onTimeout(int startId) {
        timedOut = true;
        // Actually stop the drain (after its in-flight file), not
        // just the foreground shell around it.
        UploadQueue.requestCancel();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(startId);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
