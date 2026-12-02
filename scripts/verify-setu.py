"""Run Kram's Java 25 adapter against an isolated, packaged Java 26 Setu broker."""

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
WINDOW = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}


def java_environment(home, expected):
    if home is None:
        raise ValueError(f"A Java {expected} home must be supplied")
    home = home.resolve()
    java = home / "bin" / ("java.exe" if os.name == "nt" else "java")
    result = subprocess.run([str(java), "-version"], capture_output=True, text=True, timeout=15, **WINDOW)
    version = result.stdout + result.stderr
    if result.returncode or not re.search(rf'version "{expected}(?:[.\"+-])', version):
        raise ValueError(f"Expected Java {expected} at {home}: {version.strip()}")
    env = dict(os.environ, JAVA_HOME=str(home), PATH=str(java.parent) + os.pathsep + os.environ.get("PATH", ""))
    return str(java), env, version.strip()


def stop(process):
    if process.poll() is not None:
        return
    if os.name == "nt":
        # Maven's .cmd launcher owns a Java child. Stop only this invocation's tree.
        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15, **WINDOW)
    else:
        # Each launch has its own session so a timed-out Maven child cannot survive.
        import signal
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=10)
    except subprocess.TimeoutExpired:
        if os.name != "nt":
            os.killpg(process.pid, signal.SIGKILL)
        else:
            process.kill()
        process.wait(timeout=10)


@contextmanager
def launched(command, *, cwd, env, log):
    with log.open("w", encoding="utf-8") as output:
        process = subprocess.Popen(command, cwd=cwd, env=env, stdout=output, stderr=subprocess.STDOUT,
                                   start_new_session=os.name != "nt", **WINDOW)
        try:
            yield process
        finally:
            stop(process)


def listening_port(log):
    for line in log.read_text(encoding="utf-8", errors="replace").splitlines():
        if "Setu listening on " in line:
            match = re.search(r"127\.0\.0\.1:(\d+)", line)
            if match and 0 < int(match[1]) <= 65535:
                return int(match[1])
    return None


def require_test_success(report):
    result = ET.parse(report).getroot()
    counts = {name: int(result.get(name, "-1")) for name in ("tests", "failures", "errors", "skipped")}
    if result.tag != "testsuite" or counts["tests"] < 1 or any(counts[name] != 0 for name in ("failures", "errors", "skipped")):
        raise ValueError(f"Live Setu test must execute successfully without skips: {counts}")
    return counts


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--setu-home", type=Path, default=ROOT.parent / "Setu", help="Packaged Setu checkout (read only)")
    parser.add_argument("--setu-java-home", type=Path, default=os.environ.get("SETU_JAVA_HOME"))
    parser.add_argument("--kram-java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--maven", default="mvn.cmd" if os.name == "nt" else "mvn")
    parser.add_argument("--storage-mode", choices=("IN_MEMORY", "FILE"), default="IN_MEMORY")
    parser.add_argument("--output-root", type=Path, default=ROOT / ".runtime/setu-live")
    args = parser.parse_args()
    evidence = None
    outcome = {"status": "failed", "storageMode": args.storage_mode}
    try:
        java, broker_env, outcome["brokerJava"] = java_environment(args.setu_java_home, 26)
        _, client_env, outcome["clientJava"] = java_environment(args.kram_java_home, 25)
        home = args.setu_home.resolve()
        jars = [path for path in (home / "setu-server/target").glob("setu-server-*.jar") if not path.name.endswith(("-sources.jar", "-javadoc.jar"))]
        if len(jars) != 1 or not (jars[0].parent / "lib").is_dir() or not (home / "config/jvm.options").is_file():
            raise ValueError("Package Setu first with Java 26: mvn -pl setu-server -am -DskipTests package")
        maven = shutil.which(args.maven)
        if maven is None:
            raise ValueError(f"Maven executable not found: {args.maven}")
        args.output_root.mkdir(parents=True, exist_ok=True)
        evidence = Path(tempfile.mkdtemp(prefix=args.storage_mode.lower() + "-", dir=args.output_root)).resolve()
        print(f"Setu verification evidence: {evidence}", flush=True)
        outcome["brokerJar"] = str(jars[0])
        outcome["brokerJarSha256"] = hashlib.sha256(jars[0].read_bytes()).hexdigest()
        config = evidence / "server.properties"
        config.write_text(f"bind.host=127.0.0.1\nbind.port=0\nstorage.mode={args.storage_mode}\ndata.dir=data\n", encoding="utf-8")
        broker_env.update(SETU_LOG_DIR=str(evidence / "logs"), SETU_LOG_LEVEL="INFO")
        command = [java, "-Xms64m", "-Xmx256m", "@" + str(home / "config/jvm.options"), "-Dsetu.log.level=INFO", "-jar", str(jars[0]), "--config", str(config)]
        broker_log, maven_log = evidence / "broker.log", evidence / "maven.log"
        with launched(command, cwd=evidence, env=broker_env, log=broker_log) as broker:
            deadline = time.monotonic() + 30
            port = None
            while time.monotonic() < deadline:
                if broker.poll() is not None:
                    raise RuntimeError(f"Setu exited before readiness; see {broker_log}")
                port = listening_port(broker_log)
                if port is not None:
                    break
                time.sleep(0.1)
            if port is None:
                raise TimeoutError(f"Setu did not become ready within 30 seconds; see {broker_log}")
            outcome["port"] = port
            client_env.update(KRAM_TEST_SETU_HOST="127.0.0.1", KRAM_TEST_SETU_PORT=str(port))
            command = [maven, "-B", "-ntp", "-Pcoverage", "-pl", "kram-broker-setu", "-am",
                       "-Dit.test=SetuLiveIT", "-Dfailsafe.failIfNoSpecifiedTests=false", "clean", "verify"]
            with launched(command, cwd=ROOT, env=client_env, log=maven_log) as client:
                if client.wait(timeout=300) != 0:
                    raise RuntimeError(f"Kram verification failed; see {maven_log}")
            if broker.poll() is not None:
                raise RuntimeError(f"Setu stopped during verification; see {broker_log}")
            report = ROOT / "kram-broker-setu/target/failsafe-reports/TEST-io.kram.broker.setu.SetuLiveIT.xml"
            outcome["tests"] = require_test_success(report)
            shutil.copy2(report, evidence / "test-results.xml")
            coverage = ROOT / "kram-broker-setu/target/site/jacoco/jacoco.xml"
            shutil.copy2(coverage, evidence / "coverage.xml")
            with (evidence / "coverage-gates.log").open("w", encoding="utf-8") as output:
                check = subprocess.run([sys.executable, str(ROOT / "scripts/check-coverage.py"), "--report", str(evidence / "coverage.xml"),
                                        "--gates", str(ROOT / "config/setu-coverage-gates.json")],
                                       stdout=output, stderr=subprocess.STDOUT, timeout=15, **WINDOW)
            if check.returncode:
                raise RuntimeError(f"Setu coverage floors failed; see {evidence / 'coverage-gates.log'}")
        outcome["status"] = "passed"
        print(f"Setu {args.storage_mode} verification passed", flush=True)
        return 0
    except (OSError, ValueError, RuntimeError, TimeoutError, subprocess.TimeoutExpired, ET.ParseError) as error:
        outcome["error"] = str(error)
        print(f"Setu verification failed: {error}", file=sys.stderr)
        return 1
    finally:
        if evidence is not None:
            (evidence / "result.json").write_text(json.dumps(outcome, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    raise SystemExit(main())
