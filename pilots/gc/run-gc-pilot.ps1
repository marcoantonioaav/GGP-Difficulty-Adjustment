# GC pilot for the matrix JVM's heap settings (see GcPilot.java).
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File pilots\gc\run-gc-pilot.ps1 -Mask 0x20 [-Priority Normal] [-Plies 60]
#
# Runs one JVM at a time, pinned to -Mask with the matrix's other JVM flags, all on the same recorded UCT
# Go line: first a "line" run that records it (not compared: it plays its own moves, so its reused trees
# differ), then the configurations in an order that repeats the current one at the end to measure drift.
# Its own folders only (build\pilot-gc); never touches build\classes. Refuses to start while
# D:\Projetos\Session Management\paused.flag exists, and stops the running JVM if it appears.
param(
    [Parameter(Mandatory = $true)][long]$Mask,
    [ValidateSet("Normal", "BelowNormal")][string]$Priority = "BelowNormal",
    [int]$Plies = 60,
    # Machine floor: a run starts only with its expected resident size (heap + ~350 MB) plus this much
    # free, and is killed if free memory falls below it.
    [int]$FloorMb = 2500,
    # Run only these labels, in this order (default: all).
    [string]$Labels = "",
    # Results file in build\pilot-gc (round 2 added columns, so it has its own file).
    [string]$CsvName = "gc-pilot.csv",
    # Round 3 (2026-11-17): the agent and game to play. Other than UCT Go, labels and GC logs get an
    # "<agent>-<game>-" prefix and the line its own file, so runs of different games never collide.
    [ValidateSet("UCT", "MINIMAX")][string]$Agent = "UCT",
    [string]$Game = "Go.lud",
    # How long to wait before a run for the memory it needs (other jobs may take it between runs).
    [int]$WaitMinutes = 20
)
$ErrorActionPreference = "Stop"
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
Set-Location $root
$me = [Diagnostics.Process]::GetCurrentProcess()
$me.ProcessorAffinity = [IntPtr]$Mask   # children inherit the mask and the priority
$me.PriorityClass = $Priority
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$pauseFlag = "D:\Projetos\Session Management\paused.flag"
$work = Join-Path $root "build\pilot-gc"
$classes = Join-Path $work "classes"
$isUctGo = $Agent -eq "UCT" -and $Game -eq "Go.lud"
$tag = if ($isUctGo) { "" } else { "$($Agent.ToLower())-$(($Game -replace '\.lud$', '' -replace '[^A-Za-z0-9]+', '-').ToLower())-" }
$line = Join-Path $work $(if ($isUctGo) { "line-go.txt" } else { "line-${tag}txt" })
$csv = Join-Path $work $CsvName
$libs = "lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar"

