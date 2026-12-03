# claude-rc agent API, version 1

The contract between the agent (`rc-web/server.py`) and the DellServerTools app
(`android/.../core/claude/ClaudeHostClient.kt`). Change both sides together, with tests on both.

## Transport and who may call

The agent listens on `127.0.0.1:8787` only (`RC_WEB_PORT`). `tailscale serve --http=8787` shares it
on the tailnet, so the app calls `http://<machine>:8787` (the MagicDNS name, e.g. `http://mypc:8787`).
Traffic is encrypted by Tailscale (WireGuard). Every request passes these checks, in order:

1. **Tailscale owner.** The peer must be `127.0.0.1`/`::1` (i.e. `tailscale serve`), and the
   `Tailscale-User-Login` header that `tailscale serve` adds must match this machine's Tailscale
   owner (or a login in `RC_WEB_ALLOW`, comma-separated), case-insensitively. Otherwise **403**.
2. **POSTs** need `X-Requested-With: claude-rc-web`, otherwise **400** `missing_header`, and a body
   of at most 4096 bytes, otherwise **413** `too_large`.
3. **Signature.** Every `/api/v1/` request except `POST /api/v1/pair` must be signed by a paired
   device (below), otherwise **401** (or **429** `busy`).

All bodies are JSON (`Content-Type: application/json`), UTF-8. Every error is
`{"error": "<human-readable message>", "code": "<token>"}`; the app switches on `code`.

## Pairing

On the PC, `claude-rc pair` prints a 6-digit code. It works once, for 5 minutes, and is burnt after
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
secrets, codes or signatures. `claude-rc devices list` shows them; `claude-rc devices revoke NAME`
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

One per subfolder of `~/repos` (or each `RC_WEB_ROOTS` entry), hidden folders excluded:

```json
{
  "name": "myproject",
  "path": "/home/me/repos/myproject",
  "health": "ok",
  "detail": "Connected · ~/repos/myproject",
  "autostart": true,
  "link": "https://claude.ai/code/session_…",
  "screen": "…last 1500 characters of its terminal…"
}
```

- `health`: `ok` (running, connected: the app shows **Online**), `waiting` (asking a question:
  **Input req**), `down` (anything else: **Offline**). Unknown values: treat as `down`.
- `link`: the session's claude.ai link (from the screen, or the session's log when Claude printed it as a terminal
  hyperlink), else `null`. Show it only when `ok`. A `https://claude.ai/code/session_…` link opens the running
  conversation; once every conversation in the folder has ended or been archived it is the folder's Remote Control
  link (`https://claude.ai/code?environment=…`), which starts a new one.
- `screen`: what's on its terminal now (empty when `down`).

### Defaults

`{"model": "claude-sonnet-5-5", "effort": "high"}`: what new sessions get from
`~/.claude/settings.json` (`"Claude's default"` / `"default"` when unset). Informational only;
the app never sets permission mode, model or effort.

## Endpoints

### `GET /api/v1/info`

```json
{"agentVersion": "1.0.0", "apiVersion": 1, "hostname": "mypc",
 "defaults": {"model": "Claude's default", "effort": "default"}, "user": "Me"}
```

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
- `sessions`: folders whose Remote Control is running in its systemd scope (one per `claude-rc start`), by
  folder `name`. `cpuPercent` is its share of the whole host, so it adds up with `host.cpuPercent`.
  `memoryBytes` is what the session holds (anonymous + kernel memory); `cacheBytes` is file cache it touched,
  which the kernel gives back under pressure. `ageSeconds`: since that session (re)started.
- `folders`: disk use of every folder, running or not, measured in the background at most every 5 minutes
  (`measuredAt`); a folder has no entry until its first measurement. `sizeBytes` is the folder plus any
  worktrees outside it (nothing counted twice). `worktrees` are the repository's linked git worktrees (not the
  folder itself): `path` relative to the folder when inside it (e.g. Claude's `.claude/worktrees/…`), else
  `~/…`; `branch` is `null` when detached; `prunable` means git lists it but its directory is gone (size 0).

### `POST /api/v1/action`

```json
{"folder": "myproject", "action": "start"}
```

| `action` | Extra field | Does |
| --- | --- | --- |
| `start` | | `claude-rc start` (idempotent; continues the last session when it can) |
| `stop` | | `claude-rc stop` |
| `restart` | | stop, then start |
| `log` | | last 40 lines of its output, in `output` |
| `autostart` | `"on": true\|false` | start this folder at boot, or not |
| `key` | `"key": "y"\|"n"\|"1"\|"2"\|"enter"` | types that answer (plus Enter) into its terminal |

Response **200**: `{"code": <claude-rc exit code>, "output": "<its output>", "status": <folder status>}`.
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

### `GET /api/v1/update`

Asks GitHub for the newest `linux-agent-v*` release (from the releases list, never
`releases/latest`, which is the Android app's):

```json
{"current": "1.0.0", "latest": "1.1.0", "tag": "linux-agent-v1.1.0", "available": true}
```

`latest`/`tag` are `null` when there's no agent release. **502** `update_failed` if GitHub can't be
reached.

### `POST /api/v1/update`

Body `{}`. Downloads `claude-control-<version>.tar.gz` and `SHA256SUMS` from that release, checks
the hash, unpacks into `~/.local/share/claude-control/<version>/`, points `current` at it (the
version before stays as `previous`, for `claude-rc rollback`), and restarts the agent about two
seconds after answering. Remote Control sessions keep running.

```json
{"from": "1.0.0", "to": "1.1.0", "updated": true, "restarting": true,
 "output": "Updated 1.0.0 -> 1.1.0; the agent restarts in a few seconds."}
```

`updated: false` when already on the newest. **502** `update_failed` when it can't download or
verify (nothing changes); **409** `busy` while another update runs.

## No web page

The agent serves no HTML and has no unsigned endpoints: anything outside `/api/v1/` is **404**
`not_found` (after the Tailscale owner check). The old browser page (`/`, `/api/folders`,
`/api/action`, `/api/create`) was removed once the app covered every action.
