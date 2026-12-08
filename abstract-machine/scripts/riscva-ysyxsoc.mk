# riscva: ysyx A 阶段目标指令集, 随 NPC 实现逐步扩展 (当前: RV32IM)
include $(AM_HOME)/scripts/isa/riscv.mk
include $(AM_HOME)/scripts/platform/ysyxsoc.mk
COMMON_CFLAGS += -march=rv32im_zicsr_zifencei -mabi=ilp32  # overwrite
LDFLAGS       += -melf32lriscv                     # overwrite

AM_SRCS += riscv/npc/libgcc/multi3.c \
           riscv/npc/libgcc/ashldi3.c \
           riscv/npc/libgcc/unused.c
