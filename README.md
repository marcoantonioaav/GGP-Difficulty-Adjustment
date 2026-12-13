# GGP Difficulty Adjustment

Finds UCT and Minimax configurations (Ludii) that play each of 9 games at chosen difficulty levels,
by sequential tests in which the settings compared play a shared opponent. The experiment matrix runs from `run-matrix.ps1`.

Where everything lives, and the conventions for adding files: [STRUCTURE.md](STRUCTURE.md).

References consulted: [SOURCES.md](SOURCES.md).

## Docs

- [docs/difficulty-search.md](docs/difficulty-search.md): which settings are tried, how two are compared, the statistical test, its cost and limitations.
- [docs/cpu-budget-and-quiet-cores.md](docs/cpu-budget-and-quiet-cores.md): thinking time as a CPU budget, quiet SMT siblings, graceful stops, JIT warm-up, and their limitations.
- [docs/gc-settings.md](docs/gc-settings.md): the main matrix JVM's garbage-collection settings, the pilots behind them, and their limitation.
- [docs/two-game-pilot.md](docs/two-game-pilot.md): the test of playing two games at once in the main matrix JVM, and its decision rule.
- [docs/step-caps-and-draw-rules.md](docs/step-caps-and-draw-rules.md): per-game step caps and the official draw rules added to Ludii's games.
- [docs/launcher-and-machine-sharing.md](docs/launcher-and-machine-sharing.md): instances, the launch gate, runtime guards, and pause/resume on the shared machine.
- `docs/data/`: pilot and benchmark data the docs cite.
