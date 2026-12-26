// ==========================================
// 性能计数器 (仿真器侧)
//
// 计数器在 RTL 中由 Perf.acc 声明并在硬件中累加 (npc/src/main/scala/utils/Perf.scala),
// 程序 ebreak 时 RTL 通过 DPI-C 逐个调用 perf_report(name, value) 报告最终值.
// 微结构参数由 Perf.param 声明, 在同一时刻通过 perf_param(name, value) 报告.
// 这里不需要为某个具体计数器写代码: 仪表盘中缺少输入的指标会自动跳过,
// 所有计数器都会出现在末尾的完整列表中.
//
// 给出 PERF_JSON=<path> 时, 在仪表盘之后把全部数据写成 JSON (schema 1, kind "sim";
// PPA 由 scripts/ppa.py 另写一个 kind "ppa" 的 JSON). 仪表盘只供人阅读, 机器只读 JSON.
// ==========================================
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fstream>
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
    // 在 ebreak 提交沿之前采样，取指数已包含 ebreak，提交数还未包含它。
    uint64_t squashed = fetched > instrs ? fetched - instrs - 1 : 0;
    line("fetched", std::to_string(fetched));
    line("squashed (of fetched)", std::to_string(squashed) + "  " + pct(squashed, fetched));
  }
  if (has("icache_accesses"))
  {
    uint64_t accesses = get("icache_accesses");
    line("icache accesses", std::to_string(accesses));
    if (has("icache_misses"))
      line("icache miss rate", pct(get("icache_misses"), accesses));
  }
  if (has("icache_misses") && has("icache_refill_cycles"))
    line("icache miss penalty", fixed(ratio(get("icache_refill_cycles"), get("icache_misses")), 2, " cyc"));
  if (has("idu_empty"))
    line("idu empty (of cycles)", pct(get("idu_empty"), cycles));

  section("Branch");
  if (has("bp_branches") && has("bp_mispredicts"))
  {
    uint64_t br = get("bp_branches"), mis = get("bp_mispredicts");
    line("branches", std::to_string(br));
    line("mispredicts", std::to_string(mis) + "  MPKI " + fixed(1000.0 * ratio(mis, instrs), 2));
    line("accuracy", pct(br - mis, br));
    if (has("bp_taken"))
      line("taken (of branches)", pct(get("bp_taken"), br));
    if (has("bp_mispredict_taken"))
    {
      uint64_t t2n = get("bp_mispredict_taken");
      line("mispred T->N / N->T", std::to_string(t2n) + " / " + std::to_string(mis > t2n ? mis - t2n : 0));
    }
    if (has("dbg_btb_hits") && has("dbg_btb_hits_blocked"))
    {
      uint64_t hits = get("dbg_btb_hits"), blocked = get("dbg_btb_hits_blocked");
      line("btb hits (of branches)", pct(hits + blocked, br) + "  (" + std::to_string(blocked) + " blocked)");
    }
  }
  if (has("dbg_btb_updates") && has("dbg_btb_allocs") && has("dbg_btb_evictions"))
    line("btb upd / alloc / evict", std::to_string(get("dbg_btb_updates")) + " / " + std::to_string(get("dbg_btb_allocs")) +
                                        " / " + std::to_string(get("dbg_btb_evictions")));
  if (has("exu_redirects"))
    line("exu redirects", std::to_string(get("exu_redirects")));
  if (has("wbu_redirects"))
    line("wbu redirects", std::to_string(get("wbu_redirects")));

  section("Stall (of cycles)");
  if (has("idu_raw_stall"))
    line("raw stall", pct(get("idu_raw_stall"), cycles));
  if (has("dbg_idu_raw_stall_bubble"))
    line("raw stall on bubble", pct(get("dbg_idu_raw_stall_bubble"), cycles));
  if (has("lsu_hold_cycles"))
    line("lsu held until commit", pct(get("lsu_hold_cycles"), cycles));
  if (has("dbg_arb_ifu_wait") && has("dbg_arb_lsu_wait"))
    line("arb wait ifu / lsu", pct(get("dbg_arb_ifu_wait"), cycles) + " / " + pct(get("dbg_arb_lsu_wait"), cycles));

  if (has("td_issue"))
  {
    section("Issue Slots (of cycles)");
    for (const auto &kv : counters)
      if (kv.first.compare(0, 3, "td_") == 0)
        line(kv.first.substr(3), pct(kv.second, cycles));
  }

  if (has("issue_under_lsu") && has("issue_under_mdu"))
  {
    section("EXU / LSU Overlap");
    line("EXU issues under LSU", std::to_string(get("issue_under_lsu")));
    line("LSU issues under MDU", std::to_string(get("issue_under_mdu")));
    if (has("mdu_lsu_overlap_cycles") && has("lsu_read_cycles") && has("lsu_write_cycles"))
    {
      uint64_t overlap = get("mdu_lsu_overlap_cycles");
      line("MDU overlap (of LSU AXI)", std::to_string(overlap) + " cyc  " +
                                            pct(overlap, get("lsu_read_cycles") + get("lsu_write_cycles")));
    }
  }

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

// ==========================================
// JSON 输出 (schema 1)
// ==========================================
static const int PERF_SCHEMA = 1;
static const auto perf_t0 = std::chrono::steady_clock::now();

