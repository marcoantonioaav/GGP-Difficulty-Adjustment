# Tests, with dummy processes and dummy files only, whether a scheduled task that runs without a sign-in (logon
# type S4U, no stored password) can start the matrix with ordinary rights, and whether the signed-in session can
# see, re-pin and stop what it started.
#
# Windows gives such a task administrator rights even with RunLevel Limited (test of 2026-12-13 14:03). So the
# task runs only C:\Windows\System32\runas.exe /trustlevel:0x20000, which starts our script with reduced rights:
# nothing that an ordinary program can edit runs as administrator. Two variants, one after the other:
#   A  runas /trustlevel; the launcher is started through WMI, as run-matrix.ps1 -Detach does
#   B  the same with /machine:amd64; the launcher is started as a plain child process
# If the script or the launcher does not have reduced rights, that variant stops there: no java process.
#
# Run it once from an ordinary (not administrator) PowerShell; Windows asks for administrator rights once:
#   powershell -NoProfile -ExecutionPolicy Bypass -File launcher-tests\test-start-without-sign-in.ps1
# The administrator part registers, starts and removes the task "GGP-Startup-Test" (no trigger) for each variant
# and stops any dummy left over, found by the PIDs they recorded. The running matrix and its logon task are only
# read. Results: build\startup-test\results-<time>.txt.
# -DryRun starts runas directly, without the task or administrator rights: only the session-0 checks then fail.
[CmdletBinding()]
param([switch]$DryRun, [ValidateSet("Main", "Register", "Worker", "Launcher")][string]$Role = "Main",
    [string]$Dir = "", [string]$Account = "", [ValidateSet("Wmi", "Child")][string]$Via = "Wmi")
$ErrorActionPreference = "Stop"
$me = [Diagnostics.Process]::GetCurrentProcess(); $me.ProcessorAffinity = [IntPtr]0x3C; $me.PriorityClass = "Idle"
$self = $PSCommandPath
$project = Split-Path $PSScriptRoot -Parent
$sessionManagement = "D:\Projetos\Session Management"
$task = "GGP-Startup-Test"
$system32 = "C:\Windows\System32"
$powershell = "$system32\WindowsPowerShell\v1.0\powershell.exe"
$java = "C:\Program Files\Java\jdk-17.0.1\bin\java.exe"
$lockRounds = 5
$variants = @(
    @{ Name = "A"; Options = "/trustlevel:0x20000"; Via = "Wmi" }
    @{ Name = "B"; Options = "/machine:amd64 /trustlevel:0x20000"; Via = "Child" }
)

