# ==============================================================================
# 全局配置
# ==============================================================================
TOPNAME = ysyxSoCFull
CORENAME = ysyx_26010036
BUILD_DIR = ./build
YSYXSOC_DIR = $(abspath ../ysyxSoC)

YOSYS_STA_DIR ?= $(abspath ./tools/yosys-sta)
CLK_FREQ_MHZ ?= 500
CLK_PORT_NAME ?= clock
SYN_FLATTEN ?= 1
SDC_FILE ?= $(YOSYS_STA_DIR)/scripts/default.sdc

# ysyxSoC 访存延迟系数 r = CPU 频率 / 设备频率, 0 表示不加延迟
# 仿真启动时以 Q16 定点数通过 plusarg 传入 delayer, 修改 r 无需重新生成 Verilog 或重新编译
SOC_DELAY_R ?= 0
SOC_DELAY_R_Q16 = $(shell awk 'BEGIN { printf "%d", $(SOC_DELAY_R) * 65536 + 0.5 }')

# C源码 (两者通用的基础C代码)
CSRCS = $(shell find $(abspath ./csrc) -name "*.c" -o -name "*.cc" -o -name "*.cpp")
CHDRS = $(shell find $(abspath ./csrc) -name "*.h")

.SECONDARY:
-include ../Makefile

# ==============================================================================
# 目录与生成物定义 (隔离各目标的构建环境)
# ==============================================================================
NPC_SIM_DIR = $(BUILD_DIR)/sim_npc
SOC_SIM_DIR = $(BUILD_DIR)/sim_ysyxsoc
SYN_DIR     = $(BUILD_DIR)/syn

# 各自专属的 Verilog 目标文件
NPC_SV = $(NPC_SIM_DIR)/$(TOPNAME).sv
SOC_SV = $(SOC_SIM_DIR)/$(CORENAME).sv
SYN_SV = $(BUILD_DIR)/$(CORENAME).sv


# 各自专属的 Verilator 编译产物
NPC_BIN = $(NPC_SIM_DIR)/$(TOPNAME)
SOC_PERF_TAG = $(if $(PERF_JSON),_perf)
SOC_BIN = $(SOC_SIM_DIR)/$(TOPNAME)$(SOC_PERF_TAG)

# Verilator 基础通用参数
VERILATOR_BASE_FLAGS = --cc --exe --build \
                       --timescale "1ns/1ns" \
                       --no-timing --trace-fst --autoflush \
                       -j $(shell nproc) -O3 --output-split 20000
LDFLAGS += -lreadline

# ==============================================================================
# NVBoard 专属配置 (无条件链接到 SoC 环境中)
# ==============================================================================
ifeq ($(NVBOARD_HOME),)
    $(error NVBOARD_HOME未设置，请先 export NVBOARD_HOME=<nvboard项目路径>)
endif
include $(NVBOARD_HOME)/scripts/nvboard.mk

NXDC_FILES ?= $(abspath ./constr/$(TOPNAME).nxdc)
SRC_AUTO_BIND = $(SOC_SIM_DIR)/auto_bind.cpp

# 自动生成引脚绑定文件（放入SOC专属目录）
$(SRC_AUTO_BIND): $(NXDC_FILES)
	@mkdir -p $(dir $@)
	python3 $(NVBOARD_HOME)/scripts/auto_pin_bind.py $^ $@

SOC_EXTRA_CSRCS = $(SRC_AUTO_BIND)
SOC_EXTRA_LIBS  = $(NVBOARD_ARCHIVE)
SOC_EXTRA_VFLAGS = -I$(INC_PATH)

# ==============================================================================
# 1. Chisel 构建规则 (各自生成专属的 .sv)
# ==============================================================================

SCALA_SRCS = $(shell find ./src -name "*.scala")

# [纯 NPC 环境] ElaborateFull
$(NPC_SV): $(SCALA_SRCS)
	@echo "--- Generating Verilog for Pure NPC ---"
	@mkdir -p $(NPC_SIM_DIR)
	USE_YSYXSOC=0 ENABLE_DPIC=1 mill -i runMain ElaborateFull --target-dir $(NPC_SIM_DIR)
	@sh -c 'cat $(NPC_SIM_DIR)/*.v $(NPC_SIM_DIR)/*.sv > $@.tmp 2>/dev/null || true'
	@sh -c 'rm -f $(NPC_SIM_DIR)/*.v $(NPC_SIM_DIR)/*.sv'
	@mv $@.tmp $@

