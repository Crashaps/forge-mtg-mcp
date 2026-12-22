"""Headless stdio integration client shared by the port regression tests."""

import concurrent.futures
import json
import os
import shutil
import subprocess
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
INSTALL = Path(os.environ["FORGE_INSTALL"]).resolve() if os.environ.get("FORGE_INSTALL") else None
JAVA = Path(os.environ.get("FORGE_TEST_JAVA", shutil.which("java") or "java"))
LOGS = Path(os.environ.get("FORGE_TEST_LOG_DIR", ROOT.parent / "porting-plans" / "test-logs"))
NO_WINDOW = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0


def require_runtime():
    import unittest
    if INSTALL is None or not (INSTALL / "res").is_dir():
        raise unittest.SkipTest("Set FORGE_INSTALL to a Forge installation with res/.")
    if not JAVA.is_file():
        raise unittest.SkipTest("Set FORGE_TEST_JAVA to a Java executable.")
    if not (ROOT / "build/classes/mtgmcp/McpServer.class").is_file():
        raise unittest.SkipTest("Build the Java bridge before running integration tests.")


def classpath():
    if (INSTALL / "app").is_dir():
        runtime = str(INSTALL / "app" / "*")
    else:
        jars = sorted(INSTALL.glob("forge-gui-desktop-*-jar-with-dependencies.jar"))
        if len(jars) != 1:
            raise RuntimeError("Expected one Forge fat jar or an app/ directory.")
        runtime = str(jars[0])
    return str(ROOT / "build/classes") + os.pathsep + runtime


def options(data, profile):
    return [
        "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8",
        f"-Dforge.mcp.install={INSTALL}", f"-Dforge.mcp.data={data}",
        f"-Dforge.mcp.decks={data / 'decks'}", f"-Dforge.mcp.profile={profile}",
        "-Xmx2g", "-cp", classpath(),
    ]


def cleanup_workspace(workspace):
    """Unlink owned resource junctions before temporary directory cleanup."""
    workspace = Path(workspace).resolve()
    for base, directories, _ in os.walk(workspace, followlinks=False):
        for name in list(directories):
            path = Path(base) / name
            if path.is_symlink() or (hasattr(path, "is_junction") and path.is_junction()):
                assert path.parent.resolve().is_relative_to(workspace), path
                assert path.resolve() == (INSTALL / "res").resolve(), path
                os.rmdir(path)
                directories.remove(name)


class Mcp:
    def __init__(self, data, profile, label="mcp", extra_options=()):
        LOGS.mkdir(parents=True, exist_ok=True)
        self.log_path = LOGS / f"{label}-{os.getpid()}-{time.time_ns()}.log"
        self.log = self.log_path.open("w", encoding="utf-8")
        self.process = subprocess.Popen(
            [str(JAVA), *extra_options, *options(Path(data), Path(profile)), "mtgmcp.McpServer"],
            cwd=ROOT, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.log,
            text=True, encoding="utf-8", bufsize=1, creationflags=NO_WINDOW,
        )
        self.lock = threading.Lock()
        self.pending = {}
        self.counter = 0
        self.protocol_error = None
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        self.rpc("initialize", protocolVersion="2025-06-18",
                 clientInfo={"name": "forge-port-tests", "version": "1"})
        self.notify("notifications/initialized")

    def _read(self):
        try:
            for line in self.process.stdout:
                message = json.loads(line)
                if "id" in message:
                    with self.lock:
                        future = self.pending.pop(message["id"], None)
                    if future:
                        future.set_result(message)
        except Exception as error:
            self.protocol_error = error
        finally:
            with self.lock:
                pending = list(self.pending.values())
                self.pending.clear()
            for future in pending:
                future.set_exception(RuntimeError(f"MCP closed. See {self.log_path}. Protocol error: {self.protocol_error}"))

    def notify(self, method, **params):
        with self.lock:
            self.process.stdin.write(json.dumps({"jsonrpc": "2.0", "method": method, "params": params}) + "\n")
            self.process.stdin.flush()

    def exchange(self, message, timeout=60):
        with self.lock:
            self.counter += 1
            identifier = self.counter
            future = concurrent.futures.Future()
            self.pending[identifier] = future
            self.process.stdin.write(json.dumps({**message, "id": identifier}) + "\n")
            self.process.stdin.flush()
        return future.result(timeout=timeout)

    def rpc(self, method, timeout=60, **params):
        message = self.exchange({"jsonrpc": "2.0", "method": method, "params": params}, timeout)
        if "error" in message:
            raise ValueError(message["error"])
        return message["result"]

    def tool(self, tool_name, **arguments):
        return self.rpc("tools/call", name=tool_name, arguments=arguments)

    def data(self, tool_name, **arguments):
        result = self.tool(tool_name, **arguments)
        if result.get("isError"):
            raise ValueError(result["content"][0]["text"])
        value = result.get("structuredContent")
        return value if value is not None else json.loads(result["content"][0]["text"])

    def text(self, tool_name, **arguments):
        result = self.tool(tool_name, **arguments)
        if result.get("isError"):
            raise ValueError(result["content"][0]["text"])
        return result["content"][0]["text"]

    def close(self):
        if self.process.stdin and not self.process.stdin.closed:
            self.process.stdin.close()
        try:
            self.process.wait(timeout=8)
        except subprocess.TimeoutExpired:
            self.process.terminate()
            self.process.wait(timeout=5)
        self.reader.join(timeout=2)
        self.process.stdout.close()
        self.log.close()
        assert self.protocol_error is None, self.protocol_error


TOOLS = {}
NAMES = {
    "list_decks": "forge_decks", "read_deck": "forge_read_deck",
    "search_cards": "forge_search_cards", "preview_commander_deck": "forge_preview_commander_deck",
    "save_commander_deck": "forge_save_commander_deck", "list_replays": "forge_replays",
    "replay_overview": "forge_replay_overview", "read_replay": "forge_read_replay",
}


class DeckClient:
    """Give the original behavior cases the same calls, through the real Java MCP."""
    def __init__(self, data, profile):
        self.mcp = Mcp(data, profile)
        advertised = {row["name"]: row for row in self.mcp.rpc("tools/list")["tools"]}
        TOOLS.update({old: advertised[new] for old, new in NAMES.items()})

    def close(self):
        self.mcp.close()

    def __getattr__(self, name):
        target = NAMES.get(name)
        if target is None:
            raise AttributeError(name)
        def invoke(*positional, **arguments):
            if positional:
                assert len(positional) == 1 and name == "read_deck"
                arguments["deck_id"] = positional[0]
            if name == "list_decks":
                arguments.setdefault("scope", "my")
            return self.mcp.data(target, **arguments)
        return invoke


def call_tool(instance, request):
    return instance.mcp.tool(NAMES[request["name"]], **request.get("arguments", {}))
