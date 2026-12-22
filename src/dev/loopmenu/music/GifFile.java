package dev.loopmenu.music;

import java.io.IOException;

/** Walks the blocks of a GIF: from one picture to the next, without decoding them. */
final class GifFile {
    final int width;
    final int height;
    // the current picture
    int left;
    int top;
    int w;
    int h;
    boolean interlaced;
    /** 0 or 1: stays, 2: is cleared, 3: what was there before comes back. */
    int disposal;
    int millis;
    /** Opaque ARGB by index; 0 is transparent. */
    final int[] colors = new int[256];
    int codeBits;

    private final GifInput in;
    private final long first;
    private final int[] global = new int[256];
    private final byte[] table = new byte[768];
    private int block; // bytes left in the current data block; 0: the data is over

    GifFile(GifInput in) throws IOException {
        this.in = in;
        in.seek(6);
        width = in.read16();
        height = in.read16();
        int flags = in.read();
        if (!in.skip(2)) {
            throw new IOException("This GIF is cut off.");
        }
        WallpaperSources.checkSize(width, height, WallpaperSources.MAX_GIF_PIXELS);
        if ((flags & 0x80) == 0) {
            // no colors for all pictures: a picture without its own ones is shown in grays
            for (int i = 0; i < 256; i++) {
                global[i] = 0xFF000000 | i * 0x010101;
            }
        } else {
            readColors(global, flags);
        }
        first = in.position();
    }

    void rewind() throws IOException {
        block = 0;
        in.seek(first);
    }

    private boolean readColors(int[] into, int flags) throws IOException {
        int count = 2 << (flags & 7);
        int bytes = in.read(table, 0, count * 3);
        for (int i = 0; i < 256; i++) {
            into[i] = i * 3 + 2 >= bytes ? 0
                    : 0xFF000000 | (table[i * 3] & 0xFF) << 16 | (table[i * 3 + 1] & 0xFF) << 8 | table[i * 3 + 2] & 0xFF;
        }
        return bytes == count * 3;
    }

    /** Goes to the next picture. False at the end, also if that comes too early or what follows is not GIF data. */
    boolean next() throws IOException {
        if (block > 0) {
            skipData();
        }
        int transparent = -1;
        disposal = 0;
        int delay = 0;
        while (true) {
            switch (in.read()) {
                case 0 -> {
                    // some programs leave a zero too many between blocks
                }
                case 0x21 -> {
                    int label = in.read();
                    block = Math.max(0, in.read());
                    if (label == 0xF9 && block >= 4) {
                        int flags = in.read();
                        int time = in.read16();
                        int index = in.read();
                        block -= 4;
                        if (index < 0) {
                            return false;
                        }
                        disposal = flags >> 2 & 7;
                        disposal = disposal == 4 ? 3 : disposal > 4 ? 0 : disposal;
                        transparent = (flags & 1) != 0 ? index : -1;
                        delay = time;
                        if (block == 0) {
                            block = Math.max(0, in.read());
                        }
                    }
                    skipData();
                }
                case 0x2C -> {
                    left = in.read16();
                    top = in.read16();
                    w = in.read16();
                    h = in.read16();
                    int flags = in.read();
                    if (flags < 0) {
                        return false;
                    }
                    interlaced = (flags & 0x40) != 0;
                    if ((flags & 0x80) == 0) {
                        System.arraycopy(global, 0, colors, 0, 256);
                    } else if (!readColors(colors, flags)) {
                        return false;
                    }
                    if (transparent >= 0) {
                        colors[transparent] = 0;
                    }
                    codeBits = in.read();
                    block = in.read();
                    if (block < 0 || block > 0 && !in.more()) {
                        block = 0;
                        return false; // cut off before the first pixel
                    }
                    if (w > 0 && h > 0) {
                        millis = delay <= 1 ? 100 : delay * 10;
                        return true;
                    }
                    skipData();
                }
                default -> { // the end mark, the end of the file, or garbage
                    return false;
                }
            }
        }
    }

    /** Pixel data of the current picture without the block lengths; 0 at its end. The array holds 255 or more. */
    int data(byte[] into) throws IOException {
        int n = 0;
        while (block > 0 && n + block <= into.length) {
            int got = in.read(into, n, block);
            n += got;
            block = got < block ? 0 : Math.max(0, in.read());
        }
        return n;
    }

    void skipData() throws IOException {
        while (block > 0) {
            block = in.skip(block) ? Math.max(0, in.read()) : 0;
        }
    }
}
