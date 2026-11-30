# 性能 CI

每次 push 到 master，CI 会在 ysyxSoC 上对每个 benchmark 运行 `make perf-sim`，再运行一次 `make perf-ppa`（见 [perf-interface.md](perf-interface.md)），把得到的 JSON 各自归档到 `perf-data` 分支，并在 job summary 里分别和最近一个有同名数据的祖先 commit 对比。

有两个 workflow，结果归档到同一个分支：

- `.github/workflows/perf.yml`：自托管 runner（本机 WSL），运行短的 benchmark（默认 `microbench:test`）和 PPA，见第 1～6 节；
- `.github/workflows/perf-cloud.yml`：GitHub 托管的 runner，运行耗时长的 benchmark（默认 `microbench:train`）和 PPA，见第 7 节。

两个 workflow 都会产生 PPA，同时启用时只能保留一个来源（见 7.2）。目前本机 runner 已停用，`perf.yml` 在网页上处于 Disabled 状态。

两者共用 `.github/scripts/` 中的脚本（拉取 am-kernels / nvboard、生成报告并归档）。对比脚本是 `npc/scripts/perf_report.py`（本地也能用，见第 4 节）。

## 1. 为什么用自托管 runner

GitHub 提供的 runner 上没有 iEDA、PDK、Verilator 5、oss-cad-suite 和 RISC-V 工具链，每次都从头安装太慢。ysyxSoC 的 Verilog 还需要用 mill 编译 rocket-chip 才能生成。所以 CI 跑在本机（WSL）上：

- 用的是本机已经装好的工具；
- 工作区在 runner 目录里保留，ysyxSoC 和 yosys-sta 只有 gitlink 变化时才重新还原；
- npc、AM、am-kernels 每次都从零构建，保证结果只取决于 commit。

一次运行的流程：

1. 检出 commit，清除上次的构建产物；
2. 按 `patch/` 还原 ysyxSoC 和 yosys-sta（gitlink 没变时复用），增量生成 `ysyxSoCFull.v`；
3. 把 runner 上固定目录中的 `bin/`（iEDA）和 `pdk/` 链接进 yosys-sta；
4. 从上游拉取固定 commit 的 am-kernels 和 nvboard；
5. 对 `PERF_CASES` 中的每一项运行 `make perf-sim`，再运行一次 `make perf-ppa`。各项互不依赖，一项失败不影响其余项；
6. 生成对比报告，归档到 `perf-data`，上传 artifact。

## 2. 一次性搭建

以下命令都在 WSL 里执行。

### 2.1 准备 iEDA 和 PDK

这两样不在任何仓库里。复制一份给 CI 专用，这样本地更换 iEDA 不会悄悄影响 CI 的数据：

```bash
mkdir -p ~/ysyx-ci/yosys-sta
cp -a ~/ysyx-workbench/npc/tools/yosys-sta/bin ~/ysyx-workbench/npc/tools/yosys-sta/pdk ~/ysyx-ci/yosys-sta/
```

如果想换一个位置，在 runner 的 `.env` 里设置 `YSYX_CI_ASSETS=<目录>`（见 2.3）。以后更换 iEDA 时，替换 `~/ysyx-ci/yosys-sta/bin/iEDA` 即可。STA 会自动重跑；新的 `ieda_version` 和基线不同，报告里会提示 PPA 数据不可比较。

### 2.2 注册 runner

1. 在 GitHub 仓库页面打开 **Settings → Actions → Runners → New self-hosted runner**，选 **Linux / x64**。页面上会给出下载和配置命令，其中的 token 一小时内有效。
2. 按页面上的命令下载并解压到 `~/actions-runner`，然后执行配置。配置时的 PATH 会被记进 runner 目录下的 `.path`。WSL 的 PATH 里混有大量 Windows 路径（`/mnt/c/...`），所以这里显式给出一个只含 Linux 工具的 PATH：

   ```bash
   cd ~/actions-runner
   PATH=$HOME/.local/bin:$HOME/oss-cad-suite/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
     ./config.sh --url https://github.com/<用户名>/ysyx-workbench --token <页面上的 token> --labels ysyx --name wsl --unattended
   ```

   workflow 里写的是 `runs-on: [self-hosted, ysyx]`，所以标签 `ysyx` 必须加上。

### 2.3 检查环境

runner 运行 job 时**不会**读取 `~/.bashrc`，它只用 `~/actions-runner/.path` 里的 PATH 和 `.env` 里的环境变量。打开这两个文件确认一下：

