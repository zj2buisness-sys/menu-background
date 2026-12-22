package dev.loopmenu.music;

/** Names a song that a downloaded preset wants and the player has to add. */
record SongHint(String title, String artist, double seconds) {
    static SongHint of(Song s) { return new SongHint(s.title(), s.artist(), s.seconds()); }

    /** As in "Title by Artist". */
    String text() { return artist.isEmpty() ? title : title + " by " + artist; }
}
