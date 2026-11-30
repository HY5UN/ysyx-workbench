#include "include/difftest.h"
#include "include/CPU.h"

CPU_State dut_CPU_state;


DiffTest::DiffTest()
{
    handle = dlopen("../nemu/build/riscv32-nemu-interpreter-so", RTLD_LAZY);
    if (!handle)
    {
        fprintf(stderr, "dlopen error: %s\n", dlerror());
        exit(1);
    }

    difftest_memcpy = (difftest_memcpy_t)dlsym(handle, "difftest_memcpy");
    difftest_regcpy = (difftest_regcpy_t)dlsym(handle, "difftest_regcpy");
    difftest_exec = (difftest_exec_t)dlsym(handle, "difftest_exec");
    difftest_init = (difftest_init_t)dlsym(handle, "difftest_init");

    if (!difftest_memcpy || !difftest_regcpy || !difftest_exec)
    {
        fprintf(stderr, "dlsym error: %s\n", dlerror());
        dlclose(handle);
        exit(1);
    }

#if USE_YSYXSOC
    difftest_memcpy(0x30000000, flash, bin_size, DIFFTEST_TO_REF);
    dut_CPU_state.nextPc = 0x30000000;
#else
    difftest_memcpy(0x80000000, memory, bin_size, DIFFTEST_TO_REF);
    dut_CPU_state.nextPc = 0x80000000;
#endif
    difftest_init(&dut_CPU_state);
    ref_pc = dut_CPU_state.nextPc;
}

DiffTest::~DiffTest()
{
    dlclose(handle);
}

bool DiffTest::step()
{
    total_step_count++;
    bool mismatch = false;

    // 本条提交指令的 pc 必须等于 REF 执行上一条之后的 pc
    // (跳转目标出错时, 在错误目标处的指令提交时报告)
    if (cpu->pc != ref_pc)
    {
        printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): PC mismatch: DUT=0x%08x, REF=0x%08x\n",
               cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, cpu->pc, ref_pc);
        mismatch = true;
    }

    // REF 访问 MMIO 时 (nemu/src/cpu/difftest/ref.c 的 skip_once) 会用 dut_CPU_state
    // 整体覆盖自身状态, 其中 nextPc 作为 REF 的 pc. 只有 load/store 会访问 MMIO,
    // 下一条 pc 必为 pc + 4
    dut_CPU_state.nextPc = cpu->pc + 4;
    difftest_exec(1);
    difftest_regcpy(&ref_CPU_state, DIFFTEST_TO_DUT);
    ref_pc = ref_CPU_state.nextPc;

    for (int i = 0; i < 32; i++)
    {
        if (dut_CPU_state.gpr[i] != ref_CPU_state.gpr[i])
        {
            printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): GPR x%d mismatch: DUT=0x%08x, REF=0x%08x\n",
                   cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, i,
                   dut_CPU_state.gpr[i], ref_CPU_state.gpr[i]);
            mismatch = true;
        }
    }

    // for (int i = 0; i < 100; i++)
    // {
    //     if (dut_CPU_state.csr[i] != ref_CPU_state.csr[i])
    //     {
    //         printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): CSR %d mismatch at pc 0x%08x: DUT=0x%08x, REF=0x%08x\n",
    //                cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, i, ref_CPU_state.nextPc,
    //                dut_CPU_state.csr[i], ref_CPU_state.csr[i]);
    //         mismatch = true;
    //     }
    // }

    // if (dut_CPU_state.memRValid || ref_CPU_state.memRValid)
    // {
    //     if (dut_CPU_state.memRValid != ref_CPU_state.memRValid)
    //     {
    //         printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Read Valid mismatch: DUT=%d, REF=%d\n",
    //                cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memRValid, ref_CPU_state.memRValid);
    //         mismatch = true;
    //     }
    //     else
    //     {
    //         if (dut_CPU_state.memAddr != ref_CPU_state.memAddr)
    //         {
    //             printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Read Addr mismatch: DUT=0x%08x, REF=0x%08x\n",
    //                    cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memAddr, ref_CPU_state.memAddr);
    //             mismatch = true;
    //         }
    //         if(dut_CPU_state.memRdata != ref_CPU_state.memRdata)
    //         {
    //             printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Read Data mismatch: DUT=0x%08x, REF=0x%08x\n",
    //                    cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memRdata, ref_CPU_state.memRdata);
    //             mismatch = true;
    //         }
    //     }
    // }
    if (dut_CPU_state.memWValid || ref_CPU_state.memWValid)
    {
        if (dut_CPU_state.memWValid != ref_CPU_state.memWValid)
        {
            printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Write Valid mismatch: DUT=%d, REF=%d\n",
                   cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memWValid, ref_CPU_state.memWValid);
            mismatch = true;
        }
        else
        {
            if (dut_CPU_state.memAddr != ref_CPU_state.memAddr)
            {
                printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Write Addr mismatch: DUT=0x%08x, REF=0x%08x\n",
                       cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memAddr, ref_CPU_state.memAddr);
                mismatch = true;
            }
            if(dut_CPU_state.memWdata != ref_CPU_state.memWdata)
            {
                printf("\n[NPC] Difftest(PC: 0x%08x Tag: 0x%02x Step: %lld Cycle: %lld): MEM Write Data mismatch: DUT=0x%08x, REF=0x%08x\n",
                       cpu->pc, cpu->pc_tag, total_step_count, cpu->cycle_count, dut_CPU_state.memWdata, ref_CPU_state.memWdata);
                mismatch = true;
            }
        }
    }


    if (mismatch)
    {
        cpu->print_all_regs();
    }

    return !mismatch;
}

// ==========================================
// DPI-C: 由 RTL 生成的 ysyx_26010036_Difftest 在每条指令提交的下一拍调用
// (npc/src/main/scala/utils/Difftest.scala), 顺序为 dpic_gpr / dpic_csr -> dpic_commit
// ==========================================
extern "C" void dpic_gpr(int idx, int value)
{
    if (idx >= 0 && idx < 32)
        dut_CPU_state.gpr[idx] = (word_t)value;
}

extern "C" void dpic_csr(int idx, int value)
{
    if (idx >= 0 && idx < 100)
        dut_CPU_state.csr[idx] = (word_t)value;
}

extern "C" void dpic_commit(int pc, int inst, char tag, int mem_addr, int mem_rdata, int mem_wdata, svBit mem_rvalid, svBit mem_wvalid)
{
    dut_CPU_state.memAddr = (word_t)mem_addr;
    dut_CPU_state.memRdata = (word_t)mem_rdata;
    dut_CPU_state.memWdata = (word_t)mem_wdata;
    dut_CPU_state.memRValid = (bool)mem_rvalid;
    dut_CPU_state.memWValid = (bool)mem_wvalid;

    cpu->pc = (word_t)pc;
    cpu->pc_tag = (uint8_t)tag;
    cpu->inst = (word_t)inst;
}
