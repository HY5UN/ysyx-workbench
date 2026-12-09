#!/usr/bin/env bash
# 生成 job summary, 并把本次结果与本 commit 的指标定义 (npc/perf-metrics.toml -> metrics.toml)
# 归档到 $ARCHIVE_BRANCH 分支的 runs/<commit>/.
# 由 .github/workflows/perf.yml 与 perf-cloud.yml 在仓库根目录调用, 即使前面的步骤失败也要运行.
#
# 环境变量:
#   PERF_CASES      本 workflow 运行的 "<BENCH>:<ARGS> ...", 每项应产生 sim-<BENCH>-<ARGS>.json
#   PERF_PPA        本 workflow 应产生的 PPA 数据名 (ppa / ppa-hier); 为空表示不做 PPA
#   ARCHIVE_BRANCH  归档分支
#   GITHUB_TOKEN 以及 GitHub Actions 提供的 GITHUB_* / RUNNER_TEMP
set -euo pipefail

out=npc/build/perf
summary=$GITHUB_STEP_SUMMARY
auth=(-c "http.$GITHUB_SERVER_URL/.extraheader=AUTHORIZATION: basic $(printf 'x-access-token:%s' "$GITHUB_TOKEN" | base64 -w0)")
ci_git=(-c user.name=ysyx-ci -c user.email=ysyx-ci@localhost)

data=$RUNNER_TEMP/perf-data
rm -rf "$data"
git worktree prune
git branch -D ci-perf-data >/dev/null 2>&1 || true
if git "${auth[@]}" fetch -q --no-tags origin "+refs/heads/$ARCHIVE_BRANCH:refs/remotes/origin/$ARCHIVE_BRANCH" 2>/dev/null; then
  git worktree add -q -b ci-perf-data "$data" "origin/$ARCHIVE_BRANCH"
else
  echo "远端还没有 $ARCHIVE_BRANCH 分支, 本次有结果可归档时创建"
  git worktree add -q --orphan -b ci-perf-data "$data"
fi
trap 'git worktree remove --force "$data"' EXIT

# commit message 中以 "Perf:" 开头的行是本次迭代的性能预期
note=$(git log -1 --format=%B "$GITHUB_SHA" | sed -n 's/^Perf:[[:space:]]*//p')
if [ -n "$note" ]; then
  { echo "### 本次迭代的预期"; echo; echo "commit message 中的 \`Perf:\` 行"; echo
    printf '%s\n' "$note" | sed 's/^/- /'; echo; } >> "$summary"
fi

# 本 commit 的指标定义; 历史 commit 重新运行时可能没有
defs=npc/perf-metrics.toml
[ -e "$defs" ] || { echo "::warning::$defs 不存在, 不计算关键指标, 也不检查屏蔽"; defs=; }
if [ -n "$defs" ] && ! python3 npc/scripts/perf_metrics.py check "$defs" >/dev/null; then
  echo "::error::$defs 有误, 见上一行"; defs=
fi

# <commit> <name>: 该数据是否被本 commit 指标定义中的 [[exclude]] 屏蔽 (npc/doc/perf-ci.md 4.2)
excluded() {
  [ -n "$defs" ] && python3 npc/scripts/perf_metrics.py excluded "$defs" "$1" "$2" >/dev/null
}

# 同一 commit 的 PPA 数据, 用于检查仿真假定的频率: 本次产生的优先, 否则用已归档的
# (云端 workflow 不做 PPA, 自托管 runner 通常已先归档了 ppa.json)
ppa_ref=
for p in "$out/${PERF_PPA:-ppa}.json" "$data/runs/$GITHUB_SHA/ppa.json"; do
  if [ -e "$p" ]; then ppa_ref=$p; break; fi
done

# 应当产生的数据, 各自独立报告和归档
names=${PERF_PPA:-}
for c in $PERF_CASES; do names="$names sim-${c%%:*}-${c#*:}"; done

