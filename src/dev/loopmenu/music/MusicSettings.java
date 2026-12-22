package dev.loopmenu.music;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** config/loopmenumusic.json. Used from the render thread only. */
final class MusicSettings {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    static final double MIN_SPEED = 0.5;
    static final double MAX_SPEED = 2.0;
    private static final double DEFAULT_VOLUME = 0.5;
    private static final double DEFAULT_SPEED = 1.0;
    private static final double DEFAULT_DIM = 0.45;
    private static final int MAX_FILE_NAME = 255;
    /** The hub used unless the file names another one; "" while there is none. */
    private static final String DEFAULT_HUB = "https://loopmenu-hub.menubackground.workers.dev";

    private boolean enabled = true;
    private double volume = DEFAULT_VOLUME;
    private double speed = DEFAULT_SPEED;
    private boolean pauseWhenUnfocused;
    private String song = Song.BUILTIN_ID;
    private String wallpaper = Wallpaper.NONE_ID;
    private Fit fit = Fit.FILL;
    private double dim = DEFAULT_DIM;
    private boolean allMenus = true;
    private String preset = "";
    /** Only ever changed by editing the file. Kept as it is written there. */
    private String hubUrl = "";
    private boolean hubLineMissing;
    private boolean dirty;
    private final DiskWorker worker = new DiskWorker("loopmenumusic-settings");
    /** What still has to be written; a newer one replaces it. */
    private final AtomicReference<String> waiting = new AtomicReference<>();
    /** The existing file could not be read or is damaged, so it is kept as .bak before the first save. */
    private volatile boolean unread;

    boolean enabled() { return enabled; }
    double volume() { return volume; }
    double speed() { return speed; }
    boolean pauseWhenUnfocused() { return pauseWhenUnfocused; }
    /** The id the player chose, kept even while its file is missing. SongLibrary.resolve(song()) says what to play. */
    String song() { return song; }
    /** As song(), for WallpaperLibrary.resolve. */
    String wallpaper() { return wallpaper; }
    Fit fit() { return fit; }
    /** How dark the wallpaper is behind menus other than the title screen, 0 to 1. */
    double dim() { return dim; }
    boolean allMenus() { return allMenus; }
    /** The id of the preset applied last, or "". It may be gone by now. */
    String preset() { return preset; }

    /** Null while there is no hub, or if the address in the file cannot be used. */
    URI hubAddress() { return hubAddress(hubUrl.isBlank() ? DEFAULT_HUB : hubUrl); }

    /** Makes the next save happen if the file has no hubUrl line yet, so that there is one to fill in. */
    void offerHubLine() {
        dirty |= hubLineMissing;
        hubLineMissing = false;
    }

    /** Someone has written an address there, but it is not one. */
    boolean hubAddressWrong() { return !hubUrl.isBlank() && hubAddress() == null; }

    void setEnabled(boolean v) { dirty |= v != enabled; enabled = v; }
    void setPauseWhenUnfocused(boolean v) { dirty |= v != pauseWhenUnfocused; pauseWhenUnfocused = v; }
    void setVolume(double v) { double n = cleanVolume(v); dirty |= n != volume; volume = n; }
    void setSpeed(double v) { double n = cleanSpeed(v); dirty |= n != speed; speed = n; }
    void setSong(String id) { String n = cleanSong(id); dirty |= !n.equals(song); song = n; }
    void setWallpaper(String id) { String n = cleanWallpaper(id); dirty |= !n.equals(wallpaper); wallpaper = n; }
    void setFit(Fit v) { Fit n = v == null ? Fit.FILL : v; dirty |= n != fit; fit = n; }
    void setDim(double v) { double n = cleanDim(v); dirty |= n != dim; dim = n; }
    void setAllMenus(boolean v) { dirty |= v != allMenus; allMenus = v; }
    void setPreset(String id) { String n = cleanPreset(id); dirty |= !n.equals(preset); preset = n; }

