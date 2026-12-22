package dev.loopmenu.music;

import java.util.List;

/** One page of the gallery; pages count from 1. */
record HubPage(List<HubItem> items, int page, int pages) {}
