#!/usr/bin/env python3
"""Layer 3b: the installed debug app's real UI on the emulator, driven with adb + uiautomator, against this
checkout's agent on the host (scripted Claude by default).

The agent runs in-process from linux-agent/tests/helpers.py (throwaway HOME, `myproject` trusted) and, like
contract_agent.py, counts loopback callers as the Tailscale owner: the emulator's 10.0.2.2 is the host's loopback.
That is test-harness only; the product's checks are untouched. It issues a one-time pairing code, which this
script types into the app (never printed).

Flow: open app -> add "Linux PC (Claude)" (10.0.2.2:<port>, code) -> open the PC -> Folders -> myproject -> Chat -> type a
message -> wait for Claude's reply on screen. Prints PASS/FAIL per step; screenshots to $E2E_OUT on failure.

Usage: ui_drive.py [--message "hello from the emulator"] [--real-claude [--model haiku]]
Env: ANDROID_SERIAL (default emulator-5580), ANDROID_HOME, E2E_OUT (default /tmp/e2e-local).
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(os.environ.get("E2E_REPO") or Path(__file__).resolve().parents[3])
sys.path.insert(0, str(REPO / "linux-agent" / "tests"))
# Our own temp root, so cleanup.sh can tell this harness's agents and Claude processes from anyone else's tests.
os.environ["TMPDIR"] = os.environ.get("E2E_TMP", "/tmp/e2e-local/tmp")
os.makedirs(os.environ["TMPDIR"], exist_ok=True)
SDK = Path(os.environ.get("ANDROID_HOME") or Path.home() / "Android" / "Sdk")
ADB = [str(SDK / "platform-tools" / "adb"), "-s", os.environ.get("ANDROID_SERIAL", "emulator-5580")]
OUT = Path(os.environ.get("E2E_OUT", "/tmp/e2e-local"))
PKG = "com.lilayam.dellservertools.debug"
REAL_HOME, REAL_CLAUDE = os.path.expanduser("~"), shutil.which("claude")

import helpers  # noqa: E402


def adb(*args, check=True):
    return subprocess.run([*ADB, *args], check=check, capture_output=True, text=True).stdout


def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/e2e-ui.xml", check=False)
    root = ET.fromstring(adb("exec-out", "cat", "/sdcard/e2e-ui.xml") or "<x/>")
    out = []
    for n in root.iter("node"):
        b = [int(v) for v in re.findall(r"\d+", n.get("bounds", "[0,0][0,0]"))]
        texts = " | ".join(x for x in (n.get("text"), n.get("content-desc")) if x)
        inner = " | ".join(x.get("text") or "" for x in n.iter("node") if x.get("text"))
        out.append({"text": texts, "inner": inner, "cls": n.get("class", ""), "center": ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2),
                    "clickable": n.get("clickable") == "true", "edit": "EditText" in n.get("class", "")})
    return out


def find(pattern, edit=False, timeout=20, scroll=True):
    rx = re.compile(pattern)
    until = time.time() + timeout
    swipes = 0
    while time.time() < until:
        ns = nodes()
        hits = [n for n in ns if (n["edit"] if edit else True) and (rx.search(n["text"]) or (edit and rx.search(n["inner"])))]
        if hits:
            return hits[-1] if edit else hits[0]
        if scroll and swipes < 6:
            adb("shell", "input", "swipe", "540", "1700", "540", "900", "300")
            swipes += 1
        else:
            time.sleep(1)
    return None


def tap(n):
    adb("shell", "input", "tap", str(n["center"][0]), str(n["center"][1]))
    time.sleep(0.8)


def type_into(label, text):
    n = find(label, edit=True)
    if not n:
        raise AssertionError(f"no field {label}")
    tap(n)
    adb("shell", "input", "text", text.replace(" ", "%s"))
    adb("shell", "input", "keyevent", "111")  # escape: hide the keyboard
    time.sleep(0.5)


def step(name, ok):
    print(f"{'PASS' if ok else 'FAIL'} {name}", flush=True)
    if not ok:
        OUT.mkdir(parents=True, exist_ok=True)
        shot = OUT / f"ui-fail-{int(time.time())}.png"
        with open(shot, "wb") as f:
            f.write(subprocess.run([*ADB, "exec-out", "screencap", "-p"], capture_output=True).stdout)
        print(f"     screen: {shot}; visible: {[re.sub(r"^\d{6}$", "<code>", n['text']) for n in nodes() if n['text']][:40]}", flush=True)
        raise SystemExit(1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--message", default="hello from the emulator", help="scripted Claude only")
    ap.add_argument("--real-claude", action="store_true")
    ap.add_argument("--model", default="")
    args = ap.parse_args()

    helpers.server.Handler._authorized = lambda self: self.client_address[0] in ("127.0.0.1", "::1")
    (helpers.HOME / ".claude.json").write_text(json.dumps(
        {"projects": {str((helpers.ROOT / "myproject").resolve()): {"hasTrustDialogAccepted": True}}}))
    if args.real_claude:
        wrapper = helpers.TMP / "claude-wrapper.sh"
        wrapper.write_text('#!/bin/sh\nunset XDG_CACHE_HOME XDG_CONFIG_HOME XDG_DATA_HOME\nexport HOME="$E2E_REAL_HOME"\n'
                           'if [ -n "$E2E_MODEL" ]; then exec "$E2E_REAL_CLAUDE" --model "$E2E_MODEL" "$@"; fi\n'
                           'exec "$E2E_REAL_CLAUDE" "$@"\n')
        wrapper.chmod(0o755)
        extra = {"CLAUDE_BIN": str(wrapper), "E2E_REAL_HOME": REAL_HOME, "E2E_REAL_CLAUDE": REAL_CLAUDE or "claude",
                 "E2E_MODEL": args.model}
        os.environ.update(extra)
        helpers.server.ENV.update(extra)
    agent = helpers.Running()
    code = agent.codes.issue()
    print(f"agent on 127.0.0.1:{agent.port} (emulator: 10.0.2.2:{agent.port})", flush=True)
    try:
        apk = REPO / "android/app/build/outputs/apk/debug/app-debug.apk"
        step(f"debug APK built ({apk.name}; ./gradlew assembleDebug)", apk.is_file())
        adb("install", "-r", "-t", str(apk))
        adb("shell", "pm", "clear", PKG, check=False)
        adb("shell", "pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS", check=False)
        adb("shell", "monkey", "-p", PKG, "-c", "android.intent.category.LAUNCHER", "1")
        time.sleep(3)
        add = find(r"^Linux PC \(Claude\)$")
        step("home: add Linux PC", add is not None)
        tap(add)
        step("form open", find(r"Pairing code", edit=True, scroll=False) is not None)
        type_into(r"Name \(optional\)", "Emulator")
        type_into(r"Tailscale name", "10.0.2.2")
        port = find(r"^Port$|Port", edit=True)
        tap(port)
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        for _ in range(8):
            adb("shell", "input", "keyevent", "KEYCODE_DEL")
        adb("shell", "input", "text", str(agent.port))
        adb("shell", "input", "keyevent", "111")
        type_into(r"Pairing code", code)
        save = find(r"^(Pair and save|Save)$")
        step("save button", save is not None)
        tap(save)
        card = find(re.escape(f"10.0.2.2:{agent.port}"), timeout=30)
        step("paired: PC card on home", card is not None and len(agent.store.all()) == 1)
        tap(card)
        # The deck opens on Now; the folder is under Folders (first time with no sessions: every folder shown).
        folders_tab = find(r"^Folders$", timeout=30, scroll=False)
        step("deck: Folders tab", folders_tab is not None)
        tap(folders_tab)
        row = find(r"^myproject$", timeout=30)
        step("deck: myproject listed under Folders", row is not None)
        tap(row)
        chat = find(r"^(Chat|CHAT)$", timeout=30)
        step("deck: Chat button on myproject", chat is not None)
        tap(chat)
        # No open session in the folder: Chat asks first ("Start a session in myproject?").
        new = find(r"^New session( alongside it)?$", timeout=10, scroll=False)
        step("Chat asks to start a session", new is not None)
        tap(new)
        field = find(r"^Message$", edit=True, timeout=30, scroll=False)
        step("chat open", field is not None)
        tap(field)
        msg = "Reply with only the word PINEAPPLE" if args.real_claude else args.message
        adb("shell", "input", "text", msg.replace(" ", "%s"))
        send = find(r"^Send$", scroll=False, timeout=5)
        step("send button", send is not None)
        tap(send)
        if args.real_claude:
            want = r"^PINEAPPLE\.?$"  # a node of its own: the user bubble holds the whole sentence
        else:
            want = re.escape(f"You said: {args.message}")
        reply = find(want, timeout=180 if args.real_claude else 30, scroll=False)
        step("Claude's reply on screen", reply is not None)
    finally:
        agent.close()
        helpers.server.chat.stop_folder_runners("myproject")
        shutil.rmtree(helpers.TMP, ignore_errors=True)
    print("UI PASS", flush=True)


if __name__ == "__main__":
    main()
