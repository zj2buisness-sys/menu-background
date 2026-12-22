package dev.loopmenu.music;

import java.io.IOException;

/** The frames of a wallpaper, forever. A picture that does not move gives the same frame again and again. */
interface FrameSource extends AutoCloseable {
    int width();

    int height();

    boolean animated();

    /** Fills the whole frame (opaque ARGB, width * height) and returns how long it is shown, in milliseconds (20 or more). */
    int next(int[] argb) throws IOException;

    @Override
    void close();
}
