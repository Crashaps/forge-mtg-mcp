#!/usr/bin/env bash
# Compile the bridge against the installed Forge jar.
set -euo pipefail
source "$(dirname "$0")/env.sh"
mkdir -p "$ROOT/build/classes"
mapfile -t sources < <(find "$ROOT/bridge/src" -name '*.java' -print)
"$JAVAC" --release 17 -encoding UTF-8 -cp "$CP" -d "$ROOT/build/classes" "${sources[@]}"
echo "Built against $FORGE_HOME" >&2
