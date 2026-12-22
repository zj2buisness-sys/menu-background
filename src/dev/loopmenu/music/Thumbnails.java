package dev.loopmenu.music;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small still pictures of wallpapers for lists. Loaded by a daemon thread that only lives while there is work.
 * Public methods belong to the render thread and never throw.
 */
final class Thumbnails {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    static final int LIMIT = 128;
    private static final int MAX_SIDE = 512;
    /** An entry drawn this recently is still on screen: not thrown out, and its picture is worth loading. */
    static final long RECENT = 500_000_000L;

    interface Loader {
        int[] load(Wallpaper w, int width, int height) throws IOException;
    }

    private record Key(Wallpaper wallpaper, int width, int height) {
    }

    private static final class Entry {
        final Key key;
        /** Guarded by lock, as is pixels. */
        long used;
        int[] pixels;
        volatile boolean failed;
        volatile long failedAt;
        volatile boolean loaded;
        /** Render thread only. */
        Canvas.Surface surface;

        Entry(Key key) {
            this.key = key;
        }
    }

    private final Canvas canvas;
    /** Nanoseconds after which a picture that failed is tried again, or 0 for never. */
    private final long retry;
    private final Loader loader;
    private final Object lock = new Object();
    /** Least recently drawn first. Render thread only. */
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    /** Newest request first, so that what was just scrolled into view loads first. Guarded by lock. */
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private Thread worker;

    public Thumbnails() {
        this(new GpuCanvas(), WallpaperSources::thumbnail);
    }

    Thumbnails(Canvas canvas, Loader loader) {
        this(canvas, 0, loader);
    }

    Thumbnails(Canvas canvas, long retry, Loader loader) {
        this.retry = retry;
        this.canvas = canvas;
        this.loader = loader;
    }

    /** Draws the picture, or returns false while it is loading or when it cannot be shown. */
    public boolean draw(GuiGraphicsExtractor g, Wallpaper w, int x, int y, int width, int height) {
        if (w == null || "none".equals(w.id()) || width <= 0 || height <= 0) {
            return false;
        }
        Entry e = null;
        try {
            double scale = Math.max(1, canvas.guiScale());
            scale = Math.min(scale, (double) MAX_SIDE / Math.max(width, height));
            Key key = new Key(w, Math.max(1, (int) Math.round(width * scale)),
                    Math.max(1, (int) Math.round(height * scale)));
            long now = canvas.nanos();
            e = entries.get(key);
            if (e == null) {
                if (entries.size() >= LIMIT && !evict(now)) {
                    return false;
                }
                e = new Entry(key);
                e.used = now;
                entries.put(key, e);
                request(e);
                return false;
            }
            int[] pixels;
            synchronized (lock) {
                e.used = now;
                pixels = e.pixels;
                e.pixels = null;
            }
            if (e.failed) {
                if (retry > 0 && now - e.failedAt > retry) {
                    synchronized (lock) {
                        e.failed = false;
                        e.loaded = false;
                    }
                    request(e);
                }
                return false;
            }
            if (pixels != null) {
                e.surface = canvas.create(key.width, key.height);
                e.surface.upload(pixels);
            } else if (e.surface == null) {
                request(e);
                return false;
            }
            e.surface.blit(g, new Fit.Area(x, y, width, height, 0, 0, 1, 1), -1);
            return true;
        } catch (Throwable t) {
            LOG.warn("Could not draw the picture of {}", w.id(), t);
            if (e != null) {
                e.failedAt = canvas.nanos();
                e.failed = true;
                retire(e);
            }
            return false;
        }
    }

    /** Frees every texture and forgets what was waiting. Drawing afterwards starts again. */
    public void close() {
        synchronized (lock) {
            queue.clear();
        }
        for (Entry e : entries.values()) {
            retire(e);
        }
        entries.clear();
    }

    private boolean evict(long now) {
        Iterator<Map.Entry<Key, Entry>> it = entries.entrySet().iterator();
        Entry oldest = it.next().getValue();
        synchronized (lock) {
            if (now - oldest.used < RECENT) {
                return false;
            }
            queue.remove(oldest);
        }
        it.remove();
        retire(oldest);
        return true;
    }

    private void retire(Entry e) {
        Canvas.Surface surface = e.surface;
        e.surface = null;
        if (surface == null) {
            return;
        }
        try {
            // A draw queued this frame may still use it.
            canvas.later(() -> {
                try {
                    surface.close();
                } catch (Throwable t) {
                    LOG.warn("Could not free a small picture", t);
                }
            });
        } catch (Throwable t) {
            LOG.warn("Could not free a small picture", t);
        }
    }

    /** Asks for the picture unless that is already under way. */
    private void request(Entry e) {
        synchronized (lock) {
            if (e.loaded || queue.contains(e)) {
                return;
            }
            queue.addFirst(e);
            if (worker == null) {
                Thread t = new Thread(this::work, "loopmenumusic-thumbnails");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                t.start();
                worker = t;
            }
        }
    }

    private void work() {
        while (true) {
            Entry e;
            synchronized (lock) {
                e = queue.pollFirst();
                if (e == null) {
                    worker = null;
                    return;
                }
                if (canvas.nanos() - e.used > RECENT) {
                    // Scrolled away before its turn; drawing it again asks again.
                    continue;
                }
                e.loaded = true;
            }
            try {
                int count = e.key.width * e.key.height;
                int[] pixels = loader.load(e.key.wallpaper, e.key.width, e.key.height);
                if (pixels == null || pixels.length < count) {
                    throw new IOException("There is no picture.");
                }
                pixels = pixels.clone();
                Canvas.toAbgr(pixels, count);
                synchronized (lock) {
                    e.pixels = pixels;
                }
            } catch (Throwable t) {
                LOG.warn("Could not make the picture of {}: {}", e.key.wallpaper.id(), t.toString());
                e.failedAt = canvas.nanos();
                e.failed = true;
            }
        }
    }
}
