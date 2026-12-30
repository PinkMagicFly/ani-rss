#!/usr/bin/env bash
set -euo pipefail
version=${1:?Maven version}
out=${2:?Maven output directory}
revision=$(git rev-parse --verify HEAD)
[[ $version =~ ^v1\.[0-9]+$ && $revision =~ ^[0-9a-f]{40}$ ]]
mkdir -p "$out"
printf 'version=%s\nrevision=%s\ncreated=%s\n' "$version" "$revision" "$(date -u +%FT%TZ)" > "$out/build_info"
