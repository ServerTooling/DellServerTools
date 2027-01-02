# linux-agent (Benchyard Agent)

<img src="../design/icons/png/benchyard-agent.png" alt="Benchyard Agent icon" width="96" align="right">

Runs [Claude Code Remote Control](https://claude.ai/code) for each project folder on a Linux PC and lets the
Benchyard app manage it from your phone: see each folder's status (Online / Input req / Offline), start,
restart and stop sessions, see host health (CPU, RAM, disk, uptime), what each session uses and each folder's size
with its worktrees, answer one-time questions, open the session, start folders at boot, clone a repo or make a new
folder, and update the agent. Everything goes over [Tailscale](https://tailscale.com); nothing is exposed to your
LAN or the internet. Needs the [Claude CLI](https://claude.ai/install.sh) (signed in), GNU `screen`, Tailscale and
Python 3.12+ (standard library only).

## Install

```bash
git clone https://github.com/ServerTooling/DellServerTools.git
DellServerTools/linux-agent/install.sh        # as your user; asks for sudo once (linger, tailscale serve)
benchyard-agent pair                          # prints a one-time code
```

In the app: **Add Linux PC (Claude)**, enter the PC's Tailscale name (e.g. `mypc`), port `8787` and the code. Or
install a release instead of a checkout: download `benchyard-agent-<version>.tar.gz` and `SHA256SUMS` from a
`linux-agent-v*` release, `sha256sum -c SHA256SUMS`, unpack, and run its `install.sh`. The command was called
`claude-rc` before the rename and still works under that name (`install.sh` links both); the release also carries
`claude-control-<version>.tar.gz`, the same files under the old name, so agents installed before the rename can update.

The agent runs as a user service (`systemctl --user status claude-rc-web`) that starts at boot, listens on
127.0.0.1 only, and is shared on your tailnet by `tailscale serve`. It answers only requests that carry the machine
owner's Tailscale identity **and** are signed by a paired phone (see [API.md](API.md)).

## From a shell

```bash
benchyard-agent start ~/repos/myproject      # first time: benchyard-agent attach … and answer the trust prompt
benchyard-agent check  [DIR]                 # exit 0 ok, 2 waiting for an answer, 3 down
benchyard-agent status | log | attach | stop  [DIR]
benchyard-agent autostart on|off|status|list [DIR]
benchyard-agent version | update | rollback
benchyard-agent pair                         # pair a phone (code valid 5 minutes, once)
benchyard-agent devices list | revoke NAME   # paired phones; revoke a lost one
```

`start` is safe to run over and over: it never starts a second session for a folder, leaves a healthy or waiting one
alone, and restarts a dead or disconnected one, reattaching to the same Remote Control session when it can.
Permission mode, model and effort are chosen per session in the Claude app; from a shell you can still start in a
given mode with `CLAUDE_RC_MODE=auto benchyard-agent start DIR`. In-app chats have their own permission mode (Manual, Accept
edits, Plan or Auto), picked per chat in the phone app; nothing that skips permission checks is offered.
In-app chats run next to Remote Control: a folder can have several, each its own conversation, and the app lists
every Claude conversation in the folder (what `claude --resume` shows) to continue or archive (archiving only hides
it). When the folder's newest conversation belongs to an in-app chat, `start` begins a new Remote Control session
instead of continuing it, so two Claudes never write one conversation.
"Move to Remote Control" in the app hands one conversation to Remote Control (`claude --resume <id>
--remote-control`; by hand: `CLAUDE_RC_RESUME=<id> benchyard-agent start DIR`). An in-app chat opened on a conversation
that began elsewhere shows its earlier turns from Claude Code's own record.
Renaming a session in the app writes the name into Claude's transcript the way `/rename` does, so
`claude --resume` and Remote Control show the same name.

The **Home assistant** is an in-app chat in `~/assistant` (the agent makes it; `RC_ASSISTANT_DIR` moves it) that isn't
tied to a project. Edit its `CLAUDE.md` to change how it behaves, and put its MCP servers in `connections.json` there
(Claude Code's `mcpServers` format, mode 0600): no other MCP configuration is used, and the app only sees each
server's name and whether it started. Claude runs only once you write to it.

**Builds**: ask Home for a design. It asks you what it needs to know, one question at a time, and then writes
`docs/specs/YYYY-MM-DD-<topic>-design.md` in the project with your answers; the build itself asks nothing. Read and approve it
under Builds in the app, then start the build there. Claude works in `.claude/worktrees/run-…` on its own `claude-run/…`
branch, one build at a time and at most 12 hours (`RC_RUN_TIMEOUT`, seconds); Claude never pushes or merges. When the build
finishes cleanly, the agent pushes its branch to `origin` (`git push -u origin <branch>`, after the project's
`pve-runners/scripts/privacy-scan.sh` if it has one), and the app links to GitHub's page for opening a pull request; switch
"Push finished builds" off for a project in the app to keep its branches local. Nothing is ever merged. Remove a worktree
with `git worktree remove` when you no longer need it: the agent never does.

## Updates

`benchyard-agent update` (or **Update** in the app) installs the newest `linux-agent-v*` release from GitHub after checking
it against the release's `SHA256SUMS`, into `~/.local/share/claude-control/<version>/`, switches the `current`
symlink and restarts the agent. Running sessions keep going. `benchyard-agent rollback` returns to the previous version.

## Limit port 8787 to your phone (optional)

The agent already refuses everyone but you and your paired phones. To stop other devices on your tailnet from even
reaching the port, add a rule to your [Tailscale ACL](https://login.tailscale.com/admin/acls), for example with your
phone tagged or named in `hosts`:

```json
{"action": "accept", "src": ["tag:phone"], "dst": ["mypc:8787"]}
```

(With the default allow-all policy, replace it with explicit rules like this one plus the access you already use.)
