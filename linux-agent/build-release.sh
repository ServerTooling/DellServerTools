#!/usr/bin/env bash
# Build the release assets in OUTDIR: benchyard-agent-<version>.tar.gz, claude-control-<version>.tar.gz (the same
# files under the old name and top folder, which agents installed before the rename still look for) and SHA256SUMS.
# Used by .github/workflows/linux-agent-release.yml; safe to run locally.
#   build-release.sh OUTDIR
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(mkdir -p "${1:?use: build-release.sh OUTDIR}" && cd "$1" && pwd)"
VERSION="$(cat "$HERE/VERSION")"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Bad VERSION: $VERSION" >&2; exit 1; }
STAGE="$(mktemp -d)"; trap 'rm -rf "$STAGE"' EXIT
: > "$OUT/SHA256SUMS"
for prefix in benchyard-agent claude-control; do
  TOP="$prefix-$VERSION"
  mkdir "$STAGE/$TOP"
  # Only what runs on the PC: no tests, docs or caches.
  cp "$HERE/VERSION" "$HERE/claude-rc.sh" "$HERE/install.sh" "$STAGE/$TOP/"
  mkdir "$STAGE/$TOP/rc-web"
  cp "$HERE"/rc-web/*.py "$STAGE/$TOP/rc-web/"
  chmod 755 "$STAGE/$TOP/claude-rc.sh" "$STAGE/$TOP/install.sh"
  # Reproducible: fixed owner, order and times.
  tar --sort=name --owner=0 --group=0 --numeric-owner --mtime='2000-01-01 00:00Z' \
      -C "$STAGE" -czf "$OUT/$TOP.tar.gz" "$TOP"
  (cd "$OUT" && sha256sum "$TOP.tar.gz" >> SHA256SUMS)
  echo "$OUT/$TOP.tar.gz"
done
cat "$OUT/SHA256SUMS"
