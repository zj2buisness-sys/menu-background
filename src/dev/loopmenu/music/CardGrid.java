package dev.loopmenu.music;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.MutableComponent;

/** A scrolling grid of pictures with two lines of text each, then one red line per file that cannot be used. */
final class CardGrid extends ContainerObjectSelectionList<CardGrid.Row> {
    private static final int GAP = 4;
    private static final int CARD_WIDTH = 88;
    private static final int TEXT_HEIGHT = 23;
    private static final int PROBLEM_HEIGHT = 26;
    private static final int RED = 0xFFFF6060;

    private final Supplier<Thumbnails> thumbnails;
    private final Font font;
    private List<Card> cards = List.of();
    private List<Problem> problems = List.of();
    private String reveal;

    CardGrid(StudioScreen studio) {
        this(studio.getFont(), studio::thumbnails);
    }

    CardGrid(Font font, Supplier<Thumbnails> thumbnails) {
        super(net.minecraft.client.Minecraft.getInstance(), 100, 100, 0, PROBLEM_HEIGHT);
        this.thumbnails = thumbnails;
        this.font = font;
    }

    void show(List<Card> newCards, List<MediaLibrary.Problem> newProblems) {
        cards = newCards;
        problems = newProblems.stream().map(Problem::new).toList();
        fill();
    }

    void place(int x, int y, int width, int height) {
        updateSizeAndPosition(width, height, x, y);
        fill();
    }

    /** Scrolls to a card now, or as soon as it exists. */
    void reveal(String key) {
        reveal = key;
        fill();
    }

    /** Puts the cards into rows. Keeps the scroll position, and the focus by key. */
    private void fill() {
        double scroll = scrollAmount();
        String focused = getFocused() != null && getFocused().getFocused() instanceof Keyed k ? k.key() : null;
        boolean wasFocused = isFocused();
        clearEntries();
        int room = getRowWidth() - 4;
        int columns = Math.max(2, (room + GAP) / (CARD_WIDTH + GAP));
        int w = (room - GAP * (columns - 1)) / columns;
        int h = (w - 2) * 9 / 16 + 2 + TEXT_HEIGHT;
        for (int i = 0; i < cards.size(); i += columns) {
            List<Card> line = cards.subList(i, Math.min(cards.size(), i + columns));
            for (Card c : line) c.size(w, h);
            addEntry(new Row(line), h + GAP + 4);
        }
        for (Problem p : problems) {
            p.setSize(room, PROBLEM_HEIGHT - 4);
            addEntry(new Row(List.of(p)), PROBLEM_HEIGHT);
        }
        if (focused != null) {
            for (Row r : children()) {
                for (AbstractWidget c : r.children) {
                    if (((Keyed) c).key().equals(focused)) {
                        r.setFocused(c);
                        setFocused(r);
                    }
                }
            }
            if (!wasFocused) setFocused(null);
        }
        setScrollAmount(scroll);
        if (reveal == null || height <= 0) return;
        for (Row r : children()) {
            for (AbstractWidget c : r.children) {
                if (((Keyed) c).key().equals(reveal)) {
                    scrollToEntry(r);
                    reveal = null;
                    return;
                }
            }
        }
    }

    @Override
    public int getRowWidth() {
        return width - 16;
    }

    @Override
    protected int scrollBarX() {
        return getRight() - 6;
    }

    @Override
    protected void extractListBackground(GuiGraphicsExtractor g) {} // the panel is dark already

    @Override
    protected void extractListSeparators(GuiGraphicsExtractor g) {}

    private interface Keyed {
        String key();
    }

    final class Row extends ContainerObjectSelectionList.Entry<Row> {
        private final List<? extends AbstractWidget> widgets;
        private final List<AbstractWidget> children = new ArrayList<>();

        private Row(List<? extends AbstractWidget> widgets) {
            this.widgets = widgets;
            // Cards first: the up and down keys go to the same position in the next row.
            children.addAll(widgets);
            for (AbstractWidget w : widgets) if (w instanceof Card c) children.addAll(c.actions);
        }

        @Override
        public void setX(int x) {
            super.setX(x);
            place();
        }

        @Override
        public void setY(int y) {
            super.setY(y);
            place();
        }

        private void place() {
            if (widgets == null) return;
            int x = getX() + 2;
            for (AbstractWidget w : widgets) {
                w.setPosition(x, getY() + 2);
                if (w instanceof Card c) c.placeActions();
                x += w.getWidth() + GAP;
            }
        }

        @Override
        public void extractContent(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean hovered, float partial) {
            for (AbstractWidget w : widgets) w.extractRenderState(g, mouseX, mouseY, partial);
            for (AbstractWidget w : children) if (w instanceof Action) w.extractRenderState(g, mouseX, mouseY, partial);
        }

        /** The small buttons lie on the card, so they come first for the mouse. */
        @Override
        public Optional<GuiEventListener> getChildAt(double x, double y) {
            for (AbstractWidget w : children.reversed()) if (w.isMouseOver(x, y)) return Optional.of(w);
            return Optional.empty();
        }

        @Override
        public List<? extends GuiEventListener> children() {
            return children;
        }

        @Override
        public List<? extends NarratableEntry> narratables() {
            return children;
        }
    }

    /** A picture that does something when clicked. */
    static final class Card extends AbstractButton implements Keyed {
        private final CardGrid grid;
        private final String key;
        private final Wallpaper picture;
        private final Component detail;
        private final boolean bad;
        private final BooleanSupplier chosen;
        private final Runnable press;
        private final List<Action> actions = new ArrayList<>();
        private Component placeholder = StudioTab.text("card.missing");
        private String line1 = "";
        private String line2 = "";

