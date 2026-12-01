# 性能评估与 CI

每次 push 到 master，CI 在 ysyxSoC 上对每个 benchmark 运行 `make perf-sim`，再运行一次 `make perf-ppa`，把得到的 JSON 归档到 `perf-data` 分支，在 job summary 中与基线对比，并把全部归档数据生成趋势页面部署到 GitHub Pages。

## 1. 组成

| 文件 | 作用 |
|---|---|
| `npc/Makefile` | `perf-sim` / `perf-ppa` / `perf` 入口 |
| `npc/csrc/utils/performance_event.cpp` | 仿真器写出 sim JSON（`perf_write_json`） |
| `npc/src/main/scala/utils/Perf.scala` | 计数器与参数的声明、性能计数窗口、ebreak 时经 DPI-C 报告 |
| `npc/scripts/ppa.py` | 从 yosys-sta 结果目录提取 PPA，写出 ppa JSON |
| `npc/scripts/perf_report.py` | 对比两份同 `kind` 的 JSON，输出 Markdown；本地也可用 |
| `npc/scripts/perf_dashboard.py` / `.html` | 把 `perf-data` 的全部归档生成趋势页面（脚本 + 页面模板），见 4.3 |
| `.github/workflows/perf-cloud.yml` | GitHub 托管 runner，当前使用的 CI |
| `.github/workflows/perf.yml` | 自托管 runner（本机 WSL），当前停用（文件中注释掉了 push 触发），见 4.7 |
| `.github/scripts/` | `fetch-deps.sh`（am-kernels / nvboard）、`report.sh`（报告与归档）、`install-mill.sh` |
| `.github/actions/setup-tools` | 云端安装 oss-cad-suite、Java、mill，恢复 mill 依赖缓存 |

## 2. 入口

```bash
make perf-sim BENCH=microbench ARGS=test [PERF_CPU_MHZ=500]  # -> build/perf/sim-<BENCH>-<ARGS>.json
make perf-ppa [PERF_CPU_MHZ=500] [SYN_FLATTEN=1]              # -> build/perf/ppa.json (SYN_FLATTEN=0: ppa-hier.json)
make perf BENCH=... ARGS=...                                  # 依次执行以上两步
```

- 只在 ysyxSoC 上评估。设备频率固定 100MHz，访存延迟系数 `SOC_DELAY_R = PERF_CPU_MHZ / 100`，启动时经 plusarg `+soc_delay_q16` 传入 delayer，改它无需重新生成 Verilog 或重编仿真器。
- `PERF_CPU_MHZ` 在仿真中校准访存延迟、换算 `time_us`，在 PPA 中作为约束频率，两步必须相同。
- 两步互不依赖、不合并，由读取方按 commit 组合（如每面积性能）。PPA 与 benchmark 无关，每个 commit 一份。
- perf 构建（`-DPERF_BUILD`）关闭 difftest、trace、NVBoard，仿真超时放宽到 330 分钟（`npc/csrc/config.h`）。
- 失败时返回非 0：
  - `perf-sim`：bad trap 时数据改名为 `.failed.json`。计数器只在 ebreak 时由 RTL 报告，所以超时、卡死、difftest 不一致等结束方式不写出 JSON。
  - `perf-ppa`：综合 / STA 失败或 `stable` 任一字段解析失败时不写出文件。
  - `fmax_mhz < PERF_CPU_MHZ` 只警告（性能数据偏乐观）。

## 3. 数据格式

字段定义、版本规则与关键指标的计算方式见 [perf-schema.md](perf-schema.md)。当前为 schema 1，计数器（`dbg_` 开头的诊断计数器除外）与参数的名字集合已冻结，任何增删都要升级 schema。

## 4. CI

### 4.1 perf-cloud.yml

| job | 内容 |
|---|---|
| `soc` | 以 ysyxSoC 的 gitlink 哈希为 key 缓存 `ysyxSoC/build/` 与 `ysyxSoC/perip/`（仿真只需这两个目录）。未命中时 `make -C patch apply-ysyxSoC` + `make -C ysyxSoC verilog`，约 1 小时 |
| `sim` | 恢复上述缓存，逐项 `make perf-sim`，上传 artifact `data-sim`。`microbench:train` 约 30 分钟 |
| `ppa` | 与上面并行。还原 yosys-sta，下载 iEDA / PDK（4.5），`make perf-ppa`，上传 `data-ppa` 和 `ppa-reports` |
| `report` | `if: always()`，下载 `data-*` 后运行 `report.sh` |
| `dashboard` | `report` 推送了新归档（输出 `archived=1`）或手动触发时勾选 `dashboard_only` 时运行，生成趋势页面并上传为 artifact `github-pages`，见 4.3 |
| `deploy` | `dashboard` 成功后用 `actions/deploy-pages` 部署到 Pages。单独成一个 job：与上传在同一 job 时，部署偶尔查不到刚上传的 artifact |

