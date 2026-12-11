#!/usr/bin/env bash
# One-time setup of the GitHub runner manager on a Linux PC: ephemeral GitHub Actions runners in a
# rootless Docker daemon of their own user, for private repositories only, kept off the LAN.
#
#   sudo ./gh-runner-manager-setup.sh            set up, or repair (safe to run again: it only adds what's missing)
#   ./gh-runner-manager-setup.sh --check         show what is missing and change nothing (exit 1 if anything is;
#                                                works without sudo, with sudo it can also read the loaded rule)
#   sudo ./gh-runner-manager-setup.sh --pair     also print a pairing code for the app at the end
#   sudo ./gh-runner-manager-setup.sh --uninstall [--purge]
#                                                 remove the service, firewall rule and tailscale serve;
#                                                 --purge also deletes the runner user and everything it has
#
# This is the one place the manager needs root, which is why it is a separate script (the repository
# otherwise never asks for sudo): it creates the runner user and its subordinate IDs, keeps that user's
# services running without a login, installs the firewall rule that drops the user's traffic to the LAN
# and the tailnet, and shares the manager's loopback port with tailscale serve. After this nothing runs
# as root: the manager, its Docker daemon and every runner run as the runner user, and the manager
# updates itself in that user's folders.
#
# Settings (environment): GH_RUNNER_USER (default ghrunner), GH_RUNNER_PORT (8788),
# GH_RUNNER_CHANNEL (edge|stable), GH_RUNNER_TAG (a pve-runners-* release), GH_RUNNER_BIN (a local binary).
set -euo pipefail

REPO="ServerTooling/DellServerTools"
RUSER="${GH_RUNNER_USER:-ghrunner}"
PORT="${GH_RUNNER_PORT:-8788}"
CHANNEL="${GH_RUNNER_CHANNEL:-edge}"
NAME="gh-runner-manager"
NFT_DIR="/etc/$NAME"
NFT_FILE="$NFT_DIR/egress.nft"
NFT_UNIT="/etc/systemd/system/gh-runner-egress.service"
DELEGATE="/etc/systemd/system/user@.service.d/gh-runner-delegate.conf"
# The ranges runners may never reach: private LANs, the tailnet (CGNAT), link-local and multicast.
BLOCK4="10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 100.64.0.0/10, 169.254.0.0/16, 224.0.0.0/4"
BLOCK6="fc00::/7, fe80::/10, ff00::/8"

MODE=setup PAIR=0 PURGE=0
for a in "$@"; do
  case "$a" in
    --check) MODE=check ;;
    --uninstall) MODE=uninstall ;;
    --purge) PURGE=1 ;;
    --pair) PAIR=1 ;;
    -h|--help) sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown option $a (see --help)" >&2; exit 2 ;;
  esac
done

MISSING=0
say()  { printf '== %s\n' "$*"; }
ok()   { printf '   ok: %s\n' "$*"; }
todo() { MISSING=1; printf '   %s: %s\n' "$([ "$MODE" = check ] && echo missing || echo adding)" "$*"; }
die()  { printf 'error: %s\n' "$*" >&2; exit 1; }
# act runs a change, except in --check mode.
act()  { if [ "$MODE" != check ]; then "$@"; fi; }

# --check only reads, so it also runs without sudo; then a few root-only reads (the loaded firewall rule, the runner
# user's own session) show as missing even when they are in place.
if [ "$(id -u)" -ne 0 ]; then
  [ "$MODE" = check ] || die "run with sudo: this one-time setup creates a user and a firewall rule"
  echo "(not root: the loaded firewall rule and $RUSER's services can only be checked with sudo)"
fi
[ "$(uname -s)" = Linux ] && command -v systemctl >/dev/null || die "needs Linux with systemd"
[[ "$RUSER" =~ ^[a-z_][a-z0-9_-]{0,31}$ ]] || die "GH_RUNNER_USER must be a plain user name"
[[ "$PORT" =~ ^[0-9]{2,5}$ ]] || die "GH_RUNNER_PORT must be a port number"
case "$(uname -m)" in
  x86_64) ARCH=amd64 ;;
  aarch64) ARCH=arm64 ;;
  *) die "unsupported architecture $(uname -m)" ;;
esac