# [SoC 环境] ElaborateCore
$(SOC_SV): $(SCALA_SRCS)
	@echo "--- Generating Verilog for ysyxSoC ---"
	@mkdir -p $(SOC_SIM_DIR)
	USE_YSYXSOC=1 ENABLE_DPIC=1 mill -i runMain ElaborateCore --target-dir $(SOC_SIM_DIR)
	@sh -c 'cat $(SOC_SIM_DIR)/*.v $(SOC_SIM_DIR)/*.sv > $@.tmp 2>/dev/null || true'
	@sh -c 'rm -f $(SOC_SIM_DIR)/*.v $(SOC_SIM_DIR)/*.sv'
	@mv $@.tmp $@




# [Syn 综合环境] ElaborateCore, 无DPIC
$(SYN_SV): $(SCALA_SRCS)
	@echo "--- Generating Verilog for Synthesis ---"
	@mkdir -p $(SYN_DIR)
	USE_YSYXSOC=1 ENABLE_DPIC=0 mill -i runMain ElaborateCore --target-dir $(SYN_DIR)
	@sh -c 'cat $(SYN_DIR)/*.v $(SYN_DIR)/*.sv > $@.tmp 2>/dev/null || true'
	@sh -c 'rm -f $(SYN_DIR)/*.v $(SYN_DIR)/*.sv'
	@mv $@.tmp $@

verilog: $(SYN_SV)

.PHONY: verilog


# ==============================================================================
# 2. Verilator 编译规则 (生成 .out 文件)
# ==============================================================================

# [纯 NPC 编译]
$(NPC_BIN): $(NPC_SV) $(CSRCS) $(CHDRS)
	@echo "--- Building NPC with Verilator ---"
	@mkdir -p $(NPC_SIM_DIR)/obj_dir
	verilator $(VERILATOR_BASE_FLAGS) \
		--Mdir $(NPC_SIM_DIR)/obj_dir \
		-o $(abspath $@) \
		--top-module $(TOPNAME) \
		-I$(abspath $(NPC_SIM_DIR)) \
		$(NPC_SV) $(CSRCS) \
		-CFLAGS "$(CXXFLAGS) -I$(abspath ./csrc) -DUSE_YSYXSOC=0" \
		-LDFLAGS "$(LDFLAGS)" \
# 		--public-flat-rw

# [SoC 编译] - 包含外设等额外依赖，以及动态引入的 NVBoard
SOC_VSRCS = $(SOC_SV) \
            $(shell find $(YSYXSOC_DIR)/perip -name "*.v") \
            $(YSYXSOC_DIR)/build/ysyxSoCFull.v

$(SOC_BIN): $(SOC_VSRCS) $(CSRCS) $(CHDRS) $(SRC_AUTO_BIND) $(SOC_EXTRA_LIBS)
	@echo "--- Building ysyxSoC with Verilator ---"
	@mkdir -p $(SOC_SIM_DIR)/obj_dir$(SOC_PERF_TAG)
	verilator $(VERILATOR_BASE_FLAGS) \
		--Mdir $(SOC_SIM_DIR)/obj_dir$(SOC_PERF_TAG) \
		-o $(abspath $@) \
		--top-module $(TOPNAME) \
		-I$(abspath $(BUILD_DIR)/verification) \
		-I$(YSYXSOC_DIR)/perip/uart16550/rtl \
		-I$(YSYXSOC_DIR)/perip/spi/rtl \
		$(SOC_VSRCS) $(CSRCS) $(SOC_EXTRA_CSRCS) $(SOC_EXTRA_LIBS) \
		-CFLAGS "$(CXXFLAGS) -I$(abspath ./csrc) -DUSE_YSYXSOC=1 $(if $(PERF_JSON),-DPERF_BUILD) $(SOC_EXTRA_VFLAGS)" \
		-LDFLAGS "$(LDFLAGS)"

# ==============================================================================
# 3. 运行伪目标与综合流程 (对外暴露的命令)
# ==============================================================================

# RTL仿真 (纯NPC)
sim: $(NPC_BIN)
	$(call git_commit, "sim RTL - NPC")
	@echo "--- Running Simulation (NPC) ---"
	$(NPC_BIN) IMG=$(IMG) BUILD=$(BUILD_DIR)

gdb: $(NPC_BIN)
	$(call git_commit, "sim RTL - NPC")
	@echo "--- Running Simulation (NPC) ---"
	gdb --args $(NPC_BIN) IMG=$(IMG) BUILD=$(BUILD_DIR)

