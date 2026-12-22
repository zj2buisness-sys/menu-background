package dev.loopmenu.music;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Plays a GIF from its file. Only one picture is in memory, however long the GIF is. */
final class GifSource implements FrameSource {
    private static final int BLACK = 0xFF000000;
    private static final int CODES = 4096;
    private static final int OUT = 1 << 15;
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int[] PASS_START = {0, 4, 2, 1};
    private static final int[] PASS_STEP = {8, 8, 4, 2};

    private final GifInput in;
    private final GifFile gif;
    private final boolean animated;
    private final int width;
    private final int height;
    private final int[] canvas;
    private final StillScaler scaler; // null: shown as large as it is
    private final int[] scaled;
    private int shown; // pictures since the start of the GIF
    private int still; // how long the only picture is shown, once it is decoded

    // what happens to the last picture before the next one
    private int disposal;
    private int left;
    private int top;
    private int right;
    private int bottom;
    private int[] before = new int[0];

    // Codes of the LZW table. Each has the last 1 to 8 pixels of its string and the code for those before them.
    private final long[] tail = new long[CODES];
    private final short[] rest = new short[CODES];
    private final short[] length = new short[CODES];
    private final byte[] head = new byte[CODES];
    private final byte[] data = new byte[1 << 14];
    private final byte[] out = new byte[OUT + CODES + 8];

    // where the next pixel goes, in the current picture
    private int x;
    private int y;
    private int pass;
    private int rowsLeft;

    /** Closes the input if this fails. */
    GifSource(GifInput in) throws IOException {
        this.in = in;
        try {
            gif = new GifFile(in);
            if (!gif.next()) {
                throw new IOException("This GIF has no picture in it.");
            }
            animated = gif.next();
            gif.rewind();
            int[] size = StillScaler.fit(gif.width, gif.height);
            width = size[0];
            height = size[1];
            canvas = new int[gif.width * gif.height];
            boolean same = width == gif.width && height == gif.height;
            scaler = same ? null : new StillScaler(0, 0, gif.width, gif.height, gif.width, gif.height, width, height);
            scaled = same ? canvas : new int[width * height];
        } catch (Throwable e) {
            in.close();
            throw e;
        }
    }

