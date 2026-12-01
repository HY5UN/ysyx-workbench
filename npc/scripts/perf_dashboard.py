#!/usr/bin/env python3
"""把 perf-data 分支归档的性能数据汇总成一个静态 dashboard 页面.

    perf_dashboard.py -o <dir>                                  # 默认读 origin/perf-data, 按 HEAD 的 first-parent 历史排序
    perf_dashboard.py -o <dir> --data-ref <ref> --order-ref <ref>

输出 <dir>/index.html (数据内嵌, 可以直接用浏览器打开) 与 <dir>/data.json.
页面模板是同目录的 perf_dashboard.html. CI 用它部署 GitHub Pages (.github/workflows/perf-cloud.yml
的 dashboard job); 本地预览时先 git fetch origin perf-data, 再运行本脚本并打开 <dir>/index.html.

只从 git 对象读取, 不需要检出 perf-data 分支. 归档布局见 .github/scripts/report.sh:
runs/<commit>/<name>.json 与 runs/<commit>/commit.txt (第一行 commit, 第二行日期, 空行后为 commit message).
手动屏蔽 (在 GitHub 网页上增删标记文件, 见 npc/doc/perf-ci.md 4.2): runs/<commit>/excluded 屏蔽该 commit 的全部数据, runs/<commit>/<name>.excluded
只屏蔽 <name>.json; 文件内容为原因. 被屏蔽的数据不进入页面, 只列出原因.
"""
import argparse
import datetime
import json
import os
import subprocess
import sys

TEMPLATE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "perf_dashboard.html")
PLACEHOLDER = "__PERF_DATA__"
EXCLUDE_ALL = "excluded"
EXCLUDE_SUFFIX = ".excluded"


def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True).stdout


def read_blobs(oids):
    """用一个 git cat-file --batch 进程读取所有 blob, 返回 {oid: bytes}"""
    if not oids:
        return {}
    out = subprocess.run(["git", "cat-file", "--batch"], input="".join(o + "\n" for o in oids).encode(),
                         check=True, capture_output=True).stdout
    blobs, pos = {}, 0
    for _ in oids:
        eol = out.index(b"\n", pos)
        oid, _type, size = out[pos:eol].decode().split()
        size = int(size)
        blobs[oid] = out[eol + 1:eol + 1 + size]
        pos = eol + 1 + size + 1  # 内容后有一个换行
    return blobs


def parse_commit_txt(text):
    lines = text.splitlines()
    date_raw = lines[1].strip() if len(lines) > 1 else ""
    try:
        date = datetime.datetime.strptime(date_raw, "%a %b %d %H:%M:%S %Y %z").isoformat()
    except ValueError:
        date = None
    message = "\n".join(lines[3:]).strip()
    subject = message.splitlines()[0] if message else ""
    perf = [l.split(":", 1)[1].strip() for l in message.splitlines() if l.startswith("Perf:")]
    return {"date": date, "date_raw": date_raw, "subject": subject, "message": message, "perf": perf}


def load_runs(data_ref):
    try:
        listing = git("ls-tree", "-r", data_ref, "--", "runs").decode()
    except subprocess.CalledProcessError as e:
        sys.exit(f"perf_dashboard.py: 读取 {data_ref} 失败 (是否先 git fetch origin perf-data?)\n{e.stderr.decode()}")
    entries = []  # (sha, 文件名, oid)
    for line in listing.splitlines():
        meta, path = line.split("\t", 1)
        parts = path.split("/")
        if meta.split()[1] != "blob" or len(parts) != 3:
            continue
        entries.append((parts[1], parts[2], meta.split()[2]))
    blobs = read_blobs(sorted({oid for _, _, oid in entries}))

    runs, markers = {}, {}  # markers: sha -> {数据名或 "*": 原因}
    for sha, fname, oid in entries:
        run = runs.setdefault(sha, {"sha": sha, "short": sha[:8], "files": {}, "excluded": {}})
        text = blobs[oid].decode("utf-8", errors="replace")
        if fname == "commit.txt":
            run.update(parse_commit_txt(text))
        elif fname == EXCLUDE_ALL or fname.endswith(EXCLUDE_SUFFIX):
            name = "*" if fname == EXCLUDE_ALL else fname[:-len(EXCLUDE_SUFFIX)]
            markers.setdefault(sha, {})[name] = text.strip()
        elif fname.endswith(".json") and not fname.endswith(".failed.json"):
            try:
                run["files"][fname[:-5]] = json.loads(text)
            except json.JSONDecodeError as e:
                print(f"perf_dashboard.py: 跳过 runs/{sha}/{fname}: {e}", file=sys.stderr)
    # 屏蔽的数据不进入页面, 只在 excluded 中记下原因
    for sha, m in markers.items():
        run = runs[sha]
        for name in list(run["files"]):
            if "*" in m or name in m:
                run["files"].pop(name)
                run["excluded"][name] = m.get(name, m.get("*", ""))
    return [r for r in runs.values() if r["files"] or r["excluded"]]


def first_parent_order(ref):
    try:
        shas = git("rev-list", "--first-parent", "--reverse", ref).decode().split()
    except subprocess.CalledProcessError as e:
        print(f"perf_dashboard.py: 无法读取 {ref} 的历史, 只按日期排序\n{e.stderr.decode()}", file=sys.stderr)
        return {}
    return {sha: i for i, sha in enumerate(shas)}


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-o", "--out", required=True, help="输出目录")
    ap.add_argument("--data-ref", default="origin/perf-data", help="归档分支的 ref (默认 origin/perf-data)")
    ap.add_argument("--order-ref", default="HEAD", help="按此 ref 的 first-parent 历史排序 (默认 HEAD)")
    ap.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""), help="owner/repo, 用于生成 commit 链接")
    args = ap.parse_args()

    runs = load_runs(args.data_ref)
    order = first_parent_order(args.order_ref)
    for r in runs:
        r["order"] = order.get(r["sha"])  # 不在 first-parent 历史上时为 null, 排在最后
    runs.sort(key=lambda r: (r["order"] is None, r["order"] if r["order"] is not None else 0, r.get("date") or ""))

    data = {
        "generated": datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds"),
        "repo": args.repo,
        "data_ref": args.data_ref,
        "data_commit": git("rev-parse", args.data_ref).decode().strip(),
        "order_ref": args.order_ref,
        "runs": runs,
    }
    text = json.dumps(data, ensure_ascii=False, separators=(",", ":"))

    with open(TEMPLATE, encoding="utf-8") as f:
        template = f.read()
    if PLACEHOLDER not in template:
        sys.exit(f"perf_dashboard.py: {TEMPLATE} 中没有占位符 {PLACEHOLDER}")
    os.makedirs(args.out, exist_ok=True)
    with open(os.path.join(args.out, "data.json"), "w", encoding="utf-8") as f:
        f.write(text)
    # 内嵌在 <script type="application/json"> 中: "<" 只会出现在字符串里, 转义后不会提前结束标签
    with open(os.path.join(args.out, "index.html"), "w", encoding="utf-8") as f:
        f.write(template.replace(PLACEHOLDER, text.replace("<", "\\u003c")))
    unordered = sum(r["order"] is None for r in runs)
    excluded = sum(len(r["excluded"]) for r in runs)
    print(f"{len(runs)} 个 commit 的数据 -> {args.out}/index.html"
          + (f", 屏蔽了 {excluded} 份" if excluded else "")
          + (f" ({unordered} 个不在 {args.order_ref} 的 first-parent 历史上)" if unordered else ""))


if __name__ == "__main__":
    main()
