package dev.loopmenu.music;

/**
 * What a download put on this computer; null for what the item does not have. If {@code wanted} is not null, the preset
 * plays the built-in song until the player adds this song; {@link SongHints} then puts it in.
 */
record Downloaded(HubItem item, Wallpaper wallpaper, Song song, Preset preset, SongHint wanted) {}
