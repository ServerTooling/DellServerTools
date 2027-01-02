# Benchyard Agent API, version 1

The contract between the agent (`rc-web/server.py`) and the Benchyard app
(`android/.../core/claude/ClaudeHostClient.kt`). Change both sides together, with tests on both.

## Transport and who may call

The agent listens on `127.0.0.1:8787` only (`RC_WEB_PORT`). `tailscale serve --http=8787` shares it
on the tailnet, so the app calls `http://<machine>:8787` (the MagicDNS name, e.g. `http://mypc:8787`).
Traffic is encrypted by Tailscale (WireGuard). Every request passes these checks, in order:

1. **Tailscale owner.** The peer must be `127.0.0.1`/`::1` (i.e. `tailscale serve`), and the
   `Tailscale-User-Login` header that `tailscale serve` adds must match this machine's Tailscale
   owner (or a login in `RC_WEB_ALLOW`, comma-separated), case-insensitively. Otherwise **403**.
2. **POSTs** need `X-Requested-With: claude-rc-web`, otherwise **400** `missing_header`, and a body
   of at most 4096 bytes (`POST /api/v1/upload`: 4 MiB; `POST /api/v1/folder_prefs`: 1 MiB; `POST /api/v1/chat/send`:
   1.3 MB, room for 100 000 characters at the worst JSON escaping), otherwise **413** `too_large`.
3. **Signature.** Every `/api/v1/` request except `POST /api/v1/pair` must be signed by a paired
   device (below), otherwise **401** (or **429** `busy`).

All bodies are JSON (`Content-Type: application/json`), UTF-8. Every error is
`{"error": "<human-readable message>", "code": "<token>"}`; the app switches on `code`.

## Pairing

On the PC, `benchyard-agent pair` prints a 6-digit code. It works once, for 5 minutes, and is burnt after
5 wrong tries; running `pair` again replaces it. The app makes a random 32-byte secret, keeps it in
its Keystore-encrypted storage, and sends:

### `POST /api/v1/pair`

Request:

```json
{"deviceName": "Pixel 9-a1b2", "secret": "<64 lowercase hex chars = 32 bytes>", "code": "123456"}
```

- `deviceName`: `[A-Za-z0-9][A-Za-z0-9 ._-]{0,63}`. It is the device's ID from now on
  (`X-CC-Device`). Pairing an existing name again replaces its secret (same phone, reinstalled).
- Not signed (the code is the proof). At most 5 pairing requests a minute, whatever they hold.

Response **200**: `{"device": "Pixel 9-a1b2", ...}` plus every field of `GET /api/v1/info`.

| Status | `code` | When |
| --- | --- | --- |
| 400 | `bad_request` | body isn't a JSON object |
| 400 | `bad_name` | `deviceName` doesn't match the pattern |
| 400 | `bad_secret` | `secret` isn't 64 lowercase hex characters |
| 403 | `bad_code` | wrong, used, expired or burnt code |
| 429 | `rate_limited` | more than 5 pairing requests in the last minute |

The agent stores devices in `~/.config/claude-control/devices.json` (mode 600) and never logs
secrets, codes or signatures. `benchyard-agent devices list` shows them; `benchyard-agent devices revoke NAME`
removes one (its next request gets `unknown_device`).

## Signing

Four headers on every signed request:

| Header | Value |
| --- | --- |
| `X-CC-Device` | the `deviceName` it paired with |
| `X-CC-Timestamp` | Unix time in whole seconds, decimal |
| `X-CC-Nonce` | 16–64 chars of `[A-Za-z0-9_-]`, new for every request (the app sends 32 hex chars) |
| `X-CC-Signature` | lowercase hex HMAC-SHA256, below |

```
key       = the 32 secret bytes (hex-decoded, not the hex text)
message   = METHOD + "\n" + PATH + "\n" + TIMESTAMP + "\n" + NONCE + "\n" + hex(sha256(BODY))
signature = hex(HMAC-SHA256(key, message))
```

- `METHOD` upper case (`GET`, `POST`). `PATH` is the request target exactly as sent, including any
  query string (e.g. `/api/v1/folders`). `BODY` is the exact bytes sent; for a GET, the empty
  string (`e3b0c442…b855`). `TIMESTAMP` and `NONCE` are the header values, as text.
- Test vector (both sides test it): key `00…0001` (31 zero bytes, then `01`), `POST`,
  `/api/v1/action`, `1700000000`, nonce `0123456789abcdef0123456789abcdef`, body
  `{"folder":"myproject","action":"start"}` →
  `59d84bc5e6b63c56a772659ea718757221fa5c88feead674d89645d9fb387f5d`.
  The same with `GET`, `/api/v1/info` and an empty body →
  `6faa2cd1b0669e16284e2e914347f96ee5b49fed0d80e39e4dddd2034507c60e`.

The agent compares in constant time and remembers each `(device, nonce)` for 130 s.

The app also sends `X-App-Version` (its version name, e.g. `1.4.2` or `1.4.2-debug`) on every request, pairing
included. It is informational only, so it is **not** part of the signature: the agent logs it when a device's value
changes and lists the last one per device in `GET info` (`appVersions`), and never decides anything by it. Values
outside `[0-9A-Za-z][0-9A-Za-z.+_-]{0,39}` are ignored. Older apps don't send it.

| Status | `code` | When |
| --- | --- | --- |
| 401 | `unsigned` | a signing header is missing |
| 401 | `unknown_device` | not paired, or revoked: pair again |
| 401 | `skew` | timestamp more than 60 s from the PC's clock |
| 401 | `bad_signature` | malformed headers or wrong signature |
| 401 | `replay` | nonce already used |
| 429 | `busy` | nonce cache full (over 20 000 requests in 130 s) |

## Objects

### Folder status

One per subfolder of `~/repos` (or each `RC_WEB_ROOTS` entry), hidden folders excluded. 1.6.1+ also leaves out
linked git worktrees (a folder whose `.git` file points into another repository's `.git/worktrees/`, e.g.
`~/repos/myproject-feature`): the repository they belong to lists them under `folders[].worktrees` in `GET stats`.
A linked worktree marked to start at boot is still listed, so the app can see and turn off what boot starts:

```json
{
  "name": "myproject",
  "path": "/home/me/repos/myproject",
  "health": "ok",
  "detail": "Connected · ~/repos/myproject",
  "autostart": true,
  "link": "https://claude.ai/code/session_…",
  "screen": "…last 1500 characters of its terminal…",
  "mode": "rc",
  "trusted": true,
  "lastUsed": 1767225600
}
```

- `health`: `ok` (running, connected: the app shows **Online**), `waiting` (asking a question:
  **Input req**), `down` (anything else: **Offline**). Unknown values: treat as `down`.
- `link`: the session's claude.ai link (from the screen, or the session's log when Claude printed it as a terminal
  hyperlink), else `null`. Show it only when `ok`. A `https://claude.ai/code/session_…` link opens the running
  conversation; once every conversation in the folder has ended or been archived it is the folder's Remote Control
  link (`https://claude.ai/code?environment=…`), which starts a new one.
- `screen`: what's on its terminal now (empty when `down`).
- `mode` (agent 1.2.0+): `rc` (Remote Control) or `app` (the older either/or in-app mode, below; then `health` is
  `down`, `link` `null`). A missing `mode` means `rc`. With feature `sessions` (1.4.0+) in-app chats run next to
  Remote Control whatever `mode` says, and starting Remote Control clears `app`.
