"""Stage already-built Windows desktop release assets; never rebuild or publish."""
import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import tempfile
import tomllib
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
IDENTIFIER = r"(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
VERSION = re.compile(rf"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-{IDENTIFIER}(?:\.{IDENTIFIER})*)?")
SHA256 = re.compile(r"[0-9a-fA-F]{64}")
PRIVATE_NAMES = {"db-password", "profiles.json", "installation.json", "runtime.lock",
                 "restore-journal.json", "postgres.log", "runtime.log", "postmaster.pid", "pg_version"}


def is_link(path):
    try:
        info = path.lstat()
    except FileNotFoundError:
        return False
    return stat.S_ISLNK(info.st_mode) or bool(getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400))


def owned_path(root, relative):
    """Reject symlink/junction redirection before reading or mutating known paths."""
    path = root
    for component in Path(relative).parts:
        if component in {".", ".."} or Path(component).is_absolute():
            raise ValueError("Unsafe owned path")
        path = path / component
        if is_link(path):
            raise ValueError(f"Symlinks and junctions are not release inputs: {path}")
    if not path.resolve().is_relative_to(root):
        raise ValueError("Release path escaped the repository")
    return path


def read_json(path):
    with path.open(encoding="utf-8") as source:
        value = json.load(source)
    if not isinstance(value, dict):
        raise ValueError(f"Expected a JSON object: {path.name}")
    return value


def release_version(root):
    desktop = owned_path(root, "kram-desktop")
    with owned_path(root, "kram-desktop/Cargo.toml").open("rb") as source:
        cargo = tomllib.load(source)
    with owned_path(root, "kram-desktop/Cargo.lock").open("rb") as source:
        lock = tomllib.load(source)
    tauri = read_json(owned_path(root, "kram-desktop/tauri.conf.json"))
    package = read_json(owned_path(root, "kram-desktop/package.json"))
    package_lock = read_json(owned_path(root, "kram-desktop/package-lock.json"))
    own_packages = [item for item in lock.get("package", []) if item.get("name") == "kram-desktop"]
    if len(own_packages) != 1:
        raise ValueError("Cargo.lock must contain exactly one kram-desktop package")
    versions = {
        "Cargo.toml": cargo.get("package", {}).get("version"),
        "Cargo.lock": own_packages[0].get("version"),
        "tauri.conf.json": tauri.get("version"),
        "package.json": package.get("version"),
        "package-lock.json": package_lock.get("version"),
        "package-lock.json packages['']": package_lock.get("packages", {}).get("", {}).get("version"),
    }
    version = versions["Cargo.toml"]
    if not isinstance(version, str) or VERSION.fullmatch(version) is None:
        raise ValueError("Desktop version must be X.Y.Z with an optional SemVer prerelease; build metadata is unsupported")
    if any(value != version for value in versions.values()):
        raise ValueError(f"Desktop version mismatch: {json.dumps(versions, sort_keys=True)}")
    product = tauri.get("productName")
    if not isinstance(product, str) or not product.strip() or any(character in product for character in '/\\:*?"<>|') or any(ord(character) < 32 for character in product):
        raise ValueError("Tauri productName must be a safe Windows filename")
    return desktop, version, product


def manifest_path(name):
    if not isinstance(name, str) or not name or "\\" in name or any(character in name for character in ':*?"<>|') or any(ord(character) < 32 for character in name):
        raise ValueError("Unsafe runtime manifest path")
    path = PurePosixPath(name)
    if path.is_absolute() or path.as_posix() != name or any(part in {".", ".."} for part in path.parts):
        raise ValueError(f"Unsafe runtime manifest path: {name}")
    if any(part.lower() in PRIVATE_NAMES for part in path.parts):
        raise ValueError(f"User data cannot enter a release: {name}")
    if len(path.parts) == 1:
        allowed = name in {"kram.jar", "THIRD_PARTY_NOTICES.txt"}
    elif path.parts[0] == "java":
        allowed = path.parts[1] in {"bin", "conf", "legal", "lib"} or name == "java/release"
    elif path.parts[0] == "postgres":
        allowed = path.parts[1] in {"bin", "lib", "share"}
    elif path.parts[0] == "lib":
        allowed = len(path.parts) == 2 and path.suffix == ".jar"
    else:
        allowed = False
    if not allowed:
        raise ValueError(f"Unexpected runtime payload: {name}")
    return name