# ---- Shared by the roles. They talk through small files in $Dir.
function Wait-For([string]$file, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) { if (Test-Path (Join-Path $Dir $file)) { return $true }; Start-Sleep -Milliseconds 300 }
    return $false
}
# Written under another name first, so a reader never sees half a file.
function Write-Part([string]$file, [string]$text) {
    $path = Join-Path $Dir $file
    [IO.File]::WriteAllText("$path.tmp", $text); Move-Item "$path.tmp" $path -Force
}
function Read-Part([string]$file) { [IO.File]::ReadAllText((Join-Path $Dir $file)) }
function Read-PartOr([string]$file, [string]$otherwise) { try { Read-Part $file } catch { $otherwise } }
# Start time through WMI: readable from both sessions, whatever the process's rights are.
function Get-StartTicks([int]$id) {
    $p = Get-CimInstance Win32_Process -Filter "ProcessId=$id"
    if ($p) { $p.CreationDate.ToFileTimeUtc() } else { $null }
}
function Write-Pid([string]$name, [int]$id) { Write-Part "pid-$name.txt" "$id $(Get-StartTicks $id)" }
# The recorded processes of one variant that still run (same PID and start time).
function Get-Survivors {
    foreach ($file in @(Get-ChildItem $Dir -Filter "pid-*.txt")) {
        $id, $ticks = [IO.File]::ReadAllText($file.FullName) -split ' '
        if ($ticks -and (Get-StartTicks $id) -eq [long]$ticks) { [pscustomobject]@{ Name = $file.BaseName -replace '^pid-'; Id = [int]$id } }
    }
}
function Get-Token {
    $id = [Security.Principal.WindowsIdentity]::GetCurrent()
    $groups = @(& "$system32\whoami.exe" /groups /fo csv /nh | ConvertFrom-Csv -Header Name, Type, Id, Attributes | ForEach-Object Id)
    $privileges = @(& "$system32\whoami.exe" /priv /fo csv /nh | ConvertFrom-Csv -Header Name, Description, State | ForEach-Object Name)
    $admins = if (@($id.Groups | ForEach-Object Value) -contains "S-1-5-32-544") { "enabled" } elseif ($groups -contains "S-1-5-32-544") { "deny-only" } else { "absent" }
    $integrity = @($groups | Where-Object { $_ -like "S-1-16-*" }) -join ","
    [ordered]@{ session = $me.SessionId; integrity = $integrity; admins = $admins
        reduced = ($integrity -eq "S-1-16-8192" -and $admins -ne "enabled"); owner = "$($id.Owner)"
        groups = $groups -join " "; privileges = $privileges -join " " }
}
function Format-Token($t) { "session $($t.session); integrity $($t.integrity); Administrators $($t.admins); owner $($t.owner); privileges $($t.privileges)" }
# Both sides try to open the same file exclusively at the same instants; returns "1" (won) or "0" per round.
function Invoke-LockRounds {
    $first = [DateTime]::Parse((Read-Part "lock-start.txt"), [Globalization.CultureInfo]::InvariantCulture, 'RoundtripKind')
    $wins = for ($i = 0; $i -lt $lockRounds; $i++) {
        $at = $first.AddSeconds(2 * $i)
        while ([DateTime]::UtcNow -lt $at) { Start-Sleep -Milliseconds 1 }
        try { $f = [IO.File]::Open((Join-Path $Dir "race.lock"), 'OpenOrCreate', 'ReadWrite', 'None'); Start-Sleep -Milliseconds 800; $f.Dispose(); 1 } catch { 0 }
    }
    return ($wins -join ",")
}
# True if the other session holds this mutex; throws if it may not even be opened.
function Test-MutexHeld([string]$name) {
    $m = New-Object Threading.Mutex($false, $name)
    try { $got = $m.WaitOne(0); if ($got) { $m.ReleaseMutex() }; return -not $got } finally { $m.Dispose() }
}
# Where the matrix writes. The dummy files end in .tmp, which none of the readers there looks at.
$writeFolders = @("$project\build\logs", "$project\difficulty-checkpoints-v8", "$sessionManagement\running_jobs", "$sessionManagement\admission\waiting")
function Get-DummyFiles([string]$side) { $id = "$(Split-Path (Split-Path $Dir) -Leaf)-$(Split-Path $Dir -Leaf)"; $writeFolders | ForEach-Object { "$_\startup-test-$id-$side.tmp" } }
# Appends to, renames and deletes files the other side created; returns the failures.
function Test-OtherSidesFiles([string]$side) {
    $bad = foreach ($f in Get-DummyFiles $side) {
        try { [IO.File]::AppendAllText($f, "x"); Move-Item $f "$f.moved.tmp"; Remove-Item "$f.moved.tmp" } catch { "$f $($_.Exception.Message)" }
    }
    return ($bad -join "; ")
}
function Get-ScriptArguments([string]$role) { "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$self`" -Role $role -Dir `"$Dir`"" }
# What the task runs: only Windows programs, by full path, until the rights are reduced.
function Get-RunasArguments($variant) {
    $inner = "$powershell $(Get-ScriptArguments 'Worker') -Via $($variant.Via)"
    return "$($variant.Options) `"$($inner.Replace('"', '\"'))`""
}

if ($Role -eq "Register") {   # ---- the administrator part; $Dir is the whole test's folder
    $testDir = $Dir
    foreach ($variant in $variants) {
        $Dir = Join-Path $testDir $variant.Name
        $result = "never registered"
        try {
            # The working directory is System32 too, so no DLL is looked up in a folder that we can write to.
            $action = New-ScheduledTaskAction -Execute "$system32\runas.exe" -Argument (Get-RunasArguments $variant) -WorkingDirectory $system32
            # The account must be COMPUTER\name: the SID and the bare name are refused (2026-12-13).
            $principal = New-ScheduledTaskPrincipal -UserId $Account -LogonType S4U -RunLevel Limited
            $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Minutes 4)
            $null = Register-ScheduledTask -TaskName $task -Action $action -Principal $principal -Settings $settings
            Write-Part "task.xml" (Export-ScheduledTask -TaskName $task)
            Start-ScheduledTask -TaskName $task
            Write-Part "registered.txt" "ok"
            $null = Wait-For "finish.txt" 180
            $info = Get-ScheduledTaskInfo -TaskName $task
            $result = "0x{0:X8}, state {1}" -f [long]$info.LastTaskResult, (Get-ScheduledTask -TaskName $task).State
        } catch {
            if (-not (Test-Path (Join-Path $Dir "registered.txt"))) { Write-Part "registered.txt" "failed: $($_.FullyQualifiedErrorId) $($_.Exception.Message)" }
            $result = "error: $($_.Exception.Message)"
        } finally {
            if (Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue) { Unregister-ScheduledTask -TaskName $task -Confirm:$false }
            $left = [bool](Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue)
            $stopped = foreach ($s in @(Get-Survivors)) {
                Stop-Process -Id $s.Id -Force -ErrorAction SilentlyContinue
                "$($s.Name) $($s.Id)"
            }
            Start-Sleep -Seconds 1
            $still = @(Get-Survivors | ForEach-Object { "$($_.Name) $($_.Id)" }) -join ", "
            Write-Part "removed.txt" "task still registered: $left; runas result: $result; dummies stopped by the administrator part: $(if ($stopped) { $stopped -join ', ' } else { 'none' }); still running: $(if ($still) { $still } else { 'none' })"
        }
    }
    exit 0
}

if ($Role -eq "Launcher") {   # ---- stands in for run-matrix.ps1: starts a "JVM" as it does, then waits
    Write-Pid "launcher" $PID
    $token = Get-Token
    Write-Part "launcher-token.json" (ConvertTo-Json $token)
    if (-not $token.reduced) { exit 7 }   # never java with administrator rights
    $arguments = @("-Xmx64m", "-XX:TieredStopAtLevel=1", "-Dstartup.test=jvm", "`"$(Join-Path $Dir 'DummyJvm.java')`"", "`"$(Join-Path $Dir 'jvm.stop')`"")
    $p = Start-Process -FilePath $java -ArgumentList $arguments -NoNewWindow -PassThru -WorkingDirectory $Dir -RedirectStandardOutput (Join-Path $Dir "jvm.out") -RedirectStandardError (Join-Path $Dir "jvm.err")
    $null = $p.Handle
    Write-Pid "jvm" $p.Id
    $null = Wait-For "jvm.ready" 40
    # The game's CPU only once the dummy sleeps, so it takes no time from the running game.
    $p.PriorityClass = "AboveNormal"; $p.ProcessorAffinity = [IntPtr]0x100
    Write-Part "launcher.txt" "$($p.Id)"
    $null = $p.WaitForExit(150000)
    Write-Part "jvm-exit.txt" "$($p.ExitCode)"
    Start-Sleep -Seconds 60   # until the signed-in side stops this process
    exit 0
}

