#include "include/common.h"
#include "include/difftest.h"

class CPU
{
public:
    CPU(int argc, char **argv);
    ~CPU();

    void reg_print();
    void reset(int n);
    bool execute(uint64_t steps);
    bool execute_once();
    VysyxSoCFull *top = nullptr;
    VerilatedFstC *tfp = nullptr;
    VerilatedContext *contextp = nullptr;
    DiffTest *difftest = nullptr;
    long long cycle_count = 0; 
    long long inst_count = 0;
    long long last_commit_cycle = 0; // 最近一次有指令提交的周期, 用于卡死检测
    bool good_trap = false;          // 是否以 good trap 结束, 决定进程退出码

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
