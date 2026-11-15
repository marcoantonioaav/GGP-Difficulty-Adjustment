# Resume hook for D:\Projetos\Session Management\resume-all.ps1 (see pause-contract.md there), also
# used by the logon task (resume-experiments.ps1, with -AtLogon).
# The one place that knows every run-matrix.ps1 instance's settings; keep it current. Restarts what
# pause.ps1 recorded, or by default every enabled instance below that is not finished, detached, at
# AboveNormal. CPU masks come from build\logs\<instance>.affinity (matrix 0x100, big-trees 0x400 since
# 2026-11-10). resume-all removes paused.flag before calling this; if the flag still exists, the
# launchers wait until it is gone. No-op for an instance that is already running.
param([switch]$AtLogon)   # at logon, skip instances stopped on purpose (<instance>.paused)
$ErrorActionPreference = "Stop"
$project = Split-Path $PSScriptRoot -Parent
$launcher = Join-Path $project "run-matrix.ps1"
$logs = Join-Path $project "build\logs"
$state = Join-Path $PSScriptRoot "paused-instances.txt"

# Instance -> extra run-matrix.ps1 arguments (the main matrix defers the searches listed in
# build\logs\matrix.deferred).
$instances = [ordered]@{
    # Heaps from peak live heap per search, one game at a time (2026-11-10/11): small-tree searches
    # at most ~500 MB; big-tree UCT searches up to ~1.5 GB (Reversi 1476, Intl Draughts 1328,
    # English Draughts >= 1023, Fanorona 797 MB).
    "matrix" = @("-Heap", "768m")
    "big-trees" = @("-Only", "UCT:Reversi.lud,UCT:International Draughts.lud,UCT:Fanorona.lud,UCT:English Draughts.lud", "-Heap", "2048m")
    # Enable when Risk's current work ends (user decision 2026-11-08): one job with a 6 GB heap.
    # "uct-connect-four" = @("-Only", "UCT:Connect Four.lud", "-Heap", "6g")
}
$priority = "AboveNormal"

. (Join-Path $PSScriptRoot "instances.ps1")

# An instance with <instance>.paused (written by run-matrix.ps1 -Stop) is restarted only when
# pause.ps1 recorded it as running: one stopped on purpose (e.g. by the priority manager, 2026-11-14:
# big-trees held while TEM needs the RAM) stays stopped through pause-all/resume-all and logons, until
# it is started by hand (run-matrix.ps1 -Detach -Name <instance> ..., which removes the .paused file).
$recordedNames = $null
if (-not $AtLogon) {
    # Read once, tolerating a file that vanished since pause.ps1 wrote it (e.g. an overlapping resume
    # already consumed it): then nothing counts as recorded, so a .paused instance stays stopped.
    try { $recordedNames = @(Get-Content $state -ErrorAction Stop | Where-Object { $_.Trim() }) } catch { $recordedNames = $null }
}
$recorded = $null -ne $recordedNames
$started = @()
$wanted = if ($recorded) { $recordedNames } else { @($instances.Keys) }
foreach ($name in $wanted) {
    if (-not $instances.Contains($name)) { Write-Host "Unknown instance $name (not in resume.ps1); skipped"; continue }
    if (Test-Path (Join-Path $logs "$name.done")) { Write-Host "$name finished"; continue }
    if (-not $recorded -and (Test-Path (Join-Path $logs "$name.paused"))) { Write-Host "$name stopped on purpose; not resumed"; continue }
    if ((Get-RunningInstances) -contains $name) { Write-Host "$name already running"; continue }
    $extra = $instances[$name]
    $global:LASTEXITCODE = $null   # never a stale code if the launcher does not run (pitfall 2026-11-15)
    & powershell -NoProfile -ExecutionPolicy Bypass -File $launcher -Detach -Name $name -Priority $priority @extra
    if ($LASTEXITCODE -ne 0) { Write-Host "Could not start $name"; exit 1 }
    $started += $name
}
if (-not $AtLogon) { Remove-Item -Path $state -ErrorAction SilentlyContinue }
Write-Host "Game matrix resume: started $(if ($started) { $started -join ', ' } else { 'nothing' })."
exit 0