- `.path` 中能找到 `verilator`、`yosys`、`mill`、`java`、`riscv64-linux-gnu-gcc`、`python`；
- 需要额外的变量时，按 `KEY=VALUE` 一行一个写进 `.env`，比如 `YSYX_CI_ASSETS=/home/<用户>/ysyx-ci`。

`NPC_HOME`、`AM_HOME` 等变量由 workflow 设置，指向 runner 的工作区，不需要写进去。

### 2.4 启动 runner

两种方式任选一种：

```bash
./run.sh                                  # 前台运行，适合先试一次，Ctrl-C 停止
```

```bash
sudo ./svc.sh install $USER && sudo ./svc.sh start   # 注册为 systemd 服务（/etc/wsl.conf 已开启 systemd）
```

在 **Settings → Actions → Runners** 里看到 runner 状态为 Idle 就说明连上了。

**WSL 没有运行时 runner 是离线的。** 这时 push 触发的 job 会排队等待，最多等 24 小时，runner 上线后会自动开始。

### 2.5 安全

自托管 runner 会在本机执行仓库里的代码，而本仓库是公开的。`perf.yml` 只响应 `push` 和手动触发（`workflow_dispatch`），这两种都需要仓库写权限。

但这还不够。对于 `pull_request` 事件，GitHub 运行的是 **PR 里的** workflow 文件。任何人都可以 fork 仓库，加一个 `on: pull_request`、`runs-on: self-hosted` 的 workflow，再提交 PR，在你的机器上执行命令。因此必须做到：

- 在 **Settings → Actions → General → Approval for running fork pull request workflows from contributors** 中选择 **Require approval for all external contributors**。这样外部 PR 的 workflow 必须经你批准才会运行。
- 不批准任何改动了 `.github/` 的外部 PR 运行 workflow。
- 自己的 `perf.yml` 永远不加 `pull_request` 触发。

如果不需要公开仓库，改成私有仓库是最彻底的办法。

## 3. 第一次运行

1. 提交 `.github/workflows/perf.yml`、`npc/scripts/perf_report.py` 和 `.gitignore` 的改动，然后 push。也可以在 **Actions → perf → Run workflow** 手动触发。
2. 第一次运行最慢：
   - 克隆 ysyxSoC，再由 ysyxSoC 的 `make dev-init` 初始化子模块 rocket-chip，并打上 ysyxSoC 自带的 `patch/rocket-chip.patch`；
   - 用 mill 编译 rocket-chip，生成 `ysyxSoCFull.v`，耗时几十分钟。

   之后 ysyxSoC 的 gitlink 不变，这一步就会被跳过，整个 job 大约是"编译 npc + Verilator + 仿真 + 综合 + STA"的时间。
3. 遇到失败时，先看是哪一步失败，再看最后一步上传的 artifact：
   - `npc/build/perf/` 下的 JSON（包括 `.failed.json`，只有仿真会产生）；
   - yosys-sta 的报告和日志。

## 4. 使用结果

### 4.1 job summary

每个 run 的 Summary 页面先列出 commit message 中的 `Perf:` 行（见 4.2），然后 PPA 和每个 benchmark 各占一节，每节包括：

- 冻结指标（`stable`）的基线值、本次值和相对变化。变化超过 0.1% 时用 🟢 / 🔴 标出变好还是变差。
- 折叠起来的变化列表：`counters`、`params` 中变化了的项。
- 警告，以下情况都会出现：
  - 运行或综合条件与基线不同（频率、PDK、工具版本、是否展平等）；
  - `fmax` 低于约束频率（即假定的 CPU 频率）；
  - 仿真假定的 CPU 频率与 PPA 的约束频率不同；
  - 工作区不干净。

失败或没有产生数据的项单独列出。

**基线**按文件分别查找：沿第一父提交往上，最近一个在 `perf-data` 里有同名数据的 commit。所以中间有 commit 没触发 CI（比如只改了文档），或者某个 commit 只有 PPA 没有仿真数据，都不影响对比。

### 4.2 写下每次迭代的预期

在 commit message 里加以 `Perf:` 开头的行，写下这次改动预期的效果和原因。CI 会把这些行放在所有对比表上方，方便和实际结果对照：

```
ICache 改为 2 路组相联

Perf: icache_misses 下降约 30%, IPC +5% (冲突缺失减少)
Perf: 面积 +8% (多一组 tag 和 PLRU 状态)
```

