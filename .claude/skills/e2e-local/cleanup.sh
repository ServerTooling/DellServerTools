#!/usr/bin/env bash
# Stops what the e2e-local layers start and removes their temp files. Touches only this skill's processes: those
# whose command line holds its temp root ($E2E_TMP, default /tmp/e2e-local/tmp: agents' chat runners, the Claude
# processes and MCP servers they start) and contract_agent.py started from this repo. Never the installed agent,
# its chats, or other checkouts' test runs.   Usage: cleanup.sh [--all]   (--all also removes the logs in $E2E_OUT)
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=${E2E_REPO:-$(cd "$HERE/../../.." && pwd)}
OUT=${E2E_OUT:-/tmp/e2e-local}
TMPROOT=${E2E_TMP:-/tmp/e2e-local/tmp}

"$HERE/emulator.sh" stop
# The adb server is shared: stop it only when no other emulator or device (another checkout's run) is attached.
ADB=${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb
sleep 1
others=$("$ADB" devices 2>/dev/null | awk 'NR>1 && NF' | grep -v "^emulator-${E2E_EMU_PORT:-5580}[[:space:]]" || true)
if [ -z "$others" ]; then "$ADB" kill-server 2>/dev/null || true; else echo "adb server kept: other devices attached"; fi

mine() {
  pgrep -u "$(id -u)" -f "$TMPROOT/|real_claude_e2e.py|ui_drive.py|voice_device.sh|e2e-local/scenarios.py|agent_scenarios.py"
  for pid in $(pgrep -u "$(id -u)" -f contract_agent.py); do
    [ "$(readlink "/proc/$pid/cwd")" = "$REPO/linux-agent/tests" ] && echo "$pid"
  done
}
pids=$(mine | grep -vx "$$" | sort -u)
[ -n "$pids" ] && kill $pids 2>/dev/null
sleep 2
pids=$(mine | grep -vx "$$" | sort -u)
[ -n "$pids" ] && kill -9 $pids 2>/dev/null

rm -rf "$TMPROOT"
[ "${1:-}" = --all ] && rm -rf "$OUT"
left=$(mine | grep -vx "$$" | wc -l)
emu=$(pgrep -u "$(id -u)" -fc "qemu-system.*-avd ${E2E_AVD:-e2e-api35}" || true)
echo "cleanup done; test processes left: $left; emulators left: ${emu:-0}"
