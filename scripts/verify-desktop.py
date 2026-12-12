"""Exercise the actual bundled Java/PostgreSQL lifecycle through the native bridge."""
import argparse
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[1]

class Runtime:
    def __init__(self, executable, bundle, data):
        self.bundle, self.data = bundle, data
        flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
        environment = dict(os.environ, JAVA_HOME=str(data / "no-host-jdk"))
        if os.name == "nt":
            windows = environment.get("SystemRoot", r"C:\Windows")
            environment["PATH"] = windows + os.pathsep + str(Path(windows) / "System32")
        self.process = subprocess.Popen([str(executable), "--runtime", str(bundle), "--data", str(data)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=environment, **flags)
        self.lines = queue.Queue()
        def receive():
            for line in self.process.stdout:
                self.lines.put(line)
            self.lines.put(None)
        threading.Thread(target=receive, daemon=True).start()
        try:
            self.status = self.read()
        except Exception:
            self.cleanup()
            for name in ["postgres.log", "runtime.log"]:
                path = data / name
                if path.exists():
                    print(path.read_text(errors="replace"))
            raise
        assert self.status["running"], self.status

    def read(self):
        line = self.lines.get(timeout=120)
        if line is None:
            raise RuntimeError(self.process.stderr.read())
        return json.loads(line)

    def command(self, **command):
        self.process.stdin.write(json.dumps(command) + "\n")
        self.process.stdin.flush()
        return self.read()

    def api(self, method, path, body=None):
        result = self.command(method=method, path=path, **({"body": body} if body is not None else {}))
        assert 200 <= result.get("status", 0) < 300, result
        return json.loads(result["body"])

    def close(self):
        try:
            if self.process.poll() is None:
                self.process.stdin.write("stop\n")
                self.process.stdin.flush()
                self.process.wait(timeout=90)
            assert self.process.returncode == 0, self.process.stderr.read()
        finally:
            self.cleanup()

    def cleanup(self):
        if self.process.poll() is None:
            self.process.kill()
            self.process.wait(timeout=10)
        database = self.data / "database"
        if (database / "PG_VERSION").exists():
            executable = self.bundle / "postgres/bin" / ("pg_ctl.exe" if os.name == "nt" else "pg_ctl")
            flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
            subprocess.run([str(executable), "stop", "-m", "fast", "-w", "-t", "30", "-D", str(database)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=40, **flags)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--executable", type=Path, default=ROOT / ("kram-desktop/target/debug/kram-offline.exe" if os.name == "nt" else "kram-desktop/target/debug/kram-offline"))
    parser.add_argument("--bundle", type=Path, default=ROOT / "kram-desktop/runtime")
    args = parser.parse_args()
    args.executable = args.executable.resolve()
    args.bundle = args.bundle.resolve()
    if os.name == "nt" and not str(args.bundle).startswith("\\\\?\\"):
        # Tauri resource_dir returns this Windows spelling. Keep the real GUI
        # regression in the process-level smoke test, not just a path unit test.
        spelling = str(args.bundle)
        args.bundle = Path("\\\\?\\UNC\\" + spelling[2:] if spelling.startswith("\\\\") else "\\\\?\\" + spelling)
    temporary = ROOT / ".runtime/desktop-verification"
    temporary.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="run-", dir=temporary) as directory:
        data = Path(directory)
        runtime = Runtime(args.executable, args.bundle, data)
        try:
            # A local untrusted process cannot use the API without the pipe-only bearer token.
            try:
                urllib.request.urlopen(runtime.status["apiOrigin"] + "/definitions", timeout=5)
                raise AssertionError("Unauthenticated loopback API was accepted")
            except urllib.error.HTTPError as error:
                assert error.code == 401
            definition = json.loads((ROOT / "examples/diamond.json").read_text())
            definition["name"] = "desktop-bundled-verification"
            definition["revision"] = 1
            for task in definition["tasks"]:
                task["type"] = "echo"
            assert runtime.api("POST", "/definitions/validate", definition)["valid"]
            published = runtime.api("POST", "/definitions", definition)
            run = runtime.api("POST", "/workflows", published)
            workflow_id = run["id"]
            deadline = time.monotonic() + 30
            while time.monotonic() < deadline:
                result = runtime.api("GET", "/workflows/" + workflow_id)
                if result["status"] == "COMPLETED":
                    break
                time.sleep(0.15)
            assert result["status"] == "COMPLETED", result
            backup = runtime.command(command="backup", passphrase="local verification passphrase")["backup"]
            assert "error" in runtime.command(command="restore", path=backup, passphrase="incorrect passphrase")
            assert runtime.command(command="start")["running"]
            assert runtime.api("GET", "/workflows/" + workflow_id)["status"] == "COMPLETED"
            assert runtime.command(command="restore", path=backup, passphrase="local verification passphrase")["restored"]
            assert runtime.command(command="start")["running"]
            assert runtime.api("GET", "/workflows/" + workflow_id)["status"] == "COMPLETED"
        finally:
            runtime.close()
        restarted = Runtime(args.executable, args.bundle, data)
        try:
            assert restarted.api("GET", "/workflows/" + workflow_id)["status"] == "COMPLETED"
        finally:
            restarted.close()
    print("PASS: bundled runtime start; authenticated execution; encrypted backup; wrong-passphrase preservation; restore; process restart; durable completed workflow; graceful shutdown")

if __name__ == "__main__":
    main()
