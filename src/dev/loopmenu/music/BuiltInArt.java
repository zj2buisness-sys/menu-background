package dev.loopmenu.music;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The list of wallpapers inside the mod's jar. Reads the jar, so not for the render thread. */
final class BuiltInArt {
    /** {@code preset}: the name of the preset made of this wallpaper and the built-in song, empty for no preset. */
    record Entry(String key, String name, String preset) {}

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final String FOLDER = "/assets/loopmenumusic/wallpapers/";
    private static final Pattern KEY = Pattern.compile("[a-z0-9_-]{1,64}");

    private BuiltInArt() {}

    /** Null if the jar has no such wallpaper. */
    static InputStream open(String key) {
        InputStream gif = BuiltInArt.class.getResourceAsStream(FOLDER + key + ".gif");
        return gif != null ? gif : BuiltInArt.class.getResourceAsStream(FOLDER + key + ".png");
    }

    /** Never fails: a missing or damaged index gives an empty or shorter list. */
    static List<Entry> read() {
        try (InputStream in = BuiltInArt.class.getResourceAsStream(FOLDER + "index.json")) {
            if (in != null) return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            LOG.info("There are no built-in wallpapers");
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read the list of built-in wallpapers", e);
        }
        return List.of();
    }

    static List<Entry> parse(String json) {
        JsonArray array = JsonParser.parseString(json).getAsJsonArray();
        List<Entry> found = new ArrayList<>();
        for (JsonElement e : array) {
            JsonObject o = e instanceof JsonObject object ? object : new JsonObject();
            String key = Preset.text(o, "key");
            if (key == null || !KEY.matcher(key).matches() || found.stream().anyMatch(f -> f.key.equals(key))) {
                LOG.warn("Skipped a bad entry in the list of built-in wallpapers: {}", e);
                continue;
            }
            String name = Preset.cleanName(Preset.text(o, "name"));
            boolean plain = "".equals(Preset.text(o, "preset"));
            String preset = Preset.cleanName(Preset.text(o, "preset"));
            found.add(new Entry(key, name.isEmpty() ? key : name, plain ? "" : preset.isEmpty() ? name.isEmpty() ? key : name : preset));
        }
        return List.copyOf(found);
    }
}
