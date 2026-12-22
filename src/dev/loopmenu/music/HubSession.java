package dev.loopmenu.music;

import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the hub's screens share while the studio is open: the connection, running downloads and the upload. Render
 * thread only; answers are handed over to it, and dropped once the studio has been left.
 */
final class HubSession {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");

    /** A picture that did not arrive is asked for again after this many nanoseconds. */
    static final long RETRY_PICTURES = 20_000_000_000L;

    /** A download or upload. The progress may be written by any thread. */
    static final class Transfer {
        volatile double progress;
        boolean running = true;
        String error;

        int percent() { return (int) (Math.clamp(progress, 0, 1) * 100); }
    }

    private final StudioScreen studio;
    private final Minecraft minecraft = Minecraft.getInstance();
    private final URI address = MenuMusicClient.settings().hubAddress();
    private final Map<String, Transfer> downloads = new HashMap<>();
    private Transfer upload;
    /** The hub's rules as of now, or null if it was not asked in this visit. */
    private String terms;
    private boolean askingTerms;
    private volatile HubClient client;
    /** Goes up when the studio is left; answers to older questions are dropped. */
    private volatile int visit;

    HubSession(StudioScreen studio) {
        this.studio = studio;
    }

    /** False if no hub is set up yet. */
    boolean open() {
        return address != null;
    }

    private HubClient client() {
        if (client == null) client = new HubClient(address);
        return client;
    }

    /** Runs one of the two on the render thread, always later and never when the studio has been left by then. */
    <T> void ask(Function<HubClient, CompletableFuture<T>> question, Consumer<T> answer, Consumer<String> failed) {
        int asked = visit;
        start(question).whenComplete((value, error) -> minecraft.schedule(() -> {
            if (asked != visit) return;
            if (error == null) answer.accept(value);
            else failed.accept(explain(error));
        }));
    }

