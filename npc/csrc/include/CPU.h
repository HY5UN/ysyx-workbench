#pragma once
#include "include/common.h"
#include "include/difftest.h"

// 仿真结束原因. 各结束方式只调用 CPU::stop 记录原因并返回, 不直接退出;
// 收尾 (关闭 trace, 性能报告, 退出码) 统一在 sdb.cpp 的 sim_exit 中完成
enum class SimResult
{
    Running,          // 尚未结束
    GoodTrap,         // ebreak 且 a0 == 0, 唯一退出码为 0 的结果
    BadTrap,          // ebreak 且 a0 != 0
    Timeout,          // 仿真墙钟时间达到 MAX_SIM_TIME_MINUTES
    Hang,             // 连续 MAX_CYCLES_WITHOUT_COMMIT 个周期没有指令提交
    DifftestMismatch, // 与 NEMU 的状态不一致
    Finish,           // RTL 调用了 $finish
    Error,            // 运行时致命错误 (如访问没有处理函数的 MMIO 地址)
    Quit,             // 程序结束前退出 (SDB 中的 q 或 EOF)
};
const char *sim_result_name(SimResult r);

class CPU
{
public:
    CPU(int argc, char **argv);
    ~CPU();

    void print_all_regs();
    void reset(int n);
    void execute(uint64_t steps); // 执行至多 steps 个周期, 结束 (result 不为 Running) 时停止
    void execute_once();
    void stop(SimResult r);       // 记录结束原因, 只保留第一个
    void close_traces();          // 关闭波形与各类 trace 文件, 可重复调用
    VysyxSoCFull *top = nullptr;
    VerilatedFstC *tfp = nullptr;
    VerilatedContext *contextp = nullptr;
    DiffTest *difftest = nullptr;
    long long cycle_count = 0; 
    long long inst_count = 0;
    long long last_commit_cycle = 0; // 最近一次有指令提交的周期, 用于卡死检测
    SimResult result = SimResult::Running;

    // 最近一条提交的指令 (由 dpic_commit 更新)
    uint32_t pc = 0;
    uint8_t pc_tag = 0;
    uint32_t inst = 0;
    uint32_t is_branch;
    

private:
    uint64_t sim_time = 0;
};

extern CPU *cpu;

void dpic_ebreak(int pc);
void dpic_inst_finish();
