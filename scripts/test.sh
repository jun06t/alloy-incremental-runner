#!/usr/bin/env bash
# Automated and differential tests for the PoC and the alloy-test CLI.
# Every check compares against standard Alloy or a known expected outcome; the
# script stops at the first failure. Runs in CI and locally (use LOWPRIO=1 locally
# to keep other work on the machine undisturbed).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
RUN=scripts/run-class.sh
# Compile once with Gradle; scripts/run-class.sh then runs the classes without building.
./gradlew -q classes experimentsClasses
export ALLOY_TEST_NO_BUILD=1
CLI=bin/alloy-test
OUT=${OUT:-results/raw/test}
rm -rf "$OUT"; mkdir -p "$OUT"
FIXTURES=(fixtures/static fixtures/temporal)
MODELS=(benchmarks/models/static-020.als benchmarks/models/domain-020.als benchmarks/models/temporal-020.als)

ok()   { echo "ok   $*"; }
fail() { echo "FAIL $*" >&2; exit 1; }
# expect_exit CODE NAME CMD...: run CMD, keep its output, require exit code CODE
expect_exit() {
  local want=$1 name=$2; shift 2
  local got=0
  "$@" > "$OUT/$name.txt" 2>&1 || got=$?
  [[ $got == "$want" ]] || { tail -20 "$OUT/$name.txt" >&2; fail "$name: exit $got, want $want"; }
  ok "$name (exit $got)"
}

# Step 1-2 smoke tests and their negative control
expect_exit 0 sat-smoke              $RUN SatSmoke
expect_exit 0 kodkod-smoke           $RUN KodkodSmoke
expect_exit 1 kodkod-corrupt         $RUN KodkodSmoke --corrupt-mapping

