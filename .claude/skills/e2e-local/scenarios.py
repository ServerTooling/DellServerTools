#!/usr/bin/env python3
"""Layer 5: human-style scenarios. The real app UI on the emulator, this checkout's agent, and the real `claude`
(--model haiku), the way a person would use them: talking in speak mode, typing, reacting, allowing a permission,
and the PC or the network going away mid-conversation. Each scenario checks what a person would see or find
afterwards (a commit in the repo, a reply on screen and said out loud, a file a helper made), not only "no crash".

Pieces:
  - Agent: linux-agent/tests/helpers.py's throwaway HOME under $E2E_TMP (default /tmp/e2e-local/tmp); its only
    project is a scratch git repo there (`e2e-scratch`, no remote, local commit identity). Loopback callers count as
    the Tailscale owner (test-only, like ui_drive.py), so the emulator reaches it at 10.0.2.2. The agent runs
    in-process, so a scenario can restart it on the same port.
  - Claude: the real CLI through a CLAUDE_BIN wrapper (real HOME for the login, `--model` only there).
  - Voice: what the user says is synthesized on the host by android/tools/fake-voice (espeak-ng + mbrola) and queued
    for the debug build's fake mic (android/app/src/debug/.../FakeMic.kt, via `run-as`); the device's real
    recognizer hears it and the real TTS says the reply. "Said out loud" is read from Android's audio focus log
    (`dumpsys audio`): the app takes focus for each thing it says.
  - Observer: a second paired device polls the chat's events (as the app does) to time each turn: send -> first
    partial -> first block -> spoken -> turn end, and to check seq order and duplicates.

Scenarios (each in a new session): project, background, interrupt, reaction, permission, resilience, markdown.
Usage: scenarios.py [--model haiku] [--only project,background,...] [--timeout 240]
Needs: a booted emulator with the debug APK built (./gradlew assembleDebug), `claude` logged in, the fake voice
(android/tools/fake-voice/setup.sh; FAKE_VOICE_MODEL or ~/.cache/fake-voice). Prints PASS/FAIL/SKIP lines and a
timing table; screenshots, UI dumps and logs of failures go to $E2E_OUT/scenarios/.
"""
import argparse
import json
import os
import re
import secrets
import shutil
import signal
import subprocess
import sys
import threading
import time
import traceback
import uuid
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import ui_drive as ui  # noqa: E402  (sets TMPDIR to our temp root and imports linux-agent/tests/helpers.py)

helpers = ui.helpers
server = helpers.server
REPO = ui.REPO
PKG = ui.PKG
OUT = ui.OUT / "scenarios"
FOLDER = "e2e-scratch"
SCRATCH = helpers.ROOT / FOLDER
FV_MODEL = os.environ.get("FAKE_VOICE_MODEL") or os.path.join(ui.REAL_HOME, ".cache/fake-voice/vosk-model-small-en-us-0.15")
TOKEN = secrets.token_hex(2)


class Fail(Exception):
    pass


class CheckFail(Fail):
    """A check that failed (its FAIL line is printed already)."""


class Skip(Exception):
    pass


# ------------------------------------------------------------------------------------------------ agent + observer

class Agent:
    """The agent in this process on a fixed port; restart() brings it back on the same port, state kept on disk."""

    def __init__(self):
        cfg = helpers.HOME / ".config" / "claude-control"
        self.store = helpers.devices.DeviceStore(cfg / "devices.json")
        self.codes = helpers.devices.PairingCodes(cfg / "pairing.json")
        self.port = 0
        self.srv = None
        self.start()

    def start(self):
        self.srv = server.Agent(("127.0.0.1", self.port), {helpers.OWNER}, self.store, self.codes)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def stop(self):
        if self.srv:
            self.srv.shutdown()
            self.srv.server_close()
            self.srv = None

    def signed(self, method, path, body=None, device="e2e-observer", secret=None):
        r = helpers.Running.__new__(helpers.Running)
        r.port = self.port
        return r.signed(method, path, body, device=device, secret=secret)


class Observer:
    """Polls one chat's events like the app does; keeps every event with the host time it was first seen."""

    def __init__(self, agent, secret, chat_id):
        self.agent, self.secret, self.chat = agent, secret, chat_id
        self.events, self.partials, self.errors = [], [], []
        self.after, self.pn, self.pl = 0, 0, 0
        self.lock = threading.Lock()
        self.running = True
        threading.Thread(target=self.loop, daemon=True).start()

    def loop(self):
        while self.running:
            try:
                st, body = self.agent.signed(
                    "GET", f"/api/v1/chat/events?chat={self.chat}&after={self.after}&wait=2&pn={self.pn}&pl={self.pl}",
                    secret=self.secret)
            except Exception as e:  # noqa: BLE001 - the agent may be down on purpose (resilience)
                self.errors.append((time.time(), repr(e)))
                time.sleep(0.5)
                continue
            if st != 200:
                self.errors.append((time.time(), st))
                time.sleep(0.5)
                continue
            now = time.time()
            with self.lock:
                for e in body["events"]:
                    e["_seen"] = now
                    self.events.append(e)
                self.after = body["last"]
                p = body.get("partial") or {}
                if p.get("text"):
                    if (p.get("n"), len(p["text"])) != (self.pn, self.pl):
                        self.partials.append((now, p.get("n"), p["text"]))
                    self.pn, self.pl = p.get("n", 0), len(p["text"])

    def close(self):
        self.running = False

    def of(self, kind, since_seq=0, **match):
        with self.lock:
            return [e for e in self.events if e["type"] == kind and e["seq"] > since_seq
                    and all(e.get(k) == v for k, v in match.items())]

    def last_seq(self):
        with self.lock:
            return self.events[-1]["seq"] if self.events else 0

    on_tick = None  # set by Run: answers permission questions in the UI like the person would

    def wait(self, what, pred, timeout):
        until = time.time() + timeout
        while time.time() < until:
            r = pred()
            if r:
                return r
            if self.on_tick:
                self.on_tick()
            time.sleep(0.3)
        raise Fail(f"timed out after {timeout}s waiting for {what}")

    def open_questions(self):
        with self.lock:
            answered = {e["id"] for e in self.events if e["type"] == "permission_answer"}
            return [e for e in self.events if e["type"] == "permission" and e["id"] not in answered]

    def first_partial_after(self, t):
        with self.lock:
            return next((p[0] for p in self.partials if p[0] >= t), None)

    def check_order(self):
        """Seqs strictly increase with no gap, and no client message id appears twice."""
        with self.lock:
            seqs = [e["seq"] for e in self.events]
            ids = [e["id"] for e in self.events if e["type"] == "user" and e.get("id")]
        gaps = [(a, b) for a, b in zip(seqs, seqs[1:]) if b != a + 1]
        dups = sorted({i for i in ids if ids.count(i) > 1})
        return gaps, dups

    def dump(self):
        with self.lock:
            return [{k: (v[:200] if isinstance(v, str) else v) for k, v in e.items()} for e in self.events]


