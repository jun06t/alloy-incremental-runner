#!/usr/bin/env bash
# Build the release jar with Gradle: dist/alloy-test-<VERSION>.jar, and its SHA-256.
#
# The jar contains only this project's classes. The Alloy 6.2.0 jar is NOT bundled
# (it is not redistributed by this project); the manifest's Class-Path points to
# org.alloytools.alloy.dist.jar in the same folder, so with both jars side by side:
#   java -jar alloy-test-<VERSION>.jar run PATH...
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
[[ -f .alloy/org.alloytools.alloy.dist.jar ]] || { echo "missing .alloy/org.alloytools.alloy.dist.jar; run scripts/setup.sh" >&2; exit 1; }
JAR=dist/alloy-test-$(tr -d '[:space:]' < VERSION).jar
./gradlew -q jar

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}
echo "$(sha256 "$JAR")  $(basename "$JAR")" > "$JAR.sha256"
echo "built $JAR"
cat "$JAR.sha256"
