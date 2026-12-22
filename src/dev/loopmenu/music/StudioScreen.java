package dev.loopmenu.music;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Presets, wallpapers, songs and settings in one screen. The controls sit in a dark panel on the left, and the rest
 * of a wide window shows the wallpaper as it will look. Files dropped on any tab go to the folder they belong in.
 */
final class StudioScreen extends Screen implements OurScreen {
    private enum Page { PRESETS, WALLPAPERS, SONGS, SETTINGS, HUB }

    private static final int STATUS_Y = 27;
    private static final int STATUS_HEIGHT = 14;
    private static final int BODY_Y = 43;
    private static final int FOOTER = 28;
    private static final int RESCAN_TICKS = 40;
    private static final int GOOD_MESSAGE_TICKS = 200;
    private static final int KEY_TAB = 258;
    private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId();

    private static Page lastPage = Page.PRESETS;

    /** One drop, whose images and songs are copied side by side. Render thread only. */
    private static final class Drop {
        final String songBefore = MenuMusicClient.settings().song();
        final String wallpaperBefore = MenuMusicClient.settings().wallpaper();
        final int files;
        final boolean pair;
        int waiting;
        final List<Song> songs = new ArrayList<>();
        final List<Wallpaper> wallpapers = new ArrayList<>();
        final List<MediaLibrary.Problem> problems = new ArrayList<>();

        Drop(int files, boolean pair) {
            this.files = files;
            this.pair = pair;
        }
    }

    private record Offer(String song, String wallpaper) {
        boolean current() {
            MusicSettings s = MenuMusicClient.settings();
            return s.song().equals(song) && s.wallpaper().equals(wallpaper);
        }
    }

    private final Screen parent;
    private final Map<Page, Button> tabButtons = new EnumMap<>(Page.class);
    private final Map<Page, StudioTab> tabs = new EnumMap<>(Page.class);
    private final List<AbstractWidget> tabWidgets = new ArrayList<>();
    private List<Button> footer = List.of();
    private StringWidget status;
    private Button saveOffer;
    private Offer offer;
    private Thumbnails thumbnails;

    private int sinceRescan;
    private int importing;
    private int filesImporting;
    private Component message;
    private int messageTicks;

    StudioScreen(Screen parent) {
        super(StudioTab.text("title"));
        this.parent = parent;
        // The hub is only contacted when the player opens its tab, so the studio never starts there.
        if (lastPage == Page.HUB) lastPage = Page.PRESETS;
    }

    // ---- layout ----

    @Override
    protected void init() {
        tabButtons.clear();
        tabWidgets.clear();
        for (Page p : Page.values()) {
            String key = "tab." + p.name().toLowerCase(java.util.Locale.ROOT);
            Component name = StudioTab.text(key);
            tabButtons.put(p, addRenderableWidget(Button.builder(name, b -> show(p))
                .createNarration(usual -> p == lastPage
                    ? Component.translatable("gui.narrate.tab", name).append(", ").append(StudioTab.text("tab.current"))
                    : Component.translatable("gui.narrate.tab", name))
                .build()));
        }
        status = addRenderableOnly(new StringWidget(Component.empty(), font));
        saveOffer = addRenderableWidget(Button.builder(StudioTab.text("offer"), b -> savePreset(suggestedName())).build());
        if (tabs.isEmpty()) {
            tabs.put(Page.PRESETS, new PresetsTab(this));
            tabs.put(Page.WALLPAPERS, new WallpapersTab(this));
            tabs.put(Page.SONGS, new SongsTab(this));
            tabs.put(Page.SETTINGS, new SettingsTab(this));
            tabs.put(Page.HUB, new HubTab(this));
        }
        buildTab();
    }

    private void show(Page page) {
        if (page == lastPage) return;
        lastPage = page;
        MenuMusicClient.save();
        // The tab buttons stay, so keyboard focus stays on them.
        for (AbstractWidget w : tabWidgets) removeWidget(w);
        tabWidgets.clear();
        buildTab();
    }

