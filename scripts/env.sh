# Shared paths. Source this file; do not run it.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FORGE_HOME="${FORGE_HOME:-${FORGE_INSTALL:-$ROOT/.tools/forge}}"
export FORGE_INSTALL="$FORGE_HOME"
JAVA_HOME="${JAVA_HOME:-$ROOT/.tools/jdk}"
JAVA="${JAVA:-$JAVA_HOME/bin/java}"
JAVAC="${JAVAC:-$JAVA_HOME/bin/javac}"
[ -x "$JAVA" ] || JAVA="$(command -v java)"
[ -x "$JAVAC" ] || JAVAC="$(command -v javac)"
if [ -d "$FORGE_HOME/app" ]; then
    CP="$FORGE_HOME/app/*:${MCP_CLASSES:-$ROOT/build/classes}"
else
    FORGE_JAR="$(find "$FORGE_HOME" -maxdepth 1 -name 'forge-gui-desktop-*-jar-with-dependencies.jar' -print -quit)"
    [ -n "$FORGE_JAR" ] || { echo "Set FORGE_INSTALL to a Forge or NeoForge installation." >&2; return 1; }
    CP="$FORGE_JAR:$ROOT/.tools/lib/*:${MCP_CLASSES:-$ROOT/build/classes}"
fi
