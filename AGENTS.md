# Repository Guidelines

If the factual descriptions in this guide become outdated after new features are implemented in later conversations, propose a concrete update and apply it only after the user approves. Keep this file under 500 words.

This repository is the ysyx (One Student One Chip) workbench: `npc` is a Chisel/Scala RV32 RISC-V core, `nemu` is a C RV32IM reference emulator, and AbstractMachine (AM) is the bare-metal runtime layer that hosts all applications and OSes.

**The agent's work is limited to reading and modifying code.** The agent never executes commands, builds, or tests (including `make`); the user runs them manually.

## Project Structure & Module Organization

- `npc/` - Chisel RTL in `src/main/scala/` (`core/`, `bus/`, `utils/`), a C++ harness in `csrc/`, Scala tests in `test/src/`, `tools/` (`yosys-sta`, `iverilog`), and Makefile targets for Verilator/iverilog/Yosys. Build artifacts go under `build/`.
- `nemu/` - C emulator sources under `src/`, configured via `make menuconfig`.
- `abstract-machine/` - AM runtime (`am/`, `klib/`) and per-ARCH build scripts in `scripts/`.
- `am-kernels/` - benchmarks and kernels such as `benchmarks/microbench`, `coremark`, and `dhrystone`.
- `nanos-lite/` and `navy-apps/` - teaching OS and its applications/libraries.
- `rt-thread-am/`, `ysyxSoC/`, `nvboard/`, `fceux-am/` - ports, SoC peripherals, board files, and emulator assets. `ysyxSoC/` and `rt-thread-am/` are gitlinks; their local commits live in `patch/`.
- Root `Makefile` implements tracer commits; do not modify it. `init.sh` clones upstream subprojects.

## Build, Test, and Development Commands

**Never execute `make` commands.** The `make` invocations listed below are documented only to help understand the project's build architecture; the user runs them manually.

- Initialize with `bash init.sh <subproject>` and export `NPC_HOME`, `NEMU_HOME`, `AM_HOME`, `NAVY_HOME`, `NVBOARD_HOME`.
- Embedded repos: `make -C patch check|export|apply` (export after committing inside the repo).
- Run any AM app with `make run ARCH=riscv32e-npc [mainargs="..."]`; use `riscv32-nemu` or `riscv32e-ysyxsoc` for other targets.
- From `npc/`: `make sim IMG=image.bin` (Chisel to Verilator), `make sim-ysyxsoc IMG=image.bin [SOC_DELAY_R=r]` (memory delay, 0 = off), `make sim-iverilog IMG=image.bin`, `make sim-iverilog-netlist IMG=image.bin`, plus `syn` and `sta`. `make rt` and `make mi` run RT-Thread and microbench on NPC.
- From `nemu/`: `make menuconfig`, `make`, then `make run IMG=image.bin`.

## Coding Style & Naming Conventions

Use two-space indentation in C/C++ and Scala. C uses snake_case; Scala uses PascalCase for classes and bundles, camelCase for signals and ports. Keep builds warning-clean (AM compiles with `-Wall -Werror`). Format Scala with `npc/.scalafmt.conf` and never commit generated binaries or `build/` outputs.

## Testing Guidelines

Do not proactively run tests after implementing a feature; instead, briefly report the expected result in the reply and let the user decide when to verify. This also covers cheap checks such as `make -n` dry runs or syntax probes — leave all verification to the user.

## Commit & Pull Request Guidelines

History uses short, terse subjects (`fix`, `submit`, `ci submit`). Keep hand-written commits small and descriptive, and never hand-author the auto-generated tracer commits (`> sim RTL - NPC ...`). For PRs, summarize the change, list affected ARCH/platform targets, and include verification commands; attach logs or screenshots for user-visible behavior.
