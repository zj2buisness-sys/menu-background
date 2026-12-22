# Menu Background

A client-side Fabric mod for Minecraft 26.2. Pick a wallpaper (GIF, PNG or JPG) and a song (MP3 or OGG) for the main menu, save the pair as a preset, and switch with one click.

## Install

Put the jar in your `mods` folder. You need Fabric Loader and Fabric API. Mod Menu is optional.

## The hub

You can browse wallpapers, songs and presets that other players shared. Uploads are reviewed before they appear. The mod sends your Minecraft name and player ID to the hub only if you sign in to share something. It never sends your password or login token.

Hub: https://loopmenu-hub.menubackground.workers.dev

## Build

You need JDK 25. There is no Gradle project; `build.sh` calls `javac` directly:

    ./build.sh "<class path>"

The class path needs the Minecraft 26.2 client jar and its libraries, Fabric Loader, the Fabric API modules and Mod Menu, separated by `:` (`;` in Git Bash on Windows).

## Use of AI

The code and in-game text were written with Claude (AI). The "Note Block" wallpaper is AI art, and the note block version of the song was arranged with AI.

## License and credits

- Code: LGPL-2.1-or-later, see `LICENSE`.
- MP3 decoding (`src/dev/loopmenu/music/mp3`) is based on JLayer, LGPL.
- The bundled song, `res/assets/loopmenumusic/song.ogg`, was made by a friend and is not covered by the code license. Please don't reuse it without permission.

Not an official Minecraft product. Not approved by or associated with Mojang or Microsoft.
