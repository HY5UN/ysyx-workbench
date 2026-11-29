#!/usr/bin/env python3
"""从 yosys-sta 的结果目录提取 PPA 数据 (格式见 npc/resource/doc/perf-interface.md).

    ppa.py <result_dir>                                  # 打印 PPA JSON
    ppa.py <result_dir> -o <json> --commit C --dirty D   # make perf-ppa 的用法

result_dir 形如 tools/yosys-sta/result/<DESIGN>-<MHz>MHz[-hier].
yosys-sta 报告格式变化时只需修改本脚本. stable 的任何字段解析失败都报错退出,
不写出不完整的数据.
"""
import argparse
import json
import os
import re
import sys

CLOCK = "core_clock"  # scripts/default.sdc 中 create_clock -name


class ParseError(Exception):
    pass


def read(path):
    try:
        with open(path) as f:
            return f.read()
    except OSError as e:
        raise ParseError(f"cannot read {path}: {e}")


def search(pattern, text, what, flags=0):
    m = re.search(pattern, text, flags)
    if not m:
        raise ParseError(f"cannot find {what}")
    return m


def module_key(module, design):
    """ysyx_26010036_ICache -> icache, ysyx_26010036 -> top"""
    if module == design:
        return "top"
    if module.startswith(design + "_"):
        module = module[len(design) + 1:]
    return re.sub(r"[^a-z0-9_]", "_", module.lower())


def parse_stat(text, design):
    """synth_stat.txt: 面积 / 单元数; 未展平时还有各模块面积"""
    hier = "=== design hierarchy ===" in text
    seq_line = r"\s*\n\s*of which used for sequential elements: ([0-9.]+)"
    if hier:
        m = search(r"Chip area for top module '\\" + re.escape(design) + r"': ([0-9.]+)" + seq_line,
                   text, "top module area")
    else:
        m = search(r"Chip area for module '\\" + re.escape(design) + r"': ([0-9.]+)" + seq_line,
                   text, "module area")
    stable = {"area_um2": float(m.group(1)), "seq_area_um2": float(m.group(2))}

    cells = re.findall(r"^\s*(\d+)\s+\S+\s+cells\s*$", text, re.M)
    if not cells:
        raise ParseError("cannot find cell count")
    counters = {"cells": int(cells[-1])}  # 未展平时最后一个是层次汇总中的总数

    if hier:
        # 各模块自身面积 (不含子模块); 层次汇总表精度不足, 不使用
        for name, area, seq in re.findall(
                r"Chip area for module '\\(\S+)': ([0-9.]+)" + seq_line, text):
            key = module_key(name, design)
            counters[f"area_{key}_um2"] = float(area)
            counters[f"seq_area_{key}_um2"] = float(seq)
    return hier, stable, counters


def table_rows(text, header_first_col):
    """解析 iSTA 报告中以 header_first_col 开头的第一张表"""
    rows, in_table, header = [], False, None
    for line in text.splitlines():
        if not line.startswith("|"):
            if in_table and not line.startswith("+"):
                break
            continue
        cols = [c.strip() for c in line.strip().strip("|").split("|")]
        if not in_table:
            if cols[0] == header_first_col:
                in_table, header = True, cols
            continue
        if cols[0] == header_first_col:  # 下一张同名表
            break
        rows.append(dict(zip(header, cols)))
    if not rows:
        raise ParseError(f"cannot find table '{header_first_col}'")
    return rows


def parse_timing(text):
    """<design>.rpt: 建立 / 保持时间余量, fmax, TNS"""
    rows = [r for r in table_rows(text, "Endpoint") if r.get("Clock Group") == CLOCK]
    setup = [r for r in rows if r.get("Delay Type") == "max"]
    hold = [r for r in rows if r.get("Delay Type") == "min"]
    if not setup:
        raise ParseError(f"no {CLOCK} max paths")
    worst = min(setup, key=lambda r: float(r["Slack"]))
    freqs = [float(r["Freq(MHz)"]) for r in setup if r["Freq(MHz)"] != "NA"]
    if not freqs:
        raise ParseError("no Freq(MHz) for setup paths")

    tns = {r["Delay Type"]: float(r["TNS"]) for r in table_rows(text, "Clock") if r["Clock"] == CLOCK}
    if "max" not in tns:
        raise ParseError(f"no {CLOCK} max TNS")

    stable = {"fmax_mhz": min(freqs), "wns_ns": float(worst["Slack"]), "tns_ns": tns["max"]}
    counters = {"critical_endpoint": worst["Endpoint"]}
    if hold:
        counters["whs_ns"] = min(float(r["Slack"]) for r in hold)
    return stable, counters


