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
        if (parts.size() != 2) throw new FileNotFoundException("bad uri: " + uri);
        for (String part : parts) {
            if (part.contains("/") || part.contains("..")) {
                throw new FileNotFoundException("bad path segment");
            }
        }
        File dir = new File(getContext().getFilesDir(), "projects/" + parts.get(0));
        return new File(dir, parts.get(1));
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        int flags;
        if ("w".equals(mode) || "wt".equals(mode)) {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            flags = ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE;
        } else {
            flags = ParcelFileDescriptor.MODE_READ_ONLY;
        }
        return ParcelFileDescriptor.open(file, flags);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name != null && name.endsWith(".html")) return "text/html";
        if (name != null && name.endsWith(".pdf")) return "application/pdf";
        if (name != null && name.endsWith(".png")) return "image/png";
        if (name != null && name.endsWith(".json")) return "application/json";
        if (name != null && name.endsWith(".mp4")) return "video/mp4";
        if (name != null && name.endsWith(".m4a")) return "audio/mp4";
        if (name != null && name.endsWith(".mov")) return "video/quicktime";
        return "image/jpeg";
    }

    @Override
    public Cursor query(Uri uri, String[] p, String s, String[] a, String o) {
        return null;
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
