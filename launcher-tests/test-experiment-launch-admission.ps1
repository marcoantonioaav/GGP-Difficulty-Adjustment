# Tests experiment-launch.ps1's launch-admission wrappers against an isolated admission folder and paused
# flag (LAUNCH_ADMISSION_DIR / LAUNCH_ADMISSION_PAUSED_FLAG), never the real ones. Starts no JVM.
# Usage (pinned off core 0, at Idle): powershell -NoProfile -ExecutionPolicy Bypass -File launcher-tests\test-experiment-launch-admission.ps1 -ProjectDir <project dir>
param([Parameter(Mandatory)][string]$ProjectDir)
$ErrorActionPreference = "Stop"
$root = Join-Path ([IO.Path]::GetTempPath()) ("ggp-admission-test-" + [guid]::NewGuid().ToString("N").Substring(0, 8))
$adm = Join-Path $root "admission"
New-Item -ItemType Directory -Force -Path (Join-Path $adm "waiting"), (Join-Path $adm "holds") | Out-Null
Copy-Item "D:\Projetos\Session Management\admission\lanes.json" (Join-Path $adm "lanes.json")
$env:LAUNCH_ADMISSION_DIR = $adm
$env:LAUNCH_ADMISSION_PAUSED_FLAG = Join-Path $root "paused.flag"
$failures = 0
function Check([string]$what, [bool]$ok) {
    if ($ok) { Write-Output "PASS $what" } else { Write-Output "FAIL $what"; $script:failures++ }
}
function Write-Entry([string]$lane, [int]$n) {
    $ticks = [long](Get-Process -Id $PID).StartTime.ToFileTimeUtc()
    $now = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ss.ffffffzzz")
    $e = [ordered]@{ lane = $lane; name = "fake-$lane"; queue = $null; pid = $PID; started = $ticks
        declared_peak_gb = 3.3; expected_minutes = 200; since = $now; heartbeat = $now }
    $path = Join-Path $adm "waiting\$lane-$PID-$n.json"
    [IO.File]::WriteAllText($path, ($e | ConvertTo-Json -Compress), (New-Object Text.UTF8Encoding($false)))
    return $path
}
try {
    . (Join-Path $ProjectDir "experiment-launch.ps1")
    Check "library loads" ($null -eq $launchAdmissionUnavailable -and $null -eq $launchAdmissionError)

    $t = New-LaunchAdmission -Lane matrix -Name "ggp-difficulty-matrix-test" -DeclaredPeakGb 1.09 -ExpectedMinutes 10080
    Check "ticket created for this process" ($null -ne $t -and $t.FileName -like "matrix-$PID-*.json")
    $own = Join-Path $adm "waiting\$($t.FileName)"

    Check "empty list admits" ($null -eq (Test-LaunchAdmission $t))

    $risk = Write-Entry "risk" 999
    $r = Test-LaunchAdmission $t
    Check "a waiting higher-ranked lane (risk) refuses" ($r -match 'risk')
    Set-LaunchAdmissionWaiting $t
    Check "refusal writes the waiting entry" (Test-Path $own)
    $since1 = ([IO.File]::ReadAllText($own) | ConvertFrom-Json).since
    Start-Sleep -Milliseconds 50
    Set-LaunchAdmissionWaiting $t
    Check "a retry keeps the same entry and since" ((([IO.File]::ReadAllText($own) | ConvertFrom-Json).since) -eq $since1)
    Remove-Item $risk

    $tem = Write-Entry "tem" 998
    Check "a waiting lower-ranked lane (tem) does not refuse" ($null -eq (Test-LaunchAdmission $t))
    Remove-Item $tem

    Clear-LaunchAdmission $t
    Check "clear removes the entry" (-not (Test-Path $own))

    Set-LaunchAdmissionWaiting $t
    New-Item -ItemType File -Path $env:LAUNCH_ADMISSION_PAUSED_FLAG | Out-Null
    Check "pause refuses" ($null -ne (Test-LaunchAdmission $t))
    Set-LaunchAdmissionWaiting $t
    Check "while paused the waiting entry is removed" (-not (Test-Path $own))
    Remove-Item $env:LAUNCH_ADMISSION_PAUSED_FLAG

    $short = New-LaunchAdmission -Lane matrix -Name "short" -DeclaredPeakGb 0.5 -ExpectedMinutes 5
    $risk = Write-Entry "risk" 997
    Check "a job of 5 min may backfill past a risk waiter" ($null -eq (Test-LaunchAdmission $short))
    Remove-Item $risk

    Check "null ticket is a no-op that admits" ($null -eq (Test-LaunchAdmission $null))
    Clear-LaunchAdmission $null; Set-LaunchAdmissionWaiting $null
    Check "no errors recorded so far" ($null -eq $launchAdmissionError)

    # A broken library path: admission is off, launches go on, the error is reported once.
    $copy = Join-Path $root "experiment-launch-broken.ps1"
    (Get-Content (Join-Path $ProjectDir "experiment-launch.ps1") -Raw).Replace(
        'D:\Projetos\Session Management\admission\launch-admission.ps1', (Join-Path $root "missing.ps1")) |
        Set-Content -Path $copy -Encoding UTF8
    . $copy
    Check "missing library: unavailable is set" ($launchAdmissionUnavailable -match 'could not load')
    Check "missing library: error is reported" ($launchAdmissionError -match 'could not load')
    $t2 = New-LaunchAdmission -Lane matrix -Name "x" -DeclaredPeakGb 1 -ExpectedMinutes 100
    Check "missing library: no ticket, check admits" ($null -eq $t2 -and $null -eq (Test-LaunchAdmission $t2))
} finally {
    Remove-Item -Recurse -Force $root -ErrorAction SilentlyContinue
}
# run-matrix.ps1 must still parse, and refuse unknown arguments instead of starting a matrix.
$tokens = $null; $errors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile((Join-Path $ProjectDir "run-matrix.ps1"), [ref]$tokens, [ref]$errors)
Check "run-matrix.ps1 parses" ($errors.Count -eq 0)
Check "run-matrix.ps1 refuses unknown arguments" (@($ast.ParamBlock.Attributes.TypeName.Name) -contains "CmdletBinding")
Write-Output "$failures failure(s)"
exit $failures
