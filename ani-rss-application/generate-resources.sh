#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")"
{
  git rev-parse --short HEAD 2>/dev/null || echo unknown
  git branch --show-current 2>/dev/null || echo unknown
} > src/main/resources/build_info