    private <T> CompletableFuture<T> start(Function<HubClient, CompletableFuture<T>> question) {
        try {
            return question.apply(client());
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private String explain(Throwable e) {
        if (HubException.of(e).code.equals("terms_changed")) terms = null;
        return message(e);
    }

    private static String message(Throwable e) {
        HubException h = HubException.of(e);
        LOG.info("The hub could not do something: {}", h.getMessage(), h.getCause());
        String said = clean(h.getMessage(), 200);
        return said.isEmpty() ? StudioTab.text("hub.failed").getString() : said;
    }

    /** Text from the hub is somebody else's: one line, no formatting codes, not endless. */
    static String clean(String text, int max) {
        return HubModels.clean(text, max);
    }

    static String title(HubItem item) {
        String s = clean(item.title(), 60);
        return s.isEmpty() ? "?" : s;
    }

    static Component type(HubItem item) {
        return StudioTab.text("hub.type." + (item.type().equals("wallpaper") || item.type().equals("song") ? item.type() : "preset"));
    }

    static String size(long bytes) {
        return bytes < 1_000_000 ? Math.max(1, Math.round(bytes / 1000.0)) + " KB" : String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
    }

    // ---- leaving ----

    /** Goes up each time the studio is left. */
    int visit() {
        return visit;
    }

    String host() {
        return address == null ? "" : HubModels.origin(address);
    }

    /** Called when one of our screens goes away: ends the visit unless the next screen leads back to the studio. */
    void check() {
        minecraft.schedule(() -> {
            if (!inStudio()) end();
        });
    }

    private boolean inStudio() {
        Screen s = minecraft.gui.screen();
        while (s != studio && s instanceof OurScreen o) s = o.under();
        return s == studio;
    }

    private void end() {
        visit++;
        downloads.clear();
        upload = null;
        terms = null;
        askingTerms = false;
        if (client != null) client.close();
        client = null;
    }

    // ---- pictures ----

    /** The picture of an item for {@link Thumbnails}, or null if it has none. */
    static Wallpaper picture(HubItem item) {
        return item.thumb() == null ? null : new Wallpaper("hub:" + item.id(), title(item), null, 0, 0, 1, 0);
    }

    /** For {@link Thumbnails}, whose loader runs on its own thread. */
    int[] loadPicture(HubItem item, int width, int height) throws java.io.IOException {
        HubClient c = client;
        if (c == null) throw new java.io.IOException("The hub was left.");
        try {
            return c.thumbnail(item, width, height).get(40, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException("Interrupted.", e);
        } catch (Exception e) {
            throw new java.io.IOException(HubException.of(e).getMessage(), e);
        }
    }

    // ---- downloading ----

    /** Null if it was not asked for, or is done. */
    Transfer download(HubItem item) {
        return downloads.get(item.id());
    }

    void startDownload(HubItem item) {
        Transfer old = downloads.get(item.id());
        if (old != null && old.running) return;
        Transfer t = new Transfer();
        downloads.put(item.id(), t);
        int asked = visit;
        // The client puts the files in the player's folders before it answers, so that is remembered in any case.
        start(c -> c.download(item, p -> t.progress = p)).whenComplete((got, error) -> minecraft.schedule(() -> {
            if (error == null) keep(got);
            if (asked != visit) return;
            t.running = false;
            if (error == null) {
                downloads.remove(item.id());
                studio.sayGood(StudioTab.text("hub.downloaded", title(item)));
            } else {
                t.error = message(error);
            }
        }));
    }

    private void keep(Downloaded got) {
        var user = minecraft.getUser();
        boolean own = user != null && user.getProfileId().equals(got.item().authorUuid());
        MenuMusicClient.hubStore().put(got.item().id(), new HubStore.Entry(got.wallpaper() == null ? "" : got.wallpaper().id(),
            got.song() == null ? "" : got.song().id(), got.preset() == null ? "" : got.preset().id(), own));
    }

    /** The song this preset waits for, or null. */
    static SongHint wanted(Preset p) {
        return p == null || !p.song().equals(Song.BUILTIN_ID) ? null : SongHints.game().get(p.id());
    }

    /** Gives downloaded presets the songs the player has added since. Cheap when nothing changed. */
    static void linkSongs() {
        MusicSettings s = MenuMusicClient.settings();
        for (Preset p : SongHints.game().link(MenuMusicClient.library(), MenuMusicClient.presets())) {
            boolean active = p.id().equals(s.preset()) && s.song().equals(Song.BUILTIN_ID) && s.wallpaper().equals(p.wallpaper())
                && s.speed() == p.speed() && s.fit() == p.fit();
            if (active) MenuMusicClient.apply(p);
        }
    }

    /** Shows and plays something that was downloaded. */
    void use(HubItem item) {
        HubStore.Entry e = MenuMusicClient.hubStore().have(item);
        if (e == null) return;
        Preset p = MenuMusicClient.presets().find(e.preset());
        if (p != null) MenuMusicClient.apply(p);
        else if (item.type().equals("song")) MenuMusicClient.settings().setSong(e.song());
        else MenuMusicClient.settings().setWallpaper(e.wallpaper());
        MenuMusicClient.save();
        studio.clearMessage();
    }

    static boolean inUse(HubItem item) {
        HubStore.Entry e = MenuMusicClient.hubStore().have(item);
        if (e == null) return false;
        MusicSettings s = MenuMusicClient.settings();
        return switch (item.type()) {
            case "wallpaper" -> s.wallpaper().equals(e.wallpaper());
            case "song" -> s.song().equals(e.song());
            default -> MenuMusicClient.activePreset() != null && MenuMusicClient.activePreset().id().equals(e.preset());
        };
    }

    // ---- uploading ----

    /** The upload running now, or null. */
    Transfer upload() {
        return upload;
    }

    Transfer startUpload(HubUpload what) {
        Transfer t = new Transfer();
        upload = t;
        this.<HubItem>ask(c -> c.info().thenCompose(info -> info.uploadsOpen() ? c.upload(what, p -> t.progress = p)
            : CompletableFuture.failedFuture(new HubException(StudioTab.text("hub.share.closed").getString()))), item -> {
            t.running = false;
            upload = null;
            studio.sayGood(StudioTab.text("hub.share.sent.short", what.title()));
        }, error -> {
            t.running = false;
            t.error = error;
            upload = null;
            studio.say(StudioTab.red(StudioTab.text("hub.share.failed", what.title(), error)), 0);
        });
        return t;
    }

    void open(Screen screen) {
        minecraft.gui.setScreen(screen);
    }

    /**
     * Sharing and the list of own uploads prove who the player is, so the first time says what that sends, as does the
     * first time after the hub's rules have changed. {@code failed}: gets a sentence if the hub cannot be asked for them.
     */
    void afterIntro(Screen from, Runnable then, Consumer<String> failed) {
        if (terms != null) {
            if (terms.equals(MenuMusicClient.hubStore().acceptedTerms())) then.run();
            else open(new HubIntroScreen(this, from, terms, then));
            return;
        }
        if (askingTerms) return;
        askingTerms = true;
        ask(HubClient::info, info -> {
            askingTerms = false;
            terms = info.termsVersion();
            // The player may have gone somewhere else in the meantime.
            if (minecraft.gui.screen() == from) afterIntro(from, then, failed);
        }, error -> {
            askingTerms = false;
            failed.accept(error);
        });
    }

    boolean askingTerms() {
        return askingTerms;
    }

    /** "by" and the name, which the hub may not know. */
    static String author(HubItem item) {
        String s = clean(item.author(), 40);
        return StudioTab.text("hub.by", s.isEmpty() ? StudioTab.text("hub.unknown") : s).getString();
    }
}
