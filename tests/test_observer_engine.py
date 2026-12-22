"""Real installed game hook -> atomic file -> stdio MCP, without JavaFX windows."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
import unittest

from mcp_test import INSTALL, JAVA, LOGS, NO_WINDOW, ROOT, Mcp, require_runtime, cleanup_workspace

SOLO_CLASSES = Path(os.environ["FORGE_TEST_SOLO_CLASSES"]) if os.environ.get("FORGE_TEST_SOLO_CLASSES") else None
BUNDLE = ROOT / "build/solo-observer/build.json"


class SoloEngineIntegrationTests(unittest.TestCase):
    def test_real_handlog_hook_observes_without_network_seat(self):
        require_runtime()
        if not SOLO_CLASSES or not (SOLO_CLASSES / "forge/neo/match/SoloObserverCheck.class").is_file() or not BUNDLE.is_file():
            self.skipTest("Build SoloObserverCheck and set FORGE_TEST_SOLO_CLASSES.")
        with tempfile.TemporaryDirectory(prefix="forge-solo-e2e-") as temporary:
            root = Path(temporary)
            data = root / "data"
            data.mkdir()
            assets = root / "assets"
            assets.mkdir()
            if os.name == "nt":
                import _winapi
                _winapi.CreateJunction(str(INSTALL / "res"), str(assets / "res"))
            else:
                (assets / "res").symlink_to(INSTALL / "res", target_is_directory=True)
            log_path = LOGS / f"solo-engine-e2e-{time.time_ns()}.log"
            LOGS.mkdir(parents=True, exist_ok=True)
            manifest = json.loads(BUNDLE.read_text(encoding="utf-8-sig"))
            cp = os.pathsep.join((str(manifest["jar"]), str(SOLO_CLASSES), str(INSTALL / "app" / "*")))
            args = [str(JAVA), "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Xmx1536m",
                    "-XX:ActiveProcessorCount=2", f"-Dneo.dataDir={data}",
                    f"-Dneo.liveObserverDir={data / 'live-observer'}", f"-Dforge.assetsDir={assets}{os.sep}"]
            args += [f"--add-opens=java.base/{name}=ALL-UNNAMED" for name in (
                "java.util", "java.lang", "java.lang.reflect", "java.text", "java.util.concurrent", "java.math", "java.net")]
            args += ["-cp", cp, "forge.neo.match.SoloObserverCheck", "--e2e"]
            mcp = Mcp(data, root / "mcp-profile", "solo-e2e-mcp")
            process = None
            observations = []
            try:
                with log_path.open("w", encoding="utf-8") as output:
                    process = subprocess.Popen(args, cwd=root, stdin=subprocess.DEVNULL,
                        stdout=output, stderr=subprocess.STDOUT, creationflags=NO_WINDOW)
                    deadline = time.monotonic() + 60
                    identifier = None
                    while time.monotonic() < deadline:
                        text = log_path.read_text(encoding="utf-8", errors="replace")
                        found = re.search(r"SOLO_FIXTURE_READY ([0-9a-f-]{36})", text)
                        if found:
                            identifier = found.group(1)
                            break
                        if process.poll() is not None:
                            self.fail("Engine fixture stopped before ready: " + text[-4000:])
                        time.sleep(0.05)
                    self.assertIsNotNone(identifier, log_path.read_text(encoding="utf-8", errors="replace")[-4000:])
                    # No network connect, wait, act, stops or game-control call occurs.
                    first = mcp.data("forge_watch", session_id=identifier)
                    observations.append(first)
                    self.assertFalse(first["stale"])
                    self.assertEqual(first["status"], "running")
                    self.assertEqual(first["events"], [])
                    players = first["snapshot"]["players"]
                    human = next(p for p in players if p["player_id"] == first["perspective"]["player_id"])
                    self.assertIn("Counterspell", str(human["zones"]["hand"]))
                    self.assertIn("Sol Ring", str(players))
                    self.assertTrue(any(isinstance(c.get("power"), int) for p in players
                                        for c in p["zones"]["battlefield"] if c.get("visible")))
                    for player in players:
                        self.assertNotIn("library", player["zones"])
                        if player["player_id"] != human["player_id"]:
                            self.assertNotIn("hand", player["zones"])
                    self.assertTrue(mcp.tool("forge_state").get("isError"))
                    saw_gap = False
                    while time.monotonic() < deadline:
                        state = mcp.data("forge_watch", session_id=identifier, after_seq=0, limit=100)
                        observations.append(state)
                        saw_gap |= state["gap"]
                        if state["status"] == "finished":
                            break
                        if state["status"] == "closed":
                            self.fail("Producer closed unexpectedly: " + json.dumps(state))
                        time.sleep(0.1)
                    self.assertEqual(state["status"], "finished", state)
                    self.assertTrue(saw_gap, "The real engine fixture did not exercise ring eviction.")
                    self.assertGreater(state["snapshot_seq"], 256)
                    self.assertFalse(state["snapshot"]["truncated"])
                    wire = json.dumps(observations)
                    for secret in ("Black Lotus", "Time Walk", "Ancestral Recall", "Blightsteel Colossus", "SECRET_STACK"):
                        self.assertNotIn(secret, wire)
                    terminal = mcp.data("forge_watch", session_id=identifier,
                        after_seq=state["last_seq"], timeout_seconds=20)
                    self.assertEqual(terminal["status"], "finished")
                    process.wait(timeout=20)
                    self.assertEqual(process.returncode, 0, log_path.read_text(encoding="utf-8", errors="replace")[-4000:])
            finally:
                if process and process.poll() is None:
                    process.terminate()
                    process.wait(timeout=10)
                mcp.close()
                cleanup_workspace(root)
                (LOGS / f"solo-e2e-observations-{time.time_ns()}.json").write_text(
                    json.dumps(observations, indent=2), encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
