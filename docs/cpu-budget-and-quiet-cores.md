# Thinking time, CPU budget and quiet cores (since v7)

How the experiment, since v7, makes sure every recorded game's agents searched with the intended computing power, and what
limitation remains. Decisions taken with the user on 2026-11-07/08.

## CPU-time budget (since v6)

Thinking time is **CPU time on the search thread, per move**, not wall-clock time: **5 s for UCT and, since
v8, 2.5 s for Minimax** (5 s before). The paper compares settings within an agent, never UCT with Minimax, so
the two need not be equal.

Why 2.5 s is enough for Minimax and not for UCT (positions searched and depth at 5 s from
`data/two-games-20261129.csv`, UCT iterations from the v7 games):

| Game | Minimax depth at 5 s | Depth lost at 2.5 s | UCT iterations per move at 5 s, median |
|---|---|---|---|
| Go | 3 | 0.16 | 1,148 |
| Xiangqi | 3 | 0.22 | 154 |
| Shogi | 4 | 0.26 | 42 |
| Chess | 5 | 0.29 | 1,162 |
| International Draughts | 10 | 0.52 | 152,487 |
| Reversi | 10 | 0.54 | 424,319 |
| Connect Four | 13 | 0.66 | |
| Fanorona | 14.5 | 0.76 | 89,699 |
| English Draughts | 17 | 0.84 | 26,783 |

The depth lost is ln 2 / ln b, where b is the positions searched to the power 1 / depth: an estimate, not a
measurement at 2.5 s. **Limitation:** with about 42 iterations per move, UCT Shogi tries many legal moves at
most once, so its move values are noisy; Xiangqi is the next lowest.

Under the old wall-clock budget, Java's garbage-collection pauses stopped all games for 8-17% of each
move with 3 parallel games and about 29% with 6 (v5 ran mostly with 6), and the loss varied with load.

- UCT (Ludii MCTS) grows the same tree in timed chunks, each an ordinary Ludii search ending at its own
  deadline, with the root preserved between chunks; a final zero-iteration call selects the move and
  reuses the tree as a single search would. Verified: the root's visit count grows monotonically across
  chunks, and tree reuse still works.
- Minimax (Ludii alpha-beta) gets a long deadline, and a watchdog sets Ludii's interrupt flag once the
  search thread has had its budget; Ludii checks that flag exactly where it checks its deadline.
- A move that cannot get its budget within 10x its time in wall-clock (machine starved) marks the game
  as starved; starved games are **not recorded** and are replayed.
- Pilot (2026-11-08, 1,082 moves): every move got >= 99.7% of its budget, none starved.

## Quiet SMT siblings (v7)

