package dev.loopmenu.music;

import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** What the player has shared, and what became of it. */
final class HubMineScreen extends HubScreen {
    private CardGrid grid;
    private MultiLineTextWidget message;
    private MultiLineTextWidget line;
    private Button retry;
    private Button back;
    private Thumbnails pictures;
    /** Null while loading or after an error. */
    private volatile List<HubItem> items;
    private String error;
    private Component said = Component.empty();

    HubMineScreen(HubSession hub, Screen parent) {
        super(hub, parent, StudioTab.text("hub.mine"));
    }

    @Override
    protected void init() {
        grid = addRenderableWidget(new CardGrid(font, this::pictures));
        message = addRenderableOnly(new MultiLineTextWidget(Component.empty(), font));
        message.setCentered(true);
        line = addRenderableOnly(new MultiLineTextWidget(Component.empty(), font));
        retry = addRenderableWidget(Button.builder(StudioTab.text("hub.retry"), b -> load()).build());
        back = addRenderableWidget(back());
        load();
    }

    private void load() {
        items = null;
        error = null;
        fill();
        hub.ask(HubClient::mine, mine -> {
            items = List.copyOf(mine);
            fill();
        }, failed -> {
            error = failed;
            fill();
        });
    }

    private Thumbnails pictures() {
        if (pictures == null) {
            pictures = new Thumbnails(new GpuCanvas(), HubSession.RETRY_PICTURES, (p, w, h) -> {
                for (HubItem i : items == null ? List.<HubItem>of() : items) if (p.id().equals("hub:" + i.id())) return hub.loadPicture(i, w, h);
                throw new java.io.IOException("It is gone.");
            });
        }
        return pictures;
    }

    private void fill() {
        grid.show(items == null ? List.of() : items.stream().map(this::card).toList(), List.of());
        grid.visible = items != null && !items.isEmpty();
        message.setMessage(error != null ? StudioTab.red(Component.literal(error))
            : items == null ? StudioTab.text("hub.loading") : items.isEmpty() ? StudioTab.text("hub.mine.none") : Component.empty());
        message.visible = !message.getMessage().getString().isEmpty();
        retry.visible = error != null;
        repositionElements();
    }

    private CardGrid.Card card(HubItem i) {
        boolean rejected = i.status().equals("rejected");
        String reason = HubSession.clean(i.reason(), 200);
        Component status = rejected && !reason.isEmpty() ? StudioTab.text("hub.status.rejected.why", reason)
            : StudioTab.text("hub.status." + switch (i.status()) {
                case "approved", "rejected", "hidden" -> i.status();
                default -> "pending";
            });
        boolean approved = i.status().equals("approved");
        String title = HubSession.title(i);
        // Files that are not approved are not handed out, not even to their owner.
        return new CardGrid.Card(grid, i.id(), Component.literal(title), status, rejected, approved ? HubSession.picture(i) : null, () -> false, () -> {
            said = Component.literal(title + ": ").append(status);
            repositionElements();
        }).placeholder(HubSession.type(i)).action("\u2715", StudioTab.text("delete", title), () -> hub.open(new DeleteScreen(this,
            StudioTab.text("hub.delete.title"), StudioTab.text("hub.delete.message", title), () -> delete(i))));
    }

    private void delete(HubItem i) {
        said = StudioTab.text("hub.delete.running", HubSession.title(i));
        repositionElements();
        hub.<Void>ask(c -> c.delete(i.id()), done -> {
            said = StudioTab.text("hub.delete.done", HubSession.title(i));
            if (items != null) items = items.stream().filter(x -> !x.id().equals(i.id())).toList();
            fill();
        }, failed -> {
            said = StudioTab.red(Component.literal(failed));
            repositionElements();
        });
    }

    @Override
    protected void repositionElements() {
        line.setMessage(said);
        line.setMaxWidth(room());
        line.setMaxRows(4);
        int lines = said.getString().isEmpty() ? 0 : line.getHeight() + 4;
        line.setPosition(left(), height - 32 - lines + 2);
        grid.place(left() - 6, 24, room() + 12, Math.max(40, height - 24 - 32 - lines));
        message.setMaxWidth(room());
        message.setPosition((width - message.getWidth()) / 2, height / 2 - 30);
        retry.setRectangle(100, 20, width / 2 - 50, height / 2 - 24 + message.getHeight());
        back.setRectangle(room(), 20, left(), height - 28);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        super.extractRenderState(g, mouseX, mouseY, partial);
        g.text(font, title, (width - font.width(title)) / 2, 10, 0xFFFFFFFF);
    }

    @Override
    public void removed() {
        if (pictures != null) pictures.close();
        pictures = null;
        super.removed();
    }
}
