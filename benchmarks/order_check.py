#!/usr/bin/env python3
"""Check that answers do not depend on command order or repetition.

For each model, writes variants that differ only in the order of the run/check
lines: reversed, three seeded shuffles, and every command twice in a row. Then it
runs CompareEngines on all variants. CompareEngines compares each command with standard
Alloy and its expect value, so any order effect on the shared CNF shows up as FAIL.

Usage: benchmarks/order_check.py OUT_DIR model.als...
"""
import os
import random
import re
import subprocess
import sys

CMD = re.compile(r"^\s*(run|check)\b")


def variants(text):
    lines = text.splitlines()
    idx = [i for i, l in enumerate(lines) if CMD.match(l)]
    cmds = [lines[i] for i in idx]
    head = [l for i, l in enumerate(lines) if i not in set(idx)]

    def build(order):
        return "\n".join(head + [""] + order) + "\n"

    yield "reversed", build(cmds[::-1])
    for seed in (1, 2, 3):
        c = cmds[:]
        random.Random(seed).shuffle(c)
        yield f"shuffle{seed}", build(c)
    yield "twice", build([x for c in cmds for x in (c, c)])


def main():
    out, models = sys.argv[1], sys.argv[2:]
    os.makedirs(out, exist_ok=True)
    files = []
    for m in models:
        name = os.path.basename(m)[:-4]
        for tag, text in variants(open(m).read()):
            p = os.path.join(out, f"{name}.{tag}.als")
            open(p, "w").write(text)
            files.append(p)
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    res = subprocess.run([os.path.join(root, "scripts/run-class.sh"), "CompareEngines", *files],
                         capture_output=True, text=True)
    log = os.path.join(out, "order-check.txt")
    open(log, "w").write(res.stdout + res.stderr)
    print(f"{len(files)} variant files; " + res.stdout.strip().splitlines()[-1])
    sys.exit(res.returncode)


if __name__ == "__main__":
    main()
