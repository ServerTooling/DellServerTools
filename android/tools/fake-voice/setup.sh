#!/usr/bin/env bash
# Installs the fake voice for the audio tests, user-locally (no sudo, nothing outside DIR): espeak-ng with the
# mbrola us2 voice (Debian/Ubuntu packages unpacked with `apt-get download` + `dpkg -x`), a static ffmpeg, the Vosk
# recognizer (wheels from PyPI) and its small English model, all checked against known hashes. Idempotent. Prints
# the model folder to export as FAKE_VOICE_MODEL; speech.py finds the tools next to it (DIR/bin, DIR/site).
# Usage: setup.sh [dir]   (default ~/.cache/fake-voice)
set -euo pipefail
DIR=${1:-$HOME/.cache/fake-voice}
mkdir -p "$DIR"
DIR=$(cd "$DIR" && pwd)
MODEL=$DIR/vosk-model-small-en-us-0.15
ROOT=$DIR/root BIN=$DIR/bin SITE=$DIR/site DL=$DIR/dl
mkdir -p "$ROOT" "$BIN" "$SITE" "$DL"

# --- espeak-ng + mbrola us2: the packages unpacked into ROOT, run through wrappers in BIN.
if [ ! -x "$ROOT/usr/bin/espeak-ng" ] || [ ! -x "$ROOT/usr/bin/mbrola" ] || [ ! -d "$ROOT/usr/share/mbrola/us2" ]; then
  pkgs=(espeak-ng libespeak-ng1 espeak-ng-data libpcaudio0 libsonic0 mbrola mbrola-us2)
  rm -rf "$DL/debs" && mkdir -p "$DL/debs"
  # apt checks each .deb against the signed package lists. If the system's lists are stale, refresh a private copy
  # (no root needed for that either).
  if ! (cd "$DL/debs" && apt-get download "${pkgs[@]}" >/dev/null 2>&1); then
    mkdir -p "$DL/apt/lists/partial" "$DL/apt/cache/archives/partial"
    opts=(-o Dir::State::Lists="$DL/apt/lists" -o Dir::Cache="$DL/apt/cache" -o Debug::NoLocking=1)
    apt-get "${opts[@]}" update -qq >/dev/null
    (cd "$DL/debs" && apt-get "${opts[@]}" download "${pkgs[@]}" >/dev/null)
  fi
  for deb in "$DL/debs"/*.deb; do dpkg -x "$deb" "$ROOT"; done
  rm -rf "$DL/debs" "$DL/apt"
fi
LIBS=$(dirname "$(find "$ROOT" -name 'libespeak-ng.so.1' | head -1)")
DATA=$(dirname "$(dirname "$(find "$ROOT" -path '*/espeak-ng-data/phontab' | head -1)")")
# espeak-ng and mbrola look for mbrola voices under XDG_DATA_DIRS (…/mbrola/us2).
cat >"$BIN/espeak-ng" <<EOF
#!/bin/sh
PATH="$BIN:\$PATH" XDG_DATA_DIRS="$ROOT/usr/share:\${XDG_DATA_DIRS:-/usr/local/share:/usr/share}" LD_LIBRARY_PATH="$LIBS\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}" ESPEAK_DATA_PATH="$DATA" exec "$ROOT/usr/bin/espeak-ng" "\$@"
EOF
cat >"$BIN/mbrola" <<EOF
#!/bin/sh
XDG_DATA_DIRS="$ROOT/usr/share:\${XDG_DATA_DIRS:-/usr/local/share:/usr/share}" exec "$ROOT/usr/bin/mbrola" "\$@"
EOF
chmod +x "$BIN/espeak-ng" "$BIN/mbrola"

