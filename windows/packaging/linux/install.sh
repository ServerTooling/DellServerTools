#!/bin/sh
# Installs Benchyard for this user only (no sudo): unpacked into ~/.local/share/benchyard, with an app
# menu entry and "Claude memory" entries in the file managers (the app adds those at its first start). Run it from
# the unpacked release folder. The app updates itself from then on.
#
# Uninstall: rm -rf ~/.local/share/benchyard ~/.local/share/applications/benchyard.desktop \
#   ~/.local/share/Thunar/sendto/benchyard-memory.desktop \
#   "$HOME/.local/share/nautilus/scripts/Claude memory (Benchyard)"
# (saved servers and settings stay in ~/.config/Benchyard; remove that too for a clean slate).
set -eu

here=$(cd "$(dirname "$0")" && pwd)
version=${here##*/Benchyard-linux-}
case "$version" in
  [0-9]*) ;;
  *) echo "Run install.sh from the unpacked Benchyard-linux-<version> folder." >&2; exit 1 ;;
esac
[ -x "$here/bin/DellServerTools" ] || { echo "No app in $here" >&2; exit 1; }

root="${XDG_DATA_HOME:-$HOME/.local/share}/benchyard"
mkdir -p "$root/app"
rm -rf "$root/app/.unpack-$version" "$root/app/$version"
cp -a "$here" "$root/app/.unpack-$version"
rm -f "$root/app/.unpack-$version/install.sh"
mv "$root/app/.unpack-$version" "$root/app/$version"
ln -sfn "app/$version" "$root/current.new"
mv -T "$root/current.new" "$root/current"

echo "Installed Benchyard $version in $root"
if ! command -v whisper-cli >/dev/null 2>&1; then
  echo "For dictation in speak mode, install whisper.cpp once: sudo apt install whisper.cpp"
fi
setsid -f "$root/current/bin/DellServerTools" >/dev/null 2>&1 </dev/null || true
