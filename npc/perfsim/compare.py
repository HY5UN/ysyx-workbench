"""Run one bare-metal image through both engines and compare the RTL Perf window."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

npc = Path(__file__).resolve().parents[1]
build = npc / "build"
image = Path(sys.argv[1]).resolve()
name = image.stem.removesuffix("-riscva-npc")
out = build / "perfsim" / name
out.mkdir(parents=True, exist_ok=True)
# DiffTest resolves ../nemu from cwd. Keep the FST in the run directory.
ref = out.parent / "nemu"
if not ref.exists():
    ref.symlink_to(npc.parent / "nemu", target_is_directory=True)

def run(engine, args):
    stats = out / f"{engine}.json"
    stats.unlink(missing_ok=True)
    log = out / f"{engine}.log"
    with log.open("w") as stream:
        result = subprocess.run(args, cwd=out, stdout=stream, stderr=subprocess.STDOUT)
    text = log.read_text(errors="replace")
    if (result.returncode or not stats.exists() or "mismatch:" in text or
            (name == "microbench" and ("MicroBench PASS" not in text or
                                      "input *test*" not in text or
                                      "insufficient memory" in text))):
        raise SystemExit(f"{engine} failed, see {log}\n{text[-1500:]}")
    return json.loads(stats.read_text())


print(f"{name}   SHA256 {hashlib.sha256(image.read_bytes()).hexdigest()}", flush=True)
model = run("model", [build / "perfsim/perfsim", image, "model.json"])
report = run("rtl", [build / "sim_npc/ysyxSoCFull", f"IMG={image}", f"BUILD={out}",
                     "PERF_JSON=rtl.json", f"PERF_BENCH={name}", "PERF_ARGS=test"])
if report["meta"]["result"] != "good_trap":
    raise SystemExit("RTL did not reach a good trap")
defaults = json.loads(subprocess.check_output([build / "perfsim/perfsim", "--defaults"]))
if any(report["params"].get(k) != v for k, v in defaults.items()):
    raise SystemExit(f"Model and RTL configurations differ: {defaults} vs {report['params']}")
rtl = report["counters"]
print(f"{'Counter':25} {'Model':>12} {'RTL':>12} {'Delta':>10} {'Rel. error':>12}")
for key, val in model.items():
    delta = val - rtl[key]
    err = f"{abs(delta) / rtl[key]:.6%}" if rtl[key] else ("n/a" if delta else "0%")
    print(f"{key:25} {val:12d} {rtl[key]:12d} {delta:+10d} {err:>12}")
print(f"{'IPC':25} {model['instrs']/model['cycles']:12.8f} {rtl['instrs']/rtl['cycles']:12.8f}")
print(f"Logs and counters in {out}")
if any(val != rtl[k] for k, val in model.items()):
    raise SystemExit("Performance counters differ from RTL")
