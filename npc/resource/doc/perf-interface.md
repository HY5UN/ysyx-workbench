# 性能与 PPA 评估接口规范

本文档约定 `make perf-sim` / `make perf-ppa` 的入口、输出文件与 JSON 字段。分析脚本只依赖这里列出的内容；入口背后的实现（仿真流程、SoC 配置、报告格式等）可以随仓库自由演进。

状态：已实现。

## 1. 入口

### 1.1 用法

在 `npc/` 下执行：

```bash
make perf-sim BENCH=<name> ARGS=<mainargs> [PERF_CPU_MHZ=500]   # 仿真, 每个 benchmark 一份数据
make perf-ppa [PERF_CPU_MHZ=500] [SYN_FLATTEN=1]                 # 综合与 STA, 每个 commit 一份数据
make perf BENCH=<name> ARGS=<mainargs> [...]                     # 依次执行以上两步
```

| 变量 | 默认值 | 说明 |
|---|---|---|
| `BENCH` | `microbench` | am-kernels 中的程序（`benchmarks/` 或 `kernels/` 下） |
| `ARGS` | `test` | 传给程序的 mainargs（与历史数据一致） |
| `PERF_CPU_MHZ` | `500` | 假定的 CPU 频率：仿真中用于校准访存延迟、换算执行时间；PPA 中作为综合与 STA 的约束频率。两步必须使用同一个值 |
| `SYN_FLATTEN` | `1` | 只影响 PPA。`1` 展平后综合；`0` 保留层次，额外报告各模块面积（数据不可与展平的比较，见 3.3） |

- **只在 ysyxSoC 上评估性能，永不在 NPC 平台上评估。**
- 设备频率固定为 100MHz，访存延迟系数 `SOC_DELAY_R = PERF_CPU_MHZ / 100`，默认为 5。该值在仿真启动时通过 plusarg `+soc_delay_q16` 传入 delayer，修改它无需重新生成 Verilog 或重新编译仿真器。
- `perf-sim` 每次只运行一个 benchmark，需要多个时由调用方循环。PPA 与 benchmark 无关，同一 commit 只需运行一次 `perf-ppa`。
- 两步互不依赖，可以分开运行（例如在 CI 的不同 job 中），也不需要合并：两份 JSON 各自归档，由读取方按 commit 组合。

### 1.2 流程与输出

| 入口 | 输出 | `kind` |
|---|---|---|
| `perf-sim` | `build/perf/sim-<BENCH>-<ARGS>.json` | `"sim"` |
| `perf-ppa` | `build/perf/ppa.json`（`SYN_FLATTEN=0` 时为 `ppa-hier.json`，不覆盖展平的结果） | `"ppa"` |

1. **仿真**（`perf-sim`）：在 ysyxSoC 上运行程序。仿真器接收 harness 参数 `PERF_JSON=<path>`（与 `IMG=`、`BUILD=` 同样由 `parse_args` 解析），打印性能仪表盘后把 `meta` / `stable` / `counters` / `params` 写成 JSON（`npc/csrc/utils/performance_event.cpp` 的 `perf_write_json`）。仪表盘只供人阅读，**不作为机器解析的来源**。
   - `meta` 中仿真器自身无法得知的字段由 `make perf-sim` 以 harness 参数 `PERF_COMMIT`、`PERF_DIRTY`、`PERF_BENCH`、`PERF_ARGS`、`PERF_CPU_MHZ`、`PERF_DEV_MHZ` 传入；`soc_delay_r` 取自 plusarg `+soc_delay_q16`，`result`、`sim_seconds` 由仿真器记录。直接运行仿真器时缺少的字段为 `null`。
   - 计数器来源：RTL 中由 `Perf.acc` 声明并在硬件中累加（`npc/src/main/scala/utils/Perf.scala`），ebreak 时通过 DPI-C `perf_report(name, value)` 报告给仿真器。`counters` 即全部报告的计数器。
