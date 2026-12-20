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

    private BrandingSettings() {}

    static BrandingSettings load(Context context) {
        BrandingSettings b = new BrandingSettings();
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
        if (b.companyName == null) b.companyName = "";
        if (validColour(b.headerColour) == null) {
            b.headerColour = "#E08A3C";
        }
        return b;
    }

    boolean save(Context context) {
        companyName = companyName == null ? ""
                : companyName.trim();
        if (companyName.length() > 200) {
            companyName = companyName.substring(0, 200);
        }
        String valid = validColour(headerColour);
        headerColour = valid == null ? "#E08A3C" : valid;
        return context.getSharedPreferences("branding",
                Context.MODE_PRIVATE).edit()
                .putString("company_name", companyName)
                .putString("header_colour", headerColour)
                .commit();
    }

    static File logoFile(Context context) {
        File dir = new File(context.getFilesDir(), "branding");
        dir.mkdirs();
        return new File(dir, "company_logo.png");
    }

    static boolean hasLogo(Context context) {
        File f = logoFile(context);
        return f.exists() && f.length() > 0;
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
                int degrees = orientation
                        == android.media.ExifInterface.ORIENTATION_ROTATE_90
                        ? 90 : orientation
                        == android.media.ExifInterface.ORIENTATION_ROTATE_180
                        ? 180 : orientation
                        == android.media.ExifInterface.ORIENTATION_ROTATE_270
                        ? 270 : 0;
                if (degrees != 0) {
                    android.graphics.Matrix matrix =
                            new android.graphics.Matrix();
                    matrix.postRotate(degrees);
                    Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                            bitmap.getWidth(), bitmap.getHeight(),
                            matrix, true);
                    if (rotated != bitmap) {
                        bitmap.recycle();
                        bitmap = rotated;
                    }
                }
            } catch (Exception ignored) {
            }
            // Write to a temp file and rename: a failed compress
            // must not destroy the existing logo.
            File target = logoFile(context);
            File temp = new File(target.getParentFile(),
                    "company_logo.png.tmp-" + System.nanoTime());
            try {
                boolean ok;
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    ok = bitmap.compress(Bitmap.CompressFormat.PNG,
                            100, out);
                    out.flush();
                }
                if (!ok || temp.length() == 0) {
                    temp.delete();
                    return false;
                }
                ProjectStore.moveReplacing(temp, target);
                return hasLogo(context);
            } catch (Exception e) {
                temp.delete();
                return false;
            } finally {
                bitmap.recycle();
            }
        } catch (Exception e) {
            return false;
        }
    }

    static void removeLogo(Context context) {
        File f = logoFile(context);
        if (f.exists()) f.delete();
    }

    /** Branding JSON for the Rust core; logo embedded as a data URI
     *  for HTML when requested (PDF draws the bitmap directly). */
    JSONObject toJson(Context context, boolean embedLogo) {
        JSONObject json = new JSONObject();
        try {
            json.put("company_name", companyName);
            String valid = validColour(headerColour);
            json.put("header_colour", valid == null ? "#E08A3C" : valid);
            json.put("logo_data_uri", "");
            if (embedLogo && hasLogo(context)) {
                Bitmap bitmap = PhotoFiles.decodeDownsampled(logoFile(context), 512);
                if (bitmap != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                            && out.size() <= 2 * 1024 * 1024) {
                        json.put("logo_data_uri", "data:image/png;base64,"
                                + Base64.encodeToString(
                                        out.toByteArray(), Base64.NO_WRAP));
                    }
                    bitmap.recycle();
                }
            }
        } catch (Exception ignored) {
            // Defaults in the core cover a malformed branding object.
        }
        return json;
    }

    String describe(Context context) {
        String name = companyName.trim().isEmpty()
                ? "No company name set" : companyName.trim();
        return name + " · header " + headerColour
                + (hasLogo(context) ? " · logo set" : " · no logo");
    }
}
