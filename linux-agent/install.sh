#!/usr/bin/env bash
# Install the Benchyard Agent (command: benchyard-agent; claude-rc keeps working) for this user and share it on your tailnet only.
# Run as your normal user (not sudo), from a checkout or an unpacked release tarball.
# It asks for sudo only where needed (linger, tailscale serve).
#
# Layout:
#   ~/.local/share/claude-control/<version>/   this folder, copied
#   ~/.local/share/claude-control/current      -> the active version (units and benchyard-agent use it)
#   ~/.local/share/claude-control/previous     -> the one before, for `benchyard-agent rollback`
#   ~/.local/bin/benchyard-agent               -> current/claude-rc.sh
#   ~/.local/bin/claude-rc                     -> the same, the command's earlier name
#
# Result: the agent on http://<machine>:8787 for your Tailscale devices (e.g. http://mypc:8787),
# answering only the Benchyard app once paired (`benchyard-agent pair`).
#
#   --no-serve   skip linger + tailscale serve (if something else sets those up as root)
#   --activate   only (re)write the units and the benchyard-agent and claude-rc links for `current`, then restart
#                the agent; this is what an update runs after switching versions
set -euo pipefail
MODE=install
case "${1:-}" in
  --no-serve) MODE=no-serve ;;
  --activate) MODE=activate ;;
  "") ;;
  *) echo "use: install.sh [--no-serve | --activate]" >&2; exit 1 ;;
esac
HERE="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
PORT="${RC_WEB_PORT:-8787}"
BASE="${CLAUDE_CONTROL_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/claude-control}"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
VERSION="$(cat "$HERE/VERSION")"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Bad VERSION file: $VERSION" >&2; exit 1; }

[[ $EUID -ne 0 ]] || { echo "Run this as your normal user, not with sudo." >&2; exit 1; }

write_units() {
  local cur="$BASE/current"
  mkdir -p "$HOME/.local/bin" "$UNIT_DIR"
  ln -sfn "$cur/claude-rc.sh" "$HOME/.local/bin/benchyard-agent"
  ln -sfn "$cur/claude-rc.sh" "$HOME/.local/bin/claude-rc"

  cat > "$UNIT_DIR/claude-rc-web.service" <<EOF
[Unit]
Description=Benchyard Agent: Claude Remote Control API for the Benchyard app (Tailscale only)
After=network-online.target

[Service]
ExecStart=/usr/bin/python3 -I $cur/rc-web/server.py
Environment=RC_WEB_PORT=$PORT
Restart=always
RestartSec=10
# Keep Remote Control sessions started from the agent running when it restarts or updates.
KillMode=process

[Install]
WantedBy=default.target
EOF

  cat > "$UNIT_DIR/claude-rc-autostart.service" <<EOF
[Unit]
Description=Benchyard Agent: start Remote Control for folders marked to start at boot
Wants=network-online.target
After=network-online.target

[Service]
Type=oneshot
RemainAfterExit=yes
Environment=PATH=$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin
ExecStart=$cur/claude-rc.sh boot
TimeoutStartSec=10min

[Install]
WantedBy=default.target
EOF
  systemctl --user daemon-reload
  systemctl --user enable claude-rc-web.service claude-rc-autostart.service >/dev/null 2>&1
}

restart_agent() {
  # Only the agent restarts. Remote Control sessions run in their own scopes (claude-rc.sh), and
  # claude-rc-autostart is a one-shot boot job that needs no restart (it runs current/ next boot).
  systemctl --user restart claude-rc-web.service
  sleep 2
  systemctl --user is-active --quiet claude-rc-web.service \
    && echo "   agent running on 127.0.0.1:$PORT ($(cat "$BASE/current/VERSION"))" \
    || { journalctl --user -u claude-rc-web -n 20 --no-pager; exit 1; }
}

if [[ $MODE == activate ]]; then
  write_units
  restart_agent
  exit 0
fi

command -v screen >/dev/null || { echo "Needs GNU screen: sudo apt install screen" >&2; exit 1; }
command -v tailscale >/dev/null || { echo "Needs Tailscale: https://tailscale.com/download/linux" >&2; exit 1; }

echo "== install $VERSION into $BASE/$VERSION"
mkdir -p "$BASE"
if [[ "$HERE" != "$BASE/$VERSION" ]]; then
  rm -rf "$BASE/.$VERSION.new"
  mkdir "$BASE/.$VERSION.new"
  cp -r "$HERE/VERSION" "$HERE/claude-rc.sh" "$HERE/install.sh" "$HERE/rc-web" "$BASE/.$VERSION.new/"
  find "$BASE/.$VERSION.new" -name __pycache__ -prune -exec rm -rf {} +
  rm -rf "$BASE/$VERSION"
  mv "$BASE/.$VERSION.new" "$BASE/$VERSION"
fi
old="$(readlink "$BASE/current" 2>/dev/null || true)"
if [[ -n "$old" && "$(basename "$old")" != "$VERSION" ]]; then ln -sfn "$(basename "$old")" "$BASE/previous"; fi
ln -sfn "$VERSION" "$BASE/current"

echo "== user services (agent; folders marked 'Auto start on reboot' start at boot)"
write_units
restart_agent

if [[ $MODE == no-serve ]]; then exit 0; fi

echo "== keep user services running without a login (after reboot)"
if [[ "$(loginctl show-user "$USER" -p Linger --value 2>/dev/null)" == yes ]]; then
  echo "   already on"
elif loginctl enable-linger "$USER" 2>/dev/null; then
  echo "   turned on"
else
  echo "   needs sudo:"; sudo loginctl enable-linger "$USER" && echo "   turned on"
fi

echo "== share on the tailnet (tailscale serve, port $PORT)"
if ! tailscale serve --bg --http="$PORT" "http://127.0.0.1:$PORT" 2>/dev/null; then
  echo "   needs sudo:"
  sudo tailscale serve --bg --http="$PORT" "http://127.0.0.1:$PORT"
fi
tailscale serve status

name="$(tailscale status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["Self"]["DNSName"].split(".")[0])')"
echo
echo "Done. Pair the app: run 'benchyard-agent pair', then in Benchyard tap"
echo "Add Linux PC (Claude) with host '$name', port $PORT and the code."