# Steps 3-4: both engines on every fixture, compared per command (and instances checked)
expect_exit 0 alloybatch-fixtures    $RUN AlloyBatch fixtures/static/*.als fixtures/temporal/*.als
expect_exit 1 alloybatch-corrupt     $RUN AlloyBatch --corrupt-mapping fixtures/static/*.als fixtures/temporal/*.als
expect_exit 0 alloybatch-models      $RUN AlloyBatch "${MODELS[@]}"
expect_exit 0 alloybatch-batch2      $RUN AlloyBatch --batch-size=2 fixtures/static/*.als fixtures/temporal/*.als
expect_exit 0 alloybatch-fallback    env ALLOY_TEST_FAIL_SHARED=1 $RUN AlloyBatch fixtures/static/*.als fixtures/temporal/*.als

# Order and repetition must not change answers
expect_exit 0 order-check            python3 -I benchmarks/order_check.py "$OUT/order" fixtures/static/*.als fixtures/temporal/*.als

# CLI: both engines, same answers per command
expect_exit 0 cli-incremental        $CLI run --engine incremental --json "$OUT/inc.json" "${FIXTURES[@]}" "${MODELS[@]}"
expect_exit 0 cli-baseline           $CLI run --engine baseline    --json "$OUT/base.json" "${FIXTURES[@]}" "${MODELS[@]}"
python3 -I - "$OUT/inc.json" "$OUT/base.json" <<'PY' || fail "cli-differential"
import json, sys
a, b = (json.load(open(p)) for p in sys.argv[1:3])
ka = [(c["file"], c["index"], c["actual"], c["result"], c["traceLength"]) for c in a["commands"]]
kb = [(c["file"], c["index"], c["actual"], c["result"], c["traceLength"]) for c in b["commands"]]
diff = [(x, y) for x, y in zip(ka, kb) if x != y]
assert len(ka) == len(kb) and not diff, diff[:5]
assert a["summary"]["translations"] < b["summary"]["translations"], (a["summary"], b["summary"])
print(f"   {len(ka)} commands identical; translations {b['summary']['translations']} -> {a['summary']['translations']}")
PY
ok "cli-differential"

# CLI: Alloy options reach both engines, and the engines still agree
for opts in "-y 0" "-d 1" "-n" "-u 2"; do
  tag=$(echo "$opts" | tr -d ' -')
  $CLI run $opts --engine incremental --json "$OUT/opt-$tag-inc.json" "${FIXTURES[@]}" > /dev/null 2>&1 || true
  $CLI run $opts --engine baseline    --json "$OUT/opt-$tag-base.json" "${FIXTURES[@]}" > /dev/null 2>&1 || true
  python3 -I - "$OUT/opt-$tag-inc.json" "$OUT/opt-$tag-base.json" "$opts" <<'PY' || fail "cli-options $opts"
import json, sys
a, b = (json.load(open(p)) for p in sys.argv[1:3])
key = lambda r: [(c["file"], c["index"], c["actual"], c["traceLength"]) for c in r["commands"]]
assert key(a) == key(b), [x for x in zip(key(a), key(b)) if x[0] != x[1]][:5]
assert a["options"] == b["options"], (a["options"], b["options"])
print(f"   {sys.argv[3]}: {len(key(a))} commands identical, options {a['options']}")
PY
  ok "cli-options $opts"
done

# CLI: a wrong expect is FAIL (exit 1), exactly one row
expect_exit 1 cli-expect-mismatch    $CLI run --json "$OUT/mismatch.json" benchmarks/sanity/expect-mismatch.als
python3 -I -c 'import json,sys; s=json.load(open(sys.argv[1]))["summary"]; assert (s["fail"], s["error"]) == (1, 0), s' "$OUT/mismatch.json" \
  || fail "cli-expect-mismatch: want exactly 1 FAIL"

# CLI: a parse error is ERROR (exit 1), never UNSAT
expect_exit 1 cli-parse-error        $CLI run --json "$OUT/parse.json" fixtures/errors/parse-error.als
python3 -I -c 'import json,sys; c=json.load(open(sys.argv[1]))["commands"]; assert [x["result"] for x in c] == ["ERROR"], c' "$OUT/parse.json" \
  || fail "cli-parse-error: want one ERROR row"

# CLI: if every shared CNF fails, all commands fall back to standard Alloy and still PASS
expect_exit 0 cli-forced-fallback    env ALLOY_TEST_FAIL_SHARED=1 $CLI run --json "$OUT/fallback.json" "${FIXTURES[@]}"
python3 -I -c 'import json,sys; s=json.load(open(sys.argv[1]))["summary"]; assert s["fallback"] == s["commands"] and s["fail"] == s["error"] == 0, s' "$OUT/fallback.json" \
  || fail "cli-forced-fallback: want every command on fallback"

# CLI: known failures (XFAIL / XPASS), solution files only for FAIL/XFAIL/XPASS SAT commands
expect_exit 1 cli-known-failures     $CLI run --known-failures fixtures/runner/known-failures.txt -o "$OUT/kf" \
                                         --json "$OUT/kf.json" fixtures/runner/library.als
python3 -I - "$OUT/kf.json" "$OUT/kf" <<'PY' || fail "cli-known-failures"
import json, pathlib, sys
r = json.load(open(sys.argv[1]))
got = {c["label"]: c["result"] for c in r["commands"]}
want = {"EveryBookHasLoan": "FAIL", "NoDoubleLoan": "PASS", "LoanExists": "XFAIL",
        "NoLoanAtAll": "XPASS", "OverdueNeedsLoan": "PASS", "ImpossibleLoan": "FAIL"}
assert got == want, got
assert r["summary"]["fallback"] == 0, r["summary"]
files = sorted(p.name for p in pathlib.Path(sys.argv[2]).iterdir())
assert files == ["EveryBookHasLoan-solution-0.md", "LoanExists-solution-0.md", "NoLoanAtAll-solution-0.md",
                 "receipt.json"], files
receipt = json.load(open(pathlib.Path(sys.argv[2]) / "receipt.json"))
sat = {k: v["alloyTest"]["satisfiable"] for k, v in receipt["commands"].items()}
assert sat == {"EveryBookHasLoan": True, "NoDoubleLoan": False, "LoanExists": True, "NoLoanAtAll": True,
               "OverdueNeedsLoan": False, "ImpossibleLoan": False}, sat
print("   results, solution files and receipt.json as expected")
PY
ok "cli-known-failures-results"

# CLI: a known-failures entry for a command that does not exist is an ERROR
printf 'fixtures/runner/library.als NoSuchCommand stale\n' > "$OUT/stale.txt"
expect_exit 1 cli-stale-known        $CLI run --known-failures "$OUT/stale.txt" --json "$OUT/stale.json" -c 'No*' fixtures/runner/library.als
python3 -I -c 'import json,sys; s=json.load(open(sys.argv[1]))["summary"]; assert (s["commands"], s["pass"], s["error"]) == (2, 2, 1), s' "$OUT/stale.json" \
  || fail "cli-stale-known: want 2 commands (-c No*), 2 PASS and 1 ERROR"

# CLI: with --solutions all, the output directory equals `alloy exec --output` (receipt.json and
# solution files; run-dependent times ignored) for every output type
for t in text xml table json; do
  for f in fixtures/runner/library.als fixtures/temporal/jobs.als fixtures/static/graph.als; do
    stem=$(basename "$f" .als)
    java -jar .alloy/org.alloytools.alloy.dist.jar exec -q -f -t "$t" -o "$OUT/exec-$t/$stem" "$f" > /dev/null 2>&1 || true
    $CLI run --solutions all -t "$t" -o "$OUT/at-$t/$stem" "$f" > /dev/null 2>&1 || true
    expect_exit 0 "exec-compat-$t-$stem" python3 -I scripts/compare_exec_output.py "$OUT/exec-$t/$stem" "$OUT/at-$t/$stem"
  done
done

# CLI: --output with several files gives one directory per file; a rerun replaces only
# receipt.json and solution files, and keeps other files
mkdir -p "$OUT/multi/fixtures/runner/library"
touch "$OUT/multi/keep.txt" "$OUT/multi/fixtures/runner/library/Old-solution-0.md"
$CLI run --known-failures fixtures/runner/known-failures.txt -o "$OUT/multi" fixtures/runner fixtures/static/owner.als > /dev/null 2>&1 || true
python3 -I - "$OUT/multi" <<'PY' || fail "cli-output-layout"
import pathlib, sys
d = pathlib.Path(sys.argv[1])
lib = sorted(p.name for p in (d / "fixtures/runner/library").iterdir())
assert lib == ["EveryBookHasLoan-solution-0.md", "LoanExists-solution-0.md", "NoLoanAtAll-solution-0.md", "receipt.json"], lib
assert sorted(p.name for p in (d / "fixtures/static/owner").iterdir()) == ["receipt.json"]
assert (d / "keep.txt").exists()
print("   one directory per file; stale solution removed; other files kept")
PY
ok "cli-output-layout"

# CLI: usage errors exit 2
expect_exit 2 cli-usage              $CLI run --engine nope fixtures
expect_exit 2 cli-evaluator          $CLI run -e fixtures/static
expect_exit 2 cli-unknown-solver     $CLI run -s no-such-solver fixtures/static

# Release jar: runs with java -jar next to the Alloy jar, and refuses to run without it
scripts/build-jar.sh > "$OUT/build-jar.txt"
JARDIR="$OUT/jar"; mkdir -p "$JARDIR/alone"
RELJAR=$(ls dist/alloy-test-*.jar)
cp "$RELJAR" .alloy/org.alloytools.alloy.dist.jar "$JARDIR/"
cp "$RELJAR" "$JARDIR/alone/"
expect_exit 0 jar-version            java -jar "$JARDIR/$(basename "$RELJAR")" --version
expect_exit 0 jar-run                java -jar "$JARDIR/$(basename "$RELJAR")" run "${FIXTURES[@]}"
expect_exit 2 jar-without-alloy      java -jar "$JARDIR/alone/$(basename "$RELJAR")" run "${FIXTURES[@]}"

echo "all tests passed"
