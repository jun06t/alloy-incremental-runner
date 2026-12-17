#!/usr/bin/env bash
# Compile the PoC sources and run one main class.
# Usage: poc/incremental-sat/run.sh <MainClass> [args...]
set -euo pipefail
P="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$P/../.." && pwd)"
JAR="$ROOT/.alloy/org.alloytools.alloy.dist.jar"
mkdir -p "$P/build"
javac --release 17 -Xlint:all,-classfile -cp "$JAR" -d "$P/build" "$P"/src/*.java
exec "$ROOT/scripts/java.sh" -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -cp "$JAR:$P/build" "$@"
