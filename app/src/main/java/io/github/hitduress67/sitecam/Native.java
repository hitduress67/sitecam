package io.github.hitduress67.sitecam;

/** JNI bridge to the Rust core (libsitecam.so). */
public final class Native {
    static {
        System.loadLibrary("sitecam");
    }

    private Native() {}

    public static native String version();

    /** Stamp line for a capture: UTC date/time + coordinates (or "no GPS"). */
    public static native String stamp(long takenAtSeconds, double lat, double lon, boolean hasGps);

    public static native String sha256Hex(byte[] data);

    /** Self-contained HTML report for a project JSON document. */
    public static native String reportHtml(String projectJson);

    /**
     * AWS Signature Version 4 Authorization header for an S3-compatible
     * request (signed headers: host, x-amz-content-sha256, x-amz-date).
     * The secret key is used in memory only and never logged.
     */
    public static native String sigv4Authorization(String method, String host,
            String canonicalUri, String region, String accessKey, String secretKey,
            String payloadSha256Hex, String amzDate, String date);

    /** Server layout key: {@code <Project>/<YYYY-MM-DD>/<file>}. */
    public static native String uploadKey(String projectName, long takenAtSeconds,
            String fileName);
}
