#!/usr/bin/env bash
# Relay Agent Browser: the Telegram-free modules' gate (docs/relay/AGENT-BROWSER.md §3), like iOS tools/relay-lab-check.sh.
#
#   Tools/relay-agent-check.sh            # Telegram references, JVM tests, the library (assemble + NewApi lint)
#   Tools/relay-agent-check.sh --jvm      # only the reference check and the JVM tests
#
# 1. fails on any `org.telegram` reference in relay-agent/ and relay-agent-android/ (sources, assets, Gradle files);
# 2. runs relay-agent's JVM tests (standalone Gradle build, outputs under relay.buildRoot/relay-agent-jvm);
# 3. assembles :relay-agent-android and runs its lint (NewApi is fatal: the shared core must stay minSdk 23).
# One Gradle build at a time: do not run it while Tools/relay-build.sh runs.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
RB="$HOME/relay-builds/relay-android"   # the old X5 disk is retired
[[ -d "$RB/gradle-home" ]] && export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$RB/gradle-home}"
BUILD_ROOT="${RELAY_BUILD_ROOT:-$(sed -n 's/^relay\.buildRoot=//p' "$ROOT/local.properties" 2>/dev/null | tail -1 | tr -d '[:space:]')}"
JVM_ONLY=0
[[ "${1:-}" == "--jvm" ]] && JVM_ONLY=1

echo "== 1. no Telegram in relay-agent/ and relay-agent-android/"
if grep -rn --include='*.java' --include='*.kt' --include='*.js' --include='*.gradle' --include='*.pro' --include='*.xml' \
     -e 'org\.telegram' "$ROOT/relay-agent" "$ROOT/relay-agent-android" | grep -v '/build/'; then
  echo "FAIL: Telegram references above" >&2
  exit 1
fi
echo "ok"

echo "== 2. relay-agent JVM tests"
ARGS=(--console=plain -q)
[[ -n "$BUILD_ROOT" ]] && mkdir -p "$BUILD_ROOT" && ARGS+=("-Prelay.buildRoot=$BUILD_ROOT")
(cd "$ROOT/relay-agent" && ./gradlew "${ARGS[@]}" test)
RESULTS="${BUILD_ROOT:-$ROOT/relay-agent/build}/relay-agent-jvm/test-results/test"
[[ -d "$RESULTS" ]] || RESULTS="$ROOT/relay-agent/build/test-results/test"
python3 - "$RESULTS" <<'EOF'
import glob, sys, xml.etree.ElementTree as E
t = f = s = 0
for p in sorted(glob.glob(sys.argv[1] + "/*.xml")):
    r = E.parse(p).getroot()
    t += int(r.get("tests")); f += int(r.get("failures")) + int(r.get("errors")); s += int(r.get("skipped"))
    print("  %-50s %3s tests, %s failed" % (r.get("name"), r.get("tests"), int(r.get("failures")) + int(r.get("errors"))))
print("  total %d tests, %d failed, %d skipped" % (t, f, s))
sys.exit(1 if f or not t else 0)
EOF

[[ $JVM_ONLY -eq 1 ]] && { echo "ok (JVM only)"; exit 0; }

echo "== 3. relay-agent-android: assemble + lint (NewApi fatal)"
GARGS=(--console=plain -q)
[[ -n "$BUILD_ROOT" ]] && GARGS+=("-Prelay.buildRoot=$BUILD_ROOT")
set +e
(cd "$ROOT" && ./gradlew "${GARGS[@]}" :relay-agent-android:assembleDebug :relay-agent-android:lintDebug) 2>&1 \
  | grep -v -e '^w: ' -e 'google-services Gradle plugin' -e 'SDK processing'
rc=${PIPESTATUS[0]}
set -e
[[ $rc -eq 0 ]] || { echo "FAIL: assemble or lint (exit $rc)" >&2; exit 1; }
echo "ok"
