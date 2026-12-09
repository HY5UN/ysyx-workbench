#!/usr/bin/env python3
"""把一份性能或 PPA 数据与基线对比, 输出 Markdown.

    perf_report.py <cur.json>                      # 只列出本次结果
    perf_report.py <cur.json> --base <base.json>   # 与基线对比 (两者 kind 必须相同)
    perf_report.py <sim.json> --ppa <ppa.json>     # 额外检查 PPA 的约束频率与假定的 CPU 频率一致
    perf_report.py <cur.json> --metrics <def> [--base <base.json> --base-metrics <def>]
                                                   # 按指标定义 (npc/perf-metrics.toml) 计算并对比关键指标;
                                                   # 本次与基线各用自己 commit 的定义

kind 为 "sim" (make perf-sim) 或 "ppa" (make perf-ppa), 每次报告一个文件.
CI 用它生成 job summary (.github/workflows/perf.yml), 本地也可以用来比较两次结果.
关键指标只列出公式只用到本 kind 数据、且 plot 或 summary 的指标; 跨 sim 与 ppa 的指标见趋势页面.
"""
import argparse
import json
import sys

import perf_metrics

# kind -> [(字段, 显示名, 方向)]: 方向 -1 越小越好, +1 越大越好, 0 无好坏
METRICS = {
    "sim": [
        ("cycles", "周期数", -1),
        ("instrs", "指令数", 0),
        ("ipc", "IPC", +1),
        ("time_us", "执行时间 (us)", -1),
    ],
    "ppa": [
        ("area_um2", "面积 (um²)", -1),
        ("seq_area_um2", "时序逻辑面积 (um²)", -1),
        ("fmax_mhz", "fmax (MHz)", +1),
        ("wns_ns", "WNS (ns)", +1),
        ("tns_ns", "TNS (ns)", +1),
        ("power_mw", "功耗 (mW)", -1),
    ],
}

# 这些条件不同时, 数据不可直接比较
CONDITIONS = {
    "sim": ["bench", "args", "cpu_mhz", "dev_mhz", "soc_delay_r"],
    "ppa": ["syn_mhz", "pdk", "power_toggle", "syn_flatten", "yosys_version", "ieda_version"],
}

# 展开列出变化的段
DETAIL_SECTIONS = {"sim": ["counters", "params"], "ppa": ["counters"]}

THRESHOLD = 0.001  # 相对变化小于 0.1% 视为不变


def load(path):
    with open(path) as f:
        data = json.load(f)
    if data.get("kind") not in METRICS:
        sys.exit(f"perf_report.py: {path}: kind 应为 sim 或 ppa, 实际为 {data.get('kind')!r} (旧格式的数据?)")
    return data


def fmt(v):
    if v is None:
        return "—"
    if isinstance(v, bool):
        return str(v).lower()
    if isinstance(v, int):
        return f"{v:,}"
    if isinstance(v, float):
        return f"{v:,.6g}" if abs(v) < 1e6 else f"{v:,.0f}"
    return f"`{v}`"


def change(cur, base, direction):
    """返回 (变化文字, 是否显著)"""
    if not isinstance(cur, (int, float)) or not isinstance(base, (int, float)) or isinstance(cur, bool):
        return ("" if cur == base else "改变"), cur != base
    if cur == base:
        return "0", False
    if base == 0:
        return f"{cur - base:+.6g}", True
    rel = (cur - base) / abs(base)
    text = f"{rel * 100:+.2f}%"
    significant = abs(rel) >= THRESHOLD
    if significant and direction:
        text += " 🟢" if rel * direction > 0 else " 🔴"
    return text, significant


def flat_items(data):
    """counters / params 展开为 {显示键: 值}"""
    return {f"{sec}.{k}": v for sec in DETAIL_SECTIONS[data["kind"]] for k, v in data.get(sec, {}).items()}


def default_title(data):
    meta = data.get("meta", {})
    if data["kind"] == "sim":
        return f"{meta.get('bench')}-{meta.get('args')}"
    return "PPA" + ("（保留层次）" if meta.get("syn_flatten") is False else "")


def warnings_of(cur, base, ppa):
    kind, meta = cur["kind"], cur.get("meta", {})
    warnings = []
    if meta.get("dirty"):
        warnings.append("工作区有未提交的修改 (`meta.dirty = true`)，数据不对应任何 commit")
    if kind == "ppa":
        fmax, syn_mhz = cur.get("stable", {}).get("fmax_mhz"), meta.get("syn_mhz")
        if fmax is not None and syn_mhz and fmax < syn_mhz:
            warnings.append(f"fmax {fmax} MHz 低于约束频率（即假定的 CPU 频率）{syn_mhz} MHz，性能数据偏乐观")
    if ppa is not None:
        cpu_mhz, syn_mhz = meta.get("cpu_mhz"), ppa.get("meta", {}).get("syn_mhz")
        if cpu_mhz != syn_mhz:
            warnings.append(f"假定的 CPU 频率 {fmt(cpu_mhz)} MHz 与 PPA 的约束频率 {fmt(syn_mhz)} MHz 不同")
        if meta.get("commit") != ppa.get("meta", {}).get("commit"):
            warnings.append(f"与 PPA 数据的 commit 不同：{fmt(meta.get('commit'))} / {fmt(ppa.get('meta', {}).get('commit'))}")
    if base is not None:
        bmeta = base.get("meta", {})
        diff = [f"`{k}`: {fmt(bmeta.get(k))} → {fmt(meta.get(k))}"
                for k in CONDITIONS[kind] if meta.get(k) != bmeta.get(k)]
        if diff:
            warnings.append("运行或综合条件与基线不同，数据不可直接比较：" + "，".join(diff))
    return warnings


