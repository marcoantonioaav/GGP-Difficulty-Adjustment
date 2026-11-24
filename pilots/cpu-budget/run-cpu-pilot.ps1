# Starts the CPU-budget pilot (main.CpuBudgetPilot) under the matrix's conditions:
# same JVM flags, 3 workers, CPUs 0x540 (one per core on cores 3-5), AboveNormal.
# The matrix must be stopped first (it uses the same cores). Stop the pilot with:
#   Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match 'CpuBudgetPilot' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..\..")
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$jvmArgs = @(
    "-Xms256m", "-Xmx1536m",
    "-XX:+UseG1GC",
    "-XX:G1PeriodicGCInterval=30000",
    "-XX:MinHeapFreeRatio=10", "-XX:MaxHeapFreeRatio=30",
    "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2",
    "-XX:+ExitOnOutOfMemoryError",
    "-Dfile.encoding=UTF-8",
    "-cp", "build\cpu-pilot-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar",
    "main.CpuBudgetPilot", "--threads", "3"
) + $args   # extra pilot arguments, e.g. --out/--moves
$p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
    -RedirectStandardOutput "build\pilot\cpu-budget-$stamp.out.log" -RedirectStandardError "build\pilot\cpu-budget-$stamp.err.log"
$p.ProcessorAffinity = [IntPtr][long]0x540
$p.PriorityClass = "AboveNormal"
$p.Refresh()
"CPU-budget pilot JVM PID {0}: CPUs 0x{1:X}, priority {2}, log build\pilot\cpu-budget-{3}.out.log" -f $p.Id, [long]$p.ProcessorAffinity, $p.PriorityClass, $stamp
