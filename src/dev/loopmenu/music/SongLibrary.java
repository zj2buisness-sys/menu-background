package dev.loopmenu.music;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** The songs folder. See {@link MediaLibrary}. */
final class SongLibrary extends MediaLibrary<Song, SongSources.Info> {
    /** {@code added}: every requested song that is now in the folder, including any that was already there. */
    record ImportResult(List<Song> added, List<Problem> problems) {}

    private static final Set<String> EXTENSIONS = Set.of("mp3", "ogg");
    private static final Kind KIND = new Kind("loopmenumusic-library", "songs", ".mp3 and .ogg", EXTENSIONS,
        "This file is not a playable song.", "song", """
        Menu Background: your own songs

        Put .mp3 or .ogg files in this folder, then pick one on the songs screen in the game.
        You can also drag files onto that screen and they are copied here.

        Only files directly in this folder are used, not files in folders inside it.
        To remove a song, take its file out of this folder.
        """);

    SongLibrary(Path folder) { super(folder, KIND, Song.BUILTIN); }

    /** The built-in song first, then by title. Fills up in steps while a big folder is read for the first time. */
    List<Song> songs() { return items(); }

    /**
     * Copies files into the folder. {@code done} always runs, exactly once, ON THE WORKER THREAD: hand its work over
     * to the render thread. songs() already holds the new songs by then.
     */
    void importFiles(List<Path> files, Consumer<ImportResult> done) {
        importAll(files, (added, problems) -> done.accept(new ImportResult(added, problems)));
    }

    static boolean supported(String name) { return supported(name, EXTENSIONS); }

    /** A visible file name that Windows, macOS and Linux all accept. Keeps the extension. */
    static String cleanName(String name) { return cleanName(name, KIND.fallbackName()); }

    @Override
    String id(Song song) { return song.id(); }

    @Override
    String title(Song song) { return song.title(); }

    @Override
    SongSources.Info probe(Path file) throws IOException { return SongSources.probe(file); }

    @Override
    Song item(Path file, SongSources.Info info, String sourceName) {
        // A title that is only the dropped file's name should follow the name the copy got.
        String title = sourceName != null && Song.stem(sourceName).equals(info.title()) ? null : info.title();
        return Song.ofFile(file, title, info.artist(), info.seconds());
    }
}
