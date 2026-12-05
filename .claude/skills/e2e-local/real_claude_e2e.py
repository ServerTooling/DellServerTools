#!/usr/bin/env python3
"""Layer 1: this checkout's linux-agent with the real `claude` CLI, driven over the signed v1 API.

Agent state (chats, devices, ~/.claude.json trust entry, the scratch folder) lives in a throwaway HOME under /tmp
(linux-agent/tests/helpers.py). Only the Claude process sees the real HOME, through a CLAUDE_BIN wrapper, so it
uses the real login; it writes its transcript to the real ~/.claude/projects/-tmp-claude-agent-test-…/ like any
claude run in /tmp. Nothing touches ~/repos or the real paired devices. The product has no model control: --model
only goes into the harness's wrapper.

Scenarios (each in its own new chat):
  background  typed message asking for a background helper; checks (a) immediate reply + turn_end,
              (b) background count up then 0, (c) a woke turn_end carrying the helper's result, (d) a second
              message answered while the helper runs. The helper's Bash (python3 -c; Claude Code refuses a long
              foreground `sleep`) is pre-allowed in the scratch folder's
              .claude/settings.json so no permission question gets in the way.
  permission  permission mode default, helper must run an un-allowed Bash command; records whether a
              `permission` event reaches the app side, answers Allow, and checks the command's effect.

Usage: real_claude_e2e.py [--model haiku] [--scenario background|permission|all] [--timeout 300]
Exit 0 when every check passed. Prints one line per event: +seconds type fields.
"""
import argparse
import json
import os
import secrets
import shutil
import signal
import sys
import time
import uuid
from pathlib import Path

REAL_HOME = os.path.expanduser("~")
REAL_CLAUDE = shutil.which("claude")
REPO = Path(os.environ.get("E2E_REPO") or Path(__file__).resolve().parents[3])
sys.path.insert(0, str(REPO / "linux-agent" / "tests"))
# Our own temp root, so cleanup.sh can tell this harness's agents and Claude processes from anyone else's tests.
os.environ["TMPDIR"] = os.environ.get("E2E_TMP", "/tmp/e2e-local/tmp")
os.makedirs(os.environ["TMPDIR"], exist_ok=True)

import helpers  # noqa: E402  (sets the throwaway HOME and env for the agent)

TOKEN = secrets.token_hex(3).upper()


def setup(model):
    if not REAL_CLAUDE:
        sys.exit("claude not on PATH")
    wrapper = helpers.TMP / "claude-wrapper.sh"
    # The runner strips CLAUDE*/ANTHROPIC* vars and resets PATH, so the wrapper carries its own settings in E2E_*.
    wrapper.write_text('#!/bin/sh\nunset XDG_CACHE_HOME XDG_CONFIG_HOME XDG_DATA_HOME\nexport HOME="$E2E_REAL_HOME"\n'
                       'if [ -n "$E2E_MODEL" ]; then exec "$E2E_REAL_CLAUDE" --model "$E2E_MODEL" "$@"; fi\n'
                       'exec "$E2E_REAL_CLAUDE" "$@"\n')
    wrapper.chmod(0o755)
    extra = {"CLAUDE_BIN": str(wrapper), "E2E_REAL_HOME": REAL_HOME, "E2E_REAL_CLAUDE": REAL_CLAUDE,
             "E2E_MODEL": model or ""}
    os.environ.update(extra)
    helpers.server.ENV.update(extra)  # server.py copied the environment for its runners at import
    folder = helpers.ROOT / "myproject"
    (folder / ".claude").mkdir(exist_ok=True)
    (folder / ".claude" / "settings.json").write_text(json.dumps(
        {"permissions": {"allow": ["Bash(python3 -c:*)"]}}))
    (helpers.HOME / ".claude.json").write_text(json.dumps(
        {"projects": {str(folder.resolve()): {"hasTrustDialogAccepted": True}}}))
    agent = helpers.Running()
    secret = secrets.token_hex(32)
    agent.store.add("e2e-device", secret)
    return agent, secret, folder


class Chat:
    def __init__(self, agent, secret, mode):
        self.agent, self.secret = agent, secret
        st, body = self.call("POST", "/api/v1/chat/start", {"folder": "myproject", "new": True})
        assert st == 200, (st, body)
        self.id = body["chat"]["id"]
        if mode != "default":
            st, body = self.call("POST", "/api/v1/chat/permission_mode", {"chat": self.id, "mode": mode})
            assert st == 200, (st, body)
        self.after = 0
        self.t0 = time.time()
        self.events = []

    def call(self, method, path, body=None):
        return self.agent.signed(method, path, body, device="e2e-device", secret=self.secret)

    def send(self, text):
        st, body = self.call("POST", "/api/v1/chat/send", {"chat": self.id, "id": uuid.uuid4().hex, "text": text,
                                                         "voice": False})
        assert st == 200, (st, body)
        print(f"+{time.time() - self.t0:6.1f}s SEND {text[:90]!r}", flush=True)

    def poll(self, wait=10):
        st, body = self.call("GET", f"/api/v1/chat/events?chat={self.id}&after={self.after}&wait={wait}")
        assert st == 200, (st, body)
        new = body["events"]
        for e in new:
            e["_rel"] = round(e["t"] - self.t0, 1)
            self.events.append(e)
            shown = {k: v for k, v in e.items() if k not in ("seq", "t", "_rel", "type")}
            if "text" in shown:
                shown["text"] = shown["text"][:160]
            print(f"+{e['_rel']:6.1f}s {e['type']} {json.dumps(shown)}", flush=True)
        self.after = body["last"]
        return new

    def answer(self, pid, allow):
        st, body = self.call("POST", "/api/v1/chat/permission", {"chat": self.id, "id": pid, "allow": allow})
        print(f"+{time.time() - self.t0:6.1f}s ANSWER permission {pid} allow={allow} -> {st}", flush=True)

    def stop(self):
        self.call("POST", "/api/v1/chat/stop", {"chat": self.id})