2. **综合与 STA**（`perf-ppa`）：以 `PERF_CPU_MHZ` 为约束运行 `make syn sta`，结果在 `tools/yosys-sta/result/<CORENAME>-<MHz>MHz[-hier]/`。RTL 未变化时复用已有结果。
3. **PPA 提取**（`perf-ppa`）：`npc/scripts/ppa.py <result_dir> -o <json> --commit <C> --dirty <D>` 从报告中提取 PPA 与综合条件，写成 PPA JSON（见第 3 节）。不加 `-o` 时打印到标准输出，可用来查看任意一次综合的结果。

### 1.3 失败判定

以下任一情况，对应的入口返回非 0，且不产生可归档的结果：

- `perf-sim`：HIT BAD TRAP（已写出的数据改名为 `sim-<BENCH>-<ARGS>.failed.json`）、超时、性能计数窗口未开启、未生成 JSON
- `perf-ppa`：综合或 STA 失败、`stable` 的任一字段无法从报告中解析（不写出任何文件）

`fmax_mhz < PERF_CPU_MHZ` 时只给出警告（此时按假定频率校准的性能数据偏乐观），不视为失败。

## 2. 数据格式（schema 1）

两种 JSON 共用 `schema` 版本号，以 `kind` 区分。仿真数据：

```json
{
  "schema": 1,
  "kind": "sim",
  "meta": {
    "commit": "28bb300e",
    "dirty": false,
    "bench": "microbench",
    "args": "test",
    "cpu_mhz": 500,
    "dev_mhz": 100,
    "soc_delay_r": 5.0,
    "result": "good_trap",
    "sim_seconds": 26.2
  },
  "stable": {
    "cycles": 13636999,
    "instrs": 527232,
    "ipc": 0.038662,
    "time_us": 27273.998
  },
  "counters": {
    "icache_misses": 200012,
    "lsu_read_cycles": 3924491
  },
  "params": {
    "icache_bytes": 32,
    "icache_block_bytes": 16,
    "icache_ways": 1
  }
}
```

PPA 数据：

```json
{
  "schema": 1,
  "kind": "ppa",
  "meta": {
    "commit": "28bb300e",
    "dirty": false,
    "syn_mhz": 500,
    "pdk": "nangate45",
    "power_toggle": 0.1,
    "syn_flatten": true,
    "yosys_version": "0.66+154",
    "ieda_version": "v0.1.0-964-g65c39fd28aa0dc0cdd56325df07f6e440069061b"
  },
  "stable": {
    "area_um2": 14376.502,
    "seq_area_um2": 7583.394,
    "fmax_mhz": 1106.465,
    "wns_ns": 1.096,
    "tns_ns": 0.0,
    "power_mw": 8.074
  },
  "counters": {
    "cells": 7141,
    "critical_endpoint": "_ica_io_axi_ar_addr_22__reg_p:D",
    "whs_ns": 0.078,
    "power_internal_mw": 7.841,
    "power_switch_mw": 0.0,
    "power_leakage_mw": 0.233
  }
}
```

### 2.1 分层约定

| 层 | sim | ppa | 约定 |
|---|---|---|---|
| `kind` | `"sim"` | `"ppa"` | 固定 |
| `meta` | 身份信息与运行条件 | 身份信息与综合条件 | 字段固定 |
| `stable` | 与微结构无关的核心性能指标（2.3） | 核心 PPA 指标（3.1） | **定义冻结**：任何版本都必须提供，语义永不改变 |
| `counters` | 当前微结构的原始性能计数（2.4） | 其余 PPA 数据（3.2） | 可随时增删 |
| `params` | 当前微结构参数（cache 容量、BTB 表项数等），可选（2.5） | 无 | 可随时增删 |

`schema` 版本号覆盖 `kind`、`meta` 与两种 `stable`。`counters`、`params` 的增删不改变版本号。

派生量（如每面积性能）不存储，由读取方组合同一 commit 的 sim 与 ppa 数据计算。

### 2.2 `meta`

两种数据共有：

