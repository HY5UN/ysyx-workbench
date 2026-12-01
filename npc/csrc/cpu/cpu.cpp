#include "include/common.h"
#include "include/trace.h"
#include "include/CPU.h"
#include "config.h"
#include <chrono>
#ifdef USE_NVBOARD
#include "nvboard.h"
#endif

static bool dpic_ebreak_triggered = false;
static uint32_t ebreak_pc = 0;
static bool dpic_inst_finish_flag = false;
static std::chrono::steady_clock::time_point prog_start = std::chrono::steady_clock::now();
static std::chrono::steady_clock::time_point last_print = prog_start;

CPU::CPU(int argc, char **argv)
{
    contextp = new VerilatedContext;
    contextp->commandArgs(argc, argv);
    top = new VysyxSoCFull{contextp};

#ifdef ENABLE_DIFFTEST
    difftest = new DiffTest();
    if (difftest == nullptr)
    {
        std::cerr << "Failed to initialize DiffTest." << std::endl;
        exit(1);
    }
#endif
    fst_init(top);
#ifdef USE_NVBOARD
    void nvboard_bind_all_pins(VysyxSoCFull * top);
    nvboard_bind_all_pins(top);
    nvboard_init();
#endif
#ifdef RECORD_PCTRACE
    if (!pctrace_write_init())
    {
        printf("pctrace_write_init failed\n");
        exit(1);
    }
#endif
#ifdef RECORD_BRTRACE
    if (!branchtrace_write_init())
    {
        printf("branchtrace_write_init failed\n");
        exit(1);
    }
#endif
}

CPU::~CPU()
{
#ifdef USE_NVBOARD
    nvboard_quit();
#endif

    fst_close();
    delete top;
    delete contextp;
}

const char *reg_names[] = {
  "$0", "ra", "sp", "gp", "tp", "t0", "t1", "t2",
  "s0", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
  "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7",
  "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6"
};

void CPU::print_all_regs()
{
    for (int i = 0; i < REG_NUM; i++)
    {
        if (i % 8 == 0 && i != 0)
            printf("\n");
        printf("\tx%-2d(%s): 0x%08x ", i, reg_names[i], dut_CPU_state.gpr[i]);
    }
    printf("\n");
}

void CPU::reset(int n)
{
    top->reset = 1;
    for (int i = 0; i < n; i++)
    {
        top->clock = 0;
        top->eval();
        // #ifdef ENABLE_FST
        //         fst_dump_once();
        // #endif
        top->clock = 1;
        top->eval();
#ifdef USE_NVBOARD
        nvboard_update();
#endif
        cycle_count++;
#ifdef ENABLE_FST
        fst_dump_once();
#endif
    }
    top->reset = 0;
    top->clock = 0;
    top->eval();
    last_commit_cycle = cycle_count; // 卡死检测从复位结束开始计

#ifdef ENABLE_FTRACE
    if (ftrace_enabled)
    {
        get_init_func_symbols(pc);
    }

#endif
}

const char *sim_result_name(SimResult r)
{
    switch (r)
    {
    case SimResult::Running:
        return "running";
    case SimResult::GoodTrap:
        return "good_trap";
    case SimResult::BadTrap:
        return "bad_trap";
    case SimResult::Timeout:
        return "timeout";
    case SimResult::Hang:
        return "hang";
    case SimResult::DifftestMismatch:
        return "difftest_mismatch";
    case SimResult::Finish:
        return "finish";
    case SimResult::Error:
        return "error";
    case SimResult::Quit:
        return "quit";
    }
    return "unknown";
}

void CPU::stop(SimResult r)
{
    if (result == SimResult::Running)
        result = r;
}

void CPU::close_traces()
{
    fst_close();
#ifdef RECORD_PCTRACE
    if (pctrace_write_close())
    {
        printf("pctrace_write_close success\n");
    }
    else
    {
        printf("pctrace_write_close failed\n");
    }
#endif
#ifdef RECORD_BRTRACE
    if (branchtrace_write_close())
    {
        printf("branchtrace_write_close success\n");
    }
    else
    {
        printf("branchtrace_write_close failed\n");
    }
#endif
}

void CPU::execute(uint64_t steps)
{
    if (result != SimResult::Running)
    {
        printf("Program has ended (%s).\n", sim_result_name(result));
        return;
    }
    for (; steps > 0 && result == SimResult::Running; steps--)
    {
        execute_once();
        if (contextp->gotFinish())
            stop(SimResult::Finish);
    }
}

