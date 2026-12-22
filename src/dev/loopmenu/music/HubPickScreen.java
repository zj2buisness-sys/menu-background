package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Which of the player's own things to share. Nothing that came with the mod or from somebody else can be picked. */
final class HubPickScreen extends HubScreen {
    private static final String[] TYPES = {"wallpaper", "song", "preset"};

    private final Button[] types = new Button[TYPES.length];
    private int type;
    private CardGrid grid;
    private MultiLineTextWidget empty;
    private Button back;
    private Thumbnails pictures;
    private int seen = -1;

    HubPickScreen(HubSession hub, Screen parent) {
        super(hub, parent, StudioTab.text("hub.share.title"));
    }

    @Override
    protected void init() {
        for (int i = 0; i < TYPES.length; i++) {
            int at = i;
            types[i] = addRenderableWidget(Button.builder(StudioTab.text("hub.filter." + TYPES[i]), b -> {
                type = at;
                grid.setScrollAmount(0);
                fill();
            }).build());
        }
        grid = addRenderableWidget(new CardGrid(font, this::pictures));
        empty = addRenderableOnly(new MultiLineTextWidget(Component.empty(), font));
        empty.setCentered(true);
        back = addRenderableWidget(back());
        fill();
        repositionElements();
    }

    /** Moves everything but keeps it, so that the list stays where it was scrolled to. */
    @Override
    protected void repositionElements() {
        int w = (room() - 8) / 3;
        for (int i = 0; i < 3; i++) types[i].setRectangle(w, 20, left() + i * (w + 4), 24);
        grid.place(left() - 6, 50, room() + 12, Math.max(40, height - 50 - 32));
        back.setRectangle(room(), 20, left(), height - 28);
        placeEmpty();
    }

    private void placeEmpty() {
        empty.setMaxWidth(room());
        empty.setPosition((width - empty.getWidth()) / 2, height / 2 - 14);
    }

    private Thumbnails pictures() {
        if (pictures == null) pictures = new Thumbnails();
        return pictures;
    }

    private static int revisions() {
        return MenuMusicClient.wallpapers().revision() + MenuMusicClient.library().revision() + MenuMusicClient.presets().revision();
    }

    @Override
    public void tick() {
        super.tick();
        if (revisions() != seen) fill();
    }

    private void fill() {
        seen = revisions();
        List<CardGrid.Card> cards = new ArrayList<>();
        switch (type) {
            case 0 -> {
                for (Wallpaper w : MenuMusicClient.wallpapers().wallpapers()) {
                    if (w.file() == null) continue;
                    cards.add(card(w.id(), w.name(), w.width() + "x" + w.height(), refusal(w.id()), w, () -> share(w.name(), w, null, null)));
                }
            }
            case 1 -> {
                for (Song s : MenuMusicClient.library().songs()) {
                    if (s.file() == null) continue;
                    cards.add(card(s.id(), s.title(), MenuLogic.length(s.seconds()), refusal(s.id()), null, () -> share(s.title(), null, s, null)));
                }
            }
            default -> {
                for (Preset p : MenuMusicClient.presets().presets()) {
                    if (p.builtIn()) continue;
                    Wallpaper w = MenuMusicClient.wallpapers().find(p.wallpaper());
                    Song s = MenuMusicClient.library().find(p.song());
                    String why = refusal(p.id());
                    if (why == null) why = w == null || s == null ? "hub.share.no.missing" : w.file() == null ? "hub.share.no.builtin" : refusal(w.id());
                    cards.add(card(p.id(), p.name(), s == null ? "" : s.title(), why, w, () -> share(p.name(), w, s, p)));
                }
            }
        }
        grid.show(cards, List.of());
        empty.setMessage(cards.isEmpty() ? StudioTab.text("hub.share.none." + TYPES[type]) : Component.empty());
        placeEmpty();
    }

    /** Why this cannot be shared, or null. */
    private static String refusal(String id) {
        return MenuMusicClient.hubStore().fromOthers(id) ? "hub.share.no.others" : null;
    }

    private CardGrid.Card card(String id, String name, String detail, String refusal, Wallpaper picture, Runnable share) {
        return new CardGrid.Card(grid, id, Component.literal(name), refusal == null ? Component.literal(detail) : StudioTab.text(refusal),
            refusal != null, picture, () -> false, refusal == null ? share : () -> { }).placeholder(Component.literal("\u266A"));
    }

    private void share(String name, Wallpaper w, Song s, Preset p) {
        hub.open(new HubShareScreen(hub, this, TYPES[type], name, w, s, p));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        super.extractRenderState(g, mouseX, mouseY, partial);
        g.text(font, title, (width - font.width(title)) / 2, 10, 0xFFFFFFFF);
        Button b = types[type];
        g.fill(b.getX() + 2, b.getBottom(), b.getRight() - 2, b.getBottom() + 2, 0xFF80FF80);
    }

    @Override
    public void removed() {
        if (pictures != null) pictures.close();
        pictures = null;
        super.removed();
    }
}
