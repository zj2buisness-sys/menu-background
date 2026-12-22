package dev.loopmenu.music;

import dev.loopmenu.music.mp3.Header;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;

/**
 * Makes the copy of a file that goes to the hub: the same picture or sound, bit for bit, without what else files carry,
 * such as the place where a photo was taken, names, comments, covers, and anything hidden behind the end. Only what is
 * known to be needed is copied. The original is only read.
 */
final class HubCleaner {
    static final String FAILED = "The hidden details in this file (such as where a photo was taken) could not be removed, "
        + "so it was not sent. Save it again with another program and share that file.";
    static final long MAX_BYTES = 64L << 20;
    private static final Set<String> PNG_KEEP = Set.of("IHDR", "PLTE", "IDAT", "IEND", "tRNS", "gAMA", "cHRM", "sRGB", "iCCP",
        "cICP", "sBIT", "bKGD", "pHYs", "hIST", "sPLT", "mDCV", "cLLI", "acTL", "fcTL", "fdAT");
    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int k = 0; k < 8; k++) r = r << 1 ^ (r < 0 ? 0x04C11DB7 : 0);
            CRC[i] = r;
        }
    }

    private final byte[] in;
    private final ByteArrayOutputStream out;
    private int pos;

    private HubCleaner(byte[] in) {
        this.in = in;
        out = new ByteArrayOutputStream(in.length + 64);
    }

    /** {@code ext}: gif, png, jpg, mp3 or ogg, as the content says. Fails, with a sentence, rather than let anything through. */
    static void clean(Path from, Path to, String ext) throws HubException {
        try {
            Files.write(to, clean(Files.readAllBytes(from), from, ext));
            // The copy has to be the same picture or song for the mod too.
            boolean same;
            if (ext.equals("mp3") || ext.equals("ogg")) {
                double a = SongSources.probe(from).seconds();
                same = Math.abs(a - SongSources.probe(to).seconds()) <= Math.max(0.5, a * 0.02);
            } else {
                same = WallpaperSources.probe(from).equals(WallpaperSources.probe(to));
            }
            if (!same) throw new IOException("The copy differs.");
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            throw new HubException(FAILED, "not_cleaned", 0, e);
        }
    }

    private static byte[] clean(byte[] bytes, Path file, String ext) throws IOException {
        HubCleaner c = new HubCleaner(bytes);
        switch (ext) {
            case "jpg" -> c.jpeg();
            case "png" -> c.png();
            case "gif" -> c.gif();
            case "ogg" -> c.ogg();
            case "mp3" -> c.mp3(file);
            default -> throw new IOException("unknown type");
        }
        return c.out.toByteArray();
    }

    private static IOException cutOff() { return new IOException("cut off"); }

    private int u8(int at) throws IOException {
        if (at < 0 || at >= in.length) throw cutOff();
        return in[at] & 0xFF;
    }

    private int u16(int at) throws IOException { return u8(at) << 8 | u8(at + 1); }

    private int u32(int at) throws IOException { return u16(at) << 16 | u16(at + 2); }

    private boolean has(int at, String text) {
        if (at < 0 || at + text.length() > in.length) return false;
        for (int i = 0; i < text.length(); i++) if (in[at + i] != (byte) text.charAt(i)) return false;
        return true;
    }

    private void copy(int from, int count) throws IOException {
        if (count < 0 || from < 0 || count > in.length - from) throw cutOff();
        out.write(in, from, count);
    }

    // ---- JPEG ----

    private void jpeg() throws IOException {
        copy(0, 2);
        pos = 2;
        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        int orientation = 1;
        int start = out.size();
        while (true) {
            while (u8(pos) != 0xFF) pos++;
            while (u8(pos) == 0xFF) pos++;
            int marker = u8(pos++);
            if (marker == 0xD9) break;
            if (marker < 2 || marker >= 0xD0 && marker <= 0xD8) continue; // these have no content
            int length = u16(pos);
            int data = pos + 2;
            if (length < 2 || pos + length > in.length) throw cutOff();
            pos += length;
            if (marker == 0xE0) {
                if (!has(data, "JFIF\0") || length < 16) continue;
                out.write(new byte[] {(byte) 0xFF, (byte) 0xE0, 0, 16});
                copy(data, 12);
                out.write(new byte[2]); // no preview
            } else if (marker == 0xE1) {
                if (orientation == 1 && has(data, "Exif\0")) orientation = orientation(data, data + length - 2);
            } else if (marker < 0xE0 && marker >= 0xC0 || marker == 0xE2 && has(data, "ICC_PROFILE\0") || marker == 0xEE && has(data, "Adobe")) {
                out.write(0xFF);
                out.write(marker);
                copy(data - 2, length);
                if (marker == 0xDA && !scan()) break;
            }
        }
        out.write(0xFF);
        out.write(0xD9);
        if (orientation == 1) return;
        // A picture in a photo's own direction needs this one tag, and it goes before everything else but JFIF.
        byte[] all = out.toByteArray();
        int at = all.length > 20 && all[start + 1] == (byte) 0xE0 ? start + 18 : start;
        rest.write(all, 0, at);
        rest.write(new byte[] {(byte) 0xFF, (byte) 0xE1, 0, 34, 'E', 'x', 'i', 'f', 0, 0, 'M', 'M', 0, 42, 0, 0, 0, 8, 0, 1,
            1, 0x12, 0, 3, 0, 0, 0, 1, 0, (byte) orientation, 0, 0, 0, 0, 0, 0});
        rest.write(all, at, all.length - at);
        out.reset();
        rest.writeTo(out);
    }

    /** Copies the pixels that follow a scan header. False if the file ends in them. */
    private boolean scan() throws IOException {
        int from = pos;
        while (pos + 1 < in.length) {
            if (in[pos] == -1) {
                int next = in[pos + 1] & 0xFF;
                if (next == 0xFF) {
                    pos++;
                    continue;
                }
                if (next != 0 && (next < 0xD0 || next > 0xD7)) {
                    copy(from, pos - from);
                    return true;
                }
                pos++;
            }
            pos++;
        }
        int end = in.length > from && in[in.length - 1] == -1 ? in.length - 1 : in.length;
        copy(from, end - from);
        return false;
    }

    /** As {@link StillImage} reads it. */
    private int orientation(int data, int end) throws IOException {
        if (end - data < 14) return 1;
        int tiff = data + 6;
        boolean little = in[tiff] == 'I';
        long directory = tiff + (number(tiff + 4, 4, little) & 0xFFFFFFFFL);
        if (directory + 2 > end) return 1;
        int count = number((int) directory, 2, little);
        for (int i = 0; i < count; i++) {
            long entry = directory + 2 + i * 12L;
            if (entry + 12 > end) return 1;
            if (number((int) entry, 2, little) == 0x0112) {
                int type = number((int) entry + 2, 2, little);
                int value = number((int) entry + 8, type == 4 ? 4 : 2, little);
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private int number(int at, int bytes, boolean little) throws IOException {
        int value = 0;
        for (int i = 0; i < bytes; i++) value = value << 8 | u8(at + (little ? bytes - 1 - i : i));
        return value;
    }

    // ---- PNG ----

    private void png() throws IOException {
        copy(0, 8);
        pos = 8;
        while (true) {
            int length = u32(pos);
            if (length < 0 || length > in.length - pos - 12) throw cutOff();
            String type = new String(in, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if (PNG_KEEP.contains(type)) copy(pos, length + 12);
            else if ((in[pos + 4] & 0x20) == 0) throw new IOException("unknown part that matters");
            pos += length + 12;
            if (type.equals("IEND")) return;
        }
    }

    // ---- GIF ----

    private void gif() throws IOException {
        int flags = u8(10);
        pos = 13 + ((flags & 0x80) != 0 ? 3 * (2 << (flags & 7)) : 0);
        copy(0, pos);
        while (pos < in.length) {
            int kind = u8(pos++);
            if (kind == 0) continue;
            if (kind == 0x21) {
                extension();
            } else if (kind == 0x2C) {
                int local = u8(pos + 8);
                int head = 10 + ((local & 0x80) != 0 ? 3 * (2 << (local & 7)) : 0);
                out.write(kind);
                copy(pos, head);
                pos += head;
                blocks(true);
            } else {
                break; // the end mark, or garbage, where decoders stop too
            }
        }
        out.write(0x3B);
    }

    private void extension() throws IOException {
        int label = u8(pos++);
        int size = u8(pos);
        if (label == 0xF9 && size >= 4) { // timing and transparency
            out.write(new byte[] {0x21, (byte) 0xF9, 4});
            copy(pos + 1, 4);
            out.write(0);
        } else if (label == 0xFF && size == 11 && (has(pos + 1, "NETSCAPE2.0") || has(pos + 1, "ANIMEXTS1.0"))
            && u8(pos + 12) == 3 && u8(pos + 13) == 1) { // how often to repeat
            out.write(new byte[] {0x21, (byte) 0xFF});
            copy(pos, 16);
            out.write(0);
        }
        blocks(false);
    }

    /** Goes past a chain of blocks. If the file is cut off in one, the part that is there is kept. */
    private void blocks(boolean keep) {
        while (pos < in.length) {
            int size = in[pos++] & 0xFF;
            if (size == 0) break;
            int there = Math.min(size, in.length - pos);
            if (keep && there > 0) {
                out.write(there);
                out.write(in, pos, there);
            }
            pos += there;
        }
        if (keep) out.write(0);
    }

    // ---- MP3 ----

    /** Copies the frames, and so nothing that lies before, between or behind them. */
    private void mp3(Path file) throws IOException {
        try (FileWindow window = new FileWindow(file)) {
            Mp3File mp3 = new Mp3File(window);
            int end = Math.toIntExact(Math.min(mp3.audioEnd, in.length));
            long at = mp3.find(mp3.audioStart, end, in.length, 0);
            if (at < 0 || at > mp3.first) at = mp3.find(10, end, in.length, 0); // the tag gave a wrong size
            if (at < 0) throw cutOff();
            while (at >= 0 && at + 4 <= end) {
                int h = u32((int) at);
                if (!Header.valid(h) || !Header.sameStream(h, mp3.firstHeader)) {
                    at = mp3.findNext(at + 1, mp3.firstHeader);
                    continue;
                }
                int size = Header.size(h);
                if (at + size > end) break; // half a frame makes no sound
                copy((int) at, size);
                at += size;
            }
        }
    }

    // ---- Ogg Vorbis ----

    /** Copies the first song in the file with an empty list of comments. */
    private void ogg() throws IOException {
        int size = page(0);
        if (size < 0 || !has(28, "\u0001vorbis") || u8(26) != 1) throw new IOException("not plain Ogg Vorbis");
        int serial = u32(14);
        copy(0, size);
        pos = size;

        // The comments and the decoder's tables come next, in pages of their own.
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        byte[] tables = null;
        int packets = 0;
        int oldPages = 1;
        while (packets < 2) {
            nextPage(serial);
            int segments = u8(pos + 26);
            int data = pos + 27 + segments;
            for (int i = 0; i < segments; i++) {
                if (packets == 2) throw new IOException("sound in a header page");
                int n = u8(pos + 27 + i);
                packet.write(in, data, n);
                data += n;
                if (n == 255) continue;
                tables = packet.toByteArray();
                packet.reset();
                packets++;
            }
            oldPages++;
            pos = data;
        }
        if (!new String(tables, 0, Math.min(7, tables.length), StandardCharsets.ISO_8859_1).equals("\u0005vorbis")) throw new IOException("no tables");
        byte[] comments = "\u0003vorbis\0\0\0\0\0\0\0\0\u0001".getBytes(StandardCharsets.ISO_8859_1);
        int newPages = 1 + headers(serial, comments, tables);

        while (pos < in.length) {
            size = page(pos);
            if (size < 0) {
                pos++; // damage, which players skip as well
                continue;
            }
            if (u32(pos + 14) == serial) {
                if ((u8(pos + 5) & 2) != 0) break; // another song begins
                byte[] page = Arrays.copyOfRange(in, pos, pos + size);
                // A gap in the numbers stays a gap.
                little(page, 18, Integer.reverseBytes(u32(pos + 18)) - oldPages + newPages);
                little(page, 22, crc(page, 0, size));
                out.write(page);
                if ((page[5] & 4) != 0) break;
            }
            pos += size;
        }
    }

    private void nextPage(int serial) throws IOException {
        while (true) {
            int size = page(pos);
            if (size < 0) throw new IOException("damaged start");
            if (u32(pos + 14) == serial) return;
            pos += size;
        }
    }

    /** The size of the undamaged page here, or -1. */
    private int page(int at) throws IOException {
        if (!has(at, "OggS\0") || at + 27 > in.length) return -1;
        int segments = u8(at + 26);
        if (at + 27 + segments > in.length) return -1;
        int size = 27 + segments;
        for (int i = 0; i < segments; i++) size += u8(at + 27 + i);
        if (at + size > in.length) return -1;
        return Integer.reverseBytes(u32(at + 22)) == crc(in, at, size) ? size : -1;
    }

    /** Writes the two packets into as many pages as they need, and gives that number. */
    private int headers(int serial, byte[] comments, byte[] tables) throws IOException {
        byte[] data = Arrays.copyOf(comments, comments.length + tables.length);
        System.arraycopy(tables, 0, data, comments.length, tables.length);
        byte[] sizes = new byte[2 + comments.length / 255 + tables.length / 255];
        Arrays.fill(sizes, (byte) 255);
        sizes[comments.length / 255] = (byte) (comments.length % 255);
        sizes[sizes.length - 1] = (byte) (tables.length % 255);
        int pages = 0;
        int done = 0;
        for (int i = 0; i < sizes.length; i += 255) {
            int segments = Math.min(255, sizes.length - i);
            int bytes = 0;
            boolean ends = false;
            for (int k = i; k < i + segments; k++) {
                bytes += sizes[k] & 0xFF;
                ends |= sizes[k] != -1;
            }
            byte[] page = new byte[27 + segments + bytes];
            System.arraycopy("OggS".getBytes(StandardCharsets.ISO_8859_1), 0, page, 0, 4);
            page[5] = (byte) (i > 0 && sizes[i - 1] == -1 ? 1 : 0); // goes on from the page before
            if (!ends) Arrays.fill(page, 6, 14, (byte) -1);
            little(page, 14, Integer.reverseBytes(serial));
            little(page, 18, ++pages);
            page[26] = (byte) segments;
            System.arraycopy(sizes, i, page, 27, segments);
            System.arraycopy(data, done, page, 27 + segments, bytes);
            done += bytes;
            little(page, 22, crc(page, 0, page.length));
            out.write(page);
        }
        return pages;
    }

    private static void little(byte[] to, int at, int value) {
        for (int i = 0; i < 4; i++) to[at + i] = (byte) (value >> 8 * i);
    }

    /** Of a page, with its own checksum taken as zero. */
    private static int crc(byte[] b, int from, int size) {
        int r = 0;
        for (int i = 0; i < size; i++) {
            int v = i >= 22 && i < 26 ? 0 : b[from + i] & 0xFF;
            r = r << 8 ^ CRC[r >>> 24 ^ v];
        }
        return r;
    }
}
