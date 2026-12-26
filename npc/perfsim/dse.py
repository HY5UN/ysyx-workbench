"""Sequential Cartesian sweep of one image. Each run starts with cold state."""
import argparse
import csv
import itertools
import json
from pathlib import Path
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
BUILD = HERE.parent / "build" / "perfsim"
SIM = BUILD / "perfsim"


def read_grid(path, defaults):
    grid = json.loads(path.read_text())
    if not isinstance(grid, dict) or not grid:
        raise ValueError("expected a nonempty JSON object of parameter arrays")
    for key, values in grid.items():
        if key not in defaults:
            raise ValueError(f"unknown parameter {key}, choose from {', '.join(defaults)}")
        if not isinstance(values, list) or not values or any(type(v) is not int for v in values):
            raise ValueError(f"{key} needs a nonempty array of integers")
        grid[key] = list(dict.fromkeys(values))
    return grid


def simulate(image, params, stats):
    args = [f"{k}={v}" for k, v in params.items()]
    stats.unlink(missing_ok=True)
    run = subprocess.run([SIM, image, stats, *args], capture_output=True, text=True,
                         errors="replace")
    if run.returncode == 2:  # C++ owns parameter validation
        print("skip", *args, run.stderr.strip())
        return None
    if run.returncode or (image.name == "microbench-riscva-npc.bin" and
                          ("MicroBench PASS" not in run.stdout or "insufficient memory" in run.stdout)):
        raise RuntimeError(f"simulation failed for {params}\n{run.stdout[-800:]}{run.stderr}")
    return json.loads(stats.read_text())


def sweep(image, grid, defaults, stats):
    baseline = simulate(image, {}, stats)
    rows = []
    for point in itertools.product(*grid.values()):
        params = dict(zip(grid, point))
        full = defaults | params
        counters = baseline if full == defaults else simulate(image, params, stats)
        if counters is None:
            continue
        cycles = counters["cycles"]
        accesses = counters["dcache_accesses"]
        miss_rate = counters["dcache_misses"] / accesses if accesses else None
        rows.append({**full, **counters, "dcache_miss_rate": miss_rate,
                     "ipc": counters["instrs"] / cycles,
                     "speedup": baseline["cycles"] / cycles})
    if not rows:
        raise ValueError("no legal configurations")
    print(f"Default: {baseline['cycles']:,} cycles. Valid configurations: {len(rows)}")
    return sorted(rows, key=lambda row: row["cycles"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("image", type=Path)
    parser.add_argument("--grid", type=Path, default=HERE / "dse.json")
    parser.add_argument("--out", type=Path, default=BUILD / "dse.csv")
    args = parser.parse_args()
    if args.out.resolve() in {args.image.resolve(), args.grid.resolve()}:
        parser.error("CSV must not overwrite the image or grid")
    defaults = json.loads(subprocess.check_output([SIM, "--defaults"]))
    grid = read_grid(args.grid, defaults)
    with tempfile.TemporaryDirectory() as tmp:
        rows = sweep(args.image, grid, defaults, Path(tmp) / "stats.json")
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("w", newline="") as file:
        writer = csv.DictWriter(file, fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)
    print("  ".join(grid), "   cycles       IPC  speedup")
    for row in rows[:10]:
        print("  ".join(f"{row[k]:>{len(k)}}" for k in grid),
              f"{row['cycles']:9,d}  {row['ipc']:.6f}  {row['speedup']:.4f}x")
    print(args.out)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, RuntimeError) as error:
        raise SystemExit(f"dse: {error}")
