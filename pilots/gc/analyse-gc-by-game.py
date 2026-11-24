"""Sum G1 pause time per game window (main matrix JVM since the 11-14 11:23 restart)."""
import csv, re, sys, bisect
from datetime import datetime
from collections import defaultdict

LOGS = r"D:\Projetos\GGP-Difficulty-Adjustment\build\logs"
pat = re.compile(r"^\[([^\]]+)\]\[[^\]]+\] GC\(\d+\) (Pause [A-Za-z]+(?: \([^)]*\))*).*? ([\d.]+)ms$")
events = []  # (epoch_ms, pause_ms, kind)
other = defaultdict(int)
for name in ("gc.log.0", "gc.log"):
    for line in open(f"{LOGS}\\{name}", encoding="utf-8", errors="replace"):
        m = pat.match(line.strip())
        if not m:
            if "Concurrent" in line or "Full" in line:
                other[line.split(") ", 1)[-1].split(" ")[0] + " " + line.split(") ", 1)[-1].split(" ")[1]] += 1
            continue
        t = datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000
        events.append((t, float(m.group(3)), m.group(2)))
events.sort()
times = [e[0] for e in events]
print("pause events", len(events), "first", datetime.fromtimestamp(times[0] / 1000), "other lines", dict(other))

agg = defaultdict(lambda: [0, 0.0, 0.0, 0.0, 0])  # n games, wall s, cpu s, gc pause s, gc count
for r in csv.DictReader(open(f"{LOGS}\\games-difficulty-checkpoints-v7.csv", encoding="utf-8")):
    s, e = int(r["start_ms"]), int(r["end_ms"])
    if s < times[0]:
        continue
    i, j = bisect.bisect_left(times, s), bisect.bisect_right(times, e)
    a = agg[(r["agent"], r["game"])]
    a[0] += 1; a[1] += float(r["search_wall_s"]); a[2] += float(r["search_cpu_s"])
    a[3] += sum(ev[1] for ev in events[i:j]) / 1000; a[4] += j - i
print(f"{'agent':8}{'game':22}{'n':>3}{'wall_s':>9}{'cpu/wall':>9}{'gcpause/wall':>13}{'gc/s':>7}{'ms/gc':>7}")
for (ag, g), (n, w, c, p, k) in sorted(agg.items()):
    print(f"{ag:8}{g:22}{n:>3}{w:>9.0f}{c / w:>9.3f}{p / w:>13.3f}{k / w:>7.2f}{1000 * p / max(k, 1):>7.2f}")

# Concurrent mark cycles (wall duration, an upper bound on the marking thread's CPU) and heap after GC
cyc = re.compile(r"^\[([^\]]+)\]\[[^\]]+\] GC\(\d+\) Concurrent Mark Cycle ([\d.]+)ms$")
aft = re.compile(r"^\[([^\]]+)\]\[[^\]]+\] GC\(\d+\) Pause Young.*->(\d+)M\(")
cycles, after = [], []
for name in ("gc.log.0", "gc.log"):
    for line in open(f"{LOGS}\\{name}", encoding="utf-8", errors="replace"):
        line = line.strip()
        m = cyc.match(line)
        if m:
            cycles.append((datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000, float(m.group(2))))
            continue
        m = aft.match(line)
        if m:
            after.append((datetime.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S.%f%z").timestamp() * 1000, int(m.group(2))))
ct = [c[0] for c in cycles]; at = [a[0] for a in after]
agg2 = defaultdict(lambda: [0.0, 0.0, 0, [], 0])
for r in csv.DictReader(open(f"{LOGS}\\games-difficulty-checkpoints-v7.csv", encoding="utf-8")):
    s, e = int(r["start_ms"]), int(r["end_ms"])
    if s < times[0]:
        continue
    i, j = bisect.bisect_left(ct, s), bisect.bisect_right(ct, e)
    a = agg2[(r["agent"], r["game"])]
    a[0] += float(r["search_wall_s"]); a[1] += sum(c[1] for c in cycles[i:j]) / 1000; a[2] += j - i
    k, l = bisect.bisect_left(at, s), bisect.bisect_right(at, e)
    a[3].extend(x[1] for x in after[k:l])
print(f"\n{'agent':8}{'game':22}{'cycles':>7}{'mark/wall':>10}{'after_med':>10}{'after_max':>10}")
for (ag, g), (w, d, n, af, _) in sorted(agg2.items()):
    af.sort()
    print(f"{ag:8}{g:22}{n:>7}{d / w:>10.3f}{af[len(af)//2] if af else 0:>10}{af[-1] if af else 0:>10}")