    void reset() {
        setEnabled(true);
        setVolume(DEFAULT_VOLUME);
        setSpeed(DEFAULT_SPEED);
        setPauseWhenUnfocused(false);
        setSong(Song.BUILTIN_ID);
        setWallpaper(Wallpaper.NONE_ID);
        setFit(Fit.FILL);
        setDim(DEFAULT_DIM);
        setAllMenus(true);
        setPreset("");
    }

    /** Whole percent, 0 to 1. */
    static double cleanVolume(double v) {
        return Double.isFinite(v) ? Math.round(Math.clamp(v, 0.0, 1.0) * 100) / 100.0 : DEFAULT_VOLUME;
    }

    /** Steps of 0.05, 0.50 to 2.00. */
    static double cleanSpeed(double v) {
        return Double.isFinite(v) ? Math.round(Math.clamp(v, MIN_SPEED, MAX_SPEED) * 20) / 20.0 : DEFAULT_SPEED;
    }

    /** Anything that cannot be a song id becomes the built-in song. */
    static String cleanSong(String id) {
        return named(id, Song.FILE_PREFIX) ? id : Song.BUILTIN_ID;
    }

    /** Whole percent, 0 to 1. */
    static double cleanDim(double v) {
        return Double.isFinite(v) ? Math.round(Math.clamp(v, 0.0, 1.0) * 100) / 100.0 : DEFAULT_DIM;
    }

    /** Anything that cannot be a wallpaper id becomes "none". */
    static String cleanWallpaper(String id) {
        return named(id, Wallpaper.FILE_PREFIX) || named(id, Wallpaper.BUILTIN_PREFIX) ? id : Wallpaper.NONE_ID;
    }

    static String cleanPreset(String id) {
        return named(id, Preset.USER_PREFIX) || named(id, Preset.BUILTIN_PREFIX) ? id : "";
    }

    /** https only, except for a hub on this very computer. */
    static URI hubAddress(String url) {
        if (url.isBlank()) return null;
        try {
            URI u = new URI(url.strip());
            String host = u.getHost();
            boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
            boolean good = host != null && u.getRawUserInfo() == null && u.getRawQuery() == null && u.getRawFragment() == null
                && (u.getRawPath().isEmpty() || u.getRawPath().equals("/"))
                && ("https".equalsIgnoreCase(u.getScheme()) || local && "http".equalsIgnoreCase(u.getScheme()));
            if (good) return u;
        } catch (java.net.URISyntaxException e) {
            // said below
        }
        LOG.warn("hubUrl in the settings file is not an https address, so the hub stays closed");
        return null;
    }

    static Fit cleanFit(String name) {
        for (Fit f : Fit.values()) if (f.name().equalsIgnoreCase(name)) return f;
        return Fit.FILL;
    }

    private static boolean named(String id, String prefix) {
        if (id == null || !id.startsWith(prefix)) return false;
        String name = id.substring(prefix.length());
        return !name.isEmpty() && name.length() <= MAX_FILE_NAME && !name.equals(".") && !name.equals("..")
            && name.codePoints().noneMatch(MusicSettings::badInName);
    }

    private static boolean badInName(int c) {
        int type = Character.getType(c);
        // The two joiners are part of ordinary emoji and of Persian and Indic words, so files do have them.
        return c == '/' || c == '\\' || c == '\u00a7' || type == Character.CONTROL
            || type == Character.FORMAT && c != 0x200c && c != 0x200d;
    }

    /** Never fails: any key that is missing, malformed or cut off keeps its default. */
    static MusicSettings parse(String json) {
        MusicSettings s = new MusicSettings();
        s.enabled = bool(json, "enabled", true);
        s.pauseWhenUnfocused = bool(json, "pauseWhenUnfocused", false);
        s.volume = cleanVolume(number(json, "volume", DEFAULT_VOLUME));
        s.speed = cleanSpeed(number(json, "speed", DEFAULT_SPEED));
        s.song = cleanSong(string(json, "song"));
        s.wallpaper = cleanWallpaper(string(json, "wallpaper"));
        s.fit = cleanFit(string(json, "fit"));
        s.dim = cleanDim(number(json, "dim", DEFAULT_DIM));
        s.allMenus = bool(json, "allMenus", true);
        s.preset = cleanPreset(string(json, "preset"));
        String hub = string(json, "hubUrl");
        s.hubUrl = hub == null ? "" : hub;
        return s;
    }

