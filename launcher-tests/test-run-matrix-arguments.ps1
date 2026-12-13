# Tests run-matrix.ps1's command line: unknown arguments are refused, and every call form the hooks and the
# launcher itself use still works. Runs a copy in a temporary folder that has no Java sources, under its own
# instance name, so a launch always ends at the compile step: no JVM, no sampler, no launch lock, and the
# project's files and running launchers are not touched.
# Usage (it pins itself to CPUs 2-5, at Idle): powershell -NoProfile -ExecutionPolicy Bypass -File launcher-tests\test-run-matrix-arguments.ps1 -ProjectDir <project dir>
param([Parameter(Mandatory)][string]$ProjectDir)
$ErrorActionPreference = "Stop"
$me = [Diagnostics.Process]::GetCurrentProcess(); $me.ProcessorAffinity = [IntPtr]0x3C; $me.PriorityClass = "Idle"
$id = [guid]::NewGuid().ToString("N").Substring(0, 8)
$root = Join-Path ([IO.Path]::GetTempPath()) "ggp-arguments-test-$id"
$name = "argtest-$id"
$logs = Join-Path $root "build\logs"
$failures = 0
function Check([string]$what, [bool]$ok) {
    if ($ok) { Write-Output "PASS $what" } else { Write-Output "FAIL $what"; $script:failures++ }
}
# Runs the copy and returns its exit code; its output goes to $script:output.
function Invoke-Launcher([string[]]$arguments) {
    $ErrorActionPreference = "Continue"   # a refusal writes to stderr
    $global:LASTEXITCODE = $null
    $script:output = (& powershell.exe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root "run-matrix.ps1") @arguments 2>&1 | Out-String)
    return $LASTEXITCODE
}
function Reset-Copy {
    Remove-Item (Join-Path $root "build") -Recurse -Force -ErrorAction SilentlyContinue
}
# A detached launch of the copy gets past its argument handling when it removes a stale stop file, its last
# step before compiling. Returns $true when that happened and the launcher then exited.
function Test-DetachedLaunch([string[]]$extra) {
    Reset-Copy
    New-Item -ItemType Directory -Force $logs | Out-Null
    Set-Content (Join-Path $logs "$name.affinity") "0x3C" -Encoding ASCII
    $stop = Join-Path $logs "$name.stop"
    Set-Content $stop "stale" -Encoding ASCII
    $code = Invoke-Launcher (@("-Detach", "-Name", $name, "-Priority", "AboveNormal") + $extra)
    if ($code -ne 0 -or $output -notmatch 'Detached launcher started, PID (\d+)') { return $false }
    $child = [int]$matches[1]
    $deadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $deadline -and (Get-Process -Id $child -ErrorAction SilentlyContinue)) { Start-Sleep -Milliseconds 300 }
    return -not (Test-Path $stop) -and -not (Get-Process -Id $child -ErrorAction SilentlyContinue)
}
New-Item -ItemType Directory $root | Out-Null
try {
    Copy-Item (Join-Path $ProjectDir "run-matrix.ps1"), (Join-Path $ProjectDir "experiment-launch.ps1") $root
    foreach ($bad in "--help", "-Stauts", "help") {
        Reset-Copy
        $code = Invoke-Launcher @("-Name", $name, $bad)
        # The body's first step creates build\, so its absence shows that nothing ran.
        Check "'$bad' is refused before anything runs" ($code -ne 0 -and -not (Test-Path (Join-Path $root "build")))
    }
    foreach ($mode in "-Status", "-Report") {
        Reset-Copy
        $null = Invoke-Launcher @("-Name", $name, $mode)
        Check "$mode reaches its own compile step" (Test-Path (Join-Path $root "build\status-classes"))
    }
    Reset-Copy
    $code = Invoke-Launcher @("-Name", $name, "-Stop")   # pause.ps1's call
    Check "-Stop with nothing running exits 0 and marks the instance paused" ($code -eq 0 -and
        (Test-Path (Join-Path $logs "$name.paused")) -and -not (Test-Path (Join-Path $logs "$name.stop")))
    # resume.ps1's calls, and through them the launcher's own detached re-launch.
    Check "-Detach as resume.ps1 starts the main matrix" (Test-DetachedLaunch @("-Heap", "768m"))
    Check "-Detach as resume.ps1 starts big-trees (-Only with spaces)" (Test-DetachedLaunch @(
        "-Only", "UCT:Reversi.lud,UCT:International Draughts.lud,UCT:Fanorona.lud,UCT:English Draughts.lud", "-Heap", "2048m"))
} finally {
    Remove-Item $root -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Output "$failures failure(s)"
exit $failures
