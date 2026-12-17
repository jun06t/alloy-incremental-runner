#!/usr/bin/env bash
# Run java with the Alloy jar on the classpath.
#
# Environment:
#   JAVA_XMX  max heap (default 2g)
#   LOWPRIO   if 1, run with lowest CPU priority (nice, and taskpolicy -b on macOS)
#             so that experiments do not disturb other work on the machine.
#             Do NOT use LOWPRIO for benchmarks: it distorts timings.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$ROOT/.alloy/org.alloytools.alloy.dist.jar"
[[ -f "$JAR" ]] || { echo "missing $JAR; run scripts/setup.sh" >&2; exit 1; }

cmd=(java "-Xmx${JAVA_XMX:-2g}" "$@")
if [[ "${LOWPRIO:-0}" == "1" ]]; then
  cmd=(nice -n 19 "${cmd[@]}")
  if command -v taskpolicy >/dev/null 2>&1; then cmd=(taskpolicy -b "${cmd[@]}"); fi
fi
export ALLOY_JAR="$JAR"
exec "${cmd[@]}"
