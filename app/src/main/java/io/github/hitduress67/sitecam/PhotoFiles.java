package io.github.hitduress67.sitecam;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Photo decoding and the burned-in stamp. The original file is never
 * touched: the stamp is drawn into a separate JPEG copy.
 */
final class PhotoFiles {
    private PhotoFiles() {}

    /** IMG_1.jpg -> IMG_1_stamped.jpg (mirrors the Rust core helper). */
    private static String baseName(String fileName) {
        if (fileName == null) return "capture.jpg";
        int slash = Math.max(fileName.lastIndexOf('/'),
                fileName.lastIndexOf('\\'));
        if (slash >= 0) fileName = fileName.substring(slash + 1);
        return fileName.isEmpty() || ".".equals(fileName)
                || "..".equals(fileName) ? "capture.jpg" : fileName;
    }

    static String stampedName(String fileName) {
        fileName = baseName(fileName);
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            return fileName.substring(0, dot) + "_stamped" + fileName.substring(dot);
        }
        return fileName + "_stamped.jpg";
    }

    private static String derivedName(String fileName, String suffix, String ext) {
        fileName = baseName(fileName);
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) return fileName.substring(0, dot) + suffix + "." + ext;
        return fileName + suffix + "." + ext;
    }

    static String markupName(String fileName) {
        return derivedName(fileName, "_markup", "jpg");
    }

    static String scanName(String fileName) {
        return derivedName(fileName, "_scan", "jpg");
    }

    static String voiceName(String fileName) {
        return derivedName(fileName, "_voice", "m4a");
    }

    /**
     * Document enhancement: grayscale + contrast stretch, drawn into a
     * new bitmap. The source is left untouched.
     */
    static Bitmap enhanceDocument(Bitmap source) {
        if (source == null || source.isRecycled()) return null;
        Bitmap out;
        try {
            out = Bitmap.createBitmap(source.getWidth(), source.getHeight(),
                    Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError e) {
            return null;
        }
        Canvas canvas = new Canvas(out);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        android.graphics.ColorMatrix matrix = new android.graphics.ColorMatrix();
        matrix.setSaturation(0f);
        // Contrast 1.45 around mid-grey, slight brightness lift.
        android.graphics.ColorMatrix contrast = new android.graphics.ColorMatrix(
                new float[]{
                        1.45f, 0, 0, 0, -52f,
                        0, 1.45f, 0, 0, -52f,
                        0, 0, 1.45f, 0, -52f,
                        0, 0, 0, 1, 0});
        matrix.postConcat(contrast);
        paint.setColorFilter(new android.graphics.ColorMatrixColorFilter(matrix));
        canvas.drawBitmap(source, 0, 0, paint);
        return out;
    }

    /**
     * Write via a temp file + rename, so a failed re-write (markup,
     * scan, re-stamp) never truncates the previous good copy, and a
     * failed first write leaves no partial file behind.
     */
    static boolean writeJpeg(Bitmap bitmap, File file, int quality) {
        if (bitmap == null || file == null || bitmap.isRecycled()) return false;
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        File temp = new File(parent, file.getName() + ".tmp-"
                + System.nanoTime());
        try (FileOutputStream out = new FileOutputStream(temp)) {
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                temp.delete();
                return false;
            }
            out.getFD().sync();
        } catch (Exception e) {
            temp.delete();
            return false;
        }
        if (temp.length() == 0 || !temp.renameTo(file)) {
            temp.delete();
            return false;
        }
        return file.exists() && file.length() > 0;
    }

    /**
     * Decode downsampled so the longest side is about {@code maxDim},
     * applying EXIF orientation. Null if the file cannot be decoded.
     */
    static Bitmap decodeDownsampled(File file, int maxDim) {
        return decodeDownsampled(file, maxDim, false);
    }

    /**
     * As above; {@code mutable} asks for a bitmap the caller can
     * draw into (stamp burn-in), avoiding a second full-size copy
     * — at 2560px that copy was another ~20 MB held alongside the
     * decode. The result is not guaranteed mutable (EXIF rotation
     * may produce an immutable bitmap); check isMutable().
     */
    static Bitmap decodeDownsampled(File file, int maxDim, boolean mutable) {
        return decodeDownsampled(file, maxDim, mutable, null);
    }

    /**
     * As above with a preferred config. RGB_565 halves thumbnail
     * memory (and doubles how many fit in ThumbCache) for opaque
     * photos; callers that draw into or save the bitmap must not
     * use it.
     */
    static Bitmap decodeDownsampled(File file, int maxDim, boolean mutable,
                                    Bitmap.Config config) {
        if (file == null || maxDim <= 0 || !file.exists()) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        // Sample so the decoded long side lands near maxDim (at
        // most ~1.33x it). The textbook >= maxDim loop decoded a
        // 5000px photo at full size for a 2560 cap — an OOM risk
        // in markup/viewer on large-sensor phones.
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        int sample = 1;
        while (sample < 1024
                && longest / (sample * 2) >= maxDim * 3 / 4) {
            sample *= 2;
        }
        // Bound total pixels, not just the long side: a near-square
        // photo could otherwise decode to ~1.5*maxDim on BOTH sides
        // (3840x3840 = 59 MB at the 2560 markup/document cap, before
        // the copy those screens make). Halving until the area fits
        // maxDim^2 keeps a 4:3/16:9 photo at full target size and
        // only trims square-ish images, which are the OOM risk.
        long pixelBudget = (long) maxDim * maxDim;
        while (sample < 1024
                && (long) (bounds.outWidth / sample)
                        * (bounds.outHeight / sample) > pixelBudget
                && longest / (sample * 2) >= maxDim / 2) {
            sample *= 2;
        }
        // Under memory pressure a smaller decode beats a crash:
        // retry at half size, then quarter, before giving up.
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample << attempt;
                opts.inMutable = mutable;
                if (config != null) opts.inPreferredConfig = config;
                Bitmap bitmap = BitmapFactory.decodeFile(
                        file.getAbsolutePath(), opts);
                if (bitmap == null) return null;
                bitmap = applyExifOrientation(file, bitmap);
                // Small targets (thumbnails/PDF cells) can land up to
                // ~1.5x maxDim from power-of-two sampling: a 500px
                // thumb in a 360px cell wastes ~1.9x the cache bytes
                // and draw bandwidth. Scale those exactly; the
                // transient second bitmap is tiny at this size.
                // Large targets keep the sampled size (a second
                // 2048px+ copy is exactly the peak we avoid).
                int decodedLongest = Math.max(bitmap.getWidth(),
                        bitmap.getHeight());
                if (maxDim <= 720 && decodedLongest > maxDim) {
                    try {
                        float ratio = (float) maxDim / decodedLongest;
                        Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                                Math.max(1, Math.round(
                                        bitmap.getWidth() * ratio)),
                                Math.max(1, Math.round(
                                        bitmap.getHeight() * ratio)), true);
                        if (scaled != bitmap) bitmap.recycle();
                        bitmap = scaled;
                    } catch (OutOfMemoryError e) {
                        // Keep the sampled bitmap; it is usable.
                    }
                }
                return bitmap;
            } catch (OutOfMemoryError e) {
                if (attempt == 2) return null;
            }
        }
        return null;
    }

    private static Bitmap applyExifOrientation(File file, Bitmap bitmap) {
        try {
            int orientation = new ExifInterface(file.getAbsolutePath())
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL);
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_ROTATE_90:
                    matrix.postRotate(90);
                    break;
                case ExifInterface.ORIENTATION_ROTATE_180:
                    matrix.postRotate(180);
                    break;
                case ExifInterface.ORIENTATION_ROTATE_270:
                    matrix.postRotate(270);
                    break;
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                    matrix.postScale(-1, 1);
                    break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                    matrix.postScale(1, -1);
                    break;
                case ExifInterface.ORIENTATION_TRANSPOSE:
                    matrix.postRotate(90);
                    matrix.postScale(-1, 1);
                    break;
                case ExifInterface.ORIENTATION_TRANSVERSE:
                    matrix.postRotate(270);
                    matrix.postScale(-1, 1);
                    break;
                default:
                    return bitmap;
            }
            Bitmap rotated = Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (rotated != bitmap) bitmap.recycle();
            return rotated;
        } catch (Exception e) {
            return bitmap;
        }
    }

    /** Duration of a video file in ms, or 0 if unreadable/corrupt
     *  (e.g. a recording stopped before the moov atom was written). */
    static long videoDurationMs(File file) {
        if (file == null || !file.exists() || file.length() == 0) return 0;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String duration = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            return duration == null ? 0
                    : Math.max(0L, Long.parseLong(duration));
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** A representative frame from a video, downsampled. Null on failure. */
    static Bitmap videoFrame(File file, int maxDim) {
        if (file == null || maxDim <= 0 || !file.exists()) return null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            // A frame ~1s in (or halfway for very short clips) is
            // rarely the black/fade first frame.
            long durationMs = 0;
            try {
                String d = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durationMs = Long.parseLong(d);
            } catch (Exception ignored) {
            }
            long atUs = Math.max(0L,
                    Math.min(1_000_000L, durationMs * 500L));
            Bitmap frame;
            if (Build.VERSION.SDK_INT >= 27) {
                // Preserve aspect: passing maxDim for both sides
                // squashed portrait video into a square.
                int width = parseMetaInt(retriever,
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                int height = parseMetaInt(retriever,
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                int rotation = parseMetaInt(retriever,
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (rotation == 90 || rotation == 270) {
                    int swap = width;
                    width = height;
                    height = swap;
                }
                int scaledW = maxDim;
                int scaledH = maxDim;
                if (width > 0 && height > 0) {
                    float ratio = Math.min(1f, (float) maxDim
                            / Math.max(width, height));
                    scaledW = Math.max(1, Math.round(width * ratio));
                    scaledH = Math.max(1, Math.round(height * ratio));
                }
                frame = retriever.getScaledFrameAtTime(atUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        scaledW, scaledH);
            } else {
                frame = retriever.getFrameAtTime(atUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            int longest = Math.max(frame.getWidth(), frame.getHeight());
            if (longest > maxDim) {
                float ratio = (float) maxDim / longest;
                Bitmap scaled = Bitmap.createScaledBitmap(frame,
                        Math.max(1, Math.round(frame.getWidth() * ratio)),
                        Math.max(1, Math.round(frame.getHeight() * ratio)), true);
                if (scaled != frame) frame.recycle();
                return scaled;
            }
            return frame;
        } catch (Exception | OutOfMemoryError e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static int parseMetaInt(MediaMetadataRetriever retriever, int key) {
        try {
            String value = retriever.extractMetadata(key);
            return value == null ? 0 : Integer.parseInt(value);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Write a stamped copy of {@code original} to {@code stamped}: the
     * photo (downsampled to at most 2560px on the long side) with a
     * translucent bar along the bottom carrying {@code stampText}.
     * Returns false, leaving no partial file, if anything fails.
     */
    static boolean burnStamp(File original, File stamped, String stampText) {
        if (original == null || stamped == null) return false;
        if (stampText == null) stampText = "";
        Bitmap decoded = decodeDownsampled(original, 2560, true);
        if (decoded == null) return false;
        // Draw into the decode itself when it is mutable (the
        // common no-rotation case); copy only when EXIF rotation
        // handed back an immutable bitmap.
        Bitmap canvasBitmap = decoded.isMutable() ? decoded
                : decoded.copy(Bitmap.Config.ARGB_8888, true);
        if (decoded != canvasBitmap) decoded.recycle();
        if (canvasBitmap == null) return false;
        try {
            int width = canvasBitmap.getWidth();
            int height = canvasBitmap.getHeight();
            Canvas canvas = new Canvas(canvasBitmap);

            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(Color.WHITE);
            text.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            float pad = Math.min(Math.max(16f, width * 0.02f),
                    Math.max(1f, width / 4f));
            float size = Math.min(Math.max(24f, width / 30f),
                    Math.max(10f, height / 4f));
            text.setTextSize(size);
            while (text.measureText(stampText) > width - 2 * pad && size > 14f) {
                size *= 0.92f;
                text.setTextSize(size);
            }
            if (text.measureText(stampText) > width - 2 * pad) {
                // Still too wide at minimum size: ellipsise rather
                // than run off the edge of the photo.
                stampText = android.text.TextUtils.ellipsize(stampText,
                        new android.text.TextPaint(text),
                        width - 2 * pad,
                        android.text.TextUtils.TruncateAt.END).toString();
            }

            float barHeight = Math.min(height, size * 2.2f);
            float barTop = Math.max(0f, height - barHeight);
            Paint bar = new Paint();
            bar.setColor(Color.argb(175, 0, 0, 0));
            canvas.drawRect(0, barTop, width, height, bar);
            Paint accent = new Paint();
            accent.setColor(Color.rgb(0xE0, 0x8A, 0x3C));
            canvas.drawRect(0, barTop, width, barTop + Math.max(3f, size / 10f), accent);
            float baseline = barTop + (barHeight + size * 0.7f) / 2f;
            canvas.drawText(stampText, pad, baseline, text);

            return writeJpeg(canvasBitmap, stamped, 90);
        } catch (Exception | OutOfMemoryError e) {
            return false;
        } finally {
            canvasBitmap.recycle();
        }
    }
}