| 字段 | 含义 | 来源 |
|---|---|---|
| `commit` | 主仓库 commit 哈希 | `make perf-sim` / `make perf-ppa` |
| `dirty` | 主仓库或嵌入仓库（ysyxSoC、yosys-sta 等）的已跟踪文件是否有未提交修改。嵌入仓库自己的子模块不计，因为 ysyxSoC 的 `make dev-init` 会给 rocket-chip 打补丁而不提交 | 同上 |

仅 sim：

| 字段 | 含义 | 来源 |
|---|---|---|
| `bench` / `args` | 程序名与 mainargs | `make perf-sim` |
| `cpu_mhz` / `dev_mhz` | 假定的 CPU 频率与设备频率 | `make perf-sim` |
| `soc_delay_r` | 实际使用的访存延迟系数 | 仿真器 |
| `result` | `good_trap` / `bad_trap`（超时、卡死等其他结束方式不会报告计数器，不写出 JSON） | 仿真器 |
| `sim_seconds` | 仿真耗时（墙钟时间） | 仿真器 |

仅 ppa：

| 字段 | 含义 | 来源 |
|---|---|---|
| `syn_mhz` | 综合与 STA 的约束频率 | `ppa.py`，取自结果目录名 |
| `pdk` | 工艺库 | `ppa.py`，取自 `tools/yosys-sta/Makefile` |
| `power_toggle` | 功耗分析假定的翻转率 | `ppa.py`，取自 `tools/yosys-sta/scripts/sta.tcl` |
| `syn_flatten` | 是否展平后综合 | `ppa.py`，由报告格式自动识别 |
| `yosys_version` | 综合所用 yosys 版本，如 `0.66+154` | `ppa.py`，取自结果目录的 `yosys.log` |
| `ieda_version` | STA 所用 iEDA 版本（`iEDA -v` 的 Git version） | `ppa.py`，取自结果目录的 `ieda_version.txt`（由 yosys-sta 的 `sta` 规则写出）；找不到时为 `null` |

**比较 PPA 数据前必须确认 `syn_mhz`、`pdk`、`power_toggle`、`syn_flatten`、`yosys_version`、`ieda_version` 一致。**

yosys-sta 以 "上游 + 补丁" 管理（`patch/yosys-sta/`，`make -C patch apply-yosys-sta` 还原），其中 `bin/iEDA` 与 `pdk/` 不在版本控制中，当前使用的 iEDA 版本记录在 `npc/tools/yosys-sta/README.md` 末尾。更换 `bin/iEDA` 后 STA 会自动重跑。

### 2.3 仿真的 `stable`

所有字段**均来自性能计数窗口**（见 2.6），分子与分母取自同一窗口。

| 字段 | 定义 |
|---|---|
| `cycles` | 窗口内的周期数（保留计数器 `cycles`，由 `Perf.collect` 生成） |
| `instrs` | 窗口内提交的指令数（计数器 `instrs`，在 WBU 中声明，不可删除） |
| `ipc` | `instrs / cycles`，必须严格等于两者之比 |
| `time_us` | `cycles / cpu_mhz`，按假定频率换算的执行时间 |

### 2.4 仿真的 `counters`

- 只存原始计数，类型为 `uint64`，不存比值；IPC、命中率、平均延迟等派生量在分析时计算。
- 命名使用 snake_case 并带模块前缀，如 `if_`、`lsu_`、`bp_`、`icache_`。
- 一个计数的语义改变时必须改用新名字，不得复用旧名字，以免历史数据失去可比性。
- 读取方必须容忍字段缺失（跳过而非报错）。

### 2.5 `params`

- 来源：微结构参数集中定义在 `npc/src/main/scala/CoreParams.scala`，在 elaboration 时确定；使用参数的模块通过 `Perf.param(name, value)` 声明需要报告的参数，ebreak 时与计数器一起经 DPI-C `perf_param(name, value)` 报告给仿真器。参数以常量形式编入仿真器，因此一定与实际运行的设计一致。
- 类型为 `uint64`，命名规则与 `counters` 相同；名字手写，不随 Scala 字段名变化，语义改变时改用新名字。
- 只放微结构参数；访存延迟、频率等运行环境设置属于 `meta`。

### 2.6 性能计数窗口

