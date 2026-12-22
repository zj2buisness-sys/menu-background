package dev.loopmenu.music;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/** Title and artist from ID3v2, APE, ID3v1 and Vorbis tags. Reads only what it needs. */
final class Mp3Tags {
    static final int MAX_LENGTH = 80;
    /** Most bytes of one text that are read. */
    private static final int MAX_TEXT = 2048;
    /** Most bytes read through in a tag that can only be read in order. */
    private static final int MAX_WALK = 32 << 20;
    private static final Charset LATIN = Charset.isSupported("windows-1252")
            ? Charset.forName("windows-1252") : StandardCharsets.ISO_8859_1;

    String title = "";
    String artist = "";

    private void set(boolean isTitle, String text) {
        text = clean(text);
        if (isTitle && title.isEmpty()) {
            title = text;
        } else if (!isTitle && artist.isEmpty()) {
            artist = text;
        }
    }

    private boolean complete() {
        return !title.isEmpty() && !artist.isEmpty();
    }

    /** Without control characters, Minecraft formatting codes and extra spaces, and not too long. */
    static String clean(String text) {
        StringBuilder out = new StringBuilder();
        boolean space = false;
        int count = 0;
        for (int i = 0; i < text.length() && count < MAX_LENGTH; ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c == '\u00A7') {
                if (i < text.length()) {
                    i += Character.charCount(text.codePointAt(i));
                }
                continue;
            }
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = out.length() > 0;
                continue;
            }
            int type = Character.getType(c);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE
                    || type == Character.UNASSIGNED || c == 0xFFFD) {
                continue;
            }
            int need = Character.charCount(c) + (space ? 1 : 0);
            if (count + need > MAX_LENGTH) {
                break;
            }
            if (space) {
                out.append(' ');
                space = false;
            }
            out.appendCodePoint(c);
            count += need;
        }
        return out.toString();
    }

    static Mp3Tags ofMp3(FileWindow in) throws IOException {
        Mp3Tags tags = new Mp3Tags();
        long pos = 0;
        for (int i = 0; i < 16 && !tags.complete() && in.has(pos, "ID3"); i++) {
            long size = id3Size(in, pos);
            if (size < 0) {
                break;
            }
            tags.readId3(in, pos, Math.min(size, in.size() - pos));
            pos += size;
        }
        long end = in.size();
        boolean v1 = end >= 128 && in.has(end - 128, "TAG");
        if (!tags.complete()) {
            tags.readApe(in, v1 ? end - 128 : end);
        }
        if (v1 && !tags.complete()) {
            byte[] b = new byte[60];
            in.read(end - 125, b, 60);
            tags.set(true, upToZero(new String(b, 0, 30, LATIN)));
            tags.set(false, upToZero(new String(b, 30, 30, LATIN)));
        }
        return tags;
    }

    /** Size of the ID3v2 tag here including its header, or -1 if this is none. */
    static long id3Size(FileWindow in, long pos) throws IOException {
        int size = in.number(pos + 6, 4);
        if (in.at(pos + 3) > 15 || (size & 0x80808080) != 0 || pos + 10 > in.size()) {
            return -1;
        }
        boolean footer = in.at(pos + 3) == 4 && (in.at(pos + 5) & 0x10) != 0;
        return syncsafe(size) + 10L + (footer ? 10 : 0);
    }

    private static int syncsafe(int n) {
        return n & 0x7F | (n >> 1) & 0x3F80 | (n >> 2) & 0x1FC000 | (n >> 3) & 0xFE00000;
    }

    /** Reads a tag from front to back, taking out the bytes that unsynchronisation put in. */
    private static final class Reader {
        final FileWindow in;
        final long end;
        final boolean unsync;
        long pos;
        int walked;

        Reader(FileWindow in, long pos, long end, boolean unsync) {
            this.in = in;
            this.pos = pos;
            this.end = end;
            this.unsync = unsync;
        }

        int read() throws IOException {
            if (pos >= end) {
                return -1;
            }
            int b = in.at(pos++);
            if (unsync && b == 0xFF && pos < end && in.at(pos) == 0) {
                pos++;
            }
            return b;
        }

        int number(int bytes) throws IOException {
            int n = 0;
            for (int i = 0; i < bytes; i++) {
                n = n << 8 | Math.max(0, read());
            }
            return n;
        }

        void skip(long n) throws IOException {
            if (!unsync) {
                pos += n;
                return;
            }
            for (; n > 0 && pos < end; n--) {
                if (++walked > MAX_WALK) {
                    pos = end;
                }
                read();
            }
        }
    }

    private void readId3(FileWindow in, long start, long size) throws IOException {
        int version = in.at(start + 3);
        int flags = in.at(start + 5);
        if (version < 2 || version > 4 || version == 2 && (flags & 0x40) != 0) {
            return;
        }
        boolean unsync = (flags & 0x80) != 0;
        Reader r = new Reader(in, start + 10, start + size, unsync && version < 4);
        if ((flags & 0x40) != 0) { // extended header
            int n = r.number(4);
            r.skip(version == 4 ? Math.max(0, syncsafe(n) - 4) : Integer.toUnsignedLong(n));
        }
        int idLength = version == 2 ? 3 : 4;
        for (int i = 0; i < 4096 && !complete() && r.pos < r.end; i++) {
            StringBuilder id = new StringBuilder();
            for (int k = 0; k < idLength; k++) {
                int c = r.read();
                if (!(c >= 'A' && c <= 'Z' || c >= '0' && c <= '9')) {
                    return; // padding
                }
                id.append((char) c);
            }
            long length = Integer.toUnsignedLong(r.number(idLength));
            int format = version == 2 ? 0 : r.number(2) & 0xFF;
            if (version == 4) {
                length = v4Length(in, r.pos, r.end, (int) length);
            }
            boolean isTitle = id.toString().equals("TIT2") || id.toString().equals("TT2");
            boolean isArtist = id.toString().equals("TPE1") || id.toString().equals("TP1");
            boolean packed = (format & (version == 4 ? 0x0C : 0xC0)) != 0;
            if (length > r.end - r.pos) {
                return;
            }
            if (!isTitle && !isArtist || packed) {
                r.skip(length);
                continue;
            }
            int n = (int) Math.min(length, MAX_TEXT);
            byte[] data = new byte[n];
            int got = 0;
            for (int b; got < n && (b = r.read()) >= 0; ) {
                data[got++] = (byte) b;
            }
            r.skip(length - n);
            int from = 0;
            if (version == 4) {
                if ((format & 0x02) != 0 || unsync) {
                    got = resync(data, got);
                }
                from = ((format & 0x40) != 0 ? 1 : 0) + ((format & 0x01) != 0 ? 4 : 0);
            } else if (version == 3 && (format & 0x20) != 0) {
                from = 1;
            }
            if (got > from + 1) {
                set(isTitle, text(data, from, got));
            }
        }
    }

    /** Version 2.4 lengths should be syncsafe, but some programs write plain ones. */
    private static long v4Length(FileWindow in, long pos, long end, int raw) throws IOException {
        long plain = Integer.toUnsignedLong(raw);
        if ((raw & 0x80808080) != 0) {
            return plain;
        }
        long safe = syncsafe(raw);
        if (safe == plain || frameFollows(in, pos + safe, end) || !frameFollows(in, pos + plain, end)) {
            return safe;
        }
        return plain;
    }

    private static boolean frameFollows(FileWindow in, long pos, long end) throws IOException {
        if (pos >= end) {
            return pos == end;
        }
        int c = in.at(pos);
        int d = in.at(pos + 3);
        return c == 0 || c >= 'A' && c <= 'Z' && (d >= 'A' && d <= 'Z' || d >= '0' && d <= '9');
    }

    private static int resync(byte[] data, int length) {
        int n = 0;
        for (int i = 0; i < length; i++) {
            data[n++] = data[i];
            if (data[i] == (byte) 0xFF && i + 1 < length && data[i + 1] == 0) {
                i++;
            }
        }
        return n;
    }

    /** The first text in a frame, whose first byte tells the encoding. */
    private static String text(byte[] data, int from, int to) {
        int encoding = data[from++];
        if (encoding == 1 || encoding == 2) {
            Charset charset = StandardCharsets.UTF_16BE;
            if (to - from >= 2) {
                int mark = (data[from] & 0xFF) << 8 | data[from + 1] & 0xFF;
                if (mark == 0xFFFE) {
                    charset = StandardCharsets.UTF_16LE;
                    from += 2;
                } else if (mark == 0xFEFF) {
                    from += 2;
                } else if (encoding == 1) {
                    charset = StandardCharsets.UTF_16LE;
                }
            }
            return upToZero(new String(data, from, (to - from) & ~1, charset));
        }
        return upToZero(new String(data, from, to - from, encoding == 3 ? StandardCharsets.UTF_8 : LATIN));
    }

    private static String upToZero(String s) {
        int end = s.indexOf(0);
        return end < 0 ? s : s.substring(0, end);
    }

    private void readApe(FileWindow in, long end) throws IOException {
        if (end < 32 || !in.has(end - 32, "APETAGEX")) {
            return;
        }
        long pos = end - Integer.toUnsignedLong(Integer.reverseBytes(in.number(end - 20, 4)));
        for (int i = 0; i < 1024 && pos >= 0 && pos < end - 32 && !complete(); i++) {
            long length = Integer.toUnsignedLong(Integer.reverseBytes(in.number(pos, 4)));
            pos += 8;
            StringBuilder key = new StringBuilder();
            for (int c; (c = in.at(pos++)) > 0; ) {
                key.append((char) c);
                if (key.length() > 255) {
                    return;
                }
            }
            boolean isTitle = key.toString().equalsIgnoreCase("title");
            if (isTitle || key.toString().equalsIgnoreCase("artist")) {
                byte[] data = new byte[(int) Math.min(length, MAX_TEXT)];
                int n = in.read(pos, data, data.length);
                set(isTitle, upToZero(new String(data, 0, n, StandardCharsets.UTF_8)));
            }
            pos += length;
        }
    }

    // ------------------------------------------------------------------ Ogg Vorbis

    /** Walks over the bytes of the first logical stream, leaving out the page headers. */
    private static final class Pages {
        final FileWindow in;
        long pos;
        long pageEnd;
        long next;
        int serial;

        Pages(FileWindow in) throws IOException {
            this.in = in;
            serial = in.number(14, 4);
        }

        private boolean page() throws IOException {
            for (int i = 0; i < 100_000 && in.has(next, "OggS"); i++) {
                int segments = in.at(next + 26);
                long body = next + 27 + segments;
                int size = 0;
                for (int k = 0; k < segments; k++) {
                    size += Math.max(0, in.at(next + 27 + k));
                }
                boolean ours = in.number(next + 14, 4) == serial;
                next = body + size;
                if (ours && size > 0) {
                    pos = body;
                    pageEnd = next;
                    return true;
                }
            }
            return false;
        }

        int read() throws IOException {
            if (pos >= pageEnd && !page()) {
                return -1;
            }
            return in.at(pos++);
        }

        long little() throws IOException {
            long n = 0;
            for (int i = 0; i < 4; i++) {
                n |= (long) Math.max(0, read()) << (8 * i);
            }
            return n;
        }

        boolean skip(long n) throws IOException {
            while (n > 0) {
                if (pos >= pageEnd && !page()) {
                    return false;
                }
                long step = Math.min(n, pageEnd - pos);
                pos += step;
                n -= step;
            }
            return true;
        }
    }

    static SongSources.Info ofOgg(FileWindow in) throws IOException {
        Pages p = new Pages(in);
        if (p.read() != 1 || !in.has(p.pos, "vorbis")) {
            throw new IOException("This Ogg file is not a Vorbis song.");
        }
        p.skip(6 + 4);
        int channels = p.read();
        long rate = p.little();
        if (channels < 1 || rate < 1) {
            throw new IOException("This file is not a playable Ogg Vorbis song.");
        }
        p.skip(p.pageEnd - p.pos);
        Mp3Tags tags = new Mp3Tags();
        if (p.read() == 3 && p.skip(6) && p.skip(p.little())) {
            long items = Math.min(p.little(), 4096);
            for (long i = 0; i < items && !tags.complete(); i++) {
                long length = p.little();
                byte[] data = new byte[(int) Math.min(length, MAX_TEXT)];
                int n = 0;
                for (int b; n < data.length && (b = p.read()) >= 0; ) {
                    data[n++] = (byte) b;
                }
                String text = new String(data, 0, n, StandardCharsets.UTF_8);
                int eq = text.indexOf('=');
                if (eq > 0) {
                    String key = text.substring(0, eq);
                    if (key.equalsIgnoreCase("title")) {
                        tags.set(true, text.substring(eq + 1));
                    } else if (key.equalsIgnoreCase("artist")) {
                        tags.set(false, text.substring(eq + 1));
                    }
                }
                if (n < data.length || !p.skip(length - n)) {
                    break;
                }
            }
        }
        return new SongSources.Info(tags.title, tags.artist, oggSamples(in, p.serial) / (double) rate);
    }

    /** The last position written in the stream. A page is at most 65307 bytes long. */
    private static long oggSamples(FileWindow in, int serial) throws IOException {
        long stop = Math.max(0, in.size() - 4 * 65536);
        for (long pos = in.size() - 27; pos >= stop; pos--) {
            if (in.at(pos) == 'O' && in.has(pos, "OggS") && in.number(pos + 14, 4) == serial) {
                long samples = Long.reverseBytes((long) in.number(pos + 6, 4) << 32
                        | Integer.toUnsignedLong(in.number(pos + 10, 4)));
                if (samples >= 0) {
                    return samples;
                }
            }
        }
        return 0;
    }
}
