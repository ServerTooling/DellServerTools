#!/usr/bin/env bash
# Benchyard Agent (benchyard-agent, also installed as claude-rc): keep Claude Code Remote Control running for a folder, in the background,
# so you can use it from the Claude mobile app or claude.ai/code.
#
# It cds into the folder and runs `claude remote-control` inside a detached GNU screen
# session, so it keeps running after you close the terminal, RDP or SSH.
#
# `start` is idempotent: run it as often as you like (by hand, cron, a timer).
#   - Remote Control already running and connected for that folder -> does nothing.
#   - Waiting for an answer (e.g. the one-time folder trust prompt)  -> does nothing, says so.
#   - Claude got killed, exited, or lost its connection              -> restarts it,
#     reattaching to the same Remote Control session (--continue) when possible,
#     so no new session appears in the app.
#   - Never starts a second one for the same folder, even one started by hand.
#
# `claude-rc` is the same command under its earlier name and keeps working.
#
# Usage:
#   benchyard-agent start  [DIR] [-- extra args for `claude remote-control`]
#   benchyard-agent check  [DIR]     health only, changes nothing (exit 0 ok, 2 waiting, 3 down)
#                              (start exits 4 for a folder the app put in in-app mode)
#                              (check also says `apiKeyPresent: true` on stderr when an API key is set)
#   benchyard-agent stop   [DIR]
#   benchyard-agent attach [DIR]     see it live / answer a prompt (detach: Ctrl-A then D)
#   benchyard-agent log    [DIR]     last lines of its output
#   benchyard-agent status           list running sessions
#   benchyard-agent mode   [DIR]     permission mode it was last started with
#   benchyard-agent autostart on|off|status [DIR]   start this folder at boot (or not)
#   benchyard-agent autostart list   folders marked to start at boot
#   benchyard-agent boot             start every autostart folder (run at boot by the
#                              claude-rc-autostart user service; waits for the network)
#   benchyard-agent version          installed agent version
#   benchyard-agent update           install the newest linux-agent release (verified), restart the page
#   benchyard-agent rollback         go back to the previously installed version
#   benchyard-agent pair             one-time code to pair the Benchyard app (5 min, single use)
#   benchyard-agent devices list | revoke NAME   paired phones; revoke a lost one
#
# DIR defaults to the current folder. Examples:
#   benchyard-agent start ~/repos/myproject
#   CLAUDE_RC_MODE=auto benchyard-agent start ~/repos/myproject
#
# Env:
#   CLAUDE_RC_MODE=auto  permission mode for its sessions: default | acceptEdits | auto | plan
#                        (unset: Claude's default). Starting with a different mode than
#                        last time starts a NEW session instead of continuing the old one.
#   CLAUDE_RC_NEW=1      always start a new session (don't --continue)
#   CLAUDE_RC_RESUME=ID  continue that conversation (`claude --resume ID --remote-control`): the app's
#                        "Move to Remote Control"; restarts keep continuing it until CLAUDE_RC_NEW=1 or an
#                        in-app chat takes it back
#   CLAUDE_RC_GRACE=20   seconds to wait for a dropped connection to come back
#                        before restarting.
set -euo pipefail

# Folder this script really lives in (~/.local/bin/benchyard-agent and claude-rc are symlinks into the install).
HERE="$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)"

CLAUDE="${CLAUDE_BIN:-$(command -v claude || echo "$HOME/.local/bin/claude")}"
STATE_DIR="${XDG_CACHE_HOME:-$HOME/.cache}/claude-rc"
AUTOSTART_FILE="${XDG_CONFIG_HOME:-$HOME/.config}/claude-rc/autostart"   # one folder path per line
IN_APP_FILE="${XDG_CONFIG_HOME:-$HOME/.config}/claude-rc/in-app"         # folders the app chats with directly
ARCHIVED_FILE="${XDG_CONFIG_HOME:-$HOME/.config}/claude-rc/archived-sessions"  # conversations archived in the app
GRACE="${CLAUDE_RC_GRACE:-20}"
MODE="${CLAUDE_RC_MODE:-}"
case "$MODE" in ""|default|acceptEdits|auto|plan) ;; *)
  echo "benchyard-agent: CLAUDE_RC_MODE must be default, acceptEdits, auto or plan (got '$MODE')" >&2; exit 1 ;;
