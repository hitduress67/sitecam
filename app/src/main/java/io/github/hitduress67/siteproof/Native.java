package io.github.hitduress67.siteproof;

/** JNI bridge to the Rust core (libsiteproof.so). */
public final class Native {
    static {
        System.loadLibrary("siteproof");
    }

    private Native() {}

    public static native String version();

    /** Stamp line for a capture: UTC date/time + coordinates (or "no GPS"). */
    public static native String stamp(long takenAtSeconds, double lat, double lon, boolean hasGps);

    public static native String sha256Hex(byte[] data);

    /** Self-contained HTML report for a project JSON document. */
    public static native String reportHtml(String projectJson);
}
