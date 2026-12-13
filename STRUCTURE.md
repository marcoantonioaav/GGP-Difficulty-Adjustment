# Project structure

Where things live in GGP-Difficulty-Adjustment, and the conventions for adding to it. Docs are
indexed in the [README](README.md#docs).

```
GGP-Difficulty-Adjustment/
├── run-matrix.ps1            launcher: starts, stops and reports the experiment matrix (all instances)
├── experiment-launch.ps1     launch helpers shared by launchers: machine-wide mutex, running-jobs registry,
│                             launch admission (ranked waiting list)
├── launcher-tests/           tests of the launcher scripts (PowerShell; never start the matrix)
├── sample-cpu-load.ps1       per-CPU load sampler the launcher runs beside the matrix
├── resume-experiments.ps1    run at logon by the scheduled task GGP-Difficulty-Resume
├── experiment-hooks/         pause/resume hooks called by the machine coordinator (Session Management);
│                             paused-instances.txt is their runtime state (gitignored)
├── src/
│   ├── main/                 all Java code, package `main`: the experiment, its pilots and self-tests
│   └── tests/                unit-style self-tests (TestSupport)
├── lib/                      Ludii and commons-math jars
├── pilots/                   pilot runners and analysis scripts, one folder per topic (index: pilots/README.md)
│   ├── comparison-test/      calibration, error rates and cost of the difficulty search's test
│   ├── step-caps/            game-length, near-best and draw-rule pilots
│   ├── cpu-budget/           CPU-time budget pilot
│   ├── core-speed/           CCX0 vs CCX1 search speed
│   ├── sibling-load/         SMT-sibling slowdown, synthetic and real
│   ├── tree-memory/          peak heap of the big-tree UCT searches
│   ├── two-games/            search speed beside a second game in one JVM (its Java class lives here too)
│   └── gc/                   garbage-collection pilot (its Java classes live here too)
├── docs/                     method docs for the write-up; docs/data/ holds the data they cite
├── SOURCES.md                papers and documentation consulted, and what each informed
├── difficulty-checkpoints-v8/  LIVE experiment state (v8): checkpoints and saved games, gitignored
├── archive/                  material that is no longer current, kept for reference
│   ├── checkpoints/          earlier versions' checkpoints (v4 to v7, and v7 at the 3% threshold) and
│   │                         backups/ taken before rollbacks; gitignored, read-only
│   └── logs/                 old crash logs (hs_err_*), gitignored
├── build/                    gitignored
│   ├── classes/, *-classes/  compiled output, regenerable
│   ├── logs/                 NOT regenerable: launcher and JVM logs, games-*.csv audit logs, cpu-load.csv,
│   │                         gc logs, and the instance state files (*.paused, *.affinity, matrix.deferred)
│   ├── pilot/                pilot outputs (CSV, logs, .done markers); the scripts are in pilots/
│   ├── pilot-gc/             GC pilot outputs
│   ├── pilot-two-games/      two-game pilot outputs
│   └── matrix-src-frozen-20261028/  frozen copy of the matrix source, kept until the user decides
└── bin/                      Eclipse's compiled output (.classpath), gitignored
```

## What is easy to confuse

- `src/main` is flat on purpose: the launcher hashes `src\main\*.java` into a code digest, and a
  saved game resumes only under the same digest. Any edit or move there makes suspended Minimax
  games replay from the start, so change it only at a restart that allows that.
- `difficulty-checkpoints-v8` is read and written by the running matrix: never move or edit it by
  hand while an instance could start.
- `build/logs` is the experiment's record, not a cache. Other sessions read its paths (the
  coordinator's watchers, `launcher.log`); don't move files in it.

## Conventions

- Outputs of a run go under `build/` (gitignored): logs and audit data in `build/logs`, pilot
  outputs in `build/pilot*`. Data a doc cites is copied to `docs/data/` (tracked), with the date in
  the file name.
- Code that is run is tracked: pilot scripts belong in `pilots/<topic>/`, not in `build/`.
- Scratch files go to the session's scratchpad, not the project.
- Dates go in file names (`yyyyMMdd`), never as new top-level folders; new versions of the
  experiment state use the existing `difficulty-checkpoints-vN` name.
- When something stops being current (an old experiment version, a superseded doc), move it to
  `archive/` under its kind (`archive/checkpoints/`, `archive/docs/`), not beside the current one.
- Each instance of the matrix prefixes its files with its name (`big-trees.*`); the main instance
  keeps the historical unprefixed names.
