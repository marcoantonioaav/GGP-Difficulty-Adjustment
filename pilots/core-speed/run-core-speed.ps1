# One window of the CCX0-vs-CCX1 search-speed test (main.CoreSpeedBenchmark):
#   1. shrinks the matrix to CPUs 6 and 8 (0x140), freeing CPU 10 as the CCX1 reference;
#   2. runs the benchmark at once on CPU 4 (CCX0, candidate) and CPU 10 (CCX1, reference),
#      siblings 5 and 11 empty, AboveNormal, identical workload;
#   3. restores the matrix to 0x540.
# Usage: powershell -ExecutionPolicy Bypass -File pilots\core-speed\run-core-speed.ps1 -Window w1 [-Minutes 50]
param([Parameter(Mandatory = $true)][string]$Window, [double]$Minutes = 50)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..\..")
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$log = "build\pilot\core-speed.log"
function Log([string]$m) { $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m"; Write-Host $line; Add-Content -Path $log -Value $line -Encoding UTF8 }

function Set-MatrixMask([long]$mask) {
    $jvm = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' }
    Set-Content -Path "build\logs\matrix.affinity" -Value ("0x{0:X}" -f $mask) -Encoding ASCII
    foreach ($j in @($jvm)) { (Get-Process -Id $j.ProcessId).ProcessorAffinity = [IntPtr]$mask }
    Log ("matrix mask -> 0x{0:X} (JVM {1})" -f $mask, (@($jvm) | ForEach-Object { $_.ProcessId }) -join ',')
}

Set-MatrixMask 0x140
try {
    $procs = @()
    foreach ($core in @(@{ Label = "ccx0-cpu4-$Window"; Mask = 0x10 }, @{ Label = "ccx1-cpu10-$Window"; Mask = 0x400 })) {
        $out = "build\pilot\core-speed-$($core.Label).csv"
        $jvmArgs = @("-Xms256m", "-Xmx1g", "-XX:+UseG1GC", "-XX:ParallelGCThreads=1", "-XX:ConcGCThreads=1",
            "-XX:CICompilerCount=2", "-cp", "build\classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar",
            "main.CoreSpeedBenchmark", "--label", $core.Label, "--minutes", "$Minutes", "--out", $out)
        $p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
            -RedirectStandardOutput "build\pilot\core-speed-$($core.Label).out.log" `
            -RedirectStandardError "build\pilot\core-speed-$($core.Label).err.log"
        $p.ProcessorAffinity = [IntPtr][long]$core.Mask
        $p.PriorityClass = "AboveNormal"
        Log ("benchmark {0}: PID {1}, CPUs 0x{2:X}, {3} min" -f $core.Label, $p.Id, $core.Mask, $Minutes)
        $procs += $p
    }
    foreach ($p in $procs) { $p.WaitForExit() }
    Log "window $Window finished"
}
finally {
    Set-MatrixMask 0x540
}
