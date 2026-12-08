# 仓库指南

如果后续发现或实现的新功能使本文件中的描述过时，请提出具体的更新方案，并仅在用户批准后应用。本文件应保持在 1000 字以内。

本仓库是 ysyx（一生一芯）工作台：`npc` 是用 Chisel/Scala 编写的 RV32 RISC-V 处理器核，`nemu` 是用 C 编写的 RV32IM 参考模拟器，AbstractMachine（AM）是承载所有应用和操作系统的裸机运行时层。

默认不直接帮助用户完成功能实现或测试，只提供问题回答，除非用户要求。

## 项目结构与模块组织

- `npc/` - Chisel RTL 位于 `src/main/scala/`（`core/`、`bus/`、`utils/`），C++ 仿真框架位于 `csrc/`，Scala 测试位于 `test/src/`，工具位于 `tools/`（`yosys-sta`、`iverilog`），并提供用于 Verilator/iverilog/Yosys 的 Makefile 目标。构建产物放在 `build/` 下。
- `nemu/` - C 模拟器源码位于 `src/`，通过 `make menuconfig` 配置。
- `abstract-machine/` - AM 运行时（`am/`、`klib/`），以及 `scripts/` 中各 ARCH 的构建脚本。
- `am-kernels/` - 基准测试和内核程序，例如 `benchmarks/microbench`、`coremark` 和 `dhrystone`。
- `nanos-lite/` 和 `navy-apps/` - 教学操作系统及其应用/库。
- `rt-thread-am/`、`ysyxSoC/`、`nvboard/`、`fceux-am/` - 移植、SoC 外设、开发板文件和模拟器资源。`ysyxSoC/`、`rt-thread-am/` 和 `npc/tools/yosys-sta/` 是 gitlink，它们的本地提交保存在 `patch/` 中。
- 根目录的 `Makefile` 实现 tracer 提交，不要修改它。`init.sh` 用于克隆上游子项目。

## 构建、测试与开发命令

- 使用 `bash init.sh <subproject>` 初始化，并导出 `NPC_HOME`、`NEMU_HOME`、`AM_HOME`、`NAVY_HOME`、`NVBOARD_HOME`。
- 内嵌仓库：`make -C patch check|export|apply`（在仓库内提交后执行 export）。
- 使用 `make run ARCH=riscv32e-npc [mainargs="..."]` 运行任意 AM 应用；其他目标使用 `riscv32-nemu` 或 `riscv32e-ysyxsoc`。
- 在 `npc/` 中：`make sim IMG=image.bin`（Chisel 到 Verilator）、`make sim-ysyxsoc IMG=image.bin [SOC_DELAY_R=r]`（存储器延迟，0 = 关闭）、`make sim-iverilog IMG=image.bin`、`make sim-iverilog-netlist IMG=image.bin`，以及 `syn` 和 `sta`。`make rt` 和 `make mi` 分别在 NPC 上运行 RT-Thread 和 microbench。
- 在 `nemu/` 中：`make menuconfig`、`make`，然后 `make run IMG=image.bin`。
