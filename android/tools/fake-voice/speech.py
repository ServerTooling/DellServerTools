#!/usr/bin/env python3
"""Fake voice for the app's audio tests: real synthesized speech and a real offline recognizer, no account.

  speech.py say  "<text>" out.wav    synthesize with espeak-ng (mbrola us2 voice when installed), 16 kHz mono
  speech.py hear in.wav              print what the recognizer (Vosk, small en-us model) heard
  speech.py serve                    one JSON request per stdin line: {"say": text, "wav": path} or {"hear": path}

The tests use `serve` so the model loads once. Set FAKE_VOICE_MODEL to the Vosk model folder (setup.sh). The tools
setup.sh installs user-locally sit next to it (bin/, site/) and are used before any system-wide ones.
"""
import json
import os
import subprocess
import sys
import types
import wave

sys.modules.setdefault("srt", types.ModuleType("srt"))  # vosk imports it only for subtitles

# setup.sh's user-local install: DIR/vosk-model-…, DIR/bin (espeak-ng, mbrola, ffmpeg), DIR/site (vosk).
_HOME = os.path.dirname(os.path.abspath(os.environ["FAKE_VOICE_MODEL"])) if os.environ.get("FAKE_VOICE_MODEL") else ""
if _HOME and os.path.isdir(os.path.join(_HOME, "bin")):
    os.environ["PATH"] = os.path.join(_HOME, "bin") + os.pathsep + os.environ.get("PATH", "")
if _HOME and os.path.isdir(os.path.join(_HOME, "site")):
    sys.path.insert(0, os.path.join(_HOME, "site"))


def _has_us2():
    return os.path.isdir("/usr/share/mbrola/us2") or bool(_HOME and os.path.isdir(os.path.join(_HOME, "root/usr/share/mbrola/us2")))


def _run(cmd):
    """Runs a tool; a failure names it with what it printed, so the test's error says why."""
    r = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"{cmd[0]} exited {r.returncode}: {r.stderr.strip()[-800:]}")


def say(text, wav):
    voice = "mb-us2" if _has_us2() else "en-us"
    raw = wav + ".raw.wav"
    _run(["espeak-ng", "-v", voice, "-s", "140", "-w", raw, "--", text])
    _run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ar", "16000", "-ac", "1", wav])
    os.unlink(raw)


_model = None


def hear(wav):
    global _model
    from vosk import KaldiRecognizer, Model, SetLogLevel
    if _model is None:
        SetLogLevel(-1)
        _model = Model(os.environ["FAKE_VOICE_MODEL"])
    with wave.open(wav) as w:
        r = KaldiRecognizer(_model, w.getframerate())
        r.AcceptWaveform(w.readframes(w.getnframes()))
    return json.loads(r.FinalResult())["text"]


def main():
    cmd = sys.argv[1]
    if cmd == "say":
        say(sys.argv[2], sys.argv[3])
    elif cmd == "hear":
        print(hear(sys.argv[2]))
    elif cmd == "serve":
        for line in sys.stdin:
            req = json.loads(line)
            try:
                if "say" in req:
                    say(req["say"], req["wav"])
                    out = {"ok": True}
                else:
                    out = {"ok": True, "text": hear(req["hear"])}
            except Exception as e:  # noqa: BLE001 - reported to the test
                out = {"ok": False, "error": str(e)}
            print(json.dumps(out), flush=True)


if __name__ == "__main__":
    main()
