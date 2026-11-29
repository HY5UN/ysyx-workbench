#!/usr/bin/env python3
"""把一次 make perf 的 JSON 与基线对比, 输出 Markdown (格式见 npc/resource/doc/perf-interface.md).

    perf_report.py <cur.json>                          # 只列出本次结果
    perf_report.py <cur.json> --base <base.json>       # 与基线对比
    perf_report.py <cur.json> --base <b> --note <file> # 附上本次迭代的预期 (每行一条)

CI 用它生成 job summary (.github/workflows/perf.yml), 本地也可以用来比较两次结果.
只读取 stable / ppa.stable 等冻结字段和 counters / params 的键值, 不解析其他内容.
"""
import argparse
import json

# (段, 字段, 显示名, 方向): 方向 -1 越小越好, +1 越大越好, 0 无好坏
METRICS = [
    ("stable", "cycles", "周期数", -1),
    ("stable", "instrs", "指令数", 0),
    ("stable", "ipc", "IPC", +1),
    ("stable", "time_us", "执行时间 (us)", -1),
    ("ppa", "area_um2", "面积 (um²)", -1),
    ("ppa", "seq_area_um2", "时序逻辑面积 (um²)", -1),
    ("ppa", "fmax_mhz", "fmax (MHz)", +1),
    ("ppa", "wns_ns", "WNS (ns)", +1),
    ("ppa", "tns_ns", "TNS (ns)", +1),
    ("ppa", "power_mw", "功耗 (mW)", -1),
]

# 这些条件不同时, 对应的数据不可直接比较
PERF_CONDITIONS = ["bench", "args", "cpu_mhz", "dev_mhz", "soc_delay_r"]
PPA_CONDITIONS = ["syn_mhz", "pdk", "power_toggle", "syn_flatten", "yosys_version", "ieda_version"]

THRESHOLD = 0.001  # 相对变化小于 0.1% 视为不变


def load(path):
    with open(path) as f:
        return json.load(f)


def stable_of(data, section):
    return data.get("stable", {}) if section == "stable" else data.get("ppa", {}).get("stable", {})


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
    """counters / params / ppa.counters 展开为 {显示键: 值}"""
    items = {}
    for prefix, d in (("counters", data.get("counters", {})),
                      ("params", data.get("params", {})),
                      ("ppa.counters", data.get("ppa", {}).get("counters", {}))):
        for k, v in d.items():
            items[f"{prefix}.{k}"] = v
    return items


def report(cur, base, note, title):
    meta = cur.get("meta", {})
    lines = [f"### {title}", ""]
    commit = meta.get("commit")
    if base is not None:
        lines.append(f"本次 `{commit}`，基线 `{base.get('meta', {}).get('commit')}`")
    else:
        lines.append(f"本次 `{commit}`，没有可对比的基线")
    lines.append("")

    warnings = []
    if meta.get("dirty"):
        warnings.append("工作区有未提交的修改 (`meta.dirty = true`)，数据不对应任何 commit")
    fmax, cpu_mhz = stable_of(cur, "ppa").get("fmax_mhz"), meta.get("cpu_mhz")
    if fmax is not None and cpu_mhz and fmax < cpu_mhz:
        warnings.append(f"fmax {fmax} MHz 低于假定的 CPU 频率 {cpu_mhz} MHz，性能数据偏乐观")
    if base is not None:
        bmeta = base.get("meta", {})
        for group, keys in (("性能", PERF_CONDITIONS), ("PPA", PPA_CONDITIONS)):
            diff = [f"`{k}`: {fmt(bmeta.get(k))} → {fmt(meta.get(k))}" for k in keys if meta.get(k) != bmeta.get(k)]
            if diff:
                warnings.append(f"{group}条件与基线不同，{group}数据不可直接比较：" + "，".join(diff))
    for w in warnings:
        lines.append(f"> [!WARNING]\n> {w}\n")

    if note:
        lines.append("**本次迭代的预期**（commit message 中的 `Perf:` 行）")
        lines.append("")
        lines += [f"- {n}" for n in note]
        lines.append("")

    if base is not None:
        lines += ["| 指标 | 基线 | 本次 | 变化 |", "|---|---:|---:|---:|"]
    else:
        lines += ["| 指标 | 本次 |", "|---|---:|"]
    for section, key, label, direction in METRICS:
        c = stable_of(cur, section).get(key)
        if base is None:
            lines.append(f"| {label} | {fmt(c)} |")
            continue
        b = stable_of(base, section).get(key)
        text, _ = change(c, b, direction)
        lines.append(f"| {label} | {fmt(b)} | {fmt(c)} | {text} |")
    lines.append("")

    cur_items = flat_items(cur)
    if base is None:
        rows = [f"| `{k}` | {fmt(v)} |" for k, v in cur_items.items()]
        header = ["| 字段 | 本次 |", "|---|---:|"]
        summary = f"全部计数器与参数（{len(rows)} 项）"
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
        summary = f"变化的计数器与参数（{len(rows)} 项，变化小于 {THRESHOLD:.1%} 的不列出）"
    if rows:
        lines += [f"<details><summary>{summary}</summary>", ""] + header + rows + ["", "</details>", ""]
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cur")
    ap.add_argument("--base", help="基线 JSON")
    ap.add_argument("--note", help="本次迭代的预期, 每行一条")
    ap.add_argument("--title", help="标题, 默认为 <bench>-<args>")
    args = ap.parse_args()

    cur = load(args.cur)
    base = load(args.base) if args.base else None
    note = []
    if args.note:
        with open(args.note) as f:
            note = [l.strip() for l in f if l.strip()]
    meta = cur.get("meta", {})
    title = args.title or f"{meta.get('bench')}-{meta.get('args')}"
    print(report(cur, base, note, title))


if __name__ == "__main__":
    main()
