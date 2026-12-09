#!/usr/bin/env python3
"""性能指标定义文件 (npc/perf-metrics.toml) 的解析, 公式求值与检查.

    perf_metrics.py check [<def>] [--data <json> ...]   # 检查定义; 给出数据时检查公式引用的字段在数据中都存在
    perf_metrics.py excluded <def> <commit> <name>      # 该数据被定义中的 [[exclude]] 屏蔽时退出码为 0, 输出原因
    perf_metrics.py eval [<def>] --sim <json> [--ppa <json>]   # 按定义计算各指标

定义文件的格式见 npc/doc/perf-ci.md 3.2. 公式在这里解析成 AST:
    ["n", 数字] | ["v", "sim"|"ppa", "stable"|"counters"|"meta"|"params", 键] |
    ["+"|"-"|"*"|"/", a, b] | ["neg", a] | ["min"|"max", a, ...]
perf_dashboard.py 把 AST 嵌入页面, 页面中的求值与 evaluate() 语义相同:
字段缺失或不是数字、除数为 0 时结果为 null; min / max 忽略 null 参数, 全部为 null 时为 null.
"""
import argparse
import json
import math
import os
import re
import sys
import tomllib

DEFAULT_PATH = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "perf-metrics.toml")
REPO_PATH = "npc/perf-metrics.toml"  # 在主仓库中的路径, perf_dashboard.py 据此读取各 commit 的定义
FORMAT = 1
SOURCES = ("sim", "ppa")
SECTIONS = ("stable", "counters", "meta", "params")
FUNCS = ("min", "max")
ID_RE = re.compile(r"[a-z][a-z0-9_]*\Z")
COMMIT_RE = re.compile(r"[0-9a-f]{7,40}\Z")
METRIC_KEYS = {"id": str, "name": str, "category": str, "expr": str, "unit": str, "dir": int, "plot": bool,
               "log": bool, "summary": bool, "chart": str, "ref": str, "ref_name": str, "note": str}
EXCLUDE_KEYS = {"commit": str, "data": str, "reason": str}


class DefError(Exception):
    pass


# ---------- 公式 ----------
TOKEN_RE = re.compile(r"\s*(?:(\d+(?:\.\d*)?(?:[eE][+-]?\d+)?|\.\d+(?:[eE][+-]?\d+)?)|([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)|(.))")


def tokenize(text):
    tokens, pos = [], 0
    text = text.rstrip()
    while pos < len(text):
        m = TOKEN_RE.match(text, pos)
        num, name, op = m.groups()
        if num is not None:
            tokens.append(("num", float(num)))
        elif name is not None:
            tokens.append(("name", name))
        elif op in "+-*/(),":
            tokens.append(("op", op))
        else:
            raise DefError(f"无法识别的字符 {op!r}")
        pos = m.end()
    return tokens


def parse_expr(text):
    tokens, pos = tokenize(text), 0

    def peek():
        return tokens[pos] if pos < len(tokens) else (None, None)

    def take(kind=None, value=None):
        nonlocal pos
        tok = peek()
        if tok[0] is None or (kind and tok[0] != kind) or (value and tok[1] != value):
            want = value or kind or "表达式"
            raise DefError(f"期望 {want!r}, 实际为 {tok[1] if tok[0] else '结尾'!r}")
        pos += 1
        return tok

    def additive():
        node = term()
        while peek() in (("op", "+"), ("op", "-")):
            node = [take()[1], node, term()]
        return node

    def term():
        node = unary()
        while peek() in (("op", "*"), ("op", "/")):
            node = [take()[1], node, unary()]
        return node

    def unary():
        if peek() == ("op", "-"):
            take()
            return ["neg", unary()]
        return primary()

    def primary():
        kind, value = peek()
        if kind == "num":
            take()
            return ["n", value]
        if kind == "op" and value == "(":
            take()
            node = additive()
            take("op", ")")
            return node
        if kind == "name":
            take()
            if value in FUNCS:
                take("op", "(")
                args = [additive()]
                while peek() == ("op", ","):
                    take()
                    args.append(additive())
                take("op", ")")
                return [value, *args]
            parts = value.split(".")
            if len(parts) != 3 or parts[0] not in SOURCES or parts[1] not in SECTIONS:
                raise DefError(f"变量 {value!r} 应写成 <sim|ppa>.<{'|'.join(SECTIONS)}>.<键>")
            return ["v", *parts]
        raise DefError(f"期望数字、变量、函数或括号, 实际为 {value if kind else '结尾'!r}")

    node = additive()
    if pos != len(tokens):
        raise DefError(f"多余的 {tokens[pos][1]!r}")
    return node


