package dev.loopmenu.music;

/** What the hub says about itself. {@code termsVersion} goes back with an upload, once the player has agreed to those terms. */
record HubInfo(String name, long maxWallpaperBytes, long maxSongBytes, boolean uploadsOpen, String termsVersion) {}
