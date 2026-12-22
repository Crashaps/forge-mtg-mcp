# Changelog

The client compiles against one Forge build and must match the host's build. Each entry names the
Forge build, its commit, and what the client had to change for it.

## Passive solo observation

Verified with installed NeoForge 1.0.59 / Forge 2.0.17-SNAPSHOT. The small source overlay
preserves the original neo.jar and uses a HandLog hook proved byte-identical before modification.
PowerShell build/install scripts pin compatibility, back up configuration, and support removal.

Adds `forge_watch_sessions` and `forge_watch` for local human-versus-AI games with the NeoForge
solo observer enabled. The read-only file consumer uses strict versioned DTO validation, bounded
event pages, independent cursors, gap reporting, heartbeat staleness and cancellable waits. It
never joins a network lobby or submits game input. Bot hands and library identities remain hidden;
replay tools retain their separate recorded-data semantics. Existing network tools are unchanged.

## Fork integration for NeoForge 1.0.58 / Forge 2.0.17-SNAPSHOT

The fork adds native Windows build/run scripts, portable split-jar loading, and an isolated headless
profile. Modern selection and reveal callbacks replace the removed `setSelectables`,
`clearSelectables` and `updateRevealedCards` APIs. The headless interface supplies `getUserAgent`.
Pool mana can be selected with `mana W`, `mana U`, `mana B`, `mana R`, `mana G` or `mana C` during
a payment prompt. NeoForge fingerprint exchange is optional when running generic Forge.

The nine gameplay tools are joined by card search, Commander deck read/preview/save, and replay
discovery/overview/read. Original `forge_decks` calls retain their text output. Optional scoped
discovery and the new tools return structured data with JSON text. Saves validate exact printings,
retain untouched deck text, check revisions and keep recovery copies. Replay decoding uses a child
JVM and reports byte/event coverage, global turns and the selected runtime identity.

This source targets the newer Forge API. The historical 2.0.16 build below requires its older
callbacks and has not been certified with this source. Linux/WSL scripts retain the supported
installation/classpath layouts, with platform execution reported separately from the Windows checks.

## Forge 2.0.16-SNAPSHOT, build 2026-10-15 (commit `0b0f7ec`)

705 Forge commits after the 2.0.15 build. The ones that touch the client are in `IGuiGame`,
`AbstractGuiGame` and `CardView`, mostly from Forge's netplay work (#12023, #12056, #12091, #12205).

**Forge API changes that broke the build**

| 2.0.15 | 2.0.16 | Client change |
|---|---|---|
| `IGuiGame.openZones(...)` returned `PlayerZoneUpdates` | `default void openZones(...)` with one argument fewer | override removed |
| `IGuiGame.restoreOldZones`, `tempShowZones`, `hideZones` | removed (zone display moved to the client, #12023) | overrides removed |
| `IGuiGame.getGamestate()` | removed | override removed |
| `CardView.hasBackSide()`, `getBackSideName()` | removed | `forge_card` uses `hasAlternateState()` and `getAlternateState().getName()` |

Many `IGuiGame` display callbacks, for example `updatePhase`, `updateStack` and `showManaPool`, are now
`default` methods. The client still overrides them, which is allowed.

**Fixes that 2.0.16 made possible**

- `AbstractGuiGame.awaitNextInput()` was `final` in 2.0.15 and is not `final` in 2.0.16. Forge now builds
  the "Waiting for …" prompt on the client (#12205). Its timer could show disabled buttons over a prompt that
  had just arrived, so the client looked as if nothing was asked. The client now overrides `awaitNextInput()`
  with an empty method.
- A race in `ClaudeGuiGame.answer`: the server can send the next prompt while an answer is still
  being applied. The client marked that new prompt as answered too, and `forge_wait` then waited forever.
  Now only the prompt version that was answered is marked.

**Other**

- `scripts/run-mcp.sh` appends the server's stderr to `build/mcp-live.log`. Read it when a game hangs.
- The default Forge folder is now `C:\Games\forge-installer-2.0.16`.

**Not used yet:** 2.0.16 adds `setSelectableTargets` and `pickStackItem` to `AbstractGuiGame`, for
targets that are players or stack items. The client may need them for spells that target a spell.

## Forge 2.0.15-SNAPSHOT, build 2026-08-14 (commit `0aa78d4`)

First version. The headless network client, the MCP tools, the test host and the autoplay test.

## How to check a new Forge build

1. `scripts/sync-forge.sh && scripts/build.sh`. Compile errors show the API changes that matter.
2. Read the build commit in the first lines of `CHANGES.txt` in the Forge folder.
3. List the Forge commits between the old and new build that touch the client's API:
   `git log --oneline <old>..<new> -- forge-gui/src/main/java/forge/gamemodes/net forge-gui/src/main/java/forge/gui/interfaces/IGuiGame.java`
4. Run the autoplay test (see `README.md`) before a game with a person.
5. Add an entry here.
