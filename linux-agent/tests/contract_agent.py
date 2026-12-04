#!/usr/bin/env python3
"""The real agent with the scripted Claude, for the app's contract test (ClaudeChatContractTest).

Runs server.py in a throwaway HOME (see helpers.py) with one paired device and `myproject` trusted, prints
`PORT <n> <fake Claude log>` and serves until stdin closes. It plays `tailscale serve` too: loopback callers
count as the owner, since the app's client doesn't send Tailscale's login header itself.

Usage: contract_agent.py <device name> <secret hex>
"""
import json
import shutil
import sys

import helpers

name, secret = sys.argv[1], sys.argv[2]
helpers.server.Handler._authorized = lambda self: self.client_address[0] in ("127.0.0.1", "::1")
(helpers.HOME / ".claude.json").write_text(json.dumps(
    {"projects": {str((helpers.ROOT / "myproject").resolve()): {"hasTrustDialogAccepted": True}}}))
agent = helpers.Running()
agent.store.add(name, secret)
print(f"PORT {agent.port} {helpers.TMP / 'fake-claude.log'}", flush=True)
sys.stdin.read()
agent.close()
helpers.server.chat.stop_folder_runners("myproject")
shutil.rmtree(helpers.TMP, ignore_errors=True)
