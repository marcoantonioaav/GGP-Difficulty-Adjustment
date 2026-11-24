"""Search speed vs REAL SMT-sibling load, from the benchmark runs and the priority manager's per-CPU log.

Benchmark rows (fixed positions, many repeats) are joined with the sibling's load in the 10-s sample
of D:/Projetos/Session Management/watch/matrix-cpu*.csv that covers the end of the search. Each
search's speed is taken relative to the mean of the same (run, agent, game, plies); the relative
speeds are then binned by sibling load, and a least-squares slope (speed per percentage point of
sibling load) is fitted per agent. The 10-s load is noisier than the 2-s search, so the slope is,
if anything, underestimated.

Runs used: CCX0 test window 1 (CPU 4 -> sibling CPU 5, CPU 10 -> sibling CPU 11), and the level-0
blocks of the sibling test (CPU 10, generator idle -> only real load on CPU 11).
"""
import bisect
import csv
import datetime
import glob
import statistics
from collections import defaultdict

WATCH = "D:/Projetos/Session Management/watch/"
PILOT = "D:/Projetos/GGP-Difficulty-Adjustment/build/pilot/"
LOCAL_OFFSET_HOURS = -3   # the watch CSVs are in local time (UTC-3)


def watch_samples():
    """(epoch_ms, {cpu: load}) sorted, from all matrix-cpu CSVs."""
    samples = {}
    for path in glob.glob(WATCH + "matrix-cpu*.csv"):
        with open(path, encoding="utf-8") as f:
            for row in csv.DictReader(f):
                try:
                    t = datetime.datetime.strptime(row["time"], "%Y-%m-%d %H:%M:%S")
                except (KeyError, ValueError):
                    continue
                epoch = (t - datetime.datetime(1970, 1, 1)).total_seconds() * 1000 - LOCAL_OFFSET_HOURS * 3600 * 1000
                loads = {}
                for cpu in range(12):
                    v = row.get("lp%d" % cpu)
                    if v not in (None, ""):
                        loads[cpu] = float(v)
                samples[epoch] = loads
    times = sorted(samples)
    return times, [samples[t] for t in times]


def runs():
    """(label, sibling cpu, csv path, row filter)."""
    yield "ccx0-cpu4", 5, PILOT + "core-speed-ccx0-cpu4-w1.csv", lambda r: True
    yield "ccx1-cpu10", 11, PILOT + "core-speed-ccx1-cpu10-w1.csv", lambda r: True
    levels = []
    with open(PILOT + "sibling-levels-20261108-093235.csv", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            levels.append((int(row["epoch_ms"]), row["level_pct"]))
    def idle(r):
        t = int(r["epoch_ms"])
        i = max(j for j, (lt, _) in enumerate(levels) if lt <= t) if t >= levels[0][0] else None
        return i is not None and levels[i][1] == "0" and t - levels[i][0] > 5000
    yield "smt-test-idle-cpu10", 11, PILOT + "sibling-bench-20261108-093235.csv", idle


def main():
    times, loads = watch_samples()
    points = defaultdict(list)   # agent -> [(sibling load, relative speed)]
    for label, sibling, path, keep in runs():
        rows = [r for r in csv.DictReader(open(path, encoding="utf-8")) if int(r["round"]) >= 1 and float(r["cpu_ms"]) > 0 and keep(r)]
        by_key = defaultdict(list)
        for r in rows:
            t = int(r["epoch_ms"])
            i = bisect.bisect_left(times, t)     # first watch sample at or after the search's end
            if i >= len(times) or times[i] - t > 15000 or sibling not in loads[i]:
                continue
            by_key[(r["agent"], r["game"], r["plies"])].append((loads[i][sibling], float(r["rate_per_cpu_s"])))
        n = 0
        for (agent, _, _), values in by_key.items():
            mean = statistics.mean(v for _, v in values)
            for load, rate in values:
                points[agent].append((load, rate / mean))
                n += 1
        print(f"{label}: {n} searches joined with sibling CPU {sibling} load")

    for agent, pts in sorted(points.items()):
        xs = [x for x, _ in pts]
        ys = [y for _, y in pts]
        mx, my = statistics.mean(xs), statistics.mean(ys)
        sxx = sum((x - mx) ** 2 for x in xs)
        slope = sum((x - mx) * (y - my) for x, y in pts) / sxx
        resid = [y - (my + slope * (x - mx)) for x, y in pts]
        se = (sum(e * e for e in resid) / (len(pts) - 2) / sxx) ** 0.5
        print(f"\n{agent}: {len(pts)} searches, sibling load mean {mx:.1f}% (range {min(xs):.0f}-{max(xs):.0f}%)")
        print(f"  slope: {100 * slope:+.2f}% speed per point of sibling load (95% CI {100 * (slope - 1.96 * se):+.2f} to {100 * (slope + 1.96 * se):+.2f})")
        for lo, hi in ((0, 2), (2, 4), (4, 6), (6, 10), (10, 20), (20, 101)):
            ys_bin = [y for x, y in pts if lo <= x < hi]
            if len(ys_bin) >= 5:
                print(f"  sibling {lo:>2}-{hi:<3}%: relative speed {statistics.mean(ys_bin):.3f} (n={len(ys_bin)})")


if __name__ == "__main__":
    main()
