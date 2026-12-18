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

mismatch() {
  echo "SHA-256 mismatch for $1" >&2
  echo "  expected: $SHA256" >&2
  echo "  actual:   $2" >&2
}

mkdir -p "$(dirname "$JAR")"

# A jar that is already there but is not Alloy 6.2.0 is moved aside, so that
# bin/alloy-test and the build, which only look for the file, never use it.
if [[ -f "$JAR" ]]; then
  actual="$(sha256 "$JAR")"
  if [[ "$actual" != "$SHA256" ]]; then
    mismatch "$JAR" "$actual"
    mv "$JAR" "$JAR.rejected"
    echo "  moved to $JAR.rejected; run scripts/setup.sh again to download Alloy 6.2.0" >&2
    exit 1
  fi
fi

# The download gets its final name only after its SHA-256 has been checked.
if [[ ! -f "$JAR" ]]; then
  tmp="$(mktemp "$JAR.XXXXXX")"
  trap 'rm -f "$tmp"' EXIT
  echo "Downloading $URL"
  curl -fL --proto '=https' --proto-redir '=https' "$URL" -o "$tmp"
  actual="$(sha256 "$tmp")"
  if [[ "$actual" != "$SHA256" ]]; then
    mismatch "the download" "$actual"
    exit 1
  fi
  mv "$tmp" "$JAR"
fi
echo "OK: $JAR ($SHA256)"
