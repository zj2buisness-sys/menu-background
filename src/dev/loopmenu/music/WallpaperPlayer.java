package dev.loopmenu.music;

import java.io.IOException;
import java.util.ArrayDeque;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plays the chosen wallpaper behind a menu. One daemon thread opens and decodes files a few frames ahead;
 * all public methods belong to the render thread, never wait for a file and never throw.
 */
final class WallpaperPlayer {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final long MS = 1_000_000L;
    /** Frames decoded or being decoded ahead of the one on screen. */
    static final int RING = 3;
    /** Most time one draw can advance the picture. A longer gap means the menu was away: carry on from there. */
    static final long MAX_STEP = 250 * MS;
    /** When decoding is this far behind, play slower instead of dropping everything. */
    static final long MAX_LAG = 500 * MS;
    static final long FADE = 300 * MS;
    /** Wait before trying a failed wallpaper again: the first time, and every time after that. */
    static final long RETRY_FIRST = 5000 * MS;
    static final long RETRY_LATER = 30000 * MS;
    private static final int MAX_SIDE = 8192;

    interface Opener {
        FrameSource open(Wallpaper w) throws IOException;
    }

    private record Frame(int[] pixels, long start, long end) {
    }

    /** One choice of a wallpaper. Mutable fields are guarded by the player's lock unless noted. */
    private static final class Session {
        final Wallpaper wallpaper;
        final ArrayDeque<Frame> ring = new ArrayDeque<>();
        final ArrayDeque<int[]> spare = new ArrayDeque<>();
        int width;
        int height;
        /** Media time of the last draw. Only the render thread writes it. */
        long pos;
        boolean shown;
        boolean cancelled;
        /** All frames there will ever be have been decoded. */
        boolean finished;
        volatile boolean failed;
        /** Why this or the previous try failed; cleared once a picture is on screen. */
        volatile String error;
        /** What was last logged, so that the same failure is logged once however often it is tried. */
        String logged;
        /** Failed tries before this one. */
        final int tries;
        /** Render thread only: when to try again, once the failure was noticed. */
        long retryAt;
        boolean retrySet;

        Session(Wallpaper wallpaper, Session before) {
            this.wallpaper = wallpaper;
            // One that played for a good while before failing starts over with the short wait.
            tries = before == null || before.pos > RETRY_LATER ? 0 : before.tries + 1;
            error = before == null ? null : before.error;
            logged = before == null ? null : before.logged;
        }

        void drop() {
            cancelled = true;
            ring.clear();
            spare.clear();
        }
    }

    /** A session's texture. */
    private record Layer(Session session, Canvas.Surface surface, int width, int height) {
    }

    private final Canvas canvas;
    private final Opener opener;
    private final Object lock = new Object();
    /** Guarded by lock for writing; only the render thread writes it. */
    private volatile Session wanted;
    private Thread worker;
    // Render thread only.
    private Layer current;
    private Layer previous;
    private long fade;
    private long lastDraw;
    private boolean drawnBefore;

    public WallpaperPlayer() {
        this(new GpuCanvas(), WallpaperSources::open);
    }

    WallpaperPlayer(Canvas canvas, Opener opener) {
        this.canvas = canvas;
        this.opener = opener;
    }

    /** Chooses the wallpaper. Does nothing when it is already the chosen one, so it may be called every frame. */
    public void set(Wallpaper w) {
        Wallpaper next = w == null || "none".equals(w.id()) ? null : w;
        Session now = wanted;
        if (now == null ? next == null : now.wallpaper.equals(next)) {
            return;
        }
        choose(next == null ? null : new Session(next, null));
        if (next == null) {
            releaseAll();
        }
    }

