# Resumes unfinished experiment work after a reboot / power cut.
# Run at logon by the scheduled task "GGP-Difficulty-Resume" (remove it when the
# experiments are done:  Unregister-ScheduledTask -TaskName GGP-Difficulty-Resume -Confirm:$false).
#
# 1. Game-length pilot: resumed until build\pilot\pilot.done exists.
# 2. Experiment matrix: resumed only after it has been enabled
#    (build\logs\matrix.enabled) and until build\logs\matrix.done exists;
#    not while it is paused (build\logs\matrix.paused, written by run-matrix.ps1 -Stop).
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$log = Join-Path $PSScriptRoot "build\resume.log"
New-Item -ItemType Directory -Force (Split-Path $log) | Out-Null
function Log([string]$m) { Add-Content -Path $log -Value "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m" -Encoding UTF8 }

function Running([string]$pattern) {
    @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='cmd.exe' OR Name='powershell.exe'" |
        Where-Object { $_.CommandLine -match $pattern -and $_.ProcessId -ne $PID }).Count -gt 0
}

if (-not (Test-Path "build\pilot\pilot.done")) {
    if (Running 'GameLengthPilot|run-pilot\.cmd') { Log "pilot already running"; exit 0 }
    $cmd = Join-Path $PSScriptRoot "pilots\step-caps\run-pilot.cmd"
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "cmd.exe /c `"$cmd`""; CurrentDirectory = $PSScriptRoot }
    Log "pilot resumed (WMI $($r.ReturnValue))"
    # Raise the pilot JVM to High priority once it is up.
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Seconds 2
        $j = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match 'GameLengthPilot' }
        if ($j) { $j | ForEach-Object { (Get-Process -Id $_.ProcessId).PriorityClass = 'High' }; Log "pilot JVM priority High"; break }
    }
    exit 0
}

# Near-best game-length benchmark: resumed once started (benchmark.enabled) until done.
if ((Test-Path "build\pilot\benchmark.enabled") -and -not (Test-Path "build\pilot\benchmark.done")) {
    if (Running 'ProgressPilot|run-benchmark\.cmd') { Log "benchmark already running"; exit 0 }
    $cmd = Join-Path $PSScriptRoot "pilots\step-caps\run-benchmark.cmd"
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "cmd.exe /c `"$cmd`""; CurrentDirectory = $PSScriptRoot }
    Log "benchmark resumed (WMI $($r.ReturnValue))"
    exit 0
}

# Validation of the official draw rules: resumed once started until done.
if ((Test-Path "build\pilot\draw-rules.enabled") -and -not (Test-Path "build\pilot\draw-rules.done")) {
    if (Running 'DrawRulesPilot|run-draw-rules\.cmd') { Log "draw-rules pilot already running"; exit 0 }
    $cmd = Join-Path $PSScriptRoot "pilots\step-caps\run-draw-rules.cmd"
    $r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "cmd.exe /c `"$cmd`""; CurrentDirectory = $PSScriptRoot }
    Log "draw-rules pilot resumed (WMI $($r.ReturnValue))"
    exit 0
}

if ((Test-Path "build\logs\matrix.enabled") -and -not (Test-Path "build\logs\matrix.done")) {
    if (Test-Path "build\logs\matrix.paused") { Log "matrix paused by run-matrix.ps1 -Stop; not resumed"; exit 0 }
    # Machine-wide pause (D:\Projetos\Session Management\pause-all.ps1): resume-all.ps1 restarts it.
    if (Test-Path "D:\Projetos\Session Management\paused.flag") { Log "machine-wide pause (paused.flag); not resumed"; exit 0 }
    # Every run-matrix.ps1 instance (main matrix, big-trees, ...) with its current settings, as the
    # machine-wide resume does; instances stopped on purpose or finished are skipped.
    $global:LASTEXITCODE = $null   # never a stale code if resume.ps1 does not run (pitfall 2026-11-15)
    $output = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "experiment-hooks\resume.ps1") -AtLogon
    $code = if ($null -eq $LASTEXITCODE) { 1 } else { $LASTEXITCODE }
    Log "matrix instances resumed (resume.ps1 exit $code): $($output -join ' | ')"
    # Passed through (pitfall: a wrapper without an explicit exit code reports 0 whatever its child returned).
    exit $code
}

Log "nothing to resume"