def parse_power(text):
    """<design>.pwr: 功耗 (W -> mW)"""
    def mw(label):
        w = float(search(re.escape(label) + r"\s*==\s*([0-9.eE+-]+)", text, label).group(1))
        return round(w * 1e3, 6)  # 报告只有 4 位有效数字, 去掉换算引入的浮点误差
    stable = {"power_mw": mw("Total Power")}
    counters = {
        "power_internal_mw": mw("Cell Internal Power"),
        "power_switch_mw": mw("Net Switch Power"),
        "power_leakage_mw": mw("Cell Leakage Power"),
    }
    return stable, counters


def parse_conditions(result_dir, sta_root):
    """综合条件: 从目录名和 yosys-sta 的配置中读取, 不依赖调用方传参"""
    base = os.path.basename(os.path.normpath(result_dir))
    m = search(r"^(.+)-([0-9.]+)MHz(-hier)?$", base, f"<design>-<MHz>MHz in '{base}'")
    design, syn_mhz = m.group(1), float(m.group(2))
    if syn_mhz.is_integer():
        syn_mhz = int(syn_mhz)
    pdk = search(r"^PDK\s*=\s*(\S+)", read(os.path.join(sta_root, "Makefile")), "PDK", re.M).group(1)
    toggle = search(r"report_power\s+-toggle\s+([0-9.]+)",
                    read(os.path.join(sta_root, "scripts", "sta.tcl")), "power toggle").group(1)
    return design, {"syn_mhz": syn_mhz, "pdk": pdk, "power_toggle": float(toggle)}


def parse_versions(result_dir):
    """生成本次报告的工具版本; 工具版本不同时 PPA 数据不可比较. 找不到时为 None"""
    def grep(name, pattern):
        try:
            with open(os.path.join(result_dir, name), errors="replace") as f:
                for line in f:
                    m = re.search(pattern, line)
                    if m:
                        return m.group(1)
        except OSError:
            pass
        print(f"ppa.py: warning: cannot find version in {name}", file=sys.stderr)
        return None
    return {
        "yosys_version": grep("yosys.log", r"^\s*Yosys (\S+)"),
        "ieda_version": grep("ieda_version.txt", r"Git version: (\S+)"),  # yosys-sta 的 sta 规则写出
    }


def extract(result_dir):
    result_dir = os.path.abspath(result_dir)
    sta_root = os.path.dirname(os.path.dirname(result_dir))  # .../yosys-sta/result/<dir>
    design, meta = parse_conditions(result_dir, sta_root)

    hier, stable, counters = parse_stat(read(os.path.join(result_dir, "synth_stat.txt")), design)
    meta["syn_flatten"] = not hier
    meta.update(parse_versions(result_dir))
    for parse, name in ((parse_timing, f"{design}.rpt"), (parse_power, f"{design}.pwr")):
        s, c = parse(read(os.path.join(result_dir, name)))
        stable.update(s)
        counters.update(c)

    order = ["area_um2", "seq_area_um2", "fmax_mhz", "wns_ns", "tns_ns", "power_mw"]
    return meta, {"stable": {k: stable[k] for k in order}, "counters": counters}


SCHEMA = 1  # 与仿真器写出的 JSON 共用版本号


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("result_dir")
    ap.add_argument("-o", "--output", metavar="JSON", help="写入该文件 (默认打印到标准输出)")
    ap.add_argument("--commit", help="meta.commit, 默认为 null")
    ap.add_argument("--dirty", choices=["true", "false"], help="meta.dirty, 默认为 null")
    args = ap.parse_args()

    try:
        cond, ppa = extract(args.result_dir)
    except ParseError as e:
        sys.exit(f"ppa.py: {args.result_dir}: {e}")

    meta = {"commit": args.commit, "dirty": None if args.dirty is None else args.dirty == "true"}
    meta.update(cond)
    data = {"schema": SCHEMA, "kind": "ppa", "meta": meta, **ppa}

    if args.output:
        tmp = args.output + ".tmp"
        with open(tmp, "w") as f:
            json.dump(data, f, indent=2)
            f.write("\n")
        os.replace(tmp, args.output)
    else:
        json.dump(data, sys.stdout, indent=2)
        print()

    # 约束频率即假定的 CPU 频率 (make perf-ppa 使用 PERF_CPU_MHZ)
    fmax = ppa["stable"]["fmax_mhz"]
    if fmax < meta["syn_mhz"]:
        print(f"ppa.py: warning: fmax {fmax} MHz < syn_mhz {meta['syn_mhz']} MHz, "
              "performance data assuming this frequency is optimistic", file=sys.stderr)


if __name__ == "__main__":
    main()
