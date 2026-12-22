package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Every wallpaper as a card; a click shows it behind the screen at once. */
final class WallpapersTab extends StudioTab {
    private final WallpaperLibrary library = MenuMusicClient.wallpapers();
    private CardGrid grid;
    private Button fit;
    private int seen;
    /** Card to scroll to when the tab is next built. */
    private String reveal = MenuMusicClient.settings().wallpaper();

    WallpapersTab(StudioScreen studio) {
        super(studio);
    }

    @Override
    void build() {
        grid = studio.add(new CardGrid(studio));
        if (reveal != null) grid.reveal(reveal);
        reveal = null;
        fill();
    }

    void reveal(String id) {
        if (studio.shows(this)) grid.reveal(id);
        else reveal = id;
    }

    @Override
    void layout(int x, int y, int width, int height) {
        grid.place(x, y, width, height);
    }

    @Override
    List<Button> footer() {
        List<Button> all = new ArrayList<>();
        fit = Button.builder(fitLabel(), b -> {
            Fit[] fits = Fit.values();
            MusicSettings s = MenuMusicClient.settings();
            s.setFit(fits[(s.fit().ordinal() + 1) % fits.length]);
            MenuMusicClient.save();
        }).tooltip(tip("fit")).build();
        all.add(fit);
        all.addAll(folderButtons(library.folder(), "wallpapers.open"));
        return all;
    }

    private static Component fitLabel() {
        String name = MenuMusicClient.settings().fit().name().toLowerCase(Locale.ROOT);
        return CommonComponents.optionNameValue(text("fit"), text("fit." + name));
    }

    @Override
    void tick() {
        if (library.revision() != seen) fill();
        if (!fit.getMessage().equals(fitLabel())) fit.setMessage(fitLabel());
    }

    private void fill() {
        seen = library.revision();
        List<CardGrid.Card> cards = new ArrayList<>();
        for (Wallpaper w : library.wallpapers()) {
            Component name = w == Wallpaper.NONE ? text("wallpapers.none") : Component.literal(w.name());
            cards.add(new CardGrid.Card(grid, w.id(), name, detail(w), false, w,
                () -> w.id().equals(MenuMusicClient.currentWallpaper().id()), () -> choose(w)));
        }
        grid.show(cards, library.problems());
    }

    private static Component detail(Wallpaper w) {
        if (w == Wallpaper.NONE) return text("wallpapers.none.detail");
        String size = w.width() + "x" + w.height();
        if (w.frames() == 1) return Component.literal(size);
        return Component.literal(size + ", " + String.format(Locale.ROOT, w.seconds() < 10 ? "%.1f s" : "%.0f s", w.seconds()));
    }

    private void choose(Wallpaper w) {
        MenuMusicClient.settings().setWallpaper(w.id());
        MenuMusicClient.save();
        studio.picked();
    }

    @Override
    Component notice() {
        Component problem = MenuMusicClient.wallpaperProblem();
        if (problem != null) return problem;
        return library.missing(MenuMusicClient.settings().wallpaper()) ? yellow(text("wallpapers.gone")) : null;
    }

    @Override
    Component hint() {
        return text("wallpapers.hint");
    }
}
