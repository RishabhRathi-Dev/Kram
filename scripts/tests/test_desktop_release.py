import collections
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

SCRIPT = Path(__file__).resolve().parents[1] / "prepare-desktop-release.py"
SPEC = importlib.util.spec_from_file_location("desktop_release", SCRIPT)
RELEASE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RELEASE)
COMMIT = "a1" * 20


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value), encoding="utf-8")


def fixture(root, version="0.1.0"):
    desktop = root / "kram-desktop"
    desktop.mkdir(parents=True)
    (desktop / "Cargo.toml").write_text(f'[package]\nname="kram-desktop"\nversion="{version}"\n', encoding="utf-8")
    (desktop / "Cargo.lock").write_text(f'version=4\n[[package]]\nname="kram-desktop"\nversion="{version}"\n', encoding="utf-8")
    write_json(desktop / "tauri.conf.json", {"productName": "Kram Admin", "version": version})
    write_json(desktop / "package.json", {"version": version})
    write_json(desktop / "package-lock.json", {"version": version, "packages": {"": {"version": version}}})
    installer = desktop / f"target/release/bundle/nsis/Kram Admin_{version}_x64-setup.exe"
    installer.parent.mkdir(parents=True)
    installer.write_bytes(b"built NSIS installer\x00payload")
    portable = desktop / "target/distribution/KramAdmin"
    portable.mkdir(parents=True)
    (portable / "KramAdmin.exe").write_bytes(b"built desktop executable")
    (portable / "kram-offline.exe").write_bytes(b"built runtime launcher")
    runtime = portable / "runtime"
    names = ["java/bin/java.exe", "java/lib/modules", "java/release", "postgres/bin/initdb.exe",
             "postgres/bin/pg_ctl.exe", "postgres/bin/postgres.exe", "lib/kram-engine.jar",
             "kram.jar", "THIRD_PARTY_NOTICES.txt"]
    manifest = {"format": 1, "javaMajor": 25, "postgresMajor": 18, "engineVersion": "1.0.0-SNAPSHOT", "files": {}}
    for name in names:
        path = runtime / name
        path.parent.mkdir(parents=True, exist_ok=True)
        content = f"bundled payload: {name}".encode()
        path.write_bytes(content)
        manifest["files"][name] = hashlib.sha256(content).hexdigest()
    write_json(runtime / "manifest.json", manifest)
    return desktop, installer, portable


class DesktopReleaseTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name) / "repository"
        self.desktop, self.installer, self.portable = fixture(self.root)
        self.output = self.desktop / "target/release-assets"

    def stage(self, **kwargs):
        return RELEASE.prepare_release(self.root, kwargs.get("commit", COMMIT), kwargs.get("tag"))

    def test_stages_exact_assets_top_level_directory_and_verified_checksums(self):
        metadata = self.stage(commit=COMMIT.upper(), tag="desktop-v0.1.0")
        self.assertEqual(COMMIT, metadata["commit"])
        self.assertEqual(("0.1.0", "desktop-v0.1.0", False), (metadata["version"], metadata["tag"], metadata["prerelease"]))
        self.assertEqual(("windows", "x64"), (metadata["platform"], metadata["architecture"]))
        self.assertEqual({"KramAdmin-0.1.0-windows-x64-setup.exe", "KramAdmin-0.1.0-windows-x64-portable.zip", "SHA256SUMS", "release-metadata.json"}, {path.name for path in self.output.iterdir()})
        self.assertEqual(metadata, json.loads((self.output / "release-metadata.json").read_text()))
        for asset in metadata["assets"]:
            content = (self.output / asset["name"]).read_bytes()
            self.assertEqual(asset["bytes"], len(content))
            self.assertEqual(asset["sha256"], hashlib.sha256(content).hexdigest())
        self.assertEqual("".join(f"{asset['sha256']}  {asset['name']}\n" for asset in metadata["assets"]), (self.output / "SHA256SUMS").read_text())
        archive = self.output / "KramAdmin-0.1.0-windows-x64-portable.zip"
        with zipfile.ZipFile(archive) as contents:
            expected = {f"KramAdmin/{path.relative_to(self.portable).as_posix()}" for path in self.portable.rglob("*") if path.is_file()} | {"KramAdmin/"}
            self.assertEqual(expected, set(contents.namelist()))
            self.assertIsNone(contents.testzip())
            self.assertEqual((self.portable / "runtime/kram.jar").read_bytes(), contents.read("KramAdmin/runtime/kram.jar"))

    def test_each_artifact_input_is_read_once_and_outputs_are_reproducible(self):
        # Windows temporary directories may use 8.3 names while staging resolves them.
        sources = {self.installer.resolve()} | {path.resolve() for path in self.portable.rglob("*") if path.is_file()}
        reads = collections.Counter()
        original_open = Path.open

        def counted(path, mode="r", *args, **kwargs):
            canonical = path.resolve()
            if canonical in sources and "r" in mode:
                reads[canonical] += 1
            return original_open(path, mode, *args, **kwargs)

        with mock.patch.object(Path, "open", counted):
            first = self.stage()
        self.assertEqual({path: 1 for path in sources}, dict(reads))
        first_bytes = {path.name: path.read_bytes() for path in self.output.iterdir()}
        self.assertEqual(first, self.stage())
        self.assertEqual(first_bytes, {path.name: path.read_bytes() for path in self.output.iterdir()})
        self.assertEqual([], list((self.desktop / "target").glob(".release-assets-*")))

    def test_every_version_location_must_agree(self):
        cases = ["Cargo.toml", "Cargo.lock", "tauri.conf.json", "package.json", "package-lock.json", "package-lock-root"]
        for index, name in enumerate(cases):
            with self.subTest(name=name):
                root = self.root.parent / f"mismatch-{index}"
                desktop, _, _ = fixture(root)
                if name.endswith(".toml") or name == "Cargo.lock":
                    path = desktop / name
                    path.write_text(path.read_text().replace('"0.1.0"', '"0.2.0"'), encoding="utf-8")
                else:
                    path = desktop / ("package-lock.json" if name == "package-lock-root" else name)
                    value = json.loads(path.read_text())
                    if name == "package-lock-root":
                        value["packages"][""]["version"] = "0.2.0"
                    else:
                        value["version"] = "0.2.0"
                    write_json(path, value)
                with self.assertRaisesRegex(ValueError, "version mismatch"):
                    RELEASE.prepare_release(root, COMMIT)
                self.assertFalse((desktop / "target/release-assets").exists())

    def test_commit_and_optional_tag_are_strict(self):
        for commit in (None, "a" * 39, "a" * 41, "g" * 40, COMMIT + "\n", " " + COMMIT):
            with self.subTest(commit=commit), self.assertRaisesRegex(ValueError, "40 hexadecimal"):
                self.stage(commit=commit)
        for tag in ("desktop-v0.2.0", "v0.1.0", "refs/tags/desktop-v0.1.0", "desktop-v0.1.0\n"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "Release tag"):
                self.stage(tag=tag)
        self.assertFalse(self.output.exists())

    def test_prerelease_metadata_and_invalid_semver(self):
        root = self.root.parent / "prerelease"
        fixture(root, "1.2.3-rc.1")
        metadata = RELEASE.prepare_release(root, COMMIT, "desktop-v1.2.3-rc.1")
        self.assertTrue(metadata["prerelease"])
        self.assertEqual("KramAdmin-1.2.3-rc.1-windows-x64-setup.exe", metadata["assets"][0]["name"])
        for index, version in enumerate(("01.2.3", "1.2", "1.2.3+build", "1.2.3-01", "1.2.3-rc.01")):
            with self.subTest(version=version):
                invalid = self.root.parent / f"invalid-{index}"
                fixture(invalid, version)
                with self.assertRaisesRegex(ValueError, "Desktop version must"):
                    RELEASE.prepare_release(invalid, COMMIT)

    def test_missing_inputs_and_empty_installer_fail_without_staging(self):
        for index, relative in enumerate(("installer", "KramAdmin.exe", "runtime/manifest.json", "runtime/java/bin/java.exe")):
            with self.subTest(relative=relative):
                root = self.root.parent / f"missing-{index}"
                desktop, installer, portable = fixture(root)
                (installer if relative == "installer" else portable / relative).unlink()
                with self.assertRaises((ValueError, FileNotFoundError)):
                    RELEASE.prepare_release(root, COMMIT)
                self.assertFalse((desktop / "target/release-assets").exists())
        self.installer.write_bytes(b"")
        with self.assertRaisesRegex(ValueError, "installer is empty"):
            self.stage()
        self.assertFalse(self.output.exists())

    def test_modified_runtime_preserves_previous_release_and_cleans_staging(self):
        self.stage()
        previous = {path.name: path.read_bytes() for path in self.output.iterdir()}
        (self.portable / "runtime/java/bin/java.exe").write_bytes(b"unexpected replacement")
        with self.assertRaisesRegex(ValueError, "Runtime checksum mismatch"):
            self.stage()
        self.assertEqual(previous, {path.name: path.read_bytes() for path in self.output.iterdir()})
        self.assertEqual([], list((self.desktop / "target").glob(".release-assets-*")))

    def test_unexpected_user_data_and_unlisted_directories_are_rejected(self):
        (self.portable / "profiles.json").write_text('{"token":"must never ship"}')
        with self.assertRaisesRegex(ValueError, "unexpected"):
            self.stage()
        (self.portable / "profiles.json").unlink()
        (self.portable / "offline").mkdir()
        with self.assertRaisesRegex(ValueError, "Unexpected portable directory"):
            self.stage()
        self.assertFalse(self.output.exists())

    def test_manifest_cannot_authorize_private_data_or_escaping_paths(self):
        manifest_path = self.portable / "runtime/manifest.json"
        original = json.loads(manifest_path.read_text())
        for name in ("../private.txt", "/private.txt", "java/../private.txt", "java\\private.txt", "java/conf/db-password", "postgres/database/pg_control", "lib/unrelated.json"):
            with self.subTest(name=name):
                manifest = json.loads(json.dumps(original))
                manifest["files"][name] = "a" * 64
                write_json(manifest_path, manifest)
                with self.assertRaises(ValueError):
                    self.stage()
        self.assertFalse(self.output.exists())

    def test_cargo_lock_missing_or_duplicate_own_package_is_rejected(self):
        path = self.desktop / "Cargo.lock"
        own = path.read_text()
        for text in ('version=4\n', own + '\n[[package]]\nname="kram-desktop"\nversion="0.1.0"\n'):
            path.write_text(text, encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "exactly one"):
                self.stage()

    def test_invalid_manifest_shape_and_hash_fail_closed(self):
        path = self.portable / "runtime/manifest.json"
        original = json.loads(path.read_text())
        for value in ([], {**original, "format": True}, {**original, "format": 2}, {**original, "javaMajor": 21}, {**original, "files": {}}, {**original, "files": {**original["files"], "kram.jar": "not-a-hash"}}):
            write_json(path, value)
            with self.assertRaises(ValueError):
                self.stage()
        self.assertFalse(self.output.exists())

    def test_output_symlink_cannot_redirect_or_delete_another_directory(self):
        external = self.root.parent / "unrelated"
        external.mkdir()
        sentinel = external / "keep.txt"
        sentinel.write_text("unrelated user data")
        try:
            self.output.symlink_to(external, target_is_directory=True)
        except OSError as error:
            self.skipTest(f"Symbolic links unavailable: {error}")
        with self.assertRaisesRegex(ValueError, "Symlinks and junctions"):
            self.stage()
        self.assertEqual("unrelated user data", sentinel.read_text())

    def test_source_symlink_cannot_package_another_file(self):
        path = self.portable / "KramAdmin.exe"
        outside = self.root.parent / "secret.txt"
        outside.write_text("not an application")
        path.unlink()
        try:
            path.symlink_to(outside)
        except OSError as error:
            self.skipTest(f"Symbolic links unavailable: {error}")
        with self.assertRaisesRegex(ValueError, "Symlinks and junctions"):
            self.stage()
        self.assertFalse(self.output.exists())

    def test_failed_directory_swap_restores_previous_release(self):
        self.stage()
        previous = {path.name: path.read_bytes() for path in self.output.iterdir()}
        original_rename = Path.rename

        def failing_rename(path, destination):
            if path.name.startswith(".release-assets-stage-"):
                raise OSError("simulated destination error")
            return original_rename(path, destination)

        with mock.patch.object(Path, "rename", failing_rename), self.assertRaisesRegex(OSError, "simulated destination"):
            self.stage()
        self.assertEqual(previous, {path.name: path.read_bytes() for path in self.output.iterdir()})
        self.assertEqual([], list((self.desktop / "target").glob(".release-assets-*")))


if __name__ == "__main__":
    unittest.main()
