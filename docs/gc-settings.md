# Garbage-collection settings of the main matrix JVM

Why the main matrix JVM runs with non-default G1 settings, what they change, and what they don't.
Adopted 2026-11-18 (commit bcf73c3), live from the restart of 2026-11-21 09:23.

## The problem: UCT Go lost half its wall time to GC

Under the 768 MB heap, UCT Go games got only ~0.48 of their wall time as search-thread CPU (0.38-0.52
per game); other searches got 0.92-0.97. The tree data of each move lived just long enough to be
promoted to the old generation (+~10 MB per young collection), so G1 started a concurrent marking
cycle about every 1.2 s: 3,489 cycles in one 69-minute game, marking during 44% of wall time and
pausing 9%. The share was ~0.8 under the earlier 3 GB heap.

Because thinking time is a CPU-time budget ([cpu-budget-and-quiet-cores.md](cpu-budget-and-quiet-cores.md)),
this cost wall time, not search effort: recorded games stayed valid, but UCT Go took about twice as
long as it needed to.

## Pilots (`pilots/gc`, data in `docs/data/gc-pilot-*.csv`)

`GcPilot` plays fixed openings with one search under each JVM setting, on the matrix's core, and
compares, ply by ply, the search CPU share of wall time and the work done per search CPU-second (MCTS
iterations for UCT; heuristic evaluations for Minimax, counted by a `Heuristics` subclass).

| Round (date) | Search | Setting | CPU share of wall | Work per CPU-s vs current |
|---|---|---|---|---|
| 1 (11-15) | UCT Go | 768m default / 1024m / 768m + IHOP 65 | 0.609 / 0.681 / 0.691 | unchanged: 1.004 (CI 0.996-1.012) |
| 2 (11-16) | UCT Go | IHOP 65 reference / move-boundary GC only / **adopted** | 0.699 / 0.694 / **0.870** | 1.009 (CI 1.004-1.015) |
| 3 (11-17) | Minimax Go | current / adopted (and a repeat pair) | 0.949 / 0.947 (0.951 / 0.951) | 0.981 and 1.002 |
| 3 (11-17) | Minimax Reversi | current / adopted | 0.822 / 0.867 | 1.003 |
| 3 (11-17) | UCT Chess | current / adopted | 0.921 / 0.962 | 0.997 |

- Early promotion is what helps: a collection at the move boundary alone changed nothing (0.694).
- Work per CPU-second differences of ~1-3% are at the noise floor: the per-ply confidence intervals do
  not include run-to-run noise, and repeats of the same setting differ by up to ~2%. **No effect on
  search speed is detectable.**
- Round 1's 768m share (0.61) is higher than the matrix's (0.48), which is not explained; the matrix
  plays whole games, the pilot only openings.

## Adopted settings (main matrix instance only)

`run-matrix.ps1` adds these for the instance named `matrix`, not for `big-trees`:

- `-XX:MaxTenuringThreshold=1`: a move's short-lived tree data is collected young, or promoted at
  once and reclaimed below.
- `-XX:-G1UseAdaptiveIHOP -XX:InitiatingHeapOccupancyPercent=80`: marking starts only at 80% heap
  occupancy, as a fallback.
- `-Dmatrix.moveBoundaryGc=0.50`: after each move, `MoveBoundaryGc.afterMove()` (called from
  `MatchPlayer`) runs `System.gc()` if the old generation holds more than 50% of the heap. The pause
  falls between moves, outside both agents' CPU budgets.

Verified live on 2026-11-21: the first UCT Go game after the restart (341 plies) got a search share
of 0.918, with 1,447 iterations per move, the same as games of the same length before the change
(342-345 plies: 1,368 and 1,450). Effort grows with game length, so compare games of similar length.

## Limitation (for the write-up)

Games recorded before 2026-11-21 09:23 ran under default G1 settings; later ones under the settings
above. Under the CPU-time budget this changes wall time, not the search each move gets, and the pilots
found no speed difference beyond ~1-3% run-to-run noise. Report the change, and that UCT Go is the
search it affected.