实际结果和预期不符时，就是需要解释或继续排查的地方。

### 4.3 归档数据

`perf-data` 是一个孤儿分支（和 master 没有共同历史），目录结构如下：

```
runs/<完整 commit 哈希>/
  sim-<BENCH>-<ARGS>.json  make perf-sim 的输出, 每个 benchmark 一份
  ppa.json                 make perf-ppa 的输出 (手动选择不展平时为 ppa-hier.json)
  commit.txt               commit 哈希、时间和完整 commit message
```

格式见 perf-interface.md。两种数据不合并，需要组合时（如每面积性能）按 commit 读取两份文件。

- 只归档 master 上 `meta.dirty = false` 的结果，每个文件单独判断；同一个 commit 重新运行会覆盖。
- 在本地读取数据：

  ```bash
  git fetch origin perf-data
  git show origin/perf-data:runs/<commit>/sim-microbench-test.json
  ```

- 本地对比任意两份同类数据（两份 sim 或两份 ppa）：

  ```bash
  python3 npc/scripts/perf_report.py <本次.json> --base <基线.json>
  ```

## 5. 常见修改

| 需求 | 做法 |
|---|---|
| 增加 benchmark | 修改 workflow 中 `PERF_CASES` 的默认值，如 `microbench:test coremark:`。几分钟内能跑完的放在 `perf.yml`，更长的放在 `perf-cloud.yml` |
| 看各模块面积 | 手动触发，`syn_flatten` 选 `0`，PPA 结果名为 `ppa-hier`，和展平的数据分开对比；仿真数据不受影响 |
| 升级 am-kernels / nvboard | 修改 workflow 中的 `*_REV`（完整哈希）。am-kernels 的程序变了，cycles 也会变，这时要在 commit message 里说明 |
| 改 ysyxSoC / yosys-sta | 在嵌入仓库里 commit，再执行 `make -C patch export-<仓库>`，最后提交主仓库。忘了 export 的话，CI 会在还原时报错 |

## 6. 本地与 CI 的差异

CI 使用上游原版的 am-kernels。本地的 `am-kernels/benchmarks/microbench/src/bench.c` 有改动：默认参数不同，结尾多一行 `printf`。所以本地 `make perf-sim` 的指令数和周期数会和 CI 有少量差别。要让两边一致，可以恢复本地文件：

```bash
git -C ~/ysyx-workbench/am-kernels checkout benchmarks/microbench/src/bench.c
```

CI 中 `make` 调用根 Makefile 的 tracer 时，tracer commit 只会留在 runner 工作区的本地分支里，不会被推送。

## 7. 云端 runner（perf-cloud.yml）

GitHub 托管的 runner 对公开仓库免费、不需要本机开着，但每个 job 都是全新的虚拟机，单个 job 最长 6 小时。`perf-cloud.yml` 因此把准备工作、仿真、PPA 和报告拆成单独的 job，各自计时：

| job | 内容 | 耗时 |
|---|---|---|
| `soc` | 以 ysyxSoC 的 gitlink 哈希为 key，缓存仿真用到的 `ysyxSoC/build/`（`ysyxSoCFull.v`）和 `ysyxSoC/perip/`。未命中时按 `patch/` 还原 ysyxSoC（含 `make dev-init`），用 mill 生成 Verilog 后保存 | 命中时几秒；未命中时克隆 rocket-chip 并编译，约 1 小时 |
| `sim`（依赖 `soc`） | 恢复上面的缓存（不需要 ysyxSoC 的 git 仓库），对 `PERF_CASES` 逐项运行 `make perf-sim`，结果上传为 artifact `data-sim` | 取决于 benchmark，必须在 6 小时内结束；`microbench:train` 约 30 分钟 |
| `ppa`（与上面并行） | 按 `patch/` 还原 yosys-sta，下载 iEDA 与 PDK（见 7.3），运行 `make perf-ppa`，结果上传为 `data-ppa`，报告与日志上传为 `ppa-reports` | 几分钟 |
| `report`（依赖 `sim`、`ppa`） | 下载 `data-*`，生成 job summary 并归档。任一方失败时照常报告另一方 | 1 分钟以内 |

`sim` 和 `ppa` 用到的工具由 `.github/actions/setup-tools` 统一安装。

### 7.1 与本机对齐的环境

cycles 只取决于 RTL、程序二进制和仿真器，以下几项与本机一致，云端数据就能和本地直接比较：

