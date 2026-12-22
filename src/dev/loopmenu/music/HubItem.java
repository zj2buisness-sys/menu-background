package dev.loopmenu.music;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

/**
 * One thing on the hub. All text is cleaned and all numbers are checked, but what it says is still only the uploader's
 * word. {@code status} and {@code reason} are for the player's own items and "" elsewhere. Null where noted.
 */
record HubItem(String id, String type, String title, String author, UUID authorUuid /*or null*/, Instant createdAt /*or null*/,
               int downloads, String status, String reason, URI thumb /*or null*/, Picture wallpaper /*or null*/,
               Sound song /*or null*/, Setup preset /*or null*/) {
    static final String WALLPAPER = "wallpaper";
    static final String SONG = "song";
    static final String PRESET = "preset";

    record Picture(URI url, long size, String sha256, String ext, int width, int height) {}

    record Sound(URI url, long size, String sha256, String ext, double seconds, String title, String artist) {}

    /** What a preset adds to its files. {@code songHint} (or null) names a song that is not on the hub. */
    record Setup(double speed, Fit fit, SongHint songHint) {}

    /** Bytes to download, all files together. */
    long size() { return (wallpaper == null ? 0 : wallpaper.size) + (song == null ? 0 : song.size); }
}
