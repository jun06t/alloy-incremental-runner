#!/usr/bin/env bash
# Step 5 benchmark: standard Alloy vs shared CNF on the generated models.
#
# For every model and engine, Bench runs in its own JVM (same jar, same heap
# limit, same options) under /usr/bin/time to record the peak RSS. Each Bench
# process does WARMUP unreported runs and RUNS measured runs (median reported).
# Correctness is checked separately with CompareEngines (answers, expect values,
# trace lengths, decoded instances). Raw output goes to results/raw/.
#
# Do not run this while other heavy work runs on the machine: it refuses to start
# if another java process is running. It never uses LOWPRIO.
#
# Usage: benchmarks/run.sh [model.als...]   (default: benchmarks/models/*.als)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
JAR=.alloy/org.alloytools.alloy.dist.jar
WARMUP=${WARMUP:-2}
RUNS=${RUNS:-5}
XMX=${XMX:-4g}
BATCH_SIZES=${BATCH_SIZES:-5 10 20 50}
OUT=results/raw/$(date +%Y%m%d-%H%M%S)
mkdir -p "$OUT"

scripts/setup.sh >/dev/null
# --no-daemon: a Gradle daemon left running would disturb the timings (and fail the check below).
./gradlew -q --no-daemon classes experimentsClasses

if pgrep -x java >/dev/null; then
  echo "another java process is running; benchmark timings would be disturbed" >&2
  echo "(a Gradle daemon? stop it with ./gradlew --stop):" >&2
  pgrep -lx java >&2
  exit 1
fi

models=("$@")
[[ ${#models[@]} -gt 0 ]] || models=(benchmarks/models/*.als)

JAVA=(java "-Xmx$XMX" -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -cp "$JAR:build/classes/java/main:build/classes/java/experiments")
PKG=io.github.jun06t.alloytest

{
  echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "git: $(git rev-parse HEAD)"
  echo "java: $(java -version 2>&1 | head -1)"
  echo "os: $(sw_vers -productName 2>/dev/null) $(sw_vers -productVersion 2>/dev/null)"
  echo "cpu: $(sysctl -n machdep.cpu.brand_string 2>/dev/null) ($(sysctl -n hw.ncpu 2>/dev/null) cores)"
  echo "mem: $(( $(sysctl -n hw.memsize 2>/dev/null) / 1073741824 )) GB"
  echo "load: $(uptime | sed 's/.*load averages*: //')"
  echo "warmup=$WARMUP runs=$RUNS xmx=$XMX"
} > "$OUT/env.txt"
cat "$OUT/env.txt"

bench() {   # bench <label> <args...>; appends one JSON line with peakRssMB
  local label=$1; shift
  local tf; tf=$(mktemp)
  local json
  json=$(/usr/bin/time -l "${JAVA[@]}" "$PKG.Bench" --warmup="$WARMUP" --runs="$RUNS" "$@" 2>"$tf" | grep '^{')
  local rss; rss=$(awk '/maximum resident set size/ {print $1}' "$tf")
  rm -f "$tf"
  echo "${json%\}},\"label\":\"$label\",\"peakRssMB\":$(( rss / 1048576 ))}" | tee -a "$OUT/bench.jsonl"
}

for m in "${models[@]}"; do
  echo "== $m"
  # Correctness: both engines, compared per command (model checks on).
  if "${JAVA[@]}" "$PKG.CompareEngines" "$m" > "$OUT/$(basename "$m" .als).check.txt" 2>&1; then
    echo "   correctness: $(tail -1 "$OUT/$(basename "$m" .als).check.txt")"
  else
    echo "   correctness: FAILED, see $OUT/$(basename "$m" .als).check.txt"
  fi
  bench standard --engine=standard "$m"
  bench incremental --engine=incremental "$m"
  case "$m" in
    *-100.als)
      for b in $BATCH_SIZES; do bench "incremental-b$b" --engine=incremental --batch-size="$b" "$m"; done ;;
  esac
done

# A deliberately wrong expect value must be reported: exactly one FAIL, exit 1.
if "${JAVA[@]}" "$PKG.CompareEngines" benchmarks/sanity/expect-mismatch.als > "$OUT/sanity.txt" 2>&1; then
  echo "sanity: expected a failure but CompareEngines passed" | tee -a "$OUT/sanity.txt"; exit 1
fi
echo "sanity: $(grep -c ' FAIL$' "$OUT/sanity.txt") FAIL row(s), $(tail -1 "$OUT/sanity.txt")"

python3 -I benchmarks/report.py "$OUT" > "$OUT/report.md"
echo "report: $OUT/report.md"