// 命令行参数 PERF_<KEY>=<value>, 由 make perf-sim 传入: JSON COMMIT DIRTY BENCH ARGS CPU_MHZ DEV_MHZ
static std::map<std::string, std::string> perf_args;
static bool has_soc_delay = false;
static uint64_t soc_delay_q16 = 0;

bool perf_parse_arg(const std::string &arg)
{
  if (arg.compare(0, 5, "PERF_") == 0)
  {
    size_t eq = arg.find('=');
    if (eq == std::string::npos)
      return false;
    perf_args[arg.substr(5, eq - 5)] = arg.substr(eq + 1);
    return true;
  }
  // 与 delayer 读取的是同一个 plusarg, 记录实际使用的访存延迟系数
  const std::string delay = "+soc_delay_q16=";
  if (arg.compare(0, delay.size(), delay) == 0)
  {
    has_soc_delay = true;
    soc_delay_q16 = strtoull(arg.c_str() + delay.size(), nullptr, 10);
    return true;
  }
  return false;
}

static std::string arg_or(const char *key, const std::string &dflt = "")
{
  auto it = perf_args.find(key);
  return it == perf_args.end() ? dflt : it->second;
}

static std::string json_str(const std::string &s)
{
  std::string out = "\"";
  for (unsigned char c : s)
  {
    switch (c)
    {
    case '"': out += "\\\""; break;
    case '\\': out += "\\\\"; break;
    case '\n': out += "\\n"; break;
    case '\t': out += "\\t"; break;
    default:
      if (c < 0x20)
      {
        char buf[8];
        snprintf(buf, sizeof(buf), "\\u%04x", c);
        out += buf;
      }
      else
        out += (char)c;
    }
  }
  return out + "\"";
}

static std::string json_num(double v, int prec)
{
  char buf[64];
  snprintf(buf, sizeof(buf), "%.*f", prec, v);
  return buf;
}

// 数字参数: 能完整解析为数字时原样输出, 否则为 null
static std::string json_num_arg(const char *key, double *out)
{
  std::string s = arg_or(key);
  char *end = nullptr;
  double v = s.empty() ? 0 : strtod(s.c_str(), &end);
  if (s.empty() || *end != '\0')
    return "null";
  *out = v;
  return s;
}

static void json_map(std::ostream &f, const char *name, const std::map<std::string, uint64_t> &m, bool last)
{
  f << "  " << json_str(name) << ": {";
  const char *sep = "\n";
  for (const auto &kv : m)
  {
    f << sep << "    " << json_str(kv.first) << ": " << kv.second;
    sep = ",\n";
  }
  f << (m.empty() ? "}" : "\n  }") << (last ? "\n" : ",\n");
}

// 计数器只在 ebreak 时由 RTL 报告, 因此超时 / 卡死等结束方式不会写出 JSON
void perf_write_json(const char *result)
{
  std::string path = arg_or("JSON");
  if (path.empty())
    return;
  if (counters.empty() || get("cycles") == 0)
  {
    fprintf(stderr, "[perf] counters were not reported or the window never opened, %s not written\n", path.c_str());
    return;
  }

  uint64_t cycles = get("cycles");
  uint64_t instrs = get("instrs");
  double cpu_mhz = 0, dev_mhz = 0;
  std::string cpu_mhz_s = json_num_arg("CPU_MHZ", &cpu_mhz);
  std::string dev_mhz_s = json_num_arg("DEV_MHZ", &dev_mhz);
  std::string dirty = arg_or("DIRTY");
  double sim_seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - perf_t0).count();

  std::ofstream f(path);
  if (!f)
  {
    fprintf(stderr, "[perf] cannot open %s\n", path.c_str());
    return;
  }
  f << "{\n";
  f << "  \"schema\": " << PERF_SCHEMA << ",\n";
  f << "  \"kind\": \"sim\",\n";
  f << "  \"meta\": {\n";
  f << "    \"commit\": " << (perf_args.count("COMMIT") ? json_str(arg_or("COMMIT")) : "null") << ",\n";
  f << "    \"dirty\": " << (dirty.empty() ? "null" : (dirty == "0" || dirty == "false") ? "false" : "true") << ",\n";
  f << "    \"bench\": " << (perf_args.count("BENCH") ? json_str(arg_or("BENCH")) : "null") << ",\n";
  f << "    \"args\": " << (perf_args.count("ARGS") ? json_str(arg_or("ARGS")) : "null") << ",\n";
  f << "    \"cpu_mhz\": " << cpu_mhz_s << ",\n";
  f << "    \"dev_mhz\": " << dev_mhz_s << ",\n";
  f << "    \"soc_delay_r\": " << (has_soc_delay ? json_num(soc_delay_q16 / 65536.0, 4) : "null") << ",\n";
  f << "    \"result\": " << (result ? json_str(result) : "null") << ",\n";
  f << "    \"sim_seconds\": " << json_num(sim_seconds, 3) << "\n";
  f << "  },\n";
  f << "  \"stable\": {\n";
  f << "    \"cycles\": " << cycles << ",\n";
  f << "    \"instrs\": " << instrs << ",\n";
  f << "    \"ipc\": " << json_num(ratio(instrs, cycles), 6) << ",\n";
  f << "    \"time_us\": " << (cpu_mhz > 0 ? json_num(cycles / cpu_mhz, 3) : "null") << "\n";
  f << "  },\n";
  json_map(f, "counters", counters, false);
  json_map(f, "params", params, true);
  f << "}\n";
  f.close();
  printf("[perf] wrote %s\n", path.c_str());
}
