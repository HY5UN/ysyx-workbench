#!/usr/bin/env bash
# 安装 mill 启动脚本 (与本机 /usr/local/bin/mill 相同), 校验哈希后加入 PATH.
# 启动脚本按各项目的 .mill-version 下载实际使用的 mill (npc 0.11.x, ysyxSoC 0.12.x).
# 需要 MILL_LAUNCHER_VERSION / MILL_LAUNCHER_SHA256, 由 .github/workflows/perf-cloud.yml 调用
set -euo pipefail

bin=$HOME/.local/bin
mkdir -p "$bin"
curl -fsSL -o "$bin/mill" \
  "https://repo1.maven.org/maven2/com/lihaoyi/mill-dist/$MILL_LAUNCHER_VERSION/mill-dist-$MILL_LAUNCHER_VERSION-mill.sh"
echo "$MILL_LAUNCHER_SHA256  $bin/mill" | sha256sum -c -
chmod +x "$bin/mill"
echo "$bin" >> "$GITHUB_PATH"
