package dev.loopmenu.music;

/** An open song that repeats forever. Used by one thread at a time. */
interface LoopSource extends SongPlayer.Source, AutoCloseable {
    /** Releases the file. Safe to call more than once. */
    @Override
    void close();
}
