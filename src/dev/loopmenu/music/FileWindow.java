package dev.loopmenu.music;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/** Random access to a file through one 64 KB buffer. Positions past the end read as -1. */
final class FileWindow implements Closeable {
    private static final int SIZE = 1 << 16;
    /** Kept before the wanted position, so that looking a few frames ahead and coming back is free. */
    private static final int BEHIND = 1 << 14;

    private final Path path;
    private final byte[] buffer = new byte[SIZE];
    private SeekableByteChannel channel;
    private long start;
    private int length;
    private final long size;

    FileWindow(Path path) throws IOException {
        this.path = path;
        // Unlike java.io streams, this lets Windows rename or delete the file while it is open.
        channel = Files.newByteChannel(path);
        try {
            size = channel.size();
        } catch (Throwable e) {
            close();
            throw e;
        }
    }

    long size() {
        return size;
    }

    /** The unsigned byte at a position, or -1 outside the file. */
    int at(long pos) throws IOException {
        long i = pos - start;
        if (i < 0 || i >= length) {
            if (pos < 0 || pos >= size) {
                return -1;
            }
            load(Math.max(0, pos - BEHIND));
            i = pos - start;
            if (i >= length) {
                return -1; // the file became shorter
            }
        }
        return buffer[(int) i] & 0xFF;
    }

    /** Big-endian number of up to 4 bytes; bytes outside the file count as 0. */
    int number(long pos, int bytes) throws IOException {
        int value = 0;
        for (int i = 0; i < bytes; i++) {
            value = value << 8 | Math.max(0, at(pos + i));
        }
        return value;
    }

    /** Whether these characters are at a position. */
    boolean has(long pos, String ascii) throws IOException {
        for (int i = 0; i < ascii.length(); i++) {
            if (at(pos + i) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** Copies bytes and returns how many there were. */
    int read(long pos, byte[] out, int count) throws IOException {
        int done = 0;
        while (done < count && at(pos + done) >= 0) {
            int from = (int) (pos + done - start);
            int n = Math.min(count - done, length - from);
            System.arraycopy(buffer, from, out, done, n);
            done += n;
        }
        return done;
    }

    private void load(long from) throws IOException {
        for (int attempt = 0; ; attempt++) {
            SeekableByteChannel c = channel;
            if (c == null) {
                throw new IOException("The song was closed.");
            }
            try {
                length = 0;
                start = from;
                c.position(from);
                ByteBuffer to = ByteBuffer.wrap(buffer);
                while (to.hasRemaining() && c.read(to) > 0) {
                    // keep filling
                }
                length = to.position();
                return;
            } catch (ClosedByInterruptException e) {
                // An interrupt meant for something else closes the channel. Open it again.
                Thread.interrupted();
                if (attempt == 3 || channel == null) {
                    throw e;
                }
                channel = Files.newByteChannel(path);
            }
        }
    }

    @Override
    public void close() {
        SeekableByteChannel c = channel;
        channel = null;
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // nothing was written
            }
        }
    }
}
