# How much a busy SMT sibling slows search per CPU-second:
#   1. shrinks the matrix to CPUs 6 and 8 (0x140), freeing core 5 (CPUs 10 and 11);
#   2. runs main.CoreSpeedBenchmark on CPU 10 while main.SiblingLoad on CPU 11 cycles its duty cycle
#      (both AboveNormal); the level log lets each benchmark row be attributed to a load level;
#   3. restores the matrix to 0x540.
# Usage: powershell -ExecutionPolicy Bypass -File pilots\sibling-load\run-sibling-test.ps1 [-Minutes 40]
param([double]$Minutes = 40)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..\..")
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$log = "build\pilot\sibling-test.log"
function Log([string]$m) { $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m"; Write-Host $line; Add-Content -Path $log -Value $line -Encoding UTF8 }

function Set-MatrixMask([long]$mask) {
    $jvm = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report|--only' }
    Set-Content -Path "build\logs\matrix.affinity" -Value ("0x{0:X}" -f $mask) -Encoding ASCII
    foreach ($j in @($jvm)) { (Get-Process -Id $j.ProcessId).ProcessorAffinity = [IntPtr]$mask }
    Log ("matrix mask -> 0x{0:X} (JVM {1})" -f $mask, (@($jvm) | ForEach-Object { $_.ProcessId }) -join ',')
}

function Start-Pinned([string[]]$jvmArgs, [long]$mask, [string]$name) {
    $p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
        -RedirectStandardOutput "build\pilot\$name.out.log" -RedirectStandardError "build\pilot\$name.err.log"
    $p.ProcessorAffinity = [IntPtr]$mask
    $p.PriorityClass = "AboveNormal"
    Log ("{0}: PID {1}, CPUs 0x{2:X}" -f $name, $p.Id, $mask)
    return $p
}

# Compiled separately: never replace classes under the running matrix JVM.
New-Item -ItemType Directory -Force "build\sibling-test-classes" | Out-Null
& "$jdk\javac.exe" -encoding UTF-8 -nowarn -d "build\sibling-test-classes" -cp "lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" (Get-ChildItem "src\main\*.java").FullName
if ($LASTEXITCODE -ne 0) { throw "Compilation failed" }
$cp = "build\sibling-test-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar"
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"

Set-MatrixMask 0x140
try {
    $load = Start-Pinned @("-Xmx256m", "-cp", $cp, "main.SiblingLoad", "--out", "build\pilot\sibling-levels-$stamp.csv",
        "--levels", "0,40,20,60", "--block-minutes", "5", "--minutes", "$Minutes") 0x800 "sibling-load-$stamp"
    $bench = Start-Pinned @("-Xms256m", "-Xmx1g", "-XX:+UseG1GC", "-XX:ParallelGCThreads=1", "-XX:ConcGCThreads=1",
        "-XX:CICompilerCount=2", "-cp", $cp, "main.CoreSpeedBenchmark", "--label", "cpu10-smt-$stamp",
        "--minutes", "$Minutes", "--out", "build\pilot\sibling-bench-$stamp.csv") 0x400 "sibling-bench-$stamp"
    $bench.WaitForExit()
    $load.WaitForExit(120000) | Out-Null
    if (-not $load.HasExited) { $load.Kill() }
    Log "sibling test finished: build\pilot\sibling-bench-$stamp.csv, build\pilot\sibling-levels-$stamp.csv"
}
finally {
    Set-MatrixMask 0x540
}
