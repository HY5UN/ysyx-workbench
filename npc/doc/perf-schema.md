# 性能数据 schema

`make perf-sim` / `make perf-ppa` 写出的 JSON 的字段定义与关键指标的计算方式。产生与归档流程见 [perf-ci.md](perf-ci.md)。

## 1. 版本规则

两种 JSON 以 `kind`（`"sim"` / `"ppa"`）区分，共用 `schema`（`performance_event.cpp` 中的 `PERF_SCHEMA`）。

| 层 | 约定 |
|---|---|
| `meta` | 身份与运行 / 综合条件 |
| `stable` | 任何 schema 都必须提供，语义永不改变，跨 schema 可比较 |
| `counters`（冻结计数器） | 名字集合与语义在同一 schema 内冻结。定义写成与实现无关的抽象事件 |
| `counters`（`dbg_` 开头的诊断计数器） | 语义绑定当前实现，不冻结，可随实现增删或改变 |
| `params` | 仅 sim。名字集合在同一 schema 内冻结，值随设计点变化 |

- 冻结计数器的“定义”列是语义，“当前实现”列只说明 RTL 如何近似这个定义。改 RTL 后仍能按同一定义计数时，只更新“当前实现”列，不加 schema。
- 以下改动要把 `schema` 加 1，并在本文新增一节：增删或改名冻结计数器 / 参数、改变冻结计数器的定义、改变 `meta` / `stable`、改变性能计数窗口的起止条件。
- 冻结计数器的实现与定义不符时可以直接修正实现，不加 schema，但要记在该 schema 的“修订”中。
- 诊断计数器可以直接增删或修改，但要同步更新本文的诊断计数器表。实现改变前后的诊断数据不可比较。
- 同一 schema 的两份数据，去掉 `dbg_*` 后 `counters` 的键集合应完全相同；只有 `stable` 可以跨 schema 比较。
- ppa 的 `area_<module>_um2` / `seq_area_<module>_um2` 随模块层次变化，同样不冻结。

计划：实现 dcache 时升级为 schema 2。

## 2. schema 1

### 2.1 meta

| 字段 | kind | 来源 |
|---|---|---|
| `commit`、`dirty` | 两者 | Makefile。`dirty`：主仓库或嵌入仓库的已跟踪文件有未提交修改；嵌入仓库自己的子模块不计（ysyxSoC 的 `make dev-init` 会给 rocket-chip 打补丁而不提交） |
| `bench`、`args`、`cpu_mhz`、`dev_mhz` | sim | Makefile 以 harness 参数 `PERF_<KEY>=` 传入；直接运行仿真器时为 `null` |
| `soc_delay_r`、`result`（`good_trap` / `bad_trap`）、`sim_seconds` | sim | 仿真器 |
| `syn_mhz`（结果目录名）、`pdk`（yosys-sta `Makefile`）、`power_toggle`（`sta.tcl`）、`syn_flatten`（报告中有无 `=== design hierarchy ===`）、`yosys_version`（`yosys.log`）、`ieda_version`（`ieda_version.txt`，由 yosys-sta 的 `sta` 规则写出） | ppa | `ppa.py` |

sim 数据只有在 `bench`、`args`、`cpu_mhz`、`dev_mhz`、`soc_delay_r` 一致时可比较；PPA 只有在 `syn_mhz`、`pdk`、`power_toggle`、`syn_flatten`、`yosys_version`、`ieda_version` 都一致时可比较。

### 2.2 sim：stable

| 字段 | 定义 |
|---|---|
| `cycles` | 窗口内周期数（保留计数器，由 `Perf.collect` 生成） |
| `instrs` | 窗口内提交的指令数，含 ecall 等引起陷入的指令；结束窗口的 ebreak 本身不计入（计数器在它提交的那一拍报告，这一拍还没有累加） |
| `ipc` | 严格等于 `instrs / cycles` |
| `time_us` | `cycles / cpu_mhz` |

