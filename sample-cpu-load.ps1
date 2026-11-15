# Logs CPU load every 5 s to build\logs\cpu-load.csv, one row per interval (epoch_ms = its end):
#   epoch_ms, cpu0..cpuN (% busy), user0..userN (% user time), kernel0..kernelN (% privileged time),
#   experiment_cpus (CPUs used by the ExperimentMatrix JVMs, all instances)
# The matrix uses the % busy columns to replay games whose SMT siblings were busy (main.CoreLoadMonitor);
# the rest is for tracking. Started (once) by run-matrix.ps1, which also restarts it if it dies;
# pinned to core 3 (CPUs 6-7), which the matrix keeps empty since 2026-11-08; it uses almost no CPU.
# A failed sample is logged to build\logs\cpu-load-errors.log and skipped (the 2026-11-09 02:46
# version stopped on its first counter error). Stop it when the experiments are done.
param([string]$Out = "build\logs\cpu-load.csv", [int]$IntervalSeconds = 5)
Set-Location $PSScriptRoot
$errorLog = "build\logs\cpu-load-errors.log"
$cpus = [Environment]::ProcessorCount
$range = 0..($cpus - 1)
if (-not (Test-Path $Out)) {
    $header = @("epoch_ms") + ($range | ForEach-Object { "cpu$_" }) + ($range | ForEach-Object { "user$_" }) +
        ($range | ForEach-Object { "kernel$_" }) + @("experiment_cpus")
    Set-Content -Path $Out -Value ($header -join ",") -Encoding ASCII
}
$invariant = [Globalization.CultureInfo]::InvariantCulture

# CPU time of the experiment JVMs; their PIDs are looked up again every minute.
$jvmPids = @(); $pidsAt = [DateTime]::MinValue; $lastCpu = @{}
function Get-ExperimentCpuSeconds {
    if (((Get-Date) - $script:pidsAt).TotalSeconds -ge 60) {
        $script:jvmPids = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
            Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' } |
            ForEach-Object { $_.ProcessId })
        $script:pidsAt = Get-Date
    }
    $delta = 0.0
    foreach ($id in $script:jvmPids) {
        $p = Get-Process -Id $id -ErrorAction SilentlyContinue
        if (-not $p) { continue }
        $now = $p.TotalProcessorTime.TotalSeconds
        if ($script:lastCpu.ContainsKey($id)) { $delta += $now - $script:lastCpu[$id] }
        $script:lastCpu[$id] = $now
    }
    return $delta
}

# Another process can hold the log open for a moment (2026-11-11: two rows lost to "being used by
# another process"; no experiment script opens it that way, so likely the Search indexer or Defender).
# Retry for ~2 s; rows that still can't be written stay queued for the next interval. On a blocked
# write, the processes holding the file (Windows Restart Manager) go to the error log.
Add-Type -TypeDefinition @"
using System; using System.Runtime.InteropServices; using System.Collections.Generic;
public static class FileHolders {
    [StructLayout(LayoutKind.Sequential)] struct UniqueProcess { public int Pid; public System.Runtime.InteropServices.ComTypes.FILETIME Start; }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] struct ProcessInfo {
        public UniqueProcess Process;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string AppName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string ServiceName;
        public int AppType; public uint AppStatus; public uint TSSessionId; [MarshalAs(UnmanagedType.Bool)] public bool Restartable; }
    [DllImport("rstrtmgr.dll", CharSet = CharSet.Unicode)] static extern int RmStartSession(out uint h, int flags, string key);
    [DllImport("rstrtmgr.dll")] static extern int RmEndSession(uint h);
    [DllImport("rstrtmgr.dll", CharSet = CharSet.Unicode)] static extern int RmRegisterResources(uint h, uint nFiles, string[] files, uint nApps, IntPtr apps, uint nServices, string[] services);
    [DllImport("rstrtmgr.dll")] static extern int RmGetList(uint h, out uint needed, ref uint count, [In, Out] ProcessInfo[] list, ref uint reasons);
    public static string Describe(string path) {
        uint h; if (RmStartSession(out h, 0, Guid.NewGuid().ToString()) != 0) return "?";
        try {
            if (RmRegisterResources(h, 1, new[] { path }, 0, IntPtr.Zero, 0, null) != 0) return "?";
            uint needed, count = 0, reasons = 0; ProcessInfo[] list = null;
            int rc = RmGetList(h, out needed, ref count, null, ref reasons);
            if (rc == 234) { list = new ProcessInfo[needed]; count = needed; rc = RmGetList(h, out needed, ref count, list, ref reasons); }
            if (rc != 0) return "? (RmGetList " + rc + ")";
            var names = new List<string>();
            for (int i = 0; i < count; i++) names.Add(list[i].AppName + " (PID " + list[i].Process.Pid + ")");
            return names.Count > 0 ? string.Join(", ", names) : "none found";
        } finally { RmEndSession(h); }
    }
}
"@
$outPath = (Resolve-Path $Out).Path
$pending = New-Object System.Collections.Generic.List[string]
function Write-PendingRows {
    $lastError = $null
    for ($try = 0; $try -lt 10; $try++) {
        try {
            Add-Content -Path $Out -Value $script:pending.ToArray() -Encoding ASCII -ErrorAction Stop
            if ($try -gt 0) { try { Add-Content -Path $errorLog -Value "$(Get-Date -Format s) write blocked, written after $try retries; held by: $holders" -Encoding UTF8 } catch {} }
            $script:pending.Clear()
            return
        }
        catch {
            $lastError = $_.Exception.Message
            if ($try -eq 0) { $holders = try { [FileHolders]::Describe($script:outPath) } catch { "?" } }
            Start-Sleep -Milliseconds 200
        }
    }
    throw "$($script:pending.Count) row(s) queued, not yet written: $lastError; held by: $holders"
}

$counters = '\Processor(*)\% Processor Time', '\Processor(*)\% User Time', '\Processor(*)\% Privileged Time'
$lastTime = $null
while ($true) {
    try {
        # One interval per call (a continuous stream ends on its first error).
        $sample = Get-Counter -Counter $counters -SampleInterval $IntervalSeconds -MaxSamples 1 -ErrorAction Stop
        $busy = @{}; $user = @{}; $kernel = @{}
        foreach ($s in $sample.CounterSamples) {
            if ($s.Path -match '% user time') { $user[$s.InstanceName] = $s.CookedValue }
            elseif ($s.Path -match '% privileged time') { $kernel[$s.InstanceName] = $s.CookedValue }
            else { $busy[$s.InstanceName] = $s.CookedValue }
        }
        $jvmSeconds = Get-ExperimentCpuSeconds
        $elapsed = if ($lastTime) { ($sample.Timestamp - $lastTime).TotalSeconds } else { $IntervalSeconds }
        $lastTime = $sample.Timestamp
        $values = @([DateTimeOffset]::new($sample.Timestamp).ToUnixTimeMilliseconds()) +
            ($range | ForEach-Object { [string]::Format($invariant, "{0:F1}", $busy["$_"]) }) +
            ($range | ForEach-Object { [string]::Format($invariant, "{0:F1}", $user["$_"]) }) +
            ($range | ForEach-Object { [string]::Format($invariant, "{0:F1}", $kernel["$_"]) }) +
            @([string]::Format($invariant, "{0:F2}", $jvmSeconds / [Math]::Max(0.001, $elapsed)))
        $pending.Add($values -join ",")
        Write-PendingRows
    }
    catch {
        try { Add-Content -Path $errorLog -Value "$(Get-Date -Format s) $($_.Exception.Message)" -Encoding UTF8 } catch {}
        Start-Sleep -Seconds 1
    }
}
