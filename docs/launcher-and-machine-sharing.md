# Launcher: running the matrix on a shared machine

How `run-matrix.ps1` starts, guards, pauses and resumes the matrix JVMs on a machine shared with other
projects. The machine-wide rules come from the coordinator's files in `D:\Projetos\Session Management`
(`policy.md`, `pause-contract.md`, `pitfalls.md`, `running-jobs.md`); this doc covers how the matrix
follows them. Graceful stops and what they save are in
[cpu-budget-and-quiet-cores.md](cpu-budget-and-quiet-cores.md#graceful-stops-since-2026-11-14).

## Instances

| Instance | Searches | Heap | CPUs | Notes |
|---|---|---|---|---|
| `matrix` | all except those in `build\logs\matrix.deferred` | 768m | 0x100 (CPU 8) | GC settings of [gc-settings.md](gc-settings.md) |
| `big-trees` | UCT Reversi, International Draughts, Fanorona, English Draughts (`-Only`) | 2048m | 0x400 (CPU 10) | default G1 |

Both run detached at AboveNormal with one worker. `experiment-hooks\resume.ps1` holds each instance's
settings; CPU masks come from `build\logs\<instance>.affinity`. The CPU load sampler
(`sample-cpu-load.ps1`, CPUs 0xC0) logs the cores' load; the launcher starts it and restarts it if it dies.

## Launch gate

Before starting a JVM, the launcher holds `build\logs\launch.lock` and the machine-wide named mutex
`Global\ExperimentLaunch` from its free-RAM read until the new JVM has pre-touched ~90% of its heap and
stopped growing (at most 60 s), so no other project's launcher decides on stale numbers. It starts the
JVM only if:

- the machine-wide pause flag (`Session Management\paused.flag`) is absent; it waits while the flag exists;
- free disk on the project drive is at least 2 GB;
- free RAM is at least: the JVM's peak (heap + 350 MB) + 2.5 GB floor + the reserve for running jobs.

The reserve is the room running jobs may still grow into:

- **Every project's registered jobs** (`Session Management\running_jobs\<pid>.json`, format in
  `running-jobs.md`): for each live entry, max(declared peak, the summed peak working set of its
  process tree) minus the tree's summed working set, floored at 0. Entries of exited processes (or of
  a reused PID) are deleted; unreadable ones are skipped and counted in the log.
- **Matrix JVMs not in the registry** (started before it existed, or whose registration failed):
  max(heap + 350 MB, own peak working set) minus working set.

Each JVM is registered (declared peak = heap + 350 MB) right after its start, while the mutex is held,
and unregistered when it exits. The helpers are in `experiment-launch.ps1`, shared with the GC pilot
runner (which does not register its JVMs yet).

## Runtime guards

While a JVM runs, the launcher checks every 5 s and stops it gracefully (as `-Stop` does) if:

- free RAM stays under 1.5 GB for 15 s, or
- free disk on the project drive falls under 1 GB.

A JVM that hasn't stopped after 110 s is killed. Either way the launcher writes `<instance>.paused`
and exits, so nothing restarts until someone starts it again.

## Pause and resume

- `experiment-hooks\pause.ps1` (called by the coordinator's `pause-all.ps1`) stops every running
  instance with `-Stop` and records them in `experiment-hooks\paused-instances.txt`. With nothing
  running it stops nothing, leaves that file alone, and exits 0. Exit codes: 0 all saved, 2 a JVM was
  killed, 1 something still runs.
- `experiment-hooks\resume.ps1` (called by `resume-all.ps1`) restarts the recorded instances, even
  ones with a `.paused` file; with no record, it restarts every enabled, unfinished instance without a
  `.paused` file.
- At logon, the scheduled task `GGP-Difficulty-Resume` runs `resume-experiments.ps1`, which calls
  `resume.ps1 -AtLogon`: instances with a `.paused` file stay stopped.
- The launcher's exit codes from the JVM: 0 all searches done (`.done`), 4 stopped on request,
  3 only deferred searches left (both write `.paused`); others restart the JVM after 60 s, up to 20 times.