- 开始：第一次取到 PC ≥ `0xa0000000` 的指令时（`npc/src/main/scala/ysyx_26010036.scala` 中 `Perf.collect` 的 `begin`），即跳过 bootloader 从 flash 搬运程序的阶段。
- 结束：程序 trap。
- **窗口的起止条件属于 `stable` 的语义**，修改时必须将 `schema` 加 1。

### 2.7 已知现象

microbench 等程序会读取计时器，因此访存延迟或核心时序变化时，提交的指令数会小幅波动（例如 r=0 与 r=5 相差约 0.3%）。比较不同 commit 时应以周期数和分项计数为主，不应把指令数的小幅变化视为回归。

## 3. PPA

### 3.1 PPA 的 `stable`

| 字段 | 定义 | 提取自 |
|---|---|---|
| `area_um2` | 总面积 | `synth_stat.txt`：展平时为 `Chip area for module '\<DESIGN>'`，未展平时为 `Chip area for top module` |
| `seq_area_um2` | 时序单元面积 | 同上一行之后的 `of which used for sequential elements` |
| `fmax_mhz` | 最高频率 | `<DESIGN>.rpt` 首张表中 Clock Group 为 `core_clock`、Delay Type 为 `max` 的行，Freq(MHz) 的最小值 |
| `wns_ns` | 约束频率下的建立时间最差余量 | 同上各行 Slack 的最小值 |
| `tns_ns` | 约束频率下的总负余量 | `<DESIGN>.rpt` TNS 表中 `core_clock` / `max` |
| `power_mw` | 总功耗 | `<DESIGN>.pwr` 中 `Total Power` |

- 时钟门控路径（Clock Group 为 `**clock_gating_default**`）不参与 `fmax_mhz` 与 `wns_ns`。
- 在本流程中综合结果与约束频率无关（500MHz 与 800MHz 的网表面积、单元数、路径延迟完全相同），因此 `area_um2`、`seq_area_um2`、`fmax_mhz`、`power_mw` 可跨 `syn_mhz` 比较，`wns_ns`、`tns_ns` 不可。若改变综合策略，需重新确认这一点。
- `power_mw` 基于假定翻转率（`meta.power_toggle`），不是仿真得到的真实活动，只适合 commit 之间的相对比较。

### 3.2 PPA 的 `counters`

可随时增删，值可以是数字或字符串。当前包括：

| 字段 | 含义 |
|---|---|
| `cells` | 单元数 |
| `critical_endpoint` | 最差建立时间路径的终点 |
| `whs_ns` | 保持时间最差余量（理想时钟、未做 CTS，仅供参考） |
| `power_internal_mw` / `power_switch_mw` / `power_leakage_mw` | 功耗分项 |
| `area_<module>_um2` / `seq_area_<module>_um2` | 仅 `syn_flatten = false`：各模块**自身**面积（不含子模块），`<module>` 为去掉 `<DESIGN>_` 前缀后的小写模块名，顶层为 `top` |

### 3.3 展平与不展平

不展平时 yosys 不能跨模块边界优化，面积、时序都会变差（例：500MHz 下面积 14376 → 15389，fmax 1106 → 888 MHz，关键路径也不同）。因此：

- `syn_flatten` 由 `ppa.py` 根据 `synth_stat.txt` 中是否有 `=== design hierarchy ===` 自动识别，不依赖手动设置；
- 展平与不展平的数据**不可相互比较**，归档与跨 commit 比较只使用展平的数据；
- 各模块面积只取各模块段的 `Chip area for module`（精确值）；层次汇总表的面积只有 3 位有效数字，不使用。各模块自身面积之和等于总面积（当前每个模块只例化一次；若出现多次例化，求和时需乘以例化次数）。
- 流水级间寄存器由顶层的 `StageConnect` 生成，计入 `area_top_um2`，不属于任何子模块。

### 3.4 修改提取逻辑

提取逻辑集中在 `npc/scripts/ppa.py`。yosys-sta 报告格式变化时只修改该脚本；`stable` 任一字段解析失败时脚本报错退出，`make perf-ppa` 随之失败，不会写出不完整的数据。