- `trusted` (1.2.0+): the user accepted Claude's folder trust question here (`hasTrustDialogAccepted` in
  `~/.claude.json`, for the folder or a parent). In-app chats need it.

- `lastUsed` (additive): epoch seconds of the newest write to one of the folder's Claude conversations, `null` when
  there is none. Clients use it for "recently used" and "last used". Missing from older agents.

### Defaults

`{"model": "claude-sonnet-5-5", "effort": "high"}`: what new sessions get from
`~/.claude/settings.json` (`"Claude's default"` / `"default"` when unset). Informational only;
the app never sets model or effort. In-app chats have a permission mode the app picks (`chat/permission_mode`,
below); Remote Control sessions keep whatever the Claude app sets.

## Endpoints

### `GET /api/v1/info`

```json
{"agentVersion": "1.4.0", "apiVersion": 1, "hostname": "mypc",
 "defaults": {"model": "Claude's default", "effort": "default"}, "user": "Me",
 "features": ["chat", "permission_mode", "sessions", "move_to_remote_control", "rename_session",
  "reactions", "auto_compact", "memory", "session_state", "assistant", "quick_question"], "capabilities": {"ffmpeg": true, "whisper": false},
 "appVersions": {"Pixel-8": "1.4.2"}}
```

`features` (1.2.0+) lists optional parts of the API; a client hides in-app chat unless it holds `chat`, and the
chat's permission mode picker unless it holds `permission_mode` (1.3.0+). `sessions` (1.4.0+): several chats per
folder next to Remote Control, the sessions list and archive (`GET sessions`, `chat/start` with `chat`, `session` or
`takeOver`); without it a client shows the older either/or mode switch. `reactions` (1.6.3+): emoji reactions on
Claude's messages (`chat/react`); without it a client hides them. `auto_compact`: long chats are compacted by
themselves and log `compact` events (see the chat events). `session_state`: `GET sessions/state` (which live
sessions need you); a client polls it only when the feature is listed.
`runs`: specs and builds (see "Specs and runs"); without it a client hides them.
`helpers`: in-app chats log `helper` events and serve each helper's log (see "`GET /api/v1/chat/helper`"); a chat's
`helpers` counts its running helper agents. Without it a client shows no helpers.
`folder_prefs`: which folders are shown and pinned (see "`GET /api/v1/folder_prefs`"); without it a client shows all.
`logs`: the agent can send its log to Grafana Loki (see "`GET /api/v1/logs`"); without it a client offers no log settings.
`capabilities`: what the PC adds to audio/video attachments (`ffmpeg`: frames and 16 kHz audio; `whisper`:
a transcript, when `whisper-cli`/`whisper-cpp` and `WHISPER_MODEL` exist).

`appVersions`: the `X-App-Version` each paired device sent last since the agent started (see Signing); empty
until one does.

`apiKeyPresent` (boolean): `true` when `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN` is set in the agent's own
environment; the value is never sent. The agent starts every `claude` (Remote Control sessions and in-app chats)
without any `ANTHROPIC_*`, `CLAUDE_CODE_*` or `CLAUDECODE` variable, because the CLI silently prefers an inherited key
over the user's Claude login. So the key is not used, but a client may warn that it is there. Missing from older
agents (treat as `false`). `benchyard-agent check` says the same on stderr (`apiKeyPresent: true`).

`agentVersion` is `dev` when run from a checkout without a valid `VERSION`. `user` is the
`Tailscale-User-Name` header (may be `null`). A client should refuse an `apiVersion` it doesn't know.

### `GET /api/v1/folders`

`{"folders": [<folder status>…], "user": "Me", "defaults": <defaults>}`. Takes a few seconds with
many folders (each is checked).

### `GET /api/v1/stats`

Host health and what each running session uses, sampled over half a second (the call takes that long).
Agent 1.1.0+; an older agent answers 404, so a client should hide its host-health view then.

```json
{"host": {"cpuPercent": 3.2, "cores": 32, "load": [0.52, 0.40, 0.31],
          "memTotalBytes": 46963892224, "memAvailableBytes": 37369253888,
          "swapTotalBytes": 8589930496, "swapFreeBytes": 8589594624,
          "diskPath": "~/repos", "diskTotalBytes": 982240026624, "diskFreeBytes": 883029450752,
          "uptimeSeconds": 46657, "bootTime": 1700000000},
 "sessions": [{"name": "myproject", "cpuPercent": 0.3, "memoryBytes": 1462419456, "cacheBytes": 3308204032,
               "processes": 42, "startedAt": 1700000500, "ageSeconds": 46389}],
 "folders": [{"name": "myproject", "sizeBytes": 10726864896, "worktreesBytes": 9287483392, "measuredAt": 1700046600,
              "worktrees": [{"path": ".claude/worktrees/agent-a627", "branch": "fix-186", "sizeBytes": 1326682112,
                             "prunable": false}]}],
 "sampledAt": 1700046657}
```

- `host.cpuPercent`: all cores busy = 100. `null` when it can't be read (likewise `uptimeSeconds`, `bootTime`).
- `host.memAvailableBytes`: what new programs can still get (free plus reclaimable cache), not just "free".
- `host.disk*`: the filesystem holding the project folders.
- `sessions`: folders whose Remote Control is running in its systemd scope (one per `benchyard-agent start`), by
  folder `name`. `cpuPercent` is its share of the whole host, so it adds up with `host.cpuPercent`.
  `memoryBytes` is what the session holds (anonymous + kernel memory); `cacheBytes` is file cache it touched,
  which the kernel gives back under pressure. `ageSeconds`: since that session (re)started.
