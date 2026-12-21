package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Company branding for reports and invoices: name, header colour and
 * a logo image picked by the user and stored locally (downsampled
 * PNG in filesDir/branding/). Nothing leaves the phone except inside
 * documents the user shares or uploads to their own server.
 */
final class BrandingSettings {
    String companyName = "";
    String headerColour = "#E08A3C";

    /** Serialises logo replace vs remove (rename/delete only;
     *  decoding/compressing happens outside it). */
    private static final Object LOGO_LOCK = new Object();

    private BrandingSettings() {}

    /** One-line, length-bounded company name for headers. */
    private static String cleanName(String name) {
        if (name == null) return "";
        return CrewStore.truncate(
                name.replaceAll("[\\r\\n\\t]+", " ").trim(), 200);
    }

    static BrandingSettings load(Context context) {
        BrandingSettings b = new BrandingSettings();
        if (context == null) return b;
        SharedPreferences prefs = context.getSharedPreferences(
                "branding", Context.MODE_PRIVATE);
        try {
            b.companyName = prefs.getString("company_name", "");
        } catch (ClassCastException e) {
            b.companyName = "";
        }
        try {
            b.headerColour = prefs.getString("header_colour",
                    "#E08A3C");
        } catch (ClassCastException e) {
            b.headerColour = "#E08A3C";
        }
        // Sanitise on load too: restored/hand-edited prefs bypass
        // save(), and an unbounded/multi-line name then lands in
        // every report header and describe() line.
        b.companyName = cleanName(b.companyName);
        if (validColour(b.headerColour) == null) {
            b.headerColour = "#E08A3C";
        }
        return b;
    }

    boolean save(Context context) {
        if (context == null) return false;
        companyName = cleanName(companyName);
        String valid = validColour(headerColour);
        headerColour = valid == null ? "#E08A3C" : valid;
        try {
            return context.getSharedPreferences("branding",
                    Context.MODE_PRIVATE).edit()
                    .putString("company_name", companyName)
                    .putString("header_colour", headerColour)
                    .commit();
        } catch (Exception e) {
            return false;
        }
    }

    static File logoFile(Context context) {
        // No mkdirs: hasLogo()/describe() call this on the UI
        // thread just to stat the file. Writers create the folder.
        return new File(new File(context.getFilesDir(), "branding"),
                "company_logo.png");
    }

    static boolean hasLogo(Context context) {
        if (context == null) return false;
        File f = logoFile(context);
        return f.isFile() && f.length() > 0;
    }

    /** Validated #RRGGBB, or null. */
    static String validColour(String text) {
        if (text == null) return null;
        String c = text.trim();
        if (c.length() == 7 && c.charAt(0) == '#') {
            try {
                Color.parseColor(c);
                return c.toUpperCase(java.util.Locale.ROOT);
            } catch (Exception ignored) {
                return null;
            }
        }
        return null;
    }

    int colourInt() {
        String valid = validColour(headerColour);
        return valid == null ? Ui.ACCENT : Color.parseColor(valid);
    }

