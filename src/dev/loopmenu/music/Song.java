package dev.loopmenu.music;

import java.nio.file.Path;

/** One playable song. A plain value: {@code file} is null for the built-in song only. */
record Song(String id, String title, String artist, Path file, double seconds) {
    static final String BUILTIN_ID = "builtin";
    static final String FILE_PREFIX = "file:";
    static final Song BUILTIN = new Song(BUILTIN_ID, "Note Block Song", "", null, 260.57);

    /** A song in the songs folder; blank tags fall back to the file name and "". */
    static Song ofFile(Path file, String title, String artist, double seconds) {
        String name = file.getFileName().toString();
        return new Song(FILE_PREFIX + name, title == null || title.isBlank() ? stem(name) : title.strip(),
            artist == null ? "" : artist.strip(), file, Double.isFinite(seconds) ? Math.max(0, seconds) : 0);
    }

    /** The file name without its extension. */
    static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
