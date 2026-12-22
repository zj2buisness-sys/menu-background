package dev.loopmenu.music;

import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Asks for a preset's name. */
final class NameScreen extends Screen implements OurScreen {
    private static final int W = 220;
    private final StudioScreen parent;
    private final Consumer<String> done;
    /** Saving under a name that exists replaces that preset, which is worth saying first. */
    private final boolean replaces;
    private String name;
    private EditBox box;
    private Button save;
    private StringWidget note;

    NameScreen(StudioScreen parent, Component title, String name, boolean replaces, Consumer<String> done) {
        super(title);
        this.parent = parent;
        this.name = Preset.cleanName(name);
        this.replaces = replaces;
        this.done = done;
    }

    @Override
    public Screen under() {
        return parent;
    }

    @Override
    protected void init() {
        int x = (width - W) / 2;
        int y = height / 2 - 40;
        StringWidget heading = addRenderableOnly(new StringWidget(title, font));
        heading.setPosition((width - heading.getWidth()) / 2, y);
        box = new EditBox(font, x, y + 16, W, 20, title);
        box.setMaxLength(Preset.MAX_NAME);
        box.setValue(name);
        box.setResponder(typed -> {
            name = typed;
            check();
        });
        addRenderableWidget(box);
        note = addRenderableOnly(new StringWidget(Component.empty(), font));
        note.setPosition(x, y + 40);
        save = addRenderableWidget(Button.builder(StudioTab.text("save.confirm"), b -> submit())
            .bounds(x, y + 56, W / 2 - 2, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
            .bounds(x + W / 2 + 2, y + 56, W / 2 - 2, 20).build());
        check();
    }

    @Override
    protected void repositionElements() {
        rebuildWidgets();
    }

    @Override
    protected void setInitialFocus() {
        setInitialFocus(box);
    }

    private void check() {
        String clean = Preset.cleanName(name);
        save.active = !clean.isEmpty();
        boolean taken = replaces && MenuMusicClient.presets().overwrites(clean) != null;
        note.setMessage(taken ? StudioTab.text("save.replaces").copy().withStyle(ChatFormatting.YELLOW) : Component.empty());
        note.setMaxWidth(W, StringWidget.TextOverflow.SCROLLING);
    }

    private void submit() {
        if (!save.active) return;
        minecraft.gui.setScreen(parent);
        done.accept(name);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isConfirmation() && getFocused() == box) {
            submit();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partial) {
        int x = (width - W) / 2;
        int y = height / 2 - 40;
        g.fill(x - 11, y - 11, x + W + 11, y + 87, 0xFF505058);
        g.fill(x - 10, y - 10, x + W + 10, y + 86, 0xE0101014);
        super.extractRenderState(g, mouseX, mouseY, partial);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }
}
