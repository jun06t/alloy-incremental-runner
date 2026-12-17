#!/usr/bin/env bash
# Build the release jar: dist/alloy-test-<VERSION>.jar and its SHA-256.
#
# The jar contains only this project's classes. The Alloy 6.2.0 jar is NOT bundled
# (it is not redistributed by this project); the manifest's Class-Path points to
# org.alloytools.alloy.dist.jar in the same folder, so with both jars side by side:
#   java -jar alloy-test-<VERSION>.jar run PATH...
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
ALLOY_JAR=.alloy/org.alloytools.alloy.dist.jar
[[ -f "$ALLOY_JAR" ]] || { echo "missing $ALLOY_JAR; run scripts/setup.sh" >&2; exit 1; }
VERSION="$(tr -d '[:space:]' < VERSION)"
COMMIT="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
CLASSES=build/jar-classes
JAR=dist/alloy-test-$VERSION.jar

rm -rf "$CLASSES"
mkdir -p "$CLASSES/META-INF" dist
javac --release 17 -Xlint:all,-classfile -cp "$ALLOY_JAR" -d "$CLASSES" poc/incremental-sat/src/*.java
printf 'version=%s\ncommit=%s\nalloy=6.2.0\n' "$VERSION" "$COMMIT" > "$CLASSES/alloy-test.properties"
cp LICENSE "$CLASSES/META-INF/LICENSE"

cat > build/MANIFEST.MF <<MF
Main-Class: AlloyTest
Class-Path: org.alloytools.alloy.dist.jar
Implementation-Title: alloy-test
Implementation-Version: $VERSION
Requires-Alloy-Version: 6.2.0
MF

rm -f "$JAR"
jar --create --file "$JAR" --manifest build/MANIFEST.MF -C "$CLASSES" .

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}
echo "$(sha256 "$JAR")  $(basename "$JAR")" > "$JAR.sha256"
echo "built $JAR"
cat "$JAR.sha256"