if ($Role -eq "Worker") {   # ---- what the start-up task would run, after runas
    Write-Pid "worker" $PID
    $token = Get-Token
    Write-Part "worker-token.json" (ConvertTo-Json $token)
    if (-not $token.reduced) { exit 7 }   # the rights were not dropped: nothing else runs
    $r = [ordered]@{}
    function Try-It([string]$name, [scriptblock]$what) { $r[$name] = try { & $what } catch { "ERROR $($_.Exception.Message)" } }
    Try-It "marker" { [bool](@(Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -match [regex]::Escape((Read-Part "marker.txt")) }).Count) }
    Try-It "instances" { . (Join-Path $project "experiment-hooks\instances.ps1"); (Get-RunningInstances) -join "," }
    Try-It "freeMb" { [int](Get-Counter '\Memory\Available MBytes' -ErrorAction Stop).CounterSamples[0].CookedValue }
    Try-It "cpuCounters" { @((Get-Counter '\Processor(*)\% Processor Time' -SampleInterval 1 -MaxSamples 1 -ErrorAction Stop).CounterSamples).Count }
    Try-It "mutexHeldByUser" { Test-MutexHeld (Read-Part "mutex.txt") }
    Try-It "admission" { . "$sessionManagement\admission\launch-admission.ps1"; [bool](Get-Command Test-Admission) }
    Try-It "usersFiles" { Test-OtherSidesFiles "user" }
    Try-It "ownFiles" { foreach ($f in Get-DummyFiles "task") { [IO.File]::WriteAllText($f, "x") }; "" }
    $ownMutex = $null
    Try-It "ownMutex" { $script:ownMutex = New-Object Threading.Mutex($false, "$(Read-Part 'mutex.txt')-task"); $script:ownMutex.WaitOne(0) }
    Try-It "launcherStart" {
        if ($Via -eq "Child") { $null = Start-Process $powershell -PassThru -WindowStyle Hidden -ArgumentList (Get-ScriptArguments 'Launcher'); return "0" }
        $startup = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow = [uint16]0 }   # as run-matrix.ps1's Start-Detached
        "$((Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = "powershell.exe $(Get-ScriptArguments 'Launcher')"; CurrentDirectory = $project; ProcessStartupInformation = $startup }).ReturnValue)"
    }
    Write-Part "worker.json" (ConvertTo-Json $r)
    if (Wait-For "lock-start.txt" 60) { Write-Part "lock-worker.txt" (Invoke-LockRounds) }
    $null = Wait-For "mutex-checked.txt" 20
    exit 0
}

