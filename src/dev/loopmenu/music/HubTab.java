package dev.loopmenu.music;

import java.util.List;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;

/** What other players shared. Nothing is asked of the hub before this tab has been opened. */
final class HubTab extends StudioTab {
    private static final String[] TYPES = {"", "wallpaper", "song", "preset"};
    private static final int TYPING_TICKS = 8;
    private static final long FRESH_NANOS = 60_000_000_000L;

    private final HubSession hub;
    private CardGrid grid;
    private EditBox search;
    private Button typeButton;
    private Button sortButton;
    private Button previous;
    private Button next;
    private StringWidget pageLabel;
    private MultiLineTextWidget message;
    private Button retry;

    private int type;
    private boolean popular;
    private String query = "";
    /** The page asked for last. */
    private int page = 1;
    private int pages = 1;
    /** Null before the first answer. */
    private volatile List<HubItem> items;
    private String error;
    private boolean loading;
    private long loadedAt;
    /** Counts requests: only the newest one's answer is shown. */
    private int request;
    private int visit;
    private int typing;
    private int seen;
    private int x;
    private int y;
    private int width;
    private int height;
    private Thumbnails pictures;

    HubTab(StudioScreen studio) {
        super(studio);
        hub = new HubSession(studio);
    }

    @Override
    void build() {
        if (!hub.open()) {
            MenuMusicClient.settings().offerHubLine();
            MenuMusicClient.save();
        }
        grid = studio.add(new CardGrid(font, this::pictures));
        typeButton = studio.add(Button.builder(typeLabel(), b -> {
            type = (type + 1) % TYPES.length;
            b.setMessage(typeLabel());
            load(1);
        }).tooltip(tip("hub.filter")).build());
        sortButton = studio.add(Button.builder(sortLabel(), b -> {
            popular = !popular;
            b.setMessage(sortLabel());
            load(1);
        }).tooltip(tip("hub.sort")).build());
        search = studio.add(new EditBox(font, 0, 0, 80, 20, text("hub.search")));
        search.setMaxLength(40);
        search.setHint(text("hub.search"));
        search.setValue(query);
        search.setResponder(typed -> {
            if (typed.strip().equals(query)) return;
            query = typed.strip();
            typing = TYPING_TICKS;
        });
        previous = studio.add(Button.builder(Component.literal("<"), b -> load(page - 1)).tooltip(Tooltip.create(text("hub.previous"))).build());
        next = studio.add(Button.builder(Component.literal(">"), b -> load(page + 1)).tooltip(Tooltip.create(text("hub.next"))).build());
        pageLabel = studio.add(new StringWidget(Component.empty(), font));
        message = studio.add(new MultiLineTextWidget(Component.empty(), font));
        message.setCentered(true);
        retry = studio.add(Button.builder(text("hub.retry"), b -> load(page)).build());
        for (var w : List.of(typeButton, sortButton, search, previous, next, pageLabel)) w.visible = hub.open();
        if (hub.open() && !loading && (items == null || System.nanoTime() - loadedAt > FRESH_NANOS)) load(page);
        else fill();
    }

    private Component typeLabel() {
        return text("hub.filter." + (type == 0 ? "all" : TYPES[type]));
    }

    private Component sortLabel() {
        return text(popular ? "hub.sort.popular" : "hub.sort.new");
    }

    @Override
    List<Button> footer() {
        Button share = Button.builder(text("hub.share"), b -> enter(new HubPickScreen(hub, studio)))
            .tooltip(tip("hub.share")).build();
        Button mine = Button.builder(text("hub.mine"), b -> enter(new HubMineScreen(hub, studio)))
            .tooltip(tip("hub.mine")).build();
        share.active = hub.open();
        mine.active = hub.open();
        return List.of(share, mine);
    }

    private void enter(HubScreen screen) {
        studio.clearMessage();
        hub.afterIntro(studio, () -> {
            if (studio.shows(this)) hub.open(screen);
        }, error -> studio.say(red(Component.literal(error)), 0));
    }

    @Override
    void layout(int x, int y, int width, int height) {
        this.x = x;
        this.y = y;
        this.width = width;
        this.height = height;
        int right = x + width - 6;
        next.setRectangle(16, 20, right - 16, y);
        pageLabel.setMaxWidth(36, StringWidget.TextOverflow.SCROLLING);
        pageLabel.setPosition(right - 16 - 18 - pageLabel.getWidth() / 2, y + 6);
        previous.setRectangle(16, 20, right - 16 - 36 - 16, y);
        typeButton.setRectangle(66, 20, x + 6, y);
        sortButton.setRectangle(48, 20, x + 76, y);
        search.setRectangle(right - 72 - (x + 128), 20, x + 128, y);
        grid.place(x, y + 24, width, Math.max(40, height - 24));
        placeMessage();
    }

