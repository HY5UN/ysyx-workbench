"""Small end-to-end regression using the same image as make check."""
import csv
import json
from pathlib import Path
import subprocess
import sys
import tempfile

image = Path("../resources/tests/build/dcache-riscva-npc.bin")
baseline = json.loads(Path("../build/perfsim/dcache/rtl.json").read_text())["counters"]

with tempfile.TemporaryDirectory() as tmp:
    grid = Path(tmp) / "grid.json"
    out = Path(tmp) / "results.csv"
    cmd = [sys.executable, "dse.py", image, "--grid", grid, "--out", out]
    # One duplicate value and one invalid combination (4 ways of 32 B in 64 B).
    grid.write_text(json.dumps({"dcache_bytes": [64, 128, 128], "dcache_block_bytes": [16, 32],
                                "dcache_ways": [1, 2, 4]}))
    subprocess.run(cmd, check=True)
    with out.open() as file:
        rows = list(csv.DictReader(file))
    assert len(rows) == 11
    cycles = [int(r["cycles"]) for r in rows]
    assert cycles == sorted(cycles) and len(set(cycles)) > 1
    for row, count in zip(rows, cycles):
        assert float(row["speedup"]) == baseline["cycles"] / count
    original = next(r for r in rows if float(r["speedup"]) == 1 and
                    (r["dcache_bytes"], r["dcache_block_bytes"], r["dcache_ways"]) == ("128", "16", "2"))
    assert all(int(original[k]) == baseline[k] for k in ("instrs", "dcache_misses", "dcache_writebacks"))
    grid.write_text('{"dcache_ways": [3]}')
    assert subprocess.run(cmd, capture_output=True).returncode != 0
