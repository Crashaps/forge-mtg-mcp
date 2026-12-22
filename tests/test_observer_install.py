"""Launcher installation checks use copied app files; never start a GUI."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from mcp_test import INSTALL, NO_WINDOW, ROOT

BUNDLE = ROOT / "build/solo-observer/build.json"
SCRIPT = ROOT / "scripts/install-solo-observer.ps1"
PWSH = shutil.which("pwsh")


@unittest.skipUnless(INSTALL and PWSH and BUNDLE.is_file(), "Build the solo observer and set FORGE_INSTALL; PowerShell 7 required.")
class ObserverInstallTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="forge-observer-install-")
        self.root = Path(self.temp.name)
        self.install = self.root / "Neo Forge test"
        self.app = self.install / "app"
        self.app.mkdir(parents=True)
        shutil.copyfile(INSTALL / "app/neo.jar", self.app / "neo.jar")
        text = (INSTALL / "app/NeoForge.cfg").read_text(encoding="utf-8")
        text = re.sub(r"(?m)^app\.classpath=\$APPDIR[\\/]forge-solo-observer-[a-f0-9]{12}\.jar\n", "", text)
        text = re.sub(r"(?m)^java-options=-Dneo\.liveObserverDir=[^\n]*\n", "", text)
        self.original = text.replace("\n", "\r\n").encode("utf-8")
        (self.app / "NeoForge.cfg").write_bytes(self.original)
        self.original_jar = hashlib.sha256((self.app / "neo.jar").read_bytes()).hexdigest()

    def tearDown(self):
        self.temp.cleanup()

    def invoke(self, *extra, expected=0):
        result = subprocess.run(
            [PWSH, "-NoLogo", "-NoProfile", "-NonInteractive", "-File", str(SCRIPT),
             "-Install", str(self.install), "-BackupRoot", str(self.root / "backups"),
             "-ObserverDir", str(self.root / "Watch data space"), *extra],
            capture_output=True, text=True, encoding="utf-8", creationflags=NO_WINDOW, timeout=30)
        if expected == 0:
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            return json.loads(result.stdout)
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        return result

    def test_install_is_idempotent_reversible_and_preserves_engine(self):
        first = self.invoke()
        cfg = (self.app / "NeoForge.cfg").read_bytes()
        self.assertTrue(first["config_changed"])
        self.assertNotIn(b"\r\r\n", cfg)
        self.assertNotIn(b"\n", cfg.replace(b"\r\n", b""))
        self.assertEqual(cfg.count(b"app.classpath=$APPDIR\\forge-solo-observer-"), 1)
        self.assertLess(cfg.index(b"forge-solo-observer-"), cfg.index(b"neo.jar"))
        self.assertEqual(cfg.count(b"java-options=-Dneo.liveObserverDir="), 1)
        self.assertEqual((Path(first["backup"]) / "NeoForge.cfg").read_bytes(), self.original)
        self.assertTrue(Path(first["overlay"]).is_file())
        second = self.invoke()
        self.assertFalse(second["config_changed"])
        self.assertEqual((self.app / "NeoForge.cfg").read_bytes(), cfg)
        removed = self.invoke("-Uninstall")
        self.assertTrue(removed["config_changed"])
        self.assertEqual((self.app / "NeoForge.cfg").read_bytes(), self.original)
        self.assertEqual(hashlib.sha256((self.app / "neo.jar").read_bytes()).hexdigest(), self.original_jar)

    def test_tampered_bundle_is_rejected_before_config_change(self):
        manifest = json.loads(BUNDLE.read_text(encoding="utf-8-sig"))
        manifest["jar_sha256"] = "0" * 64
        altered = self.root / "tampered.json"
        altered.write_text(json.dumps(manifest), encoding="utf-8")
        self.invoke("-Bundle", str(altered), expected=1)
        self.assertEqual((self.app / "NeoForge.cfg").read_bytes(), self.original)

    def test_wrong_engine_is_rejected_before_config_change(self):
        with (self.app / "neo.jar").open("ab") as stream:
            stream.write(b"wrong engine bytes")
        self.invoke(expected=1)
        self.assertEqual((self.app / "NeoForge.cfg").read_bytes(), self.original)


if __name__ == "__main__":
    unittest.main()
