import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "verify-setu.py"
SPEC = importlib.util.spec_from_file_location("setu_verification", SCRIPT)
SETU = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SETU)


class SetuVerificationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "evidence.txt"

    def test_only_bound_loopback_readiness_supplies_a_port(self):
        for line in ("binding 127.0.0.1:9092", "Setu listening on /0.0.0.0:9092", "Setu listening on /127.0.0.1:0"):
            self.path.write_text(line, encoding="utf-8")
            self.assertIsNone(SETU.listening_port(self.path))
        self.path.write_text("INFO Setu listening on /127.0.0.1:43517 with IN_MEMORY storage", encoding="utf-8")
        self.assertEqual(43517, SETU.listening_port(self.path))

    def test_skipped_empty_or_failed_live_tests_cannot_report_success(self):
        for values in ('tests="0" failures="0" errors="0" skipped="0"',
                       'tests="1" failures="0" errors="0" skipped="1"',
                       'tests="1" failures="1" errors="0" skipped="0"',
                       'tests="1" failures="0" errors="1" skipped="0"', ''):
            with self.subTest(values=values):
                self.path.write_text(f"<testsuite {values}/>", encoding="utf-8")
                with self.assertRaises(ValueError):
                    SETU.require_test_success(self.path)
        self.path.write_text('<testsuite tests="1" failures="0" errors="0" skipped="0"/>', encoding="utf-8")
        self.assertEqual(1, SETU.require_test_success(self.path)["tests"])

    def test_a_failed_verification_stops_its_child_process(self):
        with self.assertRaisesRegex(RuntimeError, "test failure"):
            with SETU.launched([sys.executable, "-c", "import time; time.sleep(120)"], cwd=self.temp.name,
                               env=dict(os.environ), log=self.path) as process:
                self.assertIsNone(process.poll())
                raise RuntimeError("test failure")
        self.assertIsNotNone(process.poll())


if __name__ == "__main__":
    unittest.main()
