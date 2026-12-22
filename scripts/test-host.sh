#!/usr/bin/env bash
# Host a test Commander game: Forge AI in seat 0, seat 1 open. Usage: test-host.sh <port> <ai-deck>
set -euo pipefail
source "$(dirname "$0")/env.sh"
export FORGE_PROFILE="${FORGE_PROFILE:-$ROOT/build/test-profile}"
exec "$JAVA" -Djava.awt.headless=true -Xmx2g -cp "$CP" mtgmcp.TestHost "$@"
