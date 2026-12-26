# NPC 性能模拟器

从仓库根目录运行。单独编译模拟器只需 C++17，执行时直接加载小端 RV32 裸机镜像。

```sh
make -C npc/perfsim
npc/build/perfsim/perfsim image.bin stats.json

# 重编译 microbench test，同一镜像分别交给模型和纯 NPC Verilator
make -C npc/perfsim compare

# 再检查 dcache、fencei、mul、div 和 DSE 遍历
make -C npc/perfsim check
```

对比需要常规 NPC 构建环境、Python 3.9+ 和 NPC 默认 DiffTest 使用的
`nemu/build/riscv32-nemu-interpreter-so`。AM 使用 `ARCH=riscva-npc`，
没有 RISC-V G++ 时用支持 RISC-V 的 Clang++ 编译负载中的 C++ 文件。
`compare` 会强制重编译该架构的 microbench 和 AM 库，避免复用旧工具链的目标文件。
日志和 JSON 位于 `npc/build/perfsim/<程序名>/`。程序失败或任一模型计数器与 RTL 不同，检查返回非零。

## 设计空间探索

```sh
# 默认对 microbench test 串行遍历 dse.json 中的 45 种 DCache 配置
make -C npc/perfsim dse

# 已有镜像可省去 AM 编译。make -C 的相对路径以 npc/perfsim 为基准
make -C npc/perfsim dse IMG=/path/to/image.bin GRID=/path/to/grid.json CSV=/tmp/results.csv

# 检查默认参数，或只跑指定的一组参数
npc/build/perfsim/perfsim --defaults
npc/build/perfsim/perfsim image.bin stats.json dcache_bytes=512 dcache_ways=4
```

[默认网格](dse.json) 只改 DCache。自定义 JSON 中每个键对应一个候选列表，
未写出的参数沿用模拟器默认值。例如下面的网格有 8 个组合。

```json
{
  "icache_bytes": [128, 256],
  "dcache_bytes": [512, 1024],
  "dcache_block_bytes": [16],
  "dcache_ways": [2],
  "btb_entries": [4, 16]
}
```

| 参数 | 默认值 | 约束 |
|---|---:|---|
| `icache_bytes`、`dcache_bytes` | 128 | 容量至少能放一整组 |
| `icache_block_bytes`、`dcache_block_bytes` | 16 | 4 到 1024 B |
| `icache_ways`、`dcache_ways` | 2 | 包括直接映射和全相联 |
| `btb_entries`、`btb_ways` | 4 | 路数不能超过表项数 |

全部参数取 2 的非负整数次幂。脚本先跑默认配置作为基线，再对去重后的列表取笛卡尔积。
每个点以独立进程冷启动，使用同一镜像。基线在网格内只运行一次。非法组合打印原因后跳过，
遇到未知参数、无合法组合或程序执行失败时返回非零。

按总周期升序显示前十名，完整数据在 `npc/build/perfsim/dse.csv`。
`speedup` 为默认周期数除以当前周期数，`dcache_miss_rate` 按可缓存访问计算，分母为零时留空。
microbench 会读取计时器并格式化耗时，配置间的动态指令数可能略有变化。
扫描固定命中延迟和时钟频率，未估算面积、功耗或 Fmax。

## 代码分工

| 文件 | 修改入口 |
|---|---|
| `config.h`、`main.cpp` | 参数默认值、合法性检查、命令行和 JSON 输出 |
| `cpu.h`、`rv32.h` | 流水线推进、旁路和提交、指令执行语义 |
| `frontend.h`、`lsu.h` | 预测与取指、访存状态机和 MMIO |
| `table.h`、`cache.h` | BTB 与两种缓存共用的组相联表和树形 PLRU、填充与写回 |
| `memory.h` | 主存、读总线仲裁和突发延迟 |
| `dse.py`、`compare.py` | 枚举和排名、与纯 NPC RTL 对比 |

