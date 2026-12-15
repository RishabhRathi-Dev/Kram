"""Start an isolated, loopback-only Kram runtime for documentation capture.

Requires the packaged desktop Java/PostgreSQL binaries and a console-enabled
server build. Creates a fresh database, never opens an existing data directory,
and prints only the API origin and paths. Create DATA/stop or press Ctrl+C to stop.
"""
import argparse
import csv
import json
import os
from pathlib import Path
import queue
import secrets
import socket
import subprocess
import threading
import time
import uuid

ROOT = Path(__file__).resolve().parents[2]
FLAGS = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
EXT = ".exe" if os.name == "nt" else ""


def run(command, log=None):
    if log is not None:
        # PostgreSQL may inherit pg_ctl's output handles on Windows. A file keeps
        # subprocess.run from waiting for the long-lived server to close a pipe.
        with log.open("a", encoding="utf-8") as output:
            result = subprocess.run(list(map(str, command)), stdout=output, stderr=subprocess.STDOUT, **FLAGS)
        if result.returncode:
            raise RuntimeError(f"{command[0]} failed; inspect {log}")
        return ""
    result = subprocess.run(list(map(str, command)), capture_output=True, text=True, **FLAGS)
    if result.returncode:
        raise RuntimeError(f"{command[0]} failed: {result.stderr.strip() or result.stdout.strip()}")
    return result.stdout


def private_directory(path):
    path.mkdir(parents=True, exist_ok=False, mode=0o700)
    if os.name == "nt":
        identity = next(csv.reader(run(["whoami", "/user", "/fo", "csv", "/nh"]).splitlines()))
        sid = identity[1]
        if not sid.startswith("S-1-"):
            raise RuntimeError("Could not determine the current account SID.")
        run(["icacls", path, "/inheritance:r", "/grant:r", f"*{sid}:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F"])


def main():
    if os.name != "nt":
        os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, default=ROOT / "kram-desktop/target/distribution/KramAdmin/runtime")
    parser.add_argument("--data", type=Path, default=ROOT / ".runtime" / ("media-" + uuid.uuid4().hex[:12]))
    parser.add_argument("--lifetime", type=int, default=7200, help="Maximum runtime in seconds (default: 7200).")
    args = parser.parse_args()
    if args.lifetime < 1:
        parser.error("--lifetime must be positive")
    bundle, data = args.bundle.resolve(), args.data.resolve()
    java = bundle / "java/bin" / ("java" + EXT)
    pg = bundle / "postgres/bin"
    for required in [java, pg / ("initdb" + EXT), pg / ("pg_ctl" + EXT), ROOT / "kram-server/target/classes/console/index.html"]:
        if not required.is_file():
            parser.error(f"Missing build input: {required}")
    if data.exists():
        parser.error("--data must be a new directory; existing runtime data is never reused.")
    private_directory(data)
    database = data / "database"
    password = secrets.token_urlsafe(32)
    password_file, token_file = data / "db-password", data / "operator-token"
    password_file.write_text(password, encoding="utf-8")
    run([pg / ("initdb" + EXT), "-D", database, "-U", "postgres", "--auth-local=scram-sha-256", "--auth-host=scram-sha-256", "--encoding=UTF8", "--locale=C", "--pwfile=" + str(password_file)])
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    process, pg_started = None, False
    try:
        # Set before startup so cleanup also handles a partially successful start.
        pg_started = True
        options = f"-h 127.0.0.1 -p {port} -c unix_socket_directories= -c password_encryption=scram-sha-256 -c max_connections=40 -c fsync=on -c synchronous_commit=on"
        run([pg / ("pg_ctl" + EXT), "start", "-D", database, "-l", data / "postgres.log", "-o", options, "-w", "-t", "30"], log=data / "postgres-control.log")
        environment = dict(os.environ, KRAM_OFFLINE_DB_URL=f"jdbc:postgresql://127.0.0.1:{port}/postgres", KRAM_OFFLINE_DB_PASSWORD=password)
        classpath = os.pathsep.join([str(ROOT / "kram-server/target/classes"), str(ROOT / "kram-server/target/lib/*")])
        with (data / "runtime.log").open("w", encoding="utf-8") as errors:
            process = subprocess.Popen([str(java), "-cp", classpath, "io.kram.server.KramOfflineMain"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors, text=True, encoding="utf-8", env=environment, **FLAGS)
            readiness = queue.Queue()

            def receive():
                for line in process.stdout:
                    if line.startswith("KRAM_READY "):
                        readiness.put(json.loads(line.removeprefix("KRAM_READY ")))
                readiness.put(None)

            threading.Thread(target=receive, daemon=True).start()
            try:
                ready = readiness.get(timeout=60)
            except queue.Empty:
                raise RuntimeError(f"Kram readiness timed out; inspect {data / 'runtime.log'}") from None
            if ready is None:
                raise RuntimeError(f"Kram exited before readiness; inspect {data / 'runtime.log'}")
            token_file.write_text(ready["token"], encoding="utf-8")
            status = {"origin": "http://127.0.0.1:" + str(ready["port"]), "tokenFile": str(token_file), "data": str(data)}
            (data / "status.json").write_text(json.dumps(status, indent=2), encoding="utf-8")
            print(json.dumps(status), flush=True)
            deadline = time.monotonic() + args.lifetime
            while time.monotonic() < deadline and not (data / "stop").exists():
                if process.poll() is not None:
                    raise RuntimeError(f"Kram exited unexpectedly; inspect {data / 'runtime.log'}")
                time.sleep(0.5)
    except KeyboardInterrupt:
        pass
    finally:
        try:
            if process is not None and process.poll() is None:
                try:
                    process.stdin.write("stop\n")
                    process.stdin.flush()
                except OSError:
                    pass
                try:
                    process.wait(timeout=40)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)
        finally:
            token_file.unlink(missing_ok=True)
            if pg_started:
                run([pg / ("pg_ctl" + EXT), "stop", "-D", database, "-m", "fast", "-w", "-t", "30"])


if __name__ == "__main__":
    main()
