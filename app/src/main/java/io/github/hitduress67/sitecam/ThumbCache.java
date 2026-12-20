package io.github.hitduress67.sitecam;

import android.graphics.Bitmap;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-memory thumbnail cache (0.6.0) so scrolling/rebuilding the grid
 * does not re-decode the same JPEGs. Keyed by path + size + mtime,
 * so a replaced file (markup, re-stamp) never shows a stale thumb.
 * Sized at 1/8 of the app's heap budget, in kilobytes. Decodes run
 * on a small bounded pool (a thread per cell thrashed on big grids)
 * and duplicate in-flight requests for the same key share one decode.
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
    private static final ExecutorService POOL =
            Executors.newFixedThreadPool(3);
    private static final Set<String> IN_FLIGHT =
            ConcurrentHashMap.newKeySet();

    private ThumbCache() {}

    private static String key(File file, int maxDim, boolean video) {
        return file.getAbsolutePath() + "|" + file.length() + "|"
                + file.lastModified() + "|" + maxDim + "|" + (video ? "v" : "p");
    }

    /** Decode (or fetch) a thumbnail on a background thread into a view. */
    static void loadInto(ImageView view, File file, int maxDim, boolean video) {
        if (view == null || file == null || maxDim <= 0) return;
        String key = key(file, maxDim, video);
        view.setTag(key);
        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) {
            view.setImageBitmap(cached);
            return;
        }
        // Clear any previous occupant: a recycled cell must never
        // keep showing the last capture while this one loads (or
        // forever, if this decode fails).
        view.setImageBitmap(null);
        if (!IN_FLIGHT.add(key)) {
            // Another cell is already decoding this thumb; poll the
            // cache briefly via the view's own queue instead of
            // decoding twice.
            view.postDelayed(() -> {
                if (!key.equals(view.getTag())) return;
                Bitmap ready = CACHE.get(key);
                if (ready != null && !ready.isRecycled()) {
                    view.setImageBitmap(ready);
                } else if (!IN_FLIGHT.contains(key)) {
                    loadInto(view, file, maxDim, video);
                } else {
                    view.postDelayed(() -> loadInto(view, file, maxDim, video),
                            150);
                }
            }, 150);
            return;
        }
        POOL.execute(() -> {
            try {
                Bitmap bitmap = video ? PhotoFiles.videoFrame(file, maxDim)
                        : PhotoFiles.decodeDownsampled(file, maxDim);
                if (bitmap == null || bitmap.isRecycled()) return;
                CACHE.put(key, bitmap);
                view.post(() -> {
                    if (key.equals(view.getTag()) && !bitmap.isRecycled()) {
                        view.setImageBitmap(bitmap);
                    }
                });
            } finally {
                IN_FLIGHT.remove(key);
            }
        });
    }
}
