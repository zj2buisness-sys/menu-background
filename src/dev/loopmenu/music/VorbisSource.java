package dev.loopmenu.music;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Streaming Ogg Vorbis reader that starts over at the end without a gap.
 * The output is stereo at the file's own rate, see {@link #rate()}. Not thread-safe.
 */
final class VorbisSource implements LoopSource {
    static final String BUILTIN = "/assets/loopmenumusic/song.ogg";
    private static final String UNREADABLE = "This file is not a playable Ogg Vorbis song.";
    private static final int READ = 8192;
    /** An Ogg file starts with a page; give up on other files after this many bytes. */
    private static final int SEARCH = 65536;

    private final Path file; // null for the bundled song
    private InputStream in;
    private SyncState sync;
    private StreamState stream;
    private Page page;
    private Packet packet;
    private Info info;
    private DspState dsp;
    private Block block;
    private final float[][][] pcm = new float[1][][];
    private int[] index;
    private int rate;
    private int channels;
    private boolean streamReady;
    private boolean closed;
    private long bytes;
    private long emitted;
    private long end; // exact length, known once the last page was read
    int loops;

    static VorbisSource open(Path file) throws IOException {
        return new VorbisSource(file);
    }

    static VorbisSource openBuiltin() throws IOException {
        return new VorbisSource(null);
    }

    private VorbisSource(Path file) throws IOException {
        this.file = file;
        start();
    }

    /** Frames per second of the output; stays the same for the life of this source. */
    int rate() {
        return rate;
    }

    /** Channels in the file. The output always has two. */
    int channels() {
        return channels;
    }

    /** Opens the song at its beginning. On any failure nothing stays open. */
    private void start() throws IOException {
        closeInput();
        boolean ok = false;
        try {
            // Unlike FileInputStream, this lets Windows delete or rename the file during playback.
            in = file != null ? Files.newInputStream(file) : VorbisSource.class.getResourceAsStream(BUILTIN);
            if (in == null) {
                throw new IOException("The built-in song is missing.");
            }
            readHeaders();
            ok = true;
        } catch (RuntimeException e) { // the library trips over some damaged headers
            throw new IOException(UNREADABLE, e);
        } finally {
            if (!ok) {
                closeInput();
            }
        }
    }

    private void readHeaders() throws IOException {
        sync = new SyncState();
        sync.init();
        stream = new StreamState();
        page = new Page();
        packet = new Packet();
        info = new Info();
        info.init();
        Comment comment = new Comment();
        comment.init();
        streamReady = false;
        bytes = 0;
        emitted = 0;
        end = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            if (!nextPacket() || info.synthesis_headerin(comment, packet) < 0) {
                throw new IOException(UNREADABLE);
            }
        }
        if (info.rate < 1000 || info.rate > 768_000 || info.channels < 1 || info.channels > 8) {
            throw new IOException(UNREADABLE);
        }
        if (rate != 0 && (info.rate != rate || info.channels != channels)) {
            throw new IOException("The song file was changed.");
        }
        rate = info.rate;
        channels = info.channels;
        index = new int[channels];
        dsp = new DspState();
        dsp.synthesis_init(info);
        block = new Block(dsp);
    }

    private boolean nextPacket() throws IOException {
        while (true) {
            if (streamReady) {
                int got = stream.packetout(packet);
                if (got > 0) {
                    return true;
                }
                if (got < 0) {
                    continue; // damaged spot, carry on after it
                }
            }
            int got = sync.pageout(page);
            if (got > 0) {
                if (!streamReady) {
                    stream.init(page.serialno());
                    streamReady = true;
                }
                if (stream.pagein(page) == 0 && page.eos() != 0 && page.granulepos() >= 0) {
                    end = page.granulepos();
                }
            } else if (got == 0) {
                if (!streamReady && bytes > SEARCH) {
                    return false;
                }
                int offset = sync.buffer(READ);
                int n = in.read(sync.data, offset, READ);
                if (n < 0) {
                    return false;
                }
                sync.wrote(n);
                bytes += n;
            }
        }
    }

    @Override
    public int read(float[] left, float[] right, int offset, int max) throws IOException {
        if (closed || in == null) {
            throw new IOException("The song is closed.");
        }
        while (true) {
            int n = dsp.synthesis_pcmout(pcm, index);
            if (n > 0) {
                int take = (int) Math.min(Math.min(n, max), end - emitted);
                if (take > 0) {
                    copy(left, right, offset, take);
                    dsp.synthesis_read(take);
                    emitted += take;
                    return take;
                }
                dsp.synthesis_read(n); // encoder padding after the real end
                continue;
            }
            if (nextPacket()) {
                if (block.synthesis(packet) == 0) {
                    dsp.synthesis_blockin(block);
                }
            } else {
                if (emitted == 0) {
                    throw new IOException("This song has no sound in it.");
                }
                if (emitted < rate / 20) { // would reopen the file all the time
                    throw new IOException("This song is too short to play.");
                }
                start();
                loops++;
            }
        }
    }

    private void copy(float[] left, float[] right, int offset, int count) {
        float[][] data = pcm[0];
        // Vorbis order: 3 and 5 or more channels are left, centre, right, ...; otherwise left, right, ...
        boolean centre = channels == 3 || channels >= 5;
        int r = channels == 1 ? 0 : centre ? 2 : 1;
        if (!centre) {
            System.arraycopy(data[0], index[0], left, offset, count);
            System.arraycopy(data[r], index[r], right, offset, count);
            return;
        }
        for (int i = 0; i < count; i++) {
            float c = data[1][index[1] + i] * 0.4142f;
            left[offset + i] = data[0][index[0] + i] * 0.5858f + c;
            right[offset + i] = data[r][index[r] + i] * 0.5858f + c;
        }
    }

    @Override
    public void close() {
        closed = true;
        closeInput();
    }

    private void closeInput() {
        InputStream old = in;
        in = null;
        if (old != null) {
            try {
                old.close();
            } catch (IOException ignored) {
                // only read from, nothing is lost
            }
        }
    }
}