增加参数时，在 `Config` 中定义、登记到 `fields()` 并校验，在目标模块中使用该值。
`dse.py` 从 `--defaults` 获取参数名和基线值。与 RTL 对比时，还需登记同名的 `Perf.param`。

## 一条指令的执行过程

- `cpu.h` 的 `CPU::run` 每轮推进一拍。前端按 BTB 预测取指，ICache 填充与 LSU 共用读总线。重定向取消旧取指，已发出的突发读仍须排空。
- `issue` 检查通路和两个提交槽，查找最新的未提交写者并旁路就绪结果。这里只锁存源操作数。
- `rv32.h` 的 `Flight::execute` 在 EXU 中计算 ALU、乘除和分支结果。`lsu.h` 的 LSU 在获准访存后通过 DCache 取得实际数据。MDU 与 LSU 可以重叠。
- 每拍最多提交一条，只有队头能写寄存器或重定向。Store 获准后可以更新缓存，当前模型只允许队头或排在无异常 MDU 后面的访存发出。

默认配置匹配 NPC。I/D Cache 各 128 B、两路、行长 16 B。DCache 写回、写分配，单次只处理一个请求。模拟器按 mockSoC 的读写突发和仲裁延迟计时，省略逐根 AXI 信号。脏行替换时每行发起一笔 INCR 写，耗时为路由 1 拍、AW 1 拍、每个 32 位字 1 拍、B 1 拍。默认 16 B 行共 7 拍。MMIO 保留原访问宽度，使用单拍传输。

`fence.i` 只使 ICache 失效，不写回 DCache。自修改代码需要先通过替换把脏行写回内存，再执行 `fence.i`。回归测试按默认的两路、每组间隔 64 B 构造冲突访问。

## 统计与边界

计数从复位后首次取指开始，截止到提交 `ebreak` 的时钟沿之前，不含该条指令。
对照 `rtl.json` 的 `counters`，不使用含复位时间的仿真器总周期，也不使用应用中固定打印的 `Total cycles: 0`。
误差取模型与 RTL 差值的绝对值除以 RTL 值。

当前覆盖 RV32IM 常用整数指令、自然对齐访存、`fence.i`、`ebreak`、UART 输出与 CLINT mtime 读。
没有 MMU、CSR、特权陷入、中断或 SoC 外设时序。非法指令、未对齐数据访问和越界访存会终止模拟。
默认周期上限为 10 亿。累计计数一致并不能证明每条指令的提交时刻都一致。

## 本次 microbench test 回归

本机使用 RISC-V GCC 13 和 Clang++ 19，镜像 SHA256 为
`2f107713ddaee99906fa62ebf064d2d2a46a1214cba332d6d4b845a9c8cf570a`。
工具链和程序布局会影响数值，回归直接比较两边当次的输出。

| 指标 | 模型 | RTL |
|---|---:|---:|
| 周期 | 1,329,374 | 1,329,374 |
| 提交指令 | 337,597 | 337,597 |
| IPC | 0.25395186 | 0.25395186 |
| ICache 未命中 | 46,173 | 46,173 |
| 分支预测错误 | 5,529 | 5,529 |
| DCache 访问（不含 MMIO） | 87,853 | 87,853 |
| DCache 未命中 | 19,791 | 19,791 |
| DCache 脏行写回 | 9,355 | 9,355 |

同一镜像的默认网格中，周期最少的是 2 KiB、32 B 行、两路 DCache。
另行编译两种参数的纯 NPC RTL 复核，每组 15 项计数器与模型相同。

| 配置 | 模型周期 | RTL 周期 |
|---|---:|---:|
| DCache 2 KiB、32 B 行、两路 | 1,138,926 | 1,138,926 |
| ICache 256 B、32 B 行、直接映射，DCache 128 B、8 B 行、四路，BTB 16 项、两路 | 1,348,491 | 1,348,491 |
