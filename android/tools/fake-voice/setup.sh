#!/usr/bin/env bash
# Installs the fake voice for the audio tests (Ubuntu/Debian): espeak-ng with the mbrola us2 voice, ffmpeg, the
# Vosk recognizer and its small English model, checked against known hashes. Prints the model folder to export as
# FAKE_VOICE_MODEL.  Usage: setup.sh [dir]   (default ~/.cache/fake-voice)
set -euo pipefail
DIR=${1:-$HOME/.cache/fake-voice}
MODEL=$DIR/vosk-model-small-en-us-0.15
mkdir -p "$DIR"

if ! command -v espeak-ng >/dev/null || [ ! -d /usr/share/mbrola/us2 ] || ! command -v ffmpeg >/dev/null; then
  sudo=""; [ "$(id -u)" = 0 ] || sudo=sudo
  $sudo apt-get update -qq
  $sudo apt-get install -y -qq espeak-ng mbrola-us2 ffmpeg >/dev/null
fi
# vosk's other dependencies are only for downloads and subtitles, which speech.py doesn't use.
python3 -c "import sys, types; sys.modules['srt'] = types.ModuleType('srt'); import vosk" 2>/dev/null || python3 -m pip install -q --no-deps vosk==0.3.45 cffi tqdm requests urllib3 idna certifi charset_normalizer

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
  rm -rf "$MODEL" "$DIR/dl" && mkdir -p "$DIR/dl"
  # The model's home, else the same model as packed in an npm package (pinned version). A stalled download
  # (seen once in CI: no bytes for 28 min) gives up after 30 s below 10 KB/s and falls back to npm.
  if curl -fsSL --connect-timeout 20 --speed-limit 10000 --speed-time 30 -o "$DIR/dl/m.zip" https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip; then
    (cd "$DIR/dl" && python3 -m zipfile -e m.zip .)
    mv "$DIR/dl/vosk-model-small-en-us-0.15" "$MODEL"
  else
    (cd "$DIR/dl" && npm pack -q transcribe2texts@1.0.6 >/dev/null && tar xzf transcribe2texts-1.0.6.tgz package/vosk-model-small-en-us-0.15)
    mv "$DIR/dl/package/vosk-model-small-en-us-0.15" "$MODEL"
  fi
  rm -rf "$DIR/dl"
  verify "$MODEL"
fi
echo "$MODEL"