- 性能计数窗口：前端第一次请求 PC ≥ `0xa0000000` 的指令时开始（跳过 bootloader），到 ebreak 提交时结束。
- 窗口开始时已在流水线中的指令会在窗口内提交，所以按提交统计的计数器和在执行级统计的计数器在窗口边界可能差 1。例如跳进 `0xa0000000` 的那条跳转计入 `commit_jump`，但不计入 `exu_redirects`。
- microbench 读取计时器，访存延迟或时序变化会让 `instrs` 小幅波动（约 0.3%），比较时以 `cycles` 和分项计数为主。

### 2.3 sim：冻结计数器

全部为窗口内的 `uint64` 原始计数，不存比值。“事件”每次 +1，“周期”每拍条件成立时 +1。“含错误路径”表示之后被冲刷掉的指令也计入。

**提交（与 ISA 相关，与实现无关）**

| 名字 | 类型 | 定义 | 当前实现 |
|---|---|---|---|
| `commit_r` / `commit_i` / `commit_load` / `commit_store` / `commit_branch` / `commit_upper` / `commit_jump` / `commit_csr` / `commit_sys` | 事件 | 按类别统计的提交指令数：R 型 ALU、I 型 ALU、load、store、条件分支、lui / auipc、jal / jalr、CSR 读写、其他系统指令（ecall、ebreak、mret、fence.i） | WBU 按译码出的 `PfmCntInstType` 统计 |
| `wbu_redirects` | 事件 | 提交时发生的控制流转移：异常（含 ecall / ebreak）与 mret | WBU `redirectEn` |

各 `commit_*` 之和等于 `instrs` 减去非法指令数，正常运行时应等于 `instrs`。

**前端**

| 名字 | 类型 | 定义 | 当前实现 |
|---|---|---|---|
| `ifu_fetched` | 事件 | 前端交给译码级的指令数，含错误路径，每条只计一次 | ICache `out.fire` |
| `icache_misses` | 事件 | 取指访问 icache 未命中的次数，每次缺失计一次，含错误路径 | ICache 在 `sIdle` 收到有效请求且未命中 |
| `icache_refill_cycles` | 周期 | icache 有未完成缺失的周期数：从发现缺失到所需的块回填完毕，含总线等待 | ICache 状态不为 `sIdle` |

**译码**

| 名字 | 类型 | 定义 | 当前实现 |
|---|---|---|---|
| `idu_empty` | 周期 | 译码级没有有效指令的周期数 | IDU `in.valid` 为假 |
| `idu_raw_stall` | 周期 | 译码级有有效指令，但因数据冒险不能发往执行级的周期数 | IDU `in.valid && raw.stall`：load-use，或读 CSR 时后级有 CSR 写 / 异常 |

**分支**

| 名字 | 类型 | 定义 | 当前实现 |
|---|---|---|---|
| `bp_branches` | 事件 | 条件分支数 | EXU 送出且无异常时统计（每条只计一次；之后被陷入冲刷的少量指令也计入，下同） |
| `bp_taken` | 事件 | 实际跳转的条件分支数 | 同上 |
| `bp_mispredicts` | 事件 | 前端预测的下一条 PC 与实际不符的条件分支数（没有预测信息时按不跳转计） | EXU 比较预测方向与实际方向。BTB 使用完整 tag、只由条件分支写入，代码不被改写时方向正确即目标正确 |
| `bp_mispredict_taken` | 事件 | `bp_mispredicts` 中预测跳转而实际不跳的部分 | 同上 |
| `exu_redirects` | 事件 | 执行级发出的前端重定向次数：条件分支预测错误、未被正确预测的无条件跳转、fence.i | EXU `redirectEn`；jal / jalr 目前不预测，总是重定向 |

**访存**

| 名字 | 类型 | 定义 | 当前实现 |
|---|---|---|---|
| `lsu_reads` / `lsu_writes` | 事件 | 访存单元完成的读 / 写访问次数，包括 CLINT 等设备 | LSU 的 R / B 通道握手 |
| `lsu_read_cycles` / `lsu_write_cycles` | 周期 | 各次读 / 写访问从发出到完成的周期数之和 | LSU 处于 `sArWait` / `sRWait`，或 `sAwWait` / `sBWait` |
| `lsu_stall` | 周期 | 访存单元因有访问未完成而不能接收新指令的周期数 | LSU `in.ready` 为假 |

