package dev.loopmenu.music;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The presets folder, one JSON file per preset. Methods may be called from the render thread at any rate: changes show
 * at once, and one daemon thread writes them. A change that could not be written is kept and tried again with the next
 * change or refresh. This class only ever deletes a preset's own file, never a song or a picture.
 */
final class PresetStore {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final long MAX_BYTES = 64 << 10;
    private static final String EXTENSION = ".json";

    /** What still has to reach the disk; a null preset means delete. Compared by identity. */
    private static final class Change {
        final Preset preset;
        /** Saved before the folder was read: afterwards, gets another name if an older preset has this one. */
        final boolean early;

        Change(Preset preset, boolean early) {
            this.preset = preset;
            this.early = early;
        }
    }

    private final Path folder;
    private final DiskWorker worker = new DiskWorker("loopmenumusic-presets");
    private final AtomicBoolean scanQueued = new AtomicBoolean();

    // Guarded by this. Keys are file names.
    private final Map<String, Preset> user = new HashMap<>();
    private final Map<String, Change> changes = new HashMap<>();
    private List<Preset> builtIn = List.of();
    private boolean ready;

    private volatile List<Preset> list = List.of();
    private volatile String problem = "";
    private volatile int revision;

    // Worker thread only.
    /** The files on disk that hold one of our presets. Any other file is never overwritten or deleted. */
    private final Set<String> known = new HashSet<>();
    /** Bad files already logged, with their time and size. */
    private final Map<String, String> logged = new HashMap<>();
    private boolean builtInLoaded;

    PresetStore(Path folder) { this.folder = folder.toAbsolutePath().normalize(); }

    /** May not exist until the first refresh has finished. */
    Path folder() { return folder; }

    /** The built-in ones first, then the player's by name. Empty until the first refresh has finished. */
    List<Preset> presets() { return list; }

    /** Null if there is no such preset (now). */
    Preset find(String id) { return first(p -> p.id().equals(id)); }

    /** The player's preset that save() with this name would overwrite, or null. */
    Preset overwrites(String name) {
        String clean = Preset.cleanName(name);
        return clean.isEmpty() ? null : first(p -> !p.builtIn() && p.name().equals(clean));
    }

    private Preset first(Predicate<Preset> test) {
        for (Preset p : list) if (test.test(p)) return p;
        return null;
    }

    /** Goes up when presets() or problem() changed. */
    int revision() { return revision; }

    /** True while the folder is being read or written. */
    boolean busy() { return worker.busy(); }

    /** A sentence for the player if the folder could not be read or written lately, else "". */
    String problem() { return problem; }

