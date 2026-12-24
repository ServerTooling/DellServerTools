#!/bin/sh
# Installs Dell Server Tools for this user only (no sudo): unpacked into ~/.local/share/dellservertools, with an app
# menu entry and "Claude memory" entries in the file managers (the app adds those at its first start). Run it from
# the unpacked release folder. The app updates itself from then on.
#
# Uninstall: rm -rf ~/.local/share/dellservertools ~/.local/share/applications/dellservertools.desktop \
#   ~/.local/share/Thunar/sendto/dellservertools-memory.desktop \
#   "$HOME/.local/share/nautilus/scripts/Claude memory (Dell Server Tools)"
# (saved servers and settings stay in ~/.config/DellServerTools; remove that too for a clean slate).
set -eu

here=$(cd "$(dirname "$0")" && pwd)
version=${here##*/DellServerTools-linux-}
case "$version" in
  [0-9]*) ;;
  *) echo "Run install.sh from the unpacked DellServerTools-linux-<version> folder." >&2; exit 1 ;;
esac
[ -x "$here/bin/DellServerTools" ] || { echo "No app in $here" >&2; exit 1; }

root="${XDG_DATA_HOME:-$HOME/.local/share}/dellservertools"
mkdir -p "$root/app"
rm -rf "$root/app/.unpack-$version" "$root/app/$version"
cp -a "$here" "$root/app/.unpack-$version"
rm -f "$root/app/.unpack-$version/install.sh"
mv "$root/app/.unpack-$version" "$root/app/$version"
ln -sfn "app/$version" "$root/current.new"
mv -T "$root/current.new" "$root/current"

echo "Installed Dell Server Tools $version in $root"
if ! command -v whisper-cli >/dev/null 2>&1; then
  echo "For dictation in speak mode, install whisper.cpp once: sudo apt install whisper.cpp"
fi
setsid -f "$root/current/bin/DellServerTools" >/dev/null 2>&1 </dev/null || true