def ast_vars(node):
    if node[0] == "v":
        yield tuple(node[1:])
    elif node[0] != "n":
        for child in node[1:]:
            yield from ast_vars(child)


def is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def evaluate(node, data):
    """data: {"sim": sim JSON 或 None, "ppa": ppa JSON 或 None}"""
    op = node[0]
    if op == "n":
        return node[1]
    if op == "v":
        v = ((data.get(node[1]) or {}).get(node[2]) or {}).get(node[3])
        return v if is_num(v) else None
    if op == "neg":
        v = evaluate(node[1], data)
        return None if v is None else -v
    if op in FUNCS:
        vals = [v for v in (evaluate(c, data) for c in node[1:]) if v is not None]
        return (min if op == "min" else max)(vals) if vals else None
    a, b = evaluate(node[1], data), evaluate(node[2], data)
    if a is None or b is None:
        return None
    if op == "+":
        return a + b
    if op == "-":
        return a - b
    if op == "*":
        return a * b
    return a / b if b != 0 else None


# ---------- 定义文件 ----------
def check_keys(table, allowed, where):
    for k, v in table.items():
        if k not in allowed:
            raise DefError(f"{where}: 未知的键 {k!r}")
        if not isinstance(v, allowed[k]) or (allowed[k] is int and isinstance(v, bool)):
            raise DefError(f"{where}: {k} 应为 {allowed[k].__name__}")


def parse_def(text, strict=True):
    """解析定义文件. 返回 {"metrics": [...], "exclude": [...]}, 每个指标带 ast (公式) 与 ref_ast.
    strict=False 用于历史 commit 的定义: 只要求能求值, 忽略未知的键与展示属性的错误."""
    try:
        doc = tomllib.loads(text)
    except tomllib.TOMLDecodeError as e:
        raise DefError(f"TOML 语法错误: {e}")
    if doc.get("format") != FORMAT:
        raise DefError(f"format 应为 {FORMAT}, 实际为 {doc.get('format')!r}")
    if strict:
        for k in doc:
            if k not in ("format", "metric", "exclude"):
                raise DefError(f"未知的顶层键 {k!r}")
    metrics, seen = [], {}
    for i, m in enumerate(doc.get("metric", [])):
        where = f"metric[{i}]" + (f" ({m.get('id')})" if isinstance(m.get("id"), str) else "")
        if strict:
            check_keys(m, METRIC_KEYS, where)
            for k in ("id", "name", "category", "expr"):
                if k not in m:
                    raise DefError(f"{where}: 缺少 {k}")
            if m.get("dir", 0) not in (-1, 0, 1):
                raise DefError(f"{where}: dir 应为 -1、0 或 1")
        mid = m.get("id")
        if not isinstance(mid, str) or not ID_RE.match(mid) or mid == "custom":
            raise DefError(f"{where}: id 应由小写字母、数字和下划线组成, 以字母开头, 且不能为 custom (页面保留)")
        if mid in seen:
            raise DefError(f"{where}: id 与 metric[{seen[mid]}] 重复")
        seen[mid] = i
        if not isinstance(m.get("expr"), str):
            raise DefError(f"{where}: 缺少 expr")
        try:
            ast = parse_expr(m["expr"])
            ref_ast = parse_expr(m["ref"]) if strict and "ref" in m else None
        except DefError as e:
            raise DefError(f"{where}: {e}")
        defaults = {"dir": 0, "plot": True, "log": False, "summary": False} if strict else {}
        metrics.append({**defaults, **m, "ast": ast, "ref_ast": ref_ast,
                        "src": sorted({v[0] for v in ast_vars(ast)})})
    if strict:
        by_id = {m["id"]: m for m in metrics}
        for m in metrics:
            if "chart" in m:
                host = by_id.get(m["chart"])
                if host is None or host is m or "chart" in host:
                    raise DefError(f"metric {m['id']}: chart 应为另一个自身没有 chart 的指标的 id")
    exclude = []
    for i, x in enumerate(doc.get("exclude", []) if strict else []):
        where = f"exclude[{i}]"
        check_keys(x, EXCLUDE_KEYS, where)
        if not COMMIT_RE.match(x.get("commit", "")):
            raise DefError(f"{where}: commit 应为至少 7 位的小写十六进制哈希")
        exclude.append({"commit": x["commit"], "data": x.get("data"), "reason": x.get("reason", "")})
    return {"metrics": metrics, "exclude": exclude}


