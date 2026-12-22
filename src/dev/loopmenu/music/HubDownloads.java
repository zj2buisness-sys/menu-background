package dev.loopmenu.music;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The file side of the hub: checks what was downloaded, puts it in the libraries, and prepares files for an upload. */
final class HubDownloads {
    /** Where downloads end up. */
    record Folders(WallpaperLibrary wallpapers, SongLibrary songs, PresetStore presets, SongHints hints) {
        static Folders ofGame() {
            return new Folders(MenuMusicClient.wallpapers(), MenuMusicClient.library(), MenuMusicClient.presets(), SongHints.game());
        }
    }

    /** Streams one file of the hub to a new file; checks its size and hash. */
    interface Fetch {
        void fetch(URI url, long size, String sha256, Path to) throws HubException, InterruptedException;
    }

    private interface Import<R> {
        void start(List<Path> files, java.util.function.Consumer<R> done);
    }

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");

    private HubDownloads() {}

    static Downloaded download(HubItem item, Folders folders, Fetch hub) throws HubException, InterruptedException {
        Path temp = tempFolder();
        try {
            // Everything is fetched and checked before anything reaches the player's folders.
            Path picture = null;
            Path sound = null;
            if (item.wallpaper() != null) {
                HubItem.Picture w = item.wallpaper();
                picture = temp.resolve(MediaLibrary.cleanName(item.title() + "." + w.ext(), "wallpaper"));
                hub.fetch(w.url(), w.size(), w.sha256(), picture);
                check(picture, w.ext(), false);
            }
            if (item.song() != null) {
                HubItem.Sound s = item.song();
                String title = item.type().equals(HubItem.SONG) || s.title().isEmpty() ? item.title() : s.title();
                sound = temp.resolve(MediaLibrary.cleanName(title + "." + s.ext(), "song"));
                hub.fetch(s.url(), s.size(), s.sha256(), sound);
                check(sound, s.ext(), true);
            }
            Wallpaper wallpaper = null;
            Song song = null;
            if (picture != null) {
                WallpaperLibrary.ImportResult r = importOne(folders.wallpapers::importFiles, picture);
                if (r.added().isEmpty()) throw notAdded(r.problems());
                wallpaper = r.added().getFirst();
            }
            if (sound != null) {
                SongLibrary.ImportResult r = importOne(folders.songs::importFiles, sound);
                if (r.added().isEmpty()) throw notAdded(r.problems());
                song = r.added().getFirst();
                folders.hints.arrived(new SongHint(item.song().title(), item.song().artist(), item.song().seconds()), song);
            }
            return item.preset() == null || !item.type().equals(HubItem.PRESET)
                ? new Downloaded(item, wallpaper, song, null, null) : savePreset(item, wallpaper, song, folders);
        } finally {
            remove(temp);
        }
    }

    private static Downloaded savePreset(HubItem item, Wallpaper wallpaper, Song song, Folders folders) {
        SongHint wanted = song == null ? item.preset().songHint() : null;
        if (wanted != null) {
            song = SongHints.match(wanted, folders.songs.songs());
            if (song != null) wanted = null;
        }
        String songId = song == null ? Song.BUILTIN_ID : song.id();
        String wallpaperId = wallpaper == null ? Wallpaper.NONE_ID : wallpaper.id();
        double speed = item.preset().speed();
        Fit fit = item.preset().fit();
        String title = Preset.cleanName(item.title());
        if (title.isEmpty()) title = "Preset";
        Preset saved;
        synchronized (folders.presets) { // the store's own lock, so that a name found free stays free
            Preset same = folders.presets.overwrites(title);
            for (int i = 2; same != null && !(same.song().equals(songId) && same.wallpaper().equals(wallpaperId)
                && same.speed() == speed && same.fit() == fit); i++) {
                // Never over a preset of the player's own.
                String suffix = " (" + i + ")";
                title = Preset.cut(Preset.cleanName(item.title()), Preset.MAX_NAME - suffix.length()) + suffix;
                same = folders.presets.overwrites(title);
            }
            saved = same != null ? same : folders.presets.save(title, songId, wallpaperId, speed, fit);
        }
        if (wanted != null) folders.hints.put(saved.id(), wanted);
        return new Downloaded(item, wallpaper, song, saved, wanted);
    }

    private static HubException notAdded(List<MediaLibrary.Problem> problems) {
        return new HubException(problems.isEmpty() ? "The download could not be added." : problems.getFirst().message());
    }

    private static <R> R importOne(Import<R> library, Path file) throws HubException, InterruptedException {
        CompletableFuture<R> done = new CompletableFuture<>();
        library.start(List.of(file), done::complete);
        try {
            return done.get();
        } catch (InterruptedException e) {
            // The library is still reading the file; let it finish before the file goes.
            done.join();
            throw e;
        } catch (ExecutionException e) {
            throw new HubException("The download could not be added.", e);
        }
    }

