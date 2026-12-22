"""Integration tests for the local Commander deck tools and installed Forge rules."""

import hashlib
import os
import struct
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from mcp_test import INSTALL, JAVA, TOOLS, DeckClient, call_tool, require_runtime, cleanup_workspace


PLUNDER = "Plunder the Graves [CMA] [2017].dck"


def card(name, quantity=1, section="Main", printing=None):
    row = {"name": name, "quantity": quantity, "section": section}
    if printing is not None:
        row["printing"] = printing
    return row


def land_deck():
    return [
        card("Meren of Clan Nel Toth", section="Commander"),
        card("Forest", 50, printing="WHO|[204]"),
        card("Swamp", 49),
    ]


def swap(removed, added):
    return [
        {"action": "remove", **card(removed)},
        {"action": "add", **card(added)},
    ]


class CommanderDeckTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        require_runtime()
        workspace = tempfile.TemporaryDirectory(prefix="neoforge-commander-test-")
        cls.addClassCleanup(workspace.cleanup)
        cls.addClassCleanup(cleanup_workspace, workspace.name)
        cls.data = Path(workspace.name)
        cls.commander = cls.data / "decks" / "commander"
        cls.commander.mkdir(parents=True)
        cls.instance = DeckClient(cls.data, cls.data / "profile")
        cls.addClassCleanup(cls.instance.close)

    def save_new(self, name):
        return self.instance.save_commander_deck(mode="create", name=name, cards=land_deck())

    def invoke_tool(self, tool_name, **arguments):
        result = call_tool(self.instance, {"name": tool_name, "arguments": arguments})
        self.assertFalse(result.get("isError", False), result)
        return result["structuredContent"]

    def test_search_and_advertised_tool_annotations(self):
        result = call_tool(self.instance, {
            "name": "search_cards", "arguments": {"query": "Meren of Clan Nel Toth", "limit": 2},
        })
        self.assertFalse(result.get("isError", False), result)
        self.assertIn("Meren of Clan Nel Toth", str(result["structuredContent"]))
        self.assertLessEqual(len(result["structuredContent"]["items"]), 2)
        self.assertTrue(TOOLS["preview_commander_deck"]["annotations"]["readOnlyHint"])
        self.assertFalse(TOOLS["save_commander_deck"]["annotations"]["readOnlyHint"])

    def test_preview_does_not_write_and_saved_deck_can_be_edited(self):
        before = sorted(self.commander.iterdir())
        preview = self.invoke_tool("preview_commander_deck", mode="create", name="Test Create Edit", cards=land_deck())
        self.assertTrue(preview["valid"], preview)
        self.assertEqual(preview["section_card_counts"], {"Main": 99, "Commander": 1})
        self.assertEqual(sorted(self.commander.iterdir()), before)

        created = self.invoke_tool("save_commander_deck", mode="create", name="Test Create Edit", cards=land_deck())
        deck_id = "commander/Test Create Edit.dck"
        self.assertEqual(created["deck_id"], deck_id)
        original = self.instance.read_deck(deck_id)
        self.assertIn("50 Forest|WHO|[204]", original["deck_text"])
        self.assertEqual(original["revision"], created["revision"])
        snapshot = (self.commander / "Test Create Edit.dck").read_bytes()
        request = {
            "mode": "update", "deck_id": deck_id, "revision": original["revision"],
            "edits": swap("Swamp", "Sol Ring"),
        }
        update = self.invoke_tool("preview_commander_deck", **request)
        self.assertTrue(update["valid"], update)
        self.assertEqual(update["revision"], original["revision"])
        self.assertIn("Sol Ring", str(update["diff"]))
        self.assertEqual((self.commander / "Test Create Edit.dck").read_bytes(), snapshot)
        saved = self.invoke_tool("save_commander_deck", **request)
        self.assertNotEqual(saved["revision"], original["revision"])
        current = self.instance.read_deck(deck_id)
        self.assertIn("48 Swamp", current["deck_text"])
        self.assertIn("1 Sol Ring", current["deck_text"])
        self.assertIn("50 Forest|WHO|[204]", current["deck_text"])
        self.assertEqual(current["section_card_counts"], {"Main": 99, "Commander": 1})
        self.assertIn(deck_id, {item["deck_id"] for item in self.instance.list_decks(query="Test Create Edit")["items"]})

    def test_mcp_rejects_malformed_nested_input(self):
        for rows in ([{"name": "Swamp", "quantity": -1, "section": "Main"}], ["50 Forest"]):
            with self.subTest(rows=rows):
                result = call_tool(self.instance, {
                    "name": "save_commander_deck",
                    "arguments": {"mode": "create", "name": "Test Malformed Input", "cards": rows},
                })
                self.assertTrue(result.get("isError", False), result)
        self.assertFalse((self.commander / "Test Malformed Input.dck").exists())

    def test_clone_precon_uses_separate_id_and_leaves_source_unchanged(self):
        source = INSTALL / "res" / "quest" / "commanderprecons" / PLUNDER
        baseline = source.read_bytes()
        precon_id = f"precon/{PLUNDER}"
        self.assertNotIn(precon_id, {r["deck_id"] for r in self.instance.list_decks(query="Plunder the Graves")["items"]})
        for scope in ("precon", "all"):
            with self.subTest(scope=scope):
                ids = {r["deck_id"] for r in self.instance.list_decks(scope=scope, query="Plunder the Graves")["items"]}
                self.assertIn(precon_id, ids)
        precon = self.instance.read_deck(precon_id)
        self.assertIn("Meren of Clan Nel Toth", precon["deck_text"])
        saved = self.instance.save_commander_deck(mode="clone", deck_id=precon_id, name="Test Plunder Clone")
        self.assertEqual(saved["deck_id"], "commander/Test Plunder Clone.dck")
        self.assertEqual(source.read_bytes(), baseline)
        cloned = self.instance.read_deck(saved["deck_id"])
        self.assertIn("1 Meren of Clan Nel Toth+|CMA", cloned["deck_text"])
        self.assertEqual(cloned["section_card_counts"], precon["section_card_counts"])

    def test_paired_deck_edit_preserves_printings_metadata_and_another_section(self):
        text = ("[metadata]\nName=Paired fixture\n[Main]\n48 Forest|WHO|[204]\n48 Island|WHO|[199]\n1 Ponder|WHO|[217]\n1 Abrade|VOW|[139]\n[Commander]\n1 The Thirteenth Doctor|WHO|[4]\n1 Yasmin Khan|WHO|[7]\n")
        text = text.replace("[Main]", "Description=Fixture metadata to preserve.\n[Main]", 1)
        text += "\n[Sideboard]\n1 Opt\n"
        filename = "Test Paired Paradox.dck"
        path = self.commander / filename
        path.write_text(text, encoding="utf-8")
        deck_id = f"commander/{filename}"
        base = self.instance.read_deck(deck_id)
        saved = self.instance.save_commander_deck(
            mode="update", deck_id=deck_id, revision=base["revision"],
            edits=swap("Ponder", "Brainstorm"),
        )
        updated = self.instance.read_deck(saved["deck_id"])
        for untouched in (
            "1 The Thirteenth Doctor|WHO|[4]", "1 Yasmin Khan|WHO|[7]",
            "1 Abrade|VOW|[139]", "Description=Fixture metadata to preserve.", "[Sideboard]\n1 Opt",
        ):
            self.assertIn(untouched, updated["deck_text"])
        self.assertIn("1 Brainstorm", updated["deck_text"])
        self.assertNotIn("1 Ponder", updated["deck_text"])
        self.assertEqual(updated["section_card_counts"], {"Main": 98, "Commander": 2, "Sideboard": 1})

    def test_clone_can_remove_a_set_only_printing_from_the_original_precon(self):
        source = INSTALL / "res" / "quest" / "commanderprecons" / PLUNDER
        original = source.read_bytes()
        saved = self.instance.save_commander_deck(
            mode="clone", deck_id=f"precon/{PLUNDER}", name="Test Set Alias Clone",
            edits=[
                {"action": "remove", **card("Sol Ring", printing="CMA")},
                {"action": "add", **card("Arcane Signet")},
            ],
        )
        cloned = self.instance.read_deck(saved["deck_id"])
        self.assertNotIn("1 Sol Ring", cloned["deck_text"])
        self.assertIn("1 Arcane Signet", cloned["deck_text"])
        self.assertIn("1 Meren of Clan Nel Toth+|CMA", cloned["deck_text"])
        self.assertEqual(cloned["section_card_counts"], {"Main": 99, "Commander": 1})
        self.assertEqual(source.read_bytes(), original)

    def test_preview_reports_invalid_cards_pairing_identity_counts_and_bans(self):
        cases = (
            ("unknown card", card("NeoForge Invented Name"), "unknown card.*invented name"),
            ("unavailable printing", card("Sol Ring", printing="INVALIDSET|[00000]"), "printing.*sol ring"),
            ("malformed printing", card("Sol Ring", printing="WHO|garbage"), "printing.*sol ring"),
            ("banned card", card("Mana Crypt"), "ban.*mana crypt"),
            ("wrong identity", card("Counterspell"), "color identity"),
            ("singleton", card("Sol Ring", 2), "copies.*sol ring"),
            ("invalid pair", card("Gonti, Lord of Luxury", section="Commander"), "partnership|pairing"),
        )
        before = sorted(self.commander.iterdir())
        for case, changed, expected in cases:
            with self.subTest(case=case):
                rows = land_deck()
                if changed["section"] == "Main":
                    rows[-1]["quantity"] -= changed["quantity"]
                else:
                    rows[-1]["quantity"] -= 1
                rows.append(changed)
                preview = self.instance.preview_commander_deck(mode="create", name="Test Invalid Deck", cards=rows)
                self.assertFalse(preview["valid"], preview)
                self.assertRegex(str(preview["issues"]).casefold(), expected)
                with self.assertRaises(ValueError):
                    self.instance.save_commander_deck(mode="create", name="Test Invalid Deck", cards=rows)
        self.assertEqual(sorted(self.commander.iterdir()), before)

    def test_commander_copy_limit_exception_accepts_relentless_rats(self):
        rows = land_deck()
        rows[-1]["quantity"] -= 8
        rows.append(card("Relentless Rats", 8))
        preview = self.instance.preview_commander_deck(mode="create", name="Test Rats", cards=rows)
        self.assertTrue(preview["valid"], preview)
        self.assertEqual(preview["section_card_counts"]["Main"], 99)

    def test_collision_stale_revision_and_non_commander_destinations(self):
        saved = self.save_new("Test Revisions")
        path = self.commander / "Test Revisions.dck"
        original = path.read_bytes()
        with self.assertRaises(ValueError):
            self.save_new("Test Revisions")
        self.assertEqual(path.read_bytes(), original)

        self.instance.save_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
            edits=swap("Swamp", "Sol Ring"),
        )
        updated = path.read_bytes()
        with self.assertRaises(ValueError):
            self.instance.save_commander_deck(
                mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
                edits=swap("Swamp", "Skullclamp"),
            )
        self.assertEqual(path.read_bytes(), updated)

        for name in ("../Escaped", "CON", "Unsafe:Stream"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.save_new(name)
        self.assertFalse((self.data / "decks" / "Escaped.dck").exists())

        built_in = INSTALL / "res" / "quest" / "commanderprecons" / PLUNDER
        precon_before = built_in.read_bytes()
        precon_id = f"precon/{PLUNDER}"
        revision = self.instance.read_deck(precon_id).get("revision") or hashlib.sha256(precon_before).hexdigest()
        with self.assertRaises(ValueError):
            self.instance.save_commander_deck(
                mode="update", deck_id=precon_id, revision=revision,
                edits=swap("Sol Ring", "Arcane Signet"),
            )
        self.assertEqual(built_in.read_bytes(), precon_before)

    def test_failed_atomic_replace_keeps_original_and_a_recovery_copy(self):
        saved = self.save_new("Test Failed Replace")
        path = self.commander / "Test Failed Replace.dck"
        original = path.read_bytes()
        if os.name != "nt":
            self.skipTest("Real replacement denial is exercised on Windows.")
        import ctypes
        from ctypes import wintypes
        create = ctypes.windll.kernel32.CreateFileW
        create.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.c_void_p,
                           wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
        create.restype = wintypes.HANDLE
        handle = create(str(path), 0x80000000, 1, None, 3, 0x80, None)
        self.assertNotEqual(handle, ctypes.c_void_p(-1).value)
        try:
            with self.assertRaises(ValueError):
                self.instance.save_commander_deck(
                    mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
                    edits=swap("Swamp", "Sol Ring"),
                )
        finally:
            ctypes.windll.kernel32.CloseHandle(wintypes.HANDLE(handle))
        self.assertEqual(path.read_bytes(), original)
        recovery_copies = [
            candidate for candidate in self.data.rglob("*")
            if candidate.is_file() and self.commander not in candidate.parents and candidate.read_bytes() == original
        ]
        self.assertTrue(recovery_copies, "Expected to retain a recovery copy outside the deck picker.")

    def test_simultaneous_edits_allow_one_commit_and_reject_the_other_revision(self):
        saved = self.save_new("Test Concurrent Revision")
        ready = threading.Barrier(2)

        def attempt(added):
            ready.wait(timeout=10)
            try:
                result = self.instance.save_commander_deck(
                    mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
                    edits=swap("Swamp", added),
                )
                return added, result
            except ValueError as error:
                return added, error

        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(attempt, ("Sol Ring", "Skullclamp")))
        successes = [(added, result) for added, result in results if isinstance(result, dict)]
        failures = [result for _, result in results if isinstance(result, ValueError)]
        self.assertEqual(len(successes), 1, results)
        self.assertEqual(len(failures), 1, results)
        self.assertIn("revision", str(failures[0]).casefold())
        current = self.instance.read_deck(saved["deck_id"])
        self.assertEqual(current["revision"], successes[0][1]["revision"])
        self.assertIn(f"1 {successes[0][0]}", current["deck_text"])
        self.assertEqual(current["section_card_counts"], {"Main": 99, "Commander": 1})

    def test_foil_add_then_remove_preserves_exact_printing(self):
        saved = self.save_new("Test Foil Printing")
        updated = self.instance.save_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
            edits=[
                {"action": "remove", **card("Swamp")},
                {"action": "add", **card("Sol Ring+", printing="WHO|[245]")},
            ],
        )
        foil_deck = self.instance.read_deck(saved["deck_id"])
        self.assertIn("1 Sol Ring+|WHO|[245]", foil_deck["deck_text"])
        final = self.instance.save_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=updated["revision"],
            edits=[
                {"action": "remove", **card("Sol Ring+", printing="WHO|[245]")},
                {"action": "add", **card("Swamp")},
            ],
        )
        self.assertNotEqual(final["revision"], updated["revision"])
        self.assertNotIn("Sol Ring", self.instance.read_deck(saved["deck_id"])["deck_text"])

    def test_unknown_unedited_source_row_rejects_a_save(self):
        saved = self.save_new("Test Unresolved Source")
        path = self.commander / "Test Unresolved Source.dck"
        original = path.read_text(encoding="utf-8")
        original = original.replace("49 Swamp", "48 Swamp") + "1 NeoForge Unknown Source Row\n"
        path.write_text(original, encoding="utf-8")
        before = path.read_bytes()
        current = self.instance.read_deck(saved["deck_id"])
        preview = self.instance.preview_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=current["revision"],
            edits=swap("Swamp", "Sol Ring"),
        )
        self.assertFalse(preview["valid"], preview)
        self.assertIn("unknown", str(preview["issues"]).casefold())
        with self.assertRaises(ValueError):
            self.instance.save_commander_deck(
                mode="update", deck_id=saved["deck_id"], revision=current["revision"],
                edits=swap("Swamp", "Sol Ring"),
            )
        self.assertEqual(path.read_bytes(), before)

    def test_removing_a_foil_basic_does_not_change_the_nonfoil_printing(self):
        rows = land_deck()
        rows[1]["quantity"] = 49
        rows.append(card("Forest+", printing="WHO|[204]"))
        saved = self.instance.save_commander_deck(
            mode="create", name="Test Mixed Foil Forest", cards=rows,
        )
        self.instance.save_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
            edits=[
                {"action": "remove", **card("Forest+", printing="WHO|[204]")},
                {"action": "add", **card("Swamp")},
            ],
        )
        updated = self.instance.read_deck(saved["deck_id"])
        self.assertIn("49 Forest|WHO|[204]", updated["deck_text"])
        self.assertNotIn("Forest+", updated["deck_text"])
        self.assertIn("50 Swamp", updated["deck_text"])
        self.assertEqual(updated["section_card_counts"], {"Main": 99, "Commander": 1})

    def test_removing_an_exact_nonfoil_printing_preserves_an_earlier_foil_row(self):
        rows = land_deck()
        rows[1]["quantity"] = 49
        rows.insert(1, card("Forest+", printing="WHO|[204]"))
        saved = self.instance.save_commander_deck(
            mode="create", name="Test Nonfoil Forest Removal", cards=rows,
        )
        self.instance.save_commander_deck(
            mode="update", deck_id=saved["deck_id"], revision=saved["revision"],
            edits=[
                {"action": "remove", **card("Forest", printing="WHO|[204]")},
                {"action": "add", **card("Swamp")},
            ],
        )
        updated = self.instance.read_deck(saved["deck_id"])
        self.assertIn("1 Forest+|WHO|[204]", updated["deck_text"])
        self.assertIn("48 Forest|WHO|[204]", updated["deck_text"])
        self.assertIn("50 Swamp", updated["deck_text"])
        self.assertEqual(updated["section_card_counts"], {"Main": 99, "Commander": 1})

    def test_replay_header_listing_and_empty_recording_rejection(self):
        recordings = self.data / "replays"
        recordings.mkdir(exist_ok=True)
        title = "Commander Regression Fixture"
        build = b"GIT"
        title_bytes = title.encode("utf-8")
        replay = recordings / "test-deck-regression.frp"
        replay.write_bytes(
            b"FRP1" + struct.pack(">iH", 2, len(build)) + build
            + struct.pack(">qH", 1794916800000, len(title_bytes)) + title_bytes
        )
        listed = self.invoke_tool("list_replays", query=title)
        self.assertEqual(listed["total"], 1)
        item = listed["items"][0]
        self.assertEqual(item["replay_id"], "recorded/test-deck-regression.frp")
        self.assertEqual(item["title"], title)
        self.assertEqual(item["replay_format"], 2)
        with self.assertRaises(ValueError):
            self.instance.replay_overview(replay_id=item["replay_id"])



if __name__ == "__main__":
    unittest.main()
