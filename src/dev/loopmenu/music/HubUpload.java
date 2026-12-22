package dev.loopmenu.music;

/**
 * What the player wants to share. {@code wallpaper} and {@code song} (or null) are the files to send. {@code ownWork}:
 * the player ticked that these files are their own or shared with permission.
 */
record HubUpload(String type, String title, Wallpaper wallpaper, Song song, double speed, Fit fit, SongHint songHint,
                 String termsVersion, boolean ownWork) {
    static HubUpload wallpaper(String title, Wallpaper w, String termsVersion, boolean ownWork) {
        return new HubUpload(HubItem.WALLPAPER, title, w, null, 1, Fit.FILL, null, termsVersion, ownWork);
    }

    static HubUpload song(String title, Song s, String termsVersion, boolean ownWork) {
        return new HubUpload(HubItem.SONG, title, null, s, 1, Fit.FILL, null, termsVersion, ownWork);
    }

    /** {@code withSong} false: only the song's name goes along, and other players add their own copy. */
    static HubUpload preset(String title, Preset p, Wallpaper w, Song s, boolean withSong, String termsVersion, boolean ownWork) {
        boolean send = withSong && s.file() != null;
        return new HubUpload(HubItem.PRESET, title, w, send ? s : null, p.speed(), p.fit(), send ? null : SongHint.of(s),
            termsVersion, ownWork);
    }
}
