# Two-game pilot (see TwoGamePilot.java): for every search of the main matrix, its speed per CPU-second
# alone and beside a second game in the same 768 MB JVM, with the main matrix's JVM flags.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File pilots\two-games\run-two-games.ps1 -Mask 0x500 [-Positions 12] [-Only "UCT:Go.lud,..."]
#
# Run it only in a window the machine coordinator agreed, with the matrix stopped: it uses the matrix's
# CPUs and takes its place in RAM. One JVM at a time, each registered in the running-jobs registry. The
# second game is UCT Go (big trees, high allocation), or Minimax Go beside the large-tree searches, which
# the matrix never pairs with each other. Refuses to start while paused.flag exists and kills the JVM if it
# appears, if free RAM falls under $KillBelowMb or past $MaxMinutes. While a JVM runs, this script moves itself to
# 0x3C at Idle, so its checks don't disturb the CPUs being measured. Analyse with analyse-two-games.py.
param(
    [Parameter(Mandatory = $true)][long]$Mask,
    [ValidateSet("Normal", "AboveNormal")][string]$Priority = "AboveNormal",   # the matrix's
    [int]$Positions = 12,
    [int]$Plies = 60,
    [string]$Only = "",
    [int]$FloorMb = 2600,        # free RAM left after the JVM's declared memory, i.e. at least 3.6 GB free before it
    [int]$KillBelowMb = 1843,    # free RAM under which the running JVM is stopped (1.8 GB)
    [int]$MaxMinutes = 90,       # no JVM runs past this; a search cut short has partial rows
    [int]$WaitMinutes = 5
)
$ErrorActionPreference = "Stop"
$root = Split-Path (Split-Path $PSScriptRoot -Parent) -Parent
Set-Location $root
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$pauseFlag = "D:\Projetos\Session Management\paused.flag"
$work = Join-Path $root "build\pilot-two-games"
$classes = Join-Path $work "classes"
$libs = "lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar"
$csv = "build\pilot-two-games\two-games.csv"
$heapMb = 768
$declaredMb = $heapMb + 350
$largeTree = @("UCT:Go.lud", "UCT:Chess.lud")   # keep in step with ExperimentMatrix.LARGE_TREE_SEARCHES
$searches = @(
    "UCT:Go.lud", "UCT:Chess.lud", "UCT:Shogi.lud", "UCT:Xiangqi.lud",
    "MINIMAX:Go.lud", "MINIMAX:Chess.lud", "MINIMAX:Shogi.lud", "MINIMAX:Xiangqi.lud",
    "MINIMAX:International Draughts.lud", "MINIMAX:English Draughts.lud", "MINIMAX:Fanorona.lud",
    "MINIMAX:Reversi.lud", "MINIMAX:Connect Four.lud")