- 每个 job 上限 6 小时；单个 benchmark 必须在其内跑完，更长的只能放到自托管 runner（上限 5 天）。
- 缓存（Actions → Caches）：`ysyxsoc-verilog-<gitlink>`、`oss-cad-suite-<tag>`、`mill-npc-<构建文件哈希>`。7 天未用或总量超 10 GB 时被清理；要强制重新生成 ysyxSoC Verilog，删除对应缓存即可。

### 4.2 报告与归档（report.sh）

- 应产生的数据：`PERF_PPA`（为空表示不做 PPA）与 `PERF_CASES` 每项一份；缺失的标记为失败。
- 基线：沿第一父提交向上找最近一个在 `perf-data` 中有同名文件的 commit，每个文件分别查找。
- commit message 中以 `Perf:` 开头的行作为本次预期列在报告最前。
- 只归档 master 上 `meta.dirty = false` 的文件到 `runs/<完整哈希>/`，另写 `commit.txt`；重新运行覆盖。
- 手动屏蔽：`runs/<commit>/excluded`（全部数据）或 `runs/<commit>/<名字>.excluded`（单份），内容为原因。被屏蔽的数据不作为基线，也不显示在趋势页面中（页面只列出原因）；文件本身保留，同一 commit 重新运行后仍然屏蔽。直接在 GitHub 网页上操作：
  - 屏蔽：切到 `perf-data` 分支，进入 `runs/<commit>/`，Add file → Create new file，文件名填 `excluded` 或 `<名字>.excluded`，内容写原因，提交到 `perf-data`。
  - 取消：打开标记文件，Delete file。
  - 改完后页面不会自动更新（`perf-data` 中没有 workflow 文件，推送它不触发任何 workflow），需手动触发 perf-cloud 并勾选 `dashboard_only`。
- 推送被拒时变基重试（两个 workflow 可能同时归档）。双方只能写不同的文件，否则变基冲突，见 4.7。

### 4.3 趋势页面（GitHub Pages）

- `perf_dashboard.py` 直接读取 git 对象（默认 `origin/perf-data`），按 master 的第一父提交顺序排列各 commit，输出数据内嵌的 `index.html` 与 `data.json`。页面的派生指标按 [perf-schema.md](perf-schema.md) 2.7 计算，计数器列表从数据中读取，增删计数器不用改页面。
- 在同一次 run 里接在 `report` 之后：`report.sh` 用 `github.token` 推送，这种推送不会触发其他 workflow。`dashboard` 带 `always()`，sim 或 ppa 一方失败时另一方的数据照常归档、页面照常更新。
- 只改 `npc/scripts/perf_dashboard.*` 不触发 workflow。要重新部署（改了页面，屏蔽了数据，或手动补了 `perf-data`），手动触发 perf-cloud 并勾选 `dashboard_only`：跳过 soc / sim / ppa / report，使用单独的并发组，不必排在正在运行的仿真后面。
- 只在 master 上部署；`github-pages` environment 默认只允许默认分支。部署之间共用并发组 `pages`，每次都读取最新的 `perf-data`。
- 首次使用前在 Settings → Pages 中把 Source 设为 “GitHub Actions”。
- 本地预览：

```bash
git fetch origin perf-data:refs/remotes/origin/perf-data
python3 npc/scripts/perf_dashboard.py -o /tmp/perf-dashboard   # 然后用浏览器打开 /tmp/perf-dashboard/index.html
```

### 4.4 与本机一致的工具版本

cycles 取决于 RTL、程序二进制（gcc 版本）和仿真器，PPA 取决于 yosys / iEDA / PDK。版本固定在 `perf-cloud.yml` 顶部 env，本机升级后要同步修改：

| 依赖 | 云端 |
|---|---|
| 系统 | `ubuntu-24.04` |
| Verilator、yosys | `OSS_CAD_SUITE_TAG`（与本机 `~/oss-cad-suite` 相同） |
| RISC-V gcc | apt `g++-riscv64-linux-gnu`；与本机一样注释掉 `gnu/stubs.h` 中的 `stubs-ilp32.h` |
| mill | 启动脚本 `MILL_LAUNCHER_VERSION` / `_SHA256`，按各项目 `.mill-version` 下载实际版本 |
| iEDA、PDK | `CI_ASSETS_URL` / `CI_ASSETS_SHA256`，见 4.5 |

### 4.5 iEDA 与 PDK

