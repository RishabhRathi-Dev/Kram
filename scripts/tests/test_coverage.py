import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "check-coverage.py"
SPEC = importlib.util.spec_from_file_location("coverage_check", SCRIPT)
COVERAGE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(COVERAGE)


class CoverageTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.report = Path(self.temp.name) / "jacoco.xml"
        self.gates = Path(self.temp.name) / "gates.json"

    def assess(self, counters, floors=None, aggregate=True):
        module = f'<group name="kram-engine">{counters}</group>' if aggregate else counters
        self.report.write_text(f'<report name="kram-engine">{module}</report>', encoding="utf-8")
        return COVERAGE.assess(self.report, floors or {"kram-engine": {"LINE": 90, "BRANCH": 70}})

    def test_accepts_both_aggregate_and_module_reports_at_exact_floor(self):
        counters = '<counter type="LINE" covered="90" missed="10"/><counter type="BRANCH" covered="7" missed="3"/>'
        for aggregate in (True, False):
            summary, errors = self.assess(counters, aggregate=aggregate)
            self.assertEqual([], errors)
            self.assertIn("90.00%", summary)
            self.assertIn("70.00%", summary)

    def test_fails_before_rounding_a_near_miss(self):
        _, errors = self.assess('<counter type="LINE" covered="899999" missed="100001"/>', {"kram-engine": {"LINE": 90}})
        self.assertEqual(1, len(errors))
        self.assertIn("below 90%", errors[0])

    def test_missing_modules_and_invalid_counters_cannot_pass_silently(self):
        for counters in ('', '<counter type="LINE" covered="0" missed="0"/>',
                         '<counter type="LINE" covered="-1" missed="10"/>',
                         '<counter type="LINE" covered="1" missed="0"/>' * 2):
            with self.subTest(counters=counters):
                _, errors = self.assess(counters)
                self.assertTrue(errors)
        _, errors = self.assess('', {"absent": {"LINE": 1}})
        self.assertIn("Missing coverage module: absent", errors)

    def test_invalid_or_disabled_floors_are_rejected(self):
        for value in (0, -1, 101, True, "90", float("nan"), float("inf")):
            with self.subTest(value=value):
                self.gates.write_text(json.dumps({"kram-engine": {"LINE": value}}), encoding="utf-8")
                with self.assertRaises(ValueError):
                    COVERAGE.load_gates(self.gates)
        for value in ({}, [], {"module": {}}, {"module": {"LINE": 90, "TYPO": 1}}):
            self.gates.write_text(json.dumps(value), encoding="utf-8")
            with self.assertRaises(ValueError):
                COVERAGE.load_gates(self.gates)

    def test_cli_returns_failure_for_regressions_and_missing_reports(self):
        self.assess('<counter type="LINE" covered="89" missed="11"/>')
        self.gates.write_text('{"kram-engine": {"LINE": 90}}', encoding="utf-8")
        command = [sys.executable, str(SCRIPT), "--report", str(self.report), "--gates", str(self.gates)]
        result = subprocess.run(command, text=True, capture_output=True)
        self.assertEqual(1, result.returncode)
        self.assertIn("below 90%", result.stderr)
        self.report.unlink()
        result = subprocess.run(command, text=True, capture_output=True)
        self.assertEqual(1, result.returncode)
        self.assertIn("Coverage check failed", result.stderr)


if __name__ == "__main__":
    unittest.main()