    private void buildTab() {
        StudioTab tab = tab();
        tab.build();
        footer = new ArrayList<>(tab.footer());
        footer.add(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).build());
        footer.forEach(this::add);
        repositionElements();
    }

    private StudioTab tab() {
        return tabs.get(lastPage);
    }

    boolean shows(StudioTab tab) {
        return tab == tab();
    }

    /** For the tabs: the widget goes away when another tab is opened. */
    <T extends AbstractWidget> T add(T widget) {
        tabWidgets.add(widget);
        return addRenderableWidget(widget);
    }

    /** The whole width of a small window; in a wide one the rest is left free as a preview. */
    static int panelWidth(int screenWidth) {
        return screenWidth < 400 ? screenWidth : Math.clamp(screenWidth * 3L / 5, 300, 400);
    }

    @Override
    protected void repositionElements() {
        int panel = panelWidth(width);
        tabRow(panel);
        row(footer, panel, height - 25);
        tab().layout(0, BODY_Y, panel, Math.max(40, height - BODY_Y - FOOTER));
        placeStatus();
    }

    /** Longer names get wider buttons, so that all of them fit in a small window. */
    private void tabRow(int panel) {
        int n = tabButtons.size();
        int names = 0;
        for (Button b : tabButtons.values()) names += font.width(b.getMessage());
        int free = panel - 12 - 4 * (n - 1) - names;
        int x = 6;
        int i = 0;
        for (Button b : tabButtons.values()) {
            int w = font.width(b.getMessage()) + Math.floorDiv(free * (i + 1), n) - Math.floorDiv(free * i, n);
            b.setRectangle(Math.max(20, w), 20, x, 4);
            x += w + 4;
            i++;
        }
    }

    private static void row(List<Button> buttons, int panel, int y) {
        int n = buttons.size();
        int room = panel - 12 - 4 * (n - 1);
        int x = 6;
        for (int i = 0; i < n; i++) {
            int w = room * (i + 1) / n - room * i / n;
            buttons.get(i).setRectangle(w, 20, x, y);
            x += w + 4;
        }
    }

    private void placeStatus() {
        int panel = panelWidth(width);
        boolean offering = offer != null;
        saveOffer.visible = offering;
        int button = offering ? font.width(saveOffer.getMessage()) + 12 : 0;
        saveOffer.setRectangle(Math.max(20, button), STATUS_HEIGHT, panel - 6 - button, STATUS_Y);
        int room = panel - 12 - (offering ? button + 4 : 0);
        // Text wider than its room scrolls sideways, as vanilla labels do.
        status.setMaxWidth(room, StringWidget.TextOverflow.SCROLLING);
        status.setPosition(6 + (room - status.getWidth()) / 2, STATUS_Y + 3);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        int panel = panelWidth(width);
        g.fill(0, 0, panel, height, 0xC4101014);
        if (panel < width) g.fill(panel, 0, panel + 1, height, 0xFF505058);
        super.extractRenderState(g, mouseX, mouseY, partial);
        Button open = tabButtons.get(lastPage);
        g.fill(open.getX() + 2, open.getBottom(), open.getRight() - 2, open.getBottom() + 2, 0xFF80FF80);
    }

    // ---- state ----

    @Override
    public void added() {
        super.added();
        rescan();
        if (tabs.get(Page.HUB) instanceof HubTab hub) hub.added();
    }

    @Override
    public void removed() {
        MenuMusicClient.save();
        if (thumbnails != null) thumbnails.close();
        thumbnails = null;
        if (tabs.get(Page.HUB) instanceof HubTab hub) hub.removed();
        super.removed();
    }

    Thumbnails thumbnails() {
        if (thumbnails == null) thumbnails = new Thumbnails();
        return thumbnails;
    }

    @Override
    public void tick() {
        super.tick();
        if (++sinceRescan >= RESCAN_TICKS) rescan();
        HubSession.linkSongs();
        tab().tick();
        if (messageTicks > 0 && --messageTicks == 0) message = null;
        updateStatus();
    }

    void rescan() {
        sinceRescan = 0;
        MenuMusicClient.library().refresh();
        MenuMusicClient.wallpapers().refresh();
        MenuMusicClient.presets().refresh();
    }

    /** With 0 ticks the line stays until something else happens. */
    void say(Component line, int ticks) {
        message = line;
        messageTicks = ticks;
        offer = null;
        updateStatus();
    }

    void sayGood(Component line) {
        say(line.copy().withStyle(ChatFormatting.GREEN), GOOD_MESSAGE_TICKS);
        minecraft.getNarrator().saySystemNow(line);
    }

    /** The player picked something, so the last message is old news. */
    void clearMessage() {
        message = null;
        offer = null;
    }

    /** After a pick on the Wallpapers or Songs tab: where to keep the combination. */
    void picked() {
        clearMessage();
        if (tab().notice() == null && MenuMusicClient.activePreset() == null) {
            say(StudioTab.text("picked").copy().withStyle(ChatFormatting.GRAY), GOOD_MESSAGE_TICKS);
        }
    }

    private void updateStatus() {
        Offer before = offer;
        if (offer != null && !offer.current()) offer = null;
        Component now = tab().hint().copy().withStyle(ChatFormatting.GRAY);
        Component notice = tab().notice();
        boolean problem = notice != null && notice.getStyle().equals(StudioTab.red(Component.empty()).getStyle());
        if (importing > 0) now = StudioTab.text("adding", filesImporting);
        // Something that cannot play matters more than "Added", but not more than files that were turned down.
        else if (message != null && (!problem || messageTicks == 0 || offer != null)) now = message;
        else if (problem) now = notice;
        else if (minecraft.level != null) now = StudioTab.yellow(StudioTab.text("inWorld"));
        else if (notice != null) now = notice;
        if (now.equals(status.getMessage()) && before == offer && saveOffer.visible == (offer != null)) return;
        status.setMessage(now);
        status.setTooltip(now.getString().isEmpty() ? null : Tooltip.create(now));
        if (offer == null && getFocused() == saveOffer) clearFocus();
        placeStatus();
    }

    void open(Screen screen) {
        minecraft.gui.setScreen(screen);
    }

    // ---- presets ----

    void savePreset(String suggestion) {
        open(new NameScreen(this, StudioTab.text("save.title"), suggestion, true, name -> {
            Preset saved = MenuMusicClient.savePreset(name);
            ((PresetsTab) tabs.get(Page.PRESETS)).reveal(saved.id());
            sayGood(StudioTab.text("saved", saved.name()));
        }));
    }

    static String suggestedName() {
        Wallpaper w = MenuMusicClient.currentWallpaper();
        return w == Wallpaper.NONE ? MenuMusicClient.currentSong().title() : w.name();
    }

    // ---- dropped files ----

    @Override
    public void onFilesDrop(List<Path> files) {
        List<Path> images = new ArrayList<>();
        List<Path> songs = new ArrayList<>();
        List<MediaLibrary.Problem> others = new ArrayList<>();
        for (Path p : files) {
            String name = p.getFileName() == null ? "" : p.getFileName().toString();
            if (WallpaperLibrary.supported(name)) images.add(p);
            else if (SongLibrary.supported(name)) songs.add(p);
            else others.add(new MediaLibrary.Problem(name,
                StudioTab.text(MenuLogic.isVideo(name) ? "rejected.video" : "rejected.type").getString()));
        }
        if (files.isEmpty()) return;
        Drop drop = new Drop(files.size(), images.size() == 1 && songs.size() == 1);
        drop.problems.addAll(others);
        drop.waiting = (images.isEmpty() ? 0 : 1) + (songs.isEmpty() ? 0 : 1);
        importing++;
        filesImporting += drop.files;
        offer = null;
        updateStatus();
        if (drop.waiting == 0) finish(drop);
        // The libraries answer on their own threads.
        if (!images.isEmpty()) {
            MenuMusicClient.wallpapers().importFiles(images, r -> minecraft.execute(() -> {
                drop.wallpapers.addAll(r.added());
                drop.problems.addAll(r.problems());
                partDone(drop);
            }));
        }
        if (!songs.isEmpty()) {
            MenuMusicClient.library().importFiles(songs, r -> minecraft.execute(() -> {
                drop.songs.addAll(r.added());
                drop.problems.addAll(r.problems());
                partDone(drop);
            }));
        }
    }

    private void partDone(Drop drop) {
        if (--drop.waiting == 0) finish(drop);
    }

    private void finish(Drop drop) {
        importing--;
        filesImporting -= drop.files;
        MusicSettings s = MenuMusicClient.settings();
        // Something the player clicked while the copy was running wins.
        boolean song = drop.songs.size() == 1 && drop.songBefore.equals(s.song());
        boolean wallpaper = drop.wallpapers.size() == 1 && drop.wallpaperBefore.equals(s.wallpaper());
        if (song) s.setSong(drop.songs.getFirst().id());
        if (wallpaper) s.setWallpaper(drop.wallpapers.getFirst().id());
        MenuMusicClient.save();
        if (!drop.songs.isEmpty()) ((SongsTab) tabs.get(Page.SONGS)).reveal(drop.songs.getFirst().id());
        if (!drop.wallpapers.isEmpty()) ((WallpapersTab) tabs.get(Page.WALLPAPERS)).reveal(drop.wallpapers.getFirst().id());
        tab().tick();

        Component line = resultLine(drop.wallpapers, drop.songs, drop.problems);
        say(line, drop.problems.isEmpty() ? GOOD_MESSAGE_TICKS : 0);
        if (drop.pair && song && wallpaper) {
            offer = new Offer(s.song(), s.wallpaper());
            messageTicks = 0; // the button stays until the player does something
            updateStatus();
        }
        if (minecraft.gui.screen() == this) minecraft.getNarrator().saySystemNow(line);
        else SystemToast.addOrUpdate(minecraft.gui.toastManager(), TOAST, title,
            Component.literal(StudioTab.shorten(font, line.getString(), 200)));
    }

    static Component resultLine(List<Wallpaper> wallpapers, List<Song> songs, List<MediaLibrary.Problem> problems) {
        int w = wallpapers.size();
        int s = songs.size();
        Component good = w == 1 && s == 1
                ? StudioTab.text("added.pair", wallpapers.getFirst().name(), songs.getFirst().title())
            : w + s == 1 ? StudioTab.text("added.one", w == 1 ? wallpapers.getFirst().name() : songs.getFirst().title())
            : w == 0 ? StudioTab.text("songs.added.many", s)
            : s == 0 ? StudioTab.text("wallpapers.added.many", w)
            : StudioTab.text("added.mixed", w, s);
        if (problems.isEmpty()) return good.copy().withStyle(ChatFormatting.GREEN);
        MediaLibrary.Problem p = problems.getFirst();
        Component bad = problems.size() == 1 ? StudioTab.text("rejected.one", p.fileName(), p.message())
            : StudioTab.text("rejected.many", problems.size(), p.fileName(), p.message());
        if (w + s == 0) return StudioTab.red(bad);
        return StudioTab.yellow(good.copy().append(". ").append(bad));
    }

    // ---- keys ----

    @Override
    public boolean keyPressed(KeyEvent event) {
        // The same keys as vanilla's tabbed screens: Ctrl+Tab, Ctrl+Shift+Tab, Ctrl+1 to 5.
        if (event.hasControlDown()) {
            Page[] pages = Page.values();
            int to = -1;
            if (event.key() == KEY_TAB) {
                to = Math.floorMod(lastPage.ordinal() + (event.hasShiftDown() ? -1 : 1), pages.length);
            } else if (event.getDigit() >= 1 && event.getDigit() <= pages.length) {
                to = event.getDigit() - 1;
            }
            if (to >= 0) {
                show(pages[to]);
                setFocused(tabButtons.get(lastPage));
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
