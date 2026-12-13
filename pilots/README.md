# Pilots

Runner and analysis scripts for the measurements behind the method docs, one folder per topic. The
Java pilot classes themselves live in `src/main` (package `main`). Runners resolve the project root
from their own location; their outputs go to `build/pilot` (or `build/pilot-gc`, `build/pilot-two-games`), and data a doc
cites is copied to `docs/data`.

| Folder | Measures | Java class | Doc |
|---|---|---|---|
| `comparison-test/` | false positives and power of the sequential comparison test (`calibrate.py`), what its early stop costs (`early-stop.py`), pooled against stratified by who starts (`stratification.py`), error rate of the v7 test it replaced (`v7-test-error-rate.py`), games per search (`SearchCost.java`); simulated players only | SearchCost (in this folder) | [difficulty-search.md](../docs/difficulty-search.md) |
| `step-caps/` | game lengths (`run-pilot.cmd`), near-best game lengths (`run-benchmark.cmd`), official draw rules (`run-draw-rules.cmd`) | GameLengthPilot, ProgressPilot, DrawRulesPilot | [step-caps-and-draw-rules.md](../docs/step-caps-and-draw-rules.md) |
| `cpu-budget/` | the CPU-time budget per move (`run-cpu-pilot.ps1`) | CpuBudgetPilot | [cpu-budget-and-quiet-cores.md](../docs/cpu-budget-and-quiet-cores.md) |
| `core-speed/` | search speed on CCX0 vs CCX1 | CoreSpeedBenchmark | [cpu-budget-and-quiet-cores.md](../docs/cpu-budget-and-quiet-cores.md) |
| `sibling-load/` | search slowdown from a busy SMT sibling, synthetic and real; the per-sibling re-judging of the 0x500 games (`rejudge-per-sibling.py`) and their removal from the checkpoints and audit log (`apply-rejudge.ps1`: RejudgeRebuild, `mark-rejudged.py`) | CoreSpeedBenchmark, SiblingLoad, RejudgeRebuild (in this folder) | [cpu-budget-and-quiet-cores.md](../docs/cpu-budget-and-quiet-cores.md) |
| `tree-memory/` | peak live heap of the big-tree UCT searches | TreeMemoryPilot | (run notes; sets the `big-trees` heap) |
| `two-games/` | search speed alone vs beside a second game in one JVM (`run-two-games.ps1`, `analyse-two-games.py`) | TwoGamePilot (in this folder), SearchWork (in `gc/`) | [two-game-pilot.md](../docs/two-game-pilot.md) |
| `gc/` | JVM garbage-collection settings; per-game GC attribution (`analyse-gc-by-game.py`) | GcPilot, SearchWork (in this folder) | [gc-settings.md](../docs/gc-settings.md) |

**Before rerunning** `core-speed`, `sibling-load` or `tree-memory`: these runners were written for the
2026-11-08 core layout. They shrink the matrix by rewriting `build\logs\matrix.affinity` to 0x140 and
restore it to 0x540, whereas the matrix now runs on 0x100. Update their masks first, and coordinate
with the machine coordinator (Session Management), which owns CPU and RAM windows.
