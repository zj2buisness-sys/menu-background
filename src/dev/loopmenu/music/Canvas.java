package dev.loopmenu.music;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/** The few graphics calls wallpapers need, so that everything else can be tested without a graphics driver. */
interface Canvas {
    /** A texture of a fixed size. Render thread only. */
    interface Surface {
        /** Replaces the whole picture. Pixels are ABGR ints, see {@link #toAbgr}. */
        void upload(int[] abgr);

        /** Queues the given part (0..1) of the picture; tint is ARGB and multiplies the picture. */
        void blit(GuiGraphicsExtractor g, Fit.Area area, int tint);

        /** Frees the texture. Never call it directly while a queued draw may use it: go through {@link #later}. */
        void close();
    }

    Surface create(int width, int height);

    void fill(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int argb);

    /** Runs a task on the render thread before a later frame, when everything queued so far has been drawn. */
    void later(Runnable task);

    /** Real pixels per GUI unit. */
    int guiScale();

    /** Monotonic clock. */
    long nanos();

    /**
     * Turns ARGB ints into opaque ABGR ints in place. Textures are RGBA bytes in memory, which on a
     * little-endian machine is an int with alpha on top and red at the bottom.
     */
    static void toAbgr(int[] pixels, int count) {
        for (int i = 0; i < count; i++) {
            int p = pixels[i];
            pixels[i] = 0xFF000000 | (p & 0xFF) << 16 | p & 0xFF00 | p >> 16 & 0xFF;
        }
    }
}
