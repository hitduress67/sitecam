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
    static String stampedName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            return fileName.substring(0, dot) + "_stamped" + fileName.substring(dot);
        }
        return fileName + "_stamped.jpg";
    }

    private static String derivedName(String fileName, String suffix, String ext) {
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
        Bitmap out = Bitmap.createBitmap(source.getWidth(), source.getHeight(),
                Bitmap.Config.ARGB_8888);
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

    static boolean writeJpeg(Bitmap bitmap, File file, int quality) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            return bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    && file.exists() && file.length() > 0;
        } catch (Exception e) {
            file.delete();
            return false;
        }
    }

    /**
     * Decode downsampled so the longest side is about {@code maxDim},
     * applying EXIF orientation. Null if the file cannot be decoded.
     */
    static Bitmap decodeDownsampled(File file, int maxDim) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
        if (bitmap == null) return null;
        return applyExifOrientation(file, bitmap);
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

    /** A representative frame from a video, downsampled. Null on failure. */
    static Bitmap videoFrame(File file, int maxDim) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            Bitmap frame;
            if (Build.VERSION.SDK_INT >= 27) {
                frame = retriever.getScaledFrameAtTime(0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxDim, maxDim);
            } else {
                frame = retriever.getFrameAtTime(0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
            if (frame == null) return null;
            int longest = Math.max(frame.getWidth(), frame.getHeight());
            if (longest > maxDim) {
                float ratio = (float) maxDim / longest;
                Bitmap scaled = Bitmap.createScaledBitmap(frame,
                        Math.round(frame.getWidth() * ratio),
                        Math.round(frame.getHeight() * ratio), true);
                if (scaled != frame) frame.recycle();
                return scaled;
            }
            return frame;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Write a stamped copy of {@code original} to {@code stamped}: the
     * photo (downsampled to at most 2560px on the long side) with a
     * translucent bar along the bottom carrying {@code stampText}.
     * Returns false, leaving no partial file, if anything fails.
     */
    static boolean burnStamp(File original, File stamped, String stampText) {
        Bitmap decoded = decodeDownsampled(original, 2560);
        if (decoded == null) return false;
        Bitmap canvasBitmap = decoded.copy(Bitmap.Config.ARGB_8888, true);
        if (decoded != canvasBitmap) decoded.recycle();
        if (canvasBitmap == null) return false;
        try {
            int width = canvasBitmap.getWidth();
            int height = canvasBitmap.getHeight();
            Canvas canvas = new Canvas(canvasBitmap);

            Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
            text.setColor(Color.WHITE);
            text.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            float pad = Math.max(16f, width * 0.02f);
            float size = Math.max(24f, width / 30f);
            text.setTextSize(size);
            while (text.measureText(stampText) > width - 2 * pad && size > 14f) {
                size *= 0.92f;
                text.setTextSize(size);
            }

            float barHeight = size * 2.2f;
            float barTop = height - barHeight;
            Paint bar = new Paint();
            bar.setColor(Color.argb(175, 0, 0, 0));
            canvas.drawRect(0, barTop, width, height, bar);
            Paint accent = new Paint();
            accent.setColor(Color.rgb(0xE0, 0x8A, 0x3C));
            canvas.drawRect(0, barTop, width, barTop + Math.max(3f, size / 10f), accent);
            float baseline = barTop + (barHeight + size * 0.7f) / 2f;
            canvas.drawText(stampText, pad, baseline, text);

            try (FileOutputStream out = new FileOutputStream(stamped)) {
                if (!canvasBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                    stamped.delete();
                    return false;
                }
            }
            return stamped.exists() && stamped.length() > 0;
        } catch (Exception e) {
            stamped.delete();
            return false;
        } finally {
            canvasBitmap.recycle();
        }
    }
}
