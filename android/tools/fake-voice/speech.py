#!/usr/bin/env python3
"""Fake voice for the app's audio tests: real synthesized speech and a real offline recognizer, no account.

  speech.py say  "<text>" out.wav    synthesize with espeak-ng (mbrola us2 voice when installed), 16 kHz mono
  speech.py hear in.wav              print what the recognizer (Vosk, small en-us model) heard
  speech.py serve                    one JSON request per stdin line: {"say": text, "wav": path} or {"hear": path}

The tests use `serve` so the model loads once. Set FAKE_VOICE_MODEL to the Vosk model folder (setup.sh).
"""
import json
import os
import subprocess
import sys
import types
import wave

sys.modules.setdefault("srt", types.ModuleType("srt"))  # vosk imports it only for subtitles


def say(text, wav):
    voice = "mb-us2" if os.path.isdir("/usr/share/mbrola/us2") else "en-us"
    raw = wav + ".raw.wav"
    subprocess.run(["espeak-ng", "-v", voice, "-s", "140", "-w", raw, "--", text], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-i", raw, "-ar", "16000", "-ac", "1", wav], check=True)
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
