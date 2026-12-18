#!/usr/bin/env bash
# All tests: the JUnit tests (./gradlew test: both engines compared on every fixture,
# and the CLI), then the checks that need other processes or tools: the PoC smoke
# tests, reordered models (Python), output equal to `alloy exec`, and the release jar.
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

# JUnit: both engines on every fixture and benchmark model, and the CLI (src/test)
expect_exit 0 junit                  ./gradlew test --rerun --console=plain
grep '^tests:' "$OUT/junit.txt"

# Step 1-2 smoke tests and their negative control
expect_exit 0 sat-smoke              $RUN SatSmoke
expect_exit 0 kodkod-smoke           $RUN KodkodSmoke
expect_exit 1 kodkod-corrupt         $RUN KodkodSmoke --corrupt-mapping

# Order and repetition must not change answers
expect_exit 0 order-check            python3 -I benchmarks/order_check.py "$OUT/order" fixtures/static/*.als fixtures/temporal/*.als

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

# Release jar: runs with java -jar next to the Alloy jar, and refuses to run without it
scripts/build-jar.sh > "$OUT/build-jar.txt"
JARDIR="$OUT/jar"; mkdir -p "$JARDIR/alone"
# The jar of this VERSION (dist/ may also hold jars of earlier versions).
scripts/build-jar.sh > /dev/null
RELJAR=dist/alloy-test-$(tr -d '[:space:]' < VERSION).jar
cp "$RELJAR" .alloy/org.alloytools.alloy.dist.jar "$JARDIR/"
cp "$RELJAR" "$JARDIR/alone/"
expect_exit 0 jar-version            java -jar "$JARDIR/$(basename "$RELJAR")" --version
expect_exit 0 jar-run                java -jar "$JARDIR/$(basename "$RELJAR")" run "${FIXTURES[@]}"
expect_exit 2 jar-without-alloy      java -jar "$JARDIR/alone/$(basename "$RELJAR")" run "${FIXTURES[@]}"

# --timeout ends the run with exit code 1 (1 ms is over before the first file is parsed)
expect_exit 1 timeout                $CLI run --timeout 0.001 "${FIXTURES[@]}"
grep -q 'took longer than --timeout' "$OUT/timeout.txt" || fail "timeout: no message"

echo "all tests passed"
