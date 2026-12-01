"""Provision a separate development worker JWT; the Python worker needs no JVM."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", type=Path, default=Path(".runtime"))
    parser.add_argument("--java", default="java")
    parser.add_argument("--force", action="store_true", help="Replace an existing Python worker token")
    args = parser.parse_args()
    destination = args.runtime / "secrets/python-worker-token"
    if destination.exists() and not args.force:
        parser.error("Python worker token already exists; use --force to renew it")
    signing_key = args.runtime / "secrets/jwt-private.jwk"
    if not signing_key.is_file():
        parser.error("Provision development credentials with scripts/provision-dev.py first")
    root = Path(__file__).resolve().parents[2]
    classpath = os.pathsep.join([str(root / "kram-server/target/classes"),
                                str(root / "kram-server/target/lib/*")])
    flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
    result = subprocess.run([args.java, "-cp", classpath, "io.kram.security.IdentityTool", "token",
                             str(signing_key), "python-worker", "worker",
                             "worker:register workflow:read task:claim task:act", "86400"],
                            capture_output=True, text=True, timeout=30, **flags)
    if result.returncode:
        raise RuntimeError("IdentityTool failed. Build the runtime distribution and check --java and credentials.")
    token = result.stdout.strip()
    if token.count(".") != 2:
        raise RuntimeError("IdentityTool did not return a JWT")
    if os.name != "nt":
        os.umask(0o077)
    if args.force:
        # Workers reread this file on every request; renewal must never expose a
        # temporarily empty or partially written token.
        fd, temporary = tempfile.mkstemp(prefix=".python-worker-", dir=destination.parent)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as output:
                output.write(token)
            os.replace(temporary, destination)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)
    else:
        with destination.open("x", encoding="utf-8") as output:
            output.write(token)
    if os.name != "nt":
        destination.chmod(0o600)
    print(f"Wrote development token for python-worker to {destination}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
