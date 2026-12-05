#!/usr/bin/env bash
# Runs the local end-to-end layers, independent ones in parallel, and prints one summary.
#   agent    linux-agent unit tests + real agent with the real `claude` (real_claude_e2e.py)
#   jvm      Android unit + integration + Robolectric E2E (contract tests against the real agent, fake voice)
#   device   emulator: connectedDebugAndroidTest, then the fake-audio voice loop (voice_device.sh), then the real UI
#            driven against a local agent (ui_drive.py). Sequential: they share the emulator.
# Usage: run_all.sh [--only agent,jvm,device] [--model haiku] [--no-real-claude] [--keep-emulator]
# Logs: $E2E_OUT (default /tmp/e2e-local)/<layer>.log. Exit 0 only if every layer that ran passed.
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=${E2E_REPO:-$(cd "$HERE/../../.." && pwd)}
export E2E_REPO=$REPO
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/share/jdk-17}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SERIAL=${ANDROID_SERIAL:-emulator-${E2E_EMU_PORT:-5580}}
OUT=${E2E_OUT:-/tmp/e2e-local}
WORKERS=${E2E_GRADLE_WORKERS:-16}
# E2E_GRADLE_ARGS: extra flags, e.g. --no-daemon when a stale daemon from a deleted checkout breaks builds.
GRADLE=(./gradlew --parallel "-Dorg.gradle.workers.max=$WORKERS" ${E2E_GRADLE_ARGS:-})
ONLY=agent,jvm,device MODEL=${E2E_MODEL:-} REAL=1 KEEP=0
while [ $# -gt 0 ]; do
  case $1 in
    --only) ONLY=$2; shift ;;
    --model) MODEL=$2; shift ;;
    --no-real-claude) REAL=0 ;;
    --keep-emulator) KEEP=1 ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
  shift
done
mkdir -p "$OUT"
FV=${FAKE_VOICE_HOME:-$HOME/.cache/fake-voice}
if [ -z "${FAKE_VOICE_MODEL:-}" ] && [ -d "$FV/vosk-model-small-en-us-0.15" ]; then
  export FAKE_VOICE_MODEL=$FV/vosk-model-small-en-us-0.15
fi

layer_agent() {
  (cd "$REPO/linux-agent" && python3 -m unittest discover -s tests -t tests) || return 1
  if [ "$REAL" = 1 ] && command -v claude >/dev/null; then
    (cd /tmp && python3 "$HERE/real_claude_e2e.py" ${MODEL:+--model "$MODEL"} --scenario all) || return 1
  else
    echo "SKIPPED real Claude (--no-real-claude or no claude on PATH)"
  fi
}

layer_jvm() {
  [ -n "${FAKE_VOICE_MODEL:-}" ] || echo "note: FAKE_VOICE_MODEL unset, FakeVoiceAudioTest skips (run setup.sh)"
  (cd "$REPO/android" && "${GRADLE[@]}" testDebugUnitTest --rerun)  # --rerun: a cached green run proves nothing
}

layer_device() {
  local rc=0
  "$HERE/emulator.sh" boot || return 1
  (cd "$REPO/android" && "${GRADLE[@]}" connectedDebugAndroidTest) || rc=1
  "$HERE/voice_device.sh" || rc=1
  (cd /tmp && python3 "$HERE/ui_drive.py") || rc=1
  if [ "$REAL" = 1 ] && command -v claude >/dev/null; then
    (cd /tmp && python3 "$HERE/ui_drive.py" --real-claude ${MODEL:+--model "$MODEL"}) || rc=1
  fi
  [ "$KEEP" = 1 ] || "$HERE/emulator.sh" stop
  return $rc
}

declare -A PID
for l in ${ONLY//,/ }; do
  start=$(date +%s)
  ( "layer_$l"; rc=$?; echo "== layer $l exit $rc after $(( $(date +%s) - start ))s"; exit $rc ) >"$OUT/$l.log" 2>&1 &
  PID[$l]=$!
  echo "started $l (log $OUT/$l.log)"
done

fail=0
echo "== summary"
for l in ${ONLY//,/ }; do
  wait "${PID[$l]}"; rc=$?
  [ $rc = 0 ] || fail=1
  printf '%-7s %s  %s\n' "$l" "$([ $rc = 0 ] && echo PASS || echo "FAIL ($rc)")" "$(tail -1 "$OUT/$l.log")"
  grep -hE '^(PASS|FAIL|SKIPPED)|FAILED$|FAILED |LAYER1|UI PASS' "$OUT/$l.log" | sed 's/\x1b\[[0-9;]*m//g' | sed 's/^/    /' | head -40
done
exit $fail