# ------------------------------------------------------------------------------------------------ device helpers

def adb(*a, check=False, **kw):
    return subprocess.run([*ui.ADB, *a], capture_output=True, text=True, check=check, **kw).stdout


def screen():
    """(texts, nodes) on screen now. Pairing codes never get here: the form is gone by the time scenarios run."""
    ns = ui.nodes()
    return [n["text"] for n in ns if n["text"]], ns


def wait_node(pattern, timeout=30, gone=False):
    rx = re.compile(pattern)
    until = time.time() + timeout
    while time.time() < until:
        hits = [n for n in ui.nodes() if n["text"] and rx.search(n["text"])]
        if gone and not hits:
            return True
        if hits and not gone:
            return hits[-1]
        time.sleep(0.5)
    return None


def tap_node(pattern, timeout=20, last=True):
    rx = re.compile(pattern)
    until = time.time() + timeout
    while time.time() < until:
        hits = [n for n in ui.nodes() if n["text"] and rx.search(n["text"])]
        if hits:
            ui.tap(hits[-1] if last else hits[0])
            return hits[-1] if last else hits[0]
        time.sleep(0.5)
    raise Fail(f"nothing on screen matches {pattern!r}")


def long_press(n, ms=1200):
    x, y = n["center"]
    adb("shell", "input", "swipe", str(x), str(y), str(x), str(y), str(ms))
    time.sleep(0.8)


class Device:
    """Device clock, audio focus log (what the app said out loud) and the fake mic queue."""

    def __init__(self):
        self.n = 0
        self.uid = None

    def epoch_of(self, stamp):
        """A focus log time ('MM-DD HH:MM:SS:mmm', device local time) as host epoch seconds."""
        if not hasattr(self, "_off"):
            out = adb("shell", "date", "+%s %Y-%m-%d %H:%M:%S").split()
            dev_epoch = int(out[0])
            local = time.mktime(time.strptime(f"{out[1]} {out[2]}", "%Y-%m-%d %H:%M:%S"))
            self._year, self._off = out[1][:4], dev_epoch - local
        m = re.match(r"(\d\d-\d\d \d\d:\d\d:\d\d)[:.](\d{3})", stamp)
        t = time.mktime(time.strptime(f"{self._year}-{m.group(1)}", "%Y-%m-%d %H:%M:%S"))
        return t + self._off + int(m.group(2)) / 1000

    def focus(self):
        """[(epoch, 'request'|'abandon')] of the app's audio focus: each request is something it started saying."""
        if self.uid is None:
            m = re.search(r"userId=\S+ appId=(\d+)|uid[=:](\d+)", adb("shell", "dumpsys", "package", PKG))
            self.uid = m and (m.group(1) or m.group(2))
        out, ev = adb("shell", "dumpsys", "audio"), []
        section = out.split("focus commands as seen by MediaFocusControl", 1)[-1]
        for line in section.splitlines():
            if PKG not in line and not (self.uid and f"uid/pid {self.uid}/" in line):
                continue
            m = re.match(r"\s*(\d\d-\d\d \d\d:\d\d:\d\d[:.]\d{3})\s+(requestAudioFocus|abandonAudioFocus)", line)
            if m:
                ev.append((self.epoch_of(m.group(1)), "request" if m.group(2).startswith("request") else "abandon"))
        return ev

    def mic_on(self):
        adb("shell", "run-as", PKG, "mkdir", "-p", "files/fake-mic")

    def mic_off(self):
        adb("shell", "run-as", PKG, "rm", "-rf", "files/fake-mic")

    def say(self, voice, text):
        """Queues `text` (synthesized on the host) for the next time speak mode opens the mic."""
        self.n += 1
        wav = helpers.TMP / f"say-{self.n}.wav"
        voice.say(text, str(wav))
        with wave.open(str(wav)) as w:
            assert (w.getframerate(), w.getnchannels(), w.getsampwidth()) == (16000, 1, 2)
            pcm = w.readframes(w.getnframes())
        pcm = b"\0" * 16000 + pcm + b"\0" * 48000  # 0.5 s before, 1.5 s after: the recognizer hears the end
        name = f"files/fake-mic/{self.n:04d}.pcm"
        subprocess.run([*ui.ADB, "shell", f"run-as {PKG} sh -c 'cat > {name}.part && mv {name}.part {name}'"],
                       input=pcm, check=True, capture_output=True)
        return time.time()

    def queued(self):
        return [x for x in adb("shell", "run-as", PKG, "ls", "files/fake-mic").split() if x.endswith(".pcm")]

    def network(self, on):
        for svc in ("wifi", "data"):
            adb("shell", "svc", svc, "enable" if on else "disable")


