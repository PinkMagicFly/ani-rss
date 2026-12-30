#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ $# != 1 || ! $1 =~ ^v1\.[0-9]+$ ]]; then
  echo '用法 ./new_version.sh v1.11' >&2
  exit 1
fi
if git show-ref --verify --quiet "refs/tags/$1"; then
  echo "本地标签已存在 $1" >&2
  exit 1
fi
mvn -B versions:set -DnewVersion="$1" -DgenerateBackupPoms=false
