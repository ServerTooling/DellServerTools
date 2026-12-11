#!/usr/bin/env python3
"""The real agent with the scripted Claude, for the app's contract test (ClaudeChatContractTest).

Runs server.py in a throwaway HOME (see helpers.py) with one paired device and `myproject` trusted (and `buildme`, a git
repository with a spec), prints
`PORT <n> <fake Claude log>` and serves until stdin closes. It plays `tailscale serve` too: loopback callers
count as the owner, since the app's client doesn't send Tailscale's login header itself.

Usage: contract_agent.py <device name> <secret hex>
"""
import json
import shutil
import subprocess
import sys

import helpers

name, secret = sys.argv[1], sys.argv[2]
helpers.server.Handler._authorized = lambda self: self.client_address[0] in ("127.0.0.1", "::1")
(helpers.HOME / ".claude.json").write_text(json.dumps(
    {"projects": {str((helpers.ROOT / n).resolve()): {"hasTrustDialogAccepted": True} for n in ("myproject", "buildme")}}))
specs = helpers.ROOT / "buildme" / "docs" / "specs"
specs.mkdir(parents=True)
(specs / "2026-01-31-dark-mode-design.md").write_text("# Dark mode\n\n## Goal\n\nA dark look. FAKE:permission\n")
subprocess.run(["git", "init", "-q", "-b", "main"], cwd=helpers.ROOT / "buildme", check=True)
subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-q", "--allow-empty", "-m", "first"],
               cwd=helpers.ROOT / "buildme", check=True)
# The journal stands in for journalctl (no user journal in CI): one line with a login, to show the app it is scrubbed.
helpers.server.LOGS.journal = lambda cursor: "" if cursor else json.dumps(
    {"__CURSOR": "c1", "MESSAGE": "agent up for owner@example.com", "_SYSTEMD_USER_UNIT": "claude-rc-web.service",
     "__REALTIME_TIMESTAMP": "1765400000000000"})
agent = helpers.Running()
agent.store.add(name, secret)
print(f"PORT {agent.port} {helpers.TMP / 'fake-claude.log'}", flush=True)
sys.stdin.read()
agent.close()
for run in helpers.server.RUNS.store.runs():
    helpers.server.RUNS.stop(run["id"])
helpers.server.chat.stop_folder_runners("myproject")
shutil.rmtree(helpers.TMP, ignore_errors=True)
