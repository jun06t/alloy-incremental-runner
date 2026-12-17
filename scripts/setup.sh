#!/usr/bin/env bash
# Download the Alloy 6.2.0 distribution jar into .alloy/ and verify its SHA-256.
# See docs/results.md (Step 0) for how the pinned hash was obtained and its limits.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="$ROOT/.alloy/org.alloytools.alloy.dist.jar"
URL="https://github.com/AlloyTools/org.alloytools.alloy/releases/download/v6.2.0/org.alloytools.alloy.dist.jar"
SHA256="6b8c1cb5bc93bedfc7c61435c4e1ab6e688a242dc702a394628d9a9801edb78d"

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}

mkdir -p "$(dirname "$JAR")"
if [[ ! -f "$JAR" ]]; then
  echo "Downloading $URL"
  curl -fL "$URL" -o "$JAR.part"
  mv "$JAR.part" "$JAR"
fi

actual="$(sha256 "$JAR")"
if [[ "$actual" != "$SHA256" ]]; then
  echo "SHA-256 mismatch for $JAR" >&2
  echo "  expected: $SHA256" >&2
  echo "  actual:   $actual" >&2
  exit 1
fi
echo "OK: $JAR ($actual)"
