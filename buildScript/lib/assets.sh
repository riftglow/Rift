#!/bin/bash

set -e

DIR=app/src/main/assets/sing-box
rm -rf $DIR
mkdir -p $DIR
cd $DIR

# Bundled rule-sets (local .srs, app-managed) — 2026-10-31 migration.
# The old geoip.db / geosite.db downloads are gone: routing no longer uses
# the db + conversion shim. The three files below are the rule-sets actually
# used by the default rules (cn bypass + ads block); any other user code is
# downloaded on demand from the routing-assets page, never bundled.
#
# Pull route (188: switched to Rift's own merged tables, same source as
# the in-app rule update — previously SagerNet originals, which miss
# domestic small sites the merged table covers; first connection after
# fresh install/upgrade now uses the merged table immediately):
#   https://raw.githubusercontent.com/riftglow/rift-rules/srs/<file>.srs
# curl -f fails the script on any 404, and the size check below fails it on
# any empty download, so a dead link or an empty file can never be bundled.
download_srs() {
  curl -fLSs "$1" -o "$2"
  if [ ! -s "$2" ]; then
    echo "empty download: $2 from $1" >&2
    exit 1
  fi
  echo "bundled $2 ($(wc -c < "$2") bytes)"
}

download_srs https://raw.githubusercontent.com/riftglow/rift-rules/srs/geoip-cn.srs geoip-cn.srs
download_srs https://raw.githubusercontent.com/riftglow/rift-rules/srs/geosite-cn.srs geosite-cn.srs
download_srs https://raw.githubusercontent.com/riftglow/rift-rules/srs/geosite-category-ads-all.srs geosite-category-ads-all.srs

# Per-file bundled version: "<date> <short-sha>", e.g. "2026-10-31 a1b2c3d".
# Date = build date (also the upgrade-order key used at extraction time);
# SHA = rule-set branch HEAD commit at build time, truncated to its first
# 7 characters (best effort: the API can rate-limit, and a missing SHA
# must not block the build when the .srs files themselves downloaded
# fine — it falls back to "unknown").
# The short SHAs are recorded in srs.commits.txt for traceability
# (the full SHAs live only in the rule-set branches themselves).
branch_head_sha() {
  curl -fsSL "https://api.github.com/repos/riftglow/rift-rules/commits?sha=srs&per_page=1" 2>/dev/null \
    | grep '"sha":' | head -1 | sed -E 's/.*"([^"]+)".*/\1/' | cut -c1-7 || true
}

# Date stays the build date (extraction upgrade-order key: writing the
# srs commit date would stop the merged table extracting over an older
# bundled table stamped with a later build date). SHA is the rift-rules
# srs branch HEAD, same for all three files, matching the in-app update
# comparison so a fresh install does not re-download identical tables.
SNAPSHOT_DATE=$(date -u +%F)
SRS_SHA=$(branch_head_sha)
[ -n "$SRS_SHA" ] || SRS_SHA="unknown"

echo -n "$SNAPSHOT_DATE $SRS_SHA" > geoip-cn.version.txt
echo -n "$SNAPSHOT_DATE $SRS_SHA" > geosite-cn.version.txt
echo -n "$SNAPSHOT_DATE $SRS_SHA" > geosite-category-ads-all.version.txt
{
  echo "snapshot: $SNAPSHOT_DATE"
  echo "rift-rules srs: $SRS_SHA"
} > srs.commits.txt
echo "bundled versions: all=$SNAPSHOT_DATE $SRS_SHA (rift-rules srs)"