    private void placeMessage() {
        message.setMaxWidth(width - 24);
        int top = y + 24 + Math.max(0, (height - 24 - message.getHeight() - (retry.visible ? 26 : 0)) / 2);
        message.setPosition(x + (width - message.getWidth()) / 2, top);
        retry.setRectangle(100, 20, x + (width - 100) / 2, top + message.getHeight() + 6);
    }

    private void load(int wanted) {
        page = Math.max(1, wanted);
        typing = 0;
        loading = true;
        error = null;
        visit = hub.visit();
        int mine = ++request;
        hub.ask(c -> c.list(TYPES[type], query, popular ? "popular" : "new", page), found -> {
            if (mine != request) return;
            loading = false;
            loadedAt = System.nanoTime();
            items = List.copyOf(found.items());
            pages = Math.max(1, found.pages());
            page = Math.clamp(found.page(), 1, pages);
            if (studio.shows(this)) {
                grid.setScrollAmount(0);
                fill();
            }
        }, failed -> {
            if (mine != request) return;
            loading = false;
            error = failed;
            if (studio.shows(this)) fill();
        });
        fill();
    }

    @Override
    void tick() {
        if (typing > 0 && --typing == 0) load(1);
        if (MenuMusicClient.hubStore().revision() != seen) fill();
    }

    private void fill() {
        HubStore store = MenuMusicClient.hubStore();
        seen = store.revision();
        boolean shown = hub.open() && error == null && items != null;
        grid.visible = shown && !items.isEmpty();
        grid.show(shown ? items.stream().map(i -> card(store, i)).toList() : List.of(), List.of());
        retry.visible = error != null;
        message.setMessage(!hub.open() ? MenuMusicClient.settings().hubAddressWrong() ? red(text("hub.wrongAddress")) : text("hub.notOpen")
            : error != null ? red(Component.literal(error))
            : items == null ? text("hub.loading")
            : items.isEmpty() ? text(query.isEmpty() && type == 0 ? "hub.empty" : "hub.nothing") : Component.empty());
        message.visible = !message.getMessage().getString().isEmpty();
        pageLabel.setMessage(Component.literal(page + "/" + pages));
        previous.active = !loading && page > 1;
        next.active = !loading && page < pages;
        if (width > 0) layout(x, y, width, height);
    }

    private CardGrid.Card card(HubStore store, HubItem i) {
        Component detail = store.have(i) != null ? text("hub.card.have") : type != 0 ? Component.literal(HubSession.author(i))
            : text("hub.card.by", HubSession.type(i), HubSession.author(i));
        return new CardGrid.Card(grid, i.id(), Component.literal(HubSession.title(i)), detail, false, HubSession.picture(i), () -> false,
            () -> hub.open(new HubItemScreen(hub, studio, i))).placeholder(Component.literal("\u266A"));
    }

    private Thumbnails pictures() {
        if (pictures == null) {
            pictures = new Thumbnails(new GpuCanvas(), HubSession.RETRY_PICTURES, (p, w, h) -> {
                List<HubItem> now = items;
                for (HubItem i : now == null ? List.<HubItem>of() : now) if (p.id().equals("hub:" + i.id())) return hub.loadPicture(i, w, h);
                throw new java.io.IOException("It is gone.");
            });
        }
        return pictures;
    }

    /** The studio is not shown any more, maybe only for a moment. */
    void removed() {
        if (pictures != null) pictures.close();
        pictures = null;
        hub.check();
    }

    /** Asks again if leaving the studio threw the last answer away. */
    void added() {
        if (!loading || visit == hub.visit()) return;
        loading = false;
        loadedAt = System.nanoTime() - 2 * FRESH_NANOS;
        if (studio.shows(this)) load(page);
    }

    @Override
    Component notice() {
        return null;
    }

    @Override
    Component hint() {
        return !hub.open() ? Component.empty() : loading || hub.askingTerms() ? text("hub.loading") : hub.upload() != null
            ? text("hub.share.running", hub.upload().percent()) : text("hub.hint");
    }
}
