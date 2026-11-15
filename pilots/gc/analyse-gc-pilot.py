"""Summarise the GC pilot (build/pilot-gc): per JVM configuration, how much of the wall time the
search got, the non-search CPU per search-CPU second (GC, JIT, other threads), G1 events from the
GC log, and the search speed (MCTS iterations per search-CPU second) paired ply by ply against the
current matrix setting (g1-768), with a bootstrap 95% CI of the geometric-mean ratio.

Usage: python -I pilots/gc/analyse-gc-pilot.py [build/pilot-gc]
"""
import csv
import math
import random
import re
import sys
from collections import defaultdict
from pathlib import Path

work = Path(sys.argv[1] if len(sys.argv) > 1 else "build/pilot-gc")
rows = defaultdict(dict)  # label -> ply -> row
for r in csv.DictReader(open(work / "gc-pilot.csv", encoding="utf-8")):
    rows[r["label"]][int(r["ply"])] = r

def gc_events(label):
    path = work / f"gc-{label}.log"
    if not path.exists():
        return {}
    text = path.read_text(encoding="utf-8", errors="replace")
    return {
        "conc_cycles": len(re.findall(r"Concurrent Mark Cycle [\d.]+ms", text)),
        "full": len(re.findall(r"Pause Full", text)),
        "to_space_exhausted": len(re.findall(r"To-space exhausted|Evacuation Failure", text)),
        "pause_s": sum(float(x) for x in re.findall(r"Pause [^\n]*? ([\d.]+)ms\n", text)) / 1000,
    }

def speed(r):
    cpu = float(r["search_cpu_ms"])
    return int(r["iterations"]) / (cpu / 1000) if cpu > 0 else float("nan")

base = "g1-768"
print(f"{'config':16}{'plies':>6}{'cpu/wall':>9}{'other/srch':>11}{'starved':>8}{'conc':>6}{'full':>5}"
      f"{'tospace':>8}{'it/cpu-s':>9}{'vs ' + base:>11}{'95% CI':>17}")
for label in sorted(rows, key=lambda l: (l != base, l)):
    plies = rows[label]
    cpu = sum(float(r["search_cpu_ms"]) for r in plies.values())
    wall = sum(float(r["search_wall_ms"]) for r in plies.values())
    proc = sum(float(r["process_cpu_ms"]) for r in plies.values())
    starved = sum(r["starved"] == "true" for r in plies.values())
    ev = gc_events(label)
    mean_speed = sum(int(r["iterations"]) for r in plies.values()) / (cpu / 1000)
    ratio, ci = "", ""
    if label != base and base in rows and label != "line":
        common = [p for p in plies if p in rows[base]]
        logs = [math.log(speed(plies[p]) / speed(rows[base][p])) for p in common
                if speed(plies[p]) > 0 and speed(rows[base][p]) > 0]
        if logs:
            ratio = f"{math.exp(sum(logs) / len(logs)):.3f}"
            rnd = random.Random(1)
            boots = sorted(math.exp(sum(rnd.choice(logs) for _ in logs) / len(logs)) for _ in range(2000))
            ci = f"{boots[50]:.3f}-{boots[1949]:.3f}"
    print(f"{label:16}{len(plies):>6}{cpu / wall:>9.3f}{(proc - cpu) / cpu:>11.3f}{starved:>8}"
          f"{ev.get('conc_cycles', '-'):>6}{ev.get('full', '-'):>5}{ev.get('to_space_exhausted', '-'):>8}"
          f"{mean_speed:>9.0f}{ratio:>11}{ci:>17}")
print("\nline: records the line (plays its own moves), so not comparable; g1-768-again repeats g1-768 to show drift.")