# label, heap, extra JVM flags. "line" records the line; the rest replay it.
$runs = @(
    @{ Label = "line";       Heap = "1024m"; Extra = @() },
    @{ Label = "g1-768";     Heap = "768m";  Extra = @() },
    @{ Label = "g1-1536";    Heap = "1536m"; Extra = @() },
    @{ Label = "g1-1024";    Heap = "1024m"; Extra = @() },
    @{ Label = "g1-768-ihop65"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=65") },
    @{ Label = "g1-768-again"; Heap = "768m"; Extra = @() },
    # Round 2 (2026-11-16): collect at the move boundary, but only when the old generation is above a
    # fraction of the heap; G1's own cycle (fixed IHOP 80) is only the fallback. "tenure1" promotes the
    # tree under construction after one young GC, so it is copied once and then left for the move-boundary
    # collection; "conc" makes that collection a concurrent cycle instead of a full one.
    @{ Label = "ref2-ihop65"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=65") },
    @{ Label = "move-gc50"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80"); Pilot = @("--collect-above", "0.50") },
    @{ Label = "move-gc50-tenure1"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1"); Pilot = @("--collect-above", "0.50") },
    @{ Label = "move-gc35-tenure1"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1"); Pilot = @("--collect-above", "0.35") },
    @{ Label = "move-gc50-tenure1-conc"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1", "-XX:+ExplicitGCInvokesConcurrent"); Pilot = @("--collect-above", "0.50") },
    # Round 3 (2026-11-17): round 2's winner against the matrix's current settings, on other searches
    # (tenuring is JVM-wide, so it would apply to every game in the matrix JVM).
    @{ Label = "r3-current"; Heap = "768m"; Extra = @() },
    @{ Label = "r3-candidate"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1"); Pilot = @("--collect-above", "0.50") },
    # Repeats under their own labels, run in the reverse order, to tell a config effect from run-order drift.
    @{ Label = "r3-candidate-b"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1"); Pilot = @("--collect-above", "0.50") },
    @{ Label = "r3-current-b"; Heap = "768m"; Extra = @() }
)

if ($Labels) {
    $wanted = @($Labels -split ',' | ForEach-Object { $_.Trim() })
    $byLabel = @{}; foreach ($r in $runs) { $byLabel[$r.Label] = $r }
    $unknown = @($wanted | Where-Object { -not $byLabel.ContainsKey($_) })
    if ($unknown.Count -gt 0) { throw "unknown run label(s): $($unknown -join ', ')" }
    $runs = @($wanted | ForEach-Object { $byLabel[$_] })
}
function HeapMb([string]$heap) { if ($heap -match '^(\d+)m$') { [int]$matches[1] } elseif ($heap -match '^(\d+)g$') { 1024 * [int]$matches[1] } else { throw "heap $heap" } }
function Log([string]$m) { $l = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m"; Write-Host $l; Add-Content (Join-Path $work "runner.log") $l }
function FreeMb { [int](Get-Counter '\Memory\Available MBytes').CounterSamples[0].CookedValue }
. (Join-Path $root "experiment-launch.ps1")   # Global\ExperimentLaunch mutex and Wait-ProcessGrown

New-Item -ItemType Directory -Force $work | Out-Null
if (Test-Path $pauseFlag) { Log "paused.flag exists; not starting."; exit 1 }
if (Test-Path $classes) { Remove-Item (Join-Path $classes "*") -Recurse -Force }
New-Item -ItemType Directory -Force $classes | Out-Null
$sources = @((Get-ChildItem "src\main\*.java").FullName) + @((Join-Path $PSScriptRoot "GcPilot.java"), (Join-Path $PSScriptRoot "SearchWork.java"))
& "$jdk\javac.exe" -encoding UTF-8 -nowarn -d $classes -cp $libs $sources
if ($LASTEXITCODE -ne 0) { Log "compilation failed"; exit 1 }
Log "compiled into $classes; mask 0x$('{0:X}' -f $Mask), priority $Priority, $Plies plies"

$code = 0
foreach ($r in $runs) {
    if ($r.Label -ne "line" -and -not (Test-Path $line)) { Log "no recorded line; stopping."; exit 1 }
    if ($r.Label -eq "line" -and (Test-Path $line)) { Log "line exists; skipping the line run."; continue }
    if (Test-Path $pauseFlag) { Log "paused.flag appeared; stopping before $($r.Label)."; exit 2 }
    # Other jobs may take the memory between runs: wait for it (up to -WaitMinutes), then give up. The free-RAM
    # read and the start happen under the machine-wide launch mutex (released while sleeping), held until
    # the new JVM has grown.
    $need = (HeapMb $r.Heap) + 350 + $FloorMb
    $waitUntil = (Get-Date).AddMinutes($WaitMinutes)
    $waitLogged = $false
    while ($true) {
        if (Test-Path $pauseFlag) { Log "paused.flag appeared before $($r.Label); stopping."; exit 2 }
        $launchMutex = Enter-ExperimentLaunch { Test-Path $pauseFlag }
        if ($null -eq $launchMutex) { continue }
        $free = FreeMb
        if ($free -ge $need) { break }
        Exit-ExperimentLaunch $launchMutex
        if ((Get-Date) -ge $waitUntil) { Log "still only $free MB free (need $need for $($r.Label)); stopping before it."; exit 2 }
        if (-not $waitLogged) { Log "only $free MB free (need $need for $($r.Label)); waiting up to $WaitMinutes min."; $waitLogged = $true }
        Start-Sleep -Seconds 30
    }
    $runLabel = "$tag$($r.Label)"
    $gcLog = "build/pilot-gc/gc-$runLabel.log"
    $jvmArgs = @("-Xms$($r.Heap)", "-Xmx$($r.Heap)", "-XX:+AlwaysPreTouch", "-XX:+UseG1GC",
        "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2", "-XX:+ExitOnOutOfMemoryError") +
        $r.Extra + @("-Xlog:gc:file=${gcLog}:time,uptime", "-Dfile.encoding=UTF-8", "-cp", "$classes;$libs", "main.GcPilot",
        "--label", $runLabel, "--line", $line, "--plies", "$Plies", "--out", $csv, "--agent", $Agent, "--game", "`"$Game`"")
    if ($r.Pilot) { $jvmArgs += $r.Pilot }
    try {
        Log "start ${runLabel}: heap $($r.Heap) $($r.Extra -join ' ') ($free MB free)"
        $p = Start-Process "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
            -RedirectStandardOutput (Join-Path $work "$runLabel.out.log") -RedirectStandardError (Join-Path $work "$runLabel.err.log")
        $null = $p.Handle
        Wait-ProcessGrown $p ([long](0.9 * (HeapMb $r.Heap) * 1MB))
    } finally {
        Exit-ExperimentLaunch $launchMutex
    }
    while (-not $p.WaitForExit(5000)) {
        if (Test-Path $pauseFlag) { Stop-Process -Id $p.Id -Force; Log "paused.flag appeared: killed $($r.Label) (its rows are partial)."; exit 2 }
        $free = FreeMb
        if ($free -lt $FloorMb) { Stop-Process -Id $p.Id -Force; Log "free memory $free MB < ${FloorMb} MB: killed $($r.Label) (its rows are partial)."; exit 2 }
    }
    Log "end $($r.Label): exit $($p.ExitCode)"
    if ($p.ExitCode -ne 0) { $code = 1 }
}
Log "all runs done (exit $code)"
exit $code
