package dev.loopmenu.music;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** A screen on top of the Hub tab: a dark panel in the middle. Everything the player entered is kept in fields. */
abstract class HubScreen extends Screen implements OurScreen {
    final HubSession hub;
    final Screen parent;

    HubScreen(HubSession hub, Screen parent, Component title) {
        super(title);
        this.hub = hub;
        this.parent = parent;
    }

    @Override
    public Screen under() {
        return parent;
    }

    int panelWidth() {
        return Math.min(width - 8, 400);
    }

    int left() {
        return (width - panelWidth()) / 2 + 8;
    }

    int room() {
        return panelWidth() - 16;
    }

    /** Wrapped text at the left edge. */
    MultiLineTextWidget text(Component c, int x, int y, int maxWidth) {
        MultiLineTextWidget t = addRenderableOnly(new MultiLineTextWidget(x, y, c, font));
        t.setMaxWidth(maxWidth);
        return t;
    }

    void heading() {
        String s = StudioTab.shorten(font, title.getString(), room());
        text(Component.literal(s), (width - font.width(s)) / 2, 10, room());
    }

    /** One row of equally wide buttons at the bottom. */
    void bottomRow(Button... buttons) {
        int n = buttons.length;
        int x = left();
        int free = room() - 4 * (n - 1);
        for (int i = 0; i < n; i++) {
            int w = free * (i + 1) / n - free * i / n;
            buttons[i].setRectangle(w, 20, x, height - 28);
            addRenderableWidget(buttons[i]);
            x += w + 4;
        }
    }

    Button back() {
        return Button.builder(CommonComponents.GUI_BACK, b -> onClose()).build();
    }

    @Override
    protected void repositionElements() {
        rebuildWidgets();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        int x = left() - 8;
        g.fill(x - 1, 3, x + panelWidth() + 1, height - 3, 0xFF505058);
        g.fill(x, 4, x + panelWidth(), height - 4, 0xFF101014);
        super.extractRenderState(g, mouseX, mouseY, partial);
    }

    @Override
    public void removed() {
        super.removed();
        hub.check();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
