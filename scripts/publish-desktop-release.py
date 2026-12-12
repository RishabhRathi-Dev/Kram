"""Verify one CI build's desktop assets, then publish its existing version tag.

Publication never creates/moves tags or replaces an existing GitHub release.
Use --check-only to validate a downloaded artifact without network access.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
IDENTIFIER = r"(?:0|[1-9][0-9]*|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
VERSION = re.compile(rf"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)(?:-{IDENTIFIER}(?:\.{IDENTIFIER})*)?")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_assets(directory, tag, commit):
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("Expected the exact lowercase 40-character build commit")
    version = tag.removeprefix("desktop-v")
    if tag != "desktop-v" + version or not VERSION.fullmatch(version):
        raise ValueError("Expected a desktop-v<version> tag")
    names = [f"KramAdmin-{version}-windows-x64-setup.exe", f"KramAdmin-{version}-windows-x64-portable.zip"]
    expected = set(names + ["SHA256SUMS", "release-metadata.json"])
    if directory.is_symlink() or not directory.is_dir():
        raise ValueError("Expected a regular release artifact directory")
    entries = list(directory.iterdir())
    if {entry.name for entry in entries} != expected or any(entry.is_symlink() or not entry.is_file() for entry in entries):
        raise ValueError("Release artifact must contain exactly the expected installer, ZIP, checksums, and metadata")
    metadata = json.loads((directory / "release-metadata.json").read_text(encoding="utf-8"))
    required = {"format": 1, "productName": "Kram Admin", "version": version, "tag": tag,
                "commit": commit, "platform": "windows", "architecture": "x64", "prerelease": "-" in version}
    if any(metadata.get(key) != value for key, value in required.items()):
        raise ValueError("Release metadata does not match the requested tag and build commit")
    assets = metadata.get("assets")
    if not isinstance(assets, list) or len(assets) != len(names) or any(not isinstance(asset, dict) for asset in assets):
        raise ValueError("Invalid release asset metadata")
    indexed = {asset.get("name"): asset for asset in assets}
    if set(indexed) != set(names):
        raise ValueError("Release metadata must identify each expected asset exactly once")
    checksums = []
    for name in names:
        path = directory / name
        digest = sha256(path)
        if path.stat().st_size <= 0 or indexed[name].get("bytes") != path.stat().st_size or indexed[name].get("sha256") != digest:
            raise ValueError(f"Release asset checksum or size mismatch: {name}")
        checksums.append(f"{digest}  {name}")
    recorded = (directory / "SHA256SUMS").read_text(encoding="utf-8").splitlines()
    if sorted(recorded) != sorted(checksums):
        raise ValueError("SHA256SUMS does not match the verified release assets")
    return metadata, [directory / name for name in names] + [directory / "SHA256SUMS", directory / "release-metadata.json"]


def verify_remote_tag(tag, commit, run=subprocess.run):
    reference = f"refs/tags/{tag}"
    result = run(["git", "ls-remote", "origin", reference, reference + "^{}"],
                 cwd=ROOT, check=True, capture_output=True, text=True)
    refs = {}
    for line in result.stdout.splitlines():
        revision, name = line.split()
        if name not in {reference, reference + "^{}"} or name in refs or not re.fullmatch(r"[0-9a-f]{40}", revision):
            raise ValueError("Unexpected remote tag response")
        refs[name] = revision
    if reference not in refs or refs.get(reference + "^{}", refs[reference]) != commit:
        raise ValueError("Remote release tag no longer points to the verified build commit")


def require_unused_release(tag, run=subprocess.run):
    # List all pages with the authenticated token so interrupted drafts count too.
    result = run(["gh", "api", "--paginate", "--slurp", "repos/{owner}/{repo}/releases?per_page=100"],
                 cwd=ROOT, check=True, capture_output=True, text=True)
    pages = json.loads(result.stdout)
    if not isinstance(pages, list) or any(not isinstance(page, list) for page in pages):
        raise ValueError("Unexpected GitHub release listing")
    for page in pages:
        for release in page:
            if not isinstance(release, dict) or not isinstance(release.get("tag_name"), str):
                raise ValueError("Unexpected GitHub release entry")
            if release["tag_name"] == tag:
                raise ValueError("A release or draft already exists for this tag; existing assets were preserved")


def publish(directory, tag, commit, run=subprocess.run):
    metadata, assets = verify_assets(directory, tag, commit)
    verify_remote_tag(tag, commit, run)
    require_unused_release(tag, run)
    notes = f"""Kram Admin {metadata['version']} for Windows x64

Includes workflow authoring, remote administration and promotion, plus offline
execution with bundled Java and PostgreSQL. The setup executable includes the
offline WebView2 installer; the portable ZIP requires WebView2 already installed.

Build commit: `{commit}`. Check downloaded assets against `SHA256SUMS`.
These installers are unsigned. Configure Auth0 for your own deployment.
"""
    with tempfile.TemporaryDirectory(prefix="kram-release-notes-") as temporary:
        path = Path(temporary) / "release-notes.md"
        path.write_text(notes, encoding="utf-8")
        command = ["gh", "release", "create", tag, *map(str, assets), "--verify-tag",
                   "--title", f"Kram Admin {metadata['version']}", "--notes-file", str(path), "--latest=false"]
        if metadata["prerelease"]:
            command.append("--prerelease")
        # Never overwrite or delete assets to make a rerun appear successful.
        run(command, cwd=ROOT, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, default=ROOT / "kram-desktop/target/release-assets")
    parser.add_argument("--tag", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--check-only", action="store_true")
    args = parser.parse_args()
    if args.check_only:
        metadata, _ = verify_assets(args.directory, args.tag, args.commit)
        print(f"Verified {metadata['tag']} assets for {metadata['commit']}")
    else:
        publish(args.directory, args.tag, args.commit)


if __name__ == "__main__":
    main()