if ($Only) {
    $wanted = @($Only -split ',' | ForEach-Object { $_.Trim() })
    $unknown = @($wanted | Where-Object { $searches -notcontains $_ })
    if ($unknown.Count -gt 0) { throw "not a main-matrix search: $($unknown -join ', ')" }
    $searches = $wanted
}
function Log([string]$m) { $l = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m"; Write-Host $l; Add-Content (Join-Path $work "runner.log") $l }
function FreeMb { [int](Get-Counter '\Memory\Available MBytes').CounterSamples[0].CookedValue }
. (Join-Path $root "experiment-launch.ps1")

# Never beside the matrix: same CPUs, and it would spoil both measurements.
if (@(Get-CimInstance Win32_Process -Filter "Name like 'java%.exe'" | Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' }).Count -gt 0) {
    throw "a matrix JVM is running; stop it first (run-matrix.ps1 -Stop)"
}
New-Item -ItemType Directory -Force $work | Out-Null
if (Test-Path $pauseFlag) { Log "paused.flag exists; not starting."; exit 1 }
$me = [Diagnostics.Process]::GetCurrentProcess()
$deadline = (Get-Date).AddMinutes($MaxMinutes)
function Use-TestCpus { $me.ProcessorAffinity = [IntPtr]$Mask; $me.PriorityClass = $Priority }   # for what it starts
function Use-QuietCpus { $me.ProcessorAffinity = [IntPtr]0x3C; $me.PriorityClass = "Idle" }
Use-TestCpus
if (Test-Path $classes) { Remove-Item (Join-Path $classes "*") -Recurse -Force }
New-Item -ItemType Directory -Force $classes | Out-Null
$sources = @((Get-ChildItem "src\main\*.java").FullName) + @((Get-ChildItem "pilots\gc\SearchWork.java").FullName) + @((Join-Path $PSScriptRoot "TwoGamePilot.java"))
& "$jdk\javac.exe" -J-Xmx256m -encoding UTF-8 -nowarn -d $classes -cp $libs $sources
if ($LASTEXITCODE -ne 0) { Log "compilation failed"; exit 1 }
Log "mask 0x$('{0:X}' -f $Mask), priority $Priority, $Positions positions, searches: $($searches -join '; ')"

foreach ($search in $searches) {
    $agent, $game = $search -split ':', 2
    $load = if ($largeTree -contains $search) { "MINIMAX:Go.lud" } else { "UCT:Go.lud" }
    $tag = "$($agent.ToLower())-$(($game -replace '\.lud$', '' -replace '[^A-Za-z0-9]+', '-').ToLower())"
    $need = $declaredMb + $FloorMb
    if ((Get-Date) -ge $deadline) { Log "time limit reached before $search."; exit 2 }
    $waitUntil = (Get-Date).AddMinutes($WaitMinutes)
    while ($true) {
        $launchMutex = Enter-ExperimentLaunch { Test-Path $pauseFlag }
        if ($null -eq $launchMutex) { Log "paused.flag appeared; stopping."; exit 2 }
        if (Test-Path $pauseFlag) { Exit-ExperimentLaunch $launchMutex; Log "paused.flag appeared; stopping."; exit 2 }
        $free = FreeMb
        $reserve = [double](Get-RegisteredJobsReserve).ReserveMb
        if ($free - $reserve -ge $need) { break }
        Exit-ExperimentLaunch $launchMutex
        if ((Get-Date) -ge $waitUntil) { Log "only $free MB free, $reserve reserved (need $need); stopping before $search."; exit 2 }
        Start-Sleep -Seconds 20
    }
    $jvmArgs = @("-Xms${heapMb}m", "-Xmx${heapMb}m", "-XX:+AlwaysPreTouch", "-XX:+UseG1GC",
        "-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1",
        "-Dmatrix.moveBoundaryGc=0.50", "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2",
        "-XX:+ExitOnOutOfMemoryError", "-Xlog:gc:file=build/pilot-two-games/gc-$tag.log:time,uptime",
        "-Dfile.encoding=UTF-8", "-cp", "$classes;$libs", "main.TwoGamePilot",
        "--agent", $agent, "--game", "`"$game`"", "--load", "`"$load`"",
        "--line", "build\pilot-two-games\line-$tag.txt", "--out", $csv,
        "--positions", "$Positions", "--plies", "$Plies")
    $ticks = $null
    try {
        Log "start ${tag} beside ${load} ($free MB free)"
        Use-TestCpus
        $p = Start-Process "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
            -RedirectStandardOutput (Join-Path $work "$tag.out.log") -RedirectStandardError (Join-Path $work "$tag.err.log")
        $null = $p.Handle
        Use-QuietCpus
        $ticks = Get-ProcessStartTicks $p.Id
        $null = Register-RunningJob $p ($declaredMb / 1024.0) "GGP two-game pilot, $tag"
        Wait-ProcessGrown $p ([long](0.9 * $heapMb * 1MB))
    } finally {
        Exit-ExperimentLaunch $launchMutex
    }
    try {
        while (-not $p.WaitForExit(5000)) {
            $free = FreeMb
            if ((Test-Path $pauseFlag) -or $free -lt $KillBelowMb -or (Get-Date) -ge $deadline) {
                Stop-Process -Id $p.Id -Force
                Log "killed $tag (paused.flag, free memory $free MB or the time limit): its rows are partial."
                exit 2
            }
        }
    } finally {
        if ($null -ne $ticks) { Unregister-RunningJob $p.Id $ticks }
    }
    Log "end ${tag}: exit $($p.ExitCode)"
    if ($p.ExitCode -ne 0) { exit 1 }
}
Log "all searches done"
exit 0
