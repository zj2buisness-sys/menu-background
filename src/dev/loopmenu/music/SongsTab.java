package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Song picker laid out like the resource pack screen. */
final class SongsTab extends StudioTab {
    private static final int ROW_HEIGHT = 26;

    private final SongLibrary library = MenuMusicClient.library();
    private SongList list;
    private int seenRevision;
    /** Song to scroll to as soon as it is in the list. */
    private String reveal = MenuMusicClient.settings().song();

    SongsTab(StudioScreen studio) {
        super(studio);
    }

    @Override
    void build() {
        list = studio.add(new SongList());
        fillList();
    }

    @Override
    void layout(int x, int y, int width, int height) {
        double scroll = list.scrollAmount();
        list.updateSizeAndPosition(width, height, x, y);
        list.setScrollAmount(scroll);
        if (reveal != null && list.reveal(reveal)) reveal = null;
    }

    @Override
    List<Button> footer() {
        return folderButtons(library.folder(), "songs.open");
    }

    @Override
    void tick() {
        if (library.revision() != seenRevision) fillList();
        // Keyboard browsing moves the outline without changing the song. Put it back once the list is left.
        if (!list.isFocused()) list.outlineChosen();
    }

    @Override
    Component notice() {
        Component problem = MenuMusicClient.songProblem();
        return problem != null ? problem : songNotice();
    }

    @Override
    Component hint() {
        return text("songs.hint");
    }

    void reveal(String id) {
        reveal = id;
        if (!studio.shows(this)) return;
        fillList();
        list.outlineChosen();
    }

    private void fillList() {
        seenRevision = library.revision();
        List<Row> rows = new ArrayList<>();
        for (Song s : library.songs()) rows.add(new SongRow(s));
        for (MediaLibrary.Problem p : library.problems()) rows.add(new ProblemRow(p));
        list.replaceRows(rows);
        // Not while the list is still waiting for its place on the screen.
        if (reveal != null && list.getWidth() > 0 && list.getY() > 0 && list.reveal(reveal)) reveal = null;
    }

    private void choose(Song song) {
        MenuMusicClient.settings().setSong(song.id());
        MenuMusicClient.save();
        reveal = null;
        studio.picked();
    }

    private final class SongList extends ObjectSelectionList<Row> {
        SongList() {
            super(Minecraft.getInstance(), 100, ROW_HEIGHT, 0, ROW_HEIGHT);
        }

        @Override
        public int getRowWidth() {
            return Math.min(300, width - 20);
        }

        @Override
        protected int scrollBarX() {
            return getRight() - 6;
        }

        @Override
        protected void extractListBackground(GuiGraphicsExtractor g) {} // the panel is dark already

        @Override
        protected void extractListSeparators(GuiGraphicsExtractor g) {}

        void replaceRows(List<Row> rows) {
            double scroll = scrollAmount();
            boolean focused = isFocused() && getFocused() != null;
            String outlined = getSelected() == null ? MenuMusicClient.currentSong().id() : getSelected().key();
            replaceEntries(rows);
            Row row = find(outlined);
            if (row == null) row = find(MenuMusicClient.currentSong().id());
            if (focused) setFocused(row);
            setSelected(row);
            setScrollAmount(scroll);
        }

        void outlineChosen() {
            String id = MenuMusicClient.currentSong().id();
            if (getSelected() != null && getSelected().key().equals(id)) return;
            double scroll = scrollAmount();
            setSelected(find(id));
            setScrollAmount(scroll);
        }

        boolean reveal(String id) {
            Row row = find(id);
            if (row != null) scrollToEntry(row);
            return row != null;
        }

        private Row find(String key) {
            for (Row r : children()) if (r.key().equals(key)) return r;
            return null;
        }
    }

    private abstract class Row extends ObjectSelectionList.Entry<Row> {
        abstract String key();

        /** Two lines, each cut with an ellipsis; the full text is in the tooltip when something was cut. */
        void twoLines(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean hovered,
                      String top, int topColor, String bottom, int bottomColor) {
            int x = getContentX() + 14;
            int room = getContentRight() - x - 2;
            String a = shorten(font, top, room);
            String b = shorten(font, bottom, room);
            g.text(font, a, x, getContentY() + 1, topColor);
            g.text(font, b, x, getContentY() + 12, bottomColor);
            if (hovered && !(a.equals(top) && b.equals(bottom))) {
                g.setTooltipForNextFrame(font,
                    font.split(Component.literal(top + "\n" + bottom), Math.min(300, studio.width - 40)),
                    mouseX, mouseY);
            }
        }
    }

    private final class SongRow extends Row {
        private final Song song;
        private final String detail;

        SongRow(Song song) {
            this.song = song;
            String by = song == Song.BUILTIN ? text("songs.builtin").getString() : song.artist();
            String length = MenuLogic.length(song.seconds());
            detail = by.isEmpty() || length.isEmpty() ? by + length : by + " - " + length;
        }

        @Override
        String key() {
            return song.id();
        }

        private boolean chosen() {
            return song.id().equals(MenuMusicClient.currentSong().id());
        }

        @Override
        public void extractContent(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean hovered, float partial) {
            boolean chosen = chosen();
            if (chosen || hovered) {
                g.fill(getContentX(), getContentY(), getContentRight(), getContentBottom(),
                    chosen ? 0x5033AA33 : 0x20FFFFFF);
            }
            if (chosen) g.text(font, "\u266A", getContentX() + 4, getContentY() + 6, 0xFF80FF80);
            twoLines(g, mouseX, mouseY, hovered, song.title(), chosen ? 0xFF80FF80 : 0xFFFFFFFF, detail, 0xFFA0A0A0);
        }

        @Override
        public Component getNarration() {
            return text(chosen() ? "songs.narrate.chosen" : "songs.narrate", song.title(), detail);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (event.button() != 0) return false;
            choose(song);
            return true;
        }

        @Override
        public boolean keyPressed(KeyEvent event) {
            if (!event.isSelection()) return super.keyPressed(event);
            choose(song);
            Minecraft.getInstance().getNarrator().saySystemNow(getNarration());
            return true;
        }
    }

    private final class ProblemRow extends Row {
        private final MediaLibrary.Problem problem;

        ProblemRow(MediaLibrary.Problem problem) {
            this.problem = problem;
        }

        @Override
        String key() {
            return "problem:" + problem.fileName();
        }

        @Override
        public void extractContent(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean hovered, float partial) {
            twoLines(g, mouseX, mouseY, hovered, problem.fileName(), 0xFFFF6060, problem.message(), 0xFFFF6060);
        }

        @Override
        public Component getNarration() {
            return text("narrate.problem", problem.fileName(), problem.message());
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            return false;
        }
    }
}
