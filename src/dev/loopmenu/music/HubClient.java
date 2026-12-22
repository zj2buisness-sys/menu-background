package dev.loopmenu.music;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleConsumer;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Talks to the hub, and to nothing else. Does nothing until a method is called. Methods return at once and may be called
 * from the render thread; futures complete, and progress is told, on other threads. A failed future carries a
 * {@link HubException}; {@link HubException#of} unwraps it. Cancelling a returned future (not one made from it with
 * thenApply and the like) stops the work.
 */
final class HubClient {
    static final int THUMB_WIDTH = 320;
    static final int THUMB_HEIGHT = 180;
    static final int MAX_JSON = 1 << 20;
    static final int MAX_THUMB = 512 << 10;
    private static final long MAX_CACHED_PIXELS = 4 << 20; // 16 MB
    private static final Duration QUICK = Duration.ofSeconds(30);
    private static final Duration LONG = Duration.ofMinutes(30);
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "[::1]");

    /** Work whose thread is interrupted when it is cancelled. */
    private static final class Job<T> extends CompletableFuture<T> {}

    private interface Work<T> {
        T run() throws IOException, InterruptedException;
    }

    /** Takes a successful answer's bytes, in order, never two calls at once. */
    private interface Sink {
        void accept(ByteBuffer bytes) throws IOException;
    }

    private record Answer(int status, byte[] error) {}

    private final URI base;
    private final HubAuth auth;
    private final HubDownloads.Folders folders;
    private final Duration stall;
    private final ExecutorService quick = pool("loopmenumusic-hub", 6);
    /** Files have threads of their own, so that a long download does not hold up the gallery. */
    private final ExecutorService files = pool("loopmenumusic-hub-files", 2);
    private final ExecutorService network = Executors.newCachedThreadPool(threads("loopmenumusic-hub-net"));
    /** Made by the first request, on its worker thread, because that takes a while. Guarded by {@code httpLock}. */
    private HttpClient http;
    private final Object httpLock = new Object();
    /** Least recently used first. Guarded by itself. */
    private final LinkedHashMap<String, int[]> thumbs = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, Job<int[]>> thumbsComing = new HashMap<>(); // guarded by thumbs
    private long cachedPixels; // guarded by thumbs
    private volatile boolean closed;

    /** For the running game. Throws an IllegalArgumentException, with a sentence for the player, if this cannot be a hub. */
    HubClient(URI base) {
        this(base, new HubAuth.GamePlayer(), HubDownloads.Folders.ofGame(), Duration.ofSeconds(45));
    }

    HubClient(URI base, HubAuth.Player player, HubDownloads.Folders folders, Duration stall) {
        this.base = checked(base);
        this.folders = folders;
        this.stall = stall;
        auth = new HubAuth(this.base, player);
    }

    private static URI checked(URI u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
        String path = u.getRawPath() == null ? "" : u.getRawPath();
        if (host.isEmpty() || !path.isEmpty() && !path.equals("/") || u.getRawQuery() != null || u.getRawFragment() != null
            || u.getRawUserInfo() != null) {
            throw new IllegalArgumentException("The hub's address should look like https://example.com.");
        }
        if (!scheme.equals("https") && !(scheme.equals("http") && LOCAL.contains(host))) {
            throw new IllegalArgumentException("The hub's address has to start with https://.");
        }
        return URI.create(HubModels.origin(u));
    }

    CompletableFuture<HubInfo> info() { return start(quick, () -> HubModels.info(get("/api/info", false))); }

    /** {@code type}: wallpaper, song, preset or "" for all; {@code sort}: new or popular; pages count from 1. */
    CompletableFuture<HubPage> list(String type, String q, String sort, int page) {
        String path = "/api/items?sort=" + ("popular".equals(sort) ? "popular" : "new") + "&page=" + Math.max(1, page)
            + (type != null && Set.of(HubItem.WALLPAPER, HubItem.SONG, HubItem.PRESET).contains(type) ? "&type=" + type : "")
            + "&q=" + URLEncoder.encode(HubModels.clean(q, HubModels.MAX_TITLE), StandardCharsets.UTF_8);
        return start(quick, () -> HubModels.page(get(path, false), base));
    }

    /** The player's own items, whatever their state. Signs in. */
    CompletableFuture<List<HubItem>> mine() { return start(quick, () -> HubModels.items(get("/api/mine", true), base, true)); }

    /** Signs in. The item it gives waits for approval. {@code progress} (or null) goes from 0 to 1. */
    CompletableFuture<HubItem> upload(HubUpload u, DoubleConsumer progress) { return start(files, () -> send(u, progress(progress))); }

    /** Only the player's own. Signs in. */
    CompletableFuture<Void> delete(String id) {
        return start(quick, () -> {
            call("DELETE", "/api/items/" + HubModels.id(id), null, true);
            return null;
        });
    }

    /** {@code reason}: copyright, inappropriate, broken or other. */
    CompletableFuture<Void> report(String id, String reason, String details) {
        return start(quick, () -> {
            JsonObject body = new JsonObject();
            body.addProperty("reason", HubModels.clean(reason, 40));
            body.addProperty("details", HubModels.clean(details, 500));
            call("POST", "/api/items/" + HubModels.id(id) + "/report", body, false);
            return null;
        });
    }

    /** The item's picture as opaque ARGB, w x h, cut to that shape. Shared: do not change the array. */
    CompletableFuture<int[]> thumbnail(HubItem i, int w, int h) {
        if (w < 1 || h < 1 || w > 1024 || h > 1024) throw new IllegalArgumentException("size");
        if (i.thumb() == null) return CompletableFuture.failedFuture(new HubException("This has no picture.", "no_thumb", 0, null));
        String key = w + "x" + h + " " + i.thumb();
        synchronized (thumbs) {
            int[] have = thumbs.get(key);
            if (have != null) return CompletableFuture.completedFuture(have);
            Job<int[]> coming = thumbsComing.get(key);
            if (coming != null && !coming.isDone()) return coming;
            Job<int[]> job = start(quick, () -> {
                int[] pixels = loadThumb(i, w, h);
                synchronized (thumbs) {
                    if (closed) return pixels;
                    int[] old = thumbs.put(key, pixels);
                    cachedPixels += pixels.length - (old == null ? 0 : old.length);
                    for (var it = thumbs.values().iterator(); cachedPixels > MAX_CACHED_PIXELS && thumbs.size() > 1; ) {
                        cachedPixels -= it.next().length;
                        it.remove();
                    }
                }
                return pixels;
            });
            thumbsComing.put(key, job);
            job.whenComplete((p, e) -> {
                synchronized (thumbs) {
                    thumbsComing.remove(key, job);
                }
            });
            return job;
        }
    }

    /** Puts the item's files in the player's folders. {@code progress} (or null) goes from 0 to 1. */
    CompletableFuture<Downloaded> download(HubItem i, DoubleConsumer progress) {
        if (i.size() == 0) return CompletableFuture.failedFuture(new HubException("This is not on the hub any more."));
        return start(files, () -> {
            DoubleConsumer told = progress(progress);
            long total = Math.max(1, i.size());
            AtomicLong got = new AtomicLong();
            Downloaded d = HubDownloads.download(i, folders, (url, size, sha, to) ->
                fetch(url, size, sha, to, n -> told.accept(0.98 * got.addAndGet(n) / total)));
            told.accept(1);
            // Only a count; it does not matter if it gets lost.
            start(quick, () -> call("POST", "/api/items/" + HubModels.id(i.id()) + "/downloaded", null, false));
            return d;
        });
    }

    boolean signedIn() { return auth.signedIn(); }

    /** The name as the hub knows it; "" while not signed in. */
    String playerName() { return auth.playerName(); }

    /** Stops everything that is running and forgets the sign-in. */
    void close() {
        closed = true;
        auth.forget();
        quick.shutdownNow();
        files.shutdownNow();
        // The first request may be making the connection right now, so do not wait for the lock here.
        try {
            network.execute(() -> {
                synchronized (httpLock) {
                    if (http != null) http.shutdownNow();
                }
            });
        } catch (RejectedExecutionException e) {
            // closed before
        }
        network.shutdown();
        synchronized (thumbs) {
            thumbs.clear();
            cachedPixels = 0;
        }
    }

    // ---- everything below runs on the worker threads ----

    private HttpClient http() throws InterruptedException {
        synchronized (httpLock) {
            if (closed) throw new InterruptedException();
            if (http == null) {
                http = HttpClient.newBuilder().executor(network).connectTimeout(Duration.ofSeconds(15))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    // Local test servers trip over the offer to switch to HTTP/2.
                    .version(base.getScheme().equals("https") ? HttpClient.Version.HTTP_2 : HttpClient.Version.HTTP_1_1).build();
            }
            return http;
        }
    }

    private static ThreadFactory threads(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private static ExecutorService pool(String name, int size) {
        ThreadPoolExecutor p = new ThreadPoolExecutor(size, size, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threads(name));
        p.allowCoreThreadTimeOut(true);
        return p;
    }

    private <T> Job<T> start(ExecutorService pool, Work<T> work) {
        Job<T> job = new Job<>();
        Future<?> running;
        try {
            running = pool.submit(() -> {
                if (job.isDone()) return;
                try {
                    job.complete(work.run());
                } catch (InterruptedException e) {
                    job.cancel(false);
                } catch (Throwable e) {
                    if (closed) {
                        job.cancel(false);
                        return;
                    }
                    if (!(e instanceof HubException)) LOG.warn("The hub request failed", e);
                    else LOG.debug("The hub request failed", e);
                    job.completeExceptionally(HubException.of(e));
                }
            });
        } catch (RejectedExecutionException e) {
            job.cancel(false);
            return job;
        }
        job.whenComplete((v, e) -> {
            if (job.isCancelled()) running.cancel(true);
        });
        return job;
    }

    /** Never goes back, and an error in the screen's code does not end the transfer. */
    private static DoubleConsumer progress(DoubleConsumer to) {
        double[] last = {-1};
        return v -> {
            synchronized (last) {
                double n = Math.clamp(v, 0, 1);
                if (to == null || n <= last[0]) return;
                last[0] = n;
                try {
                    to.accept(n);
                } catch (RuntimeException e) {
                    LOG.debug("Progress callback failed", e);
                }
            }
        };
    }

    private int[] loadThumb(HubItem i, int w, int h) throws IOException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try {
                // Only the player may see an item of theirs that is not approved.
                withToken(!i.status().isEmpty() && !i.status().equals("approved"), token -> {
                    bytes.reset();
                    HttpRequest.Builder r = request(i.thumb());
                    if (token != null) r.header("Authorization", "Bearer " + token);
                    return exchange(r.GET(), MAX_THUMB, b -> append(bytes, b), new AtomicLong(), QUICK);
                });
            } catch (HubException e) {
                again(e, attempt);
                continue;
            }
            try {
                return HubDownloads.picture(bytes.toByteArray(), w, h);
            } catch (IOException | RuntimeException | StackOverflowError | OutOfMemoryError e) {
                throw new HubException("This picture cannot be shown.", e);
            }
        }
    }

    /** Waits before the next try, or throws if trying again makes no sense. Only for requests that change nothing. */
    private static void again(HubException e, int attempt) throws HubException, InterruptedException {
        boolean may = e.code.equals("network")
            // With a code it is the hub itself that says no, for example until tomorrow.
            || e.code.isEmpty() && (e.status == 502 || e.status == 503 || e.status == 504);
        if (!may || attempt >= 3) throw e;
        Thread.sleep(attempt * 600L);
    }

    private JsonObject get(String path, boolean signIn) throws HubException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return HubModels.object(call("GET", path, null, signIn));
            } catch (HubException e) {
                again(e, attempt);
            }
        }
    }

    /** Sends a small request and gives the body of a successful answer. */
    private byte[] call(String method, String path, JsonObject body, boolean signIn) throws HubException, InterruptedException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        withToken(signIn, token -> {
            bytes.reset();
            HttpRequest.Builder r = request(base.resolve(path));
            if (token != null) r.header("Authorization", "Bearer " + token);
            if (!method.equals("GET")) r.header("Content-Type", "application/json");
            r.method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body.toString()));
            return exchange(r, MAX_JSON, b -> append(bytes, b), new AtomicLong(), QUICK);
        });
        return bytes.toByteArray();
    }

    private JsonObject post(String path, JsonObject body, boolean signIn) throws HubException, InterruptedException {
        return HubModels.object(call("POST", path, body, signIn));
    }

    private interface Attempt {
        Answer run(String token) throws HubException, InterruptedException;
    }

    /** Signs in anew, once, if the hub no longer takes the token. It has then not done anything yet. */
    private void withToken(boolean signIn, Attempt attempt) throws HubException, InterruptedException {
        for (boolean first = true; ; first = false) {
            String token = signIn ? auth.token((path, body) -> post(path, body, false)) : null;
            Answer a = attempt.run(token);
            if (token != null && a.status == 401) {
                auth.refused(token);
                if (first) continue;
            }
            succeed(a);
            return;
        }
    }

    private HttpRequest.Builder request(URI url) throws HubException {
        if (!HubModels.sameOrigin(url, base)) throw HubModels.bad(null);
        return HttpRequest.newBuilder(url).header("User-Agent", "LoopMenuStudio");
    }

    private static void append(ByteArrayOutputStream to, ByteBuffer bytes) {
        byte[] b = new byte[bytes.remaining()];
        bytes.get(b);
        to.write(b, 0, b.length);
    }

    private static void succeed(Answer a) throws HubException {
        if (a.status >= 200 && a.status < 300) return;
        String sentence = "";
        String code = "";
        try {
            JsonObject o = HubModels.object(a.error);
            sentence = HubModels.clean(HubModels.text(o, "error"), 200);
            code = HubModels.clean(HubModels.text(o, "code"), 40);
        } catch (HubException e) {
            // Not from the hub's own code; the status has to do.
        }
        if (sentence.isEmpty()) {
            sentence = a.status >= 300 && a.status < 400 ? "The hub tried to send you to another address, so this was stopped."
                : switch (a.status) {
                    case 401, 403 -> "The hub does not allow this.";
                    case 404, 410 -> "This is not on the hub any more.";
                    case 413 -> "This is too large for the hub.";
                    case 429 -> "The hub is busy. Wait a minute and try again.";
                    default -> a.status >= 500 ? "The hub has a problem right now. Try again later." : "The hub did not accept this.";
                };
        }
        if (code.equals("network") || code.equals("cancelled")) code = ""; // these two are ours
        throw new HubException(sentence, code, a.status, null);
    }

    /**
     * Sends one request and waits for the end of the answer. {@code active}: the time of the last sign of life, which a
     * body being sent may move too. Stops if there is none for a while.
     */
    private Answer exchange(HttpRequest.Builder request, long max, Sink sink, AtomicLong active, Duration limit)
        throws HubException, InterruptedException {
        long start = System.nanoTime();
        active.set(start);
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        HttpRequest r = request.timeout(limit).build();
        CompletableFuture<HttpResponse<Void>> sent = http().sendAsync(r, head -> {
            boolean good = head.statusCode() >= 200 && head.statusCode() < 300;
            return good ? new Body(max, sink, active) : new Body(64 << 10, b -> append(error, b), active);
        });
        try {
            while (true) {
                try {
                    return new Answer(sent.get(200, TimeUnit.MILLISECONDS).statusCode(), error.toByteArray());
                } catch (TimeoutException e) {
                    long now = System.nanoTime();
                    if (now - active.get() > stall.toNanos() || now - start > limit.toNanos()) throw slow(e);
                }
            }
        } catch (ExecutionException e) {
            for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
                if (t instanceof HubException h) throw h;
                if (t instanceof HttpTimeoutException && !(t instanceof java.net.http.HttpConnectTimeoutException)) throw slow(t);
                if (t instanceof SSLException) throw new HubException("The connection to the hub is not safe, so it was stopped.", t);
            }
            if (closed) throw new InterruptedException();
            throw new HubException("The hub could not be reached. Check your internet connection and try again.", "network", 0, e.getCause());
        } finally {
            if (!sent.isDone()) sent.cancel(true);
        }
    }

    private static HubException slow(Throwable cause) {
        return new HubException("The hub took too long to answer. Try again later.", "network", 0, cause);
    }

    private static final class Body implements BodySubscriber<Void> {
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private final Sink sink;
        private final AtomicLong active;
        private long left;
        private Flow.Subscription subscription;

        Body(long max, Sink sink, AtomicLong active) {
            left = max;
            this.sink = sink;
            this.active = active;
        }

        @Override
        public CompletionStage<Void> getBody() { return done; }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (done.isDone()) return;
            try {
                for (ByteBuffer b : buffers) {
                    if (b.hasRemaining()) active.set(System.nanoTime());
                    left -= b.remaining();
                    if (left < 0) throw new HubException("The hub sent more than it should, so this was stopped.");
                    sink.accept(b);
                }
                subscription.request(1);
            } catch (IOException | RuntimeException e) {
                done.completeExceptionally(e instanceof HubException ? e : new HubException("This download could not be saved. Is the disk full?", e));
                subscription.cancel();
            }
        }

        @Override
        public void onError(Throwable t) { done.completeExceptionally(t); }

        @Override
        public void onComplete() { done.complete(null); }
    }

    private void fetch(URI url, long size, String sha256, Path to, java.util.function.LongConsumer got) throws HubException, InterruptedException {
        for (int attempt = 1; ; attempt++) {
            MessageDigest hash = HubDownloads.sha256();
            long[] total = {0};
            try (FileChannel out = FileChannel.open(to, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                succeed(exchange(request(url).GET(), size, b -> {
                    int n = b.remaining();
                    hash.update(b.duplicate());
                    while (b.hasRemaining()) out.write(b);
                    total[0] += n;
                    got.accept(n);
                }, new AtomicLong(), LONG));
            } catch (HubException e) {
                got.accept(-total[0]);
                again(e, attempt);
                continue;
            } catch (IOException e) {
                throw new HubException("This download could not be saved. Is the disk full?", e);
            }
            if (total[0] != size || !HexFormat.of().formatHex(hash.digest()).equals(sha256)) {
                throw new HubException("This download is damaged or was changed, so it was thrown away.");
            }
            return;
        }
    }

    // ---- uploads ----

    private record Part(String role, Path file, long size, String sha256, String ext) {}

    private HubItem send(HubUpload u, DoubleConsumer progress) throws IOException, InterruptedException {
        String title = HubModels.clean(u.title(), HubModels.MAX_TITLE);
        if (title.isEmpty()) throw new HubException("Give it a title first.");
        if (!u.ownWork()) throw new HubException("You can only share what you made yourself or have permission to share.");
        boolean preset = u.type().equals(HubItem.PRESET);
        boolean picture = u.wallpaper() != null && !u.wallpaper().id().equals(Wallpaper.NONE_ID);
        if (!(preset ? picture || u.song() != null : u.type().equals(HubItem.WALLPAPER) ? picture : u.song() != null)) {
            throw new HubException(preset ? "This preset has nothing to share: it needs a wallpaper or a song of your own." : "There is nothing to share.");
        }
        if (!u.type().equals(HubItem.SONG) && picture && u.wallpaper().file() == null && !preset || u.song() != null && u.song().file() == null) {
            throw new HubException("This comes with the mod, so everyone has it already.");
        }
        Path temp = HubDownloads.tempFolder();
        try {
            List<Part> parts = new ArrayList<>();
            JsonObject meta = new JsonObject();
            if (picture && !u.type().equals(HubItem.SONG)) {
                Wallpaper w = u.wallpaper();
                Path file = cleaned(w.file() != null ? w.file() : builtIn(w, temp), temp, "picture", Set.of("gif", "png", "jpg"));
                parts.add(part("wallpaper", file, HubModels.MAX_WALLPAPER, Set.of("gif", "png", "jpg")));
                WallpaperSources.Info size = WallpaperSources.probe(file);
                meta.addProperty("width", size.width());
                meta.addProperty("height", size.height());
                Path thumb = temp.resolve("thumb.png");
                Files.write(thumb, HubDownloads.png(WallpaperSources.thumbnail(w, THUMB_WIDTH, THUMB_HEIGHT), THUMB_WIDTH, THUMB_HEIGHT));
                parts.add(part("thumb", thumb, MAX_THUMB, Set.of("png")));
            }
            if (u.song() != null && !u.type().equals(HubItem.WALLPAPER)) {
                Song s = u.song();
                parts.add(part("song", cleaned(s.file(), temp, "song", Set.of("mp3", "ogg")), HubModels.MAX_SONG, Set.of("mp3", "ogg")));
                addSong(meta, SongHint.of(s));
            }
            if (preset) {
                meta.addProperty("speed", MusicSettings.cleanSpeed(u.speed()));
                meta.addProperty("fit", (u.fit() == null ? Fit.FILL : u.fit()).name());
                if (u.song() == null && u.songHint() != null && u.songHint().seconds() >= 0.1) {
                    JsonObject hint = new JsonObject();
                    addSong(hint, u.songHint());
                    meta.add("songHint", hint);
                }
            }
            progress.accept(0.05);
            return send(u, title, parts, meta, progress);
        } finally {
            HubDownloads.remove(temp);
        }
    }

    private static void addSong(JsonObject to, SongHint s) {
        to.addProperty("title", HubModels.clean(s.title(), 100));
        to.addProperty("artist", HubModels.clean(s.artist(), 100));
        to.addProperty("seconds", Math.round(s.seconds() * 100) / 100.0);
    }

    private static Path builtIn(Wallpaper w, Path temp) throws IOException {
        try (InputStream in = BuiltInArt.open(w.id().substring(Wallpaper.BUILTIN_PREFIX.length()))) {
            if (in == null) throw new HubException("This wallpaper is missing from the mod.");
            Path file = temp.resolve("wallpaper.gif");
            Files.copy(in, file);
            return file;
        }
    }

    /** The copy that is sent instead of the player's file, without personal details. */
    private static Path cleaned(Path file, Path temp, String what, Set<String> kinds) throws HubException, InterruptedException {
        try {
            long size = Files.size(file);
            if (size > HubCleaner.MAX_BYTES) throw new HubException("This " + what + " is too large for the hub.");
            String ext = HubDownloads.sniff(file);
            if (ext == null || !kinds.contains(ext)) throw new HubException("The hub does not take this kind of " + what + ".");
            Path copy = temp.resolve("clean-" + what + "." + ext);
            HubCleaner.clean(file, copy, ext);
            if (Thread.interrupted()) throw new InterruptedException();
            if (Files.size(file) != size) throw new HubException("This " + what + " is still being copied. Try again when it is finished.");
            return copy;
        } catch (HubException e) {
            throw e;
        } catch (IOException e) {
            throw new HubException("This " + what + " could not be opened.", e);
        }
    }

    private static Part part(String role, Path file, long max, Set<String> kinds) throws IOException, InterruptedException {
        String what = role.equals("song") ? "song" : "picture";
        try {
            long size = Files.size(file);
            if (size > max) throw new HubException("This " + what + " is larger than " + (max >> 20) + " MB, the most the hub takes.");
            String ext = HubDownloads.sniff(file);
            if (ext == null || !kinds.contains(ext)) throw new HubException("The hub does not take this kind of " + what + ".");
            MessageDigest hash = HubDownloads.sha256();
            long total = 0;
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    if (Thread.interrupted()) throw new InterruptedException();
                    hash.update(buffer, 0, n);
                    total += n;
                }
            }
            if (total != size || size == 0) throw new HubException("This " + what + " is still being copied. Try again when it is finished.");
            return new Part(role, file, size, HexFormat.of().formatHex(hash.digest()), ext);
        } catch (HubException e) {
            throw e;
        } catch (IOException e) {
            throw new HubException("This " + what + " could not be opened.", e);
        }
    }

    private HubItem send(HubUpload u, String title, List<Part> parts, JsonObject meta, DoubleConsumer progress)
        throws HubException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("type", u.type());
        body.addProperty("title", title);
        body.addProperty("termsVersion", u.termsVersion());
        body.addProperty("ownWork", true);
        JsonArray list = new JsonArray();
        long total = 0;
        for (Part p : parts) {
            JsonObject f = new JsonObject();
            f.addProperty("role", p.role);
            f.addProperty("size", p.size);
            f.addProperty("sha256", p.sha256);
            f.addProperty("ext", p.ext);
            list.add(f);
            total += p.size;
        }
        body.add("files", list);
        body.add("meta", meta);
        String id = HubModels.id(HubModels.text(post("/api/uploads", body, true), "id"));
        boolean finished = false;
        try {
            long before = 0;
            for (Part p : parts) {
                put(id, p, before, total, progress);
                before += p.size;
            }
            JsonObject answer = post("/api/uploads/" + id + "/finish", new JsonObject(), true);
            finished = true;
            progress.accept(1);
            String status = HubModels.clean(HubModels.text(answer, "status"), 20).toLowerCase(Locale.ROOT);
            return new HubItem(id, u.type(), title, playerName(), null, Instant.now(), 0, status.isEmpty() ? "pending" : status, "",
                null, null, null, null);
        } finally {
            // Half an upload counts against the player's limit until the hub clears it away.
            if (!finished && !closed) start(quick, () -> call("DELETE", "/api/items/" + id, null, true));
        }
    }

    private void put(String id, Part p, long before, long total, DoubleConsumer progress) throws HubException, InterruptedException {
        withToken(true, token -> {
            AtomicLong active = new AtomicLong();
            long[] sent = {0};
            BodyPublisher file;
            try {
                file = BodyPublishers.ofFile(p.file);
            } catch (IOException e) {
                throw new HubException("This file is gone.", e);
            }
            BodyPublisher counted = BodyPublishers.fromPublisher(to -> file.subscribe(new Counter(to, n -> {
                active.set(System.nanoTime());
                sent[0] += n;
                progress.accept(0.05 + 0.92 * (before + sent[0]) / total);
            })), p.size);
            return exchange(request(base.resolve("/api/uploads/" + id + "/files/" + p.role)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream").PUT(counted), MAX_JSON, b -> {}, active, LONG);
        });
    }

    /** Passes a file on and counts it. */
    private record Counter(Flow.Subscriber<? super ByteBuffer> to, java.util.function.IntConsumer count) implements Flow.Subscriber<ByteBuffer> {
        @Override
        public void onSubscribe(Flow.Subscription s) { to.onSubscribe(s); }

        @Override
        public void onNext(ByteBuffer b) {
            count.accept(b.remaining());
            to.onNext(b);
        }

        @Override
        public void onError(Throwable t) { to.onError(t); }

        @Override
        public void onComplete() { to.onComplete(); }
    }
}
