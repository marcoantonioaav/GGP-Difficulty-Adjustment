"""Compares search speed per CPU-second between the CCX0 and CCX1 benchmark runs of one window.

For every position (game, plies) and agent, the mean rate (UCT iterations or
alpha-beta nodes per CPU-second) over rounds >= 1 (round 0 is JIT warm-up) on
each core; the CCX0/CCX1 ratio per position; per agent, the geometric mean of
those ratios with a 95% bootstrap interval (resampling rounds within each
position). Pass: every agent's geometric mean within 3% of 1.

Usage: python analyse-core-speed.py <ccx0.csv> <ccx1.csv>
"""
import csv
import math
import random
import statistics
import sys
from collections import defaultdict

THRESHOLD = 0.03


def load(path):
    rates = defaultdict(list)
    with open(path, encoding="utf-8") as f:
        for row in csv.DictReader(f):
            if int(row["round"]) >= 1 and float(row["cpu_ms"]) > 0:
                rates[(row["agent"], row["game"], int(row["plies"]))].append(float(row["rate_per_cpu_s"]))
    return rates


def geo_mean_ratio(ccx0, ccx1, keys, resample=None):
    logs = []
    for key in keys:
        a, b = ccx0[key], ccx1[key]
        if resample:
            a = [resample.choice(a) for _ in a]
            b = [resample.choice(b) for _ in b]
        logs.append(math.log(statistics.mean(a) / statistics.mean(b)))
    return math.exp(statistics.mean(logs))


def main():
    ccx0, ccx1 = load(sys.argv[1]), load(sys.argv[2])
    keys = sorted(k for k in ccx0 if k in ccx1 and len(ccx0[k]) >= 3 and len(ccx1[k]) >= 3)
    if not keys:
        print("NOT ENOUGH DATA (no position with 3 rounds on both cores)")
        return
    print(f"{'agent':8} {'game':9} {'plies':>5} {'n0':>3} {'n1':>3} {'ccx0 rate':>11} {'ccx1 rate':>11} {'ratio':>7}")
    for key in keys:
        a, b = statistics.mean(ccx0[key]), statistics.mean(ccx1[key])
        print(f"{key[0]:8} {key[1]:9} {key[2]:5} {len(ccx0[key]):3} {len(ccx1[key]):3} {a:11.1f} {b:11.1f} {a / b:7.3f}")
    rng = random.Random(1)
    passed = True
    for agent in sorted({k[0] for k in keys}):
        agent_keys = [k for k in keys if k[0] == agent]
        estimate = geo_mean_ratio(ccx0, ccx1, agent_keys)
        boot = sorted(geo_mean_ratio(ccx0, ccx1, agent_keys, rng) for _ in range(2000))
        low, high = boot[50], boot[1949]
        ok = abs(estimate - 1) <= THRESHOLD
        passed &= ok
        print(f"{agent}: CCX0/CCX1 = {estimate:.3f} (95% CI {low:.3f}-{high:.3f}) over {len(agent_keys)} positions"
              f" -> {'within' if ok else 'OUTSIDE'} {THRESHOLD:.0%}")
    print("PASS" if passed else "FAIL")


if __name__ == "__main__":
    main()
