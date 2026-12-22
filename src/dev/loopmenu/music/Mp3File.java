package dev.loopmenu.music;

import dev.loopmenu.music.mp3.Header;
import java.io.IOException;

/** Finds the MP3 frames in a file, past tags and damage. */
final class Mp3File {
    static final String UNREADABLE = "This file is not a playable MP3.";
    /** Most junk skipped before the first frame, and between two frames. */
    private static final int FIRST_SEARCH = 16 << 20;
    private static final int NEXT_SEARCH = 4 << 20;

    final FileWindow in;
    /** Audio lies between these positions. */
    final long audioStart;
    final long audioEnd;
    /** Position and header of the first frame that holds sound. */
    final long first;
    final int firstHeader;

    // From the Xing, Info or VBRI frame. -1 means unknown.
    int frames = -1;
    int bytes = -1;
    int delay = -1;
    int padding = -1;

    Mp3File(FileWindow in) throws IOException {
        this.in = in;
        audioStart = afterId3(0);
        audioEnd = beforeEndTags();
        long pos = find(audioStart, audioEnd, FIRST_SEARCH, 0);
        if (pos < 0 && audioStart > 0) {
            pos = find(10, audioEnd, FIRST_SEARCH, 0); // the tag gave a wrong size
        }
        if (pos < 0) {
            throw new IOException(UNREADABLE);
        }
        if (readInfo(pos)) {
            // The info frame holds no sound. It may be followed by junk, or by nothing at all.
            int h = header(pos);
            long next = pos + Header.size(h);
            if (!Header.valid(header(next)) || next + 4 > audioEnd) {
                next = find(next, audioEnd, NEXT_SEARCH, h);
                if (next < 0) {
                    throw new IOException("This MP3 has no sound in it.");
                }
            }
            pos = next;
        }
        first = pos;
        firstHeader = header(pos);
        if (first + Header.size(firstHeader) > audioEnd) {
            throw new IOException("This MP3 has no sound in it.");
        }
    }

    int header(long pos) throws IOException {
        return in.at(pos) == 0xFF ? in.number(pos, 4) : 0;
    }

    /** Skips ID3v2 tags. */
    long afterId3(long pos) throws IOException {
        for (int i = 0; i < 16 && in.has(pos, "ID3"); i++) {
            long size = Mp3Tags.id3Size(in, pos);
            if (size < 0 || pos + size >= in.size()) {
                break;
            }
            pos += size;
        }
        return pos;
    }

    private long beforeEndTags() throws IOException {
        long end = in.size();
        for (int i = 0; i < 4; i++) {
            if (end >= 128 && in.has(end - 128, "TAG")) {
                end -= 128;
            } else if (end >= 32 && in.has(end - 32, "APETAGEX")) {
                long size = Integer.toUnsignedLong(Integer.reverseBytes(in.number(end - 20, 4)));
                if ((in.at(end - 9) & 0x80) != 0) {
                    size += 32; // header
                }
                if (size < 32 || size > end) {
                    break;
                }
                end -= size;
            } else {
                break;
            }
        }
        return Math.max(end, audioStart);
    }

    /**
     * Finds the next run of frames, or returns -1. At the end of the audio fewer frames are enough, but if a
     * known header is given they have to be of the same kind.
     */
    long find(long from, long end, int limit, int known) throws IOException {
        long stop = Math.min(end - 4, from + limit);
        for (long pos = from; pos <= stop; pos++) {
            int b = in.at(pos);
            if (b < 0) {
                return -1;
            }
            if (b != 0xFF || (in.at(pos + 1) & 0xE0) != 0xE0) {
                continue;
            }
            int h = header(pos);
            if (!Header.valid(h)) {
                continue;
            }
            long next = pos;
            int count = 0;
            int other = h;
            while (count < 3 && next + 4 <= end && Header.valid(other) && Header.sameStream(h, other)) {
                count++;
                next += Header.size(other);
                other = header(next);
            }
            if (count == 3) {
                return pos;
            }
            if (next + 4 > end && (count == 2 || next <= end) && (known == 0 || Header.sameStream(h, known))) {
                return pos;
            }
        }
        return -1;
    }

    long findNext(long from, int known) throws IOException {
        return find(from, audioEnd, NEXT_SEARCH, known);
    }

    /** Whether the frame is an encoder's info frame, which must not be played. */
    boolean isInfo(long pos, Header h) throws IOException {
        long tag = pos + 4 + h.sideInfo();
        if (in.at(tag) != 'X' && in.at(tag) != 'I' && in.at(pos + 36) != 'V' && !h.checksums()) {
            return false;
        }
        return xing(pos, h) >= 0 || in.has(pos + 36, "VBRI");
    }

    private long xing(long pos, Header h) throws IOException {
        for (int crc = 0; crc <= (h.checksums() ? 2 : 0); crc += 2) {
            long tag = pos + 4 + crc + h.sideInfo();
            if (in.has(tag, "Xing") || in.has(tag, "Info")) {
                return tag;
            }
        }
        return -1;
    }

    private boolean readInfo(long pos) throws IOException {
        Header h = Header.of(header(pos));
        long tag = xing(pos, h);
        if (tag < 0) {
            if (in.has(pos + 36, "VBRI")) {
                bytes = in.number(pos + 46, 4);
                frames = in.number(pos + 50, 4);
                return true;
            }
            return false;
        }
        int flags = in.number(tag + 4, 4);
        long p = tag + 8;
        if ((flags & 1) != 0) {
            frames = in.number(p, 4);
            p += 4;
        }
        if ((flags & 2) != 0) {
            bytes = in.number(p, 4);
            p += 4;
        }
        if ((flags & 4) != 0) {
            p += 100;
        }
        if ((flags & 8) != 0) {
            p += 4;
        }
        if (p + 24 <= pos + h.size() && (in.has(p, "LAME") || in.has(p, "Lav") || in.has(p, "L3.9"))) {
            int both = in.number(p + 21, 3);
            if (both != 0) {
                delay = both >>> 12;
                padding = both & 0xFFF;
            }
        }
        return true;
    }

    /** Samples to drop at the start of the decoded stream. */
    int skipStart() {
        return Math.max(0, delay) + Header.DECODER_DELAY;
    }

    /** Samples to drop at the end of the decoded stream. */
    int skipEnd() {
        return Math.max(0, padding - Header.DECODER_DELAY);
    }

    /** Playing time, from the info frame or the frame headers. */
    double seconds() throws IOException {
        Header h = Header.of(firstHeader);
        double count;
        long there = audioEnd - first;
        if (frames > 0 && (long) frames * 24 <= there + 4096) {
            count = frames;
            if (bytes > 0 && there < bytes * 0.98) { // cut off
                count = count * there / bytes;
            }
        } else {
            // Walk over the headers. In a very large file, take the first part for the whole.
            long pos = first;
            long limit = Math.min(audioEnd, first + (64 << 20));
            count = 0;
            boolean constant = true;
            while (pos + 4 <= limit) {
                int header = header(pos);
                if (!Header.valid(header)) {
                    pos = findNext(pos + 1, firstHeader);
                    if (pos < 0) {
                        pos = limit;
                        break;
                    }
                    continue;
                }
                constant &= ((header ^ firstHeader) & 0xF000) == 0;
                pos += Header.size(header);
                count++;
                if (count == 400 && constant) {
                    break;
                }
            }
            count = count * there / Math.max(1, Math.min(pos, audioEnd) - first);
        }
        double samples = count * h.samples() - skipStart() - skipEnd();
        return Math.max(0, samples) / h.frequency();
    }
}
