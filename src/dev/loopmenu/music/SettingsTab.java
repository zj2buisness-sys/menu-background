package dev.loopmenu.music;

import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Every change goes straight into the shared settings, which the client tick applies. */
final class SettingsTab extends StudioTab {
    private static final int ROW = 22;

    private StringWidget preset;
    private StringWidget parts;
    private Button enabled;
    private Button unfocused;
    private Button allMenus;
    private StepSlider volume;
    private StepSlider speed;
    private StepSlider dim;

    SettingsTab(StudioScreen studio) {
        super(studio);
    }

    @Override
    void build() {
        MusicSettings s = MenuMusicClient.settings();
        preset = studio.add(new StringWidget(Component.empty(), font));
        parts = studio.add(new StringWidget(Component.empty(), font));
        enabled = toggle("enabled", s::enabled, s::setEnabled);
        volume = studio.add(new StepSlider(0, 1, 0.01, s.volume(), s::setVolume, v -> percent("volume", v)));
        volume.setTooltip(tip("volume"));
        speed = studio.add(new StepSlider(MusicSettings.MIN_SPEED, MusicSettings.MAX_SPEED, 0.05, s.speed(), s::setSpeed,
            v -> CommonComponents.optionNameValue(text("speed"), Component.literal(String.format(Locale.ROOT, "%.2fx", v)))));
        speed.setTooltip(tip("speed"));
        unfocused = toggle("unfocused", s::pauseWhenUnfocused, s::setPauseWhenUnfocused);
        allMenus = toggle("allMenus", s::allMenus, s::setAllMenus);
        dim = studio.add(new StepSlider(0, 1, 0.01, s.dim(), s::setDim, v -> percent("dim", v)));
        dim.setTooltip(tip("dim"));
        tick();
    }

    private Button toggle(String key, BooleanSupplier now, Consumer<Boolean> set) {
        return studio.add(Button.builder(onOff(key, now.getAsBoolean()), b -> {
            set.accept(!now.getAsBoolean());
            b.setMessage(onOff(key, now.getAsBoolean()));
            MenuMusicClient.save();
        }).tooltip(tip(key)).build());
    }

    private static Component onOff(String key, boolean on) {
        return CommonComponents.optionStatus(text(key), on);
    }

    private static Component percent(String key, double v) {
        return CommonComponents.optionNameValue(text(key), Component.literal(Math.round(v * 100) + "%"));
    }

    @Override
    void layout(int x, int y, int width, int height) {
        int w = Math.min(240, width - 16);
        int left = x + (width - w) / 2;
        int top = y + Math.max(0, (height - 26 - 6 * ROW) / 3);
        label(preset, preset.getMessage(), x, width, top);
        label(parts, parts.getMessage(), x, width, top + 12);
        top += 26;
        for (var widget : List.of(enabled, volume, speed, unfocused, allMenus, dim)) {
            widget.setRectangle(w, 20, left, top);
            top += ROW;
        }
    }

    private static void label(StringWidget label, Component text, int x, int width, int y) {
        label.setMessage(text);
        label.setMaxWidth(width - 16, StringWidget.TextOverflow.SCROLLING);
        label.setPosition(x + (width - label.getWidth()) / 2, y);
    }

    @Override
    List<Button> footer() {
        return List.of(Button.builder(text("reset"), b -> {
            MusicSettings s = MenuMusicClient.settings();
            s.reset();
            enabled.setMessage(onOff("enabled", s.enabled()));
            unfocused.setMessage(onOff("unfocused", s.pauseWhenUnfocused()));
            allMenus.setMessage(onOff("allMenus", s.allMenus()));
            volume.show(s.volume());
            speed.show(s.speed());
            dim.show(s.dim());
            MenuMusicClient.save();
        }).tooltip(tip("reset")).build());
    }

    @Override
    void tick() {
        Preset p = MenuMusicClient.activePreset();
        Component name = p == null ? text("preset.custom") : Component.literal(p.name());
        Component line = CommonComponents.optionNameValue(text("preset"), name);
        Wallpaper w = MenuMusicClient.currentWallpaper();
        Component both = text("preset.parts", w == Wallpaper.NONE ? text("wallpapers.none") : w.name(),
            MenuMusicClient.currentSong().title()).copy().withStyle(ChatFormatting.GRAY);
        if (line.equals(preset.getMessage()) && both.equals(parts.getMessage())) return;
        int panel = StudioScreen.panelWidth(studio.width);
        label(preset, line, 0, panel, preset.getY());
        label(parts, both, 0, panel, parts.getY());
    }

    @Override
    Component notice() {
        return MenuMusicClient.anyProblem();
    }

    @Override
    Component hint() {
        return Component.empty();
    }
}
