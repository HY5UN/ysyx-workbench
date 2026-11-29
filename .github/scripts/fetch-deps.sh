#!/usr/bin/env bash
# 拉取测试所需的上游仓库, 固定到 AM_KERNELS_REV / NVBOARD_REV (需要完整哈希).
# 由 .github/workflows/perf.yml 与 perf-cloud.yml 在仓库根目录调用
set -euo pipefail

fetch() { # <url> <commit> <dir>
  rm -rf "$3"
  git init -q "$3"
  git -C "$3" fetch -q --depth 1 "$1" "$2"
  git -C "$3" checkout -q FETCH_HEAD
  echo "$3: $(git -C "$3" log -1 --format='%h %s')"
}

fetch "$AM_KERNELS_URL" "$AM_KERNELS_REV" am-kernels
fetch "$NVBOARD_URL" "$NVBOARD_REV" nvboard
