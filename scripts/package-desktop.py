"""Build a native Kram Admin distribution with Java and PostgreSQL already present.

Downloads occur only here, on the build machine. The installed desktop never
downloads its execution runtime. The host JDK must be Java 25 and match the target.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tarfile
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DESKTOP = ROOT / "kram-desktop"
POSTGRES_VERSION = "18.7.0"
MAVEN = "https://repo.maven.apache.org/maven2/io/zonky/test/postgres"


def run(command, cwd=ROOT, environment=None):
    flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
    subprocess.run(list(map(str, command)), cwd=cwd, env=environment, check=True, **flags)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def reset_owned(path):
    resolved = path.resolve()
    if not resolved.is_relative_to(DESKTOP.resolve()) or resolved == DESKTOP.resolve():
        raise ValueError("Refusing to replace a directory outside kram-desktop")
    if resolved.exists():
        shutil.rmtree(resolved)
    resolved.mkdir(parents=True)


def extract_postgres(artifact, destination):
    with zipfile.ZipFile(artifact) as jar:
        archives = [name for name in jar.namelist() if name.endswith(".txz")]
        if len(archives) != 1:
            raise ValueError("Expected one PostgreSQL native archive")
        with tarfile.open(fileobj=io.BytesIO(jar.read(archives[0])), mode="r:xz") as archive:
            for entry in archive.getmembers():
                target = (destination / entry.name).resolve()
                if not target.is_relative_to(destination.resolve()):
                    raise ValueError("Unsafe PostgreSQL archive path")
                if entry.issym() or entry.islnk():
                    # Official Linux bundles use relative library symlinks. Keep them inside the bundle.
                    linked = (target.parent / entry.linkname).resolve()
                    if Path(entry.linkname).is_absolute() or not linked.is_relative_to(destination.resolve()):
                        raise ValueError("Unsafe PostgreSQL archive link")
            archive.extractall(destination, filter="data")


def postgres_artifact(cache, platform_name):
    artifact = f"embedded-postgres-binaries-{platform_name}"
    filename = f"{artifact}-{POSTGRES_VERSION}.jar"
    url = f"{MAVEN}/{artifact}/{POSTGRES_VERSION}/{filename}"
    target = cache / filename
    # Maven Central publishes the checksum beside each immutable versioned artifact.
    expected = urllib.request.urlopen(url + ".sha512", timeout=30).read().decode().strip().split()[0]
    if len(expected) != 128:
        raise ValueError("Invalid Maven Central checksum response")
    if not target.exists():
        temporary = target.with_suffix(".download")
        with urllib.request.urlopen(url, timeout=120) as source, temporary.open("wb") as output:
            shutil.copyfileobj(source, output)
        temporary.replace(target)
    if hashlib.sha512(target.read_bytes()).hexdigest() != expected:
        raise ValueError("PostgreSQL download checksum mismatch")
    return target, url


def platform_target():
    architecture = platform.machine().lower()
    arm = architecture in {"aarch64", "arm64"}
    system = platform.system()
    if system == "Windows" and not arm:
        return "windows-amd64"
    if system == "Darwin":
        return "darwin-arm64v8" if arm else "darwin-amd64"
    if system == "Linux":
        return "linux-arm64v8" if arm else "linux-amd64"
    raise ValueError("Build on Windows x64, macOS, or glibc Linux for the matching architecture")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--maven", default="mvn")
    parser.add_argument("--skip-java-build", action="store_true")
    parser.add_argument("--skip-console-build", action="store_true")
    parser.add_argument("--skip-native-build", action="store_true")
    parser.add_argument("--bundle-installer", action="store_true", help="Also invoke the installed cargo-tauri CLI to build the platform installer")
    args = parser.parse_args()
    if not args.java_home:
        parser.error("Set JAVA_HOME or pass --java-home with a Java 25 JDK")
    jdk = args.java_home.resolve()
    suffix = ".exe" if os.name == "nt" else ""
    release = (jdk / "release").read_text()
    if 'JAVA_VERSION="25' not in release:
        parser.error("The bundled runtime requires JDK 25")
    environment = dict(os.environ, JAVA_HOME=str(jdk), NO_COLOR="true")
    environment["PATH"] = str(jdk / "bin") + os.pathsep + environment.get("PATH", "")
    if not args.skip_java_build:
        run([args.maven, "-B", "-ntp", "-Pconsole", "-pl", "kram-server", "-am", "-DskipTests", "clean", "package"], environment=environment)
    if not args.skip_console_build:
        run(["trunk", "build", "--release", "--locked", "--public-url", "./", "--dist", str(DESKTOP / "web")], ROOT / "kram-console", environment)
    if not (DESKTOP / "web/index.html").exists():
        raise ValueError("Build the shared console before packaging")
    cache = ROOT / ".runtime/desktop-build-cache"
    cache.mkdir(parents=True, exist_ok=True)
    artifact, artifact_url = postgres_artifact(cache, platform_target())
    runtime = DESKTOP / "runtime"
    reset_owned(runtime)
    run([jdk / "bin" / f"jlink{suffix}", "--add-modules", "java.se,jdk.httpserver,jdk.crypto.ec,jdk.unsupported",
         "--strip-debug", "--no-header-files", "--no-man-pages", "--output", runtime / "java"], environment=environment)
    extract_postgres(artifact, runtime / "postgres")
    if os.name == "nt":
        # PostgreSQL's MSVC build needs the redistributable C/C++ runtime on a
        # fresh Windows machine. The matching JDK already carries these DLLs.
        for name in ["msvcp140.dll", "vcruntime140.dll", "vcruntime140_1.dll"]:
            source = runtime / "java/bin" / name
            if not source.is_file():
                raise ValueError(f"The selected Windows JDK is missing {name}")
            shutil.copy2(source, runtime / "postgres/bin" / name)
    server = ROOT / "kram-server/target/kram-server-1.0.0-SNAPSHOT.jar"
    if not server.exists():
        raise ValueError("Build kram-server first")
    shutil.copy2(server, runtime / "kram.jar")
    shutil.copytree(server.parent / "lib", runtime / "lib")
    notices = f"""Kram Admin runtime bundle

