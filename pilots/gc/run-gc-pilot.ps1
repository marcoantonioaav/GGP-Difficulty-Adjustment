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
    [string]$CsvName = "gc-pilot.csv"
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
$line = Join-Path $work "line-go.txt"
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
    @{ Label = "move-gc50-tenure1-conc"; Heap = "768m"; Extra = @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1", "-XX:+ExplicitGCInvokesConcurrent"); Pilot = @("--collect-above", "0.50") }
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

New-Item -ItemType Directory -Force $work | Out-Null
if (Test-Path $pauseFlag) { Log "paused.flag exists; not starting."; exit 1 }
if (Test-Path $classes) { Remove-Item (Join-Path $classes "*") -Recurse -Force }
New-Item -ItemType Directory -Force $classes | Out-Null
$sources = @((Get-ChildItem "src\main\*.java").FullName) + @((Join-Path $PSScriptRoot "GcPilot.java"))
& "$jdk\javac.exe" -encoding UTF-8 -nowarn -d $classes -cp $libs $sources
if ($LASTEXITCODE -ne 0) { Log "compilation failed"; exit 1 }
Log "compiled into $classes; mask 0x$('{0:X}' -f $Mask), priority $Priority, $Plies plies"

$code = 0
foreach ($r in $runs) {
    if ($r.Label -ne "line" -and -not (Test-Path $line)) { Log "no recorded line; stopping."; exit 1 }
    if ($r.Label -eq "line" -and (Test-Path $line)) { Log "line exists; skipping the line run."; continue }
    if (Test-Path $pauseFlag) { Log "paused.flag appeared; stopping before $($r.Label)."; exit 2 }
    $free = FreeMb
    $need = (HeapMb $r.Heap) + 350 + $FloorMb
    if ($free -lt $need) { Log "only $free MB free (need $need for $($r.Label)); stopping before it."; exit 2 }
    $gcLog = "build/pilot-gc/gc-$($r.Label).log"
    $jvmArgs = @("-Xms$($r.Heap)", "-Xmx$($r.Heap)", "-XX:+AlwaysPreTouch", "-XX:+UseG1GC",
        "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2", "-XX:+ExitOnOutOfMemoryError") +
        $r.Extra + @("-Xlog:gc:file=${gcLog}:time,uptime", "-Dfile.encoding=UTF-8", "-cp", "$classes;$libs", "main.GcPilot",
        "--label", $r.Label, "--line", $line, "--plies", "$Plies", "--out", $csv, "--game", "Go.lud")
    if ($r.Pilot) { $jvmArgs += $r.Pilot }
    Log "start $($r.Label): heap $($r.Heap) $($r.Extra -join ' ') ($free MB free)"
    $p = Start-Process "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $work "$($r.Label).out.log") -RedirectStandardError (Join-Path $work "$($r.Label).err.log")
    $null = $p.Handle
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