archived=0
for name in $names; do
  f=$out/$name.json
  if [ ! -e "$f" ]; then
    echo "### $name 失败" >> "$summary"
    if [ -e "$out/$name.failed.json" ]; then
      echo "数据见 artifact 中的 $name.failed.json" >> "$summary"
    else
      echo "没有产生数据 (超时、卡死等结束方式不写出 JSON), 见 make 步骤的日志" >> "$summary"
    fi
    continue
  fi
  # 基线: 沿第一父提交向上找最近一个有同名数据且未被屏蔽的 commit; 基线的关键指标按它自己归档的定义计算
  opts=()
  [ -n "$defs" ] && opts=(--metrics "$defs")
  for c in $(git rev-list --first-parent --skip=1 --max-count=200 "$GITHUB_SHA"); do
    if [ -f "$data/runs/$c/$name.json" ] && ! excluded "$c" "$name"; then
      opts+=(--base "$data/runs/$c/$name.json")
      [ -e "$data/runs/$c/metrics.toml" ] && opts+=(--base-metrics "$data/runs/$c/metrics.toml")
      break
    fi
  done
  if excluded "$GITHUB_SHA" "$name"; then
    echo "> [!NOTE]" >> "$summary"
    echo "> 本 commit 的 $name 被 \`$defs\` 中的 \`[[exclude]]\` 屏蔽, 归档后不显示在 dashboard 中" >> "$summary"
    echo >> "$summary"
  fi
  # 同一 commit 中, 定义引用的字段应都在数据中
  if [ -n "$defs" ] && ! python3 npc/scripts/perf_metrics.py check "$defs" --data "$f" --github 2>&1; then
    echo "> [!WARNING]" >> "$summary"
    echo "> \`$defs\` 引用了 $name 中没有的字段, 相关指标不显示, 见 report 步骤的警告" >> "$summary"
    echo >> "$summary"
  fi
  if [[ $name == sim-* && -n $ppa_ref ]]; then opts+=(--ppa "$ppa_ref"); fi
  python3 npc/scripts/perf_report.py "$f" "${opts[@]}" >> "$summary"

  if python3 -c 'import json, sys; sys.exit(not json.load(open(sys.argv[1]))["meta"].get("dirty"))' "$f"; then
    echo "::warning::$name: meta.dirty = true, 不归档"
    continue
  fi
  mkdir -p "$data/runs/$GITHUB_SHA"
  cp "$f" "$data/runs/$GITHUB_SHA/"
  archived=1
done

# 只归档 master 上的结果; 同一 commit 重新运行时覆盖
[ $archived = 1 ] && [ "$GITHUB_REF" = refs/heads/master ] || exit 0
git log -1 --format='%H%n%ad%n%n%B' "$GITHUB_SHA" > "$data/runs/$GITHUB_SHA/commit.txt"
[ -n "$defs" ] && cp "$defs" "$data/runs/$GITHUB_SHA/metrics.toml"
git -C "$data" add runs
git -C "$data" diff --cached --quiet && exit 0
git -C "$data" "${ci_git[@]}" commit -q -m "perf: $(git log -1 --format='%h %s' "$GITHUB_SHA")"

# 两个 workflow 可能同时归档同一 commit: 推送被拒时变基到远端最新再试.
# 双方写入不同的文件, commit.txt 与 metrics.toml 内容相同, 变基不会冲突
for i in 1 2 3 4 5; do
  if git -C "$data" "${auth[@]}" push -q origin "HEAD:refs/heads/$ARCHIVE_BRANCH"; then
    echo "已归档到 $ARCHIVE_BRANCH:runs/$GITHUB_SHA/"
    echo "archived=1" >> "${GITHUB_OUTPUT:-/dev/null}" # perf-cloud.yml 据此决定是否重新部署 dashboard
    exit 0
  fi
  echo "推送被拒 (第 $i 次), 变基到远端最新后重试"
  sleep $((i * 5))
  git -C "$data" "${auth[@]}" fetch -q --no-tags origin "$ARCHIVE_BRANCH"
  git -C "$data" "${ci_git[@]}" rebase -q FETCH_HEAD
done
echo "::error::归档推送失败"
exit 1
