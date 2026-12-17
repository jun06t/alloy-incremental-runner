#!/usr/bin/env bash
# Automated and differential tests for the PoC and the alloy-test CLI.
# Every check compares against standard Alloy or a known expected outcome; the
# script stops at the first failure. Runs in CI and locally (use LOWPRIO=1 locally
# to keep other work on the machine undisturbed).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
RUN=poc/incremental-sat/run.sh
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

# CLI: usage errors exit 2
expect_exit 2 cli-usage              $CLI run --engine nope fixtures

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