    private void choose(Session next) {
        synchronized (lock) {
            if (wanted != null) {
                wanted.drop();
            }
            wanted = next;
            if (next != null && worker == null) {
                try {
                    Thread t = new Thread(this::work, "loopmenumusic-wallpaper");
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1);
                    t.start();
                    worker = t;
                } catch (Throwable e) {
                    fail(next, "The wallpaper could not be started.", e);
                }
            }
            lock.notifyAll();
        }
    }

    /** True when the chosen wallpaper has a picture to show. */
    public boolean ready() {
        Session s = wanted;
        if (s == null || s.error != null) {
            return false;
        }
        synchronized (lock) {
            return s.shown || !s.ring.isEmpty();
        }
    }

    /** Why the chosen wallpaper is not shown, as a sentence for the player, or null. */
    public String error() {
        Session s = wanted;
        return s == null ? null : s.error;
    }

    /** Stops and frees everything. Choosing a wallpaper afterwards starts again. */
    public void close() {
        set(null);
    }

    public void draw(GuiGraphicsExtractor g, int guiW, int guiH, Fit fit, float dim) {
        Session s = wanted;
        if (s == null || guiW <= 0 || guiH <= 0) {
            return;
        }
        try {
            long now = canvas.nanos();
            long step = drawnBefore ? Math.clamp(now - lastDraw, 0L, MAX_STEP) : 0;
            lastDraw = now;
            drawnBefore = true;
            fade += step;
            if (s.failed) {
                releaseAll();
                if (!s.retrySet) {
                    s.retrySet = true;
                    s.retryAt = now + (s.tries == 0 ? RETRY_FIRST : RETRY_LATER);
                } else if (now - s.retryAt >= 0) {
                    choose(new Session(s.wallpaper, s));
                }
                return;
            }
            Frame frame = take(s, step);
            if (frame != null) {
                show(s, frame);
            }
            if (current == null) {
                return;
            }
            Fit how = fit == null ? Fit.FILL : fit;
            int light = Math.round(255 * (1 - (dim >= 0 ? Math.min(dim, 1) : 0)));
            int alpha = (int) Math.min(255, 255 * fade / FADE);
            if (alpha >= 255) {
                retire(previous);
                previous = null;
            } else if (previous != null) {
                paint(g, previous, guiW, guiH, how, 255, light);
            }
            if (alpha > 0) {
                paint(g, current, guiW, guiH, how, alpha, light);
                if (current.session == s && s.error != null && !s.failed) {
                    s.error = null;
                }
            }
        } catch (Throwable t) {
            fail(s, t instanceof OutOfMemoryError ? "There is not enough memory for this wallpaper."
                    : "Your graphics driver could not show this wallpaper.", t);
            releaseAll();
        }
    }

    /** Moves the clock and picks the newest frame that is due; older ones are dropped. Null: keep what is shown. */
    private Frame take(Session s, long step) {
        synchronized (lock) {
            if (s.shown) {
                s.pos += step;
            }
            Frame due = null;
            while (!s.ring.isEmpty() && s.ring.peekFirst().start <= s.pos) {
                if (due != null) {
                    s.spare.push(due.pixels);
                }
                due = s.ring.pollFirst();
            }
            if (due != null) {
                if (due.end + MAX_LAG < s.pos) {
                    s.pos = due.start;
                }
                lock.notifyAll();
            }
            return due;
        }
    }

    private void show(Session s, Frame frame) {
        if (current == null || current.session != s) {
            Canvas.Surface made = canvas.create(s.width, s.height);
            try {
                made.upload(frame.pixels);
            } catch (Throwable t) {
                retire(made);
                throw t;
            }
            retire(previous);
            previous = current;
            current = new Layer(s, made, s.width, s.height);
            fade = 0;
        } else {
            current.surface.upload(frame.pixels);
        }
        synchronized (lock) {
            s.shown = true;
            if (!s.finished && !s.cancelled) {
                s.spare.push(frame.pixels);
            }
        }
    }

    private void paint(GuiGraphicsExtractor g, Layer layer, int w, int h, Fit fit, int alpha, int light) {
        Fit.Area a = fit.place(w, h, layer.width, layer.height);
        int right = a.x() + a.width();
        int bottom = a.y() + a.height();
        int black = alpha << 24;
        // The bars never lie under the picture: overlapping would make a fade dip.
        if (a.y() > 0) {
            canvas.fill(g, 0, 0, w, a.y(), black);
        }
        if (bottom < h) {
            canvas.fill(g, 0, bottom, w, h, black);
        }
        if (a.x() > 0) {
            canvas.fill(g, 0, a.y(), a.x(), bottom, black);
        }
        if (right < w) {
            canvas.fill(g, right, a.y(), w, bottom, black);
        }
        layer.surface.blit(g, a, black | light << 16 | light << 8 | light);
    }

    private void releaseAll() {
        Layer a = current;
        Layer b = previous;
        current = null;
        previous = null;
        retire(a);
        retire(b);
    }

    private void retire(Layer layer) {
        if (layer != null) {
            retire(layer.surface);
        }
    }

    /** A draw queued this frame may still use the texture, so it is closed before a later one. */
    private void retire(Canvas.Surface surface) {
        try {
            canvas.later(() -> {
                try {
                    surface.close();
                } catch (Throwable t) {
                    LOG.warn("Could not free a wallpaper texture", t);
                }
            });
        } catch (Throwable t) {
            LOG.warn("Could not free a wallpaper texture", t);
        }
    }

    private void fail(Session s, String message, Throwable cause) {
        synchronized (lock) {
            if (!message.equals(s.logged)) {
                s.logged = message;
                LOG.warn("Could not show the wallpaper {}", s.wallpaper.id(), cause);
            }
            s.error = message;
            s.failed = true;
            s.drop();
            lock.notifyAll();
        }
    }

    // ---- decoding thread ----

    private void work() {
        Session done = null;
        while (true) {
            Session s;
            synchronized (lock) {
                while (wanted != null && wanted == done) {
                    pause();
                }
                s = wanted;
                if (s == null) {
                    worker = null;
                    return;
                }
            }
            try {
                decode(s);
            } catch (Throwable t) {
                boolean stale;
                synchronized (lock) {
                    stale = s.cancelled;
                }
                if (!stale) {
                    fail(s, t instanceof OutOfMemoryError ? "There is not enough memory for this wallpaper."
                            : t instanceof IOException && t.getMessage() != null && !t.getMessage().isBlank()
                            ? t.getMessage() : "This wallpaper could not be read.", t);
                }
            }
            done = s;
        }
    }

    private void decode(Session s) throws IOException {
        try (FrameSource source = opener.open(s.wallpaper)) {
            int w = source.width();
            int h = source.height();
            if (w < 1 || h < 1 || w > MAX_SIDE || h > MAX_SIDE) {
                throw new IOException("This wallpaper has a size that cannot be shown.");
            }
            boolean animated = source.animated();
            long time = 0;
            while (true) {
                int[] pixels;
                synchronized (lock) {
                    s.width = w;
                    s.height = h;
                    // Only drawing makes room, so nothing runs while no menu shows the wallpaper.
                    while (!s.cancelled && s.ring.size() >= RING) {
                        pause();
                    }
                    if (s.cancelled) {
                        return;
                    }
                    pixels = s.spare.poll();
                }
                if (pixels == null) {
                    pixels = new int[w * h];
                }
                long end;
                while (true) {
                    end = time + Math.max(20, source.next(pixels)) * MS;
                    synchronized (lock) {
                        if (s.cancelled) {
                            return;
                        }
                        // Too late to be seen, and something newer than the screen is waiting: skip the rest.
                        if (!animated || end > s.pos || s.ring.isEmpty()) {
                            break;
                        }
                    }
                    time = end;
                }
                Canvas.toAbgr(pixels, w * h);
                synchronized (lock) {
                    if (s.cancelled) {
                        return;
                    }
                    s.ring.add(new Frame(pixels, time, end));
                    if (!animated) {
                        s.finished = true;
                        s.spare.clear();
                        return;
                    }
                }
                time = end;
            }
        }
    }

    /** Waits for any change. Called with the lock held. */
    private void pause() {
        try {
            lock.wait();
        } catch (InterruptedException e) {
            // Nobody interrupts this thread on purpose; the caller checks its condition again.
        }
    }
}
