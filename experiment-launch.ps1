# Machine-wide launch gate shared by this project's launchers (run-matrix.ps1, pilots\gc\run-gc-pilot.ps1);
# dot-source it. Rule (policy.md, 2026-11-17): three jobs of different projects passed their own RAM gates
# within one minute and free RAM fell to 3.3 GB with heavy paging, so every heavy launcher holds the named
# mutex Global\ExperimentLaunch from its free-RAM read until its new JVM has grown. A mutex whose holder
# died is abandoned and passes to the next waiter (AbandonedMutexException), so a crash never blocks others.

$experimentLaunchMutexName = "Global\ExperimentLaunch"

# Waits for the mutex, checking $Cancel (a scriptblock) every second; returns the held mutex, or $null if
# $Cancel returned true first. Release it with Exit-ExperimentLaunch on the same thread.
function Enter-ExperimentLaunch([scriptblock]$Cancel = { $false }) {
    $mutex = New-Object System.Threading.Mutex($false, $experimentLaunchMutexName)
    while ($true) {
        try {
            if ($mutex.WaitOne(1000)) { return $mutex }
        } catch [System.Threading.AbandonedMutexException] {
            return $mutex   # its holder died without releasing it; we own it now
        }
        if (& $Cancel) { $mutex.Dispose(); return $null }
    }
}

function Exit-ExperimentLaunch($mutex) {
    if ($null -eq $mutex) { return }
    try { $mutex.ReleaseMutex() } catch {}
    $mutex.Dispose()
}

# Waits until a new process has grown: its working set has reached $MinBytes (a pre-touched heap) and then
# stopped rising (under 1% growth over 3 s), or it exited, or 60 s passed.
function Wait-ProcessGrown($process, [long]$MinBytes) {
    $deadline = (Get-Date).AddSeconds(60)
    $previous = 0L
    $stable = 0
    while ((Get-Date) -lt $deadline -and -not $process.HasExited) {
        $process.Refresh()
        $now = $process.WorkingSet64
        if ($now -ge $MinBytes -and $now -le $previous * 1.0033) { $stable++ } else { $stable = 0 }
        if ($stable -ge 3) { return }
        $previous = $now
        Start-Sleep -Seconds 1
    }
}
