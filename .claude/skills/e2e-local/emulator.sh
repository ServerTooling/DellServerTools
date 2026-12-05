#!/usr/bin/env bash
# Emulator for connectedDebugAndroidTest, without sudo. Idempotent.
#   emulator.sh setup   install emulator + system image (sdkmanager), create the AVD
#   emulator.sh boot    setup, then boot headless and wait for sys.boot_completed
#   emulator.sh stop    kill the emulator this script started (and any on its console port)
# Env: ANDROID_HOME (default ~/Android/Sdk), JAVA_HOME (default ~/.local/share/jdk-17),
#      E2E_AVD (default e2e-api35), E2E_IMAGE (default system-images;android-35;google_apis;x86_64),
#      E2E_EMU_PORT (default 5580), E2E_EMU_GPU (default swiftshader_indirect).
set -euo pipefail
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_HOME=$SDK ANDROID_SDK_ROOT=$SDK
export JAVA_HOME=${JAVA_HOME:-$HOME/.local/share/jdk-17}
AVD=${E2E_AVD:-e2e-api35}
IMAGE=${E2E_IMAGE:-"system-images;android-35;google_apis;x86_64"}
PORT=${E2E_EMU_PORT:-5580}
SERIAL=emulator-$PORT
STATE=${XDG_CACHE_HOME:-$HOME/.cache}/e2e-local
ADB=$SDK/platform-tools/adb
mkdir -p "$STATE"

setup() {
  local img_dir="$SDK/${IMAGE//;//}"
  if [ ! -x "$SDK/emulator/emulator" ] || [ ! -f "$img_dir/system.img" ]; then
    yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null 2>&1 || true
    "$SDK/cmdline-tools/latest/bin/sdkmanager" --install emulator platform-tools "$IMAGE" | grep -v '^\[' || true
  fi
  [ -w /dev/kvm ] || echo "warning: /dev/kvm not writable; the emulator will be very slow" >&2
  if ! "$SDK/emulator/emulator" -list-avds 2>/dev/null | grep -qx "$AVD"; then
    echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n "$AVD" -k "$IMAGE" -d pixel_6 --force >/dev/null
  fi
  echo "avd $AVD ready"
}

boot() {
  setup
  if "$ADB" devices | grep -q "^$SERIAL[[:space:]]*device"; then echo "$SERIAL already up"; return; fi
  nohup "$SDK/emulator/emulator" -avd "$AVD" -port "$PORT" -no-window -no-audio -no-boot-anim -no-snapshot \
    -gpu "${E2E_EMU_GPU:-swiftshader_indirect}" -memory 4096 -cores 4 >"$STATE/emulator.log" 2>&1 &
  echo $! >"$STATE/emulator.pid"
  "$ADB" -s "$SERIAL" wait-for-device
  for _ in $(seq 1 300); do
    [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
    sleep 2
  done
  [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] || {
    echo "boot timed out; see $STATE/emulator.log" >&2; exit 1; }
  # No "app isn't responding" dialogs over the app under test (a slow software-GPU emulator triggers them).
  "$ADB" -s "$SERIAL" shell settings put global hide_error_dialogs 1
  # Animations off: Compose tests are steadier.
  for k in window_animation_scale transition_animation_scale animator_duration_scale; do
    "$ADB" -s "$SERIAL" shell settings put global $k 0
  done
  echo "$SERIAL booted"
}

stop() {
  "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
  if [ -f "$STATE/emulator.pid" ]; then kill "$(cat "$STATE/emulator.pid")" 2>/dev/null || true; rm -f "$STATE/emulator.pid"; fi
  pkill -f "qemu-system.*-avd $AVD" 2>/dev/null || true
  echo "emulator stopped"
}

case "${1:-}" in setup) setup ;; boot) boot ;; stop) stop ;; *) echo "usage: $0 setup|boot|stop" >&2; exit 2 ;; esac