class Voice:
    """android/tools/fake-voice/speech.py serve: espeak-ng (mbrola us2) to 16 kHz WAV."""

    def __init__(self):
        env = {**os.environ, "FAKE_VOICE_MODEL": FV_MODEL}
        self.p = subprocess.Popen([sys.executable, str(REPO / "android/tools/fake-voice/speech.py"), "serve"],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, env=env)

    def say(self, text, wav):
        self.p.stdin.write(json.dumps({"say": text, "wav": wav}) + "\n")
        self.p.stdin.flush()
        r = json.loads(self.p.stdout.readline())
        if not r.get("ok"):
            raise Fail(f"fake voice: {r.get('error')}")

    def close(self):
        self.p.stdin.close()
        self.p.wait(timeout=10)


# ------------------------------------------------------------------------------------------------ the run

class Run:
    def __init__(self, args):
        self.args = args
        self.results = []   # (scenario, check, status, detail)
        self.timings = []   # (scenario, turn, {metric: seconds})
        self.dev = Device()
        self.voice = None
        self.seen_chats = set()
        self.obs = None
        self.auto_allow, self.allowed = True, []

    # ---- reporting
    def check(self, scen, name, ok, detail=""):
        status = "PASS" if ok else "FAIL"
        self.results.append((scen, name, status, detail))
        print(f"{status} [{scen}] {name} {detail}".rstrip(), flush=True)
        if not ok:
            raise CheckFail(f"{name} {detail}")

    def skip(self, scen, name, why):
        self.results.append((scen, name, "SKIP", why))
        print(f"SKIP [{scen}] {name}: {why}", flush=True)

    def timing(self, scen, turn, sent, user_seq=None, spoken=True):
        """Times one turn from `sent` (host time): first partial, first block, said out loud, turn end."""
        o = self.obs
        first_block = next((e for e in o.of("assistant", user_seq or 0)), None)
        end = next((e for e in o.of("turn_end", user_seq or 0)), None)
        partial = o.first_partial_after(sent)
        m = {"partial": partial and partial - sent,
             "block": first_block and first_block["_seen"] - sent,
             "end": end and end["_seen"] - sent}
        if spoken:
            reqs = [t for t, k in self.dev.focus() if k == "request" and first_block and t >= first_block["t"] - 1]
            m["spoken"] = reqs[0] - sent if reqs else None
        self.timings.append((scen, turn, m))
        return m

    def failure_artifacts(self, scen):
        OUT.mkdir(parents=True, exist_ok=True)
        stamp = f"{scen}-{int(time.time())}"
        with open(OUT / f"{stamp}.png", "wb") as f:
            f.write(subprocess.run([*ui.ADB, "exec-out", "screencap", "-p"], capture_output=True).stdout)
        texts, _ = screen()
        (OUT / f"{stamp}-screen.txt").write_text("\n".join(texts))
        if self.obs:
            (OUT / f"{stamp}-events.json").write_text(json.dumps(self.obs.dump(), indent=1, ensure_ascii=False))
        (OUT / f"{stamp}-logcat.txt").write_text(adb("logcat", "-d", "-t", "3000"))
        print(f"     artifacts: {OUT}/{stamp}*; visible: {texts[:30]}", flush=True)

    # ---- setup
    def setup_agent(self):
        for d in ("myproject", "other"):
            shutil.rmtree(helpers.ROOT / d, ignore_errors=True)
        SCRATCH.mkdir(parents=True, exist_ok=True)
        git = lambda *a: subprocess.run(["git", "-C", str(SCRATCH), *a], check=True, capture_output=True, text=True)
        git("init", "-q", "-b", "main")
        git("config", "user.name", "E2E Test")
        git("config", "user.email", "e2e@example.com")
        git("config", "commit.gpgsign", "false")
        (SCRATCH / "README.md").write_text("Scratch repo for the e2e-local scenarios. Never pushed.\n")
        (SCRATCH / ".gitignore").write_text(".claude/\n")
        (SCRATCH / ".claude").mkdir(exist_ok=True)
        # What a person would have allowed once already; the permission scenario's `touch` stays unallowed.
        (SCRATCH / ".claude" / "settings.json").write_text(json.dumps({"permissions": {"allow": [
            "Write", "Edit", "Bash(git add:*)", "Bash(git commit:*)", "Bash(git status:*)", "Bash(git log:*)",
            "Bash(git diff:*)", "Bash(python3 -c:*)", "Bash(sleep:*)", "Bash(cat:*)", "Bash(ls:*)"]}}))
        git("add", "-A")
        git("commit", "-q", "-m", "Initial commit")
        (helpers.HOME / ".claude.json").write_text(json.dumps(
            {"projects": {str(SCRATCH.resolve()): {"hasTrustDialogAccepted": True}}}))
        wrapper = helpers.TMP / "claude-wrapper.sh"
        wrapper.write_text('#!/bin/sh\nunset XDG_CACHE_HOME XDG_CONFIG_HOME XDG_DATA_HOME\nexport HOME="$E2E_REAL_HOME"\n'
                           'if [ -n "$E2E_MODEL" ]; then exec "$E2E_REAL_CLAUDE" --model "$E2E_MODEL" "$@"; fi\n'
                           'exec "$E2E_REAL_CLAUDE" "$@"\n')
        wrapper.chmod(0o755)
        extra = {"CLAUDE_BIN": str(wrapper), "E2E_REAL_HOME": ui.REAL_HOME, "E2E_REAL_CLAUDE": ui.REAL_CLAUDE,
                 "E2E_MODEL": self.args.model}
        os.environ.update(extra)
        server.ENV.update(extra)
        server.Handler._authorized = lambda h: h.client_address[0] in ("127.0.0.1", "::1")
        self.agent = Agent()
        self.secret = secrets.token_hex(32)
        self.agent.store.add("e2e-observer", self.secret)
        print(f"agent on 127.0.0.1:{self.agent.port} (emulator 10.0.2.2), temp {helpers.TMP}, "
              f"model {self.args.model or '(user settings)'}", flush=True)

    def setup_app(self):
        apk = REPO / "android/app/build/outputs/apk/debug/app-debug.apk"
        if not apk.is_file():
            raise Fail(f"no {apk} (./gradlew assembleDebug)")
        adb("install", "-r", "-t", str(apk), check=True)
        adb("shell", "pm", "clear", PKG)
        for p in ("POST_NOTIFICATIONS", "RECORD_AUDIO"):
            adb("shell", "pm", "grant", PKG, f"android.permission.{p}")
        self.dev.network(True)
        adb("logcat", "-c")
        adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
        time.sleep(3)
        self.dev.mic_on()
        tap_node(r"^Linux PC \(Claude\)$", timeout=30)
        ui.type_into(r"Name \(optional\)", "Emulator")
        ui.type_into(r"Tailscale name", "10.0.2.2")
        port = ui.find(r"Port", edit=True)
        ui.tap(port)
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(8):
            adb("shell", "input", "keyevent", "KEYCODE_DEL")
        adb("shell", "input", "text", str(self.agent.port))
        adb("shell", "input", "keyevent", "111")
        ui.type_into(r"Pairing code", self.agent.codes.issue())
        tap_node(r"^(Pair and save|Save)$")
        card = ui.find(re.escape(f"10.0.2.2:{self.agent.port}"), timeout=30)
        if not card:
            raise Fail("PC card didn't appear after pairing")
        ui.tap(card)
        # The deck opens on Now; the folder is under Folders (no sessions yet: every folder is shown).
        tap_node(r"^Folders$", timeout=30, last=False)
        tap_node(rf"^{re.escape(FOLDER)}$", timeout=30, last=False)
        tap_node(r"^(Chat|CHAT)$", timeout=30, last=False)
        # No open session in the folder: Chat asks first ("Start a session in myproject?").
        tap_node(r"^New session( alongside it)?$", timeout=10, last=False)
        if not ui.find(r"^Message$", edit=True, timeout=30, scroll=False):
            raise Fail("chat didn't open")
        self.voice = Voice()

    # ---- chat helpers
    def new_session(self, scen):
        """A new session in the app, and an observer on it."""
        if self.obs:
            self.obs.close()
            if self.obs.of("user"):
                if wait_node(r"^Speaking$|^Listening$|^Ready$|^Thinking$", timeout=1):
                    self.type_mode()
                tap_node(r"^New session$", last=False)
                if wait_node(r"^Cancel$", timeout=5):
                    tap_node(r"^New session$")  # the dialog's button comes after the toolbar's icon
        chat_id = None
        until = time.time() + 30
        while time.time() < until and not chat_id:
            chats = server.chat.list_chats(FOLDER, ping=False)
            fresh = [c for c in chats if c["id"] not in self.seen_chats]
            if fresh:
                chat_id = fresh[0]["id"]
            elif self.obs and not self.obs.of("user"):
                chat_id = self.obs.chat  # it was still empty: the app keeps it
            time.sleep(0.5)
        if not chat_id:
            raise Fail("the app's new session didn't reach the PC")
        self.seen_chats.add(chat_id)
        self.obs = Observer(self.agent, self.secret, chat_id)
        self.obs.on_tick = self.allow_in_ui
        self.auto_allow, self.allowed = True, []
        print(f"   [{scen}] chat {chat_id}", flush=True)

    def allow_in_ui(self):
        """A permission question is open: tap "Allow once" (chat) or "Yes, allow" (speak mode), as the person would.
        Off in the permission scenario, which answers it itself."""
        if not self.auto_allow or not self.obs.open_questions():
            return
        b = wait_node(r"^Allow once$|^Yes, allow$", timeout=2)
        if b:
            ui.tap(b)
            self.allowed.append(self.obs.open_questions()[0].get("summary", ""))
            print(f"   allowed in the app (as the user): {self.allowed[-1][:80]!r}", flush=True)

    def type_and_send(self, text):
        field = ui.find(r"^Message$", edit=True, timeout=20, scroll=False)
        if not field:
            raise Fail("no message field")
        ui.tap(field)
        adb("shell", "input", "text", text.replace(" ", "%s").replace("'", "\\'").replace("?", "\\?"))
        tap_node(r"^Send$", timeout=5)
        return time.time()

    def user_event(self, pred, timeout=60, since=0):
        return self.obs.wait("the message to reach the PC",
                             lambda: next((e for e in self.obs.of("user", since) if pred(e)), None), timeout)

    def turn_end_after(self, seq, timeout, woke=None):
        def f():
            for e in self.obs.of("turn_end", seq):
                if woke is None or bool(e.get("woke")) == woke:
                    return e
        return self.obs.wait("Claude's turn to end", f, timeout)

    def text_between(self, a, b=None):
        return " ".join(e["text"] for e in self.obs.of("assistant", a) if b is None or e["seq"] < b)

    def speak_mode(self):
        tap_node(r"^Speak$")
        if not wait_node(r"^Ready$|^Listening$", timeout=15):
            raise Fail("speak mode didn't open")
        if wait_node(r"^Ready$", timeout=1):
            tap_node(r"^Mic$")  # tap: hands-free, the mic reopens after each reply
        if not wait_node(r"^Listening$", timeout=10):
            raise Fail("the mic didn't open")

    def type_mode(self):
        tap_node(r"Type instead")
        ui.find(r"^Message$", edit=True, timeout=10, scroll=False)

    def say_and_wait_heard(self, text, timeout=60):
        """Says `text`; returns (the user event the recognizer produced, when it reached the PC)."""
        since = self.obs.last_seq()
        t = self.dev.say(self.voice, text)
        e = self.user_event(lambda e: e.get("voice"), timeout, since)
        print(f"   heard {e['text']!r} {e['_seen'] - t:.1f}s after saying {text!r}", flush=True)
        return e

    def spoken_after(self, t, timeout=30):
        """Waits until the app said something out loud after host time `t` (its audio focus request)."""
        until = time.time() + timeout
        while time.time() < until:
            reqs = [x for x, k in self.dev.focus() if k == "request" and x >= t]
            if reqs:
                return reqs[0]
            time.sleep(1)
        return None

    # ------------------------------------------------------------------------------------------- scenarios

    def s_project(self):
        """Talk: make a file and commit it. Checks the repo, the reply on screen and that it was said."""
        s = "project"
        self.new_session(s)
        self.speak_mode()
        u = self.say_and_wait_heard("Please create a file called hello dot T X T containing the word hi, "
                                    "and commit it to git.")
        self.check(s, "speech recognized and sent as a voice message", "hello" in u["text"].lower(), repr(u["text"]))
        sent = u["_seen"]

        def committed():
            r = subprocess.run(["git", "-C", str(SCRATCH), "log", "--format=%s", "--name-only", "-n", "5"],
                               capture_output=True, text=True).stdout
            return "hello.txt" in r and (SCRATCH / "hello.txt").exists()
        self.obs.wait("hello.txt committed", committed, self.args.timeout)
        content = (SCRATCH / "hello.txt").read_text().strip().lower()
        self.check(s, "hello.txt in the repo with 'hi'", content.rstrip(".!") == "hi", repr(content))
        log = subprocess.run(["git", "-C", str(SCRATCH), "log", "--oneline"], capture_output=True, text=True).stdout
        dirty = subprocess.run(["git", "-C", str(SCRATCH), "status", "--porcelain", "hello.txt"], capture_output=True,
                               text=True).stdout
        self.check(s, "committed on top of the initial commit, tree clean", len(log.splitlines()) >= 2 and not dirty,
                   f"{len(log.splitlines())} commits")
        end = self.turn_end_after(u["seq"], self.args.timeout)
        spoken = self.spoken_after(next(e for e in self.obs.of("assistant", u["seq"]))["t"] - 1)
        m = self.timing(s, "create+commit", sent, u["seq"])
        self.check(s, "reply said out loud", spoken is not None, f"{m}")
        self.check(s, "reply on screen (SAID OUT LOUD)", wait_node(r"SAID OUT LOUD", timeout=10) is not None or
                   wait_node(r"^“", timeout=5) is not None)
        self.check(s, "turn ended ok", bool(end.get("ok")))

    def s_background(self):
        """Talk: start a helper; ask something quick while it runs; its result comes by itself, said out loud."""
        s = "background"
        self.new_session(s)
        self.speak_mode()
        u = self.say_and_wait_heard("Start a background helper agent that waits twenty seconds and then reports "
                                    "the word banana. Tell me when you have started it.")
        first_end = self.turn_end_after(u["seq"], 120)
        self.timing(s, "start helper", u["_seen"], u["seq"])
        bg = self.obs.wait("background count to go up", lambda: [e for e in self.obs.of("background") if e["count"] >= 1],
                           60)
        self.check(s, "helper running (background count >= 1)", bool(bg), f"tasks={bg[0].get('tasks')}")
        q = self.say_and_wait_heard("Quick question. What is six times seven?")
        qend = self.turn_end_after(q["seq"], 60, woke=False)
        answer = self.text_between(q["seq"], qend["seq"])
        m = self.timing(s, "quick question", q["_seen"], q["seq"])
        still = [e for e in self.obs.of("background") if e["seq"] < qend["seq"]]
        self.check(s, "quick question answered while the helper runs",
                   bool(re.search(r"\b42\b|forty[- ]two", answer, re.I)) and still and still[-1]["count"] >= 1,
                   f"{answer[:80]!r} end {m['end']:.1f}s")
        self.check(s, "quick answer fast (< 30 s to turn end)", m["end"] is not None and m["end"] < 30, f"{m['end']:.1f}s")
        zero = self.obs.wait("background back to 0",
                             lambda: next((e for e in self.obs.of("background", qend["seq"] - 1) if e["count"] == 0), None),
                             self.args.timeout)
        woke = self.obs.wait("a woke turn after the helper",
                             lambda: next((e for e in self.obs.of("turn_end", zero["seq"] - 3) if e.get("woke")), None),
                             90)
        start = max(e["seq"] for e in self.obs.of("turn_end") if e["seq"] < woke["seq"])  # the turn before it
        wtext = self.text_between(start, woke["seq"])
        first = next((e for e in self.obs.of("assistant", start)), None)
        spoken = self.spoken_after(first["t"] - 1, 30) if first else None
        self.timings.append((s, "woke result", {"spoken": spoken and spoken - zero["t"], "end": woke["t"] - zero["t"]}))
        self.check(s, "woke turn reports the helper's result", "banana" in wtext.lower(), repr(wtext[:100]))
        self.check(s, "woke reply said out loud", spoken is not None)

    def s_interrupt(self):
        """Cut Claude's voice short with a tap and say something new (talking over it never interrupts, by design)."""
        s = "interrupt"
        self.new_session(s)
        self.speak_mode()
        u = self.say_and_wait_heard("Tell me a long story about a cat and a dog, and say all of it out loud.")
        if not wait_node(r"^Speaking$", timeout=120):
            raise Fail("never heard Claude speaking")
        t_speak = time.time()
        self.dev.say(self.voice, "Stop. What is two plus two?")
        since = self.obs.last_seq()
        tap_node(r"^Cut in$", timeout=5)
        t_cut = time.time()
        left = wait_node(r"^Speaking$", timeout=10, gone=True)
        aband = [x for x, k in self.dev.focus() if k == "abandon" and x >= t_speak - 0.5]
        self.check(s, "tap cuts Claude's voice", bool(left) and bool(aband),
                   f"speech stopped {aband[0] - t_cut:+.1f}s after the tap" if aband else "no abandon")
        q = self.user_event(lambda e: e.get("voice"), 60, since)
        qend = self.turn_end_after(q["seq"], 90)
        ans = self.text_between(q["seq"], qend["seq"])
        self.timing(s, "after cut-in", q["_seen"], q["seq"])
        self.check(s, "the new message was sent and answered", bool(re.search(r"\b4\b|four", ans, re.I)),
                   f"heard {q['text']!r}, answer {ans[:60]!r}")
        self.skip(s, "talk over Claude while it speaks (barge-in)",
                  "by design: the mic is off while Claude speaks (it heard its own voice); only the mic, a tap or "
                  "play/pause interrupts")

    def s_reaction(self):
        """👍 on a yes/no question is handed to Claude as the answer, and Claude acts on it."""
        s = "reaction"
        self.new_session(s)
        sent = self.type_and_send("Ask me a yes or no question: should you create a file named approved.txt "
                                  "containing ok? Do not create it until I answer.")
        u = self.user_event(lambda e: not e.get("voice"), 30)
        end = self.turn_end_after(u["seq"], 90)
        self.timing(s, "question", sent, u["seq"], spoken=False)
        self.check(s, "approved.txt not made before the answer", not (SCRATCH / "approved.txt").exists())
        last = self.obs.of("assistant", u["seq"])[-1]
        words = [w for w in re.findall(r"[A-Za-z]{4,}", last["text"]) if w.lower() not in ("approved",)]
        target = None
        for w in reversed(words):
            target = wait_node(re.escape(w), timeout=3)
            if target:
                break
        if not target:
            raise Fail("Claude's question isn't on screen")
        long_press(target)
        tap_node(r"^👍$", timeout=10)
        t = time.time()
        r = self.obs.wait("the reaction", lambda: next(iter(self.obs.of("reaction", end["seq"])), None), 20)
        self.check(s, "👍 handed to Claude as an answer", r.get("answer") is True and r.get("target") == last["seq"],
                   f"reaction={ {k: r.get(k) for k in ('target', 'emoji', 'answer')} }")
        ru = self.obs.wait("the reaction turn", lambda: next((e for e in self.obs.of("user", r["seq"]) if e.get("reaction")),
                                                             None), 20)
        self.check(s, "'👍 reacted' line in the app", wait_node(r"reacted$", timeout=15) is not None)
        self.obs.wait("approved.txt", lambda: (SCRATCH / "approved.txt").exists(), 120)
        self.turn_end_after(ru["seq"], 120)
        self.timing(s, "after 👍", t, ru["seq"], spoken=False)
        self.check(s, "Claude acted on the yes (approved.txt)", "ok" in (SCRATCH / "approved.txt").read_text().lower())

    def s_permission(self):
        """A helper's tool permission prompt shows in the app; Allow once; the command ran."""
        s = "permission"
        self.new_session(s)
        self.auto_allow = False
        proof = SCRATCH / f"bg-proof-{TOKEN}.txt"
        sent = self.type_and_send(f"Start a background agent that uses the Bash tool to run exactly: touch "
                                  f"{proof.name} . Do not run it yourself. Tell me you started it and end your turn.")
        u = self.user_event(lambda e: True, 30)
        p = self.obs.wait("a permission question", lambda: next(iter(self.obs.of("permission", u["seq"])), None),
                          self.args.timeout)
        print(f"   permission: {p.get('tool')} {p.get('summary')!r}", flush=True)
        card = wait_node(r"^PERMISSION NEEDED$", timeout=30)
        self.check(s, "permission card in the app", card is not None, p.get("summary", ""))
        tap_node(r"^Allow once$", timeout=10)
        t = time.time()
        a = self.obs.wait("the answer", lambda: next(iter(self.obs.of("permission_answer", p["seq"], id=p["id"])), None),
                          20)
        self.check(s, "answer reached the PC as allow", a.get("allow") is True, f"{time.time() - t:.1f}s")
        self.check(s, "card shows 'Allowed once'", wait_node(r"^Allowed once$", timeout=15) is not None)
        self.obs.wait("the command's file", proof.exists, 90)
        self.check(s, "allowed command ran", proof.exists(), proof.name)
        w = self.obs.wait("woke turn", lambda: next((e for e in self.obs.of("turn_end", a["seq"]) if e.get("woke")), None),
                          120)
        self.timings.append((s, "allow -> woke end", {"end": w["_seen"] - t}))
        self.check(s, "Claude reported after the helper (woke turn)", True)

    def s_resilience(self):
        """The PC agent restarting, the chat's runner dying mid-turn, the phone losing its network."""
        s = "resilience"
        self.new_session(s)

        def one_reply(word, start_seq, timeout=150):
            """Exactly one user message with `word` reached the PC, and Claude's reply to it is on screen."""
            us = self.obs.wait(f"{word} delivered", lambda: [e for e in self.obs.of("user", start_seq)
                                                             if word.lower() in e["text"].lower()], timeout)
            end = self.turn_end_after(us[0]["seq"], timeout)
            time.sleep(2)
            us = [e for e in self.obs.of("user", start_seq) if word.lower() in e["text"].lower()]
            on_screen = wait_node(rf"^{word}\.?$", timeout=30)
            bubbles = [n for n in ui.nodes() if n["text"] and re.search(rf"only the word {word}", n["text"])]
            return us, end, on_screen, bubbles

        # (a) The agent restarts while the user sends.
        self.agent.stop()
        t0 = time.time()
        base = self.obs.last_seq()
        sent = self.type_and_send("Reply with only the word MANGO")
        offline = wait_node(r"Reconnecting|Sending…|Not sent", timeout=20)
        time.sleep(max(0, 8 - (time.time() - t0)))
        self.agent.start()
        us, end, shown, bubbles = one_reply("MANGO", base)
        self.timing(s, "agent restart: send->reply", sent, us[0]["seq"], spoken=False)
        self.check(s, "agent down: app shows it's waiting", offline is not None, offline and offline["text"][:60])
        self.check(s, "agent restart: delivered once, answered, on screen",
                   len(us) == 1 and shown is not None and len(bubbles) == 1,
                   f"user events={len(us)} bubbles={len(bubbles)} reply={'yes' if shown else 'no'}")

        # (b) The chat's runner process dies mid-turn.
        base = self.obs.last_seq()
        sent = self.type_and_send("Count from one to forty in words, one number per line.")
        u = self.user_event(lambda e: "forty" in e["text"], 30, base)
        self.obs.wait("Claude to start writing", lambda: self.obs.first_partial_after(sent) or self.obs.of(
            "assistant", u["seq"]), 90)
        d = server.chat.chat_dir(self.obs.chat)
        pids = subprocess.run(["pgrep", "-f", f"chat_runner.py {d}"], capture_output=True, text=True).stdout.split()
        self.check(s, "runner found to kill", bool(pids), str(pids))
        for pid in pids:
            os.kill(int(pid), signal.SIGKILL)
        t_kill = time.time()
        print(f"   killed runner {pids} mid-turn", flush=True)
        time.sleep(5)
        ended = self.obs.of("turn_end", u["seq"])
        stuck = wait_node(r"Claude is working…|Claude is writing…", timeout=2)
        self.results.append((s, "after the runner died: turn ended / app idle", "INFO",
                             f"turn_end events={len(ended)} app working-indicator={'yes' if stuck else 'no'}"))
        print(f"INFO [{s}] runner killed: turn_end events={len(ended)}, app still shows working: {bool(stuck)}",
              flush=True)
        base = self.obs.last_seq()
        sent = self.type_and_send("Reply with only the word KIWI")
        us, end, shown, bubbles = one_reply("KIWI", base)
        self.timing(s, "runner killed: next send->reply", sent, us[0]["seq"], spoken=False)
        working = wait_node(r"Claude is working…|^Stop Claude$", timeout=3)
        self.results.append((s, "app idle again after the runner died", "XPASS" if not working else "XFAIL",
                             "BUG: the killed turn never gets a turn_end, so the app keeps showing it working"))
        print(f"{'XPASS' if not working else 'XFAIL'} [{s}] app idle again after the runner died", flush=True)
        self.check(s, "runner killed: next message delivered once and answered",
                   len(us) == 1 and shown is not None and len(bubbles) == 1,
                   f"user events={len(us)} bubbles={len(bubbles)} reply={'yes' if shown else 'no'} "
                   f"{time.time() - t_kill:.0f}s after the kill")

        # (c) The phone loses its network and gets it back.
        base = self.obs.last_seq()
        self.dev.network(False)
        time.sleep(3)
        sent = self.type_and_send("Reply with only the word PAPAYA")
        offline = wait_node(r"Reconnecting|Sending…|Not sent", timeout=30)
        time.sleep(10)
        early = [e for e in self.obs.of("user", base) if "papaya" in e["text"].lower()]
        self.dev.network(True)
        t_on = time.time()
        retry = wait_node(r"^Retry$", timeout=3)
        if retry:
            ui.tap(retry)
        us, end, shown, bubbles = one_reply("PAPAYA", base, timeout=180)
        m = self.timing(s, "network back: send->reply", sent, us[0]["seq"], spoken=False)
        self.check(s, "network off: app shows it's waiting, nothing delivered", offline is not None and not early,
                   f"{offline and offline['text'][:50]!r} delivered-while-off={len(early)}")
        self.check(s, "network back: delivered once, answered, on screen",
                   len(us) == 1 and shown is not None and len(bubbles) == 1,
                   f"user events={len(us)} bubbles={len(bubbles)} {us[0]['_seen'] - t_on:.1f}s after network on"
                   f"{' (needed Retry tap)' if retry else ''}")
        gaps, dups = self.obs.check_order()
        self.check(s, "seq order: no gaps, no duplicate message ids", not gaps and not dups, f"gaps={gaps} dups={dups}")

    def s_markdown(self):
        """Markdown renders (no raw ** or list markers); message times if this build shows them."""
        s = "markdown"
        self.new_session(s)
        sent = self.type_and_send("Reply with a Markdown bullet list of three fruits, with the word Apple in bold. "
                                  "Nothing else.")
        u = self.user_event(lambda e: True, 30)
        self.turn_end_after(u["seq"], 90)
        self.timing(s, "markdown reply", sent, u["seq"], spoken=False)
        raw = self.text_between(u["seq"])
        texts, _ = screen()
        apple = [t for t in texts if "Apple" in t]
        self.check(s, "Claude sent Markdown", "**Apple**" in raw or "__Apple__" in raw, repr(raw[:80]))
        self.check(s, "rendered: Apple shown without ** markers", bool(apple) and not any("**" in t for t in texts),
                   repr(apple[:2]))
        self.check(s, "rendered: list items without '- ' markers",
                   not any(re.match(r"^\s*[-*] ", t) for t in texts), "")
        times = [t for t in texts if re.fullmatch(r"\d{1,2}:\d{2}( ?[AP]M)?", t)]
        if times:
            self.check(s, "message times shown", True, repr(times[:3]))
        else:
            self.skip(s, "message times", "not in this build (chat timestamps are on branch chat-timestamps)")

    # ------------------------------------------------------------------------------------------- main

    def run(self):
        order = ["project", "background", "interrupt", "reaction", "permission", "resilience", "markdown"]
        want = [x for x in order if x in self.args.only.split(",")] if self.args.only else order
        self.setup_agent()
        t_all = time.time()
        try:
            self.setup_app()
        except Exception as e:  # noqa: BLE001
            self.results.append(("setup", "pair and open chat", "FAIL", str(e)))
            print(f"FAIL [setup] {e}", flush=True)
            self.failure_artifacts("setup")
            return
        for name in want:
            t = time.time()
            # Every scenario starts with a voice-ready, connected phone.
            self.dev.network(True)
            if self.agent.srv is None:
                self.agent.start()
            try:
                getattr(self, f"s_{name}")()
                self.results.append((name, "scenario", "PASS", f"{time.time() - t:.0f}s"))
            except (Fail, Exception) as e:  # noqa: BLE001
                if not isinstance(e, Fail):
                    traceback.print_exc()
                self.results.append((name, "scenario", "FAIL", f"{time.time() - t:.0f}s: {str(e)[:160]}"))
                if not isinstance(e, CheckFail):
                    print(f"FAIL [{name}] {e}", flush=True)
                try:
                    self.failure_artifacts(name)
                except Exception:  # noqa: BLE001
                    traceback.print_exc()
                # Leave speak mode so the next scenario starts from the chat.
                if wait_node(r"Type instead", timeout=1):
                    tap_node(r"Type instead")
            if self.allowed:
                self.results.append((name, "permissions allowed in the app as the user", "INFO",
                                     f"{len(self.allowed)}: " + "; ".join(a[:50] for a in self.allowed[:3])))
            print(f"== scenario {name} done in {time.time() - t:.0f}s", flush=True)
        self.total = time.time() - t_all

    def summary(self):
        print("\n== timings (seconds from send / recognized message)")
        print(f"{'scenario':<11} {'turn':<30} {'partial':>8} {'block':>8} {'spoken':>8} {'end':>8}")
        f = lambda v: f"{v:8.1f}" if isinstance(v, (int, float)) else f"{'-':>8}"
        for scen, turn, m in self.timings:
            print(f"{scen:<11} {turn:<30} {f(m.get('partial'))} {f(m.get('block'))} {f(m.get('spoken'))} {f(m.get('end'))}")
        print("\n== scenarios")
        for scen, name, status, detail in self.results:
            if name == "scenario" or status in ("SKIP", "INFO", "XFAIL", "XPASS"):
                print(f"{status:<5} {scen:<11} {name if name != 'scenario' else ''} {detail}")
        failed = [r for r in self.results if r[2] == "FAIL"]
        print(f"SCENARIOS {'PASS' if not failed else 'FAIL'} ({len(failed)} failed) in {getattr(self, 'total', 0):.0f}s")
        return not failed

    def close(self):
        if self.obs:
            self.obs.close()
        try:
            self.dev.network(True)
            self.dev.mic_off()
        except Exception:  # noqa: BLE001
            pass
        if self.voice:
            self.voice.close()
        if getattr(self, "agent", None):
            self.agent.stop()
        server.chat.stop_folder_runners(FOLDER)
        if os.environ.get("E2E_KEEP"):
            print(f"kept {helpers.TMP}")
        else:
            shutil.rmtree(helpers.TMP, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=os.environ.get("E2E_MODEL", "haiku"))
    ap.add_argument("--only", default="")
    ap.add_argument("--timeout", type=int, default=240, help="per wait for Claude's work, seconds")
    args = ap.parse_args()
    if not ui.REAL_CLAUDE:
        print("SKIPPED scenarios: no claude on PATH")
        return 0
    if not (os.access("/dev/kvm", os.R_OK | os.W_OK) or ui.adb("get-state", check=False).strip() == "device"):
        print("BLOCKED device scenarios: no KVM access (log in at the PC or add user to kvm group)")
        shutil.rmtree(helpers.TMP, ignore_errors=True)
        return 3
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    run = Run(args)
    try:
        run.run()
    finally:
        ok = run.summary()
        run.close()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
