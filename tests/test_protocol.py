"""Public JSON-RPC, write concurrency and replay integration tests."""

import concurrent.futures
import os
import shutil
import tempfile
import threading
import unittest
from pathlib import Path

from mcp_test import INSTALL, JAVA, ROOT, LOGS, NO_WINDOW, Mcp, require_runtime, cleanup_workspace, classpath, options
import subprocess
from test_decks import land_deck, swap


class ProtocolTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        require_runtime()
        cls.workspace = tempfile.TemporaryDirectory(prefix="forge-protocol-")
        cls.addClassCleanup(cls.workspace.cleanup)
        cls.addClassCleanup(cleanup_workspace, cls.workspace.name)
        cls.root = Path(cls.workspace.name)
        cls.data = cls.root / "data"
        (cls.data / "decks/commander").mkdir(parents=True)
        cls.mcp = Mcp(cls.data, cls.root / "profile", "protocol")
        cls.addClassCleanup(cls.mcp.close)

    def test_inventory_legacy_listing_and_protocol_errors(self):
        tools = self.mcp.rpc("tools/list")["tools"]
        self.assertEqual(len(tools), 18)
        self.assertEqual(len({row["name"] for row in tools}), 18)
        self.assertEqual(self.mcp.rpc("ping"), {})
        legacy = self.mcp.tool("forge_decks")
        self.assertFalse(legacy.get("isError"), legacy)
        self.assertTrue(legacy["content"][0]["text"].startswith("Decks in "))
        self.assertNotIn("structuredContent", legacy)
        expanded = self.mcp.data("forge_decks", scope="my")
        self.assertIsInstance(expanded["items"], list)
        self.assertIsInstance(expanded["total"], int)
        with self.assertRaises(ValueError):
            self.mcp.rpc("does/not/exist")
        for envelope in (
            {"jsonrpc": {}, "method": "ping"},
            {"jsonrpc": "2.0", "method": False},
            {"jsonrpc": "2.0", "method": "tools/call", "params": []},
        ):
            reply = self.mcp.exchange(envelope)
            self.assertIn("error", reply, reply)
            self.assertEqual(self.mcp.rpc("ping"), {})
        for tool, arguments in [
            ("forge_decks", {"format": "commander", "unknown": 1}),
            ("forge_search_cards", {"query": "Forest", "limit": True}),
            ("forge_search_cards", {"query": "Forest", "unknown": 1}),
            ("forge_search_cards", {"query": "Forest", "set": "WHO"}),
            ("forge_search_cards", {"query": " "}),
            ("forge_search_cards", {"query": "Forest", "limit": 0}),
            ("forge_read_deck", {"deck_id": "commander/missing.dck"}),
        ]:
            with self.subTest(tool=tool, arguments=arguments):
                self.assertTrue(self.mcp.tool(tool, **arguments).get("isError"))

    def test_bom_crlf_extra_section_and_original_bytes(self):
        path = self.data / "decks/commander/Byte preservation.dck"
        raw = ("[metadata]\r\nName=Byte preservation\r\nDescription=keep spaces  \r\n"
               "[Main]\r\n50 Forest|WHO|[204]\r\n49 Swamp\r\n"
               "[Commander]\r\n1 Meren of Clan Nel Toth\r\n"
               "[Sideboard]\r\n1 Elvish Visionary\r\n[Maybeboard]\r\n1 Opt\r\n").encode("utf-8-sig")
        path.write_bytes(raw)
        read = self.mcp.data("forge_read_deck", deck_id="commander/" + path.name)
        result = self.mcp.data("forge_save_commander_deck", mode="update", deck_id=read["deck_id"],
                               revision=read["revision"], edits=swap("Swamp", "Sol Ring"))
        current = path.read_bytes()
        self.assertTrue(current.startswith(b"\xef\xbb\xbf"))
        self.assertNotIn(b"\n", current.replace(b"\r\n", b""))
        self.assertIn(b"Description=keep spaces  \r\n", current)
        self.assertIn(b"[Sideboard]\r\n1 Elvish Visionary\r\n", current)
        self.assertIn(b"[Maybeboard]\r\n1 Opt\r\n", current)
        self.assertEqual(Path(result["backup_path"]).read_bytes(), raw)

    def test_cross_process_update_serializes_and_checks_revision(self):
        initial = self.mcp.data("forge_save_commander_deck", mode="create",
                                name="Cross process", cards=land_deck())
        other = Mcp(self.data, self.root / "other-profile", "cross-process")
        try:
            other.data("forge_search_cards", query="Forest", limit=1)
            ready = threading.Barrier(2)
            def update(pair):
                client, card = pair
                ready.wait(timeout=10)
                return client.tool("forge_save_commander_deck", mode="update",
                    deck_id=initial["deck_id"], revision=initial["revision"], edits=swap("Swamp", card))
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                results = list(pool.map(update, ((self.mcp, "Sol Ring"), (other, "Skullclamp"))))
            self.assertEqual(sum(not row.get("isError", False) for row in results), 1, results)
            failure = next(row for row in results if row.get("isError"))
            self.assertIn("revision", failure["content"][0]["text"].lower())
            read = self.mcp.data("forge_read_deck", deck_id=initial["deck_id"])
            self.assertEqual(read["section_card_counts"], {"Main": 99, "Commander": 1})
        finally:
            other.close()

    def test_update_rejects_junction_destination(self):
        if os.name != "nt":
            self.skipTest("Windows junction boundary")
        import _winapi
        root = self.root / "junction-data"
        outside = self.root / "outside-commander"
        (root / "decks").mkdir(parents=True)
        outside.mkdir()
        link = root / "decks/commander"
        _winapi.CreateJunction(str(outside), str(link))
        client = None
        try:
            client = Mcp(root, self.root / "junction-profile", "junction")
            result = client.tool("forge_save_commander_deck", mode="create",
                                 name="Should reject", cards=land_deck())
            self.assertTrue(result.get("isError"), result)
            self.assertEqual(list(outside.iterdir()), [])
        finally:
            if client:
                client.close()
            os.rmdir(link)


class ReplayTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        require_runtime()
        fixture = os.environ.get("FORGE_TEST_REPLAY")
        if not fixture or not Path(fixture).is_file():
            raise unittest.SkipTest("Set FORGE_TEST_REPLAY to a recording made by the configured engine build.")
        cls.workspace = tempfile.TemporaryDirectory(prefix="forge-replays-")
        cls.addClassCleanup(cls.workspace.cleanup)
        cls.addClassCleanup(cleanup_workspace, cls.workspace.name)
        cls.root = Path(cls.workspace.name)
        cls.data = cls.root / "data"
        (cls.data / "decks/commander").mkdir(parents=True)
        (cls.data / "replays").mkdir()
        cls.recording = cls.data / "replays/fixture.frp"
        shutil.copy2(fixture, cls.recording)
        cls.mcp = Mcp(cls.data, cls.root / "profile", "replays")
        cls.addClassCleanup(cls.mcp.close)

    def test_real_decode_paging_and_truncated_recording(self):
        listing = self.mcp.data("forge_replays")
        self.assertEqual(listing["total"], 1)
        item = listing["items"][0]
        replay_id = item["replay_id"]
        summary = self.mcp.data("forge_replay_overview", replay_id=replay_id)
        self.assertTrue(summary.get("outcome_event_recorded"), summary)
        self.assertTrue(summary.get("winner"), summary)
        self.assertTrue(summary.get("turns"), summary)
        self.assertGreater(summary["frame_count"], 0)
        self.assertGreater(summary["event_count"], 0)
        self.assertEqual(summary["accounted_bytes"], self.recording.stat().st_size)
        for boundary in summary["turns"]:
            selected = self.mcp.data("forge_read_replay", replay_id=replay_id,
                                    offset=boundary["offset"], limit=1)
            self.assertRegex(selected["timeline"], rf"TURN\s+Turn {boundary['turn']} \(")
        first = self.mcp.data("forge_read_replay", replay_id=replay_id, turn=0, limit=1)
        self.assertIn("timeline", first)
        turn = summary["turns"][0]["turn"]
        page = self.mcp.data("forge_read_replay", replay_id=replay_id, turn=turn, limit=1)
        self.assertEqual(page["turn"], turn)
        self.assertLessEqual(len(page["timeline"].splitlines()), 1)
        if page.get("next_offset") is not None:
            later = self.mcp.data("forge_read_replay", replay_id=replay_id, turn=turn,
                                  offset=page["next_offset"], limit=1)
            self.assertNotEqual(later["timeline"], page["timeline"])
        raw = self.recording.read_bytes()
        self.recording.write_bytes(raw[:-7])
        try:
            result = self.mcp.tool("forge_replay_overview", replay_id=replay_id)
            self.assertTrue(result.get("isError"), result)
        finally:
            self.recording.write_bytes(raw)
        restored = self.mcp.data("forge_replay_overview", replay_id=replay_id)
        self.assertEqual(restored["winner"], summary["winner"])

    def test_intact_aborted_recording_is_labeled(self):
        fixture = os.environ.get("FORGE_TEST_INCOMPLETE_REPLAY")
        if not fixture or not Path(fixture).is_file():
            self.skipTest("Set FORGE_TEST_INCOMPLETE_REPLAY to an intact recording without an outcome.")
        path = self.data / "replays/aborted.frp"
        shutil.copy2(fixture, path)
        try:
            result = self.mcp.data("forge_replay_overview", replay_id="recorded/aborted.frp")
            self.assertFalse(result["outcome_event_recorded"])
            self.assertFalse(result["complete_recording"])
            self.assertTrue(result.get("warning"), result)
            self.assertEqual(result["accounted_bytes"], path.stat().st_size)
        finally:
            path.unlink()

    def test_worker_timeout_is_bounded(self):
        client = Mcp(self.data, self.root / "timeout-profile", "replay-timeout",
                     extra_options=("-Dforge.mcp.replayTimeoutSeconds=1",))
        try:
            result = client.tool("forge_replay_overview", replay_id="recorded/fixture.frp")
            self.assertTrue(result.get("isError"), result)
            self.assertIn("timed out", result["content"][0]["text"].lower())
        finally:
            client.close()

    def test_malformed_header_is_reported_per_item(self):
        path = self.data / "replays/bad.frp"
        path.write_bytes(b"not a replay")
        try:
            listing = self.mcp.data("forge_replays")
            bad = next(item for item in listing["items"] if item["replay_id"] == "recorded/bad.frp")
            self.assertTrue(bad.get("header_error"), bad)
        finally:
            path.unlink()


class ReplayBoundaryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        require_runtime()
        cls.workspace = tempfile.TemporaryDirectory(prefix="forge-replay-boundaries-")
        cls.addClassCleanup(cls.workspace.cleanup)
        cls.addClassCleanup(cleanup_workspace, cls.workspace.name)
        cls.root = Path(cls.workspace.name)
        cls.classes = cls.root / "classes"
        cls.classes.mkdir()
        javac = JAVA.with_name("javac.exe" if os.name == "nt" else "javac")
        if not javac.is_file():
            raise unittest.SkipTest("The regression probes require javac beside FORGE_TEST_JAVA.")
        result = subprocess.run([str(javac), "--release", "17", "-cp", classpath(), "-d", str(cls.classes),
            str(ROOT / "tests/java/mtgmcp/ReplayRegression.java")], capture_output=True,
            text=True, encoding="utf-8", creationflags=NO_WINDOW)
        if result.returncode:
            raise AssertionError(result.stderr)

    def probe(self, mode, *args):
        command = options(self.root / "data", self.root / "profile")
        index = command.index("-cp")
        command[index + 1] = str(self.classes) + os.pathsep + classpath()
        LOGS.mkdir(parents=True, exist_ok=True)
        with (LOGS / f"replay-boundary-{mode}.log").open("w", encoding="utf-8") as log:
            result = subprocess.run([str(JAVA), *command, "mtgmcp.ReplayRegression", mode, *map(str,args)],
                capture_output=True, text=True, encoding="utf-8", creationflags=NO_WINDOW, timeout=45)
            log.write(result.stdout + result.stderr)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("PASS:", result.stdout)

    def test_cleanup_preserves_external_resource_junction(self):
        if os.name != "nt":
            self.skipTest("Windows junction regression")
        import _winapi
        outside = self.root / "sentinel-resources"
        outside.mkdir(exist_ok=True)
        sentinel = outside / "keep.txt"
        sentinel.write_bytes(b"Preserve the installed resource target")
        work = self.root / "worker"
        (work / "profile").mkdir(parents=True)
        link = work / "profile/res"
        _winapi.CreateJunction(str(outside), str(link))
        extra_link = work / "unexpected-link"
        _winapi.CreateJunction(str(outside), str(extra_link))
        try:
            self.probe("cleanup", work, sentinel)
            self.assertEqual(sentinel.read_bytes(), b"Preserve the installed resource target")
        finally:
            for resource in (link, extra_link):
                if resource.exists() and resource.is_junction():
                    os.rmdir(resource)

    def test_packet_with_two_turn_events_keeps_each_event_identity(self):
        self.probe("turns")

    def test_closing_mcp_reaps_active_replay_worker(self):
        fixture = os.environ.get("FORGE_TEST_REPLAY")
        if not fixture or not Path(fixture).is_file():
            self.skipTest("Set FORGE_TEST_REPLAY to a recording.")
        self.probe("worker-close", Path(fixture))

    def test_checksum_mutation_is_rejected(self):
        fixture = os.environ.get("FORGE_TEST_CHECKSUM_REPLAY", os.environ.get("FORGE_TEST_REPLAY"))
        if not fixture or not Path(fixture).is_file():
            self.skipTest("Set FORGE_TEST_REPLAY to a replay with sampled packet checksums.")
        data = self.root / "checksum-data"
        (data / "replays").mkdir(parents=True)
        corrupted = data / "replays/checksum.frp"
        self.probe("checksum", Path(fixture), corrupted)
        client = Mcp(data, self.root / "checksum-client-profile", "checksum")
        try:
            result = client.tool("forge_replay_overview", replay_id="recorded/checksum.frp")
            self.assertTrue(result.get("isError"), result)
            self.assertIn("checksum", result["content"][0]["text"].lower())
        finally:
            client.close()


if __name__ == "__main__":
    unittest.main()
