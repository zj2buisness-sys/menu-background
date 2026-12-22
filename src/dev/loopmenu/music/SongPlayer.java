package dev.loopmenu.music;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Streams the chosen song in a loop to the default audio device from one daemon thread, which is also the
 * only thread that opens, reads and closes song files.
 * Public methods only touch volatile fields, so they are safe to call every frame from the render thread.
 */
public final class SongPlayer {
    static final int RATE = 44100;
    /** Frames rendered per write (10 ms). */
    static final int CHUNK = 441;
    /** Most audio kept queued in the device (100 ms); bounds how late a slider change is heard. */
    static final int QUEUE = 4410;
    private static final long MS = 1_000_000L;
    private static final long TAIL = 150 * MS;
    private static final long RELEASE = 3000 * MS;
    private static final long STALL = 2000 * MS;
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");

    /** Audio output. write() is only called when the data fits, so it should not block. */
    interface Sink extends AutoCloseable {
        int queuedFrames();
        void write(byte[] pcm, int bytes) throws Exception;
        void start();
        /** Stops output and drops whatever is still queued. */
        void halt();
        @Override
        void close();
    }

    interface SinkFactory {
        Sink open() throws Exception;
    }

    interface SourceFactory {
        LoopSource open(Song song) throws Exception;
    }

    /** One choice of a song. Compared by identity, so choosing a song again later is a new choice. */
    private static final class Choice {
        final Song song;

        Choice(Song song) {
            this.song = song;
        }
    }

    private record SongError(Choice choice, String message) {
    }

    private final SinkFactory sinks;
    private final SourceFactory sources;
    private volatile Choice chosen;
    private volatile SongError error;
    /** Counts starts of playback; each one allows a broken song one more try. */
    private volatile int starts;
    private volatile boolean playing;
    private volatile boolean closed;
    private volatile boolean failed;
    private volatile float volume = 1f;
    private volatile float speed = 1f;
    private volatile Thread thread;

    public SongPlayer(Song initial) {
        this(initial, () -> new LineSink());
    }

    SongPlayer(Song initial, SinkFactory sinks) {
        this(initial, sinks, song -> SongSources.open(song));
    }

    SongPlayer(Song initial, SinkFactory sinks, SourceFactory sources) {
        this.chosen = new Choice(initial == null ? Song.BUILTIN : initial);
        this.sinks = sinks;
        this.sources = sources;
    }

    /**
     * Fades to another song, which starts from its beginning. The song that is already chosen is left alone,
     * unless it could not be played and its details have changed since.
     */
    public void setSong(Song s) {
        if (s == null || closed || failed) {
            return;
        }
        Song now = chosen.song;
        if (now.equals(s)) {
            return;
        }
        chosen = new Choice(s);
        LockSupport.unpark(thread);
    }

    private static boolean sameFile(Song a, Song b) {
        return Objects.equals(a.id(), b.id()) && Objects.equals(a.file(), b.file());
    }

    /** Why the chosen song cannot be played, or null if nothing is known to be wrong with it. */
    public String songError() {
        SongError e = error;
        return e != null && e.choice == chosen ? e.message : null;
    }

    public void setPlaying(boolean on) {
        if (closed || failed || playing == on) {
            return;
        }
        if (on) {
            starts++;
        }
        playing = on;
        Thread t = thread;
        if (t != null) {
            LockSupport.unpark(t);
        } else if (on) {
            startThread();
        }
    }

    /** Slider position 0..1; mapped to a perceptual gain. */
    public void setVolume(float v) {
        if (v == v) {
            volume = Math.max(0f, Math.min(1f, v));
        }
    }

    public void setSpeed(float s) {
        if (s == s) {
            speed = Math.max(0.5f, Math.min(2f, s));
        }
    }

    /** True once playback can never work, whatever the song. A bad song only sets {@link #songError()}. */
    public boolean failed() {
        return failed;
    }

    /** Fades out, releases the device and ends the thread. The player cannot be used again. */
    public void close() {
        closed = true;
        playing = false;
        LockSupport.unpark(thread);
    }

    private synchronized void startThread() {
        if (thread != null || closed) {
            return;
        }
        try {
            Thread t = new Thread(this::run, "Menu Background");
            t.setDaemon(true);
            thread = t;
            t.start();
        } catch (Throwable e) {
            fail("Could not start the menu song thread", e);
        }
    }

    private void fail(String message, Throwable e) {
        failed = true;
        playing = false;
        LOG.error(message, e);
    }

