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

    // Type-tolerant getters: a value stored under the wrong type
    // (older version, restored/hand-edited prefs) made every
    // getBoolean/getString throw ClassCastException — including
    // onboardingDone() on the startup path, i.e. a crash loop
    // with no way into settings to fix it. Wrong type = default;
    // the next setter overwrites it with the right type.
    private static boolean getBool(Context context, String key,
                                   boolean fallback) {
        if (context == null) return fallback;
        try {
            return prefs(context).getBoolean(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private static boolean putBool(Context context, String key,
                                   boolean value) {
        if (context == null) return false;
        try {
            return prefs(context).edit()
                    .putBoolean(key, value).commit();
        } catch (Exception e) {
            return false;
        }
    }

    static String stampFormat(Context context) {
        if (context == null) return "datetime_gps";
        String format;
        try {
            format = prefs(context).getString("stamp_format",
                    "datetime_gps");
        } catch (ClassCastException e) {
            return "datetime_gps";
        }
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
        if (!known || context == null) return false;
        try {
            return prefs(context).edit()
                    .putString("stamp_format", format).commit();
        } catch (Exception e) {
            return false;
        }
    }

    /** Stamp text in the user's chosen format (Rust core formats it). */
    static String stamp(Context context, long takenAt, double lat, double lon,
                        boolean hasGps) {
        return stampWithFormat(stampFormat(context), takenAt, lat, lon,
                hasGps);
    }

    /**
     * Stamp with a format the caller already read. The photo grid
     * stamps every cell; re-reading the preference per cell was
     * pointless work on the UI thread.
     */
    static String stampWithFormat(String format, long takenAt, double lat,
                                  double lon, boolean hasGps) {
        String known = "datetime_gps";
        for (String candidate : STAMP_FORMATS) {
            if (candidate.equals(format)) known = candidate;
        }
        boolean gps = hasGps && Double.isFinite(lat)
                && Double.isFinite(lon)
                && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
        try {
            String stamped = Native.stampFormat(takenAt, lat, lon,
                    gps, known);
            if (stamped != null && !stamped.isEmpty()) return stamped;
        } catch (Throwable ignored) {
            // Native library unavailable/failed: a plain Java stamp
            // beats crashing the grid/camera that asked for one.
        }
        return fallbackStamp(known, takenAt, lat, lon, gps);
    }

    private static String fallbackStamp(String format, long takenAt,
                                        double lat, double lon,
                                        boolean hasGps) {
        java.text.SimpleDateFormat date =
                new java.text.SimpleDateFormat("yyyy-MM-dd",
                        java.util.Locale.US);
        java.text.SimpleDateFormat dateTime =
                new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        java.util.Locale.US);
        java.util.Date when = new java.util.Date(
                Math.max(0, takenAt) * 1000L);
        String gps = hasGps ? String.format(java.util.Locale.US,
                "%.6f, %.6f", lat, lon) : "";
        switch (format) {
            case "date_gps":
                return gps.isEmpty() ? date.format(when)
                        : date.format(when) + " " + gps;
            case "datetime":
                return dateTime.format(when);
            case "date":
                return date.format(when);
            case "gps":
                return gps.isEmpty() ? dateTime.format(when) : gps;
            default:
                return gps.isEmpty() ? dateTime.format(when)
                        : dateTime.format(when) + " " + gps;
        }
    }

    static boolean imperial(Context context) {
        return getBool(context, "imperial", false);
    }

    static boolean setImperial(Context context, boolean imperial) {
        return putBool(context, "imperial", imperial);
    }

    /** True = SiteCam's own Camera2 screen; false = system camera app. */
    static boolean inAppCamera(Context context) {
        return getBool(context, "in_app_camera", true);
    }

    static boolean setInAppCamera(Context context, boolean inApp) {
        return putBool(context, "in_app_camera", inApp);
    }

    static boolean cameraGrid(Context context) {
        return getBool(context, "camera_grid", true);
    }

    static boolean setCameraGrid(Context context, boolean grid) {
        return putBool(context, "camera_grid", grid);
    }

    // ---- camera (1.8.0 redesign) ----

    /** Flash cycle state: 0 off, 1 on, 2 auto, 3 torch. */
    static int cameraFlashMode(Context context) {
        if (context == null) return 0;
        try {
            int mode = prefs(context).getInt("camera_flash_mode", 0);
            return mode >= 0 && mode <= 3 ? mode : 0;
        } catch (ClassCastException e) {
            return 0;
        }
    }

    static boolean setCameraFlashMode(Context context, int mode) {
        if (context == null || mode < 0 || mode > 3) return false;
        try {
            return prefs(context).edit()
                    .putInt("camera_flash_mode", mode).commit();
        } catch (Exception e) {
            return false;
        }
    }

    /** True = 16:9 photo capture; false = native 4:3 (full sensor). */
    static boolean cameraAspect169(Context context) {
        return getBool(context, "camera_aspect_169", false);
    }

    static boolean setCameraAspect169(Context context, boolean wide) {
        return putBool(context, "camera_aspect_169", wide);
    }

    /** Volume keys act as the shutter (default on, like stock cameras). */
    static boolean cameraVolumeCapture(Context context) {
        return getBool(context, "camera_volume_capture", true);
    }

    static boolean setCameraVolumeCapture(Context context, boolean on) {
        return putBool(context, "camera_volume_capture", on);
    }

    /** Burn the date/time/GPS stamp into a copy of each photo. */
    static boolean stampEnabled(Context context) {
        return getBool(context, "stamp_enabled", true);
    }

    static boolean setStampEnabled(Context context, boolean on) {
        return putBool(context, "stamp_enabled", on);
    }

    static boolean onboardingDone(Context context) {
        return getBool(context, "onboarding_done", false);
    }

    static boolean setOnboardingDone(Context context) {
        if (context == null) return false;
        try {
            return prefs(context).edit()
                    .putBoolean("onboarding_done", true)
                    .remove("onboarding_page").commit();
        } catch (Exception e) {
            return false;
        }
    }

    /** Tour page to resume on after process death (first run only). */
    static int onboardingPage(Context context) {
        if (context == null) return 0;
        try {
            int page = prefs(context).getInt("onboarding_page", 0);
            return Math.max(0, Math.min(100, page));
        } catch (ClassCastException e) {
            return 0;
        }
    }

    static void setOnboardingPage(Context context, int page) {
        if (context == null) return;
        // apply(), not commit(): this runs on every tour swipe on
        // the UI thread and only resumes a first-run tour; the
        // durable choices above keep commit() + honest failure.
        prefs(context).edit().putInt("onboarding_page",
                Math.max(0, Math.min(100, page))).apply();
    }
}