def load_def(path=DEFAULT_PATH):
    with open(path, encoding="utf-8") as f:
        try:
            return parse_def(f.read())
        except DefError as e:
            raise DefError(f"{path}: {e}")


def exclusion(defs, sha, name):
    """返回屏蔽原因 (可能为空字符串), 没有被屏蔽时返回 None"""
    for x in defs["exclude"]:
        if sha.startswith(x["commit"]) and x["data"] in (None, name):
            return x["reason"]
    return None


def missing_fields(defs, data):
    """数据 (一份 sim 或 ppa JSON) 中缺少的、本定义公式引用的字段: {字段路径: [指标 id]}"""
    kind = data.get("kind")
    out = {}
    for m in defs["metrics"]:
        for src, sec, key in ast_vars(m["ast"]):
            ids = out.setdefault(f"{src}.{sec}.{key}", []) if src == kind and key not in (data.get(sec) or {}) else None
            if ids is not None and m["id"] not in ids:
                ids.append(m["id"])
    return {k: v for k, v in out.items() if v}


# ---------- 命令行 ----------
def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("check", help="检查定义文件, 以及公式引用的字段在数据中是否存在")
    c.add_argument("def_path", nargs="?", default=DEFAULT_PATH)
    c.add_argument("--data", action="append", default=[], help="sim 或 ppa JSON, 可重复")
    c.add_argument("--github", action="store_true", help="缺少字段时输出 GitHub Actions 的 ::warning::")
    x = sub.add_parser("excluded", help="数据被屏蔽时退出码为 0 并输出原因")
    x.add_argument("def_path")
    x.add_argument("commit")
    x.add_argument("name")
    e = sub.add_parser("eval", help="按定义计算各指标")
    e.add_argument("def_path", nargs="?", default=DEFAULT_PATH)
    e.add_argument("--sim")
    e.add_argument("--ppa")
    args = ap.parse_args()

    try:
        defs = load_def(args.def_path)
    except (DefError, OSError) as err:
        sys.exit(f"perf_metrics.py: {err}")

    if args.cmd == "excluded":
        reason = exclusion(defs, args.commit, args.name)
        if reason is None:
            sys.exit(1)
        print(reason)
        return
    if args.cmd == "eval":
        data = {k: json.load(open(p)) if p else None for k, p in (("sim", args.sim), ("ppa", args.ppa))}
        for m in defs["metrics"]:
            print(f"{m['id']:<20} {evaluate(m['ast'], data)!s:<24} {m['name']}" + (f" ({m['unit']})" if m.get("unit") else ""))
        return
    status = 0
    for path in args.data:
        with open(path) as f:
            data = json.load(f)
        for field, ids in missing_fields(defs, data).items():
            msg = f"{os.path.basename(path)} 中没有 {field}, 指标 {', '.join(ids)} 无法计算"
            print(f"::warning::{msg}" if args.github else f"perf_metrics.py: {msg}", file=sys.stderr)
            status = 1
    if status == 0:
        print(f"{args.def_path}: {len(defs['metrics'])} 个指标, {len(defs['exclude'])} 条屏蔽"
              + (f", {len(args.data)} 份数据的字段齐全" if args.data else ""))
    sys.exit(status)


if __name__ == "__main__":
    main()
