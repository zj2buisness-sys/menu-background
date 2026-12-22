package dev.loopmenu.music;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A folder of the player's own files plus a few built-in items, shared by {@link SongLibrary} and
 * {@link WallpaperLibrary}. {@code T} is an item, {@code I} what probing a file gives. Every public method may be called
 * from the render thread at any rate: none touches the disk itself. All file work happens in order on one daemon thread, which ends when there has been nothing to do for a while.
 */
abstract class MediaLibrary<T, I> {
    record Problem(String fileName, String message) {}

    /**
     * What differs between the libraries, mostly words. {@code plural} is as in "The songs folder", {@code types} as in
     * "Only .mp3 and .ogg files", {@code unusable} the message for a file that failed without giving a reason.
     */
    record Kind(String threadName, String plural, String types, Set<String> extensions, String unusable, String fallbackName,
                String readme) {}

    private record State<T>(List<T> items, Map<String, T> byId, List<Problem> problems, int revision, boolean ready) {}

    /** What probing a file of this size and time gave: an item, or the message saying why not. */
    private record Entry<T>(long size, FileTime time, T item, String message) {
        boolean matches(BasicFileAttributes a) { return size == a.size() && time.equals(a.lastModifiedTime()); }
    }

    @SuppressWarnings("serial")
    private static final class ImportException extends Exception {
        ImportException(String message) { super(message, null, false, false); }
    }

    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    static final long MAX_IMPORT_BYTES = 200L << 20;
    private static final int MAX_NAME_BYTES = 200;
    private static final long RECENT_MS = 3000;
    private static final long SETTLE_MS = 300;
    private static final long PUBLISH_NANOS = 500_000_000L;
    static final long STALE_TEMP_MS = 3_600_000;
    static final String TEMP_PREFIX = ".loopmenumusic-";
    static final Pattern TEMP_NAME = Pattern.compile(Pattern.quote(TEMP_PREFIX) + "[0-9a-f-]{36}\\.part");
    private static final Pattern RESERVED =
        Pattern.compile("(?:CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|(?:COM|LPT)[0-9\u00b9\u00b2\u00b3])\\s*(?:\\..*)?",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final String STILL_COPYING = "This file is still being copied. Try again when it is finished.";

    /** The item that stands in for a missing one, always first in the list. */
    private final T standard;
    private final Kind kind;
    private final Path folder;
    private final DiskWorker worker;
    private final AtomicBoolean scanQueued = new AtomicBoolean();
    private volatile State<T> state;
    private volatile String wanted = "";

    // Worker thread only; the cache is by file name.
    private final Map<String, Entry<T>> cache = new HashMap<>();
    private List<T> builtIn;
    private boolean builtInLoaded;
    private Problem folderProblem;
    private long lastPublish;

    MediaLibrary(Path folder, Kind kind, T standard) {
        this.folder = folder.toAbsolutePath().normalize();
        this.kind = kind;
        this.standard = standard;
        builtIn = List.of(standard);
        state = new State<>(builtIn, Map.of(id(standard), standard), List.of(), 0, false);
        worker = new DiskWorker(kind.threadName());
    }

    abstract String id(T item);

    abstract String title(T item);

    /** Reads what the library needs to know about a file. The message of an IOException is shown to the player. */
    abstract I probe(Path file) throws IOException;

    /** The item for a file in the folder. {@code sourceName}: the name it was imported from, or null. */
    abstract T item(Path file, I info, String sourceName);

    /** The items shown before the player's own, the standard one first. Called once, on the worker thread. */
    List<T> loadBuiltIn() { return List.of(standard); }

    /** May not exist until the first refresh has finished. */
    Path folder() { return folder; }

    /** The built-in items first, then by title. Fills up in steps while a big folder is read for the first time. */
    List<T> items() { return state.items; }

    /** Null if there is no such item (now). */
    T find(String id) { return id == null ? null : lookup(state, id); }

    /** By exact id, else the only item whose file name differs just in upper and lower case. */
    private T lookup(State<T> s, String id) {
        T exact = s.byId.get(id);
        if (exact != null || !s.ready) return exact;
        T match = null;
        for (T item : s.items) {
            if (id(item).equalsIgnoreCase(id)) {
                if (match != null) return null;
                match = item;
            }
        }
        return match;
    }

    /**
     * What to use for a saved id: the item; the standard one if its file is missing or unusable; or null while the
     * folder has not been read yet, so that the standard one does not start only to be replaced a moment later.
     * The id itself should stay in the settings: when the file returns, this gives that item again.
     */
    T resolve(String id) {
        if (id != null) wanted = id; // the first scan reads this one early
        State<T> s = state;
        T item = id == null ? standard : lookup(s, id);
        return item != null ? item : s.ready ? standard : null;
    }

    /** True if the folder has been read and has no usable item with this id. */
    boolean missing(String id) {
        State<T> s = state;
        return s.ready && id != null && lookup(s, id) == null;
    }

    /** Goes up when items() or problems() changed. */
    int revision() { return state.revision; }

    /** True while a scan or an import is waiting or running. */
    boolean busy() { return worker.busy(); }

    /** Files in the folder that cannot be used. Import problems go to the import's callback instead. */
    List<Problem> problems() { return state.problems; }

    /** Reads the folder again on the worker thread; does nothing if that is already queued. */
    void refresh() {
        if (!scanQueued.compareAndSet(false, true)) return;
        worker.submit(() -> {
            scanQueued.set(false);
            scan();
        }, null);
    }

    /**
     * Copies files into the folder. {@code done} (added items, problems) always runs, exactly once, ON THE WORKER
     * THREAD. items() already holds the new ones by then.
     */
    final void importAll(List<Path> files, BiConsumer<List<T>, List<Problem>> done) {
        List<Path> wantedFiles = files.stream().filter(Objects::nonNull).toList();
        List<T> added = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        worker.submit(() -> importAll(wantedFiles, added, problems),
            () -> done.accept(List.copyOf(new LinkedHashSet<>(added)), List.copyOf(problems)));
    }

    // ---- everything below runs on the worker thread ----

    private void scan() {
        try {
            if (!builtInLoaded) {
                builtInLoaded = true;
                builtIn = loadBuiltIn();
            }
            createFolder();
            Map<String, BasicFileAttributes> files = list();
            folderProblem = null;
            cache.keySet().retainAll(files.keySet());
            files.entrySet().removeIf(f -> {
                Entry<T> e = cache.get(f.getKey());
                return e != null && e.matches(f.getValue());
            });
            skipUnsettled(files);
            while (!files.isEmpty()) {
                String id = wanted;
                String next = id.startsWith(Song.FILE_PREFIX) ? id.substring(Song.FILE_PREFIX.length()) : "";
                boolean first = files.containsKey(next);
                if (!first) next = files.keySet().iterator().next();
                read(next, files.remove(next));
                if (first || System.nanoTime() - lastPublish > PUBLISH_NANOS) publish(false);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not read the {} folder {}", kind.plural(), folder, e);
            folderProblem = new Problem(String.valueOf(folder.getFileName()), cannotOpen());
        } finally {
            publish(true);
        }
    }

    private String cannotOpen() { return "The " + kind.plural() + " folder could not be opened."; }

    private void createFolder() throws IOException {
        if (Files.isDirectory(folder)) return;
        Files.createDirectories(folder);
        try {
            Files.writeString(folder.resolve("README.txt"), kind.readme().replace("\n", System.lineSeparator()),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (IOException e) {
            LOG.warn("Could not write README.txt in {}", folder, e);
        }
    }

    /** The visible files of the right types directly in the folder. */
    private Map<String, BasicFileAttributes> list() throws IOException {
        Map<String, BasicFileAttributes> found = new LinkedHashMap<>();
        try (DirectoryStream<Path> dir = Files.newDirectoryStream(folder)) {
            for (Path p : dir) {
                String name = p.getFileName().toString();
                try {
                    if (TEMP_NAME.matcher(name).matches()) {
                        // Our own half-made copy, left behind if the game was closed during an import.
                        if (System.currentTimeMillis() - Files.getLastModifiedTime(p).toMillis() > STALE_TEMP_MS) Files.deleteIfExists(p);
                    } else if (supported(name, kind.extensions()) && !name.startsWith(".") && !Files.isHidden(p)) {
                        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                        if (a.isRegularFile()) found.put(name, a);
                    }
                } catch (IOException e) {
                    LOG.debug("Skipped {} for now", p, e);
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return found;
    }

    /** Drops files written to moments ago whose size or time is still moving; the next refresh looks again. */
    private void skipUnsettled(Map<String, BasicFileAttributes> files) {
        long now = System.currentTimeMillis();
        List<String> recent = files.entrySet().stream()
            .filter(f -> Math.abs(now - f.getValue().lastModifiedTime().toMillis()) < RECENT_MS).map(Map.Entry::getKey).toList();
        if (recent.isEmpty()) return;
        try {
            Thread.sleep(SETTLE_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (String name : recent) if (!unchanged(folder.resolve(name), files.get(name))) files.remove(name);
    }

    private static boolean unchanged(Path p, BasicFileAttributes before) {
        try {
            BasicFileAttributes now = Files.readAttributes(p, BasicFileAttributes.class);
            return now.size() == before.size() && now.lastModifiedTime().equals(before.lastModifiedTime());
        } catch (IOException e) {
            return false;
        }
    }

    /** Probes one file into the cache; leaves the cache alone if the file is busy. */
    private void read(String name, BasicFileAttributes a) {
        Path p = folder.resolve(name);
        T item = null;
        String message = null;
        try {
            tryOpen(p);
            item = item(p, tryProbe(p), null);
        } catch (ImportException e) {
            message = e.getMessage();
        } catch (AccessDeniedException e) {
            // Not remembered: permissions can change without the size or time changing.
            cache.put(name, new Entry<>(-1, a.lastModifiedTime(), null, "This file could not be opened."));
            return;
        } catch (IOException e) {
            LOG.debug("{} is busy or gone, trying again at the next refresh", p, e);
            return;
        }
        if (unchanged(p, a)) cache.put(name, new Entry<>(a.size(), a.lastModifiedTime(), item, message));
    }

    private static void tryOpen(Path p) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            in.read();
        }
    }

    private I tryProbe(Path p) throws ImportException, IOException {
        try {
            return Objects.requireNonNull(probe(p));
        } catch (IOException e) {
            if (e.getCause() instanceof java.nio.file.FileSystemException locked) throw locked; // busy, not bad
            LOG.debug("Not usable: {}", p, e);
            String m = e.getMessage();
            throw new ImportException(m == null || m.isBlank() ? kind.unusable() : m);
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            LOG.warn("Could not read {}", p, e);
            throw new ImportException(kind.unusable());
        }
    }

    private void publish(boolean ready) {
        lastPublish = System.nanoTime();
        List<T> items = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        cache.forEach((name, e) -> {
            if (e.item != null) items.add(e.item);
            else problems.add(new Problem(name, e.message));
        });
        items.sort(Comparator.comparing(this::title, String.CASE_INSENSITIVE_ORDER).thenComparing(this::id));
        items.addAll(0, builtIn);
        problems.sort(Comparator.comparing(Problem::fileName));
        if (folderProblem != null) problems.addFirst(folderProblem);
        State<T> old = state;
        boolean changed = !items.equals(old.items) || !problems.equals(old.problems);
        if (!changed && (old.ready || !ready)) return;
        Map<String, T> byId = new HashMap<>();
        for (T t : items) byId.put(id(t), t);
        state = new State<>(List.copyOf(items), byId, List.copyOf(problems), old.revision + (changed ? 1 : 0), old.ready || ready);
    }

    private void importAll(List<Path> files, List<T> added, List<Problem> problems) {
        Map<String, BasicFileAttributes> present = null;
        try {
            createFolder();
            present = list();
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not open the {} folder {}", kind.plural(), folder, e);
        }
        for (Path file : files) {
            String name = file.getFileName() == null ? file.toString() : file.getFileName().toString();
            try {
                added.add(importOne(file, name, present));
            } catch (ImportException e) {
                problems.add(new Problem(name, e.getMessage()));
            } catch (IOException | RuntimeException e) {
                LOG.warn("Could not add {}", file, e);
                problems.add(new Problem(name, "This file could not be added."));
            }
            if (System.nanoTime() - lastPublish > PUBLISH_NANOS) publish(false);
        }
        publish(false);
    }

    private T importOne(Path source, String name, Map<String, BasicFileAttributes> present) throws ImportException, IOException {
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(source, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            throw new ImportException("This file could not be found.");
        } catch (IOException e) {
            throw new ImportException("This file could not be opened.");
        }
        if (a.isDirectory()) throw new ImportException("Folders cannot be added. Drop the " + kind.plural() + " themselves.");
        if (!a.isRegularFile() || !supported(name, kind.extensions())) throw new ImportException("Only " + kind.types() + " files can be added.");
        if (a.size() > MAX_IMPORT_BYTES) throw new ImportException("This file is larger than 200 MB.");
        try {
            tryOpen(source);
        } catch (IOException e) {
            throw new ImportException("This file could not be opened.");
        }
        if (present == null) throw new ImportException(cannotOpen());
        I info = tryProbe(source);

        String there = alreadyThere(source, name, a, present);
        if (there != null) return remember(there, present.get(there), info, name);

        Path temp = folder.resolve(TEMP_PREFIX + UUID.randomUUID() + ".part");
        try {
            copy(source, temp, a.size());
            if (!unchanged(source, a)) throw new ImportException(STILL_COPYING);
            String target = place(temp, cleanName(name, kind.fallbackName()));
            BasicFileAttributes placed = Files.readAttributes(folder.resolve(target), BasicFileAttributes.class);
            present.put(target, placed);
            return remember(target, placed, info, name);
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException e) {
                LOG.warn("Could not remove the temporary file {}", temp, e);
            }
        }
    }

    private T remember(String name, BasicFileAttributes a, I info, String sourceName) {
        T item = item(folder.resolve(name), info, sourceName);
        cache.put(name, new Entry<>(a.size(), a.lastModifiedTime(), item, null));
        return item;
    }

    /** The name of the folder's own copy: the very same file, or one of the same type with the same content. */
    private String alreadyThere(Path source, String name, BasicFileAttributes a, Map<String, BasicFileAttributes> present) {
        try {
            if (present.containsKey(name) && Files.isSameFile(source, folder.resolve(name))) return name;
        } catch (IOException e) {
            LOG.debug("Could not compare {}", source, e);
        }
        for (Map.Entry<String, BasicFileAttributes> p : present.entrySet()) {
            if (p.getValue().size() != a.size() || !extension(p.getKey()).equals(extension(name))) continue;
            try {
                if (Files.mismatch(source, folder.resolve(p.getKey())) == -1) return p.getKey();
            } catch (IOException e) {
                LOG.debug("Could not compare {} with {}", source, p.getKey(), e);
            }
        }
        return null;
    }

    private void copy(Path source, Path temp, long size) throws ImportException {
        try {
            long free = Files.getFileStore(temp.getParent()).getUsableSpace();
            if (free > 0 && free < size) { // some network drives always say 0
                throw new ImportException("There is not enough free disk space for this file.");
            }
        } catch (IOException e) {
            LOG.debug("Could not check the free space", e);
        }
        InputStream in;
        try {
            in = Files.newInputStream(source);
        } catch (IOException e) {
            throw new ImportException("This file could not be opened.");
        }
        try (in) {
            OutputStream out;
            try {
                out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (IOException e) {
                LOG.warn("Could not write to {}", temp.getParent(), e);
                throw new ImportException("The " + kind.plural() + " folder cannot be written to.");
            }
            try (out) {
                byte[] buffer = new byte[1 << 16];
                long total = 0;
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    total += n;
                    if (total > size) break;
                    out.write(buffer, 0, n);
                }
                if (total != size) throw new ImportException(STILL_COPYING);
            }
        } catch (IOException e) {
            LOG.warn("Could not copy {}", source, e);
            throw new ImportException("This file could not be copied into the " + kind.plural() + " folder.");
        }
    }

    /** Gives the finished copy its real name in one step, never replacing a file. Returns the name it got. */
    private String place(Path temp, String name) throws IOException {
        String stem = Song.stem(name);
        String dotExtension = name.substring(stem.length());
        for (int i = 1; ; i++) {
            String candidate = i == 1 ? name : stem + " (" + i + ")" + dotExtension;
            Path target = folder.resolve(candidate);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                moveNew(temp, target);
                return candidate;
            } catch (FileAlreadyExistsException e) {
                // Someone else took the name just now.
            }
        }
    }

    private static void moveNew(Path temp, Path target) throws IOException {
        // Outside Windows a rename can replace a file that appeared since the check; a hard link cannot.
        if (File.separatorChar == '/') {
            try {
                Files.createLink(target, temp);
                return; // the caller removes the temporary name
            } catch (FileAlreadyExistsException e) {
                throw e;
            } catch (IOException | UnsupportedOperationException e) {
                LOG.debug("No hard links here", e);
            }
        }
        Files.move(temp, target); // same folder, so one atomic rename; fails if the target exists
    }

    static boolean supported(String name, Set<String> extensions) {
        return name.lastIndexOf('.') >= 1 && extensions.contains(extension(name));
    }

    private static String extension(String name) {
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    /** A visible file name that Windows, macOS and Linux all accept. Keeps the extension. */
    static String cleanName(String name, String fallback) {
        int dot = name.lastIndexOf('.');
        String dotExtension = name.substring(dot);
        StringBuilder b = new StringBuilder();
        name.substring(0, dot).codePoints().forEach(c -> {
            boolean bad = c < 32 || c >= 127 && c < 160 || c >= 0xD800 && c < 0xE000 || "<>:\"/\\|?*".indexOf(c) >= 0;
            b.appendCodePoint(bad ? '_' : c);
        });
        String stem = b.toString().strip().replaceFirst("^[.\\s]+", "");
        while (stem.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
        }
        stem = stem.replaceFirst("[.\\s]+$", "");
        if (stem.isEmpty()) stem = fallback;
        if (RESERVED.matcher(stem).matches()) stem = "_" + stem;
        return stem + dotExtension;
    }
}
