package dev.loopmenu.music;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Opens songs and reads their titles. The content of a file decides its type, not the name. */
final class SongSources {
    /** What a file says about itself. The title is the file name if there is none; the artist may be empty. */
    record Info(String title, String artist, double seconds) {
    }

    private SongSources() {
    }

    /** An endless loop at 44.1 kHz. The message of the exception can be shown to the player. */
    static LoopSource open(Song song) throws IOException {
        if (song.file() == null) {
            return guard(() -> atPlayerRate(VorbisSource.openBuiltin()));
        }
        return guard(() -> new Guarded(isOgg(song.file())
                ? atPlayerRate(VorbisSource.open(song.file())) : new Mp3Source(song.file())));
    }

    /** Title, artist and length, without decoding. Fails for files that open() would not take. */
    static Info probe(Path path) throws IOException {
        return guard(() -> {
            Info info;
            if (isOgg(path)) {
                try (FileWindow in = new FileWindow(path)) {
                    info = Mp3Tags.ofOgg(in);
                }
            } else {
                try (FileWindow in = new FileWindow(path)) {
                    double seconds = new Mp3File(in).seconds();
                    Mp3Tags tags = Mp3Tags.ofMp3(in);
                    info = new Info(tags.title, tags.artist, seconds);
                }
            }
            return info.title().isEmpty() ? new Info(fileTitle(path), info.artist(), info.seconds()) : info;
        });
    }

    private static String fileTitle(Path path) {
        String name = String.valueOf(path.getFileName());
        int dot = name.lastIndexOf('.');
        String title = Mp3Tags.clean(dot > 0 ? name.substring(0, dot) : name);
        return title.isEmpty() ? "Untitled" : title;
    }

    /** Whether this is an Ogg file. Files that are clearly something else get a clear message. */
    private static boolean isOgg(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            throw new IOException("This is a folder, not a song.");
        }
        try (FileWindow in = new FileWindow(path)) {
            if (in.size() == 0) {
                throw new IOException("This file is empty.");
            }
            String other = null;
            if (in.has(0, "OggS")) {
                return true;
            } else if (in.has(0, "RIFF") && in.has(8, "WAVE")) {
                other = "a WAV file"; // a few hold MP3 sound, which plays
                for (long p = 12, i = 0; i < 16 && p < in.size(); i++) {
                    long size = Integer.toUnsignedLong(Integer.reverseBytes(in.number(p + 4, 4)));
                    if (in.has(p, "fmt ")) {
                        other = in.at(p + 8) == 0x55 && in.at(p + 9) == 0 ? null : other;
                        break;
                    }
                    p += 8 + size + (size & 1);
                }
            } else if (in.has(4, "ftyp")) {
                other = "an M4A or MP4 file";
            } else if (in.has(0, "fLaC")) {
                other = "a FLAC file";
            } else if (in.has(0, "FORM")) {
                other = "an AIFF file";
            } else if (in.number(0, 4) == 0x3026B275) {
                other = "a WMA file";
            } else if (in.number(0, 4) == 0x1A45DFA3) {
                other = "a WebM file";
            } else if (in.has(0, "PK\3\4")) {
                other = "a ZIP file";
            } else {
                long p = in.number(0, 3) == 0xEFBBBF ? 3 : 0;
                while (p < 1024 && in.at(p) >= 0 && in.at(p) <= ' ') {
                    p++;
                }
                if (in.at(p) == '<') {
                    other = "a web page";
                }
            }
            if (other != null) {
                throw new IOException("This is " + other + ", not an MP3.");
            }
            return false;
        }
    }

    private static LoopSource atPlayerRate(VorbisSource source) throws IOException {
        if (source.rate() == SongPlayer.RATE) {
            return source;
        }
        try {
            return new Resampled(source, source.rate());
        } catch (IllegalArgumentException e) {
            source.close();
            throw new IOException("This song has a sample rate that cannot be played.");
        } catch (Throwable e) {
            source.close();
            throw e;
        }
    }

    /** A source converted from another rate. */
    private static final class Resampled implements LoopSource {
        private final LoopSource source;
        private final Resampler resampler;
        private final float[] left = new float[1024];
        private final float[] right = new float[1024];
        private int from;
        private int to;

        Resampled(LoopSource source, int rate) {
            this.source = source;
            resampler = new Resampler(rate, SongPlayer.RATE);
        }

        @Override
        public int read(float[] outL, float[] outR, int offset, int max) throws IOException {
            while (true) {
                int n = resampler.pull(outL, outR, offset, max);
                if (n > 0) {
                    return n;
                }
                if (from == to) {
                    from = 0;
                    to = source.read(left, right, 0, left.length);
                }
                from += resampler.push(left, right, from, to - from);
            }
        }

        @Override
        public void close() {
            source.close();
        }
    }

    /** Lets nothing but an IOException out of a player's own file. */
    private record Guarded(LoopSource source) implements LoopSource {
        @Override
        public int read(float[] left, float[] right, int offset, int max) throws IOException {
            return guard(() -> source.read(left, right, offset, max));
        }

        @Override
        public void close() {
            source.close();
        }
    }

    private interface Work<T> {
        T run() throws IOException;
    }

    private static <T> T guard(Work<T> work) throws IOException {
        try {
            return work.run();
        } catch (NoSuchFileException e) {
            throw new IOException("This song file is gone.", e);
        } catch (AccessDeniedException e) {
            throw new IOException("This song file may not be read.", e);
        } catch (FileSystemException e) {
            throw new IOException("This song file cannot be read.", e);
        } catch (IOException e) {
            throw e;
        } catch (OutOfMemoryError e) {
            throw new IOException("There is not enough memory to play this song.", e);
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("This song file is damaged.", e);
        }
    }
}
