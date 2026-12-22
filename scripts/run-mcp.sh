#!/usr/bin/env bash
# Start the Forge MCP server on stdio. Claude Code runs this from .mcp.json.
set -euo pipefail
source "$(dirname "$0")/env.sh"
mkdir -p "$ROOT/build"
# In WSL NAT mode, the Windows host is the default gateway.
if [ -z "${FORGE_HOST:-}" ] && [ -n "${WSL_DISTRO_NAME:-}" ]; then
    export FORGE_HOST="$(ip route show default | awk '{print $3; exit}')"
fi
# The Windows Forge keeps its decks in %APPDATA%\Forge\decks.
if [ -z "${FORGE_DECKS:-}" ] && [ -n "${WSL_DISTRO_NAME:-}" ] && command -v cmd.exe > /dev/null; then
    appdata="$(cd /mnt/c && cmd.exe /c 'echo %APPDATA%' 2> /dev/null | tr -d '\r')"
    [ -n "$appdata" ] && export FORGE_DECKS="$(wslpath "$appdata")/Forge/decks"
fi
export FORGE_PROFILE="${FORGE_PROFILE:-$ROOT/build/profile}"
exec "$JAVA" -Djava.awt.headless=true -Xmx2g -cp "$CP" mtgmcp.McpServer 2>>"${MCP_LOG:-$ROOT/build/mcp-live.log}"
