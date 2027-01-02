#!/bin/sh
# Regenerates every icon file from icons.py. Needs python3 and node with Playwright's Chromium (as in CI images and
# Claude Code's cloud container); the outputs are committed, so builds never run this.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

python3 "$here/icons.py" svg "$here/svg"
python3 "$here/icons.py" android "$repo/android/app/src/main/res"
python3 "$here/icons.py" go "$repo/pve-runners/internal/setup/favicon.go"
node "$here/render.js" "$here/svg" "$tmp" 16 24 32 48 64 128 256 512

mkdir -p "$here/png"
for n in benchyard-android benchyard-windows benchyard-linux benchyard-agent pve-runners runner-manager; do
    cp "$tmp/$n-512.png" "$here/png/$n.png"
done

# Windows: the MSI/EXE icon, and the window and tray icon in the app's resources.
mkdir -p "$repo/windows/packaging/icons" "$repo/windows/src/main/resources/icons"
w="$tmp/benchyard-windows"
python3 "$here/ico.py" "$repo/windows/packaging/icons/Benchyard.ico" "$w-16.png" "$w-24.png" "$w-32.png" "$w-48.png" \
    "$w-64.png" "$w-128.png" "$w-256.png"
cp "$w-256.png" "$repo/windows/src/main/resources/icons/benchyard-windows.png"
# Ubuntu: jpackage copies this into the app image as lib/DellServerTools.png, which the menu entry points to.
cp "$tmp/benchyard-linux-512.png" "$repo/windows/packaging/icons/Benchyard-linux.png"
cp "$tmp/benchyard-linux-256.png" "$repo/windows/src/main/resources/icons/benchyard-linux.png"
