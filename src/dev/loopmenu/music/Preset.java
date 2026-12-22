package dev.loopmenu.music;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** A song and a wallpaper that go together. A plain value; the song or wallpaper it names may be gone. */
record Preset(String id, String name, String song, String wallpaper, double speed, Fit fit) {
    static final String BUILTIN_PREFIX = "builtin:";
    static final String USER_PREFIX = "user:";
    static final int MAX_NAME = 40;

    /** Built-in presets cannot be renamed, deleted or overwritten. */
    boolean builtIn() { return id.startsWith(BUILTIN_PREFIX); }

    /** The file names of the song and wallpaper that are gone, in that order; empty if all is there or not read yet. */
    List<String> missing(SongLibrary songs, WallpaperLibrary wallpapers) {
        List<String> gone = new ArrayList<>(2);
        if (songs.missing(song)) gone.add(song.substring(song.indexOf(':') + 1));
        if (wallpapers.missing(wallpaper)) gone.add(wallpaper.substring(wallpaper.indexOf(':') + 1));
        return gone;
    }

    /** At most 40 characters, one line, without formatting codes; "" if nothing visible is left. */
    static String cleanName(String name) {
        if (name == null) return "";
        StringBuilder b = new StringBuilder();
        boolean[] visible = {false};
        name.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (c == '\t' || c == '\n' || c == '\r' || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) {
                b.append(' ');
                return;
            }
            // Also the marks that turn the writing direction of everything after them.
            if (c == '\u00a7' || type == Character.CONTROL || type == Character.SURROGATE
                || c >= 0x202a && c <= 0x202e || c >= 0x2066 && c <= 0x2069) return;
            visible[0] |= type != Character.FORMAT && !Character.isSpaceChar(c);
            b.appendCodePoint(c);
        });
        return visible[0] ? cut(Normalizer.normalize(b, Normalizer.Form.NFC).strip(), MAX_NAME) : "";
    }

    static String cut(String s, int characters) {
        return s.codePointCount(0, s.length()) <= characters ? s : s.substring(0, s.offsetByCodePoints(0, characters)).strip();
    }

    String toJson() {
        // Plain ASCII, as in MusicSettings.
        return String.format(Locale.ROOT, "{%n  \"name\": %s,%n  \"song\": %s,%n  \"wallpaper\": %s,%n  \"speed\": %.2f,%n  \"fit\": %s%n}%n",
            MusicSettings.quote(name), MusicSettings.quote(song), MusicSettings.quote(wallpaper), speed, MusicSettings.quote(fit.name()));
    }

    /** Throws a RuntimeException if this is not a preset. Single values that make no sense get their default. */
    static Preset parse(String fileName, String json) {
        if (!(JsonParser.parseString(json) instanceof JsonObject o)) throw new IllegalArgumentException("not a JSON object");
        String song = text(o, "song");
        String wallpaper = text(o, "wallpaper");
        if (song == null && wallpaper == null) throw new IllegalArgumentException("neither a song nor a wallpaper");
        String name = cleanName(text(o, "name"));
        if (name.isEmpty()) name = cleanName(Song.stem(fileName));
        double speed = 1;
        try {
            if (o.get("speed") instanceof JsonPrimitive p) speed = p.getAsDouble();
        } catch (NumberFormatException e) {
            // keeps 1
        }
        return new Preset(USER_PREFIX + fileName, name.isEmpty() ? "Preset" : name, MusicSettings.cleanSong(song),
            MusicSettings.cleanWallpaper(wallpaper), MusicSettings.cleanSpeed(speed), MusicSettings.cleanFit(text(o, "fit")));
    }

    static String text(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
    }
}