    private void run() {
        Sink sink = null;
        LoopSource source = null;
        try {
            Renderer renderer = null; // null exactly when source is
            Choice loaded = null;     // what source plays
            Choice broken = null;     // last choice that could not be played
            int brokenStart = 0;
            byte[] pcm = new byte[CHUNK * 4];
            boolean halted = true;
            boolean idle = false;
            boolean logged = false;
            long idleSince = 0;
            long lastWrite = 0;
            long lastPoll = 0;
            long nextTry = System.nanoTime();
            long backoff = 2000 * MS;
            while (true) {
                Thread.interrupted(); // a pending interrupt would turn park() into a spin
                long now = System.nanoTime();
                int start = starts;
                boolean on = playing && !closed;
                Choice choice = chosen;

                if (source != null && choice != loaded) {
                    if (sink == null || renderer.silent()) {
                        shut(source);
                        source = null;
                        renderer = null;
                        loaded = null;
                    } else {
                        renderer.leave();
                    }
                }
                if (on && source == null && (choice != broken || start != brokenStart)) {
                    try {
                        source = sources.open(choice.song);
                        renderer = new Renderer(source);
                        loaded = choice;
                    } catch (Throwable e) {
                        shut(source);
                        source = null;
                        broken = choice;
                        brokenStart = start;
                        songFailed(choice, e);
                    }
                    continue; // opening may have taken a while
                }
                boolean want = on && source != null && choice == loaded;

                if (!want && (sink == null || renderer == null || renderer.silent())) {
                    if (renderer != null) {
                        renderer.mute();
                    }
                    if (sink == null) {
                        if (closed) {
                            return;
                        }
                        LockSupport.park(this);
                        continue;
                    }
                    if (!idle) {
                        idle = true;
                        idleSince = now;
                    }
                    long wait = now - idleSince;
                    if (wait < TAIL) { // let the queued end of the fade play out
                        LockSupport.parkNanos(this, TAIL - wait);
                    } else if (closed) {
                        return;
                    } else if (wait < RELEASE) {
                        if (!halted) {
                            halted = true;
                            try {
                                sink.halt();
                            } catch (Throwable e) {
                                shut(sink);
                                sink = null;
                                continue;
                            }
                        }
                        LockSupport.parkNanos(this, RELEASE - wait);
                    } else {
                        shut(sink);
                        sink = null;
                    }
                    continue;
                }
                idle = false;

                if (sink == null && now < nextTry) {
                    LockSupport.parkNanos(this, nextTry - now);
                    continue;
                }
                boolean room;
                try {
                    if (sink == null) {
                        sink = sinks.open();
                        halted = true;
                    }
                    if (halted) {
                        sink.start();
                        halted = false;
                        lastWrite = System.nanoTime();
                    }
                    if (now - lastPoll > 500 * MS) lastWrite = now;
                    lastPoll = now;
                    room = sink.queuedFrames() + CHUNK <= QUEUE;
                    if (!room && now - lastWrite > STALL) {
                        throw new IOException("audio device stopped responding");
                    }
                } catch (Throwable e) {
                    logged = deviceLost(e, logged);
                    shut(sink);
                    sink = null;
                    renderer.mute();
                    nextTry = System.nanoTime() + backoff;
                    backoff = Math.min(backoff * 2, 30_000 * MS);
                    continue;
                }
                if (!room) {
                    LockSupport.parkNanos(this, 8 * MS);
                    continue;
                }
                try {
                    renderer.render(pcm, CHUNK, want, volume, speed);
                } catch (Throwable e) {
                    broken = loaded;
                    brokenStart = start;
                    songFailed(loaded, e);
                    shut(source);
                    source = null;
                    renderer = null;
                    loaded = null;
                    continue;
                }
                if (error != null) {
                    error = null;
                }
                try {
                    sink.write(pcm, pcm.length);
                    lastWrite = System.nanoTime();
                    if (lastWrite - nextTry > 10_000 * MS) {
                        backoff = 2000 * MS;
                    }
                } catch (Throwable e) {
                    logged = deviceLost(e, logged);
                    shut(sink);
                    sink = null;
                    renderer.mute();
                    nextTry = System.nanoTime() + backoff;
                    backoff = Math.min(backoff * 2, 30_000 * MS);
                }
            }
        } catch (Throwable e) {
            fail("The menu song player stopped", e);
        } finally {
            shut(source);
            shut(sink);
        }
    }

    private static boolean deviceLost(Throwable e, boolean logged) {
        if (!logged) {
            LOG.warn("No usable audio device for the menu song, will keep retrying quietly: {}", e.toString());
        }
        return true;
    }

