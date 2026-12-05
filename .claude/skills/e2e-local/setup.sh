#!/usr/bin/env bash
# Prerequisites, all user-local (no sudo) and idempotent, each download checked against a published checksum:
#   JDK 17 (Eclipse Temurin, sha256 from the Adoptium API) into $JAVA_HOME (default ~/.local/share/jdk-17)
#   emulator + system image + AVD via sdkmanager (emulator.sh setup)
#   the fake voice (android/tools/fake-voice/setup.sh: espeak-ng/mbrola debs unpacked, static ffmpeg, Vosk)
# The Android SDK itself (platform 35, build-tools 35, cmdline-tools/latest) must already be at $ANDROID_HOME.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=${E2E_REPO:-$(cd "$HERE/../../.." && pwd)}
JDK=${JAVA_HOME:-$HOME/.local/share/jdk-17}
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}

if [ ! -x "$JDK/bin/java" ] || ! "$JDK/bin/java" -version 2>&1 | grep -q '"17\.'; then
  echo "installing JDK 17 into $JDK"
  tmp=$(mktemp -d)
  python3 -I - "$tmp" <<'PY'
import hashlib, json, sys, urllib.request
out = sys.argv[1]
api = ("https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=linux"
       "&vendor=eclipse")
pkg = json.load(urllib.request.urlopen(api, timeout=60))[0]["binary"]["package"]
data = urllib.request.urlopen(pkg["link"], timeout=600).read()
if hashlib.sha256(data).hexdigest() != pkg["checksum"]:
    sys.exit("JDK download: sha256 mismatch")
open(f"{out}/jdk.tar.gz", "wb").write(data)
print("verified", pkg["name"])
PY
  mkdir -p "$tmp/x" && tar xzf "$tmp/jdk.tar.gz" -C "$tmp/x"
  rm -rf "$JDK" && mkdir -p "$(dirname "$JDK")" && mv "$tmp"/x/jdk-17* "$JDK"
  rm -rf "$tmp"
fi
echo "JDK: $("$JDK/bin/java" -version 2>&1 | head -1)"

[ -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ] || {
  echo "no Android SDK cmdline-tools at $SDK (install Android Studio, or unpack Google's commandlinetools zip into" \
       "$SDK/cmdline-tools/latest after checking its sha256 from developer.android.com/studio)" >&2; exit 1; }
[ -d "$SDK/platforms/android-35" ] || JAVA_HOME=$JDK "$SDK/cmdline-tools/latest/bin/sdkmanager" "platforms;android-35" "build-tools;35.0.0"

JAVA_HOME=$JDK "$HERE/emulator.sh" setup
echo "FAKE_VOICE_MODEL=$(bash "$REPO/android/tools/fake-voice/setup.sh" | tail -1)"
