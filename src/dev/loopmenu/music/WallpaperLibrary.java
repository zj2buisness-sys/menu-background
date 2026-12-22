package dev.loopmenu.music;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The wallpapers folder. See {@link MediaLibrary}. */
final class WallpaperLibrary extends MediaLibrary<Wallpaper, WallpaperSources.Info> {
    /** {@code added}: every requested wallpaper that is now in the folder, including any that was already there. */
    record ImportResult(List<Wallpaper> added, List<Problem> problems) {}

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final Set<String> EXTENSIONS = Set.of("gif", "png", "jpg", "jpeg");
    private static final Kind KIND = new Kind("loopmenumusic-wallpapers", "wallpapers", ".gif, .png and .jpg", EXTENSIONS,
        "This file is not a usable picture.", "wallpaper", """
        Menu Background: your own wallpapers

        Put .gif, .png or .jpg files in this folder, then pick one in the game.
        You can also drag files onto the wallpapers screen and they are copied here.

        Only files directly in this folder are used, not files in folders inside it.
        To remove a wallpaper, take its file out of this folder.
        """);

    WallpaperLibrary(Path folder) { super(folder, KIND, Wallpaper.NONE); }

    /** "None" first, then the built-in ones, then the player's own by name. The built-in ones appear with the first refresh. */
    List<Wallpaper> wallpapers() { return items(); }

    /** As {@link SongLibrary#importFiles}: {@code done} runs exactly once, ON THE WORKER THREAD. */
    void importFiles(List<Path> files, Consumer<ImportResult> done) {
        importAll(files, (added, problems) -> done.accept(new ImportResult(added, problems)));
    }

    static boolean supported(String name) { return supported(name, EXTENSIONS); }

    @Override
    String id(Wallpaper w) { return w.id(); }

    @Override
    String title(Wallpaper w) { return w.name(); }

    @Override
    WallpaperSources.Info probe(Path file) throws IOException { return WallpaperSources.probe(file); }

    @Override
    Wallpaper item(Path file, WallpaperSources.Info info, String sourceName) {
        String name = file.getFileName().toString();
        return wallpaper(Wallpaper.FILE_PREFIX + name, Song.stem(name), file, info);
    }

    private static Wallpaper wallpaper(String id, String name, Path file, WallpaperSources.Info i) {
        return new Wallpaper(id, name, file, i.width(), i.height(), i.frames(), i.seconds());
    }

    @Override
    List<Wallpaper> loadBuiltIn() {
        List<Wallpaper> all = new ArrayList<>(List.of(Wallpaper.NONE));
        for (BuiltInArt.Entry e : BuiltInArt.read()) {
            Path temp = null;
            try (InputStream in = BuiltInArt.open(e.key())) {
                if (in == null) throw new IOException("It is not in the jar.");
                temp = Files.createTempFile("loopmenumusic", ".gif"); // probing takes a file
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                all.add(wallpaper(Wallpaper.BUILTIN_PREFIX + e.key(), e.name(), null, WallpaperSources.probe(temp)));
            } catch (IOException | RuntimeException | OutOfMemoryError x) {
                LOG.warn("Skipped the built-in wallpaper {}", e.key(), x);
            } finally {
                try {
                    if (temp != null) Files.deleteIfExists(temp);
                } catch (IOException x) {
                    LOG.debug("Could not remove {}", temp, x);
                }
            }
        }
        return List.copyOf(all);
    }
}
