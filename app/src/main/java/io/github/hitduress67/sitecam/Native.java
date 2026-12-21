package io.github.hitduress67.sitecam;

/** JNI bridge to the Rust core (libsitecam.so). */
public final class Native {
    static {
        System.loadLibrary("sitecam");
    }

    private Native() {}

    public static native String version();

    /** Snap a lens focal ratio to a stock-camera step (0.5/1/3). */
    public static native double snapZoomRatio(double ratio);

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

    /** Crew ids @mentioned in a comment body (crew JSON array in). */
    public static native String mentionsJson(String body, String crewJson);

    /** Sync decision: up_to_date|push|pull|conflict_push_wins|conflict_pull_wins. */
    public static native String syncDecision(String localHash, String remoteHash,
            String lastSyncedHash, long localUpdatedAt, long remoteUpdatedAt);

    public static native String conflictFileName(String base, long at, String author);

    /** {"ok":true} or {"ok":false,"error":...} for a zip entry list. */
    public static native String zipValidationJson(String entriesJson, String kind);

    /** Integrity summary JSON for a project + {file_name: sha256} map. */
    public static native String integrityReportJson(String projectJson, String hashesJson);

    /** RemoteEntry JSON array parsed from a WebDAV PROPFIND body. */
    public static native String webdavListingJson(String xml);

    /** RemoteEntry JSON array parsed from an S3 ListObjectsV2 body. */
    public static native String s3ListingJson(String xml);

    /** SigV4 Authorization with a canonical query string (S3 listing). */
    public static native String sigv4AuthorizationQuery(String method, String host,
            String canonicalUri, String canonicalQuery, String region,
            String accessKey, String secretKey, String payloadSha256Hex,
            String amzDate, String date);

    /** Shareable URL of a file on the user's own server. */
    public static native String serverFileUrl(String serverType, String endpoint,
            String bucket, String key);

    public static native String formatBytes(long bytes);

    public static native String initials(String name);

    /** Stamp in a chosen format (0.6.0): datetime_gps|date_gps|datetime|date|gps. */
    public static native String stampFormat(long takenAtSeconds, double lat,
            double lon, boolean hasGps, String format);

    /** Ranked search hits JSON across a JSON array of projects (0.6.0). */
    public static native String searchJson(String projectsJson, String query);

    /** Capture ids passing a filter JSON object, in sort order (0.6.0). */
    public static native String filterCaptureIdsJson(String projectJson,
            String filterJson);

    /** Duplicate groups (same SHA-256) across projects JSON (0.6.0). */
    public static native String duplicatesJson(String projectsJson);

    /** "1.24 km \u00b7 NE (45\u00b0)" or "" for invalid coords (0.6.0). */
    public static native String distanceBearing(double lat1, double lon1,
            double lat2, double lon2, boolean imperial);

    /** Salted iterated SHA-256 of an app-lock PIN (0.6.0). */
    public static native String hashPin(String pin, String saltHex);

    public static native boolean verifyPin(String pin, String saltHex,
            String expectedHex);
    /** Two-hash sync decision (local/remote hashes at last sync). */
    public static native String syncDecisionState(String localHash, String remoteHash,
            String lastLocalHash, String lastRemoteHash,
            long localUpdatedAt, long remoteUpdatedAt);

    // ----- integrations & on-device analysis -----

    /** Captures of one project as CSV ("" on bad project JSON). */
    public static native String capturesCsv(String projectJson);

    /** One row per project as CSV. */
    public static native String projectsCsv(String projectsJson, long nowSeconds);

    /** Versioned JSON export envelope for one project ("" on error). */
    public static native String exportJson(String projectJson, long exportedAtSeconds);

    /** All-day .ics deadline event, or "" when no valid due date. */
    public static native String deadlineIcs(String projectJson, long dtstampSeconds);

    /** "" when the webhook URL is usable, else the problem. */
    public static native String webhookUrlError(String url);

    /**
     * Fully built webhook POST as JSON: {ok,url,method,headers,body}
     * or {ok:false,error}. The secret only signs the body
     * (HMAC-SHA256 header); it is never sent.
     */
    public static native String webhookRequestJson(String url, String event,
            String projectId, String projectName, String detail,
            String fileName, long occurredAtSeconds, String secret);

    /**
     * Analyse downscaled grayscale pixels (row-major luminance
     * bytes): {sharpness,blurry,exposure,phash,ahash,...} JSON or
     * {"error":...}. Computed on-device in the core.
     */
    public static native String analyseImageJson(byte[] pixels,
            long width, long height);

    /** Near-duplicate groups (dHash) across projects JSON. */
    public static native String nearDuplicatesJson(String projectsJson,
            long maxDistance);

    /** [{tag,reason}] auto-tag suggestions for one capture. */
    public static native String suggestTagsJson(String projectJson,
            String captureId);

    /** Generated project summary JSON, including shareable text. */
    public static native String projectSummaryJson(String projectJson,
            long nowSeconds);
}