    /**
     * For when the game closes: tries what could not be written once more and waits until that is done. False if it
     * took too long or failed.
     */
    boolean awaitSaved(long millis) {
        long end = System.nanoTime() + millis * 1_000_000;
        synchronized (this) {
            if (!changes.isEmpty()) worker.submit(() -> report(write() ? "" : null), null);
        }
        try {
            while (worker.busy() && System.nanoTime() < end) Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (this) {
            return changes.isEmpty();
        }
    }

    /** Overwrites the player's preset of that name if there is one. An empty name becomes "Preset 1", "Preset 2"... */
    synchronized Preset save(String name, String song, String wallpaper, double speed, Fit fit) {
        String clean = Preset.cleanName(name);
        Preset old = overwrites(clean);
        if (clean.isEmpty()) clean = numbered();
        String file = old == null ? newFile(clean) : file(old);
        Preset p = new Preset(Preset.USER_PREFIX + file, clean, MusicSettings.cleanSong(song),
            MusicSettings.cleanWallpaper(wallpaper), MusicSettings.cleanSpeed(speed), fit == null ? Fit.FILL : fit);
        put(file, p);
        return p;
    }

    /** The id stays. A name that is taken gets a number. Does nothing for a built-in or unknown preset. */
    synchronized void rename(String id, String name) {
        Preset p = find(id);
        if (p == null || p.builtIn()) return;
        String clean = Preset.cleanName(name);
        if (clean.equals(p.name())) return;
        if (clean.isEmpty()) clean = numbered();
        String unique = freeName(clean, n -> overwrites(n) != null && overwrites(n) != p);
        if (!unique.equals(p.name())) put(file(p), new Preset(id, unique, p.song(), p.wallpaper(), p.speed(), p.fit()));
    }

    /** Removes the preset's own file, nothing else. Does nothing for a built-in or unknown preset. */
    synchronized void delete(String id) {
        Preset p = find(id);
        if (p != null && !p.builtIn()) put(file(p), null);
    }

    /** Reads the folder again on the worker thread; does nothing if that is already queued. */
    void refresh() {
        if (!scanQueued.compareAndSet(false, true)) return;
        worker.submit(() -> {
            scanQueued.set(false);
            scan();
        }, null);
    }

    /** The name itself, or with the first number that makes it free. */
    private static String freeName(String name, Predicate<String> taken) {
        String free = name;
        for (int i = 2; taken.test(free); i++) {
            String suffix = " (" + i + ")";
            free = Preset.cut(name, Preset.MAX_NAME - suffix.length()) + suffix;
        }
        return free;
    }

    private static String file(Preset p) { return p.id().substring(Preset.USER_PREFIX.length()); }

    private String numbered() {
        for (int i = 1; ; i++) {
            String name = "Preset " + i;
            if (first(p -> p.name().equals(name)) == null) return name;
        }
    }

    private String newFile(String name) {
        String base = Song.stem(MediaLibrary.cleanName(name + EXTENSION, "preset"));
        try {
            folder.resolve(base);
        } catch (InvalidPathException e) {
            base = "preset"; // some Linux setups only take ASCII file names
        }
        // The folder's names are not known yet, so take one that cannot be there.
        if (!ready) return base + "-" + UUID.randomUUID().toString().substring(0, 8) + EXTENSION;
        for (int i = 1; ; i++) {
            String file = base + (i == 1 ? "" : " (" + i + ")") + EXTENSION;
            // A file waiting to be deleted still has its name. Windows sees no difference between A and a.
            if (user.keySet().stream().noneMatch(file::equalsIgnoreCase) && changes.keySet().stream().noneMatch(file::equalsIgnoreCase)) return file;
        }
    }

    private void put(String file, Preset p) {
        if (p == null) user.remove(file);
        else user.put(file, p);
        Change before = changes.get(file);
        changes.put(file, new Change(p, before != null ? before.early : !ready));
        publish(problem);
        worker.submit(() -> report(write() ? "" : null), null);
    }

    private synchronized void publish(String newProblem) {
        List<Preset> all = new ArrayList<>(user.values());
        all.sort(Comparator.comparing(Preset::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Preset::id));
        all.addAll(0, builtIn);
        if (all.equals(list) && newProblem.equals(problem)) return;
        list = List.copyOf(all);
        problem = newProblem;
        revision++;
    }

    // ---- everything below runs on the worker thread ----

    /** {@code failed}: null for a failed write, else the sentence to show or "". */
    private void report(String failed) {
        publish(failed != null ? failed : "The presets folder cannot be written to. Your changes are kept until the game closes.");
    }

    /** Writes all changes that are waiting. False if any has to stay. */
    private boolean write() {
        Map<String, Change> todo;
        synchronized (this) {
            todo = new HashMap<>(changes);
        }
        boolean all = true;
        for (Map.Entry<String, Change> e : todo.entrySet()) {
            String file = e.getKey();
            Change c = e.getValue();
            try {
                if (c.preset != null) {
                    writeFile(file, c.preset.toJson());
                    known.add(file);
                } else if (known.contains(file)) {
                    Files.deleteIfExists(folder.resolve(file));
                    known.remove(file);
                }
                synchronized (this) {
                    // An early save is settled by the first scan.
                    if (changes.get(file) == c && (ready || !c.early)) changes.remove(file);
                }
            } catch (IOException | RuntimeException x) {
                all = false;
                LOG.warn("Could not {} the preset {}, trying again later", c.preset == null ? "delete" : "save", file, x);
            }
        }
        return all;
    }

    private void writeFile(String file, String json) throws IOException {
        Files.createDirectories(folder);
        Path target = folder.resolve(file);
        Path temp = folder.resolve(MediaLibrary.TEMP_PREFIX + UUID.randomUUID() + ".part");
        try {
            writeForced(temp, json);
            if (!known.contains(file) && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) stepAside(file, target);
            replace(temp, target);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException e) {
                LOG.debug("Could not remove {}", temp, e);
            }
        }
    }

