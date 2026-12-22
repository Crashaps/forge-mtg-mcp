# mtg-mcp

Claude plays Magic: The Gathering against the user in Forge. The user hosts a network game in the Forge
window on Windows; this repo's MCP server (`forge`, see `.mcp.json`) joins it as a headless Forge client.

## How it works

- `bridge/src/mtgmcp/` — Java. `McpServer` (stdio JSON-RPC) → `Session` (one connection) → `ClaudeGuiGame`
  (the client's `IGuiGame`: every Forge question becomes a `Decision`) → `Render` (text board).
- `ForgeRuntime` owns the installation and isolated headless profile. `Decks`, `DeckDocument` and
  `CommanderDecks` implement catalog lookup, text-preserving edits and validated saves. `Replays`
  starts `ReplayExport` in a separate Java process for recorded games.
- The client loads the Forge jar at run time, so it must be the **same Forge build** as the host.
  Forge sends serialized Java objects; a different build can fail.
- Live hidden cards are filtered with Forge's own `mayView` rule. Never expose those cards through
  live game tools. Replay tools label recorded data, which may include hand and library names.
- `LiveObserver` reads immutable, perspective-filtered solo observations from `FORGE_DATA/live-observer`
  (override `forge.mcp.observer` / `FORGE_OBSERVER_DIR`). It bypasses `Session`, `ClaudeGuiGame` and
  `Render`; never use network join/wait/action tools to watch solo.

## Setup and update

See `README.md` for native Windows PowerShell 7 setup, configurable installation paths, the deck
tools and replay tools. The fork targets the NeoForge 1.0.58 engine API and the solo observer is
verified with the installed 1.0.59 build. Build-specific
changes and older-build verification limits are in `CHANGELOG.md`.

```
scripts/bootstrap.sh    # project-local JDK 17 + Gson in .tools/ (never the system Java)
scripts/sync-forge.sh   # copy jar + res/ from C:\Games\forge-installer-2.0.16 (reads from /mnt/c are slow)
scripts/build.sh        # compile against .tools/forge
```

Run `sync-forge.sh` and `build.sh` again after each Forge update. A Claude Code restart reloads the server.

## Testing without the user

`scripts/test-host.sh <port> <ai-deck>` hosts a Commander game with the Forge AI in seat 0.
`python3 tests/autoplay.py <port> <deck> [steps]` plays it through the MCP server with a fixed policy.
Logs go to `build/`.

## Playing

1. `forge_decks`, then `forge_connect` with a deck. The host defaults to the Windows side of WSL.
2. Loop: `forge_wait` → read the DECISION → `forge_act` with its number.
3. Read card text with `forge_card` before relying on it.
4. `forge_stops` adds priority stops, e.g. the opponent's END_OF_TURN when holding instants.
   `pass_on_abilities: true` skips the many passes on triggers and activations when you have no responses.
5. Likely Forge 2.0.16 host bug (not yet reproduced on purpose): if the host clicks End Turn and so skips a block declaration against our attack,
   the host crashes at combat damage (NPE in `Combat.assignAttackersDamage`). Ask the host to click OK at blocks.

Prompt answers: `ok`, `cancel`, `undo` (required when cancel means Undo), `card <id>`, `player <index>`, joined with `;`. On a mana payment prompt,
`ok` is Forge's auto-pay. Attackers and blockers: click creatures with `card <id>`, then `ok`.

## Watching solo

Use `forge_watch_sessions` then `forge_watch(session_id)`. Omit `after_seq` for the latest snapshot;
continue with `after_seq=next_seq` for independent event pages and optional waits up to 20 seconds.
The snapshot is current at `snapshot_seq`, even if `more` event pages remain. Respect `gap`,
`first_available_seq`, `stale`, lifecycle status and `capture_error`; none grants control of the game.
Rules for visible cards are included in the snapshot. `forge_card` requires the network session.
Bot hands and library identities remain hidden after game end. Reader regressions run through
`tests/test_observer.py` using isolated files and hidden headless stdio processes.