目前没有 dcache，访存单元的访问与访存指令一一对应。加入 dcache 后“访存指令”与“下级存储访问”不再是一回事，因此需要在 schema 2 中重新定义。

### 2.4 sim：诊断计数器（不冻结）

| 名字 | 类型 | 当前定义 | 绑定的实现 |
|---|---|---|---|
| `dbg_btb_hits` | 事件 | 取指时 BTB 命中并参与预测（无论预测结果），含错误路径 | IFU `out.fire`；依赖下面的“写 BTB 时屏蔽读” |
| `dbg_btb_hits_blocked` | 事件 | 取指时 BTB 命中，但本拍在写 BTB，预测被强制为不跳转，含错误路径 | BTB 单端口，写入那拍屏蔽读 |
| `dbg_btb_updates` | 事件 | 写 BTB 时表项已存在，只更新 2 位饱和计数器 | BTB 只在重定向后的下一拍写入，写入的是 EXU 最近一条分支（`branchReg`） |
| `dbg_btb_allocs` | 事件 | 写 BTB 时表项不存在且分支实际跳转，分配新表项 | 同上 |
| `dbg_btb_evictions` | 事件 | `dbg_btb_allocs` 中替换掉一个有效表项的次数 | 同上，PLRU 替换 |
| `dbg_idu_raw_stall_bubble` | 周期 | IDU 无有效指令，但残留的译码结果触发了 RAW 阻塞（伪阻塞，会冻结前端）；理想为 0 | RAW 检测未与 `in.valid` 相与 |
| `dbg_arb_ifu_wait` | 周期 | 读通道归 LSU，ICache 的读请求在等待（含切换的一拍） | 两主设备读仲裁器，停留在上一个主设备，切换需要一拍 |
| `dbg_arb_lsu_wait` | 周期 | 读通道归 IFU，LSU 的读请求在等待（含切换的一拍） | 同上；写通道只有 LSU 使用，不经仲裁 |

### 2.5 sim：params

| 名字 | 含义 | 来源（`CoreParams.scala`） |
|---|---|---|
| `icache_bytes`、`icache_block_bytes`、`icache_ways` | icache 容量、块大小、相联度 | `ICacheParams` 的 `bytes`、`blockBytes`、`ways` |
| `btb_entries`、`btb_ways` | BTB 表项数、相联度 | `BTBParams` 的 `numEntries`、`assoc` |

### 2.6 ppa：stable、counters

| 字段 | 层 | 提取自 |
|---|---|---|
| `area_um2`、`seq_area_um2` | stable | `synth_stat.txt` 中设计的 `Chip area` 及其后的 `of which used for sequential elements`（不展平时取 `top module`） |
| `fmax_mhz`、`wns_ns` | stable | `<DESIGN>.rpt` 首张表中 Clock Group 为 `core_clock`、Delay Type 为 `max` 的行的 Freq / Slack 最小值；时钟门控路径不计 |
| `tns_ns` | stable | `<DESIGN>.rpt` TNS 表 `core_clock` / `max` |
| `power_mw` | stable | `<DESIGN>.pwr` 的 `Total Power`，基于假定翻转率，只适合相对比较 |
| `cells` | counters | `synth_stat.txt` 中最后一个单元数（不展平时为层次汇总的总数） |
| `critical_endpoint` | counters | 建立时间余量最小路径的终点（字符串） |
| `whs_ns` | counters | `core_clock` / `min` 的最小余量；未做 CTS，仅参考 |
| `power_internal_mw`、`power_switch_mw`、`power_leakage_mw` | counters | `.pwr` 的 Cell Internal / Net Switch / Cell Leakage Power |
| `area_<module>_um2`、`seq_area_<module>_um2` | counters，仅不展平，不冻结 | 各模块**自身**面积（不含子模块）；`<module>` 为去掉 `ysyx_26010036_` 前缀后的小写模块名，顶层为 `top`。流水级间寄存器由顶层 `StageConnect` 生成，计入 `top` |

- 当前流程综合结果与约束频率无关，`area`、`fmax`、`power` 可跨 `syn_mhz` 比较，`wns`、`tns` 不可；改变综合策略后需重新确认。
- 展平与不展平的数据不可相互比较。yosys-sta 报告格式变化时只改 `ppa.py`。

