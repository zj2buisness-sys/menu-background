package dev.loopmenu.music;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Remembers which songs downloaded presets are waiting for and puts them in once the player has added them. Kept in a
 * small file of its own beside the settings, so preset files stay as version 2.0.0 knows them. Any thread; only the
 * constructor reads the disk on the caller's thread.
 */
final class SongHints {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final long MAX_BYTES = 1 << 20;
    private static final int MAX_HINTS = 1000;
    private static final double SECONDS_APART = 2;

    /** Made the first time it is asked for. */
    private static final class Game {
        static final SongHints HINTS = new SongHints(FabricLoader.getInstance().getConfigDir().resolve("loopmenumusic-wanted-songs.json"));
    }

    private final Path file;
    private final DiskWorker worker = new DiskWorker("loopmenumusic-hints");
    /** By preset id, which stays the same when a preset is renamed. */
    private final Map<String, SongHint> hints = new LinkedHashMap<>();
    private int songsSeen = -1;
    private int presetsSeen = -1;

    SongHints(Path file) {
        this.file = file.toAbsolutePath().normalize();
        try {
            if (!Files.exists(this.file)) return;
            if (Files.size(this.file) > MAX_BYTES) throw new IOException("too large");
            for (Map.Entry<String, JsonElement> e : HubModels.object(Files.readAllBytes(this.file)).entrySet()) {
                SongHint hint = e.getValue() instanceof JsonObject o ? HubModels.hint(o) : null;
                if (hint != null && hints.size() < MAX_HINTS && !MusicSettings.cleanPreset(e.getKey()).isEmpty()) hints.put(e.getKey(), hint);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read {}", this.file, e);
        }
    }

    /** Those of the running game. */
    static SongHints game() { return Game.HINTS; }

    /** The song this preset is waiting for, or null. */
    synchronized SongHint get(String presetId) { return hints.get(presetId); }

    synchronized void put(String presetId, SongHint hint) {
        hints.remove(presetId);
        while (hints.size() >= MAX_HINTS) hints.remove(hints.keySet().iterator().next());
        hints.put(presetId, hint);
        songsSeen = -1;
        save();
    }

    /**
     * A song came from the hub, where it was called {@code there}; here it may have another title, if its file has no
     * tags. Presets that wait for it under the hub's title then wait for the title it has here.
     */
    synchronized void arrived(SongHint there, Song here) {
        Song named = new Song("", there.title(), there.artist(), null, there.seconds());
        for (Map.Entry<String, SongHint> e : hints.entrySet()) {
            if (match(e.getValue(), List.of(named)) == null) continue;
            e.setValue(SongHint.of(here));
            songsSeen = -1;
            save();
        }
    }

    synchronized void remove(String presetId) {
        if (hints.remove(presetId) != null) save();
    }

    /**
     * Call this every tick or so: it does nothing unless songs or presets changed. Gives the presets that just got
     * their song; the one the player has applied has to be applied again.
     */
    synchronized List<Preset> link(SongLibrary songs, PresetStore presets) {
        if (hints.isEmpty()) return List.of();
        int songsNow = songs.revision();
        int presetsNow = presets.revision();
        if (songsNow == songsSeen && presetsNow == presetsSeen) return List.of();
        if (songs.busy() || presets.busy() || presets.presets().isEmpty() || !presets.problem().isEmpty()) return List.of(); // not known yet
        songsSeen = songsNow;
        presetsSeen = presetsNow;
        List<Preset> linked = new ArrayList<>();
        for (Map.Entry<String, SongHint> e : List.copyOf(hints.entrySet())) {
            Preset p = presets.find(e.getKey());
            if (p == null || !p.song().equals(Song.BUILTIN_ID)) {
                hints.remove(e.getKey()); // gone, or the player picked a song
                save();
                continue;
            }
            Song song = match(e.getValue(), songs.songs());
            // Saving goes by name; with two presets of one name it would change the wrong one.
            if (song == null || !p.equals(presets.overwrites(p.name()))) continue;
            linked.add(presets.save(p.name(), song.id(), p.wallpaper(), p.speed(), p.fit()));
            hints.remove(e.getKey());
            save();
        }
        return linked;
    }

    /** The song with this title and, within two seconds, this length; the same artist and the closest length win. Or null. */
    static Song match(SongHint hint, List<Song> songs) {
        String title = plain(hint.title());
        String artist = plain(hint.artist());
        Song best = null;
        double bestScore = Double.MAX_VALUE;
        for (Song s : songs) {
            double apart = Math.abs(s.seconds() - hint.seconds());
            if (!(apart <= SECONDS_APART)) continue;
            String name = plain(s.title());
            // Files without tags are often called "Artist - Title".
            boolean withArtist = !artist.isEmpty() && name.equals(artist + title);
            if (!name.equals(title) && !withArtist) continue;
            double score = apart + (withArtist || plain(s.artist()).equals(artist) ? 0 : 10);
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best;
    }

    /** Letters and digits only, without case and accents. */
    static String plain(String s) {
        String lower = Normalizer.normalize(s, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT);
        String plain = lower.replaceAll("[^\\p{L}\\p{N}]+", "");
        return plain.isEmpty() ? lower.strip() : plain;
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

    private void save() {
        JsonObject all = new JsonObject();
        hints.forEach((id, h) -> {
            JsonObject o = new JsonObject();
            o.add("title", new JsonPrimitive(h.title()));
            o.add("artist", new JsonPrimitive(h.artist()));
            o.add("seconds", new JsonPrimitive(h.seconds()));
            all.add(id, o);
        });
        String json = all.toString();
        worker.submit(() -> {
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            try {
                Files.createDirectories(file.getParent());
                Files.write(temp, json.getBytes(StandardCharsets.UTF_8));
                PresetStore.replace(temp, file);
            } catch (IOException e) {
                LOG.warn("Could not save {}", file, e);
            }
        }, null);
    }
}
