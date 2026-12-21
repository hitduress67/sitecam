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
    // Seeded per process: restarting at 2000 every launch meant
    // the first notification of a new process replaced an unread
    // one from the previous process (same id = replace).
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ID =
            new java.util.concurrent.atomic.AtomicInteger(
                    2000 + new java.util.Random().nextInt(90000));

    private Notifications() {}

    static void ensureChannels(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 26) return;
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
        if (context == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && context.checkSelfPermission(
                            android.Manifest.permission
                                    .POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            // Permission granted is not enough: the user may have
            // switched SiteCam notifications off in system
            // settings, in which case posts are silently dropped
            // and callers were told they would be seen.
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(
                            Context.NOTIFICATION_SERVICE);
            return manager != null
                    && manager.areNotificationsEnabled();
        } catch (Exception e) {
            return false;
        }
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
                .setContentText(text == null || text.trim().isEmpty()
                        ? "Uploading to your server"
                        : truncate(text, 200))
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(openApp(context))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build();
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text
                : text.substring(0, max) + "…";
    }

    static void notify(Context context, String channel, String title,
                       String text) {
        notify(context, channel, title, text,
                android.R.drawable.stat_sys_upload_done);
    }

    private static void notify(Context context, String channel,
                               String title, String text, int icon) {
        if (context == null || !permitted(context)) return;
        // Only our own channels: an unknown id posts nowhere on
        // Android 8+ and the caller never learns.
        if (!CHANNEL_UPLOADS.equals(channel)
                && !CHANNEL_SYNC.equals(channel)) {
            channel = CHANNEL_UPLOADS;
        }
        ensureChannels(context);
        try {
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(
                            Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            // Bounded: title/text can carry project names and
            // server error strings; an oversized notification
            // throws TransactionTooLargeException at post time.
            String safeTitle = truncate(
                    title == null || title.trim().isEmpty()
                            ? "SiteCam" : title.trim(), 200);
            String safeText = truncate(text == null ? "" : text, 4000);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, channel)
                    : new Notification.Builder(context);
            Notification notification = builder
                    .setContentTitle(safeTitle)
                    .setContentText(safeText)
                    .setStyle(new Notification.BigTextStyle()
                            .bigText(safeText))
                    .setSmallIcon(icon)
                    .setContentIntent(openApp(context))
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_STATUS)
                    // Text may name a project/client: keep it off
                    // the lock screen unless the user opted in.
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .build();
            // Atomic wrap: the old get-then-set could hand the
            // same id to two concurrent posts, one replacing the
            // other. Range stays clear of ID_FOREGROUND.
            int id = NEXT_ID.updateAndGet(
                    v -> v >= 100000 ? 2000 : v + 1);
            manager.notify(id, notification);
        } catch (Exception ignored) {
            // Permission revoked between check and post: skip quietly.
        }
    }

    static void uploadComplete(Context context, int done, int failed) {
        done = Math.max(0, done);
        failed = Math.max(0, failed);
        if (done > 0) {
            notify(context, CHANNEL_UPLOADS, "Upload complete",
                    done + " file(s) uploaded to your server"
                            + (failed > 0
                                    ? "; " + failed
                                            + " failed and will retry"
                                    : ""),
                    failed > 0
                            ? android.R.drawable.ic_dialog_alert
                            : android.R.drawable
                                    .stat_sys_upload_done);
        } else if (failed > 0) {
            notify(context, CHANNEL_UPLOADS, "Upload failed",
                    failed + " file(s) could not be uploaded. "
                            + "They stay queued and will retry; open "
                            + "SiteCam to see the error.",
                    android.R.drawable.ic_dialog_alert);
        }
    }

    static void syncResult(Context context, String projectName,
                           String result, boolean conflict) {
        String name = projectName == null
                || projectName.trim().isEmpty()
                ? "Project" : projectName.trim();
        String detail = result == null || result.trim().isEmpty()
                ? (conflict ? "A conflict copy was preserved."
                        : "Sync finished.")
                : result.trim();
        notify(context, CHANNEL_SYNC,
                conflict ? "Sync conflict — copy preserved"
                        : "Sync finished",
                name + ": " + detail,
                conflict ? android.R.drawable.ic_dialog_alert
                        : android.R.drawable.stat_sys_upload_done);
    }
}
