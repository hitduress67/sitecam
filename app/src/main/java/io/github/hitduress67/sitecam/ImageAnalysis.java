package io.github.hitduress67.sitecam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;

/**
 * On-device photo analysis: the shell decodes a downscaled copy
 * of the image to grayscale pixels and the Rust core computes
 * sharpness (Laplacian variance), exposure and perceptual hashes
 * (dHash/aHash). Results are stored on the capture
 * (phash/ahash/sharpness in project.json + sidecar) so blur
 * warnings, near-duplicate grouping and summaries work offline
 * and sync with the project. No image ever leaves the phone for
 * analysis.
 */
final class ImageAnalysis {
    /** Long edge of the grayscale raster sent to the core. */
    private static final int ANALYSIS_EDGE = 128;

    private ImageAnalysis() {}

    /**
     * Analyse an image file. Returns the core's analysis JSON
     * ({sharpness, blurry, exposure, phash, ahash, ...}) or null
     * when the file cannot be decoded as an image.
     */
    static JSONObject analyseFile(File file) {
        if (file == null || !file.isFile() || file.length() == 0) {
            return null;
        }
        Bitmap bitmap = decodeDownscaled(file);
        if (bitmap == null) return null;
        try {
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            if (width < 3 || height < 3) return null;
            int[] argb = new int[width * height];
            bitmap.getPixels(argb, 0, width, 0, 0, width, height);
            byte[] gray = new byte[width * height];
            for (int i = 0; i < argb.length; i++) {
                int pixel = argb[i];
                // Rec. 601 luma, integer arithmetic.
                int luma = (299 * Color.red(pixel)
                        + 587 * Color.green(pixel)
                        + 114 * Color.blue(pixel)) / 1000;
                gray[i] = (byte) luma;
            }
            JSONObject analysis = new JSONObject(
                    Native.analyseImageJson(gray, width, height));
            return analysis.has("error") ? null : analysis;
        } catch (Exception e) {
            return null;
        } finally {
            bitmap.recycle();
        }
    }

