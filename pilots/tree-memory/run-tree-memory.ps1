# Peak live heap of the deferred UCT searches (main.TreeMemoryPilot):
#   1. shrinks the matrix to CPUs 6 and 8 (0x140), freeing CPU 10;
#   2. runs the pilot on CPU 10 (0x400), AboveNormal, with a big heap, one game per deferred search;
#   3. restores the matrix to 0x540.
# One pass per "<seconds>:<game>,<game>" run (CPU seconds per move), each to tree-memory-<seconds>s.csv;
# with a heap too small for the real 5 s, shorter budgets give the growth curve to extrapolate from.
# Default: what the 2026-11-08 07:48 run (stopped early for Risk) did not cover.
# Usage: powershell -ExecutionPolicy Bypass -File pilots\tree-memory\run-tree-memory.ps1 [-Heap 2500m] [-Runs "1:A.lud,B.lud","2:..."]
param(
    [string]$Heap = "2500m",
    # Largest last (Connect Four at 2 s), so a RAM stop loses as little as possible.
    [string[]]$Runs = @("1:Fanorona.lud,International Draughts.lud",
        "2:Reversi.lud,Fanorona.lud,International Draughts.lud,Connect Four.lud")
)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..\..")
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$log = "build\pilot\tree-memory.log"
function Log([string]$m) { $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $m"; Write-Host $line; Add-Content -Path $log -Value $line -Encoding UTF8 }

function Set-MatrixMask([long]$mask) {
    $jvm = Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
        Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' }
    Set-Content -Path "build\logs\matrix.affinity" -Value ("0x{0:X}" -f $mask) -Encoding ASCII
    foreach ($j in @($jvm)) { (Get-Process -Id $j.ProcessId).ProcessorAffinity = [IntPtr]$mask }
    Log ("matrix mask -> 0x{0:X} (JVM {1})" -f $mask, (@($jvm) | ForEach-Object { $_.ProcessId }) -join ',')
}

# Compiled separately: never replace classes under the running matrix JVM.
New-Item -ItemType Directory -Force "build\tree-memory-classes" | Out-Null
& "$jdk\javac.exe" -encoding UTF-8 -nowarn -d "build\tree-memory-classes" -cp "lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" (Get-ChildItem "src\main\*.java").FullName
if ($LASTEXITCODE -ne 0) { throw "Compilation failed" }

Set-MatrixMask 0x140
try {
    foreach ($run in $Runs) {
        $seconds, $gameList = $run -split ':', 2
        $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
        # No ExitOnOutOfMemoryError: the pilot records a game that needs more than the heap and goes on.
        # Game names contain spaces: quote each for the java command line.
        $jvmArgs = @("-Xms256m", "-Xmx$Heap", "-XX:+UseG1GC",
            "-cp", "build\tree-memory-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar",
            "main.TreeMemoryPilot", "--thinking", "$seconds", "--out", "build\pilot\tree-memory-$($seconds)s.csv") +
            @($gameList -split ',' | ForEach-Object { "`"$_`"" })
        $p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
            -RedirectStandardOutput "build\pilot\tree-memory-$stamp.out.log" -RedirectStandardError "build\pilot\tree-memory-$stamp.err.log"
        $p.ProcessorAffinity = [IntPtr][long]0x400
        $p.PriorityClass = "AboveNormal"
        Log "tree-memory pilot ($seconds s/move): PID $($p.Id), CPU 0x400, heap $Heap, log build\pilot\tree-memory-$stamp.out.log"
        $p.WaitForExit()
        Log "tree-memory pilot ($seconds s/move) exited with code $($p.ExitCode)"
    }
}
finally {
    Set-MatrixMask 0x540
}