    // The file is one flat object of our own. The value must be followed by , or } so a cut-off number is not trusted.
    private static String raw(String json, String key, String value) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(" + value + ")\\s*[,}]").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static boolean bool(String json, String key, boolean fallback) {
        String v = raw(json, key, "true|false");
        return v == null ? fallback : Boolean.parseBoolean(v);
    }

    private static double number(String json, String key, double fallback) {
        String v = raw(json, key, "-?\\d++(?:\\.\\d++)?(?:[eE][+-]?\\d++)?");
        return v == null ? fallback : Double.parseDouble(v);
    }

    // The repeat limit is far above any file name and keeps a damaged file from exhausting the regex stack.
    private static String string(String json, String key) {
        String v = raw(json, key, "\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+){0,600}+\"");
        if (v == null) return null;
        StringBuilder b = new StringBuilder();
        for (int i = 1; i < v.length() - 1; i++) {
            char c = v.charAt(i);
            if (c != '\\') {
                b.append(c);
                continue;
            }
            c = v.charAt(++i);
            switch (c) {
                case 'u' -> {
                    try {
                        b.append((char) Integer.parseUnsignedInt(v.substring(i + 1, i + 5), 16));
                    } catch (IndexOutOfBoundsException | NumberFormatException e) {
                        return null;
                    }
                    i += 4;
                }
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    /** Plain ASCII, so any file name survives whatever encoding the file is opened with. */
    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c > 126) b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    String toJson() {
        return String.format(Locale.ROOT, """
            {
              "enabled": %b,
              "volume": %.2f,
              "speed": %.2f,
              "pauseWhenUnfocused": %b,
              "song": %s,
              "wallpaper": %s,
              "fit": %s,
              "dim": %.2f,
              "allMenus": %b,
              "preset": %s,
              "hubUrl": %s
            }
            """.replace("\n", System.lineSeparator()),
            enabled, volume, speed, pauseWhenUnfocused, quote(song), quote(wallpaper), quote(fit.name()), dim, allMenus, quote(preset),
            quote(hubUrl));
    }

    private static boolean isObject(String json) {
        try {
            return JsonParser.parseString(json).isJsonObject();
        } catch (RuntimeException | StackOverflowError e) {
            return false;
        }
    }

    static MusicSettings load(Path file) {
        try {
            if (Files.exists(file)) {
                // Decoding by constructor replaces bad bytes instead of throwing.
                String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                MusicSettings s = parse(json); // saves what it can from a damaged file
                s.unread = !isObject(json);
                s.hubLineMissing = !s.unread && raw(json, "hubUrl", "\"[^\"]*\"") == null;
                if (s.unread) LOG.warn("{} is damaged; it is kept as .bak when settings are saved", file);
                return s;
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read {}, using defaults", file, e);
            MusicSettings s = new MusicSettings();
            s.unread = true;
            return s;
        }
        MusicSettings s = new MusicSettings();
        s.hubLineMissing = true;
        return s;
    }

    /** For the game thread: writes on another one, in order, and only the newest if there is a queue. */
    void saveLater(Path file) {
        if (!dirty && waiting.get() == null) return;
        dirty = false;
        waiting.set(toJson());
        worker.submit(() -> {
            String json = waiting.getAndSet(null);
            // If it fails it is tried again with the next save.
            if (json != null && !write(file, json)) waiting.compareAndSet(null, json);
        }, null);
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

    /** Returns when it is written. */
    void saveIfChanged(Path file) {
        if (dirty && write(file, toJson())) dirty = false;
    }

    private boolean write(Path file, String json) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            if (unread && Files.exists(file)) {
                Path bak = file.resolveSibling(file.getFileName() + ".bak");
                try {
                    Files.copy(file, bak, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    Files.move(file, bak, StandardCopyOption.REPLACE_EXISTING); // works for a file that cannot be read
                }
            }
            unread = false;
            PresetStore.writeForced(tmp, json);
            PresetStore.replace(tmp, file);
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not save {}", file, e);
            return false;
        }
    }
}
