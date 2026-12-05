#!/usr/bin/env python3
"""Layer agent-scenarios: the human-style scenarios without a device. This checkout's agent and the real `claude`
(--model haiku), driven over the signed v1 API exactly as the app's client does (send with a client id, long-poll
events with the partial reply, react, answer permissions, interrupt), with the voice done on the host:

  what the user says  -> espeak-ng (mbrola) WAV -> Vosk recognizer -> the recognized words, sent with voice: true
  Claude's <spoken>   -> espeak-ng WAV -> Vosk again: the part the phone would say is there and is speakable

(android/tools/fake-voice/speech.py). Recognition is imperfect on purpose, like a person in a car: the checks look
at what happened (a commit in the scratch repo, a file a helper made, the answer's number), not at exact words.
The device version of these, through the real app UI and the phone's recognizer and TTS, is scenarios.py.

Agent state lives in linux-agent/tests/helpers.py's throwaway HOME under $E2E_TMP (default /tmp/e2e-local/tmp);
the only project is a scratch git repo there (no remote, local commit identity). Claude gets the real HOME only
through the CLAUDE_BIN wrapper (its login; `--model` only there).

Scenarios: project, background, interrupt, reaction, permission, resilience.
Usage: agent_scenarios.py [--model haiku] [--only project,...] [--timeout 240]
Prints PASS/FAIL/SKIP/INFO lines, a timing table and SCENARIOS PASS|FAIL; failing scenarios' events go to
$E2E_OUT/agent-scenarios/.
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
from pathlib import Path

REAL_HOME = os.path.expanduser("~")
REAL_CLAUDE = shutil.which("claude")
REPO = Path(os.environ.get("E2E_REPO") or Path(__file__).resolve().parents[3])
sys.path.insert(0, str(REPO / "linux-agent" / "tests"))
# Our own temp root, so cleanup.sh can tell this harness's agents and Claude processes from anyone else's tests.
os.environ["TMPDIR"] = os.environ.get("E2E_TMP", "/tmp/e2e-local/tmp")
os.makedirs(os.environ["TMPDIR"], exist_ok=True)

import helpers  # noqa: E402

server = helpers.server
OUT = Path(os.environ.get("E2E_OUT", "/tmp/e2e-local")) / "agent-scenarios"
FOLDER = "e2e-scratch"
SCRATCH = helpers.ROOT / FOLDER
FV_MODEL = os.environ.get("FAKE_VOICE_MODEL") or os.path.join(REAL_HOME, ".cache/fake-voice/vosk-model-small-en-us-0.15")
TOKEN = secrets.token_hex(2)
DEVICE = "e2e-phone"


class Fail(Exception):
    pass


class CheckFail(Fail):
    """A check that failed (its FAIL line is printed already)."""


def git(*a):
    return subprocess.run(["git", "-C", str(SCRATCH), *a], capture_output=True, text=True, check=True).stdout


def setup_scratch(model):
    for d in ("myproject", "other"):
        shutil.rmtree(helpers.ROOT / d, ignore_errors=True)
    SCRATCH.mkdir(parents=True, exist_ok=True)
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
    extra = {"CLAUDE_BIN": str(wrapper), "E2E_REAL_HOME": REAL_HOME, "E2E_REAL_CLAUDE": REAL_CLAUDE or "claude",
             "E2E_MODEL": model or ""}
    os.environ.update(extra)
    server.ENV.update(extra)  # server.py copied the environment for its runners at import


class Agent(helpers.Running):
    """The agent in this process; restart() stops serving and serves again on the same port (state on disk)."""

    def stop(self):
        self.srv.shutdown()
        self.srv.server_close()

    def start(self):
        self.srv = server.Agent(("127.0.0.1", self.port), {helpers.OWNER}, self.store, self.codes)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()


class Voice:
    """The host's fake voice (speech.py serve): say = espeak-ng to WAV, hear = Vosk."""

    def __init__(self):
        if not Path(FV_MODEL).is_dir():
            raise Fail(f"no fake voice model at {FV_MODEL} (android/tools/fake-voice/setup.sh)")
        self.p = subprocess.Popen([sys.executable, str(REPO / "android/tools/fake-voice/speech.py"), "serve"],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                  env={**os.environ, "FAKE_VOICE_MODEL": FV_MODEL})
        self.n = 0

    def _ask(self, req):
        self.p.stdin.write(json.dumps(req) + "\n")
        self.p.stdin.flush()
        r = json.loads(self.p.stdout.readline())
        if not r.get("ok"):
            raise Fail(f"fake voice: {r.get('error')}")
        return r

    def roundtrip(self, text):
        """What a recognizer hears when `text` is said: the words a phone would send."""
        self.n += 1
        wav = str(helpers.TMP / f"voice-{self.n}.wav")
        self._ask({"say": text, "wav": wav})
        return self._ask({"hear": wav})["text"]

    def close(self):
        self.p.stdin.close()
        self.p.wait(timeout=10)


