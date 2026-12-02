"""Enforce module coverage floors using JaCoCo XML, including aggregate reports."""

import argparse
from decimal import Decimal
import json
import math
import os
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]


def load_gates(path):
    gates = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(gates, dict) or not gates:
        raise ValueError("Coverage gates must be a nonempty module mapping")
    for module, counters in gates.items():
        if not isinstance(counters, dict) or "LINE" not in counters or set(counters) - {"LINE", "BRANCH"}:
            raise ValueError(f"{module}: specify LINE and optional BRANCH floors")
        for kind, minimum in counters.items():
            if isinstance(minimum, bool) or not isinstance(minimum, (int, float)) or not math.isfinite(minimum) or not 0 < minimum <= 100:
                raise ValueError(f"{module}/{kind}: floor must be a finite percentage in (0, 100]")
    return gates


def assess(report, gates):
    root = ET.parse(report).getroot()
    if root.tag != "report":
        raise ValueError("Expected a JaCoCo report")
    groups = root.findall("group") or [root]
    modules = {}
    for group in groups:
        name = group.get("name")
        if name in modules:
            raise ValueError(f"Duplicate coverage module: {name}")
        modules[name] = group
    rows, errors = [], []
    for name, floors in sorted(gates.items()):
        if name not in modules:
            errors.append(f"Missing coverage module: {name}")
            continue
        for kind, minimum in floors.items():
            counters = [counter for counter in modules[name].findall("counter") if counter.get("type") == kind]
            if len(counters) != 1:
                errors.append(f"{name}/{kind}: missing or duplicate counter")
                continue
            counter = counters[0]
            covered, missed = int(counter.get("covered", "-1")), int(counter.get("missed", "-1"))
            if covered < 0 or missed < 0 or covered + missed == 0:
                errors.append(f"{name}/{kind}: invalid or empty counter")
                continue
            actual = Decimal(100) * covered / (covered + missed)
            passed = actual >= Decimal(str(minimum))
            rows.append(f"| {name} | {kind} | {actual:.2f}% | {minimum}% | {'PASS' if passed else 'FAIL'} |")
            if not passed:
                errors.append(f"{name}/{kind}: {actual:.4f}% is below {minimum}%")
    summary = "\n".join(["## Coverage gates", "", "| Module | Counter | Coverage | Minimum | Result |",
                         "| --- | --- | ---: | ---: | --- |", *rows, ""])
    return summary, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, default=ROOT / "kram-server/target/site/jacoco-aggregate/jacoco.xml")
    parser.add_argument("--gates", type=Path, default=ROOT / "config/coverage-gates.json")
    args = parser.parse_args()
    try:
        summary, errors = assess(args.report, load_gates(args.gates))
        print(summary)
        if destination := os.environ.get("GITHUB_STEP_SUMMARY"):
            with open(destination, "a", encoding="utf-8") as output:
                output.write(summary)
                for error in errors:
                    output.write(f"\n* {error}\n")
        for error in errors:
            print(error, file=sys.stderr)
        return 1 if errors else 0
    except (OSError, ValueError, ET.ParseError) as error:
        print(f"Coverage check failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