# ---- Main: runs in the signed-in session.
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$base = Join-Path $project "build\startup-test"
$testDir = Join-Path $base $stamp
$results = Join-Path $base "results-$stamp.txt"
$prefix = ""
$failed = @{ "" = 0 }
function Say([string]$line) { Write-Host $line; [IO.File]::AppendAllText($results, "$line`r`n") }
# Runs one check; its block returns whether it passed and optionally a detail. An error fails only that check.
function Check([string]$what, [scriptblock]$test) {
    $ok = $false; $detail = ""
    try { $ok, $detail = & $test } catch { $detail = "ERROR $($_.Exception.Message)" }
    if (-not $ok) { $failed[$prefix]++ }
    Say "$(if ($ok) { 'PASS' } else { 'FAIL' }) $prefix$what$(if ("$detail") { " [$detail]" })"
}

# One variant, from the start of its task to the end of its dummies.
function Test-Variant($variant) {
    if ($DryRun) {
        $command = "$system32\runas.exe $(Get-RunasArguments $variant)"
        $null = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $command; CurrentDirectory = $system32 }
    } else {
        $null = Wait-For "registered.txt" 60
        Check "test task registered and started" { $x = Read-Part "registered.txt"; ($x -eq "ok"), $x }
        if ((Read-PartOr "registered.txt" "") -ne "ok") { return }
        Check "an ordinary program cannot change the task" {
            try { $null = Set-ScheduledTask -TaskName $task -Settings (New-ScheduledTaskSettingsSet -Compatibility Win8) -ErrorAction Stop; $false, "the change was accepted" }
            catch { ($_.FullyQualifiedErrorId -match '0x80070005|0x80070002|NotFound'), $_.FullyQualifiedErrorId }   # denied, or not even visible
        }
    }
    $null = Wait-For "worker-token.json" 60
    Check "runas started the script with reduced rights" { $t = Read-Part "worker-token.json" | ConvertFrom-Json; $t.reduced, (Format-Token $t) }
    if (-not (Read-PartOr "worker-token.json" '{}' | ConvertFrom-Json).reduced) { Say "     ${prefix}stopped here: without reduced rights, no launcher and no java process is started"; return }
    Check "it runs in session 0, without a sign-in" { $t = Read-Part "worker-token.json" | ConvertFrom-Json; ($t.session -eq 0), "session $($t.session)" }
    $null = Wait-For "worker.json" 60
    $w = Read-PartOr "worker.json" '{}' | ConvertFrom-Json
    Check "task sees the command line of a process in the signed-in session" { ($w.marker -eq $true), $w.marker }
    Check "task sees the running matrix" { ("$($w.instances)" -match '\bmatrix\b'), "instances: $($w.instances)" }
    Check "task can read free RAM (launch gate)" { ("$($w.freeMb)" -match '^[1-9]\d*$'), $w.freeMb }
    Check "task can read CPU counters (load sampler)" { ("$($w.cpuCounters)" -match '^[1-9]\d*$'), $w.cpuCounters }
    Check "task can load the launch-admission library" { ($w.admission -eq $true), $w.admission }
    Check "task can change and delete files of the signed-in session (logs, checkpoints, registry)" { ($w.usersFiles -eq ""), $w.usersFiles }
    Check "the signed-in session can change and delete the task's files" { $x = if ($w.ownFiles) { $w.ownFiles } else { Test-OtherSidesFiles "task" }; ($x -eq ""), $x }
    Check "task sees a mutex held by the signed-in session" { ($w.mutexHeldByUser -eq $true), $w.mutexHeldByUser }
    Check "the signed-in session sees a mutex created and held by the task" { $x = Test-MutexHeld "$(Read-Part 'mutex.txt')-task"; ($x -and $w.ownMutex -eq $true), "held: $x" }
    Write-Part "mutex-checked.txt" "done"

    Write-Part "lock-start.txt" ([DateTime]::UtcNow.AddSeconds(3).ToString("o"))
    $mine = Invoke-LockRounds
    $null = Wait-For "lock-worker.txt" 20
    Check "simultaneous lock attempts from both sessions: exactly one wins" {
        $theirs = Read-Part "lock-worker.txt"; $a = $mine -split ","; $b = $theirs -split ","
        (@(0..($lockRounds - 1) | Where-Object { [int]$a[$_] + [int]$b[$_] -eq 1 }).Count -eq $lockRounds), "signed-in $mine; task $theirs"
    }

    Check "task can start a detached launcher ($($variant.Via))" { ("$($w.launcherStart)" -eq "0"), $w.launcherStart }
    $null = Wait-For "launcher-token.json" 40
    Check "the launcher still has reduced rights" { $t = Read-Part "launcher-token.json" | ConvertFrom-Json; $t.reduced, (Format-Token $t) }
    if (-not (Read-PartOr "launcher-token.json" '{}' | ConvertFrom-Json).reduced) { Say "     ${prefix}stopped here: the launcher did not keep reduced rights, so no java process is started"; return }
    $null = Wait-For "launcher.txt" 60
    $launcherPid = [int]((Read-PartOr "pid-launcher.txt" "0") -split ' ')[0]
    $jvm = [int](Read-PartOr "launcher.txt" "0")
    Check "java runs in session 0" { $s = (Get-CimInstance Win32_Process -Filter "ProcessId=$jvm").SessionId; ($s -eq 0), "session $s" }
    Check "java's command line is readable from here" { "$((Get-CimInstance Win32_Process -Filter "ProcessId=$jvm").CommandLine)" -match 'startup\.test=jvm' }
    Check "the launcher's command line is readable from here" { "$((Get-CimInstance Win32_Process -Filter "ProcessId=$launcherPid").CommandLine)" -match '-Role Launcher' }
    Check "java's CPU mask and priority are readable and as set" { $p = Get-Process -Id $jvm; ([long]$p.ProcessorAffinity -eq 0x100 -and "$($p.PriorityClass)" -eq "AboveNormal"), ("0x{0:X}, {1}" -f [long]$p.ProcessorAffinity, $p.PriorityClass) }
    Check "java's start time and memory are readable" { $p = Get-Process -Id $jvm; [bool]($p.StartTime -and $p.WorkingSet64 -gt 0) }
    Check "both keep running after the task's script has ended" {
        $deadline = (Get-Date).AddSeconds(30)
        while ((Get-Date) -lt $deadline -and @(Get-Survivors | Where-Object Name -eq "worker").Count) { Start-Sleep -Milliseconds 300 }
        Start-Sleep -Seconds 3
        $alive = @(Get-Survivors | ForEach-Object Name)
        ($alive -contains "jvm" -and $alive -contains "launcher" -and $alive -notcontains "worker"), "running: $($alive -join ', ')"
    }
    Check "java's CPU mask can be changed from here" { $p = Get-Process -Id $jvm; $p.ProcessorAffinity = [IntPtr]0x3C; $p.Refresh(); ([long]$p.ProcessorAffinity -eq 0x3C) }
    Write-Part "jvm.stop" "stop"
    Check "the stop file ends java with exit code 4" { $null = Wait-For "jvm-exit.txt" 20; $x = Read-Part "jvm-exit.txt"; ($x -eq "4"), "exit code $x" }
    Check "Stop-Process works on the launcher from here" { Stop-Process -Id $launcherPid -Force; Start-Sleep -Seconds 1; @(Get-Survivors | Where-Object Name -eq "launcher").Count -eq 0 }
}