void CPU::execute_once()
{

    top->clock = 0;
    top->eval();
#ifdef USE_NVBOARD
    // nvboard_update();
#endif
#ifdef ENABLE_FST
    fst_dump_once();
#endif
    top->clock = 1;
    top->eval();
#ifdef USE_NVBOARD
    nvboard_update();
#endif
#ifdef ENABLE_FST
    fst_dump_once();
#endif
    if (dut_CPU_state.gpr[2] > 0x82042e3c)
    {
        // printf("[npc] sp = 0x%08x\n", dut_CPU_state.gpr[2]);
    }

    // ================= 性能监控与超时管理 =================
    if (cycle_count % 500000 == 0)
    {
        auto now = std::chrono::steady_clock::now();

        // 1. 处理超时停机逻辑
        auto elapsed_mins = std::chrono::duration_cast<std::chrono::minutes>(now - prog_start).count();
        if (elapsed_mins >= MAX_SIM_TIME_MINUTES)
        {
            printf("\n======================================================\n");
            printf(">>> [TIMEOUT] 仿真已运行 %ld 分钟，达到最大允许时长！\n", elapsed_mins);
            printf(">>> 强制停机！(最近提交 PC = 0x%08x)\n", pc);
            printf("======================================================\n");
            stop(SimResult::Timeout);
            return;
        }

        // 2. 处理 5 秒打印一次平均频率逻辑
        if (std::chrono::duration_cast<std::chrono::seconds>(now - last_print).count() >= 5)
        {
            double sec = std::chrono::duration<double>(now - prog_start).count();
            printf("\n[FREQ] time=%.2fs  cycles=%llu  inst_cnt=%llu  avg_freq=%.2f Hz\n",
                   sec, (unsigned long long)cycle_count, (unsigned long long)inst_count, cycle_count / sec);
            last_print = now;
        }
    }
    // =========================================================
    cycle_count++;
    contextp->timeInc(1);

    // 卡死检测: 连续 MAX_CYCLES_WITHOUT_COMMIT 个周期没有指令提交
    if (dpic_inst_finish_flag)
    {
        last_commit_cycle = cycle_count;
    }
    else if (cycle_count - last_commit_cycle >= MAX_CYCLES_WITHOUT_COMMIT)
    {
        printf("\n======================================================\n");
        printf(">>> [HANG] 已连续 %lld 个周期没有指令提交！\n", cycle_count - last_commit_cycle);
        if (inst_count == 0)
            printf(">>> 复位后还没有任何指令提交\n");
        else
            printf(">>> 最近提交: PC = 0x%08x  Tag = 0x%02x  inst = 0x%08x  周期 = %lld\n",
                   pc, pc_tag, inst, last_commit_cycle);
        printf("======================================================\n");
        stop(SimResult::Hang);
        return;
    }

    if (dpic_ebreak_triggered && result == SimResult::Running)
    {

#ifdef ENABLE_DIFFTEST
        difftest->in_mismatch = false;
#endif
        bool good = dut_CPU_state.gpr[10] == 0;
        stop(good ? SimResult::GoodTrap : SimResult::BadTrap);
        if (good)
        {
            printf(">>> HIT GOOD TRAP!\n");
        }
        else
        {
            print_all_regs();
            printf(">>> HIT BAD TRAP! x10 = 0x%08x\n", dut_CPU_state.gpr[10]);
        }
        printf(">>> pc= 0x%08x  总周期=%llu  总指令=%llu    ipc=%.4f\n", ebreak_pc, cycle_count, inst_count, (float)inst_count / cycle_count);
    }
    if (dpic_inst_finish_flag)
    {
        dpic_inst_finish_flag = false;
        inst_count++;
// printf("%llu ", cycle_count); //  打印周期数
#ifdef RECORD_PCTRACE
        pctrace_write_record(pc);
#endif
#ifdef RECORD_BRTRACE
        branchtrace_write_record(pc, inst);
#endif

#ifdef ENABLE_ITRACE
        itrace_write(pc, inst);
        trace_log();

#endif

#ifdef ENABLE_FTRACE

        if (ftrace_enabled)
        {
            int rd = (inst >> 7) & 0x1F;
            int rs1 = (inst >> 15) & 0x1F;
            if (was_jal())
                ftrace_record(pc, true);

            else if (was_jalr())
                ftrace_record(pc, false);

            save_prev_state(pc, inst, rd, rs1);
        }

#endif

#ifdef ENABLE_DIFFTEST
        // 发现不一致后再执行 STEPS_AFTER_MISMATCH 条指令, 便于在波形中观察
        if (difftest->in_mismatch)
        {
            if (difftest->steps_after_mismatch-- > 0)
            {
                return;
            }
            stop(SimResult::DifftestMismatch);
            return;
        }
        if (!difftest->step())
        {
            difftest->in_mismatch = true;
            if (difftest->steps_after_mismatch > 0)
            {
                return;
            }
            stop(SimResult::DifftestMismatch);
            return;
        }
#endif
    }
}

void dpic_ebreak(int pc)
{
    dpic_ebreak_triggered = true;
    ebreak_pc = (uint32_t)pc;
}
void dpic_inst_finish()
{
    dpic_inst_finish_flag = true;
}
