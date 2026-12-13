# Tests that two launchers of one instance started at the same moment leave exactly one running. Runs a copy
# of run-matrix.ps1 in a temporary folder, under its own instance name, with the compile step replaced by a
# marker and a wait: no JVM, no sampler, and the project's files and running launchers are not touched.
# Usage (it pins itself to CPUs 2-5, at Idle): powershell -NoProfile -ExecutionPolicy Bypass -File launcher-tests\test-simultaneous-starts.ps1 -ProjectDir <project dir> [-Rounds 3]
[CmdletBinding()]
param([Parameter(Mandatory)][string]$ProjectDir, [int]$Rounds = 3)
$ErrorActionPreference = "Stop"
$me = [Diagnostics.Process]::GetCurrentProcess(); $me.ProcessorAffinity = [IntPtr]0x3C; $me.PriorityClass = "Idle"
$id = [guid]::NewGuid().ToString("N").Substring(0, 8)
$root = Join-Path ([IO.Path]::GetTempPath()) "ggp-starts-test-$id"
$name = "startstest-$id"
$failures = 0
New-Item -ItemType Directory $root | Out-Null
try {
    Copy-Item (Join-Path $ProjectDir "experiment-launch.ps1") $root
    $text = [IO.File]::ReadAllText((Join-Path $ProjectDir "run-matrix.ps1"))
    $compile = 'Compile $classesDir $matrixSrc'
    if (($text -split [regex]::Escape($compile)).Count -ne 2) { throw "run-matrix.ps1 no longer has exactly one '$compile'; update this test." }
    $survived = '[IO.File]::WriteAllText((Join-Path $logDir "survived-$PID.txt"), ""); Start-Sleep -Seconds 6; exit 0'
    [IO.File]::WriteAllText((Join-Path $root "run-matrix.ps1"), $text.Replace($compile, $survived))
    for ($round = 1; $round -le $Rounds; $round++) {
        Remove-Item (Join-Path $root "build") -Recurse -Force -ErrorAction SilentlyContinue
        $launchers = 1..2 | ForEach-Object {
            $p = Start-Process powershell.exe -PassThru -WindowStyle Hidden -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$root\run-matrix.ps1`" -Name $name"
            $null = $p.Handle   # else PowerShell 5.1 loses the exit code
            $p
        }
        $ended = @($launchers | Where-Object { $_.WaitForExit(60000) }).Count
        $count = @(Get-ChildItem (Join-Path $root "build\logs") -Filter "survived-*.txt").Count
        $ok = $count -eq 1 -and $ended -eq 2
        if (-not $ok) { $failures++ }
        Write-Output "$(if ($ok) { 'PASS' } else { 'FAIL' }) round ${round}: $count of 2 launchers survived (exit codes $(($launchers | ForEach-Object ExitCode) -join ', '))"
    }
} finally {
    $launchers | Where-Object { $_ -and -not $_.HasExited } | ForEach-Object { Stop-Process -Id $_.Id -Force }
    Remove-Item $root -Recurse -Force -ErrorAction SilentlyContinue
}
Write-Output "$failures failed"
exit $(if ($failures) { 1 } else { 0 })
