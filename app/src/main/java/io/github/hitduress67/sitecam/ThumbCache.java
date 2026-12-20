package io.github.hitduress67.sitecam;

import android.graphics.Bitmap;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;

/**
 * In-memory thumbnail cache (0.6.0) so scrolling/rebuilding the grid
 * does not re-decode the same JPEGs. Keyed by path + size + mtime,
 * so a replaced file (markup, re-stamp) never shows a stale thumb.
 * Sized at 1/8 of the app's heap budget, in kilobytes.
 */
final class ThumbCache {
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>(
                    (int) (Runtime.getRuntime().maxMemory() / 1024 / 8)) {
                @Override
                protected int sizeOf(String key, Bitmap bitmap) {
                    return Math.max(1, bitmap.getByteCount() / 1024);
                }
            };

    private ThumbCache() {}

    private static String key(File file, int maxDim, boolean video) {
        return file.getAbsolutePath() + "|" + file.length() + "|"
                + file.lastModified() + "|" + maxDim + "|" + (video ? "v" : "p");
    }

    /** Decode (or fetch) a thumbnail on a background thread into a view. */
    static void loadInto(ImageView view, File file, int maxDim, boolean video) {
        if (view == null || file == null) return;
        String key = key(file, maxDim, video);
        view.setTag(key);
        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) {
            view.setImageBitmap(cached);
            return;
        }
        new Thread(() -> {
            Bitmap bitmap = video ? PhotoFiles.videoFrame(file, maxDim)
                    : PhotoFiles.decodeDownsampled(file, maxDim);
            if (bitmap == null) return;
            CACHE.put(key, bitmap);
            view.post(() -> {
                if (key.equals(view.getTag()) && !bitmap.isRecycled()) {
                    view.setImageBitmap(bitmap);
                }
            });
        }).start();
    }
}
