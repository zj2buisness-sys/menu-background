package dev.loopmenu.music;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** What this player took from the hub, and which of the hub's rules were accepted. */
final class HubStore {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");

    /** Local ids, "" where there is none. {@code own}: the player had shared it. */
    record Entry(String wallpaper, String song, String preset, boolean own) {}

    private final Path file;
    private final DiskWorker worker = new DiskWorker("loopmenumusic-hub");
    /** By hub id. Render thread only, as everything else here. */
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private String acceptedTerms;
    private int revision;

    HubStore(Path file) {
        this.file = file;
        load();
    }

    int revision() { return revision; }

    /** The version of the hub's rules that the player accepted on the page about sharing, or null. */
    String acceptedTerms() { return acceptedTerms; }

    void acceptTerms(String version) {
        if (version.equals(acceptedTerms)) return;
        acceptedTerms = version;
        save();
    }

    void put(String hubId, Entry e) {
        entries.put(hubId, e);
        save();
    }

    /** What the player still has of this item, or null. */
    Entry have(HubItem item) {
        Entry e = entries.get(item.id());
        if (e == null) return null;
        boolean there = switch (item.type()) {
            case "wallpaper" -> !e.wallpaper.isEmpty() && !MenuMusicClient.wallpapers().missing(e.wallpaper);
            case "song" -> !e.song.isEmpty() && !MenuMusicClient.library().missing(e.song);
            default -> MenuMusicClient.presets().find(e.preset) != null;
        };
        return there ? e : null;
    }

    /** True for a file or preset that somebody else shared. */
    boolean fromOthers(String localId) {
        return entries.values().stream().anyMatch(e -> !e.own
            && (e.wallpaper.equals(localId) || e.song.equals(localId) || e.preset.equals(localId)));
    }

    /** For when the game closes. */
    void awaitSaved(long millis) {
        long end = System.nanoTime() + millis * 1_000_000;
        try {
            while (worker.busy() && System.nanoTime() < end) Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- file ----

    private void load() {
        try {
            if (!Files.exists(file)) return;
            JsonObject o = JsonParser.parseString(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
            acceptedTerms = Preset.text(o, "acceptedTerms");
            if (!(o.get("items") instanceof JsonObject items)) return;
            for (Map.Entry<String, JsonElement> i : items.entrySet()) {
                if (!(i.getValue() instanceof JsonObject e)) continue;
                entries.put(i.getKey(), new Entry(text(e, "wallpaper"), text(e, "song"), text(e, "preset"), flag(e, "own")));
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read {}; downloads are no longer marked", file, e);
        }
    }

    private static String text(JsonObject o, String key) {
        String s = Preset.text(o, key);
        return s == null ? "" : s;
    }

    private static boolean flag(JsonObject o, String key) {
        return o.get(key) instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
    }

    private void save() {
        revision++;
        JsonObject items = new JsonObject();
        entries.forEach((id, e) -> {
            JsonObject o = new JsonObject();
            o.addProperty("wallpaper", e.wallpaper);
            o.addProperty("song", e.song);
            o.addProperty("preset", e.preset);
            o.addProperty("own", e.own);
            items.add(id, o);
        });
        JsonObject all = new JsonObject();
        if (acceptedTerms != null) all.addProperty("acceptedTerms", acceptedTerms);
        all.add("items", items);
        String json = all.toString();
        worker.submit(() -> {
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                Files.createDirectories(file.toAbsolutePath().getParent());
                PresetStore.writeForced(tmp, json);
                PresetStore.replace(tmp, file);
            } catch (IOException e) {
                LOG.warn("Could not save {}", file, e);
            }
        }, null);
    }
}
