package dev.loopmenu.music;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Vanilla's yes-or-no screen on a dark panel, so that it can be read over a wallpaper. */
final class DeleteScreen extends ConfirmScreen implements OurScreen {
    private final Screen parent;
    private MultiLineTextWidget body;

    DeleteScreen(StudioScreen parent, String name, Runnable delete) {
        this(parent, StudioTab.text("delete.title"), StudioTab.text("delete.message", name), delete);
    }

    DeleteScreen(Screen parent, Component title, Component message, Runnable delete) {
        super(yes -> {
            net.minecraft.client.Minecraft.getInstance().gui.setScreen(parent);
            if (yes) delete.run();
        }, title, message, StudioTab.text("delete.confirm"), CommonComponents.GUI_CANCEL);
        this.parent = parent;
    }

    @Override
    public Screen under() {
        return parent;
    }

    @Override
    protected LayoutElement addMessage() {
        LayoutElement element = super.addMessage();
        if (element instanceof MultiLineTextWidget widget) body = widget;
        return element;
    }

    /** Vanilla wraps the text for the window's first size only. */
    @Override
    protected void repositionElements() {
        if (body != null) body.setMaxWidth(width - 50);
        super.repositionElements();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        int x = layout.getX() - 10;
        int y = layout.getY() - 10;
        g.fill(x - 1, y - 1, x + layout.getWidth() + 21, y + layout.getHeight() + 21, 0xFF505058);
        g.fill(x, y, x + layout.getWidth() + 20, y + layout.getHeight() + 20, 0xE0101014);
        super.extractRenderState(g, mouseX, mouseY, partial);
    }
}