    /** That the file is what the hub says and that the mod can use it. */
    private static void check(Path file, String ext, boolean song) throws HubException {
        try {
            String real = sniff(file);
            if (real == null || !real.equals(ext.equals("jpeg") ? "jpg" : ext)) {
                throw new HubException("This download is not the kind of file the hub said, so it was thrown away.");
            }
            if (song) SongSources.probe(file);
            else WallpaperSources.probe(file);
        } catch (HubException e) {
            throw e;
        } catch (IOException e) {
            String m = e.getMessage();
            throw new HubException(m == null || m.isBlank() ? "This download is damaged." : m, e);
        }
    }

    /** What the first bytes say: gif, png, jpg, mp3 or ogg; null for anything else. */
    static String sniff(Path file) throws IOException {
        byte[] b;
        try (InputStream in = Files.newInputStream(file)) {
            b = in.readNBytes(12);
        }
        String s = new String(b, StandardCharsets.ISO_8859_1);
        if (s.startsWith("GIF87a") || s.startsWith("GIF89a")) return "gif";
        if (s.startsWith("\u0089PNG\r\n\u001a\n")) return "png";
        if (s.startsWith("\u00ff\u00d8\u00ff")) return "jpg";
        if (s.startsWith("OggS")) return "ogg";
        // Tags, or a frame of MPEG audio layer III.
        if (s.startsWith("ID3") || b.length > 2 && b[0] == -1 && (b[1] & 0xe6) == 0xe2) return "mp3";
        return null;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }

    static Path tempFolder() throws HubException {
        try {
            return Files.createTempDirectory("loopmenumusic-hub");
        } catch (IOException e) {
            throw new HubException("There is no room for temporary files on this computer.", e);
        }
    }

    /** Removes one of our temporary folders and the files directly in it. */
    static void remove(Path folder) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path f : files) Files.deleteIfExists(f);
        } catch (IOException e) {
            LOG.debug("Could not empty {}", folder, e);
        }
        try {
            Files.deleteIfExists(folder);
        } catch (IOException e) {
            LOG.debug("Could not remove {}", folder, e);
        }
    }

    /** An opaque picture as a PNG file. */
    static byte[] png(int[] argb, int width, int height) throws IOException {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(packed)) {
            byte[] row = new byte[1 + width * 3];
            row[0] = 1; // each value as the difference from the pixel to its left
            for (int y = 0; y < height; y++) {
                int left = 0;
                for (int x = 0, i = 1; x < width; x++) {
                    int c = argb[y * width + x];
                    row[i++] = (byte) ((c >> 16) - (left >> 16));
                    row[i++] = (byte) ((c >> 8) - (left >> 8));
                    row[i++] = (byte) (c - left);
                    left = c;
                }
                out.write(row);
            }
        }
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(file);
        out.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        DataOutputStream h = new DataOutputStream(header);
        h.writeInt(width);
        h.writeInt(height);
        h.write(new byte[] {8, 2, 0, 0, 0}); // 8 bits each of red, green and blue
        chunk(out, "IHDR", header.toByteArray());
        chunk(out, "IDAT", packed.toByteArray());
        chunk(out, "IEND", new byte[0]);
        return file.toByteArray();
    }

    private static void chunk(DataOutputStream out, String type, byte[] data) throws IOException {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        out.writeInt(data.length);
        out.write(name);
        out.write(data);
        out.writeInt((int) crc.getValue());
    }

    /** The first frame of a small PNG or JPG in memory, cut to the shape w x h. */
    static int[] picture(byte[] file, int w, int h) throws IOException {
        boolean png = file.length > 24 && file[0] == (byte) 0x89 && file[1] == 'P' && file[2] == 'N' && file[3] == 'G';
        boolean jpg = file.length > 3 && file[0] == -1 && file[1] == (byte) 0xd8 && file[2] == -1;
        if (!png && !jpg) throw new IOException("This picture cannot be shown.");
        WallpaperSources.Info size;
        try (GifInput in = new GifInput(file)) {
            size = StillImage.probe(in, png);
        }
        // A small file can claim to be a huge picture.
        if (size.width() < 1 || size.height() < 1 || size.width() > 1920 || size.height() > 1080) throw new IOException("This picture is too large.");
        try (GifInput in = new GifInput(file); FrameSource source = StillImage.open(in, png)) {
            int sw = source.width();
            int sh = source.height();
            int[] frame = new int[sw * sh];
            source.next(frame);
            double scale = Math.min((double) sw / w, (double) sh / h);
            double cw = w * scale;
            double ch = h * scale;
            int[] small = new int[w * h];
            new StillScaler((sw - cw) / 2, (sh - ch) / 2, cw, ch, sw, sh, w, h)
                .scale((row, into) -> System.arraycopy(frame, row * sw, into, 0, sw), small, 0, sh);
            return small;
        }
    }
}