class Chat:
    """One in-app chat, as the app's client sees it: events and the partial reply, each with the time seen."""

    def __init__(self, agent, secret, title):
        self.agent, self.secret = agent, secret
        st, body = self.call("POST", "/api/v1/chat/start", {"folder": FOLDER, "new": True})
        if st != 200:
            raise Fail(f"chat/start {st} {body}")
        self.id = body["chat"]["id"]
        self.events, self.partials, self.errors = [], [], []
        self.after = self.pn = self.pl = 0
        self.t0 = time.time()
        self.lock = threading.Lock()
        self.running = True
        # Like the person holding the phone: a permission question gets "Allow once" (each one is logged and
        # counted), except where a scenario answers it itself.
        self.auto_allow = True
        self.allowed = []
        threading.Thread(target=self._loop, daemon=True).start()
        print(f"   [{title}] chat {self.id}", flush=True)

    def call(self, method, path, body=None):
        return self.agent.signed(method, path, body, device=DEVICE, secret=self.secret)

    def _loop(self):
        while self.running:
            try:
                st, body = self.call("GET", f"/api/v1/chat/events?chat={self.id}&after={self.after}&wait=2"
                                            f"&pn={self.pn}&pl={self.pl}")
            except Exception as e:  # noqa: BLE001 - the agent may be down on purpose (resilience)
                self.errors.append((time.time(), repr(e)[:80]))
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
                    shown = {k: v for k, v in e.items() if k not in ("seq", "t", "_seen", "type")}
                    if "text" in shown:
                        shown["text"] = shown["text"][:140]
                    print(f"     +{now - self.t0:6.1f}s #{e['seq']} {e['type']} {json.dumps(shown, ensure_ascii=False)}",
                          flush=True)
                self.after = body["last"]
                asks = [e for e in body["events"] if e["type"] == "permission"] if self.auto_allow else []
                p = body.get("partial") or {}
                if p.get("text") and (p.get("n"), len(p["text"])) != (self.pn, self.pl):
                    self.partials.append((now, p.get("n"), p["text"]))
                    self.pn, self.pl = p.get("n", 0), len(p["text"])
            for e in asks:
                self.allowed.append(e.get("summary", ""))
                st, _ = self.call("POST", "/api/v1/chat/permission", {"chat": self.id, "id": e["id"], "allow": True})
                print(f"     +{time.time() - self.t0:6.1f}s ALLOW (as the user) {e.get('summary', '')[:90]!r} -> {st}",
                      flush=True)

    def send(self, text, voice=False, cid=None):
        cid = cid or uuid.uuid4().hex
        st, body = self.call("POST", "/api/v1/chat/send", {"chat": self.id, "id": cid, "text": text, "voice": voice})
        if st != 200:
            raise Fail(f"chat/send {st} {body}")
        print(f"     +{time.time() - self.t0:6.1f}s SEND{' (voice)' if voice else ''} {text[:100]!r}", flush=True)
        return time.time(), body, cid

    def of(self, kind, since=0, **match):
        with self.lock:
            return [e for e in self.events if e["type"] == kind and e["seq"] > since
                    and all(e.get(k) == v for k, v in match.items())]

    def last_seq(self):
        with self.lock:
            return self.events[-1]["seq"] if self.events else 0

    def wait(self, what, pred, timeout):
        until = time.time() + timeout
        while time.time() < until:
            r = pred()
            if r:
                return r
            time.sleep(0.3)
        raise Fail(f"timed out after {timeout}s waiting for {what}")

    def user_after(self, since, timeout=30, pred=lambda e: True):
        return self.wait("the message on the PC", lambda: next((e for e in self.of("user", since) if pred(e)), None),
                         timeout)

    def turn_end(self, since, timeout, woke=None):
        return self.wait("Claude's turn to end", lambda: next(
            (e for e in self.of("turn_end", since) if woke is None or bool(e.get("woke")) == woke), None), timeout)

    def text(self, a, b=None):
        return " ".join(e["text"] for e in self.of("assistant", a) if b is None or e["seq"] < b)

    def timing(self, sent, user_seq):
        """send -> first partial, first block, spoken part complete, turn end (seconds)."""
        with self.lock:
            partial = next((t for t, _, _ in self.partials if t >= sent), None)
            spoken_p = next((t for t, _, txt in self.partials if t >= sent and "</spoken>" in txt), None)
        block = next(iter(self.of("assistant", user_seq)), None)
        spoken_b = next((e for e in self.of("assistant", user_seq) if "</spoken>" in e["text"]), None)
        spoken = min([x for x in (spoken_p, spoken_b and spoken_b["_seen"]) if x] or [0]) or None
        end = next(iter(self.of("turn_end", user_seq)), None)
        return {"partial": partial and partial - sent, "block": block and block["_seen"] - sent,
                "spoken": spoken and spoken - sent, "end": end and end["_seen"] - sent}

    def order(self):
        with self.lock:
            seqs = [e["seq"] for e in self.events]
            ids = [e["id"] for e in self.events if e["type"] == "user" and e.get("id")]
        return [(a, b) for a, b in zip(seqs, seqs[1:]) if b != a + 1], sorted({i for i in ids if ids.count(i) > 1})

    def close(self):
        self.running = False
        self.call("POST", "/api/v1/chat/stop", {"chat": self.id})


