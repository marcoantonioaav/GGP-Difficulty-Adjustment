"""Re-judges the games recorded while the matrix had two CPUs (0x500, 2026-11-08 to 11-10) sibling by sibling.

    python -I rejudge-per-sibling.py <audit csv> <cpu-load csv> [<failed games csv>]

Those games were accepted on the MEAN load of CPUs 9 and 11, which can hide one busy sibling behind a quiet one.
The rule since 2026-11-29 judges each sibling alone (limit 8%). Read-only. Windows and sample selection are those of
CoreLoadMonitor.siblingLoad, which ran when the game ended, so up to two last samples of the window may not have been
written yet: the window whose mean matches the audited value is used (so CPUs 9 and 11 really were the siblings
watched). Games that match no window are reported, never silently judged, as are verdicts that depend on the window.
"""
import bisect
import csv
import sys
from collections import Counter

LIMIT = 8.0
SAMPLE_MS = 5000
MIN_COVERAGE = 0.8
END_MS = 1794357988000   # 2026-11-10 21:46:28 local, UTC-3: the matrix went to one CPU
SIBLINGS = (9, 11)
TOLERANCE = 0.06         # the audit stores two decimals


def load_samples(path, until):
    times, loads = [], []
    with open(path, encoding='utf-8-sig') as f:
        for line in f:
            parts = line.split(',', 13)
            try:
                t = float(parts[0])
            except ValueError:
                continue   # header or partial row
            if t > until:
                break
            if len(parts) >= 13:
                times.append(t)
                loads.append([float(parts[1 + c]) for c in SIBLINGS])
    return times, loads


def sibling_means(times, loads, start, end, missing=0):
    """[mean of CPU 9, mean of CPU 11, coverage] of the samples covering (start, end), without the last `missing`."""
    i = bisect.bisect_right(times, start)                          # sample time > start
    j = bisect.bisect_left(times, end + SAMPLE_MS) - missing       # sample time - 5 s < end
    if j <= i:
        return None
    n = j - i
    return [sum(row[k] for row in loads[i:j]) / n for k in (0, 1)] + [n * SAMPLE_MS / max(1.0, end - start)]


def main():
    rows = [r for r in csv.DictReader(open(sys.argv[1], encoding='utf-8-sig'))
            if float(r['start_ms']) < END_MS]
    times, loads = load_samples(sys.argv[2], END_MS + 12 * 3600 * 1000)
    recorded = [r for r in rows if r['status'] == 'RECORDED']
    print(f'{len(rows)} games started before 2026-11-10 21:46 local; '
          f'{dict(Counter(r["status"] for r in rows))}')
    failed, mismatched, covered = [], [], []
    for r in recorded:
        windows = [sibling_means(times, loads, float(r['start_ms']), float(r['end_ms']), k) for k in (0, 1, 2)]
        windows = [w for w in windows if w and w[2] >= MIN_COVERAGE]
        if not windows:
            mismatched.append((r, 'no samples'))
            continue
        audited = float(r['sibling_load_pct'])
        m = min(windows, key=lambda w: abs((w[0] + w[1]) / 2 - audited))
        mean = (m[0] + m[1]) / 2
        if abs(mean - audited) > TOLERANCE:
            mismatched.append((r, f'mean now {(windows[0][0] + windows[0][1]) / 2:.2f}, audited {audited}, '
                                  f'CPU 9 {windows[0][0]:.2f}, CPU 11 {windows[0][1]:.2f}'))
            continue
        covered.append((r, m))
        if len({max(w[:2]) > LIMIT for w in windows}) > 1:
            print('verdict depends on the window:', r['end_time'], r['agent'], r['game'],
                  [f'{max(w[:2]):.2f}' for w in windows])
        if max(m[:2]) > LIMIT:
            failed.append((r, m))
    print(f'recorded {len(recorded)}: reproduced {len(covered)}, not reproduced {len(mismatched)}, '
          f'fail per-sibling rule {len(failed)}')
    per_search = Counter((r['agent'], r['game']) for r in recorded)
    fails = Counter((r['agent'], r['game']) for r, _ in failed)
    for key, n in sorted(per_search.items()):
        mine = [r for r, _ in failed if (r['agent'], r['game']) == key]
        minutes = sum(float(r['search_wall_s']) for r in mine) / 60
        print(f'  {key[0]} {key[1]}: {fails[key]} of {n} fail, outcomes {dict(Counter(r["outcome"] for r in mine))}, '
              f'{minutes:.0f} min of search to replay')
    worst = sorted((max(m[:2]) for _, m in failed), reverse=True)
    if worst:
        print(f'busiest sibling of the failed games: max {worst[0]:.1f}%, median {worst[len(worst) // 2]:.1f}%')
    for r, why in mismatched:
        print('not reproduced:', r['end_time'], r['agent'], r['game'], why)
    if len(sys.argv) > 3:
        with open(sys.argv[3], 'w', newline='', encoding='utf-8') as f:
            out = csv.writer(f)
            out.writerow(['agent', 'game', 'series', 'start_ms', 'end_ms', 'outcome', 'steps', 'mean_effort',
                          'sibling_load_pct', 'cpu9_pct', 'cpu11_pct'])
            for r, m in failed:
                out.writerow([r['agent'], r['game'], r['series'], r['start_ms'], r['end_ms'], r['outcome'], r['steps'],
                              r['mean_effort'], r['sibling_load_pct'], f'{m[0]:.2f}', f'{m[1]:.2f}'])


main()