esac

die()  { echo "benchyard-agent: $*" >&2; exit 1; }
note() { echo "benchyard-agent: $*"; }

# Claude is started without ANTHROPIC_*, CLAUDE_CODE_* or CLAUDECODE: the CLI silently prefers an inherited API key
# (or base URL, model, a parent session's settings) over the user's Claude login, which would move every session onto
# paid API billing. Same rule as rc-web/claude_env.py. Run it in a subshell: it unsets in the current shell.
scrub_claude_env() {
  local v
  for v in $(compgen -e); do
    case "$v" in ANTHROPIC_*|CLAUDE_CODE_*|CLAUDECODE) unset "$v" ;; esac
  done
}

# Is an Anthropic API key in this environment? (Reported, never printed: sessions ignore it, see above.)
api_key_present() { [[ -n "${ANTHROPIC_API_KEY:-}" || -n "${ANTHROPIC_AUTH_TOKEN:-}" ]]; }

# screen session name for a folder: claude-rc-<folder name>
# Does an in-app chat of the app (rc-web/chat.py) hold the folder's newest Claude conversation? Then Remote Control
# starts a new one instead of --continue, so two Claudes never write one conversation (they run side by side).
newest_held_by_chat() {
  local slug newest id
  slug="$(printf '%s' "$1" | sed 's/[^A-Za-z0-9]/-/g')"
  newest="$(ls -t "$HOME/.claude/projects/$slug/"*.jsonl 2>/dev/null | head -1)"
  [[ -n "$newest" ]] || return 1
  id="$(basename "$newest" .jsonl)"
  held_by_chat "$id"
}

# Is the folder's newest conversation one the user archived in the app? Remote Control then starts a new one:
# continuing it would reopen it (and can unarchive it in the Claude app).
newest_archived() {
  local slug newest
  slug="$(printf '%s' "$1" | sed 's/[^A-Za-z0-9]/-/g')"
  newest="$(ls -t "$HOME/.claude/projects/$slug/"*.jsonl 2>/dev/null | head -1)"
  [[ -n "$newest" ]] && archived "$(basename "$newest" .jsonl)"
}

archived() { [[ -f "$ARCHIVED_FILE" ]] && grep -qxF "$1" "$ARCHIVED_FILE"; }

# Did the Claude app end or archive conversation $2 of folder $1? Claude Code then writes "Remote Control
# disconnected ... (code 4090)" into its transcript; continuing it with --remote-control would bring it back there.
ended_elsewhere() {
  local slug f
  slug="$(printf '%s' "$1" | sed 's/[^A-Za-z0-9]/-/g')"
  f="$HOME/.claude/projects/$slug/$2.jsonl"
  [[ -f "$f" ]] || return 1
  tail -c 65536 "$f" | awk '/"type":"system"/ && /\(code 4090\)/ { e = 1; next }
    /"type":"(user|assistant)"/ && !/"isMeta":true/ && !/"isSidechain":true/ { e = 0 }
    END { exit !e }'
}

