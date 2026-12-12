import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "publish-desktop-release.py"
SPEC = importlib.util.spec_from_file_location("desktop_publish", SCRIPT)
PUBLISH = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(PUBLISH)
COMMIT = "a" * 40


class DesktopPublishTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.make_assets()

    def make_assets(self, version="0.1.0"):
        for path in self.directory.iterdir():
            path.unlink()
        self.tag = "desktop-v" + version
        assets = []
        for suffix in ("setup.exe", "portable.zip"):
            name = f"KramAdmin-{version}-windows-x64-{suffix}"
            payload = ("test asset " + name).encode()
            (self.directory / name).write_bytes(payload)
            assets.append({"name": name, "bytes": len(payload), "sha256": hashlib.sha256(payload).hexdigest()})
        metadata = {"format": 1, "productName": "Kram Admin", "version": version, "tag": self.tag,
                    "commit": COMMIT, "platform": "windows", "architecture": "x64", "prerelease": "-" in version,
                    "assets": assets}
        (self.directory / "release-metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        (self.directory / "SHA256SUMS").write_text("".join(f"{asset['sha256']}  {asset['name']}\n" for asset in assets), encoding="utf-8")
        return metadata

    def test_verifies_exact_assets_and_provenance(self):
        metadata, paths = PUBLISH.verify_assets(self.directory, self.tag, COMMIT)
        self.assertEqual(COMMIT, metadata["commit"])
        self.assertEqual(4, len(paths))
        for commit, tag in (("b" * 40, self.tag), (COMMIT, "desktop-v0.2.0"), (COMMIT, "--bad-tag"), (COMMIT, "desktop-v0.1.0-01")):
            with self.subTest(commit=commit, tag=tag), self.assertRaises(ValueError):
                PUBLISH.verify_assets(self.directory, tag, commit)

    def test_rejects_tampering_extra_files_and_changed_checksums(self):
        for mutation in ("asset", "extra", "checksum", "duplicate"):
            with self.subTest(mutation=mutation):
                metadata = self.make_assets()
                if mutation == "asset":
                    (self.directory / metadata["assets"][0]["name"]).write_bytes(b"modified")
                elif mutation == "extra":
                    (self.directory / "unrelated-secret.txt").write_text("must never upload")
                elif mutation == "checksum":
                    (self.directory / "SHA256SUMS").write_text("0" * 64 + "  unrelated.exe\n")
                else:
                    metadata["assets"][1] = metadata["assets"][0]
                    (self.directory / "release-metadata.json").write_text(json.dumps(metadata))
                calls = []
                with self.assertRaises(ValueError):
                    PUBLISH.publish(self.directory, self.tag, COMMIT, lambda *args, **kwargs: calls.append(args))
                self.assertEqual([], calls, "Invalid artifacts must never reach Git or GitHub")

    def test_accepts_lightweight_and_annotated_tags_but_rejects_missing_or_moved_tags(self):
        reference = "refs/tags/" + self.tag
        for response in (f"{COMMIT}\t{reference}\n", f"{'b' * 40}\t{reference}\n{COMMIT}\t{reference}^{{}}\n"):
            PUBLISH.verify_remote_tag(self.tag, COMMIT, lambda *args, **kwargs: SimpleNamespace(stdout=response))
        for response in ("", f"{'b' * 40}\t{reference}\n", f"{COMMIT}\trefs/heads/main\n"):
            with self.subTest(response=response), self.assertRaises(ValueError):
                PUBLISH.verify_remote_tag(self.tag, COMMIT, lambda *args, **kwargs: SimpleNamespace(stdout=response))

    def test_publishes_only_exact_assets_without_overwriting_or_creating_tags(self):
        for version in ("0.1.0", "0.2.0-rc.1"):
            with self.subTest(version=version):
                self.make_assets(version)
                calls = []

                def run(command, **kwargs):
                    calls.append(command)
                    if command[0] == "git":
                        return SimpleNamespace(stdout=f"{COMMIT}\trefs/tags/{self.tag}\n")
                    if command[1] == "api":
                        return SimpleNamespace(stdout="[]")
                    notes = Path(command[command.index("--notes-file") + 1]).read_text()
                    self.assertIn(COMMIT, notes)
                    self.assertIn("unsigned", notes)

                PUBLISH.publish(self.directory, self.tag, COMMIT, run)
                self.assertEqual(3, len(calls))
                command = calls[2]
                self.assertEqual(["gh", "release", "create", self.tag], command[:4])
                self.assertEqual({path.name for path in self.directory.iterdir()}, {Path(value).name for value in command[4:8]})
                self.assertIn("--verify-tag", command)
                self.assertNotIn("--clobber", command)
                self.assertEqual("-" in version, "--prerelease" in command)

    def test_existing_releases_and_interrupted_drafts_are_preserved(self):
        for draft in (False, True):
            calls = []

            def run(command, **kwargs):
                calls.append(command)
                if command[0] == "git":
                    return SimpleNamespace(stdout=f"{COMMIT}\trefs/tags/{self.tag}\n")
                return SimpleNamespace(stdout=json.dumps([[{"tag_name": "unrelated", "draft": False}],
                                                          [{"tag_name": self.tag, "draft": draft}]]))

            with self.subTest(draft=draft), self.assertRaisesRegex(ValueError, "already exists"):
                PUBLISH.publish(self.directory, self.tag, COMMIT, run)
            self.assertEqual(2, len(calls))
            self.assertFalse(any("create" in command or "delete" in command for command in calls))

    def test_publication_failure_is_not_retried_or_deleted(self):
        calls = []

        def run(command, **kwargs):
            calls.append(command)
            if command[0] == "git":
                return SimpleNamespace(stdout=f"{COMMIT}\trefs/tags/{self.tag}\n")
            if command[1] == "api":
                return SimpleNamespace(stdout="[]")
            raise subprocess.CalledProcessError(1, command)

        with self.assertRaises(subprocess.CalledProcessError):
            PUBLISH.publish(self.directory, self.tag, COMMIT, run)
        self.assertEqual(3, len(calls))
        self.assertFalse(any("delete" in command or "upload" in command for command in calls))


if __name__ == "__main__":
    unittest.main()