    /** Size, number of pictures and length, without decoding. */
    static WallpaperSources.Info probe(GifInput in) throws IOException {
        GifFile gif = new GifFile(in);
        int frames = 0;
        long millis = 0;
        while (gif.next()) {
            frames++;
            millis += gif.millis;
        }
        if (frames == 0) {
            throw new IOException("This GIF has no picture in it.");
        }
        return new WallpaperSources.Info(gif.width, gif.height, frames, frames == 1 ? 0 : millis / 1000.0);
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public boolean animated() {
        return animated;
    }

    @Override
    public void close() {
        in.close();
    }

    @Override
    public int next(int[] argb) throws IOException {
        if (still == 0) {
            decode();
            if (!animated) {
                still = gif.millis;
                in.close();
            }
        }
        System.arraycopy(scaled, 0, argb, 0, width * height);
        return gif.millis;
    }

    private void decode() throws IOException {
        int from = gif.height; // the rows that change
        int to = 0;
        if (shown > 0 && !gif.next()) {
            gif.rewind();
            shown = 0;
        }
        if (shown == 0) {
            if (!gif.next()) {
                throw new IOException("This GIF has changed and can no longer be shown.");
            }
            Arrays.fill(canvas, BLACK);
            from = 0;
            to = gif.height;
        } else if (disposal >= 2 && left < right && top < bottom) {
            int w = right - left;
            for (int row = top; row < bottom; row++) {
                int at = row * gif.width + left;
                if (disposal == 2) {
                    Arrays.fill(canvas, at, at + w, BLACK);
                } else {
                    System.arraycopy(before, (row - top) * w, canvas, at, w);
                }
            }
            from = top;
            to = bottom;
        }

        disposal = gif.disposal;
        left = Math.min(gif.left, gif.width);
        top = Math.min(gif.top, gif.height);
        right = Math.min(gif.left + gif.w, gif.width);
        bottom = Math.min(gif.top + gif.h, gif.height);
        if (left < right && top < bottom) {
            if (disposal == 3) {
                int w = right - left;
                if (before.length < w * (bottom - top)) {
                    before = new int[w * (bottom - top)];
                }
                for (int row = top; row < bottom; row++) {
                    System.arraycopy(canvas, row * gif.width + left, before, (row - top) * w, w);
                }
            }
            x = y = pass = 0;
            rowsLeft = gif.h;
            unpack();
            from = Math.min(from, top);
            to = Math.max(to, bottom);
        }
        gif.skipData();
        shown = 1;
        if (scaler != null && from < to) {
            scaler.scale((row, into) -> System.arraycopy(canvas, row * gif.width, into, 0, gif.width), scaled, from, to);
        }
    }

    /** Decodes the pixels of the current picture. Stops at the first impossible code; what was there so far stays. */
    private void unpack() throws IOException {
        int start = gif.codeBits;
        if (start < 1 || start > 11) {
            return;
        }
        long[] tail = this.tail;
        short[] rest = this.rest;
        short[] length = this.length;
        byte[] head = this.head;
        byte[] data = this.data;
        byte[] out = this.out;
        int clear = 1 << start;
        for (int i = 0; i < clear; i++) {
            tail[i] = i & 0xFF;
            head[i] = (byte) i;
            length[i] = 1;
        }
        int free = clear + 2;
        int size = start + 1;
        int last = -1;
        long bits = 0;
        int have = 0;
        int at = 0;
        int end = 0;
        int n = 0;
        while (true) {
            if (have < size) {
                if (end - at >= 4) {
                    bits |= ((int) INT.get(data, at) & 0xFFFFFFFFL) << have;
                    at += 4;
                    have += 32;
                } else if (at < end) {
                    bits |= (data[at++] & 0xFFL) << have;
                    have += 8;
                } else {
                    end = gif.data(data);
                    at = 0;
                    if (end == 0) {
                        break;
                    }
                }
                continue;
            }
            int code = (int) bits & (1 << size) - 1;
            bits >>>= size;
            have -= size;
            if (code == clear) {
                free = clear + 2;
                size = start + 1;
                last = -1;
                continue;
            }
            if (code == clear + 1) {
                break;
            }
            if (last < 0) {
                if (code > clear) {
                    break;
                }
            } else if (code > free) {
                break;
            } else if (free < CODES) { // a full table stays as it is until it is cleared
                byte pixel = head[code == free ? last : code];
                int used = length[last] & 7;
                if (used == 0) {
                    tail[free] = pixel & 0xFFL;
                    rest[free] = (short) last;
                } else {
                    tail[free] = tail[last] | (pixel & 0xFFL) << (used << 3);
                    rest[free] = rest[last];
                }
                head[free] = head[last];
                length[free] = (short) (length[last] + 1);
                free++;
            }
            if (free >= 1 << size && size < 12) {
                size++;
            }
            last = code;
            int count = length[code];
            for (int o = n + (count - 1 & ~7); o >= n; o -= 8) {
                LONG.set(out, o, tail[code]);
                code = rest[code];
            }
            n += count;
            if (n >= OUT) {
                if (!paint(n)) {
                    return;
                }
                n = 0;
            }
        }
        paint(n);
    }

    /** Puts pixels on the canvas. False if no more are needed. */
    private boolean paint(int count) {
        int[] canvas = this.canvas;
        int[] colors = gif.colors;
        byte[] out = this.out;
        int at = 0;
        while (at < count && rowsLeft > 0) {
            int n = Math.min(count - at, gif.w - x);
            int row = gif.top + y;
            if (row < bottom) {
                int to = row * gif.width + gif.left + x;
                int seen = Math.min(n, right - gif.left - x);
                for (int i = 0; i < seen; i++) {
                    int color = colors[out[at + i] & 0xFF];
                    if (color != 0) {
                        canvas[to + i] = color;
                    }
                }
            } else if (!gif.interlaced) {
                return false;
            }
            at += n;
            x += n;
            if (x == gif.w) {
                x = 0;
                rowsLeft--;
                y += gif.interlaced ? PASS_STEP[pass] : 1;
                while (gif.interlaced && y >= gif.h && pass < 3) {
                    y = PASS_START[++pass];
                }
            }
        }
        return rowsLeft > 0;
    }
}