| 依赖 | 做法 |
|---|---|
| 系统 | `ubuntu-24.04`，与本机相同 |
| Verilator、yosys | oss-cad-suite 的固定 release（`OSS_CAD_SUITE_TAG`），与本机 `~/oss-cad-suite` 相同；整个目录缓存 |
| iEDA、PDK | 本机 `~/ysyx-ci/yosys-sta` 的副本，见 7.3 |
| RISC-V gcc | apt 的 `g++-riscv64-linux-gnu`（13.3），并像本机一样注释掉 `gnu/stubs.h` 中的 `stubs-ilp32.h`。gcc 版本决定 microbench 二进制，从而影响指令数 |
| mill | 与本机相同的 1.1.6 启动脚本（校验哈希），按 `.mill-version` 下载实际版本；npc 的 Chisel 依赖按构建文件缓存 |
| Java | `actions/setup-java` 安装 Temurin 17 |

本机升级其中任何一项后，要同步修改 `perf-cloud.yml` 顶部的版本号。

### 7.2 限制

- **单个 benchmark 必须在 6 小时内跑完。** job 超时设为 350 分钟；perf 构建的仿真器在 330 分钟时自行超时退出（`npc/csrc/config.h` 的 `MAX_SIM_TIME_MINUTES`），日志中能看到 `[TIMEOUT]` 和最后提交的 PC。超时不写出 JSON，报告中显示为"没有产生数据"。Verilator 仿真是单线程的，云端单线程性能一般不如台式机，预计比本机慢 1.5～2 倍，第一次运行后看 `sim_seconds` 估算余量。更长的 benchmark 只能放回自托管 runner（自托管 job 上限为 5 天）。
- **缓存 7 天没用会被清理**，总量超过 10 GB 时也会清理最旧的。之后的第一次运行 `soc` job 会冷启动，并重新下载 oss-cad-suite（约 700 MB）。
- **PPA 只能有一个来源。** 两个 workflow 同时启用时都会写 `runs/<sha>/ppa.json`；工具和 PDK 完全一致时内容相同，否则归档时变基冲突、推送失败。重新启用本机 runner 前，先把 `perf.yml` 的 `PERF_PPA` 设为空并去掉其中的 `make perf-ppa`，或者反过来去掉云端的 `ppa` job。
- **两个 workflow 同时归档**时，后推送的一方被拒后会变基到远端最新再重试。双方写入不同的文件（或内容相同的 `commit.txt`），不会冲突。
- 云端虚拟机用完即销毁，比自托管 runner 安全，但 `perf-cloud.yml` 仍只响应 `push` 和手动触发，与 `perf.yml` 保持一致。

手动触发时，在 **Actions → perf-cloud → Run workflow** 中填写 `cases`；需要各模块面积时 `syn_flatten` 选 `0`。

### 7.3 iEDA 与 PDK

iEDA 和 PDK 不在任何仓库里。云端使用本机 `~/ysyx-ci/yosys-sta` 的副本，打包后作为本仓库的 Release 附件发布，`ppa` job 下载并校验 sha256 后解压进 yosys-sta：

- 内容：`bin/iEDA` 与 `pdk/nangate45/`（`iEDA-old` 与 `icsprout55` 用不到，不发布）。
- 当前版本：tag `ci-assets-ieda-g65c39fd`，地址与 sha256 写在 `perf-cloud.yml` 的 `CI_ASSETS_URL` / `CI_ASSETS_SHA256`。
- iEDA 的运行时依赖 `libunwind8`、`libtbb12` 由 apt 安装。

更换 iEDA 时：

1. 替换 `~/ysyx-ci/yosys-sta/bin/iEDA`，再重新打包：

   ```bash
   cd ~/ysyx-ci/yosys-sta
   tar --owner=0 --group=0 --numeric-owner -cf - bin/iEDA pdk/nangate45 | zstd -19 -T0 -o ~/ysyx-ci/release/ieda-<版本>-nangate45.tar.zst
   sha256sum ~/ysyx-ci/release/ieda-<版本>-nangate45.tar.zst
   ```

2. 在 GitHub 上新建一个 pre-release（tag 如 `ci-assets-ieda-<版本>`），上传这个文件。旧的 Release 保留，历史 commit 重新运行时还要用。
3. 修改 `perf-cloud.yml` 中的 `CI_ASSETS_URL` 和 `CI_ASSETS_SHA256`。新的 `ieda_version` 与基线不同，报告会提示 PPA 数据不可比较。