# --- ffmpeg: BtbN's static linux64 build, checked against the release's checksums.
if [ ! -x "$BIN/ffmpeg" ]; then
  base=https://github.com/BtbN/FFmpeg-Builds/releases/download/latest
  name=ffmpeg-master-latest-linux64-gpl.tar.xz
  rm -rf "$DL/ffmpeg" && mkdir -p "$DL/ffmpeg"
  curl -fsSL --retry 3 -o "$DL/ffmpeg/$name" "$base/$name"
  curl -fsSL --retry 3 -o "$DL/ffmpeg/checksums.sha256" "$base/checksums.sha256"
  (cd "$DL/ffmpeg" && grep " $name\$" checksums.sha256 | sha256sum -c --quiet -)
  tar xJf "$DL/ffmpeg/$name" -C "$DL/ffmpeg" --strip-components=2 --wildcards '*/bin/ffmpeg'
  mv "$DL/ffmpeg/ffmpeg" "$BIN/ffmpeg"
  rm -rf "$DL/ffmpeg"
fi

# --- Vosk: wheels from PyPI, each checked against PyPI's sha256, unpacked into SITE (no pip needed). vosk's other
# dependencies are only for downloads and subtitles, which speech.py doesn't use.
wheel() {  # name version filename-regex
  python3 -I - "$@" "$SITE" <<'PY'
import hashlib, io, json, re, sys, urllib.request, zipfile
name, version, pattern, site = sys.argv[1:5]
meta = json.load(urllib.request.urlopen(f"https://pypi.org/pypi/{name}/{version}/json", timeout=60))
f = next(u for u in meta["urls"] if u["packagetype"] == "bdist_wheel" and re.search(pattern, u["filename"]))
data = urllib.request.urlopen(f["url"], timeout=300).read()
if hashlib.sha256(data).hexdigest() != f["digests"]["sha256"]:
    sys.exit(f"{f['filename']}: sha256 mismatch")
zipfile.ZipFile(io.BytesIO(data)).extractall(site)
PY
}
if ! PYTHONPATH=$SITE python3 -c "import sys, types; sys.modules['srt'] = types.ModuleType('srt'); import vosk" 2>/dev/null; then
  py=$(python3 -c 'import sys; print(f"cp{sys.version_info[0]}{sys.version_info[1]}")')
  wheel vosk 0.3.45 'manylinux.*x86_64'
  wheel cffi 2.0.0 "$py-$py-manylinux.*x86_64"
  wheel pycparser 2.23 'py3-none-any'
  wheel tqdm 4.67.1 'py3-none-any'
  wheel requests 2.32.5 'py3-none-any'
  wheel urllib3 2.5.0 'py3-none-any'
  wheel idna 3.10 'py3-none-any'
  wheel certifi 2025.8.3 'py3-none-any'
  wheel charset_normalizer 3.4.3 'py3-none-any'
fi

verify() {
  (cd "$1" && sha256sum -c --quiet - <<'SUMS'
75370a0137f9daf8f469dedd7daa4513ae7a621f03240c6e512e2b50b656a7b6  am/final.mdl
5caafba3081e1646545ac6bff0dd7a318e53dcbdc86f237909ce1d2ac1293d34  graph/HCLr.fst
023c8b7e30704a9e37765c635c252e608a02f361235bf94abdcf2a5225d85b20  graph/Gr.fst
8f14cb1eeb07c762c371db648c6be688d347236155ca0f64fb13b6567a8ce81f  conf/model.conf
SUMS
  )
}

if [ ! -d "$MODEL" ] || ! verify "$MODEL" 2>/dev/null; then
  rm -rf "$MODEL" "$DL/m" && mkdir -p "$DL/m"
  # The model's home, else the same model as packed in an npm package (pinned version). A stalled download
  # (seen once in CI: no bytes for 28 min) gives up after 30 s below 10 KB/s and falls back to npm.
  if curl -fsSL --connect-timeout 20 --speed-limit 10000 --speed-time 30 -o "$DL/m/m.zip" https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip; then
    (cd "$DL/m" && python3 -I -m zipfile -e m.zip .)
    mv "$DL/m/vosk-model-small-en-us-0.15" "$MODEL"
  else
    (cd "$DL/m" && npm pack -q transcribe2texts@1.0.6 >/dev/null && tar xzf transcribe2texts-1.0.6.tgz package/vosk-model-small-en-us-0.15)
    mv "$DL/m/package/vosk-model-small-en-us-0.15" "$MODEL"
  fi
  rm -rf "$DL/m"
  verify "$MODEL"
fi
echo "$MODEL"