    /** Someone put a file of this name here since the last refresh. It is kept under the next free name. */
    private void stepAside(String file, Path target) throws IOException {
        for (int i = 2; ; i++) {
            Path free = folder.resolve(Song.stem(file) + " (" + i + ")" + EXTENSION);
            boolean taken;
            synchronized (this) {
                String name = free.getFileName().toString();
                taken = user.keySet().stream().anyMatch(name::equalsIgnoreCase);
            }
            if (taken || Files.exists(free, LinkOption.NOFOLLOW_LINKS)) continue;
            Files.move(target, free);
            LOG.info("Renamed {} to {} to make room for a new preset", target, free.getFileName());
            refresh(); // shows it
            return;
        }
    }

    /** Returns when the text is on the disk itself, so that a power cut after the rename cannot leave an empty file. */
    static void writeForced(Path file, String text) throws IOException {
        try (FileChannel out = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
            ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) out.write(bytes);
            out.force(true);
        }
    }

    static void replace(Path temp, Path target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException e) {
                // On Windows a virus scanner can hold the old file open for a moment.
                if (attempt == 4) throw e;
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void scan() {
        List<Preset> fixed = null;
        if (!builtInLoaded) {
            builtInLoaded = true;
            fixed = BuiltInArt.read().stream().filter(e -> !e.preset().isEmpty()).map(e -> new Preset(Preset.BUILTIN_PREFIX + e.key(), e.preset(), Song.BUILTIN_ID,
                Wallpaper.BUILTIN_PREFIX + e.key(), 1, Fit.FILL)).toList();
        }
        boolean written = write();
        Map<String, Preset> found = null;
        try {
            Files.createDirectories(folder);
            found = readFolder();
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read the presets folder {}", folder, e);
        }
        synchronized (this) {
            if (fixed != null) builtIn = fixed;
            if (found != null) {
                known.clear();
                known.addAll(found.keySet());
                merge(found);
            }
        }
        report(found == null ? "The presets folder could not be opened." : written ? "" : null);
    }

    /** What has not reached the disk yet counts more than what is there. Called while holding the lock. */
    private void merge(Map<String, Preset> found) {
        boolean more = false;
        for (Map.Entry<String, Change> e : List.copyOf(changes.entrySet())) {
            String file = e.getKey();
            Change c = e.getValue();
            if (c.early) {
                Preset p = c.preset;
                if (p != null) {
                    String name = freeName(p.name(), n -> found.entrySet().stream()
                        .anyMatch(f -> !f.getKey().equals(file) && f.getValue().name().equals(n)));
                    p = new Preset(p.id(), name, p.song(), p.wallpaper(), p.speed(), p.fit());
                }
                if (Objects.equals(found.get(file), p)) {
                    changes.remove(file);
                } else {
                    changes.put(file, new Change(p, false));
                    more = true;
                }
                c = new Change(p, false);
            }
            if (c.preset == null) found.remove(file);
            else found.put(file, c.preset);
        }
        user.clear();
        user.putAll(found);
        ready = true;
        if (more) worker.submit(() -> report(write() ? "" : null), null);
    }

    private Map<String, Preset> readFolder() throws IOException {
        Map<String, Preset> found = new HashMap<>();
        try (DirectoryStream<Path> dir = Files.newDirectoryStream(folder)) {
            for (Path p : dir) {
                String name = p.getFileName().toString();
                try {
                    if (MediaLibrary.TEMP_NAME.matcher(name).matches()) {
                        // Our own half-made file, left behind if the game stopped while writing it.
                        long age = System.currentTimeMillis() - Files.getLastModifiedTime(p).toMillis();
                        if (age > MediaLibrary.STALE_TEMP_MS) Files.deleteIfExists(p);
                        continue;
                    }
                    if (!name.toLowerCase(Locale.ROOT).endsWith(EXTENSION) || name.startsWith(".")) continue;
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                    if (!a.isRegularFile()) continue;
                    String stamp = a.size() + " " + a.lastModifiedTime();
                    if (stamp.equals(logged.get(name))) continue; // still the same bad file
                    try {
                        if (a.size() > MAX_BYTES) throw new IllegalArgumentException("too large");
                        found.put(name, Preset.parse(name, new String(Files.readAllBytes(p), StandardCharsets.UTF_8)));
                    } catch (RuntimeException | StackOverflowError e) {
                        logged.put(name, stamp);
                        LOG.warn("Skipped {}, which is not a preset: {}", p, e.toString());
                    }
                } catch (NoSuchFileException e) {
                    // Removed just now.
                } catch (IOException e) {
                    LOG.warn("Could not read the preset {}", p, e);
                    synchronized (this) {
                        if (user.get(name) != null) found.put(name, user.get(name)); // busy, not gone
                    }
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return found;
    }
}
