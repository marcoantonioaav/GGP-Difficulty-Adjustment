"""How much a busy SMT sibling slows search per CPU-second (run-sibling-test.ps1 output).

Each benchmark row is attributed to the sibling load level active when it was
written (rows within 5 s after a level change, and round 0, are dropped). Per
position (game, plies) and agent: mean rate at each level relative to the same
position's mean at level 0; per agent and level, the geometric mean of those
ratios with a 95% bootstrap interval (resampling rows within each position).

Usage: python analyse-sibling-test.py <bench.csv> <levels.csv>
"""
import bisect
import csv
import math
import random
import statistics
import sys
from collections import defaultdict


def main():
    changes = []
    with open(sys.argv[2], encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if row["level_pct"] != "end":
                changes.append((int(row["epoch_ms"]), int(row["level_pct"])))
    times = [t for t, _ in changes]

    rates = defaultdict(list)          # (agent, game, plies, level) -> rates
    with open(sys.argv[1], encoding="utf-8") as f:
        for row in csv.DictReader(f):
            t = int(row["epoch_ms"])
            i = bisect.bisect_right(times, t) - 1
            if i < 0 or int(row["round"]) == 0 or t - times[i] < 5000 or float(row["cpu_ms"]) <= 0:
                continue
            rates[(row["agent"], row["game"], int(row["plies"]), changes[i][1])].append(float(row["rate_per_cpu_s"]))

    levels = sorted({k[3] for k in rates})
    rng = random.Random(1)
    for agent in sorted({k[0] for k in rates}):
        positions = sorted({k[1:3] for k in rates if k[0] == agent})
        print(f"{agent}:")
        for level in levels:
            keys = [p for p in positions if len(rates.get((agent, *p, level), [])) >= 2 and len(rates.get((agent, *p, 0), [])) >= 2]
            if not keys or level == 0:
                continue

            def ratio(resample=False):
                logs = []
                for p in keys:
                    a, b = rates[(agent, *p, level)], rates[(agent, *p, 0)]
                    if resample:
                        a = [rng.choice(a) for _ in a]
                        b = [rng.choice(b) for _ in b]
                    logs.append(math.log(statistics.mean(a) / statistics.mean(b)))
                return math.exp(statistics.mean(logs))

            boot = sorted(ratio(True) for _ in range(2000))
            n = sum(len(rates[(agent, *p, level)]) for p in keys)
            print(f"  sibling {level:3d}% busy: speed {ratio():.3f} of idle (95% CI {boot[50]:.3f}-{boot[1949]:.3f}),"
                  f" {len(keys)} positions, {n} searches")


if __name__ == "__main__":
    main()
