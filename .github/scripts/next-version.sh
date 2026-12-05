#!/usr/bin/env bash
# Usage: next-version.sh <VERSION file> <tag prefix>
# Prints the version the next release from main gets: one patch above the newest published <prefix><x.y.z>
# release, or the version in the file when that is higher. Nobody edits the file for a normal change; raise it in a
# PR (e.g. 1.6.3 -> 1.7.0) to bump the minor or major version. Release workflows run one at a time, so two merges
# never get the same version.
set -euo pipefail
floor="$(tr -d '[:space:]' < "$1")"
prefix="$2"
[[ "$floor" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "Bad version in $1: $floor" >&2; exit 1; }
latest="$(gh api --paginate 'repos/{owner}/{repo}/releases?per_page=100' --jq '.[].tag_name' |
  sed -n "s/^${prefix}\([0-9]\{1,\}\.[0-9]\{1,\}\.[0-9]\{1,\}\)\$/\1/p" | sort -V | tail -n 1)"
if [ -z "$latest" ]; then
  echo "$floor"
  exit 0
fi
IFS=. read -r major minor patch <<< "$latest"
printf '%s\n%s\n' "$floor" "$major.$minor.$((patch + 1))" | sort -V | tail -n 1
