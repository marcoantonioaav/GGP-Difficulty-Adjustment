"""Marks the re-judged games (rejudge-per-sibling.py) as discarded in the audit log, after RejudgeRebuild --write.

    python -I mark-rejudged.py <audit csv> <failed csv> <out csv>

Only the status of the listed rows changes (RECORDED -> DISCARDED_BUSY_SIBLINGS); every other byte is kept, the
completed_games column included (it is the count at the time). Stops without writing unless every listed game is found
exactly once.
"""
import csv
import sys


def game_id(row):
    return row['agent'], row['game'], row['series'], row['start_ms'], row['end_ms']


def main():
    with open(sys.argv[2], encoding='utf-8-sig', newline='') as f:
        failed = {game_id(r) for r in csv.DictReader(f)}
    with open(sys.argv[1], encoding='utf-8', newline='') as f:
        lines = f.read().split('\n')
    header = next(csv.reader([lines[0].lstrip('﻿').rstrip('\r')]))
    found = set()
    for i, line in enumerate(lines[1:], 1):
        if not line.strip():
            continue
        row = dict(zip(header, next(csv.reader([line.rstrip('\r')]))))
        key = game_id(row)
        if key in failed and row['status'] == 'RECORDED':
            if key in found or line.count(',RECORDED,') != 1:
                raise SystemExit(f'ambiguous row {i}: {key}')
            found.add(key)
            lines[i] = line.replace(',RECORDED,', ',DISCARDED_BUSY_SIBLINGS,')
    if found != failed:
        raise SystemExit(f'found {len(found)} of {len(failed)} games; nothing written')
    with open(sys.argv[3], 'w', encoding='utf-8', newline='') as f:
        f.write('\n'.join(lines))
    print(f'marked {len(found)} games')


main()
