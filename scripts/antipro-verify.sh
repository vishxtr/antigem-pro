#!/usr/bin/env bash
set -euo pipefail

# Permanent AntiGem Pro pre-release verification gate.
# Runs Rust unit tests, ALL 25 AntiGem Pro Kotlin unit test suites, builds the
# side-by-side arm64 APK, and verifies zipalign + V2 signature cert consistency.

EXPECTED_CERT="2cb5dbe0134c99bfe94731e341eef29018a5f352696f04462ac8fced5cd7de78"
REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO_ROOT"

echo "=== 1/4 Rust core unit tests ==="
if command -v cargo >/dev/null 2>&1; then
  (cd rust/antipro_core && cargo test)
else
  echo "WARN: cargo not found on PATH; skipping Rust tests"
fi

echo "=== 2/4 Kotlin unit tests (all AntiGem Pro suites) + arm64 APK build ==="
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}" ./gradlew \
  -PappId=ai.antipro -PappName="AntiGem Pro" -Pabi=arm64 \
  :app:testDebugUnitTest \
  --tests "ai.antigem.data.pro.*" \
  --tests "ai.antigem.data.ipc.*" \
  --tests "ai.antigem.data.automation.*" \
  --tests "ai.antigem.data.voice.*" \
  --tests "ai.antigem.data.local.TermuxRelocationTest" \
  :app:assembleDebug

echo "=== 3/4 Verify JUnit XML counts ==="
python3 - <<'PY'
import glob, sys, xml.etree.ElementTree as ET
files = sorted(glob.glob("app/build/test-results/testDebugUnitTest/TEST-*.xml"))
if not files:
    print("ERROR: no JUnit XML files found")
    sys.exit(1)
total = fails = errs = skips = 0
for f in files:
    r = ET.parse(f).getroot()
    total += int(r.attrib["tests"])
    fails += int(r.attrib["failures"])
    errs += int(r.attrib["errors"])
    skips += int(r.attrib["skipped"])
print(f"SUITES={len(files)} TESTS={total} FAILURES={fails} ERRORS={errs} SKIPPED={skips}")
if fails or errs:
    sys.exit(1)
PY

echo "=== 4/4 Verify APK zipalign & signing certificate ==="
APK="app/build/outputs/apk/debug/antiGem-debug.apk"
sha256sum "$APK"
BT_DIR="$(dirname "$(find "${ANDROID_HOME:-/opt/android-sdk}" -maxdepth 4 -name apksigner 2>/dev/null | sort -V | tail -n 1)")"
"$BT_DIR/zipalign" -c 4 "$APK"
echo "ZIPALIGN=OK"
CERT_OUT="$("$BT_DIR/apksigner" verify --print-certs "$APK")"
echo "$CERT_OUT" | grep "SHA-256 digest"
echo "$CERT_OUT" | grep -q "$EXPECTED_CERT" || {
  echo "ERROR: signing cert mismatch (expected $EXPECTED_CERT)"
  exit 1
}
echo "CERT_MATCH=OK"

if command -v readelf >/dev/null 2>&1; then
  echo "=== 5/5 Verify 16 KB ELF LOAD alignment (arm64-v8a) ==="
  for so in app/src/main/jniLibs/arm64-v8a/*.so; do
    BAD_ALIGN="$(readelf -lW "$so" | awk '/LOAD/ && $NF != "0x4000" && $NF != "0x10000" {print $0}')"
    if [ -n "$BAD_ALIGN" ]; then
      echo "ERROR: non-16KB LOAD alignment in $so:"
      echo "$BAD_ALIGN"
      exit 1
    fi
    echo "ELF_16K_OK: $so"
  done
fi
