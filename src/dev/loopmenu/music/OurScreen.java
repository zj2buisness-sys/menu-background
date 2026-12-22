package dev.loopmenu.music;

/** Marks this mod's own screens: the chosen song keeps playing and the wallpaper stays visible on them. */
interface OurScreen {
    /** The screen this one goes back to, if that is one of ours, or null. */
    default net.minecraft.client.gui.screens.Screen under() {
        return null;
    }
}
