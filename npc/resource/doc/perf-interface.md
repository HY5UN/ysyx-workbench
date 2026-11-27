# 性能与 PPA 评估接口规范

本文档约定 `make perf`、PPA 评估与 CI 之间的接口。CI 和分析脚本只依赖这里列出的入口、文件路径和 JSON 字段；入口背后的实现（仿真流程、SoC 配置、报告格式等）可以随仓库自由演进。

状态：已确定接口，尚未实现。

## 1. 性能评估 `make perf`

### 1.1 入口

在 `npc/` 下执行：

```bash
make perf BENCH=<name> ARGS=<mainargs> [PERF_CPU_MHZ=500]
```

| 变量 | 默认值 | 说明 |
|---|---|---|
| `BENCH` | `microbench` | am-kernels 中的程序 |
| `ARGS` | 待定 | 传给程序的 mainargs |
| `PERF_CPU_MHZ` | `500` | 假定的 CPU 频率, 用于校准访存延迟和换算执行时间 |

- **只在 ysyxSoC 上评估性能，永不在 NPC 平台上评估。**
- 设备频率固定为 100MHz，访存延迟系数 `SOC_DELAY_R = PERF_CPU_MHZ / 100`，默认为 5。该值在仿真启动时通过 plusarg `+soc_delay_q16` 传入 delayer，修改它无需重新生成 Verilog 或重新编译仿真器。
- 每次调用只运行一个 benchmark；批量运行由上层（如 `make ci`）按清单循环调用。

### 1.2 输出

- 路径：`build/perf/<BENCH>-<ARGS>.json`
- 由仿真器直接写出：harness 接收参数 `PERF_JSON=<path>`（与 `IMG=`、`BUILD=` 同样由 `parse_args` 解析），在打印性能仪表盘的同一位置把计数器写成 JSON。仪表盘照常打印，供人阅读，**不作为机器解析的来源**。
- 计数器来源：RTL 中由 `Perf.acc` 声明并在硬件中累加（`npc/src/main/scala/utils/Perf.scala`），ebreak 时通过 DPI-C `perf_report(name, value)` 报告给仿真器（`npc/csrc/utils/performance_event.cpp`）。`counters` 即全部报告的计数器。

### 1.3 失败判定

以下任一情况，`make perf` 返回非 0，且不产生可归档的结果：

- HIT BAD TRAP
- 超时
- 性能计数窗口未开启
- 未生成 JSON

## 2. 性能数据格式（schema 1）

```json
{
  "schema": 1,
  "meta": {
    "commit": "ba9c3638",
    "dirty": false,
    "bench": "microbench",
    "args": "train",
    "cpu_mhz": 500,
    "dev_mhz": 100,
    "soc_delay_r": 5,
    "result": "good_trap",
    "sim_seconds": 0.0
  },
  "stable": {
    "cycles": 0,
    "instrs": 0,
    "ipc": 0.0,
    "time_us": 0.0
  },
  "counters": {
    "if_bus_reqs": 0,
    "lsu_r_cycles": 0
  },
  "params": {
    "icache_bytes": 32,
    "icache_block_bytes": 16,
    "icache_ways": 1
  }
}
```

### 2.1 分层约定

| 层 | 内容 | 约定 |
|---|---|---|
| `meta` | 本次运行的身份信息 | 字段固定 |
| `stable` | 与微结构无关的核心指标 | **定义冻结**：任何版本都必须提供，语义永不改变 |
| `counters` | 当前微结构的原始性能计数 | 可随时增删 |
| `params` | 当前微结构参数（cache 容量、BTB 表项数等），可选 | 可随时增删 |

`schema` 版本号只覆盖 `meta` 与 `stable`。`counters`、`params` 的增删不改变版本号。

### 2.2 `meta`

| 字段 | 含义 |
|---|---|
| `commit` | 主仓库 commit 哈希 |
| `dirty` | 工作区是否有未提交修改 |
| `bench` / `args` | 程序名与 mainargs |
| `cpu_mhz` / `dev_mhz` | 假定的 CPU 频率与设备频率 |
| `soc_delay_r` | 实际使用的访存延迟系数 |
| `result` | `good_trap` / `bad_trap` / `timeout` |
| `sim_seconds` | 仿真耗时（墙钟时间） |

### 2.3 `stable`

所有字段**均来自性能计数窗口**（见 2.6），分子与分母取自同一窗口。

| 字段 | 定义 |
|---|---|
| `cycles` | 窗口内的周期数（保留计数器 `cycles`，由 `Perf.collect` 生成） |
| `instrs` | 窗口内提交的指令数（计数器 `instrs`，在 WBU 中声明，不可删除） |
| `ipc` | `instrs / cycles`，必须严格等于两者之比 |
| `time_us` | `cycles / cpu_mhz`，按假定频率换算的执行时间 |

### 2.4 `counters`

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

## 3. PPA 数据格式

PPA 结果采用与性能数据相同的分层：

| 层 | 字段 |
|---|---|
| `stable` | `area_um2`、`fmax_mhz`、`wns_ns`（约束频率下）、`power_mw` |
| `counters` | 单元数、分类面积、关键路径起止点等，可随时增删 |

从 `tools/yosys-sta/result/` 的报告中提取，提取逻辑集中在一个脚本中；yosys-sta 报告格式变化时只修改该脚本。

当 `fmax_mhz < PERF_CPU_MHZ` 时，CI 应给出警告：此时按假定频率校准的性能数据偏乐观。

## 4. 待定事项

- CI 默认运行的 benchmark 清单与规模（`ARGS` 默认值）
- PPA 入口名称（如 `make ppa`）及输出路径
- `make ci` 的组织方式与归档位置