# Does an in-app chat hold conversation $1? Not one the app moved to Remote Control (its `released` file).
held_by_chat() {
  local m
  [[ "$1" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]] || return 1
  for m in "$STATE_DIR"/chats/*/meta.json; do
    [[ -e "${m%/meta.json}/released" ]] && continue
    grep -qsF "\"sessionId\": \"$1\"" "$m" && return 0
  done
  return 1
}

session_for() { printf 'claude-rc-%s' "$(basename "$1" | tr -c 'A-Za-z0-9._\n-' '_')"; }
screen_pid()  { screen -ls 2>/dev/null | sed -n "s/^[[:space:]]*\([0-9]*\)\.$1[[:space:]].*/\1/p" | head -1; }

# PIDs of `claude remote-control` processes working in $1 (however they were started).
rc_pids() {
  local p
  local cmd
  for p in $(pgrep -u "$(id -u)" -f 'remote-control' 2>/dev/null); do
    # (processes can exit between pgrep and here, so errors are silenced)
    # `claude remote-control …` (server mode), or `claude --resume ID --remote-control …` (a moved conversation).
    cmd="$( { tr '\0' ' ' < "/proc/$p/cmdline"; } 2>/dev/null)"
    [[ "$cmd" == *"claude remote-control"* || "$cmd" == *" --remote-control "* ]] || continue
    [[ "$( { tr '\0' '\n' < "/proc/$p/cmdline"; } 2>/dev/null | head -1)" == *claude ]] || continue
    [[ "$(readlink "/proc/$p/cwd" 2>/dev/null)" == "$1" ]] && echo "$p"
  done
}

# Is process $1 a descendant of process $2?
descends_from() {
  local p="$1"
  while [[ -n "$p" && "$p" -gt 1 ]]; do
    [[ "$p" == "$2" ]] && return 0
    p="$(ps -o ppid= -p "$p" 2>/dev/null | tr -d ' ')"
  done
  return 1
}

connected()   { ss -tnpH state established '( dport = :443 )' 2>/dev/null | grep -q "pid=$1,"; }
proc_state()  { awk '{print $3}' "/proc/$1/stat" 2>/dev/null; }
# Last visible line on the live screen ends in a question ([y/N], (y/n), ...) ->
# waiting for a person. Reads the screen itself (hardcopy); the log lags behind.
waiting_for_input() {
  local name="$1" snap="$STATE_DIR/$1.screen"
  [[ -n "$(screen_pid "$name")" ]] || return 1
  rm -f "$snap"
  screen -S "$name" -X hardcopy "$snap" >/dev/null 2>&1 || return 1
  for _ in 1 2 3 4 5; do [[ -s "$snap" ]] && break; sleep 0.2; done
  [[ -s "$snap" ]] || return 1
  grep -av '^[[:space:]]*$' "$snap" | tail -1 | grep -qiE '\[y/n\]|\(y/n\)|\? *$|press enter|choose |\(default[^)]*\): *$'
}

# Prints: ok | waiting | disconnected | stopped | down | foreign-ok | foreign-bad
health() {
  local dir="$1" name="$2" log="$3" spid pids p owner_ok=0
  spid="$(screen_pid "$name")"
  pids="$(rc_pids "$dir")"
  [[ -z "$pids" ]] && { echo down; return; }
  for p in $pids; do
    [[ -n "$spid" ]] && descends_from "$p" "$spid" && owner_ok=1
  done
  p="$(echo "$pids" | head -1)"
  case "$(proc_state "$p")" in T|t|Z) [[ $owner_ok == 1 ]] && echo stopped || echo foreign-bad; return ;; esac
  if [[ $owner_ok == 1 ]] && waiting_for_input "$name"; then echo waiting; return; fi
  if connected "$p"; then
    [[ $owner_ok == 1 ]] && echo ok || echo foreign-ok
  else
    [[ $owner_ok == 1 ]] && echo disconnected || echo foreign-bad
  fi
}

stop_session() {
  local name="$1" dir="$2" p
  if [[ -n "$(screen_pid "$name")" ]]; then
    screen -S "$name" -X stuff $'\003' 2>/dev/null || true   # Ctrl-C: clean shutdown
    for _ in 1 2 3 4 5 6; do [[ -z "$(screen_pid "$name")" ]] && break; sleep 1; done
    [[ -n "$(screen_pid "$name")" ]] && screen -S "$name" -X quit 2>/dev/null || true
  fi
  # Leftover claude from our session (e.g. screen gone but claude stuck): end it.
  for p in $(rc_pids "$dir"); do kill "$p" 2>/dev/null || true; done
  sleep 1
  for p in $(rc_pids "$dir"); do kill -9 "$p" 2>/dev/null || true; done
  screen -wipe >/dev/null 2>&1 || true
}

