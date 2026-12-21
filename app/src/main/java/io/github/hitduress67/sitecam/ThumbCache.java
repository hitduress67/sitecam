package io.github.hitduress67.sitecam;

import android.graphics.Bitmap;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * In-memory thumbnail cache (0.6.0) so scrolling/rebuilding the grid
 * does not re-decode the same JPEGs. Keyed by path + size + mtime,
 * so a replaced file (markup, re-stamp) never shows a stale thumb.
 * Sized at 1/8 of the app's heap budget, in kilobytes, capped so a
 * large-heap phone does not keep tens of MB of thumbs resident.
 * Decodes run on a small bounded pool (a thread per cell thrashed
 * on big grids) and duplicate in-flight requests for the same key
 * share one decode.
 *
 * A file that fails to decode (corrupt/truncated capture) is
 * remembered briefly: without that, every waiting cell retried the
 * decode every 150 ms forever, spinning the pool and battery on
 * one bad file. The entry expires so a repaired/replaced file
 * (same path, new mtime = new key anyway) is not blocked for long.
 */
final class ThumbCache {
    private static final int MAX_CACHE_KB = 32 * 1024;
    private static final long FAILURE_TTL_MS = 60_000;
    private static final int MAX_FAILURES = 512;
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>(
                    (int) Math.min(MAX_CACHE_KB,
                            Runtime.getRuntime().maxMemory() / 1024 / 8)) {
                @Override
                protected int sizeOf(String key, Bitmap bitmap) {
                    return Math.max(1, bitmap.getByteCount() / 1024);
                }
            };
    // Idle threads time out: a fixed pool would keep 3 stacks
    // resident for the whole process after one grid scroll.
    private static final ExecutorService POOL = makePool();

    private static ExecutorService makePool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(3, 3,
                30, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final Set<String> IN_FLIGHT =
            ConcurrentHashMap.newKeySet();
    /** key -> when its decode last failed (negative cache). */
    private static final Map<String, Long> FAILED =
            new ConcurrentHashMap<>();

    private ThumbCache() {}

    private static String key(File file, int maxDim, boolean video) {
        return file.getAbsolutePath() + "|" + file.length() + "|"
                + file.lastModified() + "|" + maxDim + "|" + (video ? "v" : "p");
    }

    private static boolean recentlyFailed(String key) {
        Long at = FAILED.get(key);
        if (at == null) return false;
        if (System.currentTimeMillis() - at > FAILURE_TTL_MS) {
            FAILED.remove(key, at);
            return false;
        }
        return true;
    }

    /** Drop cached thumbs under memory pressure (Activity.onTrimMemory). */
    static void trim(int level) {
        // TRIM_MEMORY_UI_HIDDEN (20) and above: the grid is not
        // visible, so the thumbs are pure retention. Lower levels
        // just halve the cache. Evicted bitmaps are not recycled:
        // a still-attached cell may be drawing one.
        if (level >= 20) {
            CACHE.evictAll();
        } else if (level >= 10) {
            CACHE.trimToSize(CACHE.maxSize() / 2);
        }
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
        if (recentlyFailed(key)) return;
        if (!IN_FLIGHT.add(key)) {
            // Another cell is already decoding this thumb; poll the
            // cache briefly via the view's own queue instead of
            // decoding twice. Bounded: if the decode died without
            // a result, give up instead of polling forever.
            poll(view, file, maxDim, video, key, 0);
            return;
        }
        POOL.execute(() -> {
            try {
                // Scrolled past while queued: the cell now shows a
                // different capture, so decoding this one would burn
                // CPU/battery and evict visible thumbs from the
                // cache. Skip it; a second cell waiting on the same
                // key re-requests via poll() once IN_FLIGHT clears.
                if (!key.equals(view.getTag())) return;
                Bitmap bitmap = video ? PhotoFiles.videoFrame(file, maxDim)
                        : PhotoFiles.decodeDownsampled(file, maxDim, false,
                                Bitmap.Config.RGB_565);
                if (bitmap == null || bitmap.isRecycled()) {
                    rememberFailure(key);
                    return;
                }
                FAILED.remove(key);
                CACHE.put(key, bitmap);
                view.post(() -> {
                    if (key.equals(view.getTag()) && !bitmap.isRecycled()) {
                        view.setImageBitmap(bitmap);
                    }
                });
            } catch (OutOfMemoryError e) {
                // Shed the whole cache rather than letting one big
                // decode take the process down; the next rebuild
                // re-decodes what is actually on screen.
                CACHE.evictAll();
                rememberFailure(key);
            } finally {
                IN_FLIGHT.remove(key);
            }
        });
    }

    private static void rememberFailure(String key) {
        if (FAILED.size() >= MAX_FAILURES) {
            long now = System.currentTimeMillis();
            FAILED.entrySet().removeIf(
                    e -> now - e.getValue() > FAILURE_TTL_MS);
            if (FAILED.size() >= MAX_FAILURES) FAILED.clear();
        }
        FAILED.put(key, System.currentTimeMillis());
    }

    private static void poll(ImageView view, File file, int maxDim,
                             boolean video, String key, int attempt) {
        view.postDelayed(() -> {
            if (!key.equals(view.getTag())) return;
            Bitmap ready = CACHE.get(key);
            if (ready != null && !ready.isRecycled()) {
                view.setImageBitmap(ready);
            } else if (recentlyFailed(key)) {
                // The shared decode failed; stay blank (the cell
                // caption still identifies the capture).
            } else if (!IN_FLIGHT.contains(key)) {
                loadInto(view, file, maxDim, video);
            } else if (attempt < 12) {
                poll(view, file, maxDim, video, key, attempt + 1);
            }
        }, 250);
    }
}
