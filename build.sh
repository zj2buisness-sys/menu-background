#!/usr/bin/env bash
# Usage: ./build.sh "<class path>"   (needs JDK 25; README.md says what goes on the class path)
set -e
cd "$(dirname "$0")"
[ -n "$1" ] || { echo "Give the class path as the first argument. See README.md."; exit 1; }
[ ! -e build ] || { echo "Delete the old build folder first."; exit 1; }
V=$(sed -n 's/.*"version": "\([^"]*\)".*/\1/p' res/fabric.mod.json | head -1)
OUT="menu-background-$V+26.2.jar"
mkdir build
javac --release 25 -proc:none -cp "$1" -d build $(find src -name '*.java')
cp -r res/. build/
# The JLayer-based source travels inside the jar.
mkdir -p build/licenses/jlayer-src/dev/loopmenu/music
cp -r src/dev/loopmenu/music/mp3 build/licenses/jlayer-src/dev/loopmenu/music/
jar --create --file "$OUT" -C build .
echo "Built $OUT"