foreach ($variant in $variants) { $null = New-Item -ItemType Directory -Force (Join-Path $testDir $variant.Name) }
Say "Start without sign-in: test of $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')$(if ($DryRun) { ' (dry run, no task)' })"
$id = "ggp-startup-marker-$stamp"
$marker = Start-Process powershell.exe -PassThru -WindowStyle Hidden -ArgumentList "-NoProfile -Command `"Start-Sleep 300 # $id`""
$mutex = New-Object Threading.Mutex($false, "Global\GgpStartupTest-$stamp")
$null = $mutex.WaitOne(0)
try {
    foreach ($variant in $variants) {   # everything the variants read, before the first one starts
        $Dir = Join-Path $testDir $variant.Name
        Write-Part "marker.txt" $id
        Write-Part "mutex.txt" "Global\GgpStartupTest-$stamp"
        foreach ($f in Get-DummyFiles "user") { [IO.File]::WriteAllText($f, "x") }
        Write-Part "DummyJvm.java" @"
import java.nio.file.*;
public class DummyJvm {
    public static void main(String[] a) throws Exception {
        Path stop = Path.of(a[0]);
        Files.writeString(stop.resolveSibling("jvm.ready"), "ready");
        for (int i = 0; i < 240; i++) { if (Files.exists(stop)) System.exit(4); Thread.sleep(500); }
        System.exit(1);
    }
}
"@
    }
    $allowed = $true
    if (-not $DryRun) {
        $Dir = $testDir
        $name = [Security.Principal.WindowsIdentity]::GetCurrent().Name
        Write-Host "Windows will now ask for administrator rights, to register and remove the test task."
        try { Start-Process $powershell -Verb RunAs -WindowStyle Hidden -ArgumentList "$(Get-ScriptArguments 'Register') -Account `"$name`"" }
        catch { $allowed = $false; $why = $_.Exception.Message; Check "administrator rights given" { $false, $why } }
    }
    if ($allowed) {
        foreach ($variant in $variants) {
            $Dir = Join-Path $testDir $variant.Name
            $prefix = "$($variant.Name): "; $failed[$prefix] = 0
            Say ""; Say "Variant $($variant.Name): runas $($variant.Options), launcher through $($variant.Via)"
            try { Test-Variant $variant } catch { $why = $_; Check "ran to its end" { $false, "line $($why.InvocationInfo.ScriptLineNumber): $($why.Exception.Message)" } }
            Write-Part "jvm.stop" "stop"; Write-Part "mutex-checked.txt" "done"; Write-Part "finish.txt" "done"
            if ($DryRun) { Start-Sleep -Seconds 3 } else {
                $null = Wait-For "removed.txt" 40
                Check "test task removed" { $x = Read-Part "removed.txt"; ($x -match '^task still registered: False'), $x }
            }
            Check "no dummy process left" { $x = @(Get-Survivors | ForEach-Object { "$($_.Name) $($_.Id)" }); ($x.Count -eq 0), ($x -join ", ") }
        }
    }
} finally {
    if (-not $marker.HasExited) { Stop-Process -Id $marker.Id -Force }
    try { $mutex.ReleaseMutex() } catch {}
    $mutex.Dispose()
    foreach ($folder in $writeFolders) { Remove-Item "$folder\startup-test-$stamp-*.tmp" -ErrorAction SilentlyContinue }
    Say ""
    foreach ($key in @($failed.Keys | Where-Object { $_ } | Sort-Object)) { Say "Variant $key$(if ($failed[$key]) { "$($failed[$key]) checks FAILED" } else { 'all checks passed' })" }
    Say "Results: $results"
}
exit $(if (@($failed.Keys | Where-Object { $_ -and $failed[$_] -eq 0 }).Count) { 0 } else { 1 })
