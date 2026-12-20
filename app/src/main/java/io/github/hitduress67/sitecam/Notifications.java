package io.github.hitduress67.sitecam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * Local notifications (0.5.0): upload complete/failed and sync
 * results, plus the ongoing foreground-service notification for
 * background uploads. Everything is generated on-device; there is
 * no push service and nothing leaves the phone. On Android 13+
 * POST_NOTIFICATIONS is a runtime permission — if the user denies
 * it, notifications are simply skipped and the app works as before.
 */
final class Notifications {
    static final String CHANNEL_UPLOADS = "sitecam_uploads";
    static final String CHANNEL_SYNC = "sitecam_sync";
    static final int ID_FOREGROUND = 1001;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ID =
            new java.util.concurrent.atomic.AtomicInteger(2000);

    private Notifications() {}

    static void ensureChannels(Context context) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel uploads = new NotificationChannel(
                CHANNEL_UPLOADS, "Uploads to your server",
                NotificationManager.IMPORTANCE_LOW);
        uploads.setDescription(
                "Upload progress, completion and failures");
        manager.createNotificationChannel(uploads);
        NotificationChannel sync = new NotificationChannel(
                CHANNEL_SYNC, "Sync with your server",
                NotificationManager.IMPORTANCE_DEFAULT);
        sync.setDescription("Two-way sync results and conflicts");
        manager.createNotificationChannel(sync);
    }

    static boolean permitted(Context context) {
        if (Build.VERSION.SDK_INT < 33) return true;
        return context.checkSelfPermission(
                android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static PendingIntent openApp(Context context) {
        Intent intent = new Intent(context, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    /** A notification for the foreground upload service. */
    static Notification foreground(Context context, String text) {
        ensureChannels(context);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_UPLOADS)
                : new Notification.Builder(context);
        return builder
                .setContentTitle("SiteCam uploading to your server")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(openApp(context))
                .setOngoing(true)
                .build();
    }

    static void notify(Context context, String channel, String title,
                       String text) {
        if (!permitted(context)) return;
        ensureChannels(context);
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, channel)
                : new Notification.Builder(context);
        Notification notification = builder
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build();
        try {
            int id = NEXT_ID.getAndIncrement();
            if (id > 100_000) NEXT_ID.set(2000);
            if (id == ID_FOREGROUND) id = NEXT_ID.getAndIncrement();
            manager.notify(id, notification);
        } catch (Exception ignored) {
            // Permission revoked between check and post: skip quietly.
        }
    }

    static void uploadComplete(Context context, int done, int failed) {
        if (done > 0) {
            notify(context, CHANNEL_UPLOADS, "Upload complete",
                    done + " file(s) uploaded to your server"
                            + (failed > 0
                                    ? "; " + failed + " failed and will retry"
                                    : ""));
        } else if (failed > 0) {
            notify(context, CHANNEL_UPLOADS, "Upload failed",
                    failed + " file(s) could not be uploaded. "
                            + "They stay queued and will retry; open "
                            + "SiteCam to see the error.");
        }
    }

    static void syncResult(Context context, String projectName,
                           String result, boolean conflict) {
        notify(context, CHANNEL_SYNC,
                conflict ? "Sync conflict — copy preserved"
                        : "Sync finished",
                projectName + ": " + result);
    }
}
