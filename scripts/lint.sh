#!/usr/bin/env bash
# Static analysis of the Java sources with free tools:
#   - javac -Xlint:all -Werror with Error Prone (Apache-2.0, https://errorprone.info)
#   - PMD (BSD-style, https://pmd.github.io) with config/pmd-ruleset.xml
# Both are downloaded once into .lint/ and checked against pinned SHA-256 hashes.
# Needs JDK 21 or later to run Error Prone; the code is still compiled for Java 17.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
TOOLS="$ROOT/.lint"
ALLOY="$ROOT/.alloy/org.alloytools.alloy.dist.jar"
SRC=(poc/incremental-sat/src/*.java)

EP_VERSION=2.54.0
EP_URL="https://repo1.maven.org/maven2/com/google/errorprone/error_prone_core/$EP_VERSION/error_prone_core-$EP_VERSION-with-dependencies.jar"
EP_SHA256=e0d348616bc1634db1e885406c749462e5dbae3dd88cb9020dad1cb89d0af35d
# Error Prone's dataflow library (version from error_prone_parent-$EP_VERSION.pom)
DF_URL="https://repo1.maven.org/maven2/io/github/eisop/dataflow-errorprone/3.41.0-eisop1/dataflow-errorprone-3.41.0-eisop1.jar"
DF_SHA256=10434fba4e53f55fa9c76904cde414b918932548c9dfc4e2d634ac05ff7a7d10
PMD_VERSION=7.30.0
PMD_URL="https://github.com/pmd/pmd/releases/download/pmd_releases/$PMD_VERSION/pmd-dist-$PMD_VERSION-bin.zip"
PMD_SHA256=14fbf34dbcb51e895e27c33898cd6d7e9d028b1cc22ae23a5e8b100f7538446e

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}'
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}

# fetch URL FILE SHA256: download FILE once and stop if its hash differs.
fetch() {
  if [[ ! -f "$2" ]]; then
    echo "Downloading $1"
    curl -fsSL "$1" -o "$2.part"
    mv "$2.part" "$2"
  fi
  local actual
  actual="$(sha256 "$2")"
  if [[ "$actual" != "$3" ]]; then
    echo "SHA-256 mismatch for $2: expected $3, got $actual" >&2
    exit 1
  fi
}

[[ -f "$ALLOY" ]] || { echo "Missing $ALLOY: run scripts/setup.sh first" >&2; exit 1; }
mkdir -p "$TOOLS"
fetch "$EP_URL" "$TOOLS/error_prone_core-$EP_VERSION.jar" "$EP_SHA256"
fetch "$DF_URL" "$TOOLS/dataflow-errorprone.jar" "$DF_SHA256"
fetch "$PMD_URL" "$TOOLS/pmd-$PMD_VERSION.zip" "$PMD_SHA256"
if [[ ! -x "$TOOLS/pmd-bin-$PMD_VERSION/bin/pmd" ]]; then
  (cd "$TOOLS" && unzip -q -o "pmd-$PMD_VERSION.zip")
fi

echo "== javac -Xlint:all -Werror + Error Prone $EP_VERSION"
EXPORTS=()
for p in api code comp file main model parser processing tree util; do
  EXPORTS+=("-J--add-exports=jdk.compiler/com.sun.tools.javac.$p=ALL-UNNAMED")
done
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
# DefaultPackage is off: the sources are run by class name (run.sh AlloyBatch, Main-Class AlloyTest).
javac "${EXPORTS[@]}" \
  -J--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED \
  -J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED \
  -XDcompilePolicy=simple --should-stop=ifError=FLOW -XDaddTypeAnnotationsToSymbol=true \
  -processorpath "$TOOLS/error_prone_core-$EP_VERSION.jar:$TOOLS/dataflow-errorprone.jar" \
  "-Xplugin:ErrorProne -Xep:DefaultPackage:OFF" \
  --release 17 -Xlint:all,-classfile -Werror \
  -cp "$ALLOY" -d "$OUT" "${SRC[@]}"
echo "ok"

echo "== PMD $PMD_VERSION (config/pmd-ruleset.xml)"
"$TOOLS/pmd-bin-$PMD_VERSION/bin/pmd" check --no-progress --no-cache \
  -d poc/incremental-sat/src -R config/pmd-ruleset.xml \
  --aux-classpath "$ALLOY" --use-version java-17 -f text
echo "ok"