The CPU budget cannot see one thing: another thread running at the same time on the **same physical
core** (the core's second hardware thread, "SMT sibling") slows the search per CPU-second.

- Synthetic memory-heavy sibling load: 20% / 40% / 60% busy gives Minimax 0.85 / 0.65 / 0.50 and
  UCT 0.88 / 0.72 / 0.63 of idle speed (`pilots/sibling-load/analyse-sibling-test.py`).
- The machine's **real** background load below 20% costs about **0.3% of search speed per percentage
  point** (pooled 95% CI about 0.1-0.5%), and clearly more above 20%
  (`pilots/sibling-load/analyse-real-sibling-load.py`, benchmarks on fixed positions joined with per-CPU load).
- Games run on cores 4-5 only (CPUs 8 and 10); core 3 is left empty because Windows kernel work
  concentrates on it. Their siblings (CPUs 9 and 11) are logged every 5 s (`sample-cpu-load.ps1` ->
  `build/logs/cpu-load.csv`, with user/kernel split).
- A game is recorded only if **each sibling's mean load over the game is at most 8%**
  (`CoreLoadMonitor.MAX_MEAN_SIBLING_LOAD`); otherwise, or if the load is unknown, it is replayed. Until
  2026-11-29 the mean over the siblings was used: the same thing for a one-CPU mask, laxer for the
  games played on 0x500 from 2026-11-08 to 2026-11-10.
  A 3% threshold was tried first and recorded none of 49 games in a day (median 6.8%); the user chose
  8%. The 35 games of the first v7 day within 8% were rebuilt into the v7 checkpoints from the game
  audit log, in start order (`AuditRebuild`; the 3% data is kept in
  `archive/checkpoints/difficulty-checkpoints-v7-threshold3-20261108` and
  `build/logs/games-difficulty-checkpoints-v7-threshold3-20261108.csv`).
- Every game played, recorded or not, has a row in `build/logs/games-difficulty-checkpoints-v8.csv`
  (CPU totals, minimum CPU share, starved moves, sibling load, status).

## Graceful stops (since 2026-11-14)

The machine is shared, and its coordinator pauses all experiments now and then (`pause-all`). Since
2026-11-14, a pause stops every game at its next move boundary instead of killing the JVM
(`run-matrix.ps1 -Stop` writes a stop file; the JVM exits with code 4 within seconds; it is killed only
if it has not stopped after 110 s, and then its games in progress are lost and replayed).

- **Minimax games in progress are saved and continue from the same ply** after the pause: the moves
  played (as indices into each position's legal moves, which Ludii generates in a fixed order), the
  timings and effort so far, and the sibling load of the time already played. On resume the moves are
  replayed and the position is checked against the saved one; a mismatch would replay the game from the
  start instead. This keeps the agent's behaviour unchanged because Ludii's alpha-beta keeps no search
  state between moves (its transposition table is allocated and freed inside every search). Before
  continuing, the JIT is warmed up on the saved position (see "JIT warm-up" below). A saved game is continued only by the
  same code (a digest of the matrix source is stored with it); after any code change it is replayed
  from the start. Verified for all 9 games
  (`GracefulStopSelfTest`): a stopped and resumed game reaches the same position, and with a
  deterministic agent plays the same moves as an unbroken game.
- **UCT games in progress are dropped and replayed** (user decision 2026-11-14): Ludii's MCTS reuses its
  tree from move to move, and that tree (up to ~1.5 GB, one full game state per node) cannot be saved,
  so a resumed game's next move would search from a fresh tree, unlike an unbroken game.
- A resumed game's sibling load is the mean over the time actually played (the pause is excluded); the
  audit log's `segments` column counts its stretches of play, and the `SUSPENDED` and
  `DISCARDED_STOPPED` rows mark where a stop interrupted a game.

## JIT warm-up (since 2026-11-21)

A new JVM searches slower until the JIT has compiled the search code, and the compiler threads share
the game's single CPU. Under the CPU-time budget that means less search in the first moves: the first
fresh game after a JVM start had moves with as little as 0.25 of their wall time as search CPU (Minimax
Xiangqi, 2026-11-18 22:04; mean 0.79, against 0.854 for a Xiangqi game recorded that morning). So before each search's first game in a
JVM, and before continuing a saved game, a throwaway agent searches that game's position 3 times with
the normal budget (`ResumableDifficultySearch.warmUp`, logged as "Warmed up the JIT"). Tested in
isolation: the first game's share was 0.890, against 0.889-0.900 for later games.

## Limitations (for the write-up)

Before 2026-11-21, the first fresh game of each search after a JVM start ran with a cold JIT (resumed
games were already warmed up); its first moves searched less than later ones, within the same CPU budget.

Games were recorded when the second hardware threads of their cores averaged at most 8% load. With
real background load costing about 0.3% of search speed per percentage point (95% CI up to about
0.5%), the agents may have searched up to about 2-4% less than on fully idle cores, varying from game
to game with the machine's background activity (desktop compositor, kernel work). Turning off SMT
would remove this effect; it was kept on because the machine is shared with other projects.

## Re-judged games (2026-11-29)

From 2026-11-08 to 11-10 21:46 the matrix played two games at a time (0x500) and accepted them on the mean load
of CPUs 9 and 11. All 322 games recorded then were re-judged by the per-sibling rule from the 5-second load log
(`pilots/sibling-load/rejudge-per-sibling.py`; every audited mean was reproduced): 38 have one sibling above 8%
(busiest sibling: median 8.8%, max 11.9%; list in `data/rejudged-per-sibling-20261129.csv`). The verdict depends on
the load only, never on the outcome. Ten verdicts depend on the last 0-2 load samples, not yet written when the game
ended; the samples that reproduce the audited mean are used. The 38 games were removed from the 16 checkpoints on
2026-11-29 05:14 (user decision; backup in `archive/checkpoints/backups/v7-before-rejudge-20261129`), the matrix
loaded the rebuilt checkpoints at 06:26, and it replays them by itself. Their audit rows are marked discarded.
