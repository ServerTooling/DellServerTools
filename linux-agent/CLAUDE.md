# CLAUDE.md — linux-agent

The Benchyard Agent (command `benchyard-agent`; `claude-rc` stays as an alias): keeps `claude remote-control` running per folder in `~/repos` on a Linux PC, and
serves the JSON API (`API.md`) the Benchyard app uses to manage it. Bash + Python standard library
only; no pip packages, no new dependencies. Unrelated to the Gradle build.

## Layout

- `claude-rc.sh` — the CLI (`start|check|stop|attach|log|status|mode|autostart|boot|version|update|rollback|pair|devices`).
  Sessions run in GNU screen inside their own `systemd-run --user --scope`, so they survive the agent restarting.
- `rc-web/server.py` — HTTP API on 127.0.0.1 (`tailscale serve` shares it). `rc-web/devices.py` — pairing codes,
  paired devices, HMAC request signatures. `rc-web/agent_update.py` — self-update/rollback. `rc-web/session_watch.py` — which live Claude Code sessions need you (rosters + transcript tails). `rc-web/search.py` — literal, bounded text search over session transcripts and memory notes (`GET /api/v1/search`; never logs queries, never follows symlinks). `rc-web/stats.py` —
  host health and per-session CPU/memory from /proc and each session's systemd scope cgroup.
- In-app chats: `rc-web/chat.py` (chats and sessions next to Remote Control, archive, uploads, events for server.py), `rc-web/chat_runner.py` (one
  process per chat owning headless `claude -p` stream-json, `events.jsonl`, unix socket), `rc-web/chat_mcp.py`
  (the MCP server Claude starts: `approve` permission prompts, `share_file`). `tests/fake_claude.py` stands in for
  Claude with scripted replies; tests and CI never need an Anthropic account.
- `rc-web/assistant.py` — the Home assistant (`~/assistant`, its `connections.json`) and quick questions: in-app chats in
  the reserved folders `.assistant` and `.quick`. Nothing from `connections.json` but server names may be returned or
  logged; errors are classified into fixed sentences, never quoted. `rc-web/taint.py` enforces Home's safety rule in
  code: a Claude Code hook (PreToolUse, SubagentStart/Stop, `--settings`, `onFailure: block`) that marks a turn once
  outside text comes in and then sends every tool not in `READ_ONLY` to the phone. It fails closed; keep it that way
  (a new tool asks unless it is added to `READ_ONLY`, and counts as outside text unless added to `NO_OUTSIDE_TEXT`).
- `rc-web/runs.py` — specs (`docs/specs/*-design.md`), approvals bound to a spec's SHA-256, and builds: one at a time, each a
  hidden chat (reserved folder `.runs`) in its own git worktree, followed into `~/.local/share/claude-control/runs/runs.db`.
  Only a paired device's signed request may approve or start one: never add a tool, socket op or CLI command for it.
  Worktrees and branches are never deleted. A cleanly finished build's branch is pushed by the agent's own code after
  Claude has ended (`Runs._push`: `git push -u origin <run branch>` only, never forced, hooks off, and only when git's
  settings are as they were before Claude started; outside the runs lock); Claude itself stays denied `git push`,
  `git merge` and `gh pr`.
- `install.sh` — installs into `~/.local/share/claude-control/<version>/` + `current` symlink, writes the user units;
  `--activate` is what an update runs. `build-release.sh OUTDIR` — the release tarball + `SHA256SUMS`.
- `VERSION` — the lowest version the next release may get; releases number themselves (see Release below).

## Commands

```bash
python3 -m unittest discover -s tests -t tests     # all tests (CI runs this)
bash -n claude-rc.sh install.sh build-release.sh
./build-release.sh /tmp/out                        # what the release workflow publishes
```

## Rules

- Security model, all of it, always: listen on 127.0.0.1 only; Tailscale owner check (`Tailscale-User-Login`) in
  front of everything; `/api/v1` signed by a paired device (except `/pair`); POSTs need
  `X-Requested-With: claude-rc-web`; actions take only a listed folder name, an allowlisted key/action, or a validated
  GitHub `owner/repo`. Never pass paths or commands from a request to a shell. Never offer `bypassPermissions` or
  `dontAsk` (anything that skips permission checks), a model or an effort through the API. The only permission modes
  are an in-app chat's four (`chat.PERMISSION_MODES`: `default`, `acceptEdits`, `plan`, `auto`, the Claude app's
  mode sheet); Remote Control sessions keep what the Claude app sets.
- Never log or print secrets, signatures or pairing codes (except `benchyard-agent pair` printing its code).
- `API.md` is the contract with the app (`android/.../core/claude/`). Change both sides and their tests together;
  bump `API_VERSION` only for breaking changes.
- Updates read the releases *list* and pick the newest `linux-agent-v*` tag; never `releases/latest` (that is the
  Android app's). Refuse anything that doesn't verify against `SHA256SUMS`.
- Every behavioural change needs a test in `tests/` (stdlib `unittest`, no network: fakes only).
- The repository is public (see "Public repository" in the root `CLAUDE.md`): never put real hostnames, tailnet
  names, logins, paths or private repo names in code, tests, docs, commit messages or PR text: use `mypc`,
  `~/repos/myproject`, `owner@example.com`, `example-org/example-repo`.
- Release: just merge; don't edit `VERSION` for a normal change. Every push to main that touches `linux-agent/`
  publishes the next patch version (one above the newest `linux-agent-v*` release) and writes it into the release's
  `VERSION` (`.github/workflows/linux-agent-release.yml`, `.github/scripts/next-version.sh`). Raise `VERSION` in a PR
  only to bump the minor or major version (e.g. to `1.7.0` when the app checks for a new feature by version).