    /**
     * Decode with EXIF orientation applied (so a portrait photo
     * hashes as the scene the user saw, not the sensor raster),
     * then scale to ANALYSIS_EDGE on the long edge so sharpness
     * scores are comparable between captures.
     */
    private static Bitmap decodeDownscaled(File file) {
        Bitmap decoded = PhotoFiles.decodeDownsampled(
                file, ANALYSIS_EDGE * 2);
        if (decoded == null) return null;
        int longest = Math.max(decoded.getWidth(), decoded.getHeight());
        if (longest <= ANALYSIS_EDGE) return decoded;
        float scale = (float) ANALYSIS_EDGE / longest;
        int width = Math.max(3, Math.round(decoded.getWidth() * scale));
        int height = Math.max(3, Math.round(decoded.getHeight() * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(
                decoded, width, height, true);
        if (scaled != decoded) decoded.recycle();
        return scaled;
    }

    /** Copy analysis fields onto a capture JSON object. */
    static void putAnalysis(JSONObject capture, JSONObject analysis) {
        if (capture == null || analysis == null) return;
        try {
            capture.put("phash", analysis.optString("phash"));
            capture.put("ahash", analysis.optString("ahash"));
            capture.put("sharpness", analysis.optDouble("sharpness"));
        } catch (Exception ignored) {
        }
    }

    /** True for captures that are still images we can analyse. */
    static boolean isAnalysable(JSONObject capture) {
        String kind = capture.optString("kind");
        if ("video".equals(kind)) return false;
        String name = capture.optString("file_name")
                .toLowerCase(java.util.Locale.US);
        return !name.endsWith(".mp4") && !name.endsWith(".mov");
    }

    /**
     * Analyse one capture's image and store phash/ahash/sharpness
     * on it. Analyses the original when present (the stamped copy
     * would hash the burned-in text, not the scene); falls back
     * to the display file after original cleanup. Returns the
     * analysis, or null when there is nothing analysable.
     * Call off the UI thread.
     */
    static JSONObject analyseAndStore(Context context, String projectId,
                                      JSONObject capture) {
        if (!isAnalysable(capture)) return null;
        File dir = ProjectStore.projectDir(context, projectId);
        File original = ProjectStore.childFile(
                dir, capture.optString("file_name"));
        File target = original.isFile() ? original
                : ProjectStore.displayFile(context, projectId, capture);
        JSONObject analysis = analyseFile(target);
        if (analysis == null) return null;
        try {
            // Derived metadata, not a user edit: saveRaw keeps
            // updated_at untouched so backfilling hashes for old
            // captures cannot win sync last-write-wins over real
            // edits from another phone (same rule as ActivityLog).
            synchronized (ProjectStore.LOCK) {
                JSONObject project = ProjectStore.load(context, projectId);
                JSONObject stored = ProjectStore.findCapture(
                        project, capture.optString("id"));
                if (stored != null) {
                    putAnalysis(stored, analysis);
                    ProjectStore.saveRaw(context, project);
                    ProjectStore.writeSidecar(context, projectId, stored);
                }
            }
        } catch (Exception ignored) {
            // Analysis is advisory; failing to store it must not
            // fail the capture flow that triggered it.
        }
        return analysis;
    }

    /**
     * Analyse every capture that has no stored hash yet, across
     * all projects, so near-duplicate grouping sees old captures
     * too. Returns how many were newly analysed. Call off the UI
     * thread; each image is decoded downscaled, one at a time.
     */
    static int ensureAnalysedAll(Context context) {
        int analysed = 0;
        for (JSONObject project : ProjectStore.allProjects(context)) {
            String projectId = project.optString("id");
            JSONArray captures = project.optJSONArray("captures");
            if (captures == null) continue;
            for (int i = 0; i < captures.length(); i++) {
                JSONObject capture = captures.optJSONObject(i);
                if (capture == null
                        || !capture.optString("phash").trim().isEmpty()) {
                    continue;
                }
                if (analyseAndStore(context, projectId, capture) != null) {
                    analysed++;
                }
            }
        }
        return analysed;
    }

    /**
     * File name of the closest earlier capture in the project by
     * perceptual hash (within the core's near-duplicate distance
     * of 6 bits), or null. Used for the "looks like an earlier
     * capture" warning right after a photo is saved.
     */
    static String nearestMatch(JSONObject project, String phash,
                               String excludeCaptureId) {
        long target;
        try {
            if (phash == null || phash.trim().length() != 16) return null;
            target = Long.parseUnsignedLong(phash.trim(), 16);
        } catch (Exception e) {
            return null;
        }
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null) return null;
        String bestName = null;
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject other = captures.optJSONObject(i);
            if (other == null
                    || other.optString("id").equals(excludeCaptureId)) {
                continue;
            }
            String otherHash = other.optString("phash").trim();
            if (otherHash.length() != 16) continue;
            try {
                int distance = Long.bitCount(target
                        ^ Long.parseUnsignedLong(otherHash, 16));
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestName = other.optString("file_name");
                }
            } catch (Exception ignored) {
            }
        }
        return bestDistance <= 6 ? bestName : null;
    }

    /** Human verdict line for an analysis, honest about limits. */
    static String describe(JSONObject analysis) {
        if (analysis == null) return "Could not analyse this image.";
        StringBuilder out = new StringBuilder();
        double sharpness = analysis.optDouble("sharpness");
        if (analysis.optBoolean("blurry")) {
            out.append("⚠ This photo may be blurry or very low "
                    + "detail (sharpness score ")
                    .append(Math.round(sharpness))
                    .append("). Consider retaking it while you are "
                            + "still on site.");
        } else {
            out.append("Sharpness looks fine (score ")
                    .append(Math.round(sharpness)).append(").");
        }
        String exposure = analysis.optString("exposure");
        if ("dark".equals(exposure)) {
            out.append("\nIt also looks very dark.");
        } else if ("bright".equals(exposure)) {
            out.append("\nIt also looks very bright / blown out.");
        }
        out.append("\nOn-device check only — a plain wall scores "
                + "low even when perfectly in focus.");
        return out.toString();
    }
}
