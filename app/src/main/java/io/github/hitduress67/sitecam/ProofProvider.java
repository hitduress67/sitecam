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
        // Normalise to what resolve() will accept and what is on
        // disk: the folder is safeProjectId(id), and capture names
        // are flat. Passing a raw id/name with separators used to
        // mint a URI that could never be opened (appendPath encodes
        // the slash, resolve then rejects the segment) — shares
        // and system-camera writes failed with no explanation.
        String safeId = ProjectStore.safeProjectId(projectId);
        String safeName = ProjectStore.childFile(
                new File("."), fileName).getName();
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(safeId)
                .appendPath(safeName)
                .build();
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        if (uri == null || getContext() == null
                || !"content".equals(uri.getScheme())
                || !AUTHORITY.equals(uri.getAuthority())) {
            throw new FileNotFoundException("bad uri");
        }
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
        String m = mode == null ? "r"
                : mode.trim().toLowerCase(java.util.Locale.US);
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
        boolean writing =
                (flags & ParcelFileDescriptor.MODE_WRITE_ONLY) != 0
                        || (flags
                                & ParcelFileDescriptor.MODE_READ_WRITE)
                                != 0;
        if (writing) {
            if (file.isDirectory()) {
                throw new FileNotFoundException("bad path");
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                parent.mkdirs();
            }
            if (parent == null || !parent.isDirectory()) {
                throw new FileNotFoundException("bad path");
            }
        } else if (!file.isFile()) {
            // Missing file (or a directory, whose fd opens but
            // reads as EISDIR in the recipient): fail here, where
            // the caller gets a clean FileNotFoundException.
            throw new FileNotFoundException("bad path");
        }
        return ParcelFileDescriptor.open(file, flags);
    }

    @Override
    public String getType(Uri uri) {
        if (uri == null || uri.getPathSegments().size() != 2) {
            return null;
        }
        String name = uri.getLastPathSegment();
        String lower = name == null ? ""
                : name.toLowerCase(java.util.Locale.US);
        int dot = lower.lastIndexOf('.');
        String ext = dot > 0 && dot < lower.length() - 1
                ? lower.substring(dot + 1) : "";
        if (!ext.isEmpty()) {
            String type = android.webkit.MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(ext);
            if (type != null) return type;
            // Unknown extension: say so instead of claiming every
            // file is a JPEG (voice notes/scans/reports shared
            // with the wrong type were rejected by some targets).
            switch (ext) {
                case "heic": return "image/heic";
                case "heif": return "image/heif";
                case "m4a": return "audio/mp4";
                case "ics": return "text/calendar";
                case "md": return "text/markdown";
                default: return "application/octet-stream";
            }
        }
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String s,
                        String[] a, String o) {
        // Share targets ask for display name/size; returning null
        // makes some apps reject the attachment. A missing file
        // returns null too, instead of a size-0 row that sends the
        // target on to a failing open.
        try {
            File file = resolve(uri);
            if (!file.isFile()) return null;
            java.util.List<String> columns =
                    new java.util.ArrayList<>();
            if (projection != null) {
                for (String column : projection) {
                    if (android.provider.OpenableColumns.DISPLAY_NAME
                                    .equals(column)
                            || android.provider.OpenableColumns.SIZE
                                    .equals(column)) {
                        columns.add(column);
                    }
                }
            }
            if (columns.isEmpty()) {
                columns.add(android.provider.OpenableColumns
                        .DISPLAY_NAME);
                columns.add(android.provider.OpenableColumns.SIZE);
            }
            android.database.MatrixCursor cursor =
                    new android.database.MatrixCursor(
                            columns.toArray(new String[0]));
            Object[] row = new Object[columns.size()];
            for (int i = 0; i < columns.size(); i++) {
                row[i] = android.provider.OpenableColumns.SIZE
                        .equals(columns.get(i))
                        ? (Object) file.length()
                        : (Object) file.getName();
            }
            cursor.addRow(row);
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