        /** {@code bad}: the detail says what is wrong, so it is red. */
        Card(CardGrid grid, String key, Component name, Component detail, boolean bad, Wallpaper picture,
             BooleanSupplier chosen, Runnable press) {
            super(0, 0, 10, 10, name);
            this.grid = grid;
            this.key = key;
            this.detail = detail;
            this.bad = bad;
            this.picture = picture;
            this.chosen = chosen;
            this.press = press;
        }

        /** Shown when there is no picture at all. */
        Card placeholder(Component text) {
            placeholder = text;
            return this;
        }

        /** Adds a small button to the picture's top right corner. */
        Card action(String symbol, Component name, Runnable run) {
            actions.add(new Action(key + "/" + symbol, symbol, name, run));
            return this;
        }

        @Override
        public String key() {
            return key;
        }

        private void size(int w, int h) {
            setSize(w, h);
            Font font = grid.font;
            line1 = StudioTab.shorten(font, getMessage().getString(), w - 6);
            line2 = StudioTab.shorten(font, detail.getString(), w - 6);
            boolean cut = !line1.equals(getMessage().getString()) || !line2.equals(detail.getString());
            // The narrator reads the full text anyway.
            setTooltip(cut ? Tooltip.create(getMessage().copy().append("\n").append(detail), CommonComponents.EMPTY) : null);
        }

        private void placeActions() {
            int x = getRight() - 3;
            for (int i = actions.size() - 1; i >= 0; i--) {
                x -= Action.SIZE;
                actions.get(i).setPosition(x, getY() + 3);
                x -= 2;
            }
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
            int x = getX();
            int y = getY();
            int r = getRight();
            int b = getBottom();
            boolean on = chosen.getAsBoolean();
            boolean lit = isHoveredOrFocused();
            // The frame is what sticks out behind the picture and the text area.
            if (on) g.fill(x - 1, y - 1, r + 1, b + 1, 0xFF80FF80);
            g.fill(x, y, r, b, lit ? 0xFFFFFFFF : on ? 0xFF80FF80 : 0xFF45454D);
            int text = b - TEXT_HEIGHT;
            g.fill(x + 1, y + 1, r - 1, text, 0xFF08080C);
            g.fill(x + 1, text, r - 1, b - 1, on ? 0xFF1C3A20 : 0xFF1E1E24);
            Font font = grid.font;
            if (picture == Wallpaper.NONE || picture == null
                || !grid.thumbnails.get().draw(g, picture, x + 1, y + 1, width - 2, text - y - 1)) {
                Component c = picture == null ? placeholder
                    : StudioTab.text(picture == Wallpaper.NONE ? "card.none" : "card.loading");
                var lines = font.split(c, width - 6);
                int at = y + (text - y - 10 * lines.size()) / 2 + 1;
                for (var line : lines) {
                    g.text(font, line, x + (width - font.width(line)) / 2, at, 0xFFB0B0B8);
                    at += 10;
                }
            }
            g.text(font, line1, x + 3, text + 2, on ? 0xFF80FF80 : 0xFFFFFFFF);
            g.text(font, line2, x + 3, text + 12, bad ? RED : 0xFFA0A0A8);
        }

        @Override
        public void onPress(InputWithModifiers input) {
            press.run();
        }

        @Override
        protected MutableComponent createNarrationMessage() {
            return StudioTab.text(chosen.getAsBoolean() ? "card.narrate.chosen" : "card.narrate", getMessage(), detail).copy();
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {
            defaultButtonNarrationText(out);
        }
    }

    /** Rename and delete. Drawn by hand: a vanilla button is too coarse at this size. */
    private static final class Action extends AbstractButton implements Keyed {
        static final int SIZE = 13;
        private final String key;
        private final Component symbol;
        private final Runnable run;

        Action(String key, String symbol, Component name, Runnable run) {
            super(0, 0, SIZE, SIZE, name);
            this.key = key;
            this.symbol = Component.literal(symbol);
            this.run = run;
            setTooltip(Tooltip.create(name, CommonComponents.EMPTY));
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
            boolean lit = isHoveredOrFocused();
            g.fill(getX(), getY(), getRight(), getBottom(), lit ? 0xFFFFFFFF : 0xFF606068);
            g.fill(getX() + 1, getY() + 1, getRight() - 1, getBottom() - 1, 0xF0202026);
            Font font = net.minecraft.client.Minecraft.getInstance().font;
            String s = symbol.getString();
            g.text(font, s, getX() + (SIZE - font.width(s) + 1) / 2, getY() + 3, lit ? 0xFFFFFFFF : 0xFFC8C8D0);
        }

        @Override
        public void onPress(InputWithModifiers input) {
            run.run();
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {
            defaultButtonNarrationText(out);
        }
    }

    private final class Problem extends AbstractWidget implements Keyed {
        private final MediaLibrary.Problem problem;

        Problem(MediaLibrary.Problem problem) {
            super(0, 0, 10, 10, Component.literal(problem.fileName()));
            this.problem = problem;
            setTooltip(Tooltip.create(Component.literal(problem.fileName() + "\n" + problem.message()), CommonComponents.EMPTY));
        }

        @Override
        public String key() {
            return "problem:" + problem.fileName();
        }

        @Override
        protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
            if (isFocused()) g.fill(getX(), getY(), getRight(), getBottom(), 0x40FFFFFF);
            g.text(font, StudioTab.shorten(font, problem.fileName(), width - 6), getX() + 3, getY() + 2, RED);
            g.text(font, StudioTab.shorten(font, problem.message(), width - 6), getX() + 3, getY() + 12, RED);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            return false;
        }

        @Override
        public void playDownSound(SoundManager sounds) {}

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {
            out.add(NarratedElementType.TITLE, StudioTab.text("narrate.problem", problem.fileName(), problem.message()));
        }
    }
}
