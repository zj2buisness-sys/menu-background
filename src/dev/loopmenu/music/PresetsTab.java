package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/** A card per preset: one click applies its wallpaper, song, speed and fit together. */
final class PresetsTab extends StudioTab {
    private final PresetStore store = MenuMusicClient.presets();
    private final SongLibrary songs = MenuMusicClient.library();
    private final WallpaperLibrary wallpapers = MenuMusicClient.wallpapers();
    private CardGrid grid;
    private int seen;
    /** Card to scroll to when the tab is next built. */
    private String reveal = MenuMusicClient.settings().preset();

    PresetsTab(StudioScreen studio) {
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
        return List.of(Button.builder(text("save"), b -> studio.savePreset(StudioScreen.suggestedName()))
            .tooltip(tip("save")).build());
    }

    @Override
    void tick() {
        if (revisions() != seen) fill();
    }

    /** Each part only ever goes up. */
    private int revisions() {
        return store.revision() + songs.revision() + wallpapers.revision() + MenuMusicClient.hubStore().revision();
    }

    private void fill() {
        seen = revisions();
        List<CardGrid.Card> cards = new ArrayList<>();
        for (Preset p : store.presets()) cards.add(card(p));
        grid.show(cards, List.of());
    }

    private CardGrid.Card card(Preset p) {
        boolean noSong = songs.missing(p.song());
        boolean noWallpaper = wallpapers.missing(p.wallpaper());
        Song song = songs.find(p.song());
        SongHint hint = HubSession.wanted(p);
        Component detail = noSong && noWallpaper ? text("preset.missing.both")
            : noSong ? text("preset.missing.song", Song.stem(p.song().substring(p.song().indexOf(':') + 1)))
            : noWallpaper ? text("preset.missing.wallpaper", p.wallpaper().substring(p.wallpaper().indexOf(':') + 1))
            : hint != null ? text("hub.addCopy", hint.title())
            : Component.literal(song == null ? "..." : song.title());
        CardGrid.Card card = new CardGrid.Card(grid, p.id(), Component.literal(p.name()), detail, noSong || noWallpaper,
            noWallpaper ? null : wallpapers.find(p.wallpaper()), () -> p.equals(MenuMusicClient.activePreset()),
            () -> apply(p));
        if (p.builtIn()) return card;
        return card.action("\u270E", text("rename", p.name()), () -> rename(p))
            .action("\u2715", text("delete", p.name()), () -> delete(p));
    }

    private void apply(Preset p) {
        MenuMusicClient.apply(p);
        List<String> missing = p.missing(songs, wallpapers);
        if (missing.isEmpty()) studio.clearMessage();
        else studio.say(yellow(text("preset.missing.notice", String.join(", ", missing))), 0);
    }

    private void rename(Preset p) {
        studio.open(new NameScreen(studio, text("rename.title"), p.name(), false, name -> {
            store.rename(p.id(), name);
            Preset now = store.find(p.id()); // a name that was taken got a number
            if (now != null) studio.sayGood(text("renamed", now.name()));
        }));
    }

    private void delete(Preset p) {
        studio.open(new DeleteScreen(studio, p.name(), () -> {
            store.delete(p.id());
            studio.sayGood(text("deleted", p.name()));
        }));
    }

    @Override
    Component notice() {
        if (!store.problem().isEmpty()) return red(Component.literal(store.problem()));
        Component c = MenuMusicClient.anyProblem();
        if (c != null) return c;
        SongHint hint = HubSession.wanted(MenuMusicClient.activePreset());
        return hint != null ? yellow(text("hub.addCopy", hint.title())) : songNotice();
    }

    @Override
    Component hint() {
        return text("presets.hint");
    }
}