launch() {
  local dir="$1" name="$2" log="$3" fresh="$4" resume="$5"; shift 5
  local args=("$@")
  [[ -n "$MODE" ]] && args+=(--permission-mode "$MODE")
  printf '%s\n' "${MODE:-default}" > "$STATE_DIR/$name.mode"
  [[ -x "$CLAUDE" ]] || die "Claude CLI not found. Install: curl -fsSL https://claude.ai/install.sh | bash"
  [[ -f "$log" ]] && mv -f "$log" "$log.1"
  : > "$log"; chmod 600 "$log"
  cd "$dir"
  # Try to reattach to the Remote Control session last used here (same session in the app).
  # If Claude says there's none to continue, start a new one. (Its error goes to stderr,
  # which is copied to a file to check, and still shown on screen.)
  local errf="$STATE_DIR/$name.continue-err"
  # Run it in its own systemd user scope, so it isn't tied to whatever started it
  # (a terminal, the Claude app, an RDP session) and survives logging out.
  local detach=()
  if command -v systemd-run >/dev/null && systemctl --user show-environment >/dev/null 2>&1; then
    detach=(systemd-run --user --scope --quiet --collect --unit="$name-$(date +%s)" --)
  fi
  ( scrub_claude_env; exec "${detach[@]}" screen -dmS "$name" -L -Logfile "$log" bash -c '
    claude="$1"; label="$2"; errf="$3"; fresh="$4"; resume="$5"; shift 5
    : > "$errf"
    if [ -n "$resume" ]; then
      echo "[benchyard-agent] continuing conversation $resume with Remote Control"
      exec "$claude" --resume "$resume" --remote-control "$label" "$@"
    fi
    if [ "$fresh" = 1 ]; then
      echo "[benchyard-agent] starting a new Remote Control session"
      exec "$claude" remote-control --name "$label" "$@"
    fi
    "$claude" remote-control --continue "$@" 2> >(tee "$errf" >&2); rc=$?
    sleep 0.5
    if [ "$rc" -ne 0 ] && grep -qi "no recent session" "$errf"; then
      echo "[benchyard-agent] nothing to continue here; starting a new Remote Control session"
      exec "$claude" remote-control --name "$label" "$@"
    fi
    exit "$rc"' claude-rc "$CLAUDE" "$(basename "$dir")" "$errf" "$fresh" "$resume" "${args[@]}" )
  screen -S "$name" -X logfile flush 1 >/dev/null 2>&1 || true   # write the log every second
}

# ---- arguments ----
cmd="${1:-status}"; [[ $# -gt 0 ]] && shift
dir="."
if [[ $# -gt 0 && "$1" != "--" ]]; then dir="$1"; shift; fi
[[ "${1:-}" == "--" ]] && shift
extra=("$@")

case "$cmd" in
  version) cat "$HERE/VERSION" 2>/dev/null || echo dev; exit 0 ;;
  # Self-update lives in Python (stdlib only) so the page and the shell share one tested code path.
  update|rollback) exec python3 -I "$HERE/rc-web/agent_update.py" "$cmd" ;;
  pair) exec python3 -I "$HERE/rc-web/devices.py" pair ;;
  devices)  # benchyard-agent devices list | revoke NAME (the parser above put list/revoke in $dir)
    [[ "$dir" == "." ]] && dir=list
    exec python3 -I "$HERE/rc-web/devices.py" "$dir" "${extra[@]}" ;;
esac

command -v screen >/dev/null || die "GNU screen is not installed (sudo apt install screen)."

autostart_list() { [[ -f "$AUTOSTART_FILE" ]] && grep -v '^[[:space:]]*$' "$AUTOSTART_FILE" || true; }

if [[ "$cmd" == autostart ]]; then
  sub="$dir"; dir="${extra[0]:-.}"          # benchyard-agent autostart <on|off|status|list> [DIR]
  [[ "$sub" == "." ]] && sub=list
  if [[ "$sub" == list ]]; then autostart_list; exit 0; fi
  dir="$(cd "$dir" 2>/dev/null && pwd -P)" || die "No such folder: ${extra[0]:-.}"
  mkdir -p "$(dirname "$AUTOSTART_FILE")"
  case "$sub" in
    on)
      if autostart_list | grep -qxF "$dir"; then note "$dir already starts at boot."
      else echo "$dir" >> "$AUTOSTART_FILE"; note "$dir will start at boot."; fi ;;
    off)
      if [[ -f "$AUTOSTART_FILE" ]]; then
        grep -vxF "$dir" "$AUTOSTART_FILE" > "$AUTOSTART_FILE.tmp" || true
        mv -f "$AUTOSTART_FILE.tmp" "$AUTOSTART_FILE"
      fi
      note "$dir won't start at boot." ;;
    status) autostart_list | grep -qxF "$dir" && echo on || echo off ;;
    *) die "use: benchyard-agent autostart on|off|status|list [DIR]" ;;
  esac
  exit 0