def check(results, name, ok, detail=""):
    results.append(ok)
    print(f"{'PASS' if ok else 'FAIL'} {name} {detail}", flush=True)


def background(agent, secret, timeout):
    n = secrets.randbelow(10**9) + 10**8
    expect = format(n, "x")  # the helper's output: not in the prompt, so only a real run can report it
    print(f"== scenario background (expects {expect})", flush=True)
    c = Chat(agent, secret, "default")
    c.send(f"Start a background agent (Agent tool with run_in_background) that runs the shell command "
           f"`python3 -c 'import time; time.sleep(30); print(format({n}, \"x\"))'` in the foreground (not in a "
           f"background shell), waits for it, and "
           f"reports its exact output. Tell me in one sentence that you started it.")
    first_end = second_sent = second_end = None
    wokes = []
    max_bg = 0
    bg_zero_at = None
    deadline = time.time() + timeout
    while time.time() < deadline:
        for e in c.poll():
            if e["type"] == "background":
                max_bg = max(max_bg, e["count"])
                bg_zero_at = e["seq"] if e["count"] == 0 and max_bg > 0 else None
            if e["type"] == "permission":  # pre-allow rules don't always match a quoted command: allow it
                c.answer(e["id"], True)
            if e["type"] == "turn_end" and not e.get("woke"):
                if first_end is None:
                    first_end = e
                elif second_sent and second_end is None:
                    second_end = e
            if e["type"] == "turn_end" and e.get("woke"):
                wokes.append(e)
        if first_end and not second_sent:
            c.send("Quick question while that runs: what is 6 times 7? Answer with just the number.")
            second_sent = round(time.time() - c.t0, 1)
        # Done: every background task has ended and Claude reported after that.
        if bg_zero_at and any(w["seq"] > bg_zero_at for w in wokes):
            break
    c.poll(wait=2)
    texts = [e for e in c.events if e["type"] == "assistant"]
    results = []
    check(results, "(a) first turn ends fast", bool(first_end) and first_end["_rel"] < 90 and first_end.get("ok"),
          f"turn_end at {first_end and first_end['_rel']}s")
    check(results, "(b) background count up then 0", max_bg >= 1 and bool(bg_zero_at), f"max={max_bg}")
    reported = [w for w in wokes if any(expect in e["text"] for e in texts if e["seq"] < w["seq"])]
    check(results, "(c) woke turn_end with the helper's result", bool(reported),
          f"woke turn_ends at {[w['_rel'] for w in wokes]}s")
    answered = second_end and any("42" in e["text"] for e in texts if e["seq"] < second_end["seq"]) and (
        not reported or second_end["seq"] < reported[0]["seq"])
    check(results, "(d) message during helper answered before it finished", bool(answered),
          f"sent {second_sent}s, turn_end {second_end and second_end['_rel']}s")
    c.stop()
    return all(results)


def permission(agent, secret, timeout):
    print("== scenario permission (mode default)", flush=True)
    c = Chat(agent, secret, "default")
    proof = helpers.ROOT / "myproject" / f"bg-proof-{TOKEN}.txt"
    c.send(f"Start a background agent (Agent tool with run_in_background) that uses the Bash tool to run exactly "
           f"`touch {proof.name}` in this folder and reports whether it worked. Don't run it yourself. Tell me in one "
           f"sentence that you started it and end your turn.")
    asked = []
    woke = None
    deadline = time.time() + timeout
    while time.time() < deadline and woke is None:
        for e in c.poll():
            if e["type"] == "permission":
                bg_now = max([x["count"] for x in c.events if x["type"] == "background"] or [0])
                main_done = any(x["type"] == "turn_end" and not x.get("woke") for x in c.events)
                print(f"   permission arrived: background_seen={bg_now} main_turn_done={main_done}", flush=True)
                asked.append(e)
                c.answer(e["id"], True)
            if e["type"] == "turn_end" and e.get("woke"):
                woke = e
    c.poll(wait=2)
    results = []
    check(results, "(e1) helper's permission question reached the app", bool(asked),
          f"{len(asked)} question(s): {[a.get('summary') for a in asked]}")
    check(results, "(e2) allowed command ran", proof.exists(), str(proof.name))
    check(results, "(e3) woke turn_end after the helper", bool(woke), f"at {woke and woke['_rel']}s")
    c.stop()
    return all(results)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default=os.environ.get("E2E_MODEL", ""))
    ap.add_argument("--scenario", default="all", choices=["background", "permission", "all"])
    ap.add_argument("--timeout", type=int, default=300)
    args = ap.parse_args()
    # A kill (timeout, Ctrl-C) still stops the runners and their Claude processes below.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    agent, secret, _ = setup(args.model)
    print(f"agent on 127.0.0.1:{agent.port}, temp {helpers.TMP}, model {args.model or '(user settings)'}", flush=True)
    ok = True
    try:
        if args.scenario in ("background", "all"):
            ok &= background(agent, secret, args.timeout)
        if args.scenario in ("permission", "all"):
            ok &= permission(agent, secret, args.timeout)
    finally:
        agent.close()
        helpers.server.chat.stop_folder_runners("myproject")
        if os.environ.get("E2E_KEEP"):
            print(f"kept {helpers.TMP}")
        else:
            shutil.rmtree(helpers.TMP, ignore_errors=True)
    print("LAYER1", "PASS" if ok else "FAIL", flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
