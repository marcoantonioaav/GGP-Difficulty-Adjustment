# Two games in one JVM: test plan and decision rule

Whether the main matrix may play two games at once in its 768 MB JVM (CPUs 8 and 10) without slowing its
agents. Method in `pilots/two-games`. **This section is fixed before the run; results are added below it.**

## What is measured

Per search of the main matrix (13), at 12 positions of one recorded line: the work per search CPU-second of
the same search alone and beside a second game, ABBA or BAAB, fresh agents. The second game is UCT Go, or
Minimax Go beside UCT Go and UCT Chess, which the matrix never pairs. Not covered: large trees late in a
game (the agents start fresh), and the GC threads now have two CPUs also when a game is alone.

## Decision rule

- **Limit:** the worst case of the 95% interval is at most LIMIT % slower. *LIMIT is not set yet (the
  user decides before the run; 5 is recommended). For scale, the 8% sibling rule already tolerates a loss
  of about 2-4%.*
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
- Nothing else runs on 0x3C during the test. Ask the coordinator.
