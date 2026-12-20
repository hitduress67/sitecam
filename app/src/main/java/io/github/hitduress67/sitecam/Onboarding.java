package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;

/**
 * First-run welcome (0.6.0), shown once and replayable from
 * Settings. Explains the own-server model plainly; skipping is
 * always allowed and everything works offline without a server.
 */
final class Onboarding {
    private Onboarding() {}

    /**
     * Show the tour. {@code onSetUpServer} (nullable) runs when the
     * user picks server setup; either choice marks onboarding done.
     */
    static void show(Activity activity, Runnable onSetUpServer) {
        new AlertDialog.Builder(activity)
                .setTitle("Welcome to SiteCam")
                .setMessage(
                        "Your site, your server.\n\n"
                        + "• Create a project per job and capture "
                        + "stamped, GPS-tagged photos, video and "
                        + "documents. Everything works offline and "
                        + "stays on this phone.\n\n"
                        + "• There is no SiteCam account, cloud or "
                        + "subscription. To back up, sync with your "
                        + "crew or share client links, point SiteCam "
                        + "at a server you control — WebDAV (e.g. "
                        + "Nextcloud), S3-compatible storage (e.g. "
                        + "MinIO, Backblaze B2) or a plain HTTPS "
                        + "endpoint. Credentials are encrypted on "
                        + "this phone and sent only to that server.\n\n"
                        + "• Reports, forms, invoices, markup, "
                        + "comments, search, map and timeline are all "
                        + "on-device.\n\n"
                        + "You can set a server up now or later in "
                        + "Settings — skipping changes nothing else.")
                .setPositiveButton("Set up my server", (dialog, which) -> {
                    AppSettings.setOnboardingDone(activity);
                    if (onSetUpServer != null) onSetUpServer.run();
                })
                .setNegativeButton("Skip for now", (dialog, which) ->
                        AppSettings.setOnboardingDone(activity))
                .setCancelable(false)
                .show();
    }
}
