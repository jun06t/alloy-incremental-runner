#!/usr/bin/env bash
# Run one main class of this project (src/main or experiments/) through scripts/java.sh.
# Usage: scripts/run-class.sh <Class> [args...]   e.g. scripts/run-class.sh CompareEngines fixtures/static/*.als
# A class name without a package is looked up in io.github.jun06t.alloytest.
# Compiles with Gradle first, unless ALLOY_TEST_NO_BUILD=1 (set by scripts that built already).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[[ $# -ge 1 ]] || { echo "usage: scripts/run-class.sh <Class> [args...]" >&2; exit 2; }
CLASS=$1; shift
[[ "$CLASS" == *.* ]] || CLASS="io.github.jun06t.alloytest.$CLASS"
if [[ "${ALLOY_TEST_NO_BUILD:-0}" != "1" ]]; then
  "$ROOT/gradlew" -q -p "$ROOT" classes experimentsClasses >&2
fi
CP="$ROOT/.alloy/org.alloytools.alloy.dist.jar:$ROOT/build/classes/java/main:$ROOT/build/classes/java/experiments"
exec "$ROOT/scripts/java.sh" -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -cp "$CP" "$CLASS" "$@"
