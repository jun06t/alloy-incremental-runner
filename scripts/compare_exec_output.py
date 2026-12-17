#!/usr/bin/env python3
"""Compare an `alloy exec --output` directory with alloy-test's output directory for the same file.

Usage: compare_exec_output.py EXEC_DIR ALLOY_TEST_DIR

- Every solution file must exist in both and be identical. In JSON files and in
  receipt.json, the fields that change on every run (duration, localtime, utctime,
  timezone, timestamp) are ignored.
- receipt.json must have the same fields and values, apart from the "alloyTest" object
  that alloy-test adds to each command.
Exits 1 and prints the differences otherwise.
"""
import json
import pathlib
import sys

VOLATILE = {"duration", "localtime", "utctime", "timezone", "timestamp"}


def strip(x):
    if isinstance(x, dict):
        return {k: strip(v) for k, v in x.items() if k not in VOLATILE and k != "alloyTest"}
    if isinstance(x, list):
        return [strip(v) for v in x]
    return x


def main():
    a, b = (pathlib.Path(p) for p in sys.argv[1:3])
    names_a = sorted(p.name for p in a.iterdir())
    names_b = sorted(p.name for p in b.iterdir())
    problems = []
    if names_a != names_b:
        problems.append(f"files differ: exec={names_a} alloy-test={names_b}")
    for name in sorted(set(names_a) & set(names_b)):
        fa, fb = a / name, b / name
        if name.endswith(".json"):
            if strip(json.loads(fa.read_text())) != strip(json.loads(fb.read_text())):
                problems.append(f"{name}: JSON differs (volatile fields ignored)")
        elif fa.read_bytes() != fb.read_bytes():
            problems.append(f"{name}: content differs")
    for p in problems:
        print("  " + p)
    print(f"   {len(names_a)} files compared, {len(problems)} differences")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
