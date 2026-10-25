import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "summarize-benchmarks.py"
SPEC = importlib.util.spec_from_file_location("benchmark_summary", SCRIPT)
SUMMARY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(SUMMARY)


class BenchmarkSummaryTest(unittest.TestCase):
    def summarize(self, results):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "results.json"
            path.write_text(json.dumps(results), encoding="utf-8")
            return SUMMARY.summarize(path)

    @staticmethod
    def results():
        return [
            {"benchmark": f"io.kram.benchmark.WorkflowBenchmark.{name}",
             "params": {"taskCount": "16"}, "mode": "avgt",
             "primaryMetric": {"score": 1.25, "scoreUnit": "us/op"}}
            for name in sorted(SUMMARY.EXPECTED)
        ]

    def test_includes_all_measurements(self):
        summary = self.summarize(self.results())
        for name in SUMMARY.EXPECTED:
            self.assertIn(f"| {name} | 16 |", summary)

    def test_rejects_empty_results(self):
        with self.assertRaisesRegex(ValueError, "did not produce any measurements"):
            self.summarize([])

    def test_rejects_missing_benchmark(self):
        with self.assertRaisesRegex(ValueError, "Missing benchmarks"):
            self.summarize(self.results()[:-1])

    def test_rejects_invalid_scores(self):
        for score in [0, -1, float("nan"), float("inf"), "not a number"]:
            with self.subTest(score=score):
                results = self.results()
                results[0]["primaryMetric"]["score"] = score
                with self.assertRaisesRegex(ValueError, "Invalid score"):
                    self.summarize(results)


if __name__ == "__main__":
    unittest.main()