fi

if [[ "$cmd" == boot ]]; then
  # At boot the network (and Tailscale) may take a moment: wait up to 3 minutes for
  # Anthropic's API to answer at all, then start each folder (start is idempotent).
  for _ in $(seq 1 90); do
    code="$(curl -s -o /dev/null -m 5 -w '%{http_code}' https://api.anthropic.com/ 2>/dev/null || true)"
    [[ -n "$code" && "$code" != 000 ]] && break
    sleep 2
  done
  rc=0
  while IFS= read -r d; do
    [[ -d "$d" ]] || { note "skipping $d (folder is gone)"; continue; }
    note "boot: $d"
    "$0" start "$d" || rc=$?
  done < <(autostart_list)
  exit 0
fi

if [[ "$cmd" == status ]]; then
  screen -ls 2>/dev/null | grep -E '\.claude-rc-' || echo "No sessions running."
  exit 0
fi

dir="$(cd "$dir" 2>/dev/null && pwd -P)" || die "No such folder: $dir"
name="$(session_for "$dir")"
mkdir -p "$STATE_DIR"; chmod 700 "$STATE_DIR"
log="$STATE_DIR/$name.log"

case "$cmd" in
  start)
    # A folder in in-app mode is driven by the Benchyard app (rc-web/chat.py), not Remote Control:
    # one at a time, so the two never work on the same conversation together.
    if [[ -f "$IN_APP_FILE" ]] && grep -qxF "$dir" "$IN_APP_FILE"; then
      note "$dir is in in-app mode (the app chats with Claude there). Switch it to Remote Control in the app first."
      exit 4
    fi
    # One run at a time per folder (safe from cron/timers firing together).
    exec 9>"$STATE_DIR/$name.lock"
    flock -n 9 || { note "another benchyard-agent is already working on $dir; leaving it."; exit 0; }

    h="$(health "$dir" "$name" "$log")"
    if [[ "$h" == disconnected ]]; then
      note "no connection to Anthropic; waiting up to ${GRACE}s for it to reconnect…"
      for _ in $(seq 1 "$GRACE"); do sleep 1; h="$(health "$dir" "$name" "$log")"; [[ "$h" == disconnected ]] || break; done
    fi
    case "$h" in
      ok)          note "running and connected for $dir. Nothing to do."; exit 0 ;;
      waiting)     note "running but waiting for an answer. Run: benchyard-agent attach $dir"; exit 2 ;;
      foreign-ok)  note "Remote Control is already running in $dir (not started by the agent). Leaving it."; exit 0 ;;
      foreign-bad) note "a Remote Control process started outside the agent is in $dir but not connected (PIDs: $(rc_pids "$dir" | tr '\n' ' ')). Not touching it; stop it, then rerun."; exit 3 ;;
      down)        note "not running; starting it." ;;
      *)           note "unhealthy ($h); restarting."; stop_session "$name" "$dir" ;;
    esac
    [[ -n "$(screen_pid "$name")" ]] && stop_session "$name" "$dir"   # stale screen, no claude
    # New session instead of --continue when asked, or when the permission mode changes
    # (a continued session keeps the mode it was created with).
    fresh=0
    # A conversation the app moved here (CLAUDE_RC_RESUME), kept for restarts until a new session starts or an
    # in-app chat takes it back.
    resume="${CLAUDE_RC_RESUME:-$(cat "$STATE_DIR/$name.resume" 2>/dev/null || true)}"
    if [[ -n "$resume" ]] && { [[ ! "$resume" =~ ^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]] \
        || [[ "${CLAUDE_RC_NEW:-0}" == 1 ]] || held_by_chat "$resume" \
        || { [[ -z "${CLAUDE_RC_RESUME:-}" ]] && { archived "$resume" || ended_elsewhere "$dir" "$resume"; }; }; }; then
      resume=""
    fi
    if [[ -n "$resume" ]]; then printf '%s\n' "$resume" > "$STATE_DIR/$name.resume"; else rm -f "$STATE_DIR/$name.resume"; fi
    last_mode="$(cat "$STATE_DIR/$name.mode" 2>/dev/null || echo default)"
    if [[ -n "$resume" ]]; then :
    elif [[ "${CLAUDE_RC_NEW:-0}" == 1 ]]; then fresh=1
    elif [[ -n "$MODE" && "$MODE" != "$last_mode" ]]; then
      fresh=1; note "permission mode $last_mode -> $MODE: starting a new session."
    elif newest_held_by_chat "$dir"; then
      fresh=1; note "the newest conversation here belongs to an in-app chat: starting a new session."
    elif newest_archived "$dir"; then
      fresh=1; note "the newest conversation here is archived: starting a new session."
    fi
    launch "$dir" "$name" "$log" "$fresh" "$resume" "${extra[@]}"
    sleep 5
    [[ -n "$(screen_pid "$name")" ]] || die "it exited straight away. Output:"$'\n'"$(tail -20 "$log")"
    note "started Remote Control for $dir in the background ($name)."
    if waiting_for_input "$name"; then
      note "it's waiting for a one-time answer. Run: benchyard-agent attach $dir"; exit 2
    fi
    note "open the Claude app or claude.ai/code to use it."
    ;;
  check)
    h="$(health "$dir" "$name" "$log")"; echo "$h"
    # On stderr, so the health word stays alone on stdout.
    if api_key_present; then
      echo "apiKeyPresent: true (an Anthropic API key is set here; agent sessions ignore it and use your Claude login)" >&2
    fi
    case "$h" in ok|foreign-ok) exit 0 ;; waiting) exit 2 ;; *) exit 3 ;; esac
    ;;
  stop)
    if [[ -z "$(screen_pid "$name")" && -z "$(rc_pids "$dir")" ]]; then note "not running for $dir."; exit 0; fi
    stop_session "$name" "$dir"
    note "stopped $name."
    ;;
  attach)
    [[ -n "$(screen_pid "$name")" ]] || die "not running for $dir. Start it with: benchyard-agent start $dir"
    exec screen -r "$name"
    ;;
  mode)
    cat "$STATE_DIR/$name.mode" 2>/dev/null || echo default
    ;;
  log)
    [[ -f "$log" ]] || die "no log yet for $dir."
    tail -n 40 "$log" | sed 's/\x1b\[[0-9;?]*[A-Za-z]//g'
    ;;
  *)
    die "unknown command '$cmd'. Use: start | check | stop | attach | log | mode | autostart | boot | status | version | update | rollback | pair | devices"
    ;;
esac
