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

`run-matrix.ps1` refuses an unknown, misspelled or positional argument instead of ignoring it and starting a
matrix. `launcher-tests\test-run-matrix-arguments.ps1` checks this and every call form the hooks use, on a
temporary copy without sources (no JVM, no launch lock).

One launcher runs per instance: it holds `build\logs\<instance>.instance.lock` open for its whole life, and a
second one exits with code 5 before it changes anything. The lock works across sign-in sessions and is released
even if the launcher is killed. If the command line of any java process is unreadable, the launcher exits with
code 6 and `-Stop` with code 1, instead of assuming that the matrix is not running.
`launcher-tests\test-simultaneous-starts.ps1` starts two launchers at once, on a temporary copy.

## Launch gate

Before starting a JVM, the launcher holds `build\logs\launch.lock` and the machine-wide named mutex
`Global\ExperimentLaunch` from its free-RAM read until the new JVM has pre-touched ~90% of its heap and
stopped growing (at most 60 s), so no other project's launcher decides on stale numbers. It starts the
JVM only if:

- the machine-wide pause flag (`Session Management\paused.flag`) is absent; it waits while the flag exists;
- free disk on the project drive is at least 2 GB;
- launch admission passes (below);
- free RAM is at least: the JVM's peak (heap + 350 MB) + 2.5 GB floor + the reserve for running jobs.

**Launch admission** (`Session Management\launch-admission.md`, user 12-12). The launcher checks the
machine's ranked waiting list with the coordinator's library (`Session Management\admission\launch-admission.ps1`,
loaded by `experiment-launch.ps1`). The matrix's lane is `matrix`, rank 2 in `admission\lanes.json`. A JVM
does not start while a launch of a higher-ranked lane (in practice Risk, rank 1) is waiting. It declares
10080 min, more than the 10-min backfill limit, so it never backfills past one.

While refused, by admission or by the RAM gate, the launcher keeps one waiting entry,
`admission\waiting\matrix-<launcher pid>-<n>.json`, refreshed on each 30-s retry, so lower-ranked lanes
leave it the RAM it waits for. It deletes the entry:
- when the JVM starts;
- when a stop is requested before the start;
- while it waits for disk;
- while the machine-wide pause lasts.

No queue launches the matrix, so it names no queue and no hold applies. If the library cannot be loaded or
throws, the launcher logs it once and launches as before admission existed; the RAM gate still applies. The
GC and two-game pilot runners load the library but don't call it.

Tests: `launcher-tests\test-experiment-launch-admission.ps1` (isolated admission folder and pause flag; no
JVM).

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
- A start before sign-in is being tested, not set up: see [below](#start-before-sign-in-not-set-up).
- The launcher's exit codes from the JVM: 0 all searches done (`.done`), 4 stopped on request,
  3 only deferred searches left (both write `.paused`); others restart the JVM after 60 s, up to 20 times.

## Start before sign-in (not set up)

The logon task needs a sign-in, so after a restart the matrix waits at the sign-in screen. A second task, at
start-up with logon type S4U (no sign-in, no stored password), would close that gap. Windows gives such a task
administrator rights even with RunLevel Limited (test of 2026-12-13 14:03). Our scripts can be edited by any
ordinary program, and the signed-in session could neither see nor re-pin that matrix, so the task must not run
them directly. Instead it would run only `runas.exe /trustlevel:0x20000`, which starts them with reduced rights.

`launcher-tests\test-start-without-sign-in.ps1` tests this with dummy processes. It asks for administrator rights
once and removes its test task. **Only if variant A passes every check**, the task can be registered from an
administrator PowerShell:

```powershell
$inner = 'C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File \"D:\Projetos\GGP-Difficulty-Adjustment\resume-experiments.ps1\"'
$action = New-ScheduledTaskAction -Execute 'C:\Windows\System32\runas.exe' -Argument "/trustlevel:0x20000 `"$inner`"" -WorkingDirectory 'C:\Windows\System32'
$trigger = New-ScheduledTaskTrigger -AtStartup; $trigger.Delay = 'PT3M'
$principal = New-ScheduledTaskPrincipal -UserId 'IZAIAS\Izaias' -LogonType S4U -RunLevel Limited
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Minutes 10)
Register-ScheduledTask -TaskName 'GGP-Difficulty-Startup' -Action $action -Trigger $trigger -Principal $principal -Settings $settings
```

To remove it, also as administrator:
`Unregister-ScheduledTask -TaskName 'GGP-Difficulty-Startup' -Confirm:$false`. The logon task stays as the
fallback, and both are removed when the experiments end. If only variant B passes, `resume.ps1` and
`run-matrix.ps1 -Detach` must first start the launcher as a child process instead of through WMI.
