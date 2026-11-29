"""Slowdown of each search beside a second game, from run-two-games.ps1's CSV.

    python -I analyse-two-games.py --limit 5 build/pilot-two-games/two-games.csv [build/logs/cpu-load.csv]

Per search: the mean over positions of log(speed beside / speed alone), where speed is work per search
CPU-second and each position's value averages its two searches per condition; the 95% interval is a t
interval over positions (positions are the independent units, the repeats inside one are not). Also the
CPU share of wall time, GC time and full collections per search second, starved searches, and the mean
load of CPUs 9 and 11 per condition if the load log is given.

The verdict follows docs/two-game-pilot.md (fixed before the run): pass if the interval's worst case is at
most the limit, fail if its best case is above the limit, otherwise not decided. The limit is --limit.
"""
import csv
import math
import statistics as st
import sys
from collections import defaultdict

# Two-sided 95% Student t, by degrees of freedom.
T95 = {1: 12.71, 2: 4.30, 3: 3.18, 4: 2.78, 5: 2.57, 6: 2.45, 7: 2.36, 8: 2.31, 9: 2.26, 10: 2.23, 11: 2.20,
       12: 2.18, 14: 2.14, 16: 2.12, 19: 2.09, 24: 2.06}


def t95(df):
    return T95[max(k for k in T95 if k <= df)] if df >= 1 else float('nan')


def loads_between(rows, start_ms, end_ms):
    """Mean % of CPUs 9 and 11 in the load samples covering the window."""
    hit = [r for r in rows if start_ms < r[0] < end_ms + 5000]
    return [st.mean(r[1 + c] for r in hit) for c in (9, 11)] if hit else None


def main():
    limit = float(sys.argv[sys.argv.index('--limit') + 1])   # no default: it is set before the run
    files = [a for i, a in enumerate(sys.argv[1:], 1) if a != '--limit' and sys.argv[i - 1] != '--limit']
    data = list(csv.DictReader(open(files[0], encoding='utf-8-sig')))
    load_rows = []
    if len(files) > 1:
        for r in csv.reader(open(files[1], encoding='utf-8-sig')):
            try:
                load_rows.append([float(x) for x in r[:14]])
            except ValueError:
                continue   # header or a partial row
    by_search = defaultdict(list)
    for r in data:
        by_search[(r['agent'], r['game'], r['load'])].append(r)
    print('search | beside | positions | slowdown % (95% CI) | verdict | SD of one pair % | share alone/beside | '
          'GC ms per s alone/beside | full GCs alone/beside | starved | CPU 9/11 load alone -> beside')
    for (agent, game, load), rows in sorted(by_search.items()):
        speed, share, gc, full, starved = defaultdict(list), defaultdict(list), defaultdict(list), defaultdict(int), 0
        for r in rows:
            cpu_s, wall_s, work = float(r['search_cpu_ms']) / 1e3, float(r['search_wall_ms']) / 1e3, float(r['work'])
            if r['starved'] == 'true':
                starved += 1
            if cpu_s <= 0 or work <= 0:
                continue
            speed[(r['position'], r['condition'])].append(math.log(work / cpu_s))
            share[r['condition']].append(cpu_s / wall_s)
            gc[r['condition']].append((float(r['gc_young_ms']) + float(r['gc_full_ms'])) / wall_s)
            full[r['condition']] += int(r['gc_full_count'])
        diffs = [st.mean(speed[(p, 'B')]) - st.mean(speed[(p, 'A')])
                 for p in {k[0] for k in speed} if (p, 'A') in speed and (p, 'B') in speed]
        if len(diffs) < 3:
            print(agent, game, 'too few positions:', len(diffs))
            continue
        mean, half = st.mean(diffs), t95(len(diffs) - 1) * st.stdev(diffs) / math.sqrt(len(diffs))
        slow = [100 * (1 - math.exp(x)) for x in (mean, mean + half, mean - half)]   # estimate, low, high
        cpu = []
        for condition in 'AB':
            windows = [w for w in (loads_between(load_rows, float(r['epoch_ms']) - float(r['search_wall_ms']),
                                                 float(r['epoch_ms']))
                                   for r in rows if r['condition'] == condition) if w]
            cpu.append('/'.join(f'{st.mean(w[i] for w in windows):.1f}%' for i in (0, 1)) if windows else '-')
        pair_sd = 100 * st.stdev(diffs) * math.sqrt(2)   # a position's value averages two pairs
        verdict = 'PASS' if slow[2] <= limit else 'FAIL' if slow[1] > limit else 'NOT DECIDED'
        print(f'{agent} {game} | {load} | {len(diffs)} | {slow[0]:.1f} ({slow[1]:.1f}..{slow[2]:.1f}) | {verdict} | {pair_sd:.1f} | '
              f'{st.mean(share["A"]):.2f}/{st.mean(share["B"]):.2f} | {st.mean(gc["A"]):.0f}/{st.mean(gc["B"]):.0f} | '
              f'{full["A"]}/{full["B"]} | {starved} | {cpu[0]} -> {cpu[1]}')


main()