    private void songFailed(Choice choice, Throwable e) {
        String message = "This song cannot be played.";
        if (e instanceof NoSuchFileException) {
            message = "The song file is gone.";
        } else if (e instanceof FileSystemException) {
            message = "The song file cannot be opened.";
        } else if (e instanceof IOException && e.getMessage() != null && !e.getMessage().isBlank()) {
            message = e.getMessage();
        }
        error = new SongError(choice, message);
        LOG.warn("Cannot play the menu song {}: {}", choice.song.id(), e.toString());
    }

    private static void shut(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
                // gone already
            }
        }
    }

    /** Default javax.sound output. Kept apart so a runtime without javax.sound only fails here. */
    private static final class LineSink implements Sink {
        private final SourceDataLine line;
        private final int size;

        LineSink() throws Exception {
            AudioFormat format = new AudioFormat(RATE, 16, 2, true, false);
            line = AudioSystem.getSourceDataLine(format);
            try {
                line.open(format, QUEUE * 4);
                size = line.getBufferSize();
            } catch (Throwable e) {
                line.close();
                throw e;
            }
        }

        @Override
        public int queuedFrames() {
            if (!line.isOpen()) {
                throw new IllegalStateException("audio line closed");
            }
            int free = line.available();
            // A device that gave a smaller buffer than asked for is full when a chunk does not fit.
            return free < CHUNK * 4 ? QUEUE : (size - free) / 4;
        }

        @Override
        public void write(byte[] pcm, int bytes) throws IOException {
            if (line.write(pcm, 0, bytes) != bytes) {
                throw new IOException("audio line stopped accepting data");
            }
        }

        @Override
        public void start() {
            line.start();
        }

        @Override
        public void halt() {
            line.stop();
            line.flush();
        }

        @Override
        public void close() {
            line.close();
        }
    }

    // ------------------------------------------------------------------ DSP

    /** Endless stereo source. */
    interface Source {
        /** Writes at least one and at most max frames, and returns the count. */
        int read(float[] left, float[] right, int offset, int max) throws IOException;
    }

    /** Speed change, volume, fade and 16-bit conversion. */
    static final class Renderer {
        private static final float FADE_STEP = 1f / (RATE * 0.25f);
        private static final float SMOOTH = (float) (1 - Math.exp(-1 / (RATE * 0.012)));
        private final Stretcher stretcher;
        private final float[] left = new float[CHUNK];
        private final float[] right = new float[CHUNK];
        private float fade;
        private float fadeOut = 1f / (RATE * 0.15f);
        private float gain = -1;

        Renderer(Source source) {
            stretcher = new Stretcher(source);
        }

        boolean silent() {
            return fade == 0f;
        }

        /** Makes the next fade-out the shorter one between two songs, 200 ms. */
        void leave() {
            fadeOut = 1f / (RATE * 0.2f);
        }

        void mute() {
            fade = 0f;
        }

        void render(byte[] out, int frames, boolean on, float volume, float speed) throws IOException {
            stretcher.read(left, right, frames, speed);
            float target = volume * volume; // half the slider is -12 dB, about half as loud
            if (gain < 0) {
                gain = target;
            }
            for (int i = 0, o = 0; i < frames; i++) {
                gain += (target - gain) * SMOOTH;
                if (Math.abs(target - gain) < 1e-5f) {
                    gain = target;
                }
                fade = on ? Math.min(1f, fade + FADE_STEP) : Math.max(0f, fade - fadeOut);
                float g = gain * fade * fade * (3 - 2 * fade) * 32767f;
                int l = clip(left[i] * g);
                int r = clip(right[i] * g);
                out[o++] = (byte) l;
                out[o++] = (byte) (l >> 8);
                out[o++] = (byte) r;
                out[o++] = (byte) (r >> 8);
            }
        }

        private static int clip(float v) {
            return Math.max(-32768, Math.min(32767, Math.round(v)));
        }
    }

    /**
     * Pitch-preserving speed change. The input is copied unchanged, and now and then the read position jumps
     * to a place with a matching waveform under a short crossfade shared by both channels. Jumps that would
     * repeat, drop or smear a note attack are avoided, which keeps plucked notes crisp.
     */
    static final class Stretcher {
        private static final int FADE = 441;          // crossfade, 10 ms
        private static final int MATCH = 1008;        // compared waveform, 23 ms (one period of the lowest bass)
        private static final int MIN_RUN = 1323;      // least copied audio between jumps, 30 ms
        private static final int START_DRIFT = 617;   // look for a jump from 14 ms off
        private static final int MAX_DRIFT = 3308;    // jump at any price from 75 ms off
        private static final int RANGE = 617;
        private static final int MIN_JUMP = 220;
        private static final int MAX_JUMP = 4096;
        private static final int RECHECK = 256;
        private static final int DEC = 4;
        private static final int HOP = 64;
        private static final int PAST = MAX_JUMP + 16 * HOP;
        private static final int AHEAD = MAX_JUMP + MATCH + FADE + CHUNK + 64;
        private static final int CAPACITY = 32768;

        private final Source source;
        private final float[] left = new float[CAPACITY];
        private final float[] right = new float[CAPACITY];
        private int filled = PAST; // starts with silence as history
        private int pos = PAST;
        private double drift; // read position minus ideal position
        private int run;
        private int check;
        private int fadeAt = FADE;
        private int fadeFrom;
        private float fadeCorr;
        private float corr;
        long jumps;
        long attacksHit; // jumps that touched a note attack, for tests

        private final float[] refL = new float[MATCH / DEC];
        private final float[] refR = new float[MATCH / DEC];
        private final float[] candL = new float[(MAX_JUMP + MATCH) / DEC + 4];
        private final float[] candR = new float[(MAX_JUMP + MATCH) / DEC + 4];
        private final boolean[] onset = new boolean[(MAX_JUMP + FADE) / HOP + 4];

        Stretcher(Source source) {
            this.source = source;
        }

        void read(float[] outL, float[] outR, int frames, float speed) throws IOException {
            boolean bypass = Math.abs(speed - 1f) < 0.0005f;
            int done = 0;
            while (done < frames) {
                fill();
                int n = Math.min(frames - done, CHUNK);
                if (fadeAt < FADE) {
                    n = Math.min(n, FADE - fadeAt);
                    for (int i = 0; i < n; i++) {
                        float b = (fadeAt + i + 0.5f) / FADE;
                        b = b * b * (3 - 2 * b);
                        float a = 1 - b;
                        float norm = 1f / (float) Math.sqrt(a * a + b * b + 2 * a * b * fadeCorr);
                        a *= norm;
                        b *= norm;
                        outL[done + i] = a * left[fadeFrom + i] + b * left[pos + i];
                        outR[done + i] = a * right[fadeFrom + i] + b * right[pos + i];
                    }
                    fadeAt += n;
                    fadeFrom += n;
                } else {
                    if (!bypass && run >= MIN_RUN && check <= 0 && Math.abs(drift) >= START_DRIFT) {
                        check = RECHECK;
                        int jump = findJump();
                        if (jump != 0) {
                            fadeFrom = pos;
                            fadeAt = 0;
                            fadeCorr = Math.max(0f, corr);
                            pos += jump;
                            drift += jump;
                            run = 0;
                            check = 0;
                            jumps++;
                            continue;
                        }
                    }
                    if (check > 0) {
                        n = Math.min(n, check);
                    } else if (run < MIN_RUN) {
                        n = Math.min(n, MIN_RUN - run);
                    } else {
                        n = Math.min(n, 64);
                    }
                    System.arraycopy(left, pos, outL, done, n);
                    System.arraycopy(right, pos, outR, done, n);
                    check = Math.max(0, check - n);
                }
                pos += n;
                run = Math.min(MIN_RUN, run + n);
                done += n;
                drift = bypass ? 0 : drift + n * (1.0 - speed);
            }
        }

        private void fill() throws IOException {
            if (pos + AHEAD <= filled) {
                return;
            }
            if (pos + AHEAD > CAPACITY - 4096) {
                int shift = Math.min(pos, fadeAt < FADE ? fadeFrom : pos) - PAST;
                System.arraycopy(left, shift, left, 0, filled - shift);
                System.arraycopy(right, shift, right, 0, filled - shift);
                filled -= shift;
                pos -= shift;
                fadeFrom -= shift;
            }
            while (filled < pos + AHEAD) {
                int n = source.read(left, right, filled, CAPACITY - filled);
                if (n <= 0 || n > CAPACITY - filled) {
                    throw new IllegalStateException("song reader returned " + n + " frames");
                }
                filled += n;
            }
        }

        /** Returns the signed jump that suits the audio here, or 0 to keep copying and look again later. */
        private int findJump() {
            int dir = drift > 0 ? -1 : 1;
            int ideal = (int) Math.min(Math.abs(drift), MAX_DRIFT);
            int most = Math.min(ideal + RANGE, MAX_JUMP);
            markOnsets(dir > 0 ? pos : pos - most, most + FADE);

            int matchLen = MATCH / DEC;
            decimate(left, pos, refL, matchLen);
            decimate(right, pos, refR, matchLen);
            int lo = MIN_JUMP / DEC;
            int hi = most / DEC;
            // cand[0] is the lowest candidate position
            int base = dir > 0 ? pos + lo * DEC : pos - hi * DEC;
            decimate(left, base, candL, hi - lo + matchLen);
            decimate(right, base, candR, hi - lo + matchLen);
            double refE = 1e-7;
            double e = 1e-7;
            for (int i = 0; i < matchLen; i++) {
                refE += refL[i] * refL[i] + refR[i] * refR[i];
                e += candL[i] * candL[i] + candR[i] * candR[i];
            }
            double best = -9;
            int bestJump = 0;
            for (int c = 0; c <= hi - lo; c++) {
                float dot = 0;
                for (int i = 0; i < matchLen; i++) {
                    dot += refL[i] * candL[c + i] + refR[i] * candR[c + i];
                }
                int jump = (dir > 0 ? lo + c : hi - c) * DEC;
                double off = (jump - ideal) / (double) MAX_JUMP;
                double score = dot / Math.sqrt(refE * Math.max(e, 1e-7)) - 0.15 * off * off;
                if (crosses(dir, jump, most)) {
                    score -= 0.6;
                }
                if (score > best) {
                    best = score;
                    bestJump = jump;
                }
                int t = c + matchLen;
                if (c < hi - lo) {
                    e += candL[t] * candL[t] + candR[t] * candR[t] - candL[c] * candL[c] - candR[c] * candR[c];
                }
            }
            double waited = (Math.abs(drift) - START_DRIFT) / (MAX_DRIFT - START_DRIFT);
            if (waited < 1 && best < 0.95 - 0.9 * waited) {
                return 0;
            }
            if (crosses(dir, bestJump, most)) {
                attacksHit++;
            }
            return dir * refine(dir, bestJump);
        }

        private int refine(int dir, int jump) {
            float best = -9;
            int result = jump;
            for (int j = jump - DEC; j <= jump + DEC; j++) {
                float dot = 0;
                float a = 1e-7f;
                float b = 1e-7f;
                int q = pos + dir * j;
                for (int i = 0; i < MATCH; i++) {
                    float pl = left[pos + i];
                    float pr = right[pos + i];
                    float ql = left[q + i];
                    float qr = right[q + i];
                    dot += pl * ql + pr * qr;
                    a += pl * pl + pr * pr;
                    b += ql * ql + qr * qr;
                }
                float c = dot / (float) Math.sqrt((double) a * b);
                if (c > best) {
                    best = c;
                    result = j;
                }
            }
            corr = best;
            return result;
        }

        private int onsetBase;
        private int onsetHops;
        private int firstOnset;
        private int lastOnset;

        /** Finds note attacks: a sudden rise of treble energy over the 12 ms before. */
        private void markOnsets(int from, int length) {
            onsetBase = from;
            onsetHops = Math.min(onset.length, length / HOP + 1);
            firstOnset = Integer.MAX_VALUE;
            lastOnset = -1;
            double past = 0;
            double[] ring = hopRing;
            for (int h = -8; h < onsetHops; h++) {
                double e = 0;
                int s = from + h * HOP;
                for (int i = s; i < s + HOP; i++) {
                    float dl = left[i] - left[i - 1];
                    float dr = right[i] - right[i - 1];
                    e += dl * dl + dr * dr;
                }
                if (h >= 0) {
                    onset[h] = e > 3 * past / 8 + 1e-4;
                    if (onset[h]) {
                        firstOnset = Math.min(firstOnset, h);
                        lastOnset = h;
                    }
                    past -= ring[h & 7];
                }
                ring[h & 7] = e;
                past += e;
            }
        }

        private final double[] hopRing = new double[8];

        private boolean crosses(int dir, int jump, int most) {
            if (lastOnset < 0) {
                return false;
            }
            // Touched input: from the lower of both positions to the end of the crossfade at the higher one.
            if (dir > 0) {
                return firstOnset * HOP < jump + FADE;
            }
            return (lastOnset + 1) * HOP > most - jump;
        }

        private static void decimate(float[] in, int from, float[] out, int count) {
            for (int i = 0, p = from; i < count; i++, p += DEC) {
                out[i] = (in[p] + in[p + 1] + in[p + 2] + in[p + 3]) * 0.25f;
            }
        }
    }
}
