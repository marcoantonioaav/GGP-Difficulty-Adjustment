# Two games in one JVM: test plan and decision rule

Whether the main matrix may play two games at once in its 768 MB JVM (CPUs 8 and 10) without slowing its
agents. Method in `pilots/two-games`. **This section is fixed before the run; results are added below it.**

## What is measured

Per search of the main matrix (13), at 12 positions of one recorded line: the work per search CPU-second of
the same search alone and beside a second game, ABBA or BAAB, fresh agents. The second game is UCT Go, or
Minimax Go beside UCT Go and UCT Chess, which the matrix never pairs. Not covered: large trees late in a
game (the agents start fresh), and the GC threads now have two CPUs also when a game is alone.

## Decision rule

- **Limit:** the worst case of the 95% interval is at most **5%** slower (set by the user on 2026-11-29,
  before the run). For scale, the 8% sibling rule already tolerates a loss of about 2-4%.
- A search **passes** if the interval's worst case is within the limit, **fails** if its best case is
  beyond it, and is otherwise **not decided**.
- The family is 13 searches, each judged on its own: no correction for the number of searches. A search
  whose true slowdown is just at the limit passes by chance about 2.5% of the time.
- A failed or undecided search **stays single**: it plays with no other game running. The other
  searches still run two at a time.
- The SD of one pair is reported per search. Searches with few iterations per move (UCT Shogi and
  Xiangqi) may be too noisy; they then count as not decided, not as passing.
- One pass only: no search is rerun because it failed. A run cut short by the machine (paused.flag, low RAM)
  counts as not decided unless all its positions were done; rerunning it is the coordinator's and the user's call.
- The CPUs 9 and 11 load per arm is reported beside the 8% limit, and the test's own games must pass it.
- Trial segment first: one search at one position (`-Only "MINIMAX:Connect Four.lud" -Positions 1`), only to see
  that the pilot runs (exit 0, CSV rows written). Its CSV rows and line are deleted before the run and never analysed; its logs are kept.
- Nothing else runs on 0x3C during the test. Ask the coordinator.

## Results (2026-11-29, 05:16:59-06:24:54, one pass)

Full run: 13 searches, 592 rows, every JVM exit 0, no starved search, no limit reached (free RAM at each start at least
5.9 GB). The trial segment passed (exit 0); its rows were deleted. Data: `data/two-games-20261129.csv`, analysed with
`analyse-two-games.py --limit 5`. **No search passes: 2 fail, 11 are not decided**, so by the rule above all 13 stay
single, and the matrix keeps one game at a time.

| Search | Beside | Slowdown % (95% CI) | SD of one pair % | Verdict | CPU 9/11 load alone -> beside |
|---|---|---|---|---|---|
| UCT Go | Minimax Go | 13.8 (12.5..15.1) | 3.3 | FAIL | 0.5/1.0 -> 0.9/0.9 |
| UCT Xiangqi | UCT Go | 7.8 (6.1..9.5) | 4.0 | FAIL | 0.3/1.6 -> 0.6/1.4 |
| UCT Chess | Minimax Go | 4.5 (3.4..5.5) | 2.4 | not decided | 1.4/0.8 -> 1.0/0.6 |
| UCT Shogi | UCT Go | 5.8 (1.8..9.6) | 9.2 | not decided | 0.8/0.8 -> 0.9/0.9 |
| Minimax Go | UCT Go | 4.5 (0.2..8.7) | 9.9 | not decided | 0.6/0.9 -> 0.6/0.6 |
| Minimax Chess | UCT Go | 4.5 (0.9..8.1) | 8.4 | not decided | 0.4/1.1 -> 0.4/0.5 |
| Minimax Shogi | UCT Go | 4.9 (2.7..7.1) | 5.2 | not decided | 0.9/0.6 -> 0.6/0.3 |
| Minimax Xiangqi | UCT Go | -1.4 (-9.9..6.4) | 17.9 | not decided | 1.0/1.2 -> 0.9/1.3 |
| Minimax Int. Draughts (9 positions) | UCT Go | 6.2 (4.7..7.6) | 2.9 | not decided | 0.7/0.5 -> 0.9/0.7 |
| Minimax English Draughts (7) | UCT Go | 6.7 (5.0..8.3) | 2.7 | not decided | 1.1/2.3 -> 0.8/2.2 |
| Minimax Fanorona (11) | UCT Go | 5.4 (3.9..7.0) | 3.4 | not decided | 1.2/6.6 -> 1.7/7.3 |
| Minimax Reversi (11) | UCT Go | 6.4 (4.7..8.0) | 3.7 | not decided | 1.4/1.2 -> 1.3/1.0 |
| Minimax Connect Four (11) | UCT Go | 12.5 (0.5..23.1) | 27.1 | not decided | 0.5/1.2 -> 0.7/1.2 |

- The intervals of 12 of the 13 searches are above 0 (Minimax Xiangqi's is too wide), so a slowdown of a few percent
  is the rule: estimates 4.5-7.8% for all but UCT Go, Minimax Connect Four and Minimax Xiangqi. The partner was a
  demanding one (UCT Go: large tree, high allocation; or Minimax Go); milder pairs were not tested.
- Fewer than 12 positions: in the two draughts the pilot skips positions with a single legal move (7 of 12 left in
  English, 9 in International); in Connect Four, Fanorona and Reversi the last position is solved within
  milliseconds, with no measured CPU time, and is left out.
- Not measured: whether the slowdown changes the agents' strength, and large trees late in a game.
- An unpinned recursive grep (Azgaar) ran 05:23:52-05:26:09, during UCT Chess, over 7 of its 12 positions; CPU 9
  and 11 stayed below 2% mean. Without those positions its interval is 4.7 (2.4..7.0), n=5, against 4.5 (3.4..5.5) for
  all 12; the verdict uses all positions.

## State of the code (since 2026-11-29)

The code supports several games at once, for a better machine, but the matrix keeps **one** game (1 worker, CPU 8, `0x100`).

- `GameSlots` allows at most one game of the large-tree searches (UCT Go, UCT Chess:
  `ExperimentMatrix.LARGE_TREE_SEARCHES`) at a time, so that two of their trees never share the heap. With one worker
  this only changes the order in which searches get the slot: those two share one place in the queue.
- `CoreLoadMonitor` judges each sibling on its own (`cpu-budget-and-quiet-cores.md`); with one CPU this equals the mean.
- To use more games: set the mask and workers, and repeat the test above on that machine first.
