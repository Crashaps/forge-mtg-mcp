#!/usr/bin/env bash
# Copy the installed Forge jar and res/ to .tools/forge. Reads from /mnt/c are too slow to run Forge from there.
# Run again after each Forge update, then scripts/build.sh.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd -P)"
SRC="${FORGE_INSTALL:-/mnt/c/Games/forge-installer-2.0.16}"
DST="$ROOT/.tools/forge"
SRC="$(cd "$SRC" && pwd -P)"
DST="$(realpath -m "$DST")"
if [[ "$DST" != "$ROOT/.tools/forge" ]]; then
    echo "The synchronized cache must stay inside this checkout's .tools/forge directory." >&2
    exit 1
fi
if [[ "$SRC" == "$DST" || "$SRC" == "$DST/"* || "$DST" == "$SRC/"* ]]; then
    echo "Forge source and synchronized cache must be separate directories." >&2
    exit 1
fi
rm -rf "$DST" && mkdir -p "$DST"
if [ -d "$SRC/app" ]; then
    cp -r "$SRC/app" "$DST/app"
else
    cp "$SRC"/forge-gui-desktop-*-jar-with-dependencies.jar "$SRC/build.txt" "$DST/"
fi
cp -r "$SRC/res" "$DST/res"
echo "Synced Forge from $SRC"
