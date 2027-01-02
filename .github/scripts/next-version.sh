#!/usr/bin/env bash
# Usage: next-version.sh <tag prefix>
# Prints the version the next release from main gets: YYYY.MM.N, the year and month now (UTC) and N one above the
# newest published <prefix>YYYY.MM.N release of this month, so N starts at 1 again each month (2027.01.1, 2027.01.2,
# then 2027.02.1). Nobody edits a version by hand. Release workflows of one component run one at a time, so two merges
# never get the same version. Every updater compares versions as numbers, so 2027.01.1 is newer than the 1.x.y
# releases before it. RELEASE_MONTH=YYYY.MM overrides the month (tests).
set -euo pipefail
prefix="$1"
month="${RELEASE_MONTH:-$(date -u +%Y.%m)}"
[[ "$month" =~ ^[0-9]{4}\.[0-9]{2}$ ]] || { echo "Bad month: $month" >&2; exit 1; }
# Dots in the month are literal in the pattern below.
pattern="${month//./\\.}"
last="$(gh api --paginate 'repos/{owner}/{repo}/releases?per_page=100' --jq '.[].tag_name' |
  sed -n "s/^${prefix}${pattern}\.\([0-9]\{1,\}\)\$/\1/p" | sort -n | tail -n 1)"
echo "$month.$(( 10#${last:-0} + 1 ))"
