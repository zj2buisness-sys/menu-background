package dev.loopmenu.music;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/** Buffered reading of a picture file. Going past the end gives -1 or false, never an exception. */
final class GifInput implements AutoCloseable {
    private final SeekableByteChannel channel; // null: everything is in the buffer
    private final byte[] buffer;
    private final ByteBuffer view;
    private long start; // position of the buffer in the file
    private int at;
    private int end;

    GifInput(Path path) throws IOException {
        buffer = new byte[1 << 16];
        view = ByteBuffer.wrap(buffer);
        channel = Files.newByteChannel(path); // unlike RandomAccessFile, lets Windows delete or rename the file
    }

    GifInput(byte[] all) {
        buffer = all;
        view = null;
        channel = null;
        end = all.length;
    }

    long position() {
        return start + at;
    }

    void seek(long position) throws IOException {
        if (position >= start && position <= start + end) {
            at = (int) (position - start);
        } else if (channel == null) {
            at = end;
        } else {
            channel.position(position);
            start = position;
            at = end = 0;
        }
    }

    /** Whether there is at least one more byte. */
    boolean more() throws IOException {
        if (at < end) {
            return true;
        }
        if (channel == null) {
            return false;
        }
        start += end;
        at = end = 0;
        view.clear();
        int n = channel.read(view);
        end = Math.max(0, n);
        return n > 0;
    }

    int read() throws IOException {
        return more() ? buffer[at++] & 0xFF : -1;
    }

    /** Little endian; -1 at the end. */
    int read16() throws IOException {
        int low = read();
        int high = read();
        return high < 0 ? -1 : high << 8 | low;
    }

    /** Big endian; -1 at the end. */
    int read16Big() throws IOException {
        int high = read();
        int low = read();
        return low < 0 ? -1 : high << 8 | low;
    }

    /** How many bytes were read: fewer than wanted only at the end. */
    int read(byte[] into, int offset, int count) throws IOException {
        int done = 0;
        while (done < count && more()) {
            int n = Math.min(count - done, end - at);
            System.arraycopy(buffer, at, into, offset + done, n);
            at += n;
            done += n;
        }
        return done;
    }

    /** False if the file ends before that. */
    boolean skip(int count) throws IOException {
        while (count > 0 && more()) {
            int n = Math.min(count, end - at);
            at += n;
            count -= n;
        }
        return count == 0;
    }

    @Override
    public void close() {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException e) {
                // nothing was written
            }
        }
    }
}