    /**
     * Copy a picked image into local branding storage as a
     * downsampled PNG (longest side 1024). False if it is not a
     * decodable image or is unreasonably large.
     */
    static boolean storeLogo(Context context, Uri uri) {
        if (context == null || uri == null) return false;
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > 20 * 1024 * 1024) return false;
            }
            byte[] bytes = buf.toByteArray();
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false;
            // Decompression-bomb guard: a small file can declare
            // enormous dimensions and sampled decode still walks
            // every scanline. No logo needs >60 MP / 20000px a side.
            if (bounds.outWidth > 20000 || bounds.outHeight > 20000
                    || (long) bounds.outWidth * bounds.outHeight
                            > 60_000_000L) {
                return false;
            }
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1024) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bitmap = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.length, opts);
            if (bitmap == null) return false;
            // EXIF orientation: a rotated logo must not be stored
            // sideways.
            try {
                android.media.ExifInterface exif =
                        new android.media.ExifInterface(
                                new java.io.ByteArrayInputStream(bytes));
                int orientation = exif.getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL);
                // All eight EXIF orientations: the flip/transpose
                // ones used to be stored mirrored.
                android.graphics.Matrix matrix =
                        new android.graphics.Matrix();
                switch (orientation) {
                    case android.media.ExifInterface
                            .ORIENTATION_FLIP_HORIZONTAL:
                        matrix.postScale(-1, 1);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_ROTATE_180:
                        matrix.postRotate(180);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_FLIP_VERTICAL:
                        matrix.postScale(1, -1);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_TRANSPOSE:
                        matrix.postRotate(90);
                        matrix.postScale(-1, 1);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_ROTATE_90:
                        matrix.postRotate(90);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_TRANSVERSE:
                        matrix.postRotate(270);
                        matrix.postScale(-1, 1);
                        break;
                    case android.media.ExifInterface
                            .ORIENTATION_ROTATE_270:
                        matrix.postRotate(270);
                        break;
                    default:
                        break;
                }
                if (!matrix.isIdentity()) {
                    Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                            bitmap.getWidth(), bitmap.getHeight(),
                            matrix, true);
                    if (rotated != bitmap) {
                        bitmap.recycle();
                        bitmap = rotated;
                    }
                }
            } catch (Exception | OutOfMemoryError ignored) {
                // Keep the unrotated bitmap rather than lose the
                // logo (or crash) over orientation handling.
            }
            // Write to a temp file and rename: a failed compress
            // must not destroy the existing logo.
            File target = logoFile(context);
            File parent = target.getParentFile();
            if (parent != null) parent.mkdirs();
            File temp = new File(parent,
                    "company_logo.png.tmp-" + System.nanoTime());
            try {
                boolean ok;
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    ok = bitmap.compress(Bitmap.CompressFormat.PNG,
                            100, out);
                    out.flush();
                    try {
                        out.getFD().sync();
                    } catch (Exception ignored) {
                    }
                }
                if (!ok || temp.length() == 0) {
                    temp.delete();
                    return false;
                }
                synchronized (LOGO_LOCK) {
                    ProjectStore.moveReplacing(temp, target);
                    return hasLogo(context);
                }
            } catch (Exception e) {
                temp.delete();
                return false;
            } finally {
                bitmap.recycle();
            }
        } catch (Exception | OutOfMemoryError e) {
            // A picked image must never crash the app, OOM included.
            return false;
        }
    }

    static void removeLogo(Context context) {
        if (context == null) return;
        synchronized (LOGO_LOCK) {
            File f = logoFile(context);
            if (f.exists()) f.delete();
        }
    }

    /** Branding JSON for the Rust core; logo embedded as a data URI
     *  for HTML when requested (PDF draws the bitmap directly). */
    JSONObject toJson(Context context, boolean embedLogo) {
        JSONObject json = new JSONObject();
        try {
            json.put("company_name", cleanName(companyName));
            String valid = validColour(headerColour);
            json.put("header_colour", valid == null ? "#E08A3C" : valid);
            json.put("logo_data_uri", "");
            if (embedLogo && context != null && hasLogo(context)) {
                Bitmap bitmap = PhotoFiles.decodeDownsampled(logoFile(context), 512);
                if (bitmap != null) {
                    try {
                        ByteArrayOutputStream out =
                                new ByteArrayOutputStream();
                        if (bitmap.compress(
                                        Bitmap.CompressFormat.PNG,
                                        100, out)
                                && out.size() <= 2 * 1024 * 1024) {
                            json.put("logo_data_uri",
                                    "data:image/png;base64,"
                                            + Base64.encodeToString(
                                                    out.toByteArray(),
                                                    Base64.NO_WRAP));
                        }
                    } finally {
                        bitmap.recycle();
                    }
                }
            }
        } catch (Exception | OutOfMemoryError ignored) {
            // Defaults in the core cover a malformed branding object.
        }
        return json;
    }

    String describe(Context context) {
        String cleaned = cleanName(companyName);
        String name = cleaned.isEmpty()
                ? "No company name set" : cleaned;
        String valid = validColour(headerColour);
        return name + " · header "
                + (valid == null ? "#E08A3C" : valid)
                + (hasLogo(context) ? " · logo set"
                        : " · no logo");
    }
}