- `folders`: disk use of every folder, running or not, measured in the background at most every 5 minutes
  (`measuredAt`); a folder has no entry until its first measurement. `sizeBytes` is the folder plus any
  worktrees outside it (nothing counted twice). `worktrees` are the repository's linked git worktrees (not the
  folder itself): `path` relative to the folder when inside it (e.g. Claude's `.claude/worktrees/…`), else
  `~/…`; `branch` is `null` when detached; `prunable` means git lists it but its directory is gone (size 0).
  A worktree deleted since the measurement is left out at once, sizes included.

### `GET /api/v1/usage` (additive)

Claude use in the current 5-hour and 7-day windows, with who spent it. An **estimate** from this PC's own Claude
Code transcripts, not Anthropic's numbers: use on other devices never shows
up, and there is no percentage because the plan's limits aren't published. Cached for 30 seconds on the agent.
An older agent answers 404, so a client should hide the gauges then.

```json
{"estimate": true, "measured": true, "partial": false,
 "fiveHour": {"tokens": {"input": 120, "output": 4000, "cacheRead": 900000, "cacheCreation": 30000, "total": 934120},
              "startedAt": 1700040000, "resetsAt": 1700058000, "active": true},
 "sevenDay": {"tokens": {"input": 0, "output": 0, "cacheRead": 0, "cacheCreation": 0, "total": 0},
              "startedAt": 1699442000, "resetsAt": 1699500000},
 "sessions": [{"session": "<session id>", "folder": "myproject", "sevenDayTokens": 934120,
               "fiveHourTokens": 934120, "lastAt": 1700046000}],
 "folders": [{"name": "myproject", "sevenDayTokens": 934120, "fiveHourTokens": 934120, "lastAt": 1700046000}],
 "sampledAt": 1700046657}
```

- `fiveHour`: the "session block" containing now (starts at the first message after the last block ended,
  rounded down to the hour UTC, lasts 5 hours); `active: false` with `startedAt`/`resetsAt` `null` and zero
  tokens when none is running. Anthropic's real window may start elsewhere.
- `sevenDay`: the last 7 days, rolling; `resetsAt` is when its oldest message ages out (`null` with no use).
- `tokens.total` adds all four parts; cache reads are most of a long chat, so show the parts too.
- `sessions` / `folders`: the top 20 by 7-day tokens, with their share of the 5-hour window. Folder **names**
  only (a worktree reports its repository; the home folder is `~`), never paths.
- `measured: false` means no transcripts were found (not "zero use"); `partial: true` means the per-call read
  budget ran out and the totals will fill in over the next calls.

### `POST /api/v1/action`

```json
{"folder": "myproject", "action": "start"}
```

| `action` | Extra field | Does |
| --- | --- | --- |
| `start` | | `benchyard-agent start` (idempotent; continues the last session when it can) |
| `stop` | | `benchyard-agent stop` |
| `restart` | | stop, then start |
| `log` | | last 40 lines of its output, in `output` |
| `autostart` | `"on": true\|false` | start this folder at boot, or not |
| `key` | `"key": "y"\|"n"\|"1"\|"2"\|"enter"` | types that answer (plus Enter) into its terminal |

Response **200**: `{"code": <exit code of the agent command>, "output": "<its output>", "status": <folder status>}`.
`code` 2 from `start` means it's waiting for an answer; that is not an error.

| Status | `code` | When |
| --- | --- | --- |
| 400 | `bad_request` | not a JSON object, or `on` isn't a boolean |
| 400 | `unknown_folder` | `folder` isn't one of the listed names |
| 400 | `unknown_action` | `action` not in the table |
| 400 | `key_not_allowed` | `key` not in the list |

### `POST /api/v1/create`

```json
{"kind": "clone", "repo": "owner/repo"}
{"kind": "new", "name": "myproject"}
```

- `clone`: `repo` is `owner/repo`, `https://github.com/owner/repo[.git]` or
  `git@github.com:owner/repo[.git]`; cloned over SSH (the PC's key) into `~/repos/<repo>`.
- `new`: `name` matches `[A-Za-z0-9_][A-Za-z0-9._-]{0,99}`; makes `~/repos/<name>` with
  `git init -b main`.

Response **200**: `{"output": "Cloned … into …", "status": <folder status>}`.

| Status | `code` | When |
| --- | --- | --- |
| 400 | `bad_request` | `kind` is neither `clone` nor `new` |
| 400 | `bad_repo` | `repo` isn't a GitHub owner/repo |
| 400 | `bad_name` | `name` doesn't match |
| 409 | `exists` | that folder already exists |
| 400 | `failed` | git failed; `error` has its output |

### `GET /api/v1/folder_prefs`, `POST /api/v1/folder_prefs` (additive; feature `folder_prefs`)

Which folders the apps show and which are pinned, kept on the PC so every paired device agrees. Hiding only changes
what the apps show: nothing is stopped, moved or deleted, and a hidden folder is still in `GET folders`.

`GET` answers `{"configured": false, "shown": ["myproject"], "pinned": ["myproject"], "revision": 3}`. Only folders
that currently exist are listed, and every pinned folder is also shown. `configured` is `false` until some device has
made the first-time choice (`init`, below); then `shown` holds only folders made from the app so far. A client then
shows the folders with sessions or recent use (`lastUsed`), or all of them when that would leave nothing.

`POST` takes *changes*, never a whole replacement, so two devices changing it at once both land (the agent applies
each under a file lock). All keys are optional; every name must be a listed folder or the whole request is refused
(`400 unknown_folder`, nothing applied):

```json
{"init": {"shown": ["myproject"]}, "show": ["other"], "hide": ["old"], "pin": ["myproject"], "unpin": ["other"]}
```

- `init`: the first-time choice. Applied only while `configured` is `false` (added to what is shown already), else
  ignored, so two devices doing it together don't fight.
- `show`, `hide` (also unpins), `pin` (also shows; pins keep their order), `unpin`.

Response **200**: the same object as `GET`. Errors: `400 bad_request` (not lists of names, or more than 2000 in one),
`400 unknown_folder`. The body may be up to 1 MiB (the first-time choice names every folder in use in one request).
A folder made with `POST create` starts shown; every other new folder starts hidden (not in `shown`) once the view
is configured. The file is `folder-prefs.json` in the agent's config folder, written atomically, mode 0600.
A client without the `folder_prefs` feature shows every folder and offers no Hide, Show or pin.

### `GET /api/v1/logs`, `POST /api/v1/logs` (additive; feature `logs`)

The agent's own log (the journal of its user units `claude-rc-web` and `claude-rc-autostart`) sent to Grafana Loki's
push API, as streams labelled `{service="claude-rc", host="<short hostname>", unit="claude-rc-web"|"claude-rc-autostart"}`.
Off until a client sets it up. Lines are scrubbed first: logins and email addresses become `<login>`, `token=`,
`password:`, `Bearer …` and similar values `<redacted>`, and long hex strings (secrets, signatures) `<hex>`. The
agent checks every 60 s, sends up to 1000 lines a round, and keeps its journal position (in its cache folder) until
Loki takes the lines, so an outage delays lines rather than losing them; a refused push (4xx other than 429) is
skipped so it can't stall shipping. With no saved position it starts 30 minutes back.

`GET` answers `{"configured": true, "url": "https://logs-prod-000.grafana.net", "user": "123456", "tokenSet": true,
"lastPush": 1765400000, "lastError": null, "shipped": 120}`. The token is never returned. `lastPush` (epoch seconds,
or `null`) and `shipped` (lines since the agent started) count accepted pushes; `lastError` is a fixed sentence such
as `"Loki refused the user or token (401)"`, or `null`.

`POST` takes `{"url": "https://logs-prod-000.grafana.net", "user": "123456", "token": "glc_…"}` (`user` empty sends
the token as a bearer token; a blank or missing `token` keeps the saved one) or `{"clear": true}` to turn it off.
`url` must be `https://` (plain `http://` only to the PC itself), without credentials, query or fragment. Saving
sends right away, and the response (**200**, the same object as `GET`) already says whether Loki took the lines.
Errors: `400 bad_url`, `400 bad_user`, `400 bad_token` (also when no token was ever given). Kept in `loki.json` in
the agent's config folder, mode 0600.

### `GET /api/v1/update`

Asks GitHub for the newest `linux-agent-v*` release (from the releases list, never
`releases/latest`, which is the Android app's):

```json
{"current": "1.0.0", "latest": "1.1.0", "tag": "linux-agent-v1.1.0", "available": true}
```

`latest`/`tag` are `null` when there's no agent release. **502** `update_failed` if GitHub can't be
reached.

### `POST /api/v1/update`

Body `{}`. Downloads `benchyard-agent-<version>.tar.gz` (or, from a release with only the old name, `claude-control-<version>.tar.gz`) and `SHA256SUMS` from that release, checks
the hash, unpacks into `~/.local/share/claude-control/<version>/`, points `current` at it (the
version before stays as `previous`, for `benchyard-agent rollback`), and restarts the agent about two
seconds after answering. Remote Control sessions keep running.

```json
{"from": "1.0.0", "to": "1.1.0", "updated": true, "restarting": true,
 "output": "Updated 1.0.0 -> 1.1.0; the agent restarts in a few seconds."}
```

`updated: false` when already on the newest. **502** `update_failed` when it can't download or
verify (nothing changes); **409** `busy` while another update runs.

## In-app chats (agent 1.2.0+, feature `chat`)

In-app chats (this app chats with Claude Code directly) run next to Remote Control (1.4.0+, feature `sessions`):
a folder can have Remote Control running (the Claude apps drive it) and several in-app chats, each its own Claude
conversation, so two Claudes never write one conversation (they share the folder's files, like two terminals).
Remote Control (re)started by the agent starts a new conversation when the folder's newest one belongs to an in-app
chat. Before 1.4.0 a folder ran one or the other (`POST mode`). In-app, the agent runs a headless Claude Code
(`claude -p`, stream-json) per chat in its own process (`rc-web/chat_runner.py`, in a systemd user scope), so a
chat keeps going while the agent restarts or updates, and its history lives on the PC
(`~/.cache/claude-rc/chats/<id>/`). Claude's permission questions come to the app (Allow once / Deny). Each chat
has a permission mode the app picks (1.3.0+, like the Claude app's mode sheet); model and effort stay whatever the
user's Claude settings say.

A chat's runner keeps the code it started with, so after the agent updates, chats opened before still run the old
version's runner. The agent moves each to its current code (agents after 1.6.5): at once if the runner is idle (no turn running
or queued, no open permission question, no background task, no turn Claude started by itself in progress), else the
moment it becomes idle; it never restarts one while Claude works, since that would end the turn and Claude's
background helpers. It checks on the next request to the chat and right after the agent starts. The conversation
carries on (`claude --resume`, as after a wake); the chat logs `status` `stopped`, `ready`, then `updated`. A
request the old runner can't do yet gets **409** `runner_outdated` ("This chat is still on older code and will
update when Claude finishes the current task.") until then: show that message; never a bare "unknown op".

### `POST /api/v1/mode` (the older either/or mode; 1.4.0+ clients don't use it)

```json
{"folder": "myproject", "mode": "app"}
```

- `app`: stops Remote Control (`benchyard-agent start` then refuses this folder with exit code 4) and marks the folder
  in-app. Needs `trusted`, otherwise **409** `not_trusted`.
- `rc`: stops the folder's chats, unmarks it, and starts Remote Control, which continues the newest conversation
  (the in-app one), so switching keeps the conversation.

Response **200**: `{"code": <exit code of the agent command>, "output": "…", "status": <folder status>}`. **400**
`unknown_folder` / `bad_request`.

### `GET /api/v1/chats?folder=myproject`

`{"chats": [<chat>…]}`, newest first (all folders without `folder`). A chat:

```json
{"id": "0123456789abcdef", "folder": "myproject", "session": "<conversation uuid>", "title": "first words of the first message",
 "created": 1700000000, "updated": 1700000100, "lastUsed": 1700000100, "continued": true, "permissionMode": "default",
 "archived": false, "movedToRemoteControl": false, "running": true, "busy": false, "helpers": 0}
```

`continued`: it carries on a conversation that existed before (e.g. the Remote Control one). `lastUsed` (1.4.0+):
when the app last opened it or sent to it (Claude's own events don't count). `running`: its
runner is up (it sleeps after 20 idle minutes and wakes with the next message, same conversation). `busy`:
Claude is working on a turn. `permissionMode` (1.3.0+): the mode Claude is in, see `chat/permission_mode`.
`session` (1.5.0+): its conversation's id (as in `GET sessions`). `archived` (1.5.0+): its conversation is archived (`sessions/archive`). `movedToRemoteControl` (1.5.0+): it was
moved to Remote Control (`sessions/remote_control`) and isn't opened in the app since.

### `POST /api/v1/chat/start`

`{"folder": "myproject", "new": false}` → **200** `{"chat": <chat>}` with its runner started (and marked used).
At most one of:

- nothing: the chat used last (`lastUsed`; 1.5.0+ leaves out archived ones and ones moved to Remote Control); the very first chat in a folder continues the folder's newest Claude
  conversation, unless Remote Control is running there (then a new one). Archived conversations are never
  continued this way: with only archived ones left, a new conversation starts (the apps ask first).
- `"new": true`: a new conversation, next to the others.
- `"chat": "<id>"` (1.4.0+): that chat; **404** `unknown_chat` if it doesn't exist or belongs to another folder.
- `"session": "<conversation uuid>"` (1.4.0+): a conversation of the folder from `GET sessions`: its chat, or a new
  chat resuming it (`claude --resume`). **404** `unknown_session`; **409** `remote_control_session` when it is the
  newest conversation and Remote Control is running (it is probably Remote Control's): ask, then `takeOver`.
  1.5.0+: also **409** `remote_control_session` for the conversation Remote Control was moved to, by `chat` or
  `session`, while Remote Control runs.
- `"takeOver": true` (1.4.0+, may come with `session`): stops the folder's Remote Control first, then continues
  `session` or the folder's newest conversation here (the older "move into the app").

Opening an archived conversation unarchives it. At 4 running chats the longest-unused idle one is put to sleep
first (it wakes with its next message); **429** `too_many_chats` only when all 4 are working. **409**
`not_trusted`; before 1.4.0 **409** `not_in_app`.

### `GET /api/v1/sessions?folder=myproject` (1.4.0+, feature `sessions`)

Every Claude conversation in the folder, newest first, at most 200: what `claude --resume` lists there (Remote
Control, terminal and in-app ones), plus in-app chats with no conversation file yet. `&archived=1`: only the
archived ones.

```json
{"sessions": [{"session": "<uuid>", "title": "Fix the login bug", "updated": 1700000100, "archived": false,
               "chat": "0123456789abcdef", "running": true, "busy": false}]}
```

`title`: the conversation's custom title (its latest rename: `sessions/rename` or Claude's `/rename`), else an
in-app chat's title (a name given before its conversation existed, else its first prompt), else the
conversation's summary title or first prompt. Chats' `title` follows the same rule.
`chat`: the in-app chat on it, or `null`. Open one with `chat/start` and `session`. `remoteControl` (1.5.0+):
Remote Control is running on it (it was moved there with `sessions/remote_control`); open it with `takeOver`.

### `GET /api/v1/sessions/state` (additive, no version bump; feature `session_state`)

Which live Claude Code sessions on this PC (Remote Control, terminal; read from `~/.claude` rosters and the tail of
each transcript) need you. Separate from `GET sessions` above, which lists one folder's conversations.

```json
{"sessions": [{"sessionId": "<uuid>", "folder": "myproject", "name": "Fix the login bug", "state": "needs_you",
               "reason": "permission", "question": "Bash: npm test", "waitingSince": 1700000100.0}]}
```

`state`: `needs_you`, `working`, `idle` or `gone` (the process ended; listed while its roster file remains).
`reason` (only when `needs_you`, else `null`): `permission` (a permission or other dialog), `question` (the CLI asked
something, or its last message ended in a question), `input` (waiting, no more detail; treat unknown values as
`input`). `question`: the pending tool (`Bash: npm test`) or the question's text, one line, at most 600
characters, else `null`. `waitingSince`: epoch seconds, else `null`. `folder`: the listed folder the session's
working directory is in, or `null`. Needs-you sessions come first, longest-waiting first; at most 100 entries.
With feature `runs`, builds are listed too, with `run` (the run's id) and `folder` null: `working`; `needs_you` while a
permission question waits (`permission`) or after the build failed, timed out or was cut off (`input`, until dismissed);
`idle` for a day once done. Their answer is given in the run, not in the Claude app.

### `POST /api/v1/sessions/archive` (1.4.0+)

`{"folder": "myproject", "session": "<uuid>", "archived": true}` hides a conversation from the sessions list
(`false` brings it back). Nothing is deleted. Archiving also stops what runs the conversation on the PC (additive):

- an idle in-app chat on it is put to sleep; **409** `busy` while Claude is working in it;
- Remote Control running it: **409** `remote_control_session` unless the request has `"stopRemoteControl": true`,
  because stopping it ends Remote Control for the whole folder (the apps ask first). With it, Remote Control is stopped,
  no longer continues the conversation on restarts, and the answer has `"stoppedRemoteControl": true`. Remote Control
  runs a conversation when a live Remote Control process (or a child of its server) names it in `~/.claude/sessions`;
  with no live process naming it, the conversation it was moved to (`sessions/remote_control`), else the folder's
  newest one, while Remote Control is running;
- a `claude` open on it in a terminal is left alone (it's someone's window on the PC): `"openInTerminal": true`.

**200** `{"ok": true, "archived": true}` (plus the fields above), **400** `bad_request`, **404** `unknown_session`.
Remote Control started later never continues an archived conversation: with the newest one archived it starts a new one.

A conversation ended or archived in the Claude app is archived here too (additive): Claude Code then writes a
`system` entry "Remote Control disconnected … (code 4090)" into its transcript. `GET sessions` archives such a
conversation once per time it happened (opening it again in the app keeps it open), and a folder's status read
stops Remote Control and lets go of the conversation it was moved to. A message written in it after that entry
means it goes on.

### `POST /api/v1/sessions/rename` (1.6.0+, feature `rename_session`)

`{"folder": "myproject", "session": "<uuid>", "title": "Tailscale setup"}` names a conversation. The name is
appended to Claude's transcript as a `custom-title` entry, as Claude Code's `/rename` does, so `claude --resume`
and Remote Control show it too; an in-app chat whose conversation doesn't exist yet keeps it until it does. Works
while Claude is working. `title`: 1 to 80 characters after runs of whitespace become one space, no control
characters. **200** `{"ok": true, "title": "Tailscale setup"}`, **400** `bad_title`, **404** `unknown_session`.

### `POST /api/v1/sessions/remote_control` (1.5.0+, feature `move_to_remote_control`)

`{"folder": "myproject", "session": "<uuid>"}`: Remote Control continues this conversation
(`claude --resume <uuid> --remote-control`), so it goes on in the Claude app. Its in-app chat is put to sleep and
lets go of it (`movedToRemoteControl`); Remote Control already running in the folder is stopped first; an archived
conversation is unarchived. Restarts of Remote Control keep continuing it until an in-app chat takes it back
(`chat/start` with `takeOver`) or a new Remote Control session is started. **200** like `POST action` (`code`,
`output`, `status`), **404** `unknown_session`, **409** `empty_session` (no message in it yet) or `busy`.

### `POST /api/v1/chat/send`

```json
{"chat": "0123456789abcdef", "id": "<client message id>", "text": "Hi, hello, can you hear me?",
 "voice": true, "files": ["<fileId>"]}
```

- `id`: 8–64 of `[A-Za-z0-9_-]`, made by the phone once per message. Sending the same `id` again (a retry after
  a lost answer) is a no-op answered `{"ok": true, "duplicate": true}`.
- `voice`: the user is speaking (driving). The agent starts the message for Claude with a mode line asking for
  `<spoken>one or two short plain sentences</spoken>` first, details after; `false` asks for a normal typed
  answer. It's per message, so a chat can switch between speaking and typing at any time.
- `files`: up to 10 uploaded file ids. Images (PNG, JPEG, GIF, WebP up to 3.75 MB) go to Claude inline; every
  file is also named by its path on the PC, so Claude opens or processes it with its tools like a file dropped
  into the CLI. With ffmpeg / whisper.cpp on the PC, audio and video also get frames and a transcript.
- `text` at most 100 000 characters; empty only with files.

**200** `{"ok": true, "duplicate": false, "seq": 12}`. Messages sent while Claude works are queued in order.
**400** `bad_request` / `unknown_file`, **409** `not_in_app` (before 1.4.0) / `runner_outdated`, **429** `too_many_chats`, **503** `runner_failed`,
**507** `chat_full` (50 MB of history: start a new chat).

### `GET /api/v1/chat/events?chat=<id>&after=<seq>&wait=<s>[&pn=<n>&pl=<len>]`

The chat's events with `seq` > `after` (at most 500; `more: true` when there are more). With nothing new it
waits up to `wait` seconds (0–25) for an event, or for the reply being typed to change (`pn`/`pl`: the `n` and
text length of the `partial` the caller already shows).

```json
{"events": [<event>…], "last": 14, "more": false,
 "partial": {"n": 3, "text": "Claude's reply so far"}, "chat": <chat>}
```

Every event has `seq`, `t` (Unix time, fractional) and `type`:

| `type` | Fields | Means |
| --- | --- | --- |
| `user` | `id`, `text`, `voice`, `files` [{`fileId`, `name`, `size`, `mime`}], `reaction`?, `emoji`?, `target`? | a message the agent accepted; `reaction: true` (1.6.3+) when it is an answer reaction (`chat/react`) handed to Claude, with its `emoji` and `target` (the reacted message's `seq`): show it as a small "👍 reacted" line, not a bubble |
| `assistant` | `text` | a finished block of Claude's reply (may hold `<spoken>…</spoken>`) |
| `tool` | `id`, `name`, `summary` | Claude used a tool (`summary`: one line, e.g. `Bash: npm test`) |
| `tool_done` | `id`, `error` | that tool finished |
| `permission` | `id`, `tool`, `summary`, `detail` | Claude asks to use a tool; answer with `chat/permission` |
| `permission_answer` | `id`, `allow`, `auto`? | answered (`auto`: denied because the turn was stopped) |
| `file` | `fileId`, `name`, `size`, `mime`, `caption` | Claude shared a file; download with `GET /api/v1/file` |
| `turn_end` | `ok`, `interrupted`, `error`?, `woke`?, `folded`? | Claude finished (or was stopped, or failed). There is one per `user` event, so counting them tells whether Claude is still working. `woke: true` (1.6.4+): a turn Claude started by itself (a background task finished, a helper agent handed back its report); it answers no `user` message. `folded: true` (agents after 1.6.8): this message was taken into the turn that just ended (a message sent while Claude works can be answered in the running turn) or dropped when that turn was stopped; it has no reply of its own, so show nothing for it (`ok: true`) |
| `background` | `count`, `tasks` [description] | (1.6.4+) the background agents/commands Claude has running changed; `tasks` lists the top-level ones |
| `helper` | `id`, `tool`, `kind`, `description`, `state`, `step`, `tools`, `started`, `ended`, `summary` | (feature `helpers`) a helper Claude started (an agent, or a background command) started, moved on to a new step or ended; the newest event for an `id` is its state now (see "Helpers") |
| `status` | `state`: `ready`, `starting`, `idle`, `asleep`, `stopped`, `updated`; `version`?, `from`? | the runner or Claude started or stopped. `updated` (agents after 1.6.5): the agent restarted this chat's runner on its new code (`version`; `from`: the version it ran, when that runner said) |
| `reaction` | `target`, `emoji`, `answer` | (1.6.3+) the user reacted to the assistant event `target` (its `seq`) with `emoji`, replacing any reaction before; `emoji: null` removed it. `answer`: it was handed to Claude as a turn (a `user` event with `reaction: true` follows) |
| `compact` | `state`: `running`, `done`, `failed`; `before`, `after`?, `error`? | (feature `auto_compact`) the agent is compacting the conversation (Claude Code's `/compact`) to keep turns fast, see below. `before`: tokens of the conversation before; `after` (`done`): Claude Code's count of the summary that replaces it (Claude's system prompt and tools not counted); `error` (`failed`): why not. Show `done` as a small muted line, e.g. "Summarized to stay fast (180k → 22k)" |
| `mode` | `mode`, `requested`? | the permission mode changed (1.3.0+): picked in the app, or by Claude (leaving plan mode); `requested` when Claude is in another mode than asked (e.g. `auto` isn't available, so `default`) |

Unknown types and fields: ignore. History is kept until the chat is deleted.

`history: true` (1.5.0+) marks events taken from Claude Code's own record of the conversation: when a chat opens on
a conversation that began elsewhere (Remote Control, a terminal), its turns so far; when a chat comes back from
Remote Control, the turns it had there. They carry Claude's times in `t`, each prompt's turn ends with a
`turn_end`, and their `user` ids are not ones the app sent.

Compaction (feature `auto_compact`): every turn re-reads the whole conversation, so a chat that has gone on for hours
takes a minute before its first word, long before Claude Code compacts by itself (near the full context window).
The runner therefore notes, after each turn, how many tokens Claude read in the turn's last API call (input plus
cache read plus cache creation). Past `CHAT_COMPACT_TOKENS` (default 60000; `0` turns it off) and once the chat has
been quiet for `CHAT_COMPACT_IDLE_SECONDS` (default 90: voice chats have long pauses) with no turn running, nothing queued, no open permission
question and no background agents or commands (those would die if Claude had to restart), it sends Claude
`/compact`, asking it to keep decisions, open branches/PRs, the user's rules and running or queued work. That logs
`compact` `running`, then `done` (or `failed`). The compaction answers no message: it has **no `turn_end`**, its
summary isn't shown, and the chat is `busy` while it runs. Messages sent meanwhile wait in the agent and go to Claude
as soon as it is done, each with its own `turn_end`. After a compaction, or a failed one, the conversation has to grow by half the threshold
before the next.

### Helpers (feature `helpers`)

Claude can hand work to helpers: agents (the Agent tool, often in the background) and background commands. The
runner follows each from Claude Code's task messages and logs a `helper` event when it starts, when it moves on to a
new step (at most every 5 seconds per helper) and when it ends. Fields: `id` (Claude Code's task id, 1-80 of
`A-Za-z0-9_-`), `tool` (the id of the `tool` event that started it, e.g. its Agent call, or `null`), `kind` (`agent`,
`command` or `task`), `description` (one line), `state` (`running`, `completed`, `failed`, `stopped`), `step` (what it
is doing now, one line such as `Bash: go test ./...`, or empty), `tools` (tool calls so far), `started` and `ended`
(Unix seconds; `ended` is `null` while running) and `summary` (its final words, one line, at most 600 characters, or
empty). Helpers run inside Claude's process: when Claude or the runner stops, running ones end as `stopped`. A
helper's own messages never become chat events.

#### `GET /api/v1/chat/helper?chat=<id>&helper=<id>[&after=<n>]`

```json
{"helper": {"id": "a1b2c3", "state": "running", "step": "Bash: go test ./...", …},
 "lines": [{"n": 1, "t": 1700000100.2, "kind": "tool", "text": "Bash: go test ./..."},
           {"n": 2, "t": 1700000160.0, "kind": "text", "text": "All 42 tests pass."}],
 "last": 2, "more": false}
```

One helper's state (as its newest `helper` event) and its log lines after line `after` (at most 500; `more`: there are
more). `kind`: `tool` (a tool it used, one line), `text` (what it wrote, at most 2000 characters) or `error` (a tool
that failed and why). The log comes from Claude Code's own record of the helper when there is one, else from the
helper's messages the runner kept. An app polls it while the log is open and the helper runs. Errors: 400
`bad_request`, 404 `unknown_chat` or `unknown_helper` (the chat keeps its 50 newest finished helpers).

### `POST /api/v1/chat/interrupt`, `/stop`, `/delete`

`{"chat": "<id>"}`. `interrupt` stops the current turn (and queued messages; open permission questions are
denied); Claude keeps the conversation. Background agents and commands keep running (agents after 1.6.8) and report
in a `woke` turn when done; a turn Claude doesn't stop within a few seconds is ended by restarting Claude, unless
background work is running, which would die with it: then the turn is just marked ended (`interrupted`). `stop` ends the runner (the next message starts it again). `delete`
removes the chat and its files from the PC. **200** `{"ok": true}`.

### `POST /api/v1/chat/react` (1.6.3+, feature `reactions`)

```json
{"chat": "0123456789abcdef", "seq": 12, "emoji": "👍"}
```

An emoji on one of Claude's messages (`seq` of an `assistant` event in the chat), like a messaging app's long-press
reactions. `emoji` is one of `👍` `❤️` `✅` `😂` `🙏` `🚀` `👎` (a bare `❤` counts as `❤️`), or `null` to remove the
reaction. One reaction per message: a new one replaces it; the same one again changes nothing. Every reaction
(and removal) is logged as a `reaction` event, so every phone shows it.

What Claude sees:

- **Answer** (`answer: true`): `👍` or `👎` on Claude's *latest* message, with no turn running, nothing queued and
  nothing said since it. It goes to Claude at once as a typed user message (mode line, `voice: false`), logged as a
  `user` event with `reaction: true`: `[Reaction] 👍 on your message: "<the first 200 characters of it>"`. 👍 means
  yes / go ahead to what that message asked, 👎 means no; Claude's system prompt says it approves only that quoted
  message's question.
- **Silent** (every other reaction, or `👍`/`👎` on an older message or while Claude works): no turn. Reactions
  Claude hasn't heard about yet go before the user's next message (an answer reaction counts) as one line, e.g.
  `[Reactions since your last turn: ✅ on "…", ❤️ on "…"]`; replacing or removing one before then changes that line.
  Removing a reaction Claude was already told about is shown in the app only.

A reaction only ever points at the message it is on, so a 👍 on an old message never approves anything newer.
**200** `{"ok": true, "answer": true, "seq": 15}` (`seq`: the `reaction` event's; `null` when nothing changed).
**400** `bad_request` (emoji not in the list, `seq` not a number, `emoji` missing), **404** `unknown_chat` /
`unknown_message` (`seq` isn't one of Claude's messages in this chat), **409** `runner_outdated` (the chat's runner
is on older code that can't react and Claude is working: it updates once Claude is done), **503** `runner_failed`.

### `POST /api/v1/chat/permission`

`{"chat": "<id>", "id": "<permission id>", "allow": true}`: Allow once (`true`) or Deny. The first answer wins
(from any phone); later ones get **409** `already_answered`.

### `POST /api/v1/chat/permission_mode` (1.3.0+, feature `permission_mode`)

`{"chat": "<id>", "mode": "acceptEdits"}` sets the chat's permission mode, the four the Claude app offers:

| `mode` | Claude app | Means |
| --- | --- | --- |
| `default` | Manual | ask before making changes |
| `acceptEdits` | Accept edits | file edits go through without asking |
| `plan` | Plan | make a plan before changing anything |
| `auto` | Auto | Claude decides what needs asking (needs an account and model that offer it) |

Nothing else is accepted (**400** `bad_request`): never `bypassPermissions` or `dontAsk`, which skip the checks.
A running Claude switches at once (stream-json `set_permission_mode`), even mid-turn; one that can't is restarted
in the new mode once its turn ends, resuming the conversation. A stopped one starts in it with the next message.
The change shows as a `mode` event. **200** `{"ok": true, "mode": "acceptEdits"}`, **409** `not_in_app` (before 1.4.0) /
`runner_outdated`, **429** `too_many_chats`, **503** `runner_failed`.

### `POST /api/v1/upload?chat=<id>&upload=<uploadId>&name=<name>&offset=<n>&total=<bytes>`

The raw bytes of one chunk (`Content-Type: application/octet-stream`, at most 4 MiB, signed like any body).
`upload` is 32 lowercase hex characters the phone picks per file; it becomes the `fileId`. Chunks go in order:
**200** `{"received": <bytes so far>, "done": false}`, and for the last one
`{"received": …, "done": true, "file": {"fileId", "name", "size", "mime"}}`. A chunk at an offset other than
`received` gets **409** `wrong_offset` with `received`, so a phone resumes after a lost answer without
duplicating bytes; a finished upload answers `done` again. Files up to 200 MB; **413** `too_large`,
**507** `disk_full` (2 GB per chat, 10 GB for all chats, or under 1 GB free on the disk).

### `GET /api/v1/file?chat=<id>&file=<fileId>`

The file's bytes, with its `Content-Type` and `Content-Disposition`. Honours `Range: bytes=…` (**206**, or
**416** outside the file). **404** `unknown_file`.

## Memory (feature `memory`)

The assistant's long-term memory: plain Markdown files, one fact per file, in `~/.local/share/claude-control/memory/`,
in Claude Code's own memory format so a Claude session can read the folder natively. Each file is
`---`, `name: <name>`, `description: <one line>`, `metadata:` with `  type: <type>`, `---`, then the body.
`MEMORY.md` holds one `- [<name>](<name>.md) — <description>` line per memory and is rewritten from the files after
every change, so it always matches them. Additive: no `API_VERSION` bump. All calls are signed; `PUT` and `DELETE`
need `X-Requested-With: claude-rc-web` like `POST`. A client shows memory only when `features` holds `memory`.

A memory is `{"name", "description", "type", "size", "updated"}` (`updated` is epoch seconds; `body` is added when
one is read, added or edited).

- `name`: a kebab-case slug, `[a-z0-9]` words joined by single dashes, at most 60 characters. It is the file name
  and the only identifier; anything else is **400** `bad_request`.
- `description`: one line (whitespace is collapsed), 1 to 240 characters.
- `type`: `user`, `feedback`, `project` or `reference`.
- `body`: Markdown, at most 16 KiB (**413** `too_large`). At most 500 memories (**409** `too_many`).

### `GET /api/v1/memory[?name=<name>]`

Without `name`: `{"memories": [<memory>…]}` sorted by name. With it: `{"memory": <memory with body>}`;
**404** `unknown_memory`.

### `POST /api/v1/memory`

`{"name": "tea-preference", "description": "Prefers green tea", "type": "user", "body": "Likes it without sugar."}`
adds a memory: **201** `{"memory": <memory with body>}`, **409** `exists` when the name is taken.

### `PUT /api/v1/memory`

The same body replaces an existing memory wholesale: **200** `{"memory": …}`, **404** `unknown_memory`.

### `DELETE /api/v1/memory?name=<name>`

**200** `{"ok": true}`, **404** `unknown_memory`. The query is part of the signed path.

## Search (feature `search`)

### `GET /api/v1/search?q=<text>`

Additive, no `API_VERSION` bump. Signed like every `GET` (the query is part of the signed path). Finds `q`
(2 to 100 characters after whitespace is collapsed; otherwise **400** `bad_request`) as literal, case-insensitive
text, never a pattern, in the prose of Claude conversation transcripts of the listed folders and in memory notes:

```json
{"chats": [{"folder": "myproject", "session": "<id>", "title": "...", "updated": 1700000000,
            "snippets": ["...up to 3 short excerpts..."]}],
 "notes": [{"name": "tea-preference", "description": "...", "type": "user", "updated": 1700000000,
            "snippet": "..."}],
 "partial": false, "reason": null, "scannedFiles": 12}
```

Chats are newest first (at most 30), notes by name (at most 30). Snippets are one line, at most about 160
characters. The scan is bounded (400 transcripts newest first, 64 MiB, 4 s, 30 hits per source); when a bound
stopped it, `partial` is true and `reason` is `files`, `bytes`, `time` or `results`. Symlinks are never followed
and nothing outside the listed folders' transcript directories and the memory folder is read. The agent does not
log the query. A chat result opens with `folder` + `session`; a note with `name`. Clients show search only when
`features` holds `search`.

## No web page

The agent serves no HTML and has no unsigned endpoints: anything outside `/api/v1/` is **404**
`not_found` (after the Tailscale owner check). The old browser page (`/`, `/api/folders`,
`/api/action`, `/api/create`) was removed once the app covered every action.

## Home assistant (features `assistant`, `quick_question`)

Two reserved folders for in-app chats, next to the project folders. Their names start with a dot, so no project
folder can have them, and `GET /api/v1/folders` doesn't list them. They work with `chat/start`, every other `chat/…`
call, `upload`, `file`, `sessions`, `sessions/rename` and `sessions/archive`; `action`, `mode` and
`sessions/remote_control` answer `unknown_folder`. They don't count towards the 4 running chats. A client shows Home
only with `assistant` in `features`, and quick questions only with `quick_question`. Additive: no `API_VERSION` bump.

- **`.assistant`** (Home) runs in `~/assistant` (`RC_ASSISTANT_DIR`), which the agent makes when it starts: `CLAUDE.md`
  (persona, memory, the safety rule) and `connections.json`, written only when missing. `chat/start` without a target
  opens the chat used last, across agent restarts. Claude starts with the first message, so an idle Home costs
  nothing. The agent's own folder needs no trust question; a folder that was already there with other files does:
  **409** `assistant_unavailable`.
- **`.quick`** is the quick-question lane: every `chat/start` without `chat` is a new conversation given only the
  question and the memory index (names and descriptions), with no tools, MCP servers or project files. The newest 20
  are kept. `session` and `takeOver` are refused (**400**); **429** `too_many_chats` while 3 are being answered.

Home's MCP servers come only from `connections.json` (Claude Code's `mcpServers` format, `--strict-mcp-config`, kept at
mode 0600). An entry Claude Code would refuse is left out and reported; a missing or malformed file loads none. An
edited file is used from the next message sent while the chat is idle.

### `GET /api/v1/assistant`

```json
{"folder": ".assistant", "quickFolder": ".quick", "error": null, "connectionsError": null, "checked": 1764950000,
 "connections": [{"name": "calendar", "state": "started", "error": null},
                 {"name": "notes", "state": "failed", "error": "Its command wasn't found on this PC."}]}
```

- `error`: why Home can't be opened, or null. `connectionsError`: what is wrong with `connections.json`, or null.
- `state`: `not_started` (Claude hasn't started Home since the file changed), `starting`, `started` or `failed`, as of
  the last time Claude started in a Home chat; `checked` (epoch seconds) is when that was last read, or null.
- Every `error` is one of the agent's own fixed sentences. Commands, args, env, headers, URLs, tokens and the servers'
  own messages are never returned or logged.

## Specs and runs (feature `runs`)

A spec is `docs/specs/YYYY-MM-DD-<topic>-design.md` in a listed folder (lowercase topic, UTF-8, at most 128 KB, the newest
50 per folder; the Home assistant writes them there, after asking the user, one question at a time, whatever the
build would otherwise have to guess: a build asks no questions). The user reads one in the app, approves its exact text, and starts
a build with a tap. A build is one Claude working in its own git worktree, `<project>/.claude/worktrees/run-…`, on a new
branch `claude-run/…` from the checkout's current commit. Claude commits there and can't push, merge or open a pull
request; once it has ended, the agent itself pushes a cleanly finished build's branch (see "Pushing a finished build").
The agent never deletes the worktree or the branch, here or on GitHub. Additive: no `API_VERSION` bump.

Folders and specs are given by name, never as a path, and no symlink below the folder is followed. Approving and starting
work only with a paired device's signature, as every call here; Claude has no tool for either. Errors: **400**
`unknown_folder`, `bad_spec`, `bad_request`; **404** `unknown_spec`, `unknown_run`; **503** `store_failed`.

### `GET /api/v1/specs[?folder=myproject&spec=<name>]`

`{"specs": [{"folder": "myproject", "spec": "2026-01-31-dark-mode-design.md", "title": "Dark mode", "hash": "<sha256>",
"state": "new", "problem": null, "push": true, "lastRun": {"id": "<id>", "status": "done"}}]}`, newest first; with `folder` and `spec`,
`{"spec": {…, "text": "# Dark mode…"}}`. `state`: `new`, `approved`, or `changed` (edited after it was approved: it must be
approved again). `problem`: why it can't be approved (characters that don't show on screen, not UTF-8, empty), or null.
`push`: the project's "Push finished builds" switch (on unless switched off; missing from older agents, which never push).
A client must show `text` as it is, not rendered: Markdown would hide comments and link targets.

### `POST /api/v1/specs/approve`

`{"folder": "myproject", "spec": "<name>", "hash": "<the hash of the text shown>"}`. **200** `{"spec": {…}}`; **409**
`spec_changed` when the file says something else by now, `spec_unreadable` when it has a `problem`.

### `POST /api/v1/specs/settings`

`{"folder": "myproject", "push": false}` and nothing else: a project's build settings, kept in the agent's run store by
the project's path. **200** `{"settings": {"folder": "myproject", "push": false}}`; **400** `unknown_folder`, `bad_request`.

### `POST /api/v1/runs`

`{"folder": "myproject", "spec": "<name>"}` and nothing else. **201** `{"run": {…}}`; **409** `not_approved`,
`spec_changed`, `not_trusted`, `not_git`, `no_commits`, or `busy` (one build at a time). The build gets the approved text
itself, so a later edit of the file doesn't reach it.

### `GET /api/v1/runs`, `GET /api/v1/runs/<id>[?after=<seq>]`

`{"runs": […]}`, newest first (the last 50), and `{"run": {…}, "events": [{"seq": 7, "t": 1764950000.1, "type": "tool",
"text": "Bash: npm test"}], "more": false}` with the events after `after` (at most 500 a page and 1000 a run, the newest).

```json
{"id": "<16 hex>", "folder": "myproject", "spec": "<name>", "title": "Dark mode", "status": "running", "group": "active",
 "error": null, "summary": "Claude's last message", "branch": "claude-run/…", "worktree": ".claude/worktrees/run-…",
 "commits": null, "created": 1764950000.0, "ended": null, "done": 3, "total": 8,
 "tokens": {"input": 10, "output": 900, "cacheRead": 50000, "cacheWrite": 4000}, "push": null,
 "asks": [{"id": "<16 hex>", "tool": "Bash", "summary": "Bash: npm test", "detail": "{…}", "t": 1764950000.0}],
 "steps": [{"text": "Write the failing test", "done": true}], "permissionMode": "acceptEdits"}
```

- `status`: `running`, `done` (Claude finished and every checkbox of its plan is ticked), `failed`, `timed_out` (12 h, or
  `RC_RUN_TIMEOUT` seconds, at most a day), `interrupted` (cut off by a reboot or a kill) or `stopped` (by the user). An
  agent restart alone doesn't end a build: it runs in its own systemd scope, and the agent follows it again.
- `group`: `active`, `attention` (failed, timed out or interrupted, until dismissed) or `history`.
- `done`/`total` and `steps` (at most 200) are the checkboxes in the plan file Claude keeps in the worktree.
- `push`: null unless the run ended `done`, then what became of its push (below).
- `steps` and `permissionMode` (while running) only in the single run. Event `type`s: `assistant`, `tool`, `permission`,
  `permission_answer`, `mode`, `error`; skip others.

### `POST /api/v1/runs/<id>/stop`, `/dismiss`, `/permission`, `/permission_mode`

`stop` ends Claude. `dismiss` moves an ended run from `attention` to `history`. `permission` (`{"id": "<ask id>", "allow":
true}`) and `permission_mode` (`{"mode": "auto"}`) work as `chat/permission` and `chat/permission_mode`, with the same four
modes; a build starts in `acceptEdits`. The first three answer **200** `{"run": {…}}`; **409** `already_answered`,
`not_running`, `busy` (dismissing a running one). A build's chat can't be reached through `chat/…`.

### Pushing a finished build

When a run ends `done` (Claude has ended by then), the agent pushes its branch if the project's `push` switch is on, every
checkbox of the plan is ticked, the branch has a commit beyond the one it started from, the worktree has no uncommitted
changes and the project has a remote `origin`. When the user's checkout has `pve-runners/scripts/privacy-scan.sh`, that
script first scans the files the branch changes (deleted ones left out); a finding stops the push. The push is exactly
`git push -u origin <run branch>` in the run's worktree, with the PC's own git credentials and git hooks off: never another
branch, never forced, never a merge or a pull request, and no GitHub API. The scan only stops it for findings the branch
adds: one the same file already had at the start commit (a known false positive) doesn't count. The agent notes git's
settings (every scope, `branch.*` left out) before Claude starts, and doesn't push when they changed during the build, so
a remote, `insteadOf`, hooks path or similar that Claude set can't redirect the push or run with the PC's credentials.
The push takes no lock: until its result is in, the run stays `running` (Stop does nothing then). Runs that end `failed`, `timed_out`, `interrupted` or
`stopped` are never pushed, and a push failing never changes a run's status.

```json
"push": {"result": "pushed", "reason": null, "message": "Pushed", "detail": null,
         "url": "https://github.com/example-org/example-repo/compare/claude-run/…?expand=1"}
```

- `result`: `pushed`, `not_pushed` or `push_failed`. `message`: one line to show as it is.
- `reason` (`not_pushed` only): `switched_off`, `unticked`, `no_commits`, `uncommitted`, `no_origin`, `git_settings` or
  `privacy_scan`.
- `detail`: the privacy scan's output (`privacy_scan`) or git's error (`push_failed`, any `user:token@` in a URL replaced
  by `***`), else null.
- `url` (`pushed` only): the GitHub page that compares the branch for a new pull request, when `origin` is on github.com
  (`git@github.com:owner/repo(.git)`, `https://github.com/owner/repo(.git)`); null for other hosts.

### `POST /api/v1/runs/<id>/push`

The user's "Push again" (after `push_failed`) or "Push" (after `switched_off`): the same checks and push, without the
switch. **200** `{"run": {…}}` with the new `push`; **409** `not_done` for a run that didn't end `done`, `pushing` while
another push of it is going on.