user_exists() { id -u "$RUSER" >/dev/null 2>&1; }
ruid() { id -u "$RUSER"; }
rhome() { getent passwd "$RUSER" | cut -d: -f6; }
# as_user runs a command as the runner user inside its systemd user session.
as_user() {
  local uid; uid=$(ruid)
  runuser -u "$RUSER" -- env HOME="$(rhome)" XDG_RUNTIME_DIR="/run/user/$uid" \
    DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$uid/bus" PATH="$(rhome)/.local/bin:/usr/local/bin:/usr/bin:/bin" "$@"
}

uninstall() {
  say "removing the GitHub runner manager"
  if user_exists; then
    as_user systemctl --user disable --now "$NAME.service" 2>/dev/null || true
    # Runners are the user's containers; they go with its daemon.
    as_user sh -c 'docker ps -aq --filter label=gh-runner | xargs -r docker rm -f' 2>/dev/null || true
    as_user dockerd-rootless-setuptool.sh uninstall -f 2>/dev/null || true
    loginctl disable-linger "$RUSER" 2>/dev/null || true
  fi
  command -v tailscale >/dev/null && tailscale serve --http="$PORT" off 2>/dev/null || true
  systemctl disable --now gh-runner-egress.service 2>/dev/null || true
  nft delete table inet gh_runner_egress 2>/dev/null || true
  rm -f "$NFT_UNIT" "$DELEGATE"
  if [ -f /etc/apparmor.d/gh-runner-rootlesskit ]; then
    apparmor_parser -R /etc/apparmor.d/gh-runner-rootlesskit 2>/dev/null || true
    rm -f /etc/apparmor.d/gh-runner-rootlesskit
  fi
  rm -rf "$NFT_DIR"
  systemctl daemon-reload
  if [ "$PURGE" = 1 ] && user_exists; then
    pkill -u "$RUSER" 2>/dev/null || true
    sleep 1
    userdel -r "$RUSER" 2>/dev/null || userdel "$RUSER"
    sed -i "/^$RUSER:/d" /etc/subuid /etc/subgid
    echo "   deleted user $RUSER and its home folder"
  elif user_exists; then
    echo "   kept user $RUSER and its files (--purge deletes them)"
  fi
  echo "done"
}
[ "$MODE" = uninstall ] && { uninstall; exit 0; }