def spoken_part(text):
    m = re.search(r"<spoken>(.*?)</spoken>", text, re.S)
    return m and m.group(1).strip()


class Run:
    def __init__(self, args):
        self.args = args
        self.results, self.timings = [], []
        self.chat = None

    def check(self, s, name, ok, detail=""):
        self.results.append((s, name, "PASS" if ok else "FAIL", detail))
        print(f"{'PASS' if ok else 'FAIL'} [{s}] {name} {detail}".rstrip(), flush=True)
        if not ok:
            raise CheckFail(f"{name} {detail}")

    def xfail(self, s, name, ok, bug):
        """A check for a known product bug: XFAIL while it's there, XPASS once fixed (then make it a check)."""
        self.results.append((s, name, "XPASS" if ok else "XFAIL", bug))
        print(f"{'XPASS' if ok else 'XFAIL'} [{s}] {name}: {bug}", flush=True)

    def info(self, s, name, detail):
        self.results.append((s, name, "INFO", detail))
        print(f"INFO [{s}] {name}: {detail}", flush=True)

    def new_chat(self, s):
        if self.chat:
            self.chat.close()
        self.chat = Chat(self.agent, self.secret, s)
        return self.chat

    def say(self, c, text):
        heard = self.voice.roundtrip(text)
        print(f"   said {text!r} -> heard {heard!r}", flush=True)
        since = c.last_seq()
        sent, _, _ = c.send(heard or text, voice=True)
        return sent, c.user_after(since)

    def spoken_check(self, s, c, since, until=None):
        """The reply opens with a <spoken> part, and saying it gives words a listener would hear."""
        sp = next((spoken_part(e["text"]) for e in c.of("assistant", since)
                   if (until is None or e["seq"] < until) and spoken_part(e["text"])), None)
        heard = self.voice.roundtrip(sp) if sp else ""
        self.check(s, "reply has a <spoken> part that can be said", bool(sp) and len(heard.split()) >= 2,
                   f"{(sp or '')[:70]!r} -> heard {heard[:50]!r}")

    # ------------------------------------------------------------------------------------------- scenarios

    def s_project(self):
        s = "project"
        c = self.new_chat(s)
        before = len(git("log", "--oneline").splitlines())
        sent, u = self.say(c, "Please write a file called hello dot text that says apple. Then commit it.")

        def committed():
            files = git("show", "--name-only", "--format=", "HEAD").splitlines()  # names may hold spaces
            return len(git("log", "--oneline").splitlines()) > before and [f for f in files if "hello" in f.lower()]
        files = c.wait("a commit with the hello file", committed, self.args.timeout)
        end = c.turn_end(u["seq"], self.args.timeout)
        self.timings.append((s, "write + commit (voice)", c.timing(sent, u["seq"])))
        content = (SCRATCH / files[0]).read_text().strip().lower()
        self.check(s, "committed file holds 'apple'", "apple" in content, f"{files[0]}: {content[:40]!r}")
        self.check(s, "working tree clean after the commit", not git("status", "--porcelain"),
                   git("log", "--oneline", "-n", "2").replace("\n", " | "))
        self.check(s, "turn ended ok", bool(end.get("ok")))
        self.spoken_check(s, c, u["seq"], end["seq"] + 1)

    def s_background(self):
        s = "background"
        c = self.new_chat(s)
        sent, u = self.say(c, "Start a helper in the background. It should wait twenty seconds and then say the "
                              "word banana.")
        c.turn_end(u["seq"], 120)
        self.timings.append((s, "start helper (voice)", c.timing(sent, u["seq"])))
        bg = c.wait("background count up", lambda: [e for e in c.of("background") if e["count"] >= 1], 60)
        self.check(s, "helper running (background >= 1)", True, f"tasks={bg[0].get('tasks')}")
        sent, q = self.say(c, "Quick question. How much is six times seven?")
        qend = c.turn_end(q["seq"], 60, woke=False)
        m = c.timing(sent, q["seq"])
        self.timings.append((s, "quick question (voice)", m))
        ans = c.text(q["seq"], qend["seq"])
        running = [e for e in c.of("background") if e["seq"] < qend["seq"]]
        self.check(s, "quick question answered while the helper runs",
                   bool(re.search(r"\b42\b|forty[- ]two", ans, re.I)) and running[-1]["count"] >= 1,
                   f"{ans[:70]!r}")
        self.check(s, "quick answer fast (< 30 s to turn end)", m["end"] < 30, f"{m['end']:.1f}s")
        zero = c.wait("background back to 0",
                      lambda: next((e for e in c.of("background", q["seq"]) if e["count"] == 0), None),
                      self.args.timeout)
        woke = c.wait("a woke turn", lambda: next((e for e in c.of("turn_end", zero["seq"] - 3) if e.get("woke")),
                                                  None), 120)
        self.timings.append((s, "helper done -> woke turn end", {"end": woke["_seen"] - zero["_seen"]}))
        start = max(e["seq"] for e in c.of("turn_end") if e["seq"] < woke["seq"])  # the turn before the woke one
        wtext = c.text(start, woke["seq"])
        self.check(s, "woke turn reports the helper's result (banana)", "banana" in wtext.lower(), repr(wtext[:90]))
        self.spoken_check(s, c, start, woke["seq"])

    def s_interrupt(self):
        s = "interrupt"
        c = self.new_chat(s)
        # Typed: a command a recognizer can't take. It keeps the turn busy for a minute, so the stop lands mid-turn.
        sent, _, _ = c.send("Run this exact shell command in the foreground and wait for it: "
                            "python3 -c 'import time; time.sleep(60)' . Then tell me it finished.", voice=True)
        u = c.user_after(0)
        c.wait("Claude's command to start", lambda: c.of("tool", u["seq"]), 90)
        time.sleep(2)
        # Said while Claude is still working: queued behind the turn (the phone's mic is closed then, but a typed
        # message or a second phone does this).
        c.send("What is two plus two? Answer with just the number.")
        t = time.time()
        st, body = c.call("POST", "/api/v1/chat/interrupt", {"chat": c.id})
        self.check(s, "interrupt accepted", st == 200, str(body)[:80])
        end = c.turn_end(u["seq"], 30)
        self.timings.append((s, "interrupt -> turn end", {"end": end["_seen"] - t}))
        self.check(s, "turn stopped promptly (interrupted)", bool(end.get("interrupted")) and end["_seen"] - t < 15,
                   f"{end['_seen'] - t:.1f}s {dict((k, end.get(k)) for k in ('ok', 'interrupted'))}")
        sent, q = self.say(c, "What is two plus two?")
        qend = c.turn_end(q["seq"], 90)
        self.timings.append((s, "after interrupt (voice)", c.timing(sent, q["seq"])))
        ans = c.text(q["seq"], qend["seq"])
        self.check(s, "next message answered after the interrupt", bool(re.search(r"\b4\b|four", ans, re.I)),
                   f"heard {q['text']!r} -> {ans[:60]!r}")
        self.xfail(s, "the answered turn after the interrupt ends ok (not 'Stopped.')",
                   bool(qend.get("ok")) and not qend.get("interrupted"),
                   f"BUG: a message queued when the interrupt lands keeps the runner's interrupted flag set (pending "
                   f"> 0), so the next answered turn ends {dict((k, qend.get(k)) for k in ('ok', 'interrupted'))}")
        since = c.last_seq()
        t2, _, _ = c.send("Reply with only the word PEAR")
        p2 = c.user_after(since)
        e2 = c.turn_end(p2["seq"], 90)
        self.timings.append((s, "a turn later", c.timing(t2, p2["seq"])))
        self.info(s, "the turn after that", f"{c.text(p2['seq'], e2['seq'])[:30]!r} "
                  f"{dict((k, e2.get(k)) for k in ('ok', 'interrupted'))}")
        users = len(c.of("user"))
        ends = len([e for e in c.of("turn_end") if not e.get("woke")])
        self.xfail(s, "app idle after the interrupt (every user event has a turn_end)", users == ends,
                   f"BUG: the message queued at the interrupt gets no turn_end of its own, so the app's "
                   f"'Claude is working…' never clears (user events={users}, turn_ends={ends})")

    def s_reaction(self):
        s = "reaction"
        c = self.new_chat(s)
        sent, _, _ = c.send("Ask me a yes or no question: should you create a file named approved.txt containing "
                            "ok? Do not create it until I answer.")
        u = c.user_after(0)
        end = c.turn_end(u["seq"], 90)
        self.timings.append((s, "yes/no question", c.timing(sent, u["seq"])))
        self.check(s, "nothing made before the answer", not (SCRATCH / "approved.txt").exists())
        last = c.of("assistant", u["seq"])[-1]
        t = time.time()
        st, body = c.call("POST", "/api/v1/chat/react", {"chat": c.id, "seq": last["seq"], "emoji": "👍"})
        self.check(s, "👍 accepted as an answer", st == 200 and body.get("answer") is True, str(body)[:80])
        r = c.wait("reaction event", lambda: next(iter(c.of("reaction", end["seq"])), None), 20)
        ru = c.wait("reaction turn", lambda: next((e for e in c.of("user", end["seq"]) if e.get("reaction")), None), 20)
        self.check(s, "reaction event + answer turn", r.get("answer") is True and ru.get("emoji") == "👍"
                   and ru.get("target") == last["seq"], "")
        c.wait("approved.txt", lambda: (SCRATCH / "approved.txt").exists(), 120)
        c.turn_end(ru["seq"], 120)
        self.timings.append((s, "after 👍", c.timing(t, ru["seq"])))
        self.check(s, "Claude acted on the yes", "ok" in (SCRATCH / "approved.txt").read_text().lower())

    def s_permission(self):
        s = "permission"
        c = self.new_chat(s)
        c.auto_allow = False
        proof = SCRATCH / f"bg-proof-{TOKEN}.txt"
        c.send(f"Start a background agent that uses the Bash tool to run exactly: touch {proof.name} . Do not run it "
               f"yourself. Tell me you started it and end your turn.")
        u = c.user_after(0)
        p = c.wait("a permission question", lambda: next(iter(c.of("permission", u["seq"])), None), self.args.timeout)
        self.check(s, "helper's permission question reached the phone", True, f"{p.get('tool')}: {p.get('summary')}")
        t = time.time()
        st, body = c.call("POST", "/api/v1/chat/permission", {"chat": c.id, "id": p["id"], "allow": True})
        self.check(s, "Allow once accepted", st == 200, str(body)[:60])
        a = c.wait("answer event", lambda: next(iter(c.of("permission_answer", p["seq"], id=p["id"])), None), 20)
        self.check(s, "answer logged as allow", a.get("allow") is True)
        c.wait("the command's effect", proof.exists, 90)
        w = c.wait("woke turn", lambda: next((e for e in c.of("turn_end", a["seq"]) if e.get("woke")), None), 120)
        self.timings.append((s, "allow -> woke turn end", {"end": w["_seen"] - t}))
        self.check(s, "allowed command ran, Claude reported", proof.exists(), proof.name)

    def s_resilience(self):
        s = "resilience"
        c = self.new_chat(s)

        # (a) A retry after a lost answer: the same client id twice is one message.
        t, body, cid = c.send("Reply with only the word MANGO")
        _, body2, _ = c.send("Reply with only the word MANGO", cid=cid)
        u = c.user_after(0)
        end = c.turn_end(u["seq"], 90)
        self.timings.append((s, "MANGO", c.timing(t, u["seq"])))
        mangos = [e for e in c.of("user") if "MANGO" in e["text"]]
        self.check(s, "resent message id is a no-op", body2.get("duplicate") is True and len(mangos) == 1,
                   f"duplicate={body2.get('duplicate')} user events={len(mangos)}")

        # (b) The agent restarts mid-turn: the runner keeps going, nothing is lost when the app polls again.
        since = c.last_seq()
        t, _, _ = c.send("Run this exact shell command in the foreground and wait for it: "
                         "python3 -c 'import time; time.sleep(15)' . Then reply with only the word DONE.")
        u = c.user_after(since)
        c.wait("Claude's command to start", lambda: c.of("tool", u["seq"]), 90)
        busy_at_stop = not c.of("turn_end", u["seq"])
        self.agent.stop()
        down = time.time()
        time.sleep(6)
        self.agent.start()
        print(f"   agent was down {time.time() - down:.1f}s mid-turn", flush=True)
        end = c.turn_end(u["seq"], 120)
        self.timings.append((s, "count (agent restarted mid-turn)", c.timing(t, u["seq"])))
        txt = c.text(u["seq"], end["seq"])
        self.check(s, "turn finished across the agent restart", busy_at_stop and bool(end.get("ok"))
                   and "DONE" in txt.upper(), f"mid-turn={busy_at_stop} poll errors while down={len(c.errors)}")

        # (c) The chat's runner process dies mid-turn.
        since = c.last_seq()
        t, _, _ = c.send("Count from one to forty in words, one number per line.")
        u = c.user_after(since)
        c.wait("Claude to start", lambda: [p for p in c.partials if p[0] >= t] or c.of("assistant", u["seq"]), 90)
        d = server.chat.chat_dir(c.id)
        pids = subprocess.run(["pgrep", "-f", f"chat_runner.py {d}"], capture_output=True, text=True).stdout.split()
        self.check(s, "runner process found", bool(pids), str(pids))
        for p in pids:
            os.kill(int(p), signal.SIGKILL)
        killed = time.time()
        time.sleep(8)
        ends = c.of("turn_end", u["seq"])
        st, body = c.call("GET", f"/api/v1/chats?folder={FOLDER}")
        me = next((x for x in body.get("chats", []) if x["id"] == c.id), {}) if st == 200 else {}
        self.info(s, "8 s after the runner was killed mid-turn",
                  f"turn_end events={len(ends)}; chat running={me.get('running')} busy={me.get('busy')}")
        since = c.last_seq()
        t, _, _ = c.send("Reply with only the word KIWI")
        u = c.user_after(since, 60)
        end = c.turn_end(u["seq"], 120)
        self.timings.append((s, "KIWI after runner kill", c.timing(t, u["seq"])))
        self.check(s, "next message answered after the runner died", "KIWI" in c.text(u["seq"], end["seq"]).upper(),
                   f"{time.time() - killed:.0f}s after the kill")
        # The app counts a turn as running from its user event to its turn_end (ChatTimeline: open > 0 = busy).
        users = len(c.of("user"))
        ends = len([e for e in c.of("turn_end") if not e.get("woke")])
        self.xfail(s, "app idle again after the runner died (every user event has a turn_end)", users == ends,
                   f"BUG: the killed turn never gets a turn_end, so the app shows 'Claude is working…' for good "
                   f"(user events={users}, turn_ends={ends})")

        # (d) The phone reconnects from an old position: the history replays identically, in order.
        st, body = c.call("GET", f"/api/v1/chat/events?chat={c.id}&after=0&wait=0")
        replay = [(e["seq"], e["type"]) for e in body["events"]]
        seen = [(e["seq"], e["type"]) for e in c.events][:len(replay)]
        gaps, dups = c.order()
        self.check(s, "replay from 0 equals what was streamed; no gaps, no duplicate ids",
                   replay == seen and not gaps and not dups, f"events={len(replay)} gaps={gaps} dups={dups}")

    # ------------------------------------------------------------------------------------------- main

    def run(self):
        order = ["project", "background", "interrupt", "reaction", "permission", "resilience"]
        want = [x for x in order if not self.args.only or x in self.args.only.split(",")]
        setup_scratch(self.args.model)
        self.agent = Agent()
        self.secret = secrets.token_hex(32)
        self.agent.store.add(DEVICE, self.secret)
        self.voice = Voice()
        print(f"agent on 127.0.0.1:{self.agent.port}, temp {helpers.TMP}, model {self.args.model or '(default)'}",
              flush=True)
        t_all = time.time()
        for name in want:
            t = time.time()
            print(f"== scenario {name}", flush=True)
            try:
                getattr(self, f"s_{name}")()
                self.results.append((name, "scenario", "PASS", f"{time.time() - t:.0f}s"))
            except Exception as e:  # noqa: BLE001
                if not isinstance(e, Fail):
                    traceback.print_exc()
                self.results.append((name, "scenario", "FAIL", f"{time.time() - t:.0f}s: {str(e)[:160]}"))
                if not isinstance(e, CheckFail):
                    print(f"FAIL [{name}] {e}", flush=True)
                if self.chat:
                    OUT.mkdir(parents=True, exist_ok=True)
                    f = OUT / f"{name}-{int(time.time())}-events.json"
                    f.write_text(json.dumps(self.chat.events, indent=1, ensure_ascii=False))
                    print(f"     events: {f}", flush=True)
            if self.chat and self.chat.allowed:
                self.info(name, "permissions allowed as the user", f"{len(self.chat.allowed)}: "
                          + "; ".join(a[:50] for a in self.chat.allowed[:3]))
            print(f"== scenario {name} done in {time.time() - t:.0f}s", flush=True)
        self.total = time.time() - t_all

    def summary(self):
        print("\n== timings (seconds from send)")
        print(f"{'scenario':<11} {'turn':<34} {'partial':>8} {'block':>8} {'spoken':>8} {'end':>8}")
        f = lambda v: f"{v:8.1f}" if isinstance(v, (int, float)) else f"{'-':>8}"
        for scen, turn, m in self.timings:
            print(f"{scen:<11} {turn:<34} {f(m.get('partial'))} {f(m.get('block'))} {f(m.get('spoken'))} "
                  f"{f(m.get('end'))}")
        print("\n== scenarios")
        for scen, name, status, detail in self.results:
            if name == "scenario" or status in ("SKIP", "INFO", "XFAIL", "XPASS"):
                print(f"{status:<5} {scen:<11} {'' if name == 'scenario' else name + ': '}{detail}")
        failed = [r for r in self.results if r[2] == "FAIL"]
        print(f"SCENARIOS {'PASS' if not failed else 'FAIL'} ({len(failed)} failed) in {getattr(self, 'total', 0):.0f}s",
              flush=True)
        return not failed

    def close(self):
        if self.chat:
            self.chat.running = False
        if getattr(self, "voice", None):
            self.voice.close()
        if getattr(self, "agent", None):
            self.agent.close()
        server.chat.stop_folder_runners(FOLDER)
        if os.environ.get("E2E_KEEP"):
            print(f"kept {helpers.TMP}")
        else:
            shutil.rmtree(helpers.TMP, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=os.environ.get("E2E_MODEL") or "haiku")
    ap.add_argument("--only", default="")
    ap.add_argument("--timeout", type=int, default=240)
    args = ap.parse_args()
    if not REAL_CLAUDE:
        print("SKIPPED agent scenarios: no claude on PATH")
        return 0
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    run = Run(args)
    try:
        run.run()
    except Exception as e:  # noqa: BLE001 - setup: reported as a failure in the summary
        traceback.print_exc()
        run.results.append(("setup", "scenario", "FAIL", str(e)[:160]))
    finally:
        ok = run.summary()
        run.close()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
