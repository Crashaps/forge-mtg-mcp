"""Exercise saved decks and gameplay through a loopback-only Forge host."""

import concurrent.futures
import os
import re
import shutil
import socket
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

from mcp_test import ROOT, INSTALL, JAVA, LOGS, NO_WINDOW, Mcp, options, classpath, require_runtime, cleanup_workspace

PLUNDER = "Plunder the Graves [CMA] [2017].dck"


class LobbyTests(unittest.TestCase):
    def setUp(self):
        require_runtime()
        override = os.environ.get("FORGE_TEST_SERVER_CLASSES")
        if not override or not Path(override).is_dir():
            self.skipTest("Set FORGE_TEST_SERVER_CLASSES to the loopback-only test server overlay.")
        self.overlay = Path(override)
        self.workspace = tempfile.TemporaryDirectory(prefix="forge-lobby-")
        self.addCleanup(self.workspace.cleanup)
        self.addCleanup(cleanup_workspace, self.workspace.name)
        self.root = Path(self.workspace.name)
        self.data = self.root / "data"
        (self.data / "decks/commander").mkdir(parents=True)
        self.mcp = Mcp(self.data, self.root / "client-profile", "lobby-client")
        self.addCleanup(self.mcp.close)

    def host(self, deck):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        LOGS.mkdir(parents=True, exist_ok=True)
        log_path = LOGS / f"lobby-host-{time.time_ns()}.log"
        handle = log_path.open("w", encoding="utf-8")
        self.addCleanup(handle.close)
        arguments = options(self.data, self.root / "host-profile")
        index = arguments.index("-cp")
        arguments[index + 1] = str(self.overlay) + os.pathsep + classpath()
        process = subprocess.Popen([str(JAVA), *arguments, "mtgmcp.TestHost", str(port), str(deck)],
            cwd=self.root, stdin=subprocess.DEVNULL, stdout=handle, stderr=subprocess.STDOUT,
            creationflags=NO_WINDOW)
        def finish():
            process.terminate()
            process.wait(timeout=10)
        self.addCleanup(finish)
        deadline = time.monotonic() + 40
        while "TestHost listening on port" not in log_path.read_text(encoding="utf-8", errors="replace"):
            if process.poll() is not None or time.monotonic() > deadline:
                self.fail("Host failed: " + log_path.read_text(encoding="utf-8", errors="replace")[-3000:])
            time.sleep(0.1)
        return port, log_path

    def test_created_edited_deck_loads_and_seats(self):
        created = self.mcp.data("forge_save_commander_deck", mode="clone",
            deck_id="precon/" + PLUNDER, name="MCP Loopback Commander")
        edited = self.mcp.data("forge_save_commander_deck", mode="update",
            deck_id=created["deck_id"], revision=created["revision"], edits=[
                {"action": "remove", "section": "Main", "name": "Satyr Wayfinder", "quantity": 1},
                {"action": "add", "section": "Main", "name": "Elvish Visionary", "quantity": 1},
            ])
        # The picker path is independent of the MCP's text reader and the network loader.
        classes = self.root / "storage-test-classes"
        classes.mkdir()
        javac = JAVA.with_name("javac.exe" if os.name == "nt" else "javac")
        compile_result = subprocess.run([str(javac), "--release", "17", "-cp", classpath(), "-d", str(classes),
            str(ROOT / "tests/java/mtgmcp/DeckStorageRegression.java")], capture_output=True,
            text=True, encoding="utf-8", creationflags=NO_WINDOW)
        self.assertEqual(compile_result.returncode, 0, compile_result.stderr)
        command = options(self.data, self.root / "storage-profile")
        index = command.index("-cp")
        command[index + 1] = str(classes) + os.pathsep + classpath()
        storage = subprocess.run([str(JAVA), *command, "mtgmcp.DeckStorageRegression",
            str(self.data / "decks/commander"), "MCP Loopback Commander", "Meren of Clan Nel Toth",
            "Elvish Visionary", "Satyr Wayfinder"], capture_output=True, text=True,
            encoding="utf-8", creationflags=NO_WINDOW, timeout=45)
        (LOGS / f"deck-storage-{time.time_ns()}.log").write_text(storage.stdout + storage.stderr, encoding="utf-8")
        self.assertEqual(storage.returncode, 0, storage.stdout + storage.stderr)
        self.assertIn("PASS:", storage.stdout)
        path = self.data / "decks" / created["deck_id"]
        path.write_bytes(b"\xef\xbb\xbf" + path.read_bytes())
        source = self.mcp.data("forge_read_deck", deck_id=edited["deck_id"])
        saved = self.mcp.data("forge_save_commander_deck", mode="update",
            deck_id=edited["deck_id"], revision=source["revision"], edits=[
                {"action": "remove", "section": "Main", "name": "Swamp", "quantity": 1},
                {"action": "add", "section": "Main", "name": "Forest", "quantity": 1},
            ])
        self.assertNotEqual(source["revision"], saved["revision"])
        self.assertTrue(path.read_bytes().startswith(b"\xef\xbb\xbf"))
        read = self.mcp.data("forge_read_deck", deck_id=saved["deck_id"])
        self.assertIn("Elvish Visionary", read["deck_text"])
        self.assertNotIn("Satyr Wayfinder", read["deck_text"])
        port, host_log = self.host(INSTALL / "res/quest/commanderprecons" / "First Flight [SCD] [2022].dck")
        self.assertIn("Connected to", self.mcp.text("forge_connect", host="127.0.0.1", port=port,
            name="Saved Deck Verification", deck=saved["lobby_deck"]))
        combined = ""
        for _ in range(12):
            combined += self.mcp.text("forge_wait", timeout_seconds=3, with_state=True)
            if "Meren of Clan Nel Toth" in combined:
                break
        self.assertIn("Meren of Clan Nel Toth", combined)
        events = host_log.read_text(encoding="utf-8", errors="replace")
        self.assertIn("MCP Loopback Commander", events)
        self.assertIn("client ready:", events)
        self.assertIn("Done: disconnect", self.mcp.text("forge_game", action="disconnect"))

    def test_keep_land_target_payment_and_concurrent_replay(self):
        # Repeated Bolts make a plumbing fixture, independent of game strategy or draw order.
        path = self.data / "decks/commander/Target and Mana.dck"
        path.write_text("[metadata]\nName=Target and Mana\n[Main]\n50 Mountain|M21\n49 Lightning Bolt|M11\n"
                        "[Commander]\n1 Krenko, Mob Boss|M13\n", encoding="utf-8")
        fixture = os.environ.get("FORGE_TEST_REPLAY")
        if fixture and Path(fixture).is_file():
            recordings = self.data / "replays"
            recordings.mkdir()
            shutil.copy2(fixture, recordings / "isolation.frp")
        port, _ = self.host(INSTALL / "res/quest/commanderprecons" / "First Flight [SCD] [2022].dck")
        self.mcp.text("forge_connect", host="127.0.0.1", port=port, name="MCP Test Player", deck=str(path))
        kept = played = requested_land = cast = targeted = isolated = False
        expected_opponent_life = None
        accumulated = ""
        for _ in range(45):
            view = self.mcp.text("forge_wait", timeout_seconds=3, with_state=True)
            accumulated += view
            if "Lightning Bolt" in accumulated and re.search(r"Lightning Bolt .*deals 3 non-combat damage to ForgeAI", accumulated):
                self.assertTrue(kept and played and cast and targeted and isolated, accumulated)
                final_state = self.mcp.text("forge_state")
                opponent_life = re.search(r"^PLAYER \d+: ForgeAI .*?life (-?\d+)", final_state, re.M)
                self.assertIsNotNone(opponent_life, final_state)
                self.assertEqual(int(opponent_life[1]), expected_opponent_life)
                self.mcp.text("forge_game", action="disconnect")
                return
            if requested_land and re.search(r"lands played 1/|MCP Test Player played Mountain", view):
                played = True
            decision = re.search(r"DECISION #(\d+) \((\w+)\)", view)
            if not decision:
                continue
            identifier, kind = int(decision[1]), decision[2]
            prompt = view[decision.start():]
            own = view.split(" (you) ", 1)[1].split("\nPLAYER ", 1)[0] if " (you) " in view else ""
            if kind == "confirm":
                answer = "yes"
            elif "mulligan" in prompt.lower():
                keep = next((i for i, label in re.findall(r"^\s+(\d+): *([^\r\n]+)", prompt, re.M)
                             if "keep" in label.lower()), None)
                answer = keep if keep is not None else "ok"
                kept = True
            elif kind == "prompt" and "Priority:" in prompt and "(you), phase MAIN1" in prompt and not requested_land:
                land = re.search(r"^\s+\[(\d+)\] Mountain", own, re.M)
                self.assertIsNotNone(land, view)
                answer = "card " + land[1]
                requested_land = True
            elif kind == "prompt" and played and not cast and "Priority:" in prompt and "(you), phase MAIN1" in prompt:
                bolt = re.search(r"^\s+\[(\d+)\] Lightning Bolt", own, re.M)
                self.assertIsNotNone(bolt, view)
                # Keep this decision open while catalog and optional replay tools use their own state.
                before = self.mcp.text("forge_state")
                with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                    search = pool.submit(self.mcp.data, "forge_search_cards", query="Lightning Bolt", limit=1)
                    replay = pool.submit(self.mcp.data, "forge_replay_overview", replay_id="recorded/isolation.frp") if fixture else None
                    self.assertIn("Lightning Bolt", str(search.result(timeout=30)))
                    if replay:
                        self.assertTrue(replay.result(timeout=60)["outcome_event_recorded"])
                after = self.mcp.text("forge_state")
                self.assertEqual(before, after)
                opponent = next(part for part in after.split("PLAYER ") if part.startswith("0: ForgeAI") or part.startswith("1: ForgeAI"))
                self.assertNotRegex(opponent, r"\n  hand:\n\s+\[\d+\]")
                # First Flight can gain life from Tranquil Cove before the Bolt.
                # Assert the actual three-point change, not an assumed starting 40.
                opponent_life = re.search(r"life (-?\d+)", opponent)
                self.assertIsNotNone(opponent_life, opponent)
                expected_opponent_life = int(opponent_life[1]) - 3
                isolated = True
                answer = "card " + bolt[1]
                cast = True
            elif kind == "prompt" and "target" in prompt.lower().split("answer:", 1)[0] and not targeted:
                opponent = re.search(r"^PLAYER (\d+): ForgeAI", view, re.M)
                self.assertIsNotNone(opponent, view)
                answer = "player " + opponent[1]
                targeted = True
            elif kind == "prompt" and ("pay" in prompt.lower().split("answer:", 1)[0] or "mana" in prompt.lower().split("answer:", 1)[0]):
                mountain = re.search(r"^    lands: (\d+) Mountain(?! \(T\))", view, re.M)
                answer = "card " + mountain[1] if mountain else "ok"
            elif kind == "choose" and "none" in prompt:
                answer = "none"
            else:
                answer = "ok"
            result = self.mcp.text("forge_act", decision=identifier, answer=answer)
            self.assertNotIn("not open any more", result)
        self.fail(accumulated[-10000:])


if __name__ == "__main__":
    unittest.main()
