"""Validate JMH smoke results and write a readable summary. No timing threshold on shared runners."""

import json
import math
import os
from pathlib import Path
import sys


EXPECTED = {"claimTask", "executeWorkflow", "recoverExpiredLease", "scheduleReadyTasks"}


def summarize(result_path: Path) -> str:
    results = json.loads(result_path.read_text(encoding="utf-8"))
    if not isinstance(results, list) or not results:
        raise ValueError("JMH did not produce any measurements")
    seen = set()
    lines = [
        "## JMH results",
        "",
        "Shared-runner measurements are informational; smoke runs are not performance baselines.",
        "",
        "| Benchmark | Tasks | Mode | Score | Unit |",
        "| --- | --- | --- | ---: | --- |",
    ]
    for result in results:
        name = result["benchmark"].rsplit(".", 1)[-1]
        seen.add(name)
        metric = result["primaryMetric"]
        score = metric["score"]
        if not isinstance(score, (int, float)) or not math.isfinite(score) or score <= 0:
            raise ValueError(f"Invalid score for {name}: {score}")
        lines.append(
            f"| {name} | {result['params']['taskCount']} | {result['mode']} "
            f"| {score:.3f} | {metric['scoreUnit']} |"
        )
    missing = EXPECTED - seen
    if missing:
        raise ValueError(f"Missing benchmarks: {sorted(missing)}")
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: summarize-benchmarks.py path/to/results.json")
    path = Path(sys.argv[1])
    summary = summarize(path)
    path.with_suffix(".md").write_text(summary, encoding="utf-8")
    if destination := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(destination, "a", encoding="utf-8") as output:
            output.write(summary)
    print(summary)