### 2.7 关键指标

由原始计数推导，不写入 JSON。仿真器仪表盘（`print_performance_counters`）显示其中一部分。标“≈”的指标会因为计入了错误路径、或者分子分母的统计点不同而有少量误差。

**只用冻结字段（可跨实现比较）**

| 指标 | 计算 |
|---|---|
| IPC / CPI | `instrs / cycles`，`cycles / instrs` |
| 执行时间 | `time_us = cycles / cpu_mhz` |
| 每面积性能 | 同一 commit 的 sim `ipc × cpu_mhz` 除以 ppa `area_um2`（`cpu_mhz` 须等于 `syn_mhz` 且不超过 `fmax_mhz`） |
| 冲刷率 | ≈ `(ifu_fetched - instrs) / ifu_fetched`（只计已进入译码级后被冲刷的指令） |
| icache 缺失率 | ≈ `icache_misses / ifu_fetched` |
| icache 平均缺失代价 | `icache_refill_cycles / icache_misses` |
| 前端供给不足 | `idu_empty / cycles` |
| 分支预测准确率 | `1 - bp_mispredicts / bp_branches` |
| MPKI | `bp_mispredicts × 1000 / instrs` |
| 跳转比例 | `bp_taken / bp_branches` |
| 预测跳转实际不跳（T→N） | `bp_mispredict_taken` |
| 预测不跳实际跳转（N→T） | `bp_mispredicts - bp_mispredict_taken` |
| 预测跳转的分支数 | `bp_taken - N→T + T→N` |
| RAW 阻塞比例 | `idu_raw_stall / cycles` |
| LSU 阻塞比例 | `lsu_stall / cycles` |
| 平均读 / 写延迟 | `lsu_read_cycles / lsu_reads`，`lsu_write_cycles / lsu_writes` |
| 访存指令比例 | `(commit_load + commit_store) / instrs` |
| 指令构成 | `commit_<类> / instrs` |

各阻塞比例可能重叠，不能相加。

**依赖当前实现（只在实现相同时可比较）**

| 指标 | 计算 |
|---|---|
| icache AMAT | ≈ `1 + 缺失率 × 平均缺失代价`（当前命中延迟为 ICache 一级，1 周期） |
| fence.i 次数 | ≈ `exu_redirects - bp_mispredicts - commit_jump`（jal / jalr 目前总是重定向） |
| 控制冒险代价 | ≈ `exu_redirects × 3` 周期（当前 5 级流水线，重定向后 IFU、ICache、IDU 三级为气泡；目标取指缺失时更多），另加 `wbu_redirects` 的代价 |
| BTB 覆盖率 | ≈ `(dbg_btb_hits + dbg_btb_hits_blocked) / bp_branches` |
| 因写 BTB 丢失的预测 | `dbg_btb_hits_blocked / (dbg_btb_hits + dbg_btb_hits_blocked)` |
| BTB 容量冲突 | `dbg_btb_evictions / dbg_btb_allocs` |
| 伪 RAW 阻塞比例 | `dbg_idu_raw_stall_bubble / cycles` |
| 仲裁等待比例 | `dbg_arb_ifu_wait / cycles`，`dbg_arb_lsu_wait / cycles` |

### 2.8 修订

- 计数器集合于 2026-11-30 冻结（加入分支预测器之后）。此前归档的 schema 1 数据的计数器集合不同：有 `bp_jumps`、`icache_refills`，没有 `bp_taken`、`bp_mispredict_taken`；`idu_raw_stall_bubble` 后来改名为 `dbg_idu_raw_stall_bubble`；`params` 中没有 `btb_*`。那时 `bp_mispredicts` 统计的是静态不跳转预测的结果。
- `ifu_fetched` 改为在 ICache `out.fire` 统计。只有在“ICache 与 IFU 拆成两级”这个未提交的版本中，`in.fire` 才会在下游阻塞时重复计数；已归档数据不受影响。
- fence.i 改为计入 `commit_sys`（此前类型为 `Unknown`，不计入任何 `commit_*`）。
