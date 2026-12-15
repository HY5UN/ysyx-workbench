# 仿真器编译耗时分析

改一次 RTL 后重新编译带 ysyxSoC 的仿真器约需 52 秒，其中约 36 秒是 C++ 编译。主要瓶颈是一个 FST 波形文件被 `-O3` 编译，单独就要 29 秒。调整编译选项后 C++ 编译约 14 秒，总时间约 30 秒。

**状态：改法只在临时副本中验证过，`npc/Makefile` 尚未修改。**

## 1. 耗时分布

改动一个 Scala 文件后，各步耗时：

| 步骤 | 耗时 |
|---|---:|
| mill：编译 Scala 并生成 Verilog | 13.2 s |
| Verilator：生成 C++ | 2.4 s |
| g++：编译 C++ | 36.1 s |
| 合计 | 约 52 s |

mill 在其他情况下的耗时：源码未改 5.5 s，首次全量编译 31 s。

纯 NPC（`USE_YSYXSOC=0`）的 Verilator 为 1.0 s，C++ 编译为 21.5 s。

## 2. 瓶颈

带 SoC 的版本中，单独编译最慢的几个文件：

| 文件 | 耗时 |
|---|---:|
| `VysyxSoCFull__Trace__0__Slow.cpp` | 29.0 s |
| `VysyxSoCFull___024root__1.cpp` | 8.1 s |
| `VysyxSoCFull__Trace__0.cpp` | 6.5 s |
| `VysyxSoCFull___024root__0.cpp` | 5.8 s |
| `verilated.cpp` | 4.8 s |

- `Trace__0__Slow.cpp` 由 `--trace-fst` 产生，主要用于登记波形信号。单个文件无法并行编译，所以其他文件编完后仍要等它。
- Verilator 把不常执行的代码放进 `*__Slow.cpp`，用 `OPT_SLOW`（默认不优化）编译，其余用 `OPT_FAST`（默认 `-Os`）。
- `nvboard/scripts/nvboard.mk` 给 `CXXFLAGS` 加了 `-O3`，`npc/Makefile` 又经 `-CFLAGS "$(CXXFLAGS) ..."` 传给所有文件。它排在 `OPT_SLOW` / `OPT_FAST` 之后，会覆盖两者。因此只设置 `OPT_SLOW` 不起作用，必须同时去掉这个 `-O3`。

## 3. 建议改法

在 `VERILATOR_BASE_FLAGS` 中加入：

```make
-MAKEFLAGS "OPT_FAST=-O3 OPT_SLOW=-O0"
```

并把 NPC 与 SoC 两处 `-CFLAGS` 中的 `$(CXXFLAGS)` 换成：

```make
$(filter-out -O3,$(CXXFLAGS))
```

## 4. 效果

带 SoC 的版本，C++ 编译耗时：

| 配置 | 现在 | 改后 | 改后并去掉 `--trace-fst` |
|---|---:|---:|---:|
| 完整版 | 36.1 s | 14.4 s | 未测 |
| perf 版（`-DPERF_BUILD`） | 39.1 s | 14.8 s | 9.8 s |

perf 版运行 microbench（r = 0，各 3 次），三种编译方式都是 good trap，周期数均为 5,282,954：

| 编译方式 | 运行耗时 |
|---|---:|
| 现在 | 12.9 – 13.8 s |
| 改后 | 12.7 – 14.1 s |
| 改后并去掉 `--trace-fst` | 12.1 – 13.3 s |

三者的差别在波动范围内，没有看到仿真变慢。

`--trace-fst` 只能在 perf 版中去掉：完整版的 `ENABLE_FST`（`csrc/config.h`）需要它。

## 5. 测量条件与未验证的部分

- 2026-12-13 测量，Core Ultra 5 125H / WSL2，18 线程，g++ 13.3.0，Verilator 5.049。
- RTL 为提交 `f672c10` 导出的源码，ysyxSoC 为 `ccef7274`。
- C++ 编译每次都从空目录开始，关闭 ccache；编译耗时各测一次。
- 直接调用 mill 和 verilator，没有经过 `make`，因此不含 `git_commit` 的自动提交和 `sync`，实际等待时间可能更长。
- 完整版（difftest、NVBoard、波形）改后只确认能编译，**没有运行仿真**。改 Makefile 后应先跑一次 `make sim-ysyxsoc`，并检查波形能否正常打开。
- 纯 NPC 没有测量改后的耗时。
