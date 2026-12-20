package io.github.hitduress67.sitecam;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * Minimal provider so the camera app can write a capture into a project
 * folder, and reports can be shared, without any AndroidX dependency.
 * URIs look like content://io.github.hitduress67.sitecam.files/<projectId>/<fileName>
 * and only ever resolve inside filesDir/projects.
 */
public class ProofProvider extends ContentProvider {
    public static final String AUTHORITY = "io.github.hitduress67.sitecam.files";

    public static Uri uriFor(String projectId, String fileName) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(projectId)
                .appendPath(fileName)
                .build();
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        List<String> parts = uri.getPathSegments();
        if (parts.size() != 2) {
            throw new FileNotFoundException("bad uri");
        }
        for (String part : parts) {
            // One plain segment each: no separators, no "." / ".."
            // (a name merely containing dots, "my..photo.jpg", is
            // legitimate and allowed).
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)
                    || part.contains("/") || part.contains("\\")
                    || part.indexOf('\0') >= 0) {
                throw new FileNotFoundException("bad path segment");
            }
        }
        try {
            File projects = new File(getContext().getFilesDir(),
                    "projects").getCanonicalFile();
            File dir = new File(projects, parts.get(0))
                    .getCanonicalFile();
            File file = new File(dir, parts.get(1)).getCanonicalFile();
            // Canonical checks also defeat symlinks planted inside
            // a project folder pointing outside it.
            if (!projects.equals(dir.getParentFile())
                    || !dir.equals(file.getParentFile())) {
                throw new FileNotFoundException("bad path");
            }
            return file;
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("bad path");
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        int flags;
        String m = mode == null ? "r" : mode;
        switch (m) {
            case "w":
            case "wt":
                flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE;
                break;
            case "wa":
                flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_APPEND;
                break;
            case "rw":
                flags = ParcelFileDescriptor.MODE_READ_WRITE
                        | ParcelFileDescriptor.MODE_CREATE;
                break;
            case "rwt":
                flags = ParcelFileDescriptor.MODE_READ_WRITE
                        | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE;
                break;
            case "r":
                flags = ParcelFileDescriptor.MODE_READ_ONLY;
                break;
            default:
                throw new FileNotFoundException("bad mode: " + mode);
        }
        if ((flags & ParcelFileDescriptor.MODE_WRITE_ONLY) != 0
                || (flags & ParcelFileDescriptor.MODE_READ_WRITE) != 0) {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
        }
        return ParcelFileDescriptor.open(file, flags);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        String lower = name == null ? ""
                : name.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".html")) return "text/html";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".ics")) return "text/calendar";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".zip")) return "application/zip";
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] p, String s, String[] a,
                        String o) {
        // Share targets ask for display name/size; returning null
        // makes some apps reject the attachment.
        try {
            File file = resolve(uri);
            android.database.MatrixCursor cursor =
                    new android.database.MatrixCursor(new String[]{
                            android.provider.OpenableColumns.DISPLAY_NAME,
                            android.provider.OpenableColumns.SIZE});
            cursor.addRow(new Object[]{file.getName(),
                    file.isFile() ? file.length() : 0L});
            return cursor;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String s, String[] a) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues v, String s, String[] a) {
        throw new UnsupportedOperationException();
    }
}
