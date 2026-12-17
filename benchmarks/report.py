#!/usr/bin/env python3
"""Turn the raw output of benchmarks/run.sh into Markdown tables.

Usage: benchmarks/report.py results/raw/<timestamp>
"""
import json
import os
import re
import sys


def load(out):
    rows = [json.loads(l) for l in open(os.path.join(out, "bench.jsonl")) if l.strip()]
    for r in rows:
        name = os.path.basename(r["file"])[:-4]
        r["family"], n = name.rsplit("-", 1)
        r["n"] = int(n)
    return rows


def correctness(out, name):
    path = os.path.join(out, name + ".check.txt")
    if not os.path.exists(path):
        return "-"
    last = open(path).read().strip().splitlines()[-1]
    m = re.match(r"OK: all (\d+) commands", last)
    if m:
        return f"{m.group(1)}/{m.group(1)}"
    m = re.match(r"FAIL: (\d+) of (\d+) commands", last)
    if m:
        return f"{int(m.group(2)) - int(m.group(1))}/{m.group(2)}"
    return "?"


def main():
    out = sys.argv[1]
    print("## Environment\n")
    print("```txt")
    print(open(os.path.join(out, "env.txt")).read().rstrip())
    print("```\n")
    rows = load(out)
    by = {(r["family"], r["n"], r["label"]): r for r in rows}
    families = sorted({r["family"] for r in rows})

    print("## Standard Alloy (A) vs shared CNF (B)\n")
    print("Times are medians of the measured runs in one JVM, without parsing (parse time is the same for both).")
    print("`correct`: commands where B's answer equals A's and its expect value, from CompareEngines.")
    print("`same answers`: Bench's answer strings of A and B are identical.\n")
    for fam in families:
        print(f"### {fam}\n")
        print("| commands | SAT/UNSAT | correct | same answers | translations A / B | groups | "
              "total ms A | total ms B | speedup A/B | solve ms A / B | B prep / translate ms | "
              "max clauses A / B | peak RSS MB A / B |")
        print("| ---: | ---: | ---: | :---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for n in sorted({r["n"] for r in rows if r["family"] == fam}):
            a, b = by.get((fam, n, "standard")), by.get((fam, n, "incremental"))
            if not a or not b:
                continue
            speed = a["totalMs"] / b["totalMs"] if b["totalMs"] > 0 else float("nan")
            print(f"| {n} | {a['sat']}/{a['unsat']} | {correctness(out, f'{fam}-{n:03d}')} | "
                  f"{'yes' if a['answers'] == b['answers'] else 'NO'} | "
                  f"{a['translations']} / {b['translations']} | {b['groups']} | "
                  f"{a['totalMs']:.0f} | {b['totalMs']:.0f} | {speed:.2f}x | "
                  f"{a['solveMs']:.0f} / {b['solveMs']:.0f} | {b['prepMs']:.0f} / {b['translateMs']:.0f} | "
                  f"{a['maxClauses']} / {b['maxClauses']} | {a['peakRssMB']} / {b['peakRssMB']} |")
        print()

    batch = [r for r in rows if r["label"].startswith("incremental-b")]
    if batch:
        print("## Batch size (100 commands)\n")
        print("| model | batch size | same answers | translations | groups | total ms | solve ms | "
              "max clauses | peak RSS MB |")
        print("| --- | ---: | :---: | ---: | ---: | ---: | ---: | ---: | ---: |")
        for fam in families:
            a = by.get((fam, 100, "standard"))
            full = by.get((fam, 100, "incremental"))
            for r in sorted([r for r in batch if r["family"] == fam], key=lambda r: r["batchSize"]) + ([full] if full else []):
                size = r["batchSize"] or "all"
                same = "yes" if a and a["answers"] == r["answers"] else "NO"
                print(f"| {fam}-100 | {size} | {same} | {r['translations']} | {r['groups']} | "
                      f"{r['totalMs']:.0f} | {r['solveMs']:.0f} | {r['maxClauses']} | {r['peakRssMB']} |")
        print()

    sanity = os.path.join(out, "sanity.txt")
    if os.path.exists(sanity):
        text = open(sanity).read()
        fails = [l for l in text.splitlines() if l.rstrip().endswith(" FAIL")]
        print("## Sanity check\n")
        print(f"`benchmarks/sanity/expect-mismatch.als` (one expect flipped on purpose): "
              f"{len(fails)} FAIL row(s); last line: `{text.strip().splitlines()[-1]}`\n")


if __name__ == "__main__":
    main()
