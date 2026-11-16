"""Summarise the GC pilot (build/pilot-gc): per JVM configuration, how much of the wall time the
search got, the non-search CPU per search-CPU second (GC, JIT and other threads, plus any collection
the pilot itself made between moves), G1 events from the GC log, and the search speed (MCTS
iterations per search-CPU second) paired ply by ply against a reference configuration, with a
bootstrap 95% CI of the geometric-mean ratio.

Usage: python -I pilots/gc/analyse-gc-pilot.py [work dir] [csv name] [reference label]
       (defaults: build/pilot-gc gc-pilot.csv g1-768)
"""
import csv
import math
import random
import re
import sys
from collections import defaultdict
from pathlib import Path

work = Path(sys.argv[1] if len(sys.argv) > 1 else "build/pilot-gc")
csv_name = sys.argv[2] if len(sys.argv) > 2 else "gc-pilot.csv"
base = sys.argv[3] if len(sys.argv) > 3 else "g1-768"
rows = defaultdict(dict)  # label -> ply -> row
for r in csv.DictReader(open(work / csv_name, encoding="utf-8")):
    rows[r["label"]][int(r["ply"])] = r


def num(r, key):
    """A column that older files lack, or -1 for 'none', counts as 0."""
    v = float(r.get(key) or 0)
    return v if v > 0 else 0.0


def gc_events(label):
    path = work / f"gc-{label}.log"
    if not path.exists():
        return {}
    text = path.read_text(encoding="utf-8", errors="replace")
    return {
        "conc_cycles": len(re.findall(r"Concurrent Mark Cycle [\d.]+ms", text)),
        "full": len(re.findall(r"Pause Full", text)),
        "to_space_exhausted": len(re.findall(r"To-space exhausted|Evacuation Failure", text)),
    }


def speed(r):
    cpu = float(r["search_cpu_ms"])
    return int(r["iterations"]) / (cpu / 1000) if cpu > 0 else float("nan")


print(f"{'config':24}{'plies':>6}{'cpu/wall':>9}{'other/srch':>11}{'moveGCs':>8}{'conc':>6}{'full':>5}"
      f"{'tospace':>8}{'it/cpu-s':>9}{'vs ' + base:>22}{'95% CI':>15}")
for label in sorted(rows, key=lambda l: (l != base, l)):
    plies = rows[label]
    cpu = sum(float(r["search_cpu_ms"]) for r in plies.values())
    wall = sum(float(r["search_wall_ms"]) + num(r, "move_gc_wall_ms") for r in plies.values())
    other = sum(float(r["process_cpu_ms"]) - float(r["search_cpu_ms"]) + num(r, "move_gc_cpu_ms") for r in plies.values())
    move_gcs = sum(num(r, "move_gc_wall_ms") > 0 for r in plies.values())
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
    print(f"{label:24}{len(plies):>6}{cpu / wall:>9.3f}{other / cpu:>11.3f}{move_gcs:>8}"
          f"{ev.get('conc_cycles', '-'):>6}{ev.get('full', '-'):>5}{ev.get('to_space_exhausted', '-'):>8}"
          f"{mean_speed:>9.0f}{ratio:>22}{ci:>15}")
print("\ncpu/wall and other/srch include the pilot's own between-move collections (their wall and CPU).")
print("full counts G1 'Pause Full' events, which include those collections when they are full GCs.")