# --- packages --------------------------------------------------------------------------------------
say "packages"
pkgs=()
need() { command -v "$1" >/dev/null 2>&1 && ok "$1" || { todo "$1 (package $2)"; pkgs+=("$2"); }; }
need docker docker-ce-cli
need dockerd-rootless-setuptool.sh docker-ce-rootless-extras
need newuidmap uidmap
need zstd zstd
need nft nftables
need curl curl
need tailscale tailscale
# pasta, not slirp4netns: every runner's traffic goes through this one helper, and slirp4netns stalled
# downloads for good when several runners fetched caches and images at once.
need pasta passt
if [ ${#pkgs[@]} -gt 0 ] && [ "$MODE" = setup ]; then
  command -v apt-get >/dev/null || die "install these yourself, then run this again: ${pkgs[*]}"
  for p in tailscale docker-ce-cli docker-ce-rootless-extras; do
    if [[ " ${pkgs[*]} " == *" $p "* ]] && ! apt-cache show "$p" >/dev/null 2>&1; then
      die "$p is not in your apt sources; add Docker's or Tailscale's apt repository first (see their install docs)"
    fi
  done
  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${pkgs[@]}"
fi

# --- runner user -----------------------------------------------------------------------------------
say "runner user $RUSER"
if user_exists; then
  ok "exists"
else
  todo "create $RUSER (no password, no login shell)"
  act useradd --create-home --shell /usr/sbin/nologin --comment "GitHub runner manager" "$RUSER"
fi
if user_exists; then
  # Any of these would hand jobs root on this PC.
  for g in sudo admin wheel lxd docker kvm libvirt disk; do
    if id -nG "$RUSER" | tr ' ' '\n' | grep -qx "$g"; then
      todo "remove $RUSER from group $g"
      act gpasswd -d "$RUSER" "$g" >/dev/null
    fi
  done
fi

# Subordinate IDs for the user namespace, after every range already handed out.
next_range() {
  awk -F: 'BEGIN { m = 100000 } NF == 3 { e = $2 + $3; if (e > m) m = e } END { print m }' /etc/subuid /etc/subgid 2>/dev/null
}
for f in /etc/subuid /etc/subgid; do
  act touch "$f"
  if grep -qs "^$RUSER:" "$f"; then
    ok "$(basename "$f") $(grep "^$RUSER:" "$f" | head -n1 | cut -d: -f2-)"
  else
    start=$(next_range)
    todo "$(basename "$f") $start:65536"
    act sh -c "echo '$RUSER:$start:65536' >> '$f'"
  fi
done

if user_exists && [ "$(loginctl show-user "$RUSER" -p Linger --value 2>/dev/null)" = yes ]; then
  ok "user services keep running without a login"
else
  todo "keep $RUSER's services running without a login (linger)"
  act loginctl enable-linger "$RUSER"
fi

# cgroup v2 delegation lets runners have CPU and memory limits.
if user_exists; then
  ctl="/sys/fs/cgroup/user.slice/user-$(ruid).slice/user@$(ruid).service/cgroup.controllers"
  if [ -r "$ctl" ] && grep -qw cpu "$ctl" && grep -qw memory "$ctl"; then
    ok "CPU and memory limits delegated"
  elif [ -f "$DELEGATE" ]; then
    ok "delegation drop-in in place (takes effect at the next login of $RUSER)"
  else
    todo "delegate CPU and memory limits to user services"
    act mkdir -p "$(dirname "$DELEGATE")"
    act sh -c "printf '[Service]\nDelegate=cpu cpuset io memory pids\n' > '$DELEGATE'"
    act systemctl daemon-reload
  fi
fi

# --- firewall --------------------------------------------------------------------------------------
say "firewall: $RUSER can't reach the LAN or the tailnet"
nft_rules() {
  cat <<EOF
# Written by gh-runner-manager-setup.sh. Drops every packet the runner user sends to the LAN, the tailnet,
# link-local or multicast addresses, so runners (and the manager) only reach the internet. Its own table,
# next to ufw or anything else. DNS stays allowed: the PC's resolver may be the router.
table inet gh_runner_egress
delete table inet gh_runner_egress
table inet gh_runner_egress {
  chain output {
    type filter hook output priority filter; policy accept;
    meta skuid != "$RUSER" return
    oifname "lo" accept
    udp dport 53 accept
    tcp dport 53 accept
    ip daddr { $BLOCK4 } drop
    ip6 daddr { $BLOCK6 } drop
  }
}
EOF
}
nft_unit() {
  cat <<EOF
[Unit]
Description=GitHub runner manager: keep the runner user off the LAN and the tailnet
After=nftables.service ufw.service
Before=network-pre.target user@$(ruid 2>/dev/null || echo 0).service
Wants=network-pre.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/sbin/nft -f $NFT_FILE
ExecStop=/usr/sbin/nft delete table inet gh_runner_egress

[Install]
WantedBy=multi-user.target
EOF
}
if user_exists; then
  if [ -f "$NFT_FILE" ] && [ "$(cat "$NFT_FILE")" = "$(nft_rules)" ]; then ok "rule file"; else
    todo "rule file $NFT_FILE"
    act mkdir -p "$NFT_DIR"
    act sh -c "cat > '$NFT_FILE'" < <(nft_rules)
  fi
  if [ -f "$NFT_UNIT" ] && [ "$(cat "$NFT_UNIT")" = "$(nft_unit)" ]; then ok "boot unit"; else
    todo "boot unit gh-runner-egress.service"
    act sh -c "cat > '$NFT_UNIT'" < <(nft_unit)
    act systemctl daemon-reload
  fi
  if nft list table inet gh_runner_egress >/dev/null 2>&1 && systemctl is-enabled -q gh-runner-egress.service 2>/dev/null; then
    ok "rule loaded and loaded at boot"
  else
    todo "load the rule now and at boot"
    act systemctl enable gh-runner-egress.service >/dev/null 2>&1
    act systemctl restart gh-runner-egress.service
  fi
else
  todo "rule file, boot unit and loaded rule (once the user exists)"
fi

# --- rootless Docker of the runner user ------------------------------------------------------------
say "rootless Docker for $RUSER (its own daemon, never anyone else's)"
# Ubuntu 24.04 and later only allow user namespaces to programs with an AppArmor profile that says so.
AA_PROFILE=/etc/apparmor.d/gh-runner-rootlesskit
RLK=$(command -v rootlesskit 2>/dev/null || echo /usr/bin/rootlesskit)
aa_profile() {
  cat <<EOF
abi <abi/4.0>,
include <tunables/global>

"$RLK" flags=(unconfined) {
  userns,
  include if exists <local/gh-runner-rootlesskit>
}
EOF
}
if [ "$(cat /proc/sys/kernel/apparmor_restrict_unprivileged_userns 2>/dev/null || echo 0)" != 1 ]; then
  ok "user namespaces not restricted"
elif grep -rlqs -- "$RLK" /etc/apparmor.d/ 2>/dev/null; then
  ok "AppArmor profile for $RLK"
else
  todo "AppArmor profile allowing $RLK user namespaces"
  act sh -c "cat > '$AA_PROFILE'" < <(aa_profile)
  act apparmor_parser -r "$AA_PROFILE"
fi
if [ "$MODE" = setup ] && user_exists; then
  uid=$(ruid)
  for _ in $(seq 1 30); do [ -S "/run/user/$uid/bus" ] && break; sleep 1; done
  [ -S "/run/user/$uid/bus" ] || die "$RUSER's user session did not start (check: loginctl user-status $RUSER)"
fi
if user_exists && [ -S "/run/user/$(ruid)/docker.sock" ] && as_user docker info >/dev/null 2>&1; then
  ok "daemon running"
else
  todo "install and start $RUSER's rootless dockerd"
  act as_user dockerd-rootless-setuptool.sh install
  act as_user systemctl --user enable --now docker.service
fi
# The daemon's network helper (see packages). pasta opens its sockets as the runner user, so the
# firewall rule still matches all runner traffic; the probe at the end checks that.
net_dropin() {
  cat <<'EOF'
[Service]
Environment=DOCKERD_ROOTLESS_ROOTLESSKIT_NET=pasta
Environment=DOCKERD_ROOTLESS_ROOTLESSKIT_PORT_DRIVER=implicit
EOF
}
if user_exists; then
  dropin="$(rhome)/.config/systemd/user/docker.service.d/network.conf"
  if [ -f "$dropin" ] && [ "$(cat "$dropin")" = "$(net_dropin)" ]; then
    ok "daemon network: pasta"
  else
    todo "switch $RUSER's dockerd network to pasta (restarts it: running runners stop)"
    act runuser -u "$RUSER" -- mkdir -p "$(dirname "$dropin")"
    act runuser -u "$RUSER" -- sh -c "cat > '$dropin'" < <(net_dropin)
    act as_user systemctl --user daemon-reload
    act as_user systemctl --user restart docker.service
    if [ "$MODE" != check ] && ! as_user docker info >/dev/null 2>&1; then
      die "$RUSER's dockerd did not start with pasta (journalctl --user -u docker as $RUSER); remove $dropin to go back"
    fi
  fi
fi

# --- the manager -----------------------------------------------------------------------------------
say "$NAME"
BIN_DIR=""
user_exists && BIN_DIR="$(rhome)/.local/bin"
newest_tag() {
  local pattern='pve-runners-(v[0-9]+\.[0-9]+\.[0-9]+|build-[0-9]+)'
  [ "$CHANNEL" = stable ] && pattern='pve-runners-v[0-9]+\.[0-9]+\.[0-9]+'
  curl -fsSL "https://api.github.com/repos/$REPO/releases?per_page=100" 2>/dev/null |
    grep -oE "\"tag_name\": *\"$pattern\"" | head -n 1 | grep -oE "$pattern" || true
}
installed=""
[ -n "$BIN_DIR" ] && [ -x "$BIN_DIR/$NAME" ] && installed=$("$BIN_DIR/$NAME" version 2>/dev/null | head -n1)
# A local build ("dev") never updates itself, so a run without GH_RUNNER_BIN swaps it for a release.
if [ -n "$installed" ] && { [ -n "${GH_RUNNER_BIN:-}" ] || ! printf '%s' "$installed" | grep -q ' dev\b'; }; then
  ok "installed ($installed; it updates itself)"
else
  if [ -n "$installed" ]; then todo "replace the local build ($installed) with a release, which updates itself"
  else todo "install the binary into ~$RUSER/.local/bin"; fi
  if [ "$MODE" = setup ]; then
    tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
    if [ -n "${GH_RUNNER_BIN:-}" ]; then
      cp "$GH_RUNNER_BIN" "$tmp/bin"
    else
      tag="${GH_RUNNER_TAG:-$(newest_tag)}"
      [ -n "$tag" ] || die "no pve-runners release found in $REPO"
      base="https://github.com/$REPO/releases/download/$tag"
      curl -fsSL -o "$tmp/pve-runners-linux-$ARCH" "$base/pve-runners-linux-$ARCH"
      curl -fsSL -o "$tmp/SHA256SUMS" "$base/SHA256SUMS"
      # The first install trusts GitHub's TLS for SHA256SUMS; every self-update after it also checks the
      # signature with the key built into the binary.
      (cd "$tmp" && grep " pve-runners-linux-$ARCH\$" SHA256SUMS | sha256sum -c -) || die "checksum mismatch"
      mv "$tmp/pve-runners-linux-$ARCH" "$tmp/bin"
    fi
    # The same binary as pve-runners: installed under this name, it is the PC's manager.
    install -d -o "$RUSER" -g "$RUSER" -m 0755 "$(rhome)/.local" "$BIN_DIR"
    install -o "$RUSER" -g "$RUSER" -m 0755 "$tmp/bin" "$BIN_DIR/$NAME"
    REPLACED=1
  fi
fi

unit() {
  cat <<EOF
[Unit]
Description=GitHub runner manager: ephemeral GitHub Actions runners in rootless Docker
Documentation=https://github.com/$REPO/tree/main/pve-runners
After=docker.service
Wants=docker.service

[Service]
Type=simple
ExecStart=%h/.local/bin/$NAME run
ExecReload=/bin/kill -HUP \$MAINPID
Restart=always
RestartSec=10

[Install]
WantedBy=default.target
EOF
}
if user_exists; then
  UNIT_FILE="$(rhome)/.config/systemd/user/$NAME.service"
  if [ -f "$UNIT_FILE" ] && [ "$(cat "$UNIT_FILE")" = "$(unit)" ]; then ok "user service"; else
    todo "user service $NAME.service"
    act runuser -u "$RUSER" -- mkdir -p "$(dirname "$UNIT_FILE")"
    act sh -c "cat > '$UNIT_FILE' && chown '$RUSER:' '$UNIT_FILE'" < <(unit)
    act as_user systemctl --user daemon-reload
  fi
  CFG="$(rhome)/.config/$NAME/config.yaml"
  if [ -s "$CFG" ]; then ok "config $CFG"; else
    todo "default config (one pool, sized automatically)"
    act as_user "$BIN_DIR/$NAME" config init
  fi
  if [ "${REPLACED:-0}" = 1 ] && as_user systemctl --user is-active -q "$NAME.service" 2>/dev/null; then
    todo "restart the service on the new binary"
    act as_user systemctl --user restart "$NAME.service"
  elif as_user systemctl --user is-active -q "$NAME.service" 2>/dev/null; then ok "service running"; else
    todo "start the service"
    act as_user systemctl --user enable --now "$NAME.service"
  fi
fi

# --- tailscale serve -------------------------------------------------------------------------------
say "app access over Tailscale (port $PORT)"
if command -v tailscale >/dev/null && tailscale serve status 2>/dev/null | grep -q "127.0.0.1:$PORT"; then
  ok "tailscale serve shares 127.0.0.1:$PORT"
else
  todo "tailscale serve --http=$PORT"
  act tailscale serve --bg --http="$PORT" "http://127.0.0.1:$PORT"
fi

# --- result ----------------------------------------------------------------------------------------
if [ "$MODE" = check ]; then
  [ "$MISSING" = 0 ] && { echo "everything is in place"; exit 0; }
  echo "run without --check to add what is missing"; exit 1
fi
say "checks"
as_user "$BIN_DIR/$NAME" probe || die "the firewall rule does not hold; runners would reach the LAN"
host=$(tailscale status --json 2>/dev/null | grep -m1 -oE '"DNSName": *"[^".]+' | sed 's/.*"//' || hostname -s)
echo
echo "Done. In the Dell Server Tools app: Devices > Add > GitHub runner manager, host '$host', port $PORT."
if [ "$PAIR" = 1 ]; then
  as_user "$BIN_DIR/$NAME" pair
else
  echo "For the pairing code run: sudo $0 --pair   (or: sudo -u $RUSER -H $BIN_DIR/$NAME pair)"
fi
