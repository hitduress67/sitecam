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

    /** HTML report with template/filter/section/branding options JSON. */
    public static native String reportHtmlOptions(String projectJson, String optionsJson);

    /** JSON array of capture ids passing the report filter (PDF parity). */
    public static native String reportCaptureIds(String projectJson, String optionsJson);

    /** Branded HTML for one estimate/invoice in a project. */
    public static native String invoiceHtml(String projectJson, String invoiceId,
            String brandingJson);

    /** Totals + validation JSON for one invoice document. */
    public static native String invoiceTotalsJson(String invoiceJson);

    /** {percent, complete, errors} JSON for one form instance. */
    public static native String formValidationJson(String formJson);

    /** Built-in form templates as a JSON array. */
    public static native String builtinTemplatesJson();

    /** Parse custom template lines; template JSON or {"error": ...}. */
    public static native String parseTemplateJson(String name, String text);

    /** Minor units for a money amount, or Long.MIN_VALUE if unparseable. */
    public static native long parseMoneyMinor(String text);

    /** Quantity in thousandths, or Long.MIN_VALUE if unparseable. */
    public static native long parseQtyMilli(String text);

    /** Percent in basis points, or Long.MIN_VALUE if unparseable. */
    public static native long parsePercentBps(String text);

    public static native String formatMoney(long minor, String currency);

    public static native String formatQty(long qtyMilli);

    /** Server layout key: {@code <Project>/<YYYY-MM-DD>/<file>}. */
    public static native String uploadKey(String projectName, long takenAtSeconds,
            String fileName);
}
