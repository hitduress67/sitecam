package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * App-wide preferences (0.6.0 "Find"): stamp format, units, camera
 * choice and onboarding state. Server credentials stay in
 * {@link ServerSettings}; the app-lock PIN lives in {@link AppLock}.
 */
final class AppSettings {
    private static final String PREFS = "app_settings";

    static final String[] STAMP_FORMATS = {
            "datetime_gps", "date_gps", "datetime", "date", "gps"};
    static final String[] STAMP_LABELS = {
            "Date, time + GPS", "Date + GPS", "Date + time", "Date only",
            "GPS only"};

    private AppSettings() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String stampFormat(Context context) {
        String format = prefs(context).getString("stamp_format", "datetime_gps");
        for (String known : STAMP_FORMATS) {
            if (known.equals(format)) return format;
        }
        return "datetime_gps";
    }

    static boolean setStampFormat(Context context, String format) {
        boolean known = false;
        for (String candidate : STAMP_FORMATS) {
            if (candidate.equals(format)) known = true;
        }
        if (!known) return false;
        return prefs(context).edit()
                .putString("stamp_format", format).commit();
    }

    /** Stamp text in the user's chosen format (Rust core formats it). */
    static String stamp(Context context, long takenAt, double lat, double lon,
                        boolean hasGps) {
        return Native.stampFormat(takenAt, lat, lon, hasGps, stampFormat(context));
    }

    /**
     * Stamp with a format the caller already read. The photo grid
     * stamps every cell; re-reading the preference per cell was
     * pointless work on the UI thread.
     */
    static String stampWithFormat(String format, long takenAt, double lat,
                                  double lon, boolean hasGps) {
        return Native.stampFormat(takenAt, lat, lon, hasGps, format);
    }

    static boolean imperial(Context context) {
        return prefs(context).getBoolean("imperial", false);
    }

    static boolean setImperial(Context context, boolean imperial) {
        return prefs(context).edit()
                .putBoolean("imperial", imperial).commit();
    }

    /** True = SiteCam's own Camera2 screen; false = system camera app. */
    static boolean inAppCamera(Context context) {
        return prefs(context).getBoolean("in_app_camera", true);
    }

    static boolean setInAppCamera(Context context, boolean inApp) {
        return prefs(context).edit()
                .putBoolean("in_app_camera", inApp).commit();
    }

    static boolean cameraGrid(Context context) {
        return prefs(context).getBoolean("camera_grid", true);
    }

    static boolean setCameraGrid(Context context, boolean grid) {
        return prefs(context).edit()
                .putBoolean("camera_grid", grid).commit();
    }

    static boolean onboardingDone(Context context) {
        return prefs(context).getBoolean("onboarding_done", false);
    }

    static boolean setOnboardingDone(Context context) {
        return prefs(context).edit()
                .putBoolean("onboarding_done", true)
                .remove("onboarding_page").commit();
    }

    /** Tour page to resume on after process death (first run only). */
    static int onboardingPage(Context context) {
        return prefs(context).getInt("onboarding_page", 0);
    }

    static void setOnboardingPage(Context context, int page) {
        prefs(context).edit().putInt("onboarding_page",
                Math.max(0, page)).commit();
    }
}
