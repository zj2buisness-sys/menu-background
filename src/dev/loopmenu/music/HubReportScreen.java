package dev.loopmenu.music;

import java.util.function.Consumer;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Why something should not be on the hub. */
final class HubReportScreen extends HubScreen {
    private static final int MAX_DETAILS = 300;
    private static final String[] REASONS = {"copyright", "inappropriate", "broken", "other"};

    private final HubItem item;
    private final Consumer<Component> result;
    private final Button[] choices = new Button[REASONS.length];
    private int chosen = -1;
    private String details = "";
    private EditBox box;
    private boolean focusBox;
    private boolean sending;
    private Component error = Component.empty();
    private Button send;

    HubReportScreen(HubSession hub, HubItemScreen parent, HubItem item, Consumer<Component> result) {
        super(hub, parent, StudioTab.text("hub.report.title", HubSession.title(item)));
        this.item = item;
        this.result = result;
    }

    @Override
    protected void init() {
        heading();
        int y = 28;
        y += text(StudioTab.text("hub.report.why"), left(), y, room()).getHeight() + 5;
        for (int i = 0; i < REASONS.length; i++) {
            int at = i;
            choices[i] = addRenderableWidget(Button.builder(StudioTab.text("hub.report." + REASONS[i]), b -> {
                chosen = at;
                update();
                focusBox = box.visible;
            }).bounds(left() + 4, y, room() - 8, 20).createNarration(usual -> chosen == at
                ? StudioTab.text("card.narrate.chosen", StudioTab.text("hub.report." + REASONS[at]), "").copy() : usual.get()).build());
            y += 23;
        }
        box = addRenderableWidget(new EditBox(font, left() + 4, y + 1, room() - 8, 20, StudioTab.text("hub.report.details")));
        box.setMaxLength(MAX_DETAILS);
        box.setHint(StudioTab.text("hub.report.details"));
        box.setValue(details);
        box.setResponder(typed -> {
            details = typed;
            update();
        });
        text(error, left(), y + 25, room()).setMaxRows(3);
        send = Button.builder(StudioTab.text("hub.report.send"), b -> send()).build();
        bottomRow(send, Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).build());
        update();
    }

    @Override
    public void tick() {
        super.tick();
        // The click that chose this has given the focus to the button.
        if (focusBox) setFocused(box);
        focusBox = false;
    }

    private void update() {
        boolean other = chosen == REASONS.length - 1;
        box.visible = other;
        box.setEditable(!sending);
        send.active = chosen >= 0 && !sending && (!other || !HubSession.clean(details, MAX_DETAILS).isEmpty());
        send.setMessage(StudioTab.text(sending ? "hub.report.sending" : "hub.report.send"));
    }

    private void send() {
        sending = true;
        update();
        hub.ask(c -> c.report(item.id(), REASONS[chosen], chosen == REASONS.length - 1 ? HubSession.clean(details, MAX_DETAILS) : ""), done -> {
            result.accept(StudioTab.text("hub.report.sent"));
            if (minecraft.gui.screen() == this) onClose();
        }, message -> {
            sending = false;
            error = StudioTab.red(Component.literal(message));
            if (minecraft.gui.screen() == this) rebuildWidgets();
        });
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        super.extractRenderState(g, mouseX, mouseY, partial);
        if (chosen < 0) return;
        Button b = choices[chosen];
        g.fill(b.getX() - 4, b.getY(), b.getX() - 2, b.getBottom(), 0xFF80FF80);
        g.fill(b.getX() + 2, b.getBottom(), b.getRight() - 2, b.getBottom() + 2, 0xFF80FF80);
    }
}