Java runtime: generated by jlink from {jdk.name}; vendor licenses are retained under java/legal.
PostgreSQL {POSTGRES_VERSION}: {artifact_url}
PostgreSQL license: https://www.postgresql.org/about/licence/
Native binary packaging: https://github.com/zonkyio/embedded-postgres-binaries

The application uses Tauri (MIT OR Apache-2.0), Rust crates pinned in Cargo.lock,
and Kram's Maven runtime dependencies retained in lib/. Their original JAR
license notices are retained. No credentials or user data are included.
"""
    (runtime / "THIRD_PARTY_NOTICES.txt").write_text(notices, encoding="utf-8")
    manifest = {"format": 1, "javaMajor": 25, "postgresMajor": int(POSTGRES_VERSION.split(".")[0]),
                "engineVersion": "1.0.0-SNAPSHOT", "files": {}}
    for path in sorted(runtime.rglob("*")):
        if path.is_file():
            manifest["files"][path.relative_to(runtime).as_posix()] = sha256(path)
    (runtime / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    if not args.skip_native_build:
        run(["cargo", "build", "--release", "--locked"], DESKTOP, environment)
        portable = DESKTOP / "target/distribution/KramAdmin"
        reset_owned(portable)
        shutil.copy2(DESKTOP / "target/release" / f"kram-desktop{suffix}", portable / f"KramAdmin{suffix}")
        shutil.copy2(DESKTOP / "target/release" / f"kram-offline{suffix}", portable / f"kram-offline{suffix}")
        shutil.copytree(runtime, portable / "runtime", symlinks=True)
        print(f"Portable distribution: {portable}")
    if args.bundle_installer:
        npm = "npm.cmd" if os.name == "nt" else "npm"
        run([npm, "ci", "--ignore-scripts"], DESKTOP, environment)
        run([npm, "exec", "--", "tauri", "build", "--bundles", "nsis" if os.name == "nt" else "dmg" if platform.system() == "Darwin" else "deb"], DESKTOP, environment)
        # The bundler may enable additional production features; the portable
        # executable must match the installer binary exactly.
        portable = DESKTOP / "target/distribution/KramAdmin"
        if portable.is_dir():
            shutil.copy2(DESKTOP / "target/release" / f"kram-desktop{suffix}", portable / f"KramAdmin{suffix}")
    print(f"Bundled Java 25 and PostgreSQL {POSTGRES_VERSION}; all runtime files checksummed.")


if __name__ == "__main__":
    main()
