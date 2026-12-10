#!/usr/bin/env bash
# pull-test.sh: measure whether runners can pull Docker images reliably, on the Proxmox host itself.
#
# It clones throwaway containers from a runner template onto the runner bridge (set up like a runner:
# same NIC options, DNS and Docker), then in each one checks the path MTU and pulls the given images
# cold (removed first) for several rounds, all containers at once. The clones carry the tag pull-test
# and no gh-runner tag, so pve-runners never touches them, and they are destroyed on exit.
#
# Run as root on the Proxmox host:
#   scripts/pull-test.sh --template 8900 --bridge vmbr1 --guests 4 --rounds 5 postgres:16 node:22-bookworm-slim
# Options:
#   --template ID   runner template to clone (pct list shows it; the newest gh-template one)
#   --bridge NAME   bridge runners use (proxmox.bridge, or the pool's bridge)
#   --guests N      containers pulling at the same time (default 1)
#   --rounds N      cold pulls of every image per container (default 5)
#   --dns "A B"     nameservers for the clones (network.dns; default: copy the host's)
#   --keep          leave the clones for a look afterwards (destroy them with pct destroy ID)
# Output goes to the terminal and to /root/pull-test-<time>/ (one log per container, summary.txt).
set -euo pipefail

template="" bridge="" guests=1 rounds=5 dns="" keep=0 images=()
while [ $# -gt 0 ]; do
  case "$1" in
    --template) template="$2"; shift 2 ;;
    --bridge) bridge="$2"; shift 2 ;;
    --guests) guests="$2"; shift 2 ;;
    --rounds) rounds="$2"; shift 2 ;;
    --dns) dns="$2"; shift 2 ;;
    --keep) keep=1; shift ;;
    -h|--help) sed -n '2,19p' "$0"; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) images+=("$1"); shift ;;
  esac
done
if [ -z "$template" ] || [ -z "$bridge" ] || [ ${#images[@]} -eq 0 ]; then
  echo "usage: $0 --template ID --bridge NAME [--guests N] [--rounds N] [--dns \"A B\"] [--keep] IMAGE..." >&2
  exit 2
fi
command -v pct >/dev/null || { echo "run this on the Proxmox host (pct not found)" >&2; exit 1; }

out="/root/pull-test-$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$out"
ids=()

cleanup() {
  [ "$keep" = 1 ] && { echo "kept: ${ids[*]:-none}"; return; }
  for id in "${ids[@]}"; do
    pct stop "$id" >/dev/null 2>&1 || true
    pct destroy "$id" --purge 1 >/dev/null 2>&1 || echo "could not destroy $id; remove it with: pct destroy $id" >&2
  done
}
trap cleanup EXIT

# What runs inside each clone: facts about its network and Docker, the MTU probes, then the pull rounds.
# Every pull's result is one line "PULL <round> <image> ok|fail <seconds>" for the summary.
inner='set -u
rounds=$1; shift
i=0
until ip -4 route show default | grep -q . && systemctl is-active -q docker; do
  i=$((i+1)); [ "$i" -ge 120 ] && { echo "no network or docker after 120 s"; exit 1; }; sleep 1
done
echo "== network"; ip -br addr; ip route
echo "eth0 mtu: $(cat /sys/class/net/eth0/mtu)  docker0 mtu: $(cat /sys/class/net/docker0/mtu 2>/dev/null || echo none)"
echo "== docker"; docker version --format "server {{.Server.Version}}"
docker info --format "storage driver: {{.Driver}}  driver status: {{.DriverStatus}}"
cat /etc/docker/daemon.json 2>/dev/null || echo "no daemon.json"
echo "== path MTU (1472 bytes + 28 header = 1500, do-not-fragment)"
for h in registry-1.docker.io production.cloudflare.docker.com mcr.microsoft.com; do
  if ping -M do -s 1472 -c 3 -W 2 "$h" >/dev/null 2>&1; then echo "MTU $h 1500 ok"
  elif ping -c 2 -W 2 "$h" >/dev/null 2>&1; then echo "MTU $h FAILS at 1500 (small pings pass)"
  else echo "MTU $h no ping reply at all (ICMP may be blocked; not an MTU result)"; fi
done
for r in $(seq 1 "$rounds"); do
  for img in "$@"; do docker rmi -f "$img" >/dev/null 2>&1 || true; done
  docker image prune -af >/dev/null 2>&1 || true
  for img in "$@"; do
    s=$(date +%s)
    if docker pull -q "$img" > /tmp/pull.log 2>&1; then res=ok; else res=fail; fi
    echo "PULL $r $img $res $(( $(date +%s) - s ))"
    [ "$res" = fail ] && sed "s/^/  /" /tmp/pull.log
  done
done
exit 0'

for n in $(seq 1 "$guests"); do
  id=$(pvesh get /cluster/nextid)
  echo "cloning $template -> $id"
  pct clone "$template" "$id" --hostname "pull-test-$n" >/dev/null
  ids+=("$id")
  pct set "$id" --tags pull-test --onboot 0 --cores 2 --memory 4096 \
    --net0 "name=eth0,bridge=$bridge,ip=dhcp,firewall=1" >/dev/null
  [ -n "$dns" ] && pct set "$id" --nameserver "$dns" >/dev/null
  pct start "$id"
done

echo "pulling ${images[*]} x$rounds in ${#ids[@]} container(s) at once; logs in $out"
pids=()
for id in "${ids[@]}"; do
  pct exec "$id" -- sh -c "$inner" inner "$rounds" "${images[@]}" > "$out/$id.log" 2>&1 &
  pids+=($!)
done
for p in "${pids[@]}"; do wait "$p" || true; done

{
  echo "pull test $(date -u +%FT%TZ): template $template, bridge $bridge, ${#ids[@]} container(s), $rounds round(s)"
  for id in "${ids[@]}"; do
    echo "--- container $id"
    grep -E '^(eth0 mtu|server |storage driver|MTU )' "$out/$id.log" || true
    ok=$(grep -c '^PULL .* ok ' "$out/$id.log" || true)
    fail=$(grep -c '^PULL .* fail ' "$out/$id.log" || true)
    echo "pulls ok: $ok  failed: $fail"
    grep -A3 '^PULL .* fail ' "$out/$id.log" || true
  done
  echo "--- total: ok $(cat "$out"/*.log | grep -c '^PULL .* ok ' || true), failed $(cat "$out"/*.log | grep -c '^PULL .* fail ' || true)"
} | tee "$out/summary.txt"
