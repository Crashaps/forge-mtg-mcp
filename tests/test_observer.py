"""Passive observer file validation, cursor and real stdio regressions."""

import concurrent.futures
import copy
import datetime
import hashlib
import json
import os
import subprocess
import tempfile
import time
import unittest
import uuid
from pathlib import Path

from mcp_test import ROOT, JAVA, LOGS, NO_WINDOW, Mcp, classpath, require_runtime, cleanup_workspace


def observation(identifier, first=1, last=3):
    now = datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00", "Z")
    return {
        "schema_version": 1, "session_id": identifier, "status": "running",
        "updated_at": now, "heartbeat_at": now,
        "perspective": {"player_id": 1, "mode": "local_player", "name": "Human"},
        "snapshot_seq": last,
        "snapshot": {"turn": 1, "phase": "MAIN1", "active_player_id": 1,
                     "players": [], "stack": [], "combat": {"attacks": []}, "truncated": False},
        "events": {"first_seq": first, "last_seq": last,
                   "items": [{"seq": seq, "kind": "state"} for seq in range(first, last + 1)]},
    }


def player(identifier, ai):
    return {"player_id": identifier, "name": "Bot" if ai else "Human", "is_ai": ai,
            "life": 40, "lost": False, "counters": {},
            "mana": dict.fromkeys("WUBRGC", 0),
            "zone_counts": dict.fromkeys(("hand", "library", "battlefield", "graveyard", "exile", "command"), 0),
            "zones": dict.fromkeys(("battlefield", "graveyard", "exile", "command"), [])}


def card(zone="battlefield"):
    return {"id": 10, "zone": zone, "visible": True, "face_down": False,
            "tapped": False, "token": False, "damage": 0, "counters": {}, "name": "Public Card",
            "power": -1, "toughness": 2}


class ObserverTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        require_runtime()
        cls.workspace = tempfile.TemporaryDirectory(prefix="forge-observer-")
        cls.addClassCleanup(cls.workspace.cleanup)
        cls.addClassCleanup(cleanup_workspace, cls.workspace.name)
        cls.root = Path(cls.workspace.name)
        cls.data = cls.root / "data"
        cls.directory = cls.data / "live-observer"
        cls.directory.mkdir(parents=True)
        cls.mcp = Mcp(cls.data, cls.root / "profile", "observer")
        cls.addClassCleanup(cls.mcp.close)

    def setUp(self):
        self.identifier = str(uuid.uuid4())
        self.path = self.directory / (self.identifier + ".json")
        self.document = observation(self.identifier)

    def write(self, document=None):
        data = self.document if document is None else document
        temporary = self.path.with_suffix(".tmp")
        temporary.write_text(json.dumps(data), encoding="utf-8")
        os.replace(temporary, self.path)

    def tearDown(self):
        if self.path.is_symlink():
            self.path.unlink()
        elif self.path.exists():
            self.path.unlink()

    def watch(self, **arguments):
        return self.mcp.data("forge_watch", session_id=self.identifier, **arguments)

    def test_inventory_strict_schema_unknown_session_and_empty_list(self):
        tools = {row["name"]: row for row in self.mcp.rpc("tools/list")["tools"]}
        for name in ("forge_watch", "forge_watch_sessions"):
            self.assertEqual(tools[name]["annotations"], {
                "readOnlyHint": True, "destructiveHint": False, "openWorldHint": False})
            self.assertFalse(tools[name]["inputSchema"]["additionalProperties"])
        self.assertEqual(self.mcp.data("forge_watch_sessions")["sessions"], [])
        for arguments in ({}, {"session_id": "../private"}, {"session_id": self.identifier, "limit": 0},
                          {"session_id": self.identifier, "after_seq": True},
                          {"session_id": self.identifier, "timeout_seconds": 21},
                          {"session_id": self.identifier, "after_seq": 2**63},
                          {"session_id": self.identifier, "unknown": "x"}):
            self.assertTrue(self.mcp.tool("forge_watch", **arguments)["isError"])
        missing = self.mcp.tool("forge_watch", session_id=self.identifier)
        self.assertIn("unknown_session", missing["content"][0]["text"])
        self.assertTrue(self.mcp.tool("forge_watch_sessions", unknown=True)["isError"])

    def test_latest_snapshot_paging_gap_and_read_only_independent_cursors(self):
        self.document = observation(self.identifier, first=3, last=6)
        self.write()
        before = (hashlib.sha256(self.path.read_bytes()).hexdigest(), self.path.stat().st_mtime_ns)
        latest = self.watch()
        self.assertEqual((latest["events"], latest["next_seq"], latest["more"]), ([], 6, False))
        page = self.watch(after_seq=0, limit=2)
        self.assertTrue(page["gap"])
        self.assertEqual(page["first_available_seq"], 3)
        self.assertEqual([row["seq"] for row in page["events"]], [3, 4])
        self.assertEqual((page["next_seq"], page["snapshot_seq"], page["more"]), (4, 6, True))
        self.assertEqual(page, self.watch(after_seq=0, limit=2))
        later = self.watch(after_seq=4, limit=2)
        self.assertEqual([row["seq"] for row in later["events"]], [5, 6])
        self.assertFalse(later["gap"] or later["more"])
        self.assertTrue(self.mcp.tool("forge_watch", session_id=self.identifier, after_seq=7)["isError"])
        result = self.mcp.tool("forge_watch", session_id=self.identifier)
        self.assertEqual(json.loads(result["content"][0]["text"]), result["structuredContent"])
        listed = self.mcp.data("forge_watch_sessions")["sessions"][0]
        self.assertEqual(listed["session_id"], self.identifier)
        self.assertNotIn("snapshot", listed)
        self.assertEqual(before, (hashlib.sha256(self.path.read_bytes()).hexdigest(), self.path.stat().st_mtime_ns))

    def test_stale_terminal_error_and_empty_ring_are_immediate(self):
        for change in ({"status": "finished"}, {"status": "closed"},
                       {"capture_error": "capture_failed"},
                       {"heartbeat_at": "2000-01-01T00:00:00Z"}):
            self.document = observation(self.identifier)
            self.document.update(change)
            self.write()
            start = time.monotonic()
            result = self.watch(after_seq=3, timeout_seconds=20)
            self.assertLess(time.monotonic() - start, 2)
            self.assertEqual(result["status"], self.document["status"])
            self.assertEqual(result["stale"], "heartbeat_at" in change)
            if "capture_error" in change:
                self.assertEqual(result["capture_error"], change["capture_error"])
        self.document = observation(self.identifier, last=0)
        self.write()
        result = self.watch(after_seq=0)
        self.assertEqual(result["next_seq"], 0)
        self.assertFalse(result["gap"] or result["more"])

    def test_long_poll_update_timeout_and_parallel_stdio_ping(self):
        self.write()
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            pending = pool.submit(self.watch, after_seq=3, timeout_seconds=3)
            time.sleep(0.2)
            self.assertEqual(self.mcp.rpc("ping", timeout=1), {})
            self.document = observation(self.identifier, last=4)
            self.write()
            result = pending.result(timeout=2)
        self.assertEqual([row["seq"] for row in result["events"]], [4])
        self.assertFalse(result["timed_out"])
        start = time.monotonic()
        result = self.watch(after_seq=4, timeout_seconds=1)
        self.assertTrue(result["timed_out"])
        self.assertGreaterEqual(time.monotonic() - start, 0.9)

    def test_corrupt_unknown_fields_ring_and_hidden_identity_fail_closed(self):
        changes = []
        wrong = observation(str(uuid.uuid4())); changes.append(wrong)
        for key, value in (("schema_version", 2), ("secret_bot_data", "FORBIDDEN_SENTINEL"),
                           ("heartbeat_at", "FORBIDDEN_SENTINEL"), ("capture_error", "FORBIDDEN_SENTINEL")):
            wrong = copy.deepcopy(self.document); wrong[key] = value; changes.append(wrong)
        wrong = copy.deepcopy(self.document); wrong["events"]["items"][1]["seq"] = 3; changes.append(wrong)
        wrong = copy.deepcopy(self.document); wrong["snapshot_seq"] = 4; changes.append(wrong)
        wrong = copy.deepcopy(self.document); wrong["snapshot"]["secret"] = "FORBIDDEN_SENTINEL"; changes.append(wrong)
        for field, value in (("hand", [card()]), ("library", [card()])):
            wrong = copy.deepcopy(self.document)
            wrong["snapshot"]["players"] = [player(1, False), player(2, True)]
            wrong["snapshot"]["players"][1]["zones"][field] = value; changes.append(wrong)
        for hidden in ({"visible": False}, {"face_down": True}):
            wrong = copy.deepcopy(self.document); item = card(); item.update(hidden)
            wrong["snapshot"]["players"] = [player(1, False)]
            wrong["snapshot"]["players"][0]["zones"]["battlefield"] = [item]; changes.append(wrong)
        for wrong in changes:
            self.write(wrong)
            result = self.mcp.tool("forge_watch", session_id=self.identifier)
            self.assertTrue(result["isError"], wrong)
            self.assertNotIn("FORBIDDEN_SENTINEL", json.dumps(result))
            self.assertNotIn(str(self.path), json.dumps(result))
            listing = self.mcp.data("forge_watch_sessions")
            self.assertEqual((listing["sessions"], listing["invalid_count"]), ([], 1))
        for raw in (b'{bad FORBIDDEN_SENTINEL', b'[]', b'\xff', b' ' * (8 * 1024 * 1024 + 1)):
            self.path.write_bytes(raw)
            self.assertTrue(self.mcp.tool("forge_watch", session_id=self.identifier)["isError"])

    def test_visible_human_hand_public_stack_combat_and_face_down_placeholder(self):
        human, bot = player(1, False), player(2, True)
        human["zones"]["hand"] = [card("hand")]
        placeholder = card()
        for field in ("name", "power", "toughness"):
            placeholder.pop(field)
        placeholder["face_down"] = True; placeholder["visible"] = False
        bot["zones"]["battlefield"] = [placeholder]
        self.document["snapshot"]["players"] = [human, bot]
        self.document["snapshot"]["stack"] = [{"id": 7, "is_ability": True, "is_trigger": False,
            "source": card(), "target_player_ids": [2], "target_card_ids": [10]}]
        self.document["snapshot"]["combat"] = {"attacks": [{"attacker_id": 10, "defender_player_id": 2, "blocker_ids": []}]}
        self.write()
        self.assertEqual(self.watch()["snapshot"], self.document["snapshot"])

    def test_direct_reader_cancellation_without_runtime_initialization(self):
        self.write()
        classes = self.root / "reader-classes"
        classes.mkdir(exist_ok=True)
        javac = JAVA.with_name("javac.exe" if os.name == "nt" else "javac")
        compiled = subprocess.run([str(javac), "--release", "17", "-cp", classpath(), "-d", str(classes),
            str(ROOT / "tests/java/mtgmcp/LiveObserverRegression.java")], capture_output=True,
            text=True, encoding="utf-8", creationflags=NO_WINDOW)
        self.assertEqual(compiled.returncode, 0, compiled.stderr)
        run = subprocess.run([str(JAVA), "-Djava.awt.headless=true", "-cp", str(classes) + os.pathsep + classpath(),
            "mtgmcp.LiveObserverRegression", str(self.directory), self.identifier], capture_output=True,
            text=True, encoding="utf-8", creationflags=NO_WINDOW, timeout=10)
        LOGS.mkdir(parents=True, exist_ok=True)
        (LOGS / "observer-direct-reader.log").write_text(run.stdout + run.stderr, encoding="utf-8")
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("PASS:", run.stdout)

    def test_session_file_symlink_is_rejected(self):
        external = self.root / "external-sentinel.json"
        external.write_text(json.dumps(self.document), encoding="utf-8")
        try:
            self.path.symlink_to(external)
        except OSError:
            self.skipTest("File symlink creation is unavailable for this account.")
        before = external.read_bytes()
        self.assertTrue(self.mcp.tool("forge_watch", session_id=self.identifier)["isError"])
        self.assertEqual(self.mcp.data("forge_watch_sessions")["invalid_count"], 1)
        self.assertEqual(external.read_bytes(), before)

    def test_windows_session_path_junction_is_rejected_without_following_target(self):
        if os.name != "nt":
            self.skipTest("Windows junction regression")
        import _winapi
        outside = self.root / "junction-sentinel"
        outside.mkdir(exist_ok=True)
        sentinel = outside / "keep.txt"
        sentinel.write_text("Preserve external observation targets", encoding="utf-8")
        _winapi.CreateJunction(str(outside), str(self.path))
        try:
            result = self.mcp.tool("forge_watch", session_id=self.identifier)
            self.assertTrue(result["isError"])
            self.assertEqual(sentinel.read_text(encoding="utf-8"), "Preserve external observation targets")
        finally:
            self.assertTrue(self.path.is_junction())
            os.rmdir(self.path)

    def test_configured_override_without_network_session(self):
        external = self.root / "observer-override"
        external.mkdir(exist_ok=True)
        path = external / (self.identifier + ".json")
        path.write_text(json.dumps(self.document), encoding="utf-8")
        before = path.read_bytes()
        client = Mcp(self.data, self.root / "override-profile", "observer-override",
                     extra_options=(f"-Dforge.mcp.observer={external}",))
        try:
            result = client.data("forge_watch", session_id=self.identifier)
            self.assertEqual(result["snapshot"], self.document["snapshot"])
            self.assertTrue(client.tool("forge_state")["isError"])
            self.assertEqual(path.read_bytes(), before)
        finally:
            client.close()
            path.unlink()


if __name__ == "__main__":
    unittest.main()
