package dev.loopmenu.music;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Decisions with no Minecraft types, so they can be unit tested. */
final class MenuLogic {
    /** VANILLA: Minecraft's other menus, on which the wallpaper is optional. */
    enum ScreenKind { TITLE, OURS, VANILLA, OTHER }

    record Rect(int x, int y, int w, int h) {
        boolean overlaps(Rect o) {
            return x < o.x + o.w && o.x < x + w && y < o.y + o.h && o.y < y + h;
        }
    }

    private static final Pattern VIDEO = Pattern.compile("\\.(?:mp4|m4v|webm|mov|mkv|avi|wmv|flv|gifv|mpe?g|3gp|ts)$", Pattern.CASE_INSENSITIVE);

    private MenuLogic() {}

    /** True while the main menu "belongs" to our song, which also means vanilla menu music is held off. */
    static boolean ownsMenu(boolean enabled, ScreenKind screen, boolean worldLoaded, boolean overlayShown) {
        return enabled && (screen == ScreenKind.TITLE || screen == ScreenKind.OURS) && !worldLoaded && !overlayShown;
    }

    static boolean showsWallpaper(ScreenKind screen, boolean worldLoaded, boolean allMenus) {
        return !worldLoaded && screen != ScreenKind.OTHER && (allMenus || screen != ScreenKind.VANILLA);
    }

    static boolean shouldPlay(boolean ownsMenu, boolean pauseWhenUnfocused, boolean windowActive) {
        return ownsMenu && (windowActive || !pauseWhenUnfocused);
    }

    static boolean isVideo(String fileName) {
        return VIDEO.matcher(fileName).find();
    }

    /** 4:21 or 1:02:03; empty when the length is not known. */
    static String length(double seconds) {
        if (!(seconds > 0) || seconds > 1e7) return "";
        long s = Math.max(1, Math.round(seconds));
        return s < 3600 ? String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
            : String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
    }

    static float effectiveVolume(double slider, float master) {
        double m = Float.isFinite(master) ? Math.clamp(master, 0f, 1f) : 1.0;
        return (float) (Math.clamp(slider, 0.0, 1.0) * m);
    }

    /** First free corner for the title screen button: top right, top left, then the bottom ones above the text line. */
    static Rect placeButton(int screenW, int screenH, int size, List<Rect> taken) {
        int m = 4;
        int right = Math.max(0, screenW - size - m);
        int bottom = Math.max(0, screenH - size - 14);
        Rect[] spots = {
            new Rect(right, m, size, size), new Rect(m, m, size, size),
            new Rect(right, bottom, size, size), new Rect(m, bottom, size, size)
        };
        for (Rect r : spots) {
            if (taken.stream().noneMatch(r::overlaps)) return r;
        }
        return spots[0];
    }
}
