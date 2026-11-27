// ==========================================
// 性能计数器 (仿真器侧)
//
// 计数器在 RTL 中由 Perf.acc 声明并在硬件中累加 (npc/src/main/scala/utils/Perf.scala),
// 程序 ebreak 时 RTL 通过 DPI-C 逐个调用 perf_report(name, value) 报告最终值.
// 微结构参数由 Perf.param 声明, 在同一时刻通过 perf_param(name, value) 报告.
// 这里不需要为某个具体计数器写代码: 仪表盘中缺少输入的指标会自动跳过,
// 所有计数器都会出现在末尾的完整列表中.
// ==========================================
#include <cstdint>
#include <iomanip>
#include <iostream>
#include <map>
#include <sstream>
#include <string>

#include "include/common.h"

static std::map<std::string, uint64_t> counters;
static std::map<std::string, uint64_t> params;

extern "C" void perf_report(const char *name, long long value)
{
  counters[name] = (uint64_t)value;
}

extern "C" void perf_param(const char *name, long long value)
{
  params[name] = (uint64_t)value;
}

static bool has(const char *name) { return counters.count(name) != 0; }

static uint64_t get(const char *name)
{
  auto it = counters.find(name);
  return it == counters.end() ? 0 : it->second;
}

static double ratio(uint64_t a, uint64_t b) { return b == 0 ? 0.0 : (double)a / b; }

static std::string fixed(double v, int prec, const char *suffix = "")
{
  std::ostringstream oss;
  oss << std::fixed << std::setprecision(prec) << v << suffix;
  return oss.str();
}

static std::string pct(uint64_t a, uint64_t b) { return fixed(100.0 * ratio(a, b), 2, "%"); }

static void line(const std::string &key, const std::string &value)
{
  std::cout << "  " << std::left << std::setw(28) << key << value << "\n";
}

static void section(const char *title) { std::cout << "[ " << title << " ]\n"; }

void print_performance_counters()
{
  const char *bar = "==========================================================================================\n";
  uint64_t cycles = get("cycles");
  uint64_t instrs = get("instrs");

  std::cout << "\n" << bar << "                                CPU PERFORMANCE DASHBOARD\n" << bar;
  if (counters.empty() || cycles == 0)
  {
    std::cout << "Error: performance counters were not reported or the window never opened.\n" << bar;
    return;
  }

  if (!params.empty())
  {
    section("Params");
    for (const auto &kv : params)
      line(kv.first, std::to_string(kv.second));
  }

  section("Global");
  line("cycles", std::to_string(cycles));
  line("instrs", std::to_string(instrs));
  line("IPC", fixed(ratio(instrs, cycles), 4));

  section("Frontend");
  if (has("ifu_fetched"))
  {
    uint64_t fetched = get("ifu_fetched");
    uint64_t squashed = fetched > instrs ? fetched - instrs : 0;
    line("fetched", std::to_string(fetched));
    line("squashed (of fetched)", std::to_string(squashed) + "  " + pct(squashed, fetched));
    if (has("icache_misses"))
      line("icache miss rate", pct(get("icache_misses"), fetched));
  }
  if (has("icache_refills") && has("icache_refill_cycles"))
    line("icache refill latency", fixed(ratio(get("icache_refill_cycles"), get("icache_refills")), 2, " cyc"));
  if (has("idu_empty"))
    line("idu empty (of cycles)", pct(get("idu_empty"), cycles));

  section("Branch");
  if (has("bp_branches") && has("bp_mispredicts"))
  {
    line("branches", std::to_string(get("bp_branches")));
    line("mispredicts", std::to_string(get("bp_mispredicts")));
    line("accuracy", pct(get("bp_branches") - get("bp_mispredicts"), get("bp_branches")));
  }
  if (has("bp_jumps"))
    line("jumps", std::to_string(get("bp_jumps")));
  if (has("exu_redirects"))
    line("exu redirects", std::to_string(get("exu_redirects")));
  if (has("wbu_redirects"))
    line("wbu redirects", std::to_string(get("wbu_redirects")));

  section("Stall (of cycles)");
  if (has("idu_raw_stall"))
    line("raw stall", pct(get("idu_raw_stall"), cycles));
  if (has("idu_raw_stall_bubble"))
    line("raw stall on bubble", pct(get("idu_raw_stall_bubble"), cycles));
  if (has("lsu_stall"))
    line("lsu stall", pct(get("lsu_stall"), cycles));

  section("LSU");
  if (has("lsu_reads") && has("lsu_read_cycles"))
    line("read latency", fixed(ratio(get("lsu_read_cycles"), get("lsu_reads")), 2, " cyc") +
                             "  (" + std::to_string(get("lsu_reads")) + " reads)");
  if (has("lsu_writes") && has("lsu_write_cycles"))
    line("write latency", fixed(ratio(get("lsu_write_cycles"), get("lsu_writes")), 2, " cyc") +
                              "  (" + std::to_string(get("lsu_writes")) + " writes)");

  section("Commit Mix (of instrs)");
  const std::string commit_prefix = "commit_";
  for (const auto &kv : counters)
  {
    if (kv.first.compare(0, commit_prefix.size(), commit_prefix) == 0 && kv.second > 0)
      line(kv.first.substr(commit_prefix.size()), std::to_string(kv.second) + "  " + pct(kv.second, instrs));
  }

//   section("All Counters");
//   for (const auto &kv : counters)
//     line(kv.first, std::to_string(kv.second));
//   std::cout << bar;
}
