# mtg-mcp

Play Magic: The Gathering against an LLM in [Forge](https://github.com/Card-Forge/forge).
You host a network game in the Forge window. The LLM joins it through an MCP server that runs a
headless Forge client, so Forge's own rules engine runs the whole game.

The server also searches the installed card catalog, creates and edits Commander decks, and reads
recorded games. Saved decks can be selected when joining a match.

Any LLM client that supports MCP over stdio can use it. The original client was tested with Claude
Code. This fork also supports Codex and native Windows launching.

This is a hobby project, provided as is. I read issues and pull requests when I have free time,
which can take weeks.

## How to play

1. In Forge, open **Online Multiplayer** and host a game. The default port is 36743.
2. Set the game type (for example Commander) and choose your deck. Leave a seat open.
3. Start your MCP client with the `forge` server (see below).
4. Ask the LLM to join your game, and name the deck it plays (a file in your Forge deck folder).
5. When the LLM's seat shows ready, start the game.

The first time you host, Windows can ask if Java may use the network. Allow it on public networks too,
because Windows counts the WSL network as public.

## First-time setup

On Windows, use PowerShell 7 and a JDK with Java 17 or newer. Set the selected installation and JDK
before building. The installation can contain NeoForge's split `app/` jars or a Forge desktop fat jar.
The bridge was verified with NeoForge **1.0.59**. NeoForge **1.0.77** changed the card-ordering API
and requires an updated bridge.

```powershell
$env:FORGE_INSTALL = 'C:\Games\NeoForge'
$env:JAVA_HOME = 'C:\Tools\jdk-21'
.\scripts\build.ps1
.\scripts\run-mcp.ps1
```

For an MCP client on Windows, use `pwsh` as the command and
`-NoLogo -NoProfile -NonInteractive -File <absolute-path>\scripts\run-mcp.ps1` as its arguments.
Pass `FORGE_INSTALL` and `JAVA_HOME` in the server environment. The Windows launcher preserves
the stdio byte streams and keeps its child Java process hidden. `-LogPath` can select a stderr log.

The Linux/WSL setup uses these scripts.

```
scripts/bootstrap.sh    # downloads JDK 17 and Gson into .tools/ — the system Java is not touched
scripts/sync-forge.sh   # copies the Forge jar and res/ from C:\Games\forge-installer-2.0.16
scripts/build.sh        # compiles the client against that Forge build
```

Set `FORGE_INSTALL` to use an installation directly. When using the local synced cache, run
`sync-forge.sh` after an engine update. The client source must match the selected engine API.
See `CHANGELOG.md` for the verified runtime and older-build limits.

## After a Forge update

The client must use the same Forge build as the host. After you update Forge, run:

```
scripts/sync-forge.sh && scripts/build.sh
```

Then restart your MCP client. Set `FORGE_INSTALL` if Forge is in a different folder.
`CHANGELOG.md` lists what changed in the client for each Forge build, and how to check a new one.

## Settings

| Variable | Default | Use |
|---|---|---|
| `FORGE_INSTALL` | `/mnt/c/Games/forge-installer-2.0.16` | Forge folder that `sync-forge.sh` copies |
| `FORGE_DECKS` | `%APPDATA%\Forge\decks` on WSL, else `~/.forge/decks` | deck folder the LLM reads |
| `FORGE_HOST` | the Windows host of WSL | address of the Forge host |
| `JAVA_HOME` | project-local `.tools/jdk`, then the available JDK | Java used to build and run the bridge |
| `FORGE_DATA` | portable install's `datos`, otherwise `~/.forge` | deck/replay data root |
| `FORGE_PROFILE` | `build/profile` from launch scripts | isolated Forge settings and cache |
| `FORGE_REPLAY_FILES` | empty | extra replay files separated by the platform path separator |
| `FORGE_OBSERVER_DIR` | `FORGE_DATA/live-observer` | immutable local solo observations |

Windows scripts also accept `-Install`, `-JavaHome`, `-Data`, `-Decks` and `-Profile` as applicable.
Direct Java launches can use `-Dforge.mcp.install`, `.data`, `.decks` and `.profile`. A direct launch
without a profile creates a temporary owned profile. Installation assets are linked into the
profile, and the user's installed preferences are kept separate.

## Test without a human player

```
scripts/test-host.sh 36800 "<path to AI deck>.dck" &
python3 tests/autoplay.py 36800 "Eldrazi Incursion [M3C] [2024]" 150
```

`test-host.sh` hosts a game with the Forge AI in seat 0. `autoplay.py` joins it and plays with a simple
fixed policy. This tests the connection, not the play. Logs go to `build/`.

## Connect an MCP client

The server speaks MCP over stdio. Its command is `scripts/run-mcp.sh`, with no arguments.

- **Claude Code** reads `.mcp.json` in this folder. Approve the `forge` server when it asks.
- **Other clients**: add a stdio server named `forge` with the absolute path of `scripts/run-mcp.sh` as
  its command. Most clients use the same JSON shape as `.mcp.json`.

`forge_wait` can block for up to 50 seconds. If your client has a shorter tool timeout, pass a smaller
`timeout_seconds`.

## MCP tools

| Tool | Does |
|---|---|
| `forge_decks` | list deck files; optional scoped discovery with filtering and pagination |
| `forge_connect` | join the hosted game with a deck |
| `forge_wait` | wait for the next decision; returns events, chat, board and the decision |
| `forge_act` | answer a decision |
| `forge_state` | the full board |
| `forge_card` | rules text of visible cards |
| `forge_stops` | phases where the LLM wants priority |
| `forge_chat` | send a chat message |
| `forge_game` | concede, next game, quit, disconnect |
| `forge_read_deck` | original deck text, section counts, revision and playable deck ID |
| `forge_search_cards` | installed card names, printings, color identity and rules |
| `forge_preview_commander_deck` | preview creation, cloning or edits through the installed Commander validator |
| `forge_save_commander_deck` | validate and save a Commander deck with revision checking and recovery copies |
| `forge_replays` | list recorded, imported and configured shared games |
| `forge_replay_overview` | recording metadata, winner, elapsed time, turns and decoding coverage |
| `forge_read_replay` | page recorded events and board snapshots, optionally for one turn |
| `forge_watch_sessions` | discover local solo games available for passive observation |
| `forge_watch` | human-visible solo snapshot and an independent cursor over recent observations |

The live game tools show only what a human opponent would see in the Forge window. The client hides cards with
Forge's own visibility rule.

## Watch a local solo game

The Windows observer overlay is verified against NeoForge **1.0.59**. Building it requires a
separate NeoForge source checkout with the matching observer patch, including the patched
`HandLog.java` and `SoloObserver*.java`. The MCP repository includes the reader and the
build and install scripts. Point `-NeoSource` at the patched checkout in PowerShell 7.

```powershell
.\scripts\build-solo-observer.ps1 -Install 'C:\Games\NeoForge' -JavaHome 'C:\Tools\jdk-21' -NeoSource '..\NeoForgeGit'
.\scripts\install-solo-observer.ps1 -Install 'C:\Games\NeoForge'
```

The installer backs up the launcher configuration outside the repository, prepends a
versioned observer JAR and sets `neo.liveObserverDir`. The original `neo.jar` stays unchanged.
It verifies the exact engine/bundle hashes and refuses an unsupported hook version. Existing
processes continue unchanged; restart NeoForge normally to activate it and reload the MCP
connection to discover the new tools. After a game update, recheck/rebuild the overlay against
that installation. `install-solo-observer.ps1 -Install <path> -Uninstall` removes its launcher
entries; restart again to use the original classes. Versioned bundles are retained for rollback.

With the NeoForge solo observer installed and enabled, start a normal solo match against the AI.
Call `forge_watch_sessions`, then `forge_watch` with its `session_id`. Watching does not join the
game, submit a deck, answer a prompt or pass priority. The network tools `forge_connect`,
`forge_wait`, `forge_act` and `forge_card` serve the separate network-player session. Observer
snapshots include visible card rules; use `forge_search_cards` for catalog lookup.

The producer writes perspective-filtered observations under `FORGE_DATA/live-observer` by default.
Set `FORGE_OBSERVER_DIR` or Java property `forge.mcp.observer` to select another observer directory.
The producer's opt-in `neo.liveObserverDir` must point to the same directory. Only the selected
original human's hand and permitted public information are available; bot hands and all library
identities remain hidden, including after the game.

Omit `after_seq` for the latest snapshot without event history. For subsequent calls, pass the
previous `next_seq`. `limit` defaults to 40 and accepts 1–100; `timeout_seconds` defaults to zero
and accepts 0–20. Each caller has an independent cursor. `snapshot_seq` identifies the current
snapshot, which can be ahead of a limited event page. Continue while `more` is true. `gap: true`
and `first_available_seq` explicitly report events evicted from the producer's bounded ring.
Future cursors fail; a new match receives a new session ID.

Healthy quiet games publish heartbeats. A heartbeat older than 15 seconds sets `stale: true`;
this checks the exporter, while `updated_at` shows the last state capture. It does not prove the
engine has advanced: a hung engine abandoned through the emergency UI watchdog can retain its
last running state until a new table, garbage collection or process shutdown retires the observer.
the last snapshot remains available. `finished`, `closed` and optional `capture_error` are
reported separately. Long polling returns promptly for those states. Malformed, unsupported,
oversized or unsafe-path files fail with bounded errors; discovery skips them with an invalid
file count. Both tools return JSON text and `structuredContent` and never write observation files.

The producer uses a 256-event ring. `snapshot.truncated` flags projection limits; `capture_error`
reports a stopped export. These are observations rather than input prompts: watching does not
pause the game or guarantee a coaching response before the player proceeds.

## Build a Commander deck

Use `forge_decks` with `scope: "my"`, `"precon"` or `"all"` for structured discovery. The original
call with only `format` still returns its filename list. Expanded discovery accepts `query`,
`offset` and `limit`, and returns stable IDs such as `commander/My Deck.dck` or `precon/Example.dck`.

Search unfamiliar cards and exact printings with `forge_search_cards`. Card rows contain `section`
(`Commander`, `Main` or `Sideboard`), `name` and `quantity`. Optional `printing` is a Forge suffix
such as `WHO|[4]`. A trailing `+` in the name requests a foil.

Preview and save take the same operation fields.

- `mode: "create"` takes a new `name` and complete `cards` array.
- `mode: "clone"` takes a source `deck_id`, a new `name` and optional `edits`.
- `mode: "update"` takes a saved Commander `deck_id`, current `revision` and ordered `edits`.
  Each edit uses `action: "add"` or `"remove"` plus the card fields. Remove and add to swap cards.

Preview returns validation issues and the proposed diff without changing saved decks. Validation
uses the installed card catalog, Commander rules and banned list. Unknown names or unavailable
requested printings are reported. Updates retain untouched metadata, extra sections and printing
rows, including foil distinctions.

Save writes under the configured deck root's `commander/` folder. Updates require the SHA-256
revision returned by `forge_read_deck` or preview. Cooperating MCP writers use an operating-system
lock. Recovery copies go under the data root's `.forge-mcp/deck-backups/`. Revision checking also
detects external edits observed before commit. Use the returned `lobby_deck` with `forge_connect`.
A match keeps its already loaded deck until the deck is loaded again.

## Read a replay

Find an ID with `forge_replays`, inspect `forge_replay_overview`, then page `forge_read_replay`
with `offset` and `limit`. `turn` selects a global turn, including extra turns. `turn: 0` selects
opening events. Continue with `next_offset` using the same turn selection.

Replay decoding runs in a child Java process owned by this MCP, using the selected engine's
classes. Its separate profile and global state keep it independent of the live player's state.
Recorded data can include names in hands and libraries. Replay tools label that information.
Live tools continue to apply Forge's player-visibility rules.

FRP1 format 2 is supported. Serialized replay data may require its matching engine build. A `GIT`
header alone does not identify that build. Results identify the chosen runtime and decoding
coverage. Corrupt or truncated frames fail explicitly. An intact recording that stopped before
the result has `complete_recording: false` and a warning. Input is limited to 64 MiB, decoded output
to 16 MiB, and each decode to 45 seconds.

## Integration checks

Build first, set `FORGE_INSTALL`, `FORGE_TEST_JAVA` and an external `FORGE_TEST_LOG_DIR`, then run
the stdio regression suite.

```text
python -B -m unittest discover -s tests -p "test_*.py" -v
```

`FORGE_TEST_REPLAY` supplies a compatible complete recording for decoder checks.
`FORGE_TEST_INCOMPLETE_REPLAY` additionally checks an intact recording without an outcome.
The private-game smoke requires
`FORGE_TEST_SERVER_CLASSES` containing the test-only loopback server overlay. The tests use temporary
data and profiles, an ephemeral loopback port, and remove their resource links before cleanup.
Unavailable runtime prerequisites are reported as skipped tests. Set the optional fixtures to
exercise replay and live-game isolation before a release.

Observer checks are `tests/test_observer.py`, `test_observer_install.py` and
`test_observer_engine.py`. The real-engine integration also needs `FORGE_TEST_SOLO_CLASSES`
containing the compiled sibling `SoloObserverCheck` fixture. Run fixtures only with isolated
data/assets roots; NeoPortable writes profile settings beneath its assets directory. Link that
temporary root's `res` to the installation resources and unlink it before cleanup.

## Licence

GPL-3.0, the same licence as Forge, which the client loads at run time. See `LICENSE`.