def portable_inputs(portable):
    manifest_file = portable / "runtime/manifest.json"
    if is_link(portable / "runtime") or is_link(manifest_file):
        raise ValueError("Runtime manifest cannot be a symlink or junction")
    manifest_bytes = manifest_file.read_bytes()
    manifest = json.loads(manifest_bytes)
    if not isinstance(manifest, dict):
        raise ValueError("Runtime manifest must be a JSON object")
    files = manifest.get("files")
    if type(manifest.get("format")) is not int or manifest["format"] != 1 or manifest.get("javaMajor") != 25 or not isinstance(files, dict) or not files:
        raise ValueError("Unsupported or incomplete runtime manifest")
    for name, digest in files.items():
        manifest_path(name)
        if not isinstance(digest, str) or SHA256.fullmatch(digest) is None:
            raise ValueError(f"Invalid runtime checksum: {name}")
    required = {"java/bin/java.exe", "java/lib/modules", "java/release", "postgres/bin/initdb.exe",
                "postgres/bin/pg_ctl.exe", "postgres/bin/postgres.exe", "kram.jar", "THIRD_PARTY_NOTICES.txt"}
    if not required.issubset(files) or not any(name.startswith("lib/") for name in files):
        raise ValueError("Runtime manifest lacks required Java, PostgreSQL, or Kram files")
    expected = {"KramAdmin.exe", "kram-offline.exe", "runtime/manifest.json"} | {f"runtime/{name}" for name in files}
    directories = {parent.as_posix() for name in expected for parent in PurePosixPath(name).parents if parent != PurePosixPath(".")}
    actual = set()
    for path in portable.rglob("*"):
        relative = path.relative_to(portable).as_posix()
        if is_link(path):
            raise ValueError(f"Symlinks and junctions cannot enter a portable release: {relative}")
        mode = path.stat().st_mode
        if stat.S_ISDIR(mode):
            if relative not in directories:
                raise ValueError(f"Unexpected portable directory: {relative}")
        elif stat.S_ISREG(mode):
            actual.add(relative)
        else:
            raise ValueError(f"Unsupported portable file type: {relative}")
    if actual != expected:
        raise ValueError(f"Portable files differ from the runtime manifest; missing={sorted(expected - actual)}, unexpected={sorted(actual - expected)}")
    for name in ["KramAdmin.exe", "kram-offline.exe"]:
        if (portable / name).stat().st_size == 0:
            raise ValueError(f"Empty desktop executable: {name}")
    return sorted(expected), files, manifest_bytes


class HashingWriter:
    """A non-seekable output lets ZIP stream final bytes once, including headers."""
    def __init__(self, destination):
        self.destination = destination
        self.digest = hashlib.sha256()
        self.bytes = 0

    def write(self, data):
        count = self.destination.write(data)
        if count != len(data):
            raise OSError("Incomplete release asset write")
        self.digest.update(data)
        self.bytes += count
        return count

    def tell(self):
        return self.bytes

    def flush(self):
        self.destination.flush()

    def asset(self, name):
        return {"name": name, "sha256": self.digest.hexdigest(), "bytes": self.bytes}


def copy_installer(source, destination):
    with source.open("rb") as incoming, destination.open("xb") as outgoing:
        writer = HashingWriter(outgoing)
        for block in iter(lambda: incoming.read(1024 * 1024), b""):
            writer.write(block)
        if writer.bytes == 0:
            raise ValueError("The Windows installer is empty")
        return writer.asset(destination.name)


