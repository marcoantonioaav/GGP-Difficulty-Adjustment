# Pause hook for D:\Projetos\Session Management\pause-all.ps1 (see pause-contract.md there).
# Stops every run-matrix.ps1 instance (main matrix, big-trees, any later one), launchers included, so
# nothing restarts, all at once with run-matrix.ps1 -Stop, which is graceful (2026-11-14): each JVM
# stops its games at the next move boundary; Minimax games in progress are saved and resume from that
# ply, UCT games in progress are dropped and replayed (their reused search tree cannot be saved; user
# decision 2026-11-14). A JVM that has not stopped after 110 s is killed (its games in progress lost).
# -Stop also writes <instance>.paused, so the logon task does not restart them, and the launchers wait
# while paused.flag exists. Records what was running for resume.ps1.
# The CPU load sampler (sample-cpu-load.ps1, tiny, on core 3) keeps running.
# Exit codes (contract): 0 = all stopped with progress saved (also when nothing runs), 2 = a JVM had to
# be killed (games in progress lost; listed above the exit), 1 = something is still running.
$ErrorActionPreference = "Stop"
$project = Split-Path $PSScriptRoot -Parent
$launcher = Join-Path $project "run-matrix.ps1"
$state = Join-Path $PSScriptRoot "paused-instances.txt"

. (Join-Path $PSScriptRoot "instances.ps1")

# Instances seen in 3 scans 400 ms apart: one being launched right now may not show in a single scan
# (pitfall 2026-11-15: a pause right after a launch can miss a child still being born).
function Find-Instances {
    $seen = @()
    for ($i = 0; $i -lt 3; $i++) {
        if ($i -gt 0) { Start-Sleep -Milliseconds 400 }
        $seen += Get-RunningInstances
    }
    return @($seen | Sort-Object -Unique)
}

$paused = @()
$forced = @()
$failed = @()
# Up to 3 rounds: an instance that appears while the others are stopping is stopped too.
for ($round = 0; $round -lt 3; $round++) {
    $running = @(Find-Instances)
    if ($running.Count -eq 0) { break }
    $paused = @($paused + $running | Sort-Object -Unique)
    Set-Content -Path $state -Value $paused -Encoding UTF8
    Write-Host "Pausing: $($running -join ', ')"
    # In parallel, so every instance gets the whole graceful-stop window.
    $stops = @(foreach ($name in $running) {
        $p = Start-Process -FilePath powershell.exe -NoNewWindow -PassThru -ArgumentList @(
            "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", "`"$launcher`"", "-Name", $name, "-Stop")
        $null = $p.Handle   # keeps the exit code readable after the process ends (Windows PowerShell 5.1)
        [pscustomobject]@{ Name = $name; Process = $p }
    })
    foreach ($s in $stops) {
        $s.Process.WaitForExit()
        switch ($s.Process.ExitCode) {
            0 { }
            2 { $forced += $s.Name }
            default { $failed += $s.Name }
        }
    }
}
$left = @(Find-Instances)
# A -Stop that failed in one round but whose instance a later round stopped is not a failure.
$failed = @($failed | Where-Object { $left -contains $_ })
if ($left.Count -gt 0 -or $failed.Count -gt 0) {
    Write-Host "Still running or not stopped: $((@($left) + $failed | Select-Object -Unique) -join ', ')"
    exit 1
}
if ($forced.Count -gt 0) {
    Write-Host "Game matrix paused, but killed after the graceful-stop window: $($forced -join ', '). Lost: their games in progress (see each instance's launcher log)."
    exit 2
}
Write-Host "Game matrix paused; all progress saved (Minimax games in progress resume from the same ply, UCT ones are replayed)."
exit 0
