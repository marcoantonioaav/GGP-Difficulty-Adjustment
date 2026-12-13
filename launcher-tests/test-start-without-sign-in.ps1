# Tests, with dummy processes only, whether a scheduled task that runs without a sign-in (logon type S4U, no
# stored password) can start the matrix, and whether the signed-in session can see and stop what it started.
# Run it once from an ordinary (not administrator) PowerShell; Windows asks for administrator rights once:
#   powershell -NoProfile -ExecutionPolicy Bypass -File launcher-tests\test-start-without-sign-in.ps1
# The administrator part only registers the task "GGP-Startup-Test" (no trigger), starts it, reads D:'s
# BitLocker status and removes the task again (after 4 minutes at the latest). The running matrix, its logon
# task and its files are only read. Results: build\startup-test\results-<time>.txt.
# -DryRun runs the same checks without the task or administrator rights (the dummies then run in this
# session, so the checks that expect session 0 fail).
[CmdletBinding()]
param([switch]$DryRun, [ValidateSet("Main", "Register", "Worker", "Launcher")][string]$Role = "Main", [string]$Dir = "", [string]$Account = "", [string]$Sid = "")
$ErrorActionPreference = "Stop"
$me = [Diagnostics.Process]::GetCurrentProcess(); $me.ProcessorAffinity = [IntPtr]0x3C; $me.PriorityClass = "Idle"
$self = $PSCommandPath
$project = Split-Path $PSScriptRoot -Parent
$task = "GGP-Startup-Test"
$java = "C:\Program Files\Java\jdk-17.0.1\bin\java.exe"
$lockRounds = 5

function Get-CommandFor([string]$role) { "-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$self`" -Role $role -Dir `"$Dir`"" }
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
# As run-matrix.ps1's Start-Detached.
function Start-Detached([string]$commandLine) {
    $startup = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow = [uint16]0 }
    Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
        CommandLine = $commandLine; CurrentDirectory = $project; ProcessStartupInformation = $startup }
}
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

if ($Role -eq "Register") {   # the administrator part
    try {
        $action = New-ScheduledTaskAction -Execute "powershell.exe" -Argument (Get-CommandFor "Worker") -WorkingDirectory $project
        $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Minutes 4)
        # The forms of the signed-in user's name, best first. Without administrator rights (2026-12-13)
        # COMPUTER\name got "access denied", so its format is valid; the SID and the bare name (here also the
        # computer's name) got "parameter is incorrect".
        $tried = @(); $worked = $null
        foreach ($form in $Account, ($Account -split '\\')[-1], $Sid) {
            try {
                $principal = New-ScheduledTaskPrincipal -UserId $form -LogonType S4U -RunLevel Limited
                $null = Register-ScheduledTask -TaskName $task -Action $action -Principal $principal -Settings $settings -ErrorAction Stop
                $worked = $form
                $tried += "'$form': registered, principal $((Get-ScheduledTask -TaskName $task).Principal.UserId)"
                break
            } catch {
                $tried += "'$form': $($_.FullyQualifiedErrorId); $($_.Exception.Message.Trim() -replace '\s+', ' ')"
            }
        }
        Write-Part "account-forms.txt" ($tried -join "`r`n")
        if (-not $worked) { throw "no form of the account name was accepted (see the forms below)" }
        $bitLocker = try { (& manage-bde.exe -status D: | Out-String).Trim() } catch { "not read: $($_.Exception.Message)" }
        Write-Part "bitlocker.txt" $bitLocker
        Start-ScheduledTask -TaskName $task
        Write-Part "registered.txt" "ok"
        $null = Wait-For "finish.txt" 240
    } catch {
        Write-Part "registered.txt" "failed: $($_.Exception.Message)"
    } finally {
        if (Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue) {
            # Says why a registered task did not run, e.g. 0x8007052E for a refused logon.
            $result = "0x{0:X8}" -f [long](Get-ScheduledTaskInfo -TaskName $task).LastTaskResult
            Unregister-ScheduledTask -TaskName $task -Confirm:$false
        }
        $left = [bool](Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue)
        Write-Part "removed.txt" "task result $result; task still registered: $left"
    }
    exit 0
}

