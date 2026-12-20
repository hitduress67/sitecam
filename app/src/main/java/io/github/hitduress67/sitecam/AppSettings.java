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

    static void setStampFormat(Context context, String format) {
        prefs(context).edit().putString("stamp_format", format).apply();
    }

    /** Stamp text in the user's chosen format (Rust core formats it). */
    static String stamp(Context context, long takenAt, double lat, double lon,
                        boolean hasGps) {
        return Native.stampFormat(takenAt, lat, lon, hasGps, stampFormat(context));
    }

    static boolean imperial(Context context) {
        return prefs(context).getBoolean("imperial", false);
    }

    static void setImperial(Context context, boolean imperial) {
        prefs(context).edit().putBoolean("imperial", imperial).apply();
    }

    /** True = SiteCam's own Camera2 screen; false = system camera app. */
    static boolean inAppCamera(Context context) {
        return prefs(context).getBoolean("in_app_camera", true);
    }

    static void setInAppCamera(Context context, boolean inApp) {
        prefs(context).edit().putBoolean("in_app_camera", inApp).apply();
    }

    static boolean cameraGrid(Context context) {
        return prefs(context).getBoolean("camera_grid", true);
    }

    static void setCameraGrid(Context context, boolean grid) {
        prefs(context).edit().putBoolean("camera_grid", grid).apply();
    }

    static boolean onboardingDone(Context context) {
        return prefs(context).getBoolean("onboarding_done", false);
    }

    static void setOnboardingDone(Context context) {
        prefs(context).edit().putBoolean("onboarding_done", true).apply();
    }
}
