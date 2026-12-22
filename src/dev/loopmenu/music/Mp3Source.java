package dev.loopmenu.music;

import dev.loopmenu.music.mp3.Header;
import dev.loopmenu.music.mp3.LayerIIIDecoder;
import java.io.IOException;
import java.nio.file.Path;

/** Endless stereo source at 44.1 kHz from an MP3 file. The end joins the start without a gap. */
final class Mp3Source implements LoopSource {
    private static final int FRAME = 1152;
    /** Most samples held back to drop the encoder's padding. */
    private static final int HOLD = 4096;
    /** Keeps a damaged frame from being much louder than the song. */
    private static final float LOUDEST = 1.5f;

    private final FileWindow in;
    private final Mp3File file;
    private final byte[] frame = new byte[2048];
    private final float[][] pcm = new float[2][FRAME];

    // Decoded samples at the file's rate, waiting.
    private final float[] left = new float[HOLD + 2 * FRAME];
    private final float[] right = new float[HOLD + 2 * FRAME];
    private int count;
    private int taken;

    private LayerIIIDecoder decoder;
    private int current; // header the decoder was made for
    private long pos;
    private boolean ended;
    private boolean trim;
    private int skip;
    private int hold;
    private long framesSeen;
    private long goodFrames;
    private long emitted;
    int loops;

    private int rate;
    private Resampler resampler; // null at 44.1 kHz
    private final Resampler[] resamplers = new Resampler[9];

    Mp3Source(Path path) throws IOException {
        in = new FileWindow(path);
        try {
            file = new Mp3File(in);
            trim = true;
            rewind();
            while (goodFrames == 0 && !ended) {
                count = 0; // only a check that something can be decoded
                taken = 0;
                decodeFrame();
            }
            if (goodFrames == 0) {
                throw new IOException(Mp3File.UNREADABLE);
            }
            rewind();
        } catch (Throwable e) {
            in.close();
            throw e;
        }
    }

    /** Samples per second of the file at this point. */
    int rate() {
        return rate;
    }

    private void rewind() {
        pos = file.first;
        ended = false;
        framesSeen = 0;
        goodFrames = 0;
        emitted = 0;
        count = 0;
        taken = 0;
        skip = trim ? file.skipStart() : 0;
        hold = trim ? file.skipEnd() : 0;
        start(file.firstHeader);
    }

    private void start(int header) {
        Header h = Header.of(header);
        decoder = new LayerIIIDecoder(h);
        current = header;
        rate = h.frequency();
        Resampler next = null;
        if (rate != SongPlayer.RATE) {
            int slot = h.version() * 3 + h.sampleFrequency();
            next = resamplers[slot];
            if (next == null) {
                next = resamplers[slot] = new Resampler(rate, SongPlayer.RATE);
            } else if (next != resampler) {
                next.reset();
            }
        }
        resampler = next;
    }

    @Override
    public int read(float[] outL, float[] outR, int offset, int max) throws IOException {
        while (true) {
            Resampler r = resampler;
            if (r != null) {
                int n = r.pull(outL, outR, offset, max);
                if (n > 0) {
                    return n;
                }
            }
            // While frames remain, the last samples may turn out to be padding.
            int n = count - taken - (ended ? 0 : hold);
            if (n > 0) {
                if (r != null) {
                    n = r.push(left, right, taken, n);
                } else {
                    n = Math.min(n, max);
                    System.arraycopy(left, taken, outL, offset, n);
                    System.arraycopy(right, taken, outR, offset, n);
                }
                taken += n;
                emitted += n;
                if (r == null) {
                    return n;
                }
            } else if (!ended) {
                decodeFrame();
            } else {
                if (goodFrames == 0) {
                    throw new IOException(Mp3File.UNREADABLE);
                }
                if (emitted == 0) {
                    if (!trim) {
                        throw new IOException("This MP3 has no sound in it.");
                    }
                    trim = false; // the info frame claims that all of it is padding
                }
                rewind();
                loops++;
            }
        }
    }

    /** Decodes one frame, or marks the end. */
    private void decodeFrame() throws IOException {
        int h = pos + 4 <= file.audioEnd ? file.header(pos) : 0;
        if (pos + 4 > file.audioEnd) {
            end();
            return;
        }
        if (!Header.valid(h) || !Header.sameStream(h, current)) {
            // Damage, a tag between joined files, or a change of the sample rate.
            long tagged = file.afterId3(pos);
            pos = file.findNext(tagged, current);
            if (pos < 0) {
                end();
                return;
            }
            h = file.header(pos);
            if (!Header.sameStream(h, current)) {
                if (count - taken > 0) {
                    flush();
                }
                start(h);
            } else {
                decoder.seek_notify();
            }
        }
        Header header = Header.of(h);
        int size = header.size();
        if (pos + size > file.audioEnd || in.read(pos, frame, size) < size) {
            end(); // cut off
            return;
        }
        long next = pos + size;
        if (file.isInfo(pos, header)) {
            pos = next;
            return;
        }
        boolean good = decoder.decode(header, frame, 4, pcm);
        framesSeen++;
        if (good) {
            goodFrames++;
        }
        if (next + 4 <= file.audioEnd && !Header.valid(file.header(next)) && !in.has(next, "ID3")) {
            // Either the next header is damaged, or this one is and the size is wrong.
            long found = file.findNext(pos + 4, current);
            decoder.seek_notify();
            if (found < 0) {
                next = file.audioEnd;
            } else {
                next = found;
            }
        }
        pos = next;
        append(header.samples());
    }

    private void append(int n) {
        int drop = Math.min(skip, n);
        skip -= drop;
        n -= drop;
        if (taken > 0) {
            count -= taken;
            System.arraycopy(left, taken, left, 0, count);
            System.arraycopy(right, taken, right, 0, count);
            taken = 0;
        }
        copy(pcm[0], drop, left, n);
        copy(pcm[1], drop, right, n);
        count += n;
    }

    private void copy(float[] from, int at, float[] to, int n) {
        for (int i = 0; i < n; i++) {
            float v = from[at + i];
            // Written so that a NaN becomes 0.
            to[count + i] = v >= -LOUDEST && v <= LOUDEST ? v : v > 0 ? LOUDEST : v < 0 ? -LOUDEST : 0f;
        }
    }

    private void end() {
        ended = true;
        // A file that was cut off has lost its padding, too.
        if (hold > 0 && (file.frames <= 0 || Math.abs(framesSeen - file.frames) <= 1)) {
            count = Math.max(taken, count - hold);
        }
    }

    /** Before the rate changes: what waits belongs to the old rate. At most a few milliseconds are dropped. */
    private void flush() {
        count = 0;
        taken = 0;
        hold = 0;
    }

    @Override
    public void close() {
        in.close();
    }
}