# RTL仿真 (SoC) 
sim-ysyxsoc: $(SOC_BIN)
	$(call git_commit, "sim RTL - ysyxSoC")
	@echo "--- Running Simulation (ysyxSoC, r = $(SOC_DELAY_R)) ---"
	$(SOC_BIN) IMG=$(IMG) BUILD=$(BUILD_DIR) +soc_delay_q16=$(SOC_DELAY_R_Q16) $(PERF_SIM_ARGS)


# Yosys 综合
syn: $(SYN_SV)
	$(call git_commit, "run yosys synthesis")
	@mkdir -p $(YOSYS_STA_DIR)/result
	@if $(MAKE) -C $(YOSYS_STA_DIR) syn \
		DESIGN=$(CORENAME) \
		RTL_FILES="$(abspath $(SYN_SV))" \
		CLK_FREQ_MHZ=$(CLK_FREQ_MHZ) \
		CLK_PORT_NAME=$(CLK_PORT_NAME) \
		SYN_FLATTEN=$(SYN_FLATTEN) \
		SDC_FILE=$(abspath $(SDC_FILE)); then \
		echo "=> Synthesis Success."; \
	else \
		echo "=> Synthesis Failed!"; \
		exit 1; \
	fi

sta:
	$(call git_commit, "run yosys sta")
	$(MAKE) -C $(YOSYS_STA_DIR) sta \
		DESIGN=$(CORENAME) \
		RTL_FILES="$(abspath $(SYN_SV))" \
		CLK_FREQ_MHZ=$(CLK_FREQ_MHZ) \
		CLK_PORT_NAME=$(CLK_PORT_NAME) \
		SYN_FLATTEN=$(SYN_FLATTEN) \
		SDC_FILE=$(abspath $(SDC_FILE))

clean:
	-rm -rf $(BUILD_DIR)

.PHONY: sim sim-ysyxsoc syn sta rt rt-soc perf perf-sim perf-ppa mi mi-soc clean


-include ./tools/iverilog/iverilog.mk

#快捷命令
rt:
	$(MAKE) -C $(NPC_HOME)/../rt-thread-am/bsp/abstract-machine run ARCH=riscva-npc

rt-soc:
	$(MAKE) -C $(NPC_HOME)/../rt-thread-am/bsp/abstract-machine run ARCH=riscva-ysyxsoc

mi:
	$(MAKE) -C $(NPC_HOME)/../am-kernels/benchmarks/microbench run ARCH=riscva-npc

mi-soc:
	$(MAKE) -C $(NPC_HOME)/../am-kernels/benchmarks/microbench run ARCH=riscva-ysyxsoc

test:
	$(MAKE) -C $(NPC_HOME)/resources/tests run ARCH=riscva-npc
.PHONY: rt rt-soc mi mi-soc test


# ==============================================================================
# 性能评估
#   make perf-sim [BENCH=microbench] [ARGS=test] [PERF_CPU_MHZ=500]
#     在 ysyxSoC 上运行程序, 写出 build/perf/sim-<BENCH>-<ARGS>.json
#   make perf-ppa [PERF_CPU_MHZ=500] [SYN_FLATTEN=1]
#     以 PERF_CPU_MHZ 为约束综合并做 STA (RTL 未变时复用结果), 由 scripts/ppa.py
#     写出 build/perf/ppa.json (SYN_FLATTEN=0 时为 ppa-hier.json)
#   make perf  依次执行以上两步
# 失败时返回非 0; 仿真已写出的数据 (若有) 改名为 sim-<BENCH>-<ARGS>.failed.json
# ==============================================================================
BENCH        ?= microbench
ARGS         ?= test
PERF_CPU_MHZ ?= 500
PERF_DEV_MHZ  = 100
PERF_DIR      = $(abspath $(BUILD_DIR)/perf)
PERF_SIM_OUT  = $(PERF_DIR)/sim-$(BENCH)-$(ARGS).json
PERF_SIM_TMP  = $(PERF_SIM_OUT).tmp
PERF_PPA_OUT  = $(PERF_DIR)/ppa$(if $(filter 0,$(SYN_FLATTEN)),-hier).json
PPA_RESULT_DIR = $(YOSYS_STA_DIR)/result/$(CORENAME)-$(PERF_CPU_MHZ)MHz$(if $(filter 0,$(SYN_FLATTEN)),-hier)
BENCH_DIR     = $(firstword $(wildcard $(abspath ../am-kernels/benchmarks/$(BENCH) ../am-kernels/kernels/$(BENCH))))