不在任何仓库中。云端使用本机 `~/ysyx-ci/yosys-sta` 中 `bin/iEDA` 与 `pdk/nangate45/` 的打包，作为本仓库 pre-release（tag `ci-assets-ieda-<版本>`）的附件。运行时依赖 `libunwind8`、`libtbb12`。`icsprout55` 不得公开发布。

更换 iEDA：替换 `~/ysyx-ci/yosys-sta/bin/iEDA` 后重新打包，新建 pre-release 上传（旧的保留，供历史 commit 重新运行），再改 `CI_ASSETS_URL` / `CI_ASSETS_SHA256`。

```bash
cd ~/ysyx-ci/yosys-sta
tar --owner=0 --group=0 --numeric-owner -cf - bin/iEDA pdk/nangate45 | zstd -19 -T0 -o ~/ysyx-ci/release/ieda-<版本>-nangate45.tar.zst
sha256sum ~/ysyx-ci/release/ieda-<版本>-nangate45.tar.zst
```

### 4.6 实现上的约束

- 不能用 `actions/checkout`：本仓库的 gitlink 没有 `.gitmodules`，它执行的 `git submodule foreach` 会报错。各 job 手动 fetch 并 `git checkout -B ci`（根 Makefile 的 tracer 需要具名分支和提交者身份）。
- 嵌入仓库（ysyxSoC、yosys-sta）由 "上游 + `patch/`" 还原，CI 校验还原出的 HEAD 等于 gitlink。本地改动后必须 `make -C patch export-<仓库>` 再提交；`patch/Makefile` 会拒绝提交者或时间与作者不同的 commit（还原后哈希会变）。
- ysyxSoC 的 `.gitmodules` 用 SSH 地址引用 rocket-chip，CI 中改写为 https；rocket-chip 的补丁由 ysyxSoC 的 `make dev-init` 打上。
- CI 用上游 am-kernels（`AM_KERNELS_REV`），本地 `am-kernels/benchmarks/microbench/src/bench.c` 有改动，因此本地数据与 CI 有少量差别。

### 4.7 自托管 runner（perf.yml）

当前停用。重新启用前：

- **PPA 只保留一个来源**：两个 workflow 都写 `runs/<sha>/ppa.json` 时，内容不同就会在归档时冲突。去掉 `perf.yml` 中的 `make perf-ppa` 并把 `PERF_PPA` 设为空，或去掉云端的 `ppa` job。
- runner 在 `~/actions-runner`（标签 `ysyx`，systemd 服务 `actions.runner.HY5UN-ysyx-workbench.wsl`，`sudo ./svc.sh start|stop`）。job 只读取 `.path` 与 `.env`，不读 `~/.bashrc`。
- iEDA / PDK 从 `${YSYX_CI_ASSETS:-~/ysyx-ci}/yosys-sta` 链接进 yosys-sta。工作区保留，ysyxSoC / yosys-sta 在 gitlink 不变时复用。

安全：仓库公开，任何 workflow 都不得加 `pull_request` 触发；Settings → Actions → General 中保持 "Require approval for all external contributors"。

## 5. 常见修改

| 需求 | 做法 |
|---|---|
| 增加 benchmark | 改 workflow 中 `PERF_CASES` 默认值，或手动触发时填 `cases` |
| 各模块面积 | 手动触发，`syn_flatten` 选 `0`，结果为 `ppa-hier`，与展平数据分开对比 |
| 升级 am-kernels / nvboard | 改 `*_REV`（完整哈希，两个 workflow 都要改）；程序变化会改变 cycles，在 commit message 中说明 |
| 增删计数器 / 参数 | 在模块中 `Perf.acc` / `Perf.param`；`PERF_SCHEMA` 加 1，在 `perf-schema.md` 新增一节，按需更新仪表盘。`dbg_` 诊断计数器可直接增删，只更新 `perf-schema.md` 的诊断计数器表 |
| 改 `stable` / `meta` / 窗口语义 | `schema` 加 1，同步修改 `performance_event.cpp`、`ppa.py`、`perf_report.py` 与 `perf-schema.md` |
| 屏蔽异常数据 | 在 GitHub 网页上往 `perf-data` 的 `runs/<commit>/` 新建 `excluded` 或 `<名字>.excluded`，再以 `dashboard_only` 手动重新部署（4.2） |
| 趋势页面增加图表或派生指标 | 改 `perf_dashboard.html` 中的 `M`（指标）与 `SECTIONS`（图表），然后以 `dashboard_only` 手动重新部署 |
| 本地对比两份数据 | `git show origin/perf-data:runs/<commit>/<名字>.json > x.json`，再 `python3 npc/scripts/perf_report.py <本次> --base <基线>` |