if ($Role -eq "Launcher") {   # stands in for run-matrix.ps1: starts a "JVM" as it does, then waits
    $arguments = @("-Xmx64m", "-XX:TieredStopAtLevel=1", "-Dstartup.test=jvm", "`"$(Join-Path $Dir 'DummyJvm.java')`"", "`"$(Join-Path $Dir 'jvm.stop')`"")
    $p = Start-Process -FilePath $java -ArgumentList $arguments -NoNewWindow -PassThru -RedirectStandardOutput (Join-Path $Dir "jvm.out") -RedirectStandardError (Join-Path $Dir "jvm.err")
    $null = $p.Handle
    $null = Wait-For "jvm.ready" 40
    # The game's CPU only once the dummy sleeps, so it takes no time from the running game.
    $p.PriorityClass = "AboveNormal"; $p.ProcessorAffinity = [IntPtr]0x100
    Write-Part "launcher.txt" "$($p.Id)"
    $null = $p.WaitForExit(150000)
    Write-Part "jvm-exit.txt" "$($p.ExitCode)"
    Start-Sleep -Seconds 60   # until the signed-in side stops this process
    exit 0
}

if ($Role -eq "Worker") {   # what the start-up task would run
    $r = [ordered]@{}
    function Try-It([string]$name, [scriptblock]$what) { $r[$name] = try { & $what } catch { "ERROR $($_.Exception.Message)" } }
    Try-It "pid" { $PID }
    Try-It "session" { (Get-Process -Id $PID).SessionId }
    Try-It "groups" { (& whoami.exe /groups /fo csv /nh | ConvertFrom-Csv -Header Name, Type, Id, Attributes | Where-Object { $_.Id -in "S-1-5-3", "S-1-5-4", "S-1-5-32-544", "S-1-5-32-559" -or $_.Id -like "S-1-16-*" } | ForEach-Object Id) -join " " }
    Try-It "marker" { [bool](@(Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" | Where-Object { $_.CommandLine -match [regex]::Escape((Read-Part "marker.txt")) }).Count) }
    Try-It "instances" { . (Join-Path $project "experiment-hooks\instances.ps1"); (Get-RunningInstances) -join "," }
    Try-It "freeMbCounter" { [int](Get-Counter '\Memory\Available MBytes' -ErrorAction Stop).CounterSamples[0].CookedValue }
    Try-It "freeMbCim" { [int]((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory / 1KB) }
    Try-It "cpuCounters" { @((Get-Counter '\Processor(*)\% Processor Time' -SampleInterval 1 -MaxSamples 1 -ErrorAction Stop).CounterSamples).Count }
    Try-It "mutexHeldByUser" { $m = New-Object Threading.Mutex($false, (Read-Part "mutex.txt")); try { $got = $m.WaitOne(0); if ($got) { $m.ReleaseMutex() }; -not $got } finally { $m.Dispose() } }
    Try-It "admissionLibrary" { . "D:\Projetos\Session Management\admission\launch-admission.ps1"; [bool](Get-Command Test-Admission) }
    Try-It "wmiCreate" { "$((Start-Detached "powershell.exe $(Get-CommandFor 'Launcher')").ReturnValue)" }
    Write-Part "worker.json" (ConvertTo-Json $r)
    if (Wait-For "lock-start.txt" 60) { Write-Part "lock-worker.txt" (Invoke-LockRounds) }
    exit 0
}

# ---- Main: runs in the signed-in session.
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$base = Join-Path $project "build\startup-test"
$Dir = Join-Path $base $stamp
New-Item -ItemType Directory -Force $Dir | Out-Null
$results = Join-Path $base "results-$stamp.txt"
$failures = 0
function Say([string]$line) { Write-Host $line; [IO.File]::AppendAllText($results, "$line`r`n") }
function Check([string]$what, $ok, [string]$detail = "") {
    if (-not $ok) { $script:failures++ }
    Say "$(if ($ok) { 'PASS' } else { 'FAIL' }) $what$(if ($detail) { " [$detail]" })"
}
Say "Start without sign-in: test of $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')$(if ($DryRun) { ' (dry run, no task)' })"
$marker = $null; $mutex = $null; $launcherPid = $null
[IO.File]::WriteAllText((Join-Path $Dir "DummyJvm.java"), @"
import java.nio.file.*;
public class DummyJvm {
    public static void main(String[] a) throws Exception {
        Path stop = Path.of(a[0]);
        Files.writeString(stop.resolveSibling("jvm.ready"), "ready");
        for (int i = 0; i < 240; i++) { if (Files.exists(stop)) System.exit(4); Thread.sleep(500); }
        System.exit(1);
    }
}
"@)
try {
    $id = "ggp-startup-marker-$stamp"
    Write-Part "marker.txt" $id
    $marker = Start-Process powershell.exe -PassThru -WindowStyle Hidden -ArgumentList "-NoProfile -Command `"Start-Sleep 150 # $id`""
    Write-Part "mutex.txt" "Global\GgpStartupTest-$stamp"
    $mutex = New-Object Threading.Mutex($false, "Global\GgpStartupTest-$stamp")
    $null = $mutex.WaitOne(0)
    if ($DryRun) {
        $null = Start-Detached "powershell.exe $(Get-CommandFor 'Worker')"
    } else {
        $user = [Security.Principal.WindowsIdentity]::GetCurrent()
        Write-Host "Windows will now ask for administrator rights, to register and remove the test task."
        try { Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -ArgumentList "$(Get-CommandFor 'Register') -Account `"$($user.Name)`" -Sid $($user.User.Value)" }
        catch { Check "administrator rights given" $false $_.Exception.Message; return }
        if (-not (Wait-For "registered.txt" 60)) { Check "test task registered" $false "no answer in 60 s"; return }
        $registered = Read-Part "registered.txt"
        Check "test task registered and started" ($registered -eq "ok") $registered
        if ($registered -ne "ok") { return }
    }
    if (-not (Wait-For "worker.json" 90)) { Check "the task ran" $false "no result in 90 s"; return }
    $w = Read-Part "worker.json" | ConvertFrom-Json
    Check "the task runs in session 0, without a sign-in" ($w.session -eq 0) "session $($w.session); groups $($w.groups)"
    Check "task sees the command line of a process in the signed-in session" ($w.marker -eq $true) "$($w.marker)"
    Check "task sees the running matrix" ("$($w.instances)" -match '\bmatrix\b') "instances: $($w.instances)"
    Check "task can read free RAM (launch gate)" ([string]$w.freeMbCounter -match '^[1-9]\d*$') "counter $($w.freeMbCounter) MB, WMI $($w.freeMbCim) MB"
    Check "task can read CPU counters (load sampler)" ([string]$w.cpuCounters -match '^[1-9]\d*$') "$($w.cpuCounters) values"
    Check "the launch mutex is shared between the sessions" ($w.mutexHeldByUser -eq $true) "$($w.mutexHeldByUser)"
    Check "task can load the launch-admission library" ($w.admissionLibrary -eq $true) "$($w.admissionLibrary)"
    Check "task can start a detached launcher through WMI" ("$($w.wmiCreate)" -eq "0") "code $($w.wmiCreate)"

    Write-Part "lock-start.txt" ([DateTime]::UtcNow.AddSeconds(3).ToString("o"))
    $mine = Invoke-LockRounds
    $null = Wait-For "lock-worker.txt" 20
    $theirs = if (Test-Path (Join-Path $Dir "lock-worker.txt")) { Read-Part "lock-worker.txt" } else { "" }
    $a = $mine -split ","; $b = $theirs -split ","
    $single = @(0..($lockRounds - 1) | Where-Object { [int]$a[$_] + [int]$b[$_] -eq 1 }).Count
    Check "simultaneous lock attempts from both sessions: exactly one wins" ($single -eq $lockRounds) "signed-in $mine; task $theirs"

    if (-not (Wait-For "launcher.txt" 60)) { Check "the detached launcher started its java process" $false "no answer in 60 s"; return }
    $jvm = [int](Read-Part "launcher.txt")
    $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$jvm"
    $p = Get-Process -Id $jvm
    $launcherPid = [int]$cim.ParentProcessId
    $launcher = Get-CimInstance Win32_Process -Filter "ProcessId=$launcherPid"
    Check "java runs in session 0" ($cim.SessionId -eq 0) "session $($cim.SessionId)"
    Check "its command line is readable from here" ("$($cim.CommandLine)" -match 'startup\.test=jvm')
    Check "its launcher's command line is readable from here" ("$($launcher.CommandLine)" -match '-Role Launcher')
    Check "CPU mask and priority were applied" ([long]$p.ProcessorAffinity -eq 0x100 -and "$($p.PriorityClass)" -eq "AboveNormal") ("0x{0:X}, {1}" -f [long]$p.ProcessorAffinity, $p.PriorityClass)
    $deadline = (Get-Date).AddSeconds(20)
    while ((Get-Date) -lt $deadline -and (Get-Process -Id $w.pid -ErrorAction SilentlyContinue)) { Start-Sleep -Milliseconds 300 }
    $workerGone = -not (Get-Process -Id $w.pid -ErrorAction SilentlyContinue)
    Start-Sleep -Seconds 3
    Check "both keep running after the task has ended" ($workerGone -and -not $p.HasExited -and (Get-Process -Id $launcherPid -ErrorAction SilentlyContinue)) "task process ended: $workerGone"
    $p.ProcessorAffinity = [IntPtr]0x3C; $p.Refresh()
    Check "its CPU mask can be changed from here" ([long]$p.ProcessorAffinity -eq 0x3C)
    Check "its start time and memory are readable from here" ($p.StartTime -and $cim.PeakWorkingSetSize -gt 0 -and $p.WorkingSet64 -gt 0)
    Write-Part "jvm.stop" "stop"
    $exit = if (Wait-For "jvm-exit.txt" 20) { Read-Part "jvm-exit.txt" } else { "none" }
    Check "the stop file ends it with exit code 4" ($exit -eq "4") "exit code $exit"
    Stop-Process -Id $launcherPid -Force
    Start-Sleep -Seconds 1
    Check "Stop-Process works on the launcher from here" (-not (Get-Process -Id $launcherPid -ErrorAction SilentlyContinue))
} catch {
    Check "the test ran to its end" $false "line $($_.InvocationInfo.ScriptLineNumber): $($_.Exception.Message)"
} finally {
    Write-Part "jvm.stop" "stop"
    Write-Part "finish.txt" "done"
    if ($marker -and -not $marker.HasExited) { Stop-Process -Id $marker.Id -Force }
    if ($mutex) { try { $mutex.ReleaseMutex() } catch {}; $mutex.Dispose() }
    if (-not $DryRun -and (Test-Path (Join-Path $Dir "registered.txt"))) {
        $removed = if (Wait-For "removed.txt" 30) { Read-Part "removed.txt" } else { "no answer; check with: Get-ScheduledTask $task" }
        Check "test task removed" ($removed -match 'still registered: False') $removed
        if (Test-Path (Join-Path $Dir "account-forms.txt")) { Say "Account name forms tried:"; Say (Read-Part "account-forms.txt") }
        if (Test-Path (Join-Path $Dir "bitlocker.txt")) { Say "D: BitLocker status:"; Say (Read-Part "bitlocker.txt") }
    }
    Say "$failures failed. Results: $results"
}
exit $(if ($failures) { 1 } else { 0 })