# 列出主仓库与各嵌入仓库 (gitlink) 中已跟踪文件的修改, 为空即 meta.dirty = false.
# 嵌入仓库自己的子模块内的修改不算: ysyxSoC 的 make dev-init 会给 rocket-chip 打补丁而不提交
PERF_STATUS_CMD = cd .. && git status --porcelain --untracked-files=no --ignore-submodules=dirty && \
	git ls-files -s | awk '$$1 == 160000 { print $$4 }' | while read -r d; do \
		if [ -e "$$d/.git" ]; then git -C "$$d" status --porcelain --untracked-files=no --ignore-submodules=dirty; fi; \
	done
# 在 recipe 中展开, 两种数据记录同样的 commit / dirty
PERF_COMMIT_SH = $$(git -C .. rev-parse --short HEAD)
PERF_DIRTY_SH  = $$(test -z "$$($(PERF_STATUS_CMD))" && echo false || echo true)

# 由 make perf 以命令行变量逐级传到 sim-ysyxsoc, 平时为空
ifneq ($(PERF_JSON),)
PERF_SIM_ARGS = PERF_JSON=$(PERF_JSON) PERF_BENCH=$(PERF_BENCH) PERF_ARGS=$(PERF_ARGS) \
                PERF_CPU_MHZ=$(PERF_CPU_MHZ) PERF_DEV_MHZ=$(PERF_DEV_MHZ) \
                PERF_COMMIT=$(PERF_COMMIT) PERF_DIRTY=$(PERF_DIRTY)
endif

perf-sim:
	@test -n "$(BENCH_DIR)" || { echo "make perf-sim: benchmark '$(BENCH)' not found"; exit 1; }
	@mkdir -p $(PERF_DIR)
	@rm -f $(PERF_SIM_OUT) $(PERF_SIM_OUT:.json=.failed.json)
	@: > $(PERF_SIM_TMP)
	-$(MAKE) -C $(BENCH_DIR) run ARCH=riscva-ysyxsoc mainargs=$(ARGS) \
		SOC_DELAY_R=$$(awk 'BEGIN { print $(PERF_CPU_MHZ) / $(PERF_DEV_MHZ) }') \
		PERF_JSON=$(PERF_SIM_TMP) PERF_BENCH=$(BENCH) PERF_ARGS=$(ARGS) \
		PERF_CPU_MHZ=$(PERF_CPU_MHZ) PERF_DEV_MHZ=$(PERF_DEV_MHZ) \
		PERF_COMMIT=$(PERF_COMMIT_SH) PERF_DIRTY=$(PERF_DIRTY_SH)
	@test -s $(PERF_SIM_TMP) || { rm -f $(PERF_SIM_TMP); \
		echo "make perf-sim: no JSON written (timeout or window never opened)"; exit 1; }
	@python3 -c 'import json, sys; sys.exit(json.load(open(sys.argv[1]))["meta"]["result"] != "good_trap")' $(PERF_SIM_TMP) \
		|| { mv -f $(PERF_SIM_TMP) $(PERF_SIM_OUT:.json=.failed.json); echo "make perf-sim: program did not hit good trap"; exit 1; }
	@mv -f $(PERF_SIM_TMP) $(PERF_SIM_OUT)
	@echo "make perf-sim: $(PERF_SIM_OUT)"

perf-ppa:
	@mkdir -p $(PERF_DIR)
	@rm -f $(PERF_PPA_OUT)
	@$(MAKE) syn CLK_FREQ_MHZ=$(PERF_CPU_MHZ) SYN_FLATTEN=$(SYN_FLATTEN) && \
		$(MAKE) sta CLK_FREQ_MHZ=$(PERF_CPU_MHZ) SYN_FLATTEN=$(SYN_FLATTEN) \
		|| { echo "make perf-ppa: synthesis or STA failed"; exit 1; }
	@python3 scripts/ppa.py $(PPA_RESULT_DIR) -o $(PERF_PPA_OUT) \
		--commit $(PERF_COMMIT_SH) --dirty $(PERF_DIRTY_SH) \
		|| { echo "make perf-ppa: PPA extraction failed"; exit 1; }
	@echo "make perf-ppa: $(PERF_PPA_OUT)"

perf:
	@$(MAKE) --no-print-directory perf-sim
	@$(MAKE) --no-print-directory perf-ppa
