#!/usr/bin/env bash
# Layer 4: the fake-audio voice loop on the emulator (VoiceLoopDeviceTest, including hands-free: talking while Claude
# works, and pressing the mic over its voice; timings go to logcat under the tag VoiceTiming). The device's TTS synthesizes the user's
# words, the app's AndroidSpeechIn feeds them to the device recognizer (EXTRA_AUDIO_SOURCE), the app talks to this
# checkout's agent on the host (contract_agent.py: scripted Claude, loopback counts as the Tailscale owner, so it
# is reachable from the emulator at 10.0.2.2), and AndroidSpeechOut says the replies.
# Needs a booted emulator (emulator.sh boot) with a recognizer (the google_apis image has one). Exit code = Gradle's.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=${E2E_REPO:-$(cd "$HERE/../../.." && pwd)}
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/share/jdk-17}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SERIAL=${ANDROID_SERIAL:-emulator-${E2E_EMU_PORT:-5580}}
export TMPDIR=${E2E_TMP:-/tmp/e2e-local/tmp}   # cleanup.sh finds this harness's processes by it
mkdir -p "$TMPDIR"
WORK=$(mktemp -d "$TMPDIR/e2e-voice-XXXXXX")
trap 'exec 3>&- 2>/dev/null; wait 2>/dev/null; rm -rf "$WORK"' EXIT

# A throwaway device secret for this run only; never printed.
SECRET=$(python3 -c 'import secrets; print(secrets.token_hex(32))')
mkfifo "$WORK/in"
# A long spoken reply for the hands-free scenarios (the user presses the mic over it, or lets it play out).
cat >"$WORK/replies.json" <<'JSON'
{"story": "<spoken>Once upon a time there was a small server in a cold basement. Every night it ran the tests, sent the reports, and waited patiently for the morning. One day a new fan arrived, and the server finally slept well.</spoken> The end."}
JSON
(cd "$REPO/linux-agent/tests" && FAKE_CLAUDE_BG_SECONDS=${FAKE_CLAUDE_BG_SECONDS:-4} FAKE_CLAUDE_REPLIES="$WORK/replies.json" \
  python3 contract_agent.py Pixel-test "$SECRET" <"$WORK/in" >"$WORK/out") &
exec 3>"$WORK/in"   # the agent serves until this closes
for _ in $(seq 50); do [ -s "$WORK/out" ] && break; sleep 0.2; done
PORT=$(awk '{print $2; exit}' "$WORK/out")
[ -n "$PORT" ] || { echo "agent didn't start" >&2; exit 1; }
echo "agent on 127.0.0.1:$PORT (emulator: 10.0.2.2:$PORT)"

cd "$REPO/android"
P=-Pandroid.testInstrumentationRunnerArguments
./gradlew --parallel -Dorg.gradle.workers.max="${E2E_GRADLE_WORKERS:-16}" ${E2E_GRADLE_ARGS:-} connectedDebugAndroidTest \
  "$P.class=com.lilayam.dellservertools.e2e.VoiceLoopDeviceTest" \
  "$P.agentPort=$PORT" "$P.agentSecret=$SECRET" "$P.agentHost=${E2E_AGENT_HOST:-10.0.2.2}"