def zip_portable(source, destination, names, checksums, manifest_bytes):
    with destination.open("xb") as outgoing:
        writer = HashingWriter(outgoing)
        with zipfile.ZipFile(writer, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9, allowZip64=True) as archive:
            # Stable timestamps and POSIX archive separators make identical inputs reproducible.
            directory = zipfile.ZipInfo("KramAdmin/", (1980, 1, 1, 0, 0, 0))
            directory.external_attr = (stat.S_IFDIR | 0o755) << 16 | 0x10
            archive.writestr(directory, b"")
            for name in names:
                entry = zipfile.ZipInfo(f"KramAdmin/{name}", (1980, 1, 1, 0, 0, 0))
                entry.compress_type = zipfile.ZIP_DEFLATED
                entry.external_attr = (stat.S_IFREG | (0o755 if name.endswith(".exe") else 0o644)) << 16
                digest = hashlib.sha256()
                incoming = io.BytesIO(manifest_bytes) if name == "runtime/manifest.json" else (source / name).open("rb")
                with incoming, archive.open(entry, "w", force_zip64=True) as output:
                    for block in iter(lambda: incoming.read(1024 * 1024), b""):
                        digest.update(block)
                        output.write(block)
                expected = checksums.get(name.removeprefix("runtime/")) if name.startswith("runtime/") else None
                if expected is not None and digest.hexdigest() != expected.lower():
                    raise ValueError(f"Runtime checksum mismatch: {name}")
        return writer.asset(destination.name)


def remove_owned_tree(path, target):
    resolved = path.resolve()
    if is_link(path) or resolved.parent != target or not path.name.startswith(".release-assets-"):
        raise ValueError("Refusing to remove a directory outside owned release staging")
    shutil.rmtree(path)


def prepare_release(root, commit, tag=None):
    root = Path(root).resolve()
    if not isinstance(commit, str) or re.fullmatch(r"[0-9a-fA-F]{40}", commit) is None:
        raise ValueError("--commit must be exactly 40 hexadecimal characters")
    _, version, product = release_version(root)
    canonical_tag = f"desktop-v{version}"
    if tag is not None and tag != canonical_tag:
        raise ValueError(f"Release tag must match {canonical_tag}")
    target = owned_path(root, "kram-desktop/target")
    installer = owned_path(root, f"kram-desktop/target/release/bundle/nsis/{product}_{version}_x64-setup.exe")
    portable = owned_path(root, "kram-desktop/target/distribution/KramAdmin")
    output = owned_path(root, "kram-desktop/target/release-assets")
    if not installer.is_file() or not portable.is_dir():
        raise ValueError("Build the exact Windows NSIS installer and portable distribution before staging a release")
    if output.exists() and not output.is_dir():
        raise ValueError("Release output must be a directory")
    names, checksums, manifest_bytes = portable_inputs(portable)
    staging = Path(tempfile.mkdtemp(prefix=".release-assets-stage-", dir=target)).resolve()
    previous = target / f".release-assets-previous-{uuid.uuid4()}"
    try:
        stem = f"KramAdmin-{version}-windows-x64"
        assets = [copy_installer(installer, staging / f"{stem}-setup.exe"),
                  zip_portable(portable, staging / f"{stem}-portable.zip", names, checksums, manifest_bytes)]
        metadata = {"format": 1, "productName": product, "version": version, "tag": canonical_tag,
                    "prerelease": "-" in version, "commit": commit.lower(), "platform": "windows",
                    "architecture": "x64", "assets": assets}
        (staging / "SHA256SUMS").write_text("".join(f"{asset['sha256']}  {asset['name']}\n" for asset in assets), encoding="utf-8", newline="\n")
        (staging / "release-metadata.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8", newline="\n")
        # Publish a complete directory, retaining the previous result if replacement fails.
        if output.exists():
            output.rename(previous)
        try:
            staging.rename(output)
        except OSError:
            if previous.exists():
                previous.rename(output)
            raise
        if previous.exists():
            remove_owned_tree(previous, target)
        return metadata
    finally:
        if staging.exists():
            remove_owned_tree(staging, target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--commit", required=True, help="Full 40-character source commit")
    parser.add_argument("--tag", help="Optional desktop-v<version> tag to validate")
    args = parser.parse_args()
    try:
        metadata = prepare_release(ROOT, args.commit, args.tag)
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
    print(json.dumps(metadata, indent=2))


if __name__ == "__main__":
    main()
