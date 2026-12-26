OUT := ../build/perfsim
SIM := $(OUT)/perfsim

.PHONY: all run
all: $(SIM)

$(SIM): main.cpp $(wildcard *.h)
	mkdir -p $(OUT)
	$(CXX) -std=c++17 -O2 -Wall -Wextra $(CXXFLAGS) $< -o $@

run: $(SIM)
	$(SIM) $(IMG) $(OUT)/model.json $(PARAMS)

ROOT := $(abspath ../..)
export NPC_HOME := $(ROOT)/npc
export NEMU_HOME := $(ROOT)/nemu
export AM_HOME := $(ROOT)/abstract-machine
export NVBOARD_HOME := $(ROOT)/nvboard
BENCH := $(ROOT)/am-kernels/benchmarks/microbench
# Use GCC's own freestanding headers even on hosts without RISC-V glibc headers.
AM_FLAGS := ARCH=riscva-npc CC="riscv64-linux-gnu-gcc -ffreestanding -D_LIBC_LIMITS_H_"
ifeq ($(shell command -v riscv64-linux-gnu-g++),)
AM_FLAGS += CXX="clang++ --target=riscv32-unknown-elf -Wno-unknown-warning-option -Wno-unused-command-line-argument"
endif

MICROBENCH := $(BENCH)/build/microbench-riscva-npc.bin
GRID ?= dse.json
CSV ?= $(OUT)/dse.csv

.PHONY: benchmark compare check dse
benchmark:
	$(MAKE) -B -C $(BENCH) insert-arg $(AM_FLAGS) mainargs=test

compare: $(SIM) benchmark
	$(MAKE) -C .. build/sim_npc/ysyxSoCFull
	python3 compare.py $(MICROBENCH)

dse: $(SIM) $(if $(IMG),,benchmark)
	python3 dse.py "$(or $(IMG),$(MICROBENCH))" --grid "$(GRID)" --out "$(CSV)"

check: compare
	@set -e; for name in dcache fencei mul div; do \
		printf 'NAME = %s\nSRCS = tests/%s.c\ninclude $(AM_HOME)/Makefile\n' $$name $$name | \
		  $(MAKE) -s -C ../resources/tests -f - image $(AM_FLAGS); \
		python3 compare.py ../resources/tests/build/$$name-riscva-npc.bin; \
	done
	python3 test_dse.py