def metric_rows(cur, base, defs, base_defs):
    """关键指标表的行; base_defs 为 None 时基线的指标为空"""
    kind = cur["kind"]
    base_ast = {m["id"]: m["ast"] for m in base_defs["metrics"]} if base_defs else {}
    rows = []
    for m in defs["metrics"]:
        if m["src"] != [kind] or not (m["plot"] or m["summary"]):
            continue
        label = m["name"] + (f" ({m['unit']})" if m.get("unit") else "")
        c = perf_metrics.evaluate(m["ast"], {kind: cur})
        if base is None:
            rows.append(f"| {label} | {fmt(c)} |")
            continue
        bast = base_ast.get(m["id"])
        b = perf_metrics.evaluate(bast, {kind: base}) if bast else None
        text, _ = change(c, b, m["dir"])
        if bast and bast != m["ast"]:
            text += " (公式改变)"
        rows.append(f"| {label} | {fmt(b)} | {fmt(c)} | {text} |")
    return rows


def report(cur, base, ppa, title, defs=None, base_defs=None):
    kind = cur["kind"]
    lines = [f"### {title}", ""]
    commit = cur.get("meta", {}).get("commit")
    if base is not None:
        lines.append(f"本次 `{commit}`，基线 `{base.get('meta', {}).get('commit')}`")
    else:
        lines.append(f"本次 `{commit}`，没有可对比的基线")
    lines.append("")

    for w in warnings_of(cur, base, ppa):
        lines.append(f"> [!WARNING]\n> {w}\n")

    if base is not None:
        lines += ["| 指标 | 基线 | 本次 | 变化 |", "|---|---:|---:|---:|"]
    else:
        lines += ["| 指标 | 本次 |", "|---|---:|"]
    for key, label, direction in METRICS[kind]:
        c = cur.get("stable", {}).get(key)
        if base is None:
            lines.append(f"| {label} | {fmt(c)} |")
            continue
        b = base.get("stable", {}).get(key)
        text, _ = change(c, b, direction)
        lines.append(f"| {label} | {fmt(b)} | {fmt(c)} | {text} |")
    lines.append("")

    if defs is not None:
        rows = metric_rows(cur, base, defs, base_defs)
        if rows:
            header = ["| 关键指标 | 基线 | 本次 | 变化 |", "|---|---:|---:|---:|"] if base is not None else ["| 关键指标 | 本次 |", "|---|---:|"]
            lines += [f"<details><summary>关键指标（{len(rows)} 项，按 perf-metrics.toml）</summary>", ""] + header + rows + ["", "</details>", ""]

    what = "计数器与参数" if kind == "sim" else "其余 PPA 数据"
    cur_items = flat_items(cur)
    if base is None:
        rows = [f"| `{k}` | {fmt(v)} |" for k, v in cur_items.items()]
        header = ["| 字段 | 本次 |", "|---|---:|"]
        summary = f"全部{what}（{len(rows)} 项）"
    else:
        base_items = flat_items(base)
        rows = []
        for k in list(cur_items) + [k for k in base_items if k not in cur_items]:
            c, b = cur_items.get(k), base_items.get(k)
            if k not in base_items:
                text, significant = "新增", True
            elif k not in cur_items:
                text, significant = "删除", True
            else:
                text, significant = change(c, b, 0)
            if significant:
                rows.append(f"| `{k}` | {fmt(b)} | {fmt(c)} | {text} |")
        header = ["| 字段 | 基线 | 本次 | 变化 |", "|---|---:|---:|---:|"]
        summary = f"变化的{what}（{len(rows)} 项，变化小于 {THRESHOLD:.1%} 的不列出）"
    if rows:
        lines += [f"<details><summary>{summary}</summary>", ""] + header + rows + ["", "</details>", ""]
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cur")
    ap.add_argument("--base", help="基线 JSON, kind 与本次相同")
    ap.add_argument("--ppa", help="同一 commit 的 PPA JSON, 仅用于检查 sim 数据的频率假设")
    ap.add_argument("--title", help="标题, 默认 sim 为 <bench>-<args>, ppa 为 PPA")
    ap.add_argument("--metrics", help="本次 commit 的指标定义, 给出时额外列出关键指标")
    ap.add_argument("--base-metrics", help="基线 commit 的指标定义")
    args = ap.parse_args()
    try:
        defs = perf_metrics.load_def(args.metrics) if args.metrics else None
        base_defs = perf_metrics.load_def(args.base_metrics) if args.base_metrics and args.base else None
    except (perf_metrics.DefError, OSError) as e:
        sys.exit(f"perf_report.py: {e}")

    cur = load(args.cur)
    base = load(args.base) if args.base else None
    if base is not None and base["kind"] != cur["kind"]:
        sys.exit(f"perf_report.py: kind 不同: {cur['kind']} / {base['kind']}")
    ppa = load(args.ppa) if args.ppa and cur["kind"] == "sim" else None
    if ppa is not None and ppa["kind"] != "ppa":
        sys.exit(f"perf_report.py: {args.ppa}: kind 应为 ppa")
    print(report(cur, base, ppa, args.title or default_title(cur), defs, base_defs))


if __name__ == "__main__":
    main()
