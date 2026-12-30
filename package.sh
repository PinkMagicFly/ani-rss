#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ -n $(git status --porcelain) ]]; then
  echo "请在干净提交上构建" >&2
  exit 1
fi
mvn -B clean package
cd ani-rss-application/target
sha256sum ani-rss.jar > ani-rss.jar.sha256
