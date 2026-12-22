package dev.loopmenu.music;

import java.nio.file.Path;

/** One picture or animation. A plain value: {@code file} is null for {@link #NONE} and the built-in ones. */
record Wallpaper(String id, String name, Path file, int width, int height, int frames, double seconds) {
    static final String NONE_ID = "none";
    static final String BUILTIN_PREFIX = "builtin:";
    static final String FILE_PREFIX = Song.FILE_PREFIX;
    /** Leave the menu as it is. */
    static final Wallpaper NONE = new Wallpaper(NONE_ID, "None", null, 0, 0, 0, 0);
}
