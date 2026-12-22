package dev.loopmenu.music;

import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Util;

/** One tab of the studio. Its widgets exist only while it is shown; the object keeps the rest between visits. */
abstract class StudioTab {
    final StudioScreen studio;
    final Font font;

    StudioTab(StudioScreen studio) {
        this.studio = studio;
        this.font = studio.getFont();
    }

    static Component text(String key, Object... args) {
        return Component.translatable("loopmenumusic." + key, args);
    }

    static Component red(Component c) {
        return c.copy().withStyle(ChatFormatting.RED);
    }

    static Component yellow(Component c) {
        return c.copy().withStyle(ChatFormatting.YELLOW);
    }

    static Tooltip tip(String key) {
        return Tooltip.create(text(key + ".tooltip"));
    }

    /** Adds this tab's widgets, apart from the ones in {@link #footer()}. */
    abstract void build();

    /** Places them in the area between the status line and the bottom buttons. Also runs on resize. */
    abstract void layout(int x, int y, int width, int height);

    /** New buttons for the bottom row, left of Done. */
    abstract List<Button> footer();

    void tick() {}

    /** Shown in the status line when nothing more urgent is there, or null. */
    abstract Component notice();

    /** The quiet text in the status line when there is nothing to say. */
    abstract Component hint();

    /** What the wrong song state is, as far as the player needs to know it, or null. */
    static Component songNotice() {
        return MenuMusicClient.settings().enabled() ? null : yellow(text("songs.off"));
    }

    final List<Button> folderButtons(java.nio.file.Path folder, String tooltip) {
        return List.of(
            Button.builder(text("open"), b -> openFolder(folder)).tooltip(tip(tooltip)).build(),
            Button.builder(text("refresh"), b -> studio.rescan()).build());
    }

    private void openFolder(java.nio.file.Path folder) {
        try {
            java.nio.file.Files.createDirectories(folder);
            Util.getPlatform().openPath(folder);
        } catch (java.io.IOException | RuntimeException e) {
            studio.say(red(text("openFailed")), 0);
        }
    }

    static String shorten(Font font, String text, int maxWidth) {
        if (font.width(text) <= maxWidth) return text;
        return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width("..."))).stripTrailing() + "...";
    }
}
