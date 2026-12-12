# Machine-wide launch gate shared by this project's launchers (run-matrix.ps1, pilots\gc\run-gc-pilot.ps1);
# dot-source it. Rule (policy.md, 2026-11-17): three jobs of different projects passed their own RAM gates
# within one minute and free RAM fell to 3.3 GB with heavy paging, so every heavy launcher holds the named
# mutex Global\ExperimentLaunch from its free-RAM read until its new JVM has grown. A mutex whose holder
# died is abandoned and passes to the next waiter (AbandonedMutexException), so a crash never blocks others.

$experimentLaunchMutexName = "Global\ExperimentLaunch"

# Waits for the mutex, checking $Cancel (a scriptblock) every second; returns the held mutex, or $null if
# $Cancel returned true first. Release it with Exit-ExperimentLaunch on the same thread.
function Enter-ExperimentLaunch([scriptblock]$Cancel = { $false }) {
    $mutex = New-Object System.Threading.Mutex($false, $experimentLaunchMutexName)
    while ($true) {
        try {
            if ($mutex.WaitOne(1000)) { return $mutex }
        } catch [System.Threading.AbandonedMutexException] {
            return $mutex   # its holder died without releasing it; we own it now
        }
        if (& $Cancel) { $mutex.Dispose(); return $null }
    }
}

function Exit-ExperimentLaunch($mutex) {
    if ($null -eq $mutex) { return }
    try { $mutex.ReleaseMutex() } catch {}
    $mutex.Dispose()
}

# Machine-wide registry of running heavy jobs (D:\Projetos\Session Management\running-jobs.md, 11-21): one
# <pid>.json per job, so every project's gate reserves room for every project's jobs still growing. Writers
# register right after the start while holding the mutex, and unregister on exit; readers drop dead entries.
$runningJobsDir = "D:\Projetos\Session Management\running_jobs"
# Start times are compared within 1 ms: the CIM fallback below gives only microseconds, and a PID reused
# within 1 ms of the same creation time is not a practical case.
$registryStartToleranceTicks = 10000

# The process's creation time as UTC FILETIME ticks, or $null if it no longer exists. Get-Process is exact;
# it cannot read StartTime of some elevated or system processes, so CIM is the fallback.
function Get-ProcessStartTicks([int]$ProcessId) {
    try { return [long](Get-Process -Id $ProcessId -ErrorAction Stop).StartTime.ToFileTimeUtc() } catch {}
    $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$ProcessId" -ErrorAction SilentlyContinue
    if ($cim -and $cim.CreationDate) { return [long]$cim.CreationDate.ToFileTimeUtc() }
    return $null
}

function Register-RunningJob($process, [double]$DeclaredPeakGb, [string]$Owner, [string]$Project = "matrix") {
    if (-not (Test-Path -LiteralPath $runningJobsDir)) { New-Item -ItemType Directory -Path $runningJobsDir -Force | Out-Null }
    $entry = [ordered]@{
        pid              = $process.Id
        started          = [long]$process.StartTime.ToFileTimeUtc()
        declared_peak_gb = [Math]::Round($DeclaredPeakGb, 3)
        project          = $Project
        owner            = $Owner.Substring(0, [Math]::Min(300, $Owner.Length))
        registered       = (Get-Date).ToString("yyyy-MM-ddTHH:mm:ss.fffzzz")
    }
    $path = Join-Path $runningJobsDir "$($process.Id).json"
    # No BOM: Python readers' json.load would fail on one.
    [IO.File]::WriteAllText("$path.tmp", (ConvertTo-Json $entry -Compress), (New-Object Text.UTF8Encoding($false)))
    Move-Item -LiteralPath "$path.tmp" -Destination $path -Force
}

# Deletes the process's entry, only if it is still the one this process wrote (same start time).
function Unregister-RunningJob([int]$ProcessId, [long]$StartedTicks) {
    $path = Join-Path $runningJobsDir "$ProcessId.json"
    try {
        $entry = [IO.File]::ReadAllText($path) | ConvertFrom-Json
        if ([long]$entry.started -eq $StartedTicks) { Remove-Item -LiteralPath $path -ErrorAction Stop }
    } catch {}
}

# Sum over every project's live entries of max(0.0, max(declared peak, the tree's summed peak working set)
# - the tree's summed working set), in MB. Call it inside the mutex. Unreadable files are skipped and left
# in place; entries whose process exited (or whose PID was reused) are deleted. Returns the reserve, the
# live PIDs (keys), and the live and skipped counts.
function Get-RegisteredJobsReserve {
    $result = [pscustomobject]@{ ReserveMb = 0.0; Pids = @{}; Live = 0; Skipped = 0 }
    if (-not (Test-Path -LiteralPath $runningJobsDir)) { return $result }
    # Files first, then the process snapshot: a listed entry's process was created before its file was
    # written, so it is in the snapshot if it is still alive.
    $files = @(Get-ChildItem -LiteralPath $runningJobsDir -File | Where-Object { $_.Name -like '*.json' })
    if ($files.Count -eq 0) { return $result }
    $byPid = @{}
    $children = @{}
    foreach ($proc in @(Get-CimInstance Win32_Process)) {
        $byPid[[int]$proc.ProcessId] = $proc
        $parent = [int]$proc.ParentProcessId
        if (-not $children.ContainsKey($parent)) { $children[$parent] = New-Object System.Collections.ArrayList }
        $null = $children[$parent].Add($proc)
    }
    foreach ($file in $files) {
        try { $entry = [IO.File]::ReadAllText($file.FullName) | ConvertFrom-Json } catch { $entry = $null }
        if ($null -eq $entry -or $null -eq $entry.pid -or $null -eq $entry.started -or $null -eq $entry.declared_peak_gb) {
            $result.Skipped++
            continue
        }
        $entryPid = [int]$entry.pid
        $liveTicks = Get-ProcessStartTicks $entryPid
        if ($null -eq $liveTicks -or [Math]::Abs($liveTicks - [long]$entry.started) -gt $registryStartToleranceTicks) {
            Remove-Item -LiteralPath $file.FullName -ErrorAction SilentlyContinue
            continue
        }
        # The live process tree; a child counts only if created after its parent (its parent PID may be
        # a reused number).
        $peakMb = 0.0
        $wsMb = 0.0
        $queue = New-Object System.Collections.Queue
        if ($byPid.ContainsKey($entryPid)) { $queue.Enqueue($byPid[$entryPid]) }
        $seen = @{}
        while ($queue.Count -gt 0) {
            $proc = $queue.Dequeue()
            if ($seen.ContainsKey([int]$proc.ProcessId)) { continue }
            $seen[[int]$proc.ProcessId] = $true
            $peakMb += [double]$proc.PeakWorkingSetSize / 1KB   # Win32_Process reports it in KB
            $wsMb += [double]$proc.WorkingSetSize / 1MB
            if ($children.ContainsKey([int]$proc.ProcessId)) {
                foreach ($child in $children[[int]$proc.ProcessId]) {
                    if ($child.CreationDate -ge $proc.CreationDate) { $queue.Enqueue($child) }
                }
            }
        }
        $declaredMb = [double]$entry.declared_peak_gb * 1024
        $result.ReserveMb += [Math]::Max(0.0, [Math]::Max($declaredMb, $peakMb) - $wsMb)
        $result.Pids[$entryPid] = $true
        $result.Live++
    }
    return $result
}

# Waits until a new process has grown: its working set has reached $MinBytes (a pre-touched heap) and then
# stopped rising (under 1% growth over 3 s), or it exited, or 60 s passed.
function Wait-ProcessGrown($process, [long]$MinBytes) {
    $deadline = (Get-Date).AddSeconds(60)
    $previous = 0L
    $stable = 0
    while ((Get-Date) -lt $deadline -and -not $process.HasExited) {
        $process.Refresh()
        $now = $process.WorkingSet64
        if ($now -ge $MinBytes -and $now -le $previous * 1.0033) { $stable++ } else { $stable = 0 }
        if ($stable -ge 3) { return }
        $previous = $now
        Start-Sleep -Seconds 1
    }
}

# Launch admission (D:\Projetos\Session Management\launch-admission.md, user 12-12): inside the mutex, before
# the RAM gate, a launch also checks the machine's ranked waiting list and its queue's hold. While refused
# (there, or by the RAM gate) it keeps a waiting entry, so lower-ranked lanes leave it the RAM it waits for.
# The library is the coordinator's; launchers call it, never a copy. If it cannot be loaded or throws, the
# launch goes on as before admission existed (the RAM gate still guards memory) and the error is reported
# through $launchAdmissionError, for the launcher to log.
$launchAdmissionLibrary = "D:\Projetos\Session Management\admission\launch-admission.ps1"
$launchAdmissionUnavailable = $null   # why admission is off for this process, or $null
$launchAdmissionError = $null         # the last error, for the launcher to log and reset
try { . $launchAdmissionLibrary } catch {
    $launchAdmissionUnavailable = "could not load ${launchAdmissionLibrary}: $($_.Exception.Message)"
    $launchAdmissionError = $launchAdmissionUnavailable
}

function Set-LaunchAdmissionError([string]$Step, $ErrorRecord) {
    $script:launchAdmissionError = "launch admission ($Step) failed: $($ErrorRecord.Exception.Message)"
}

# A ticket for one launch of this process, kept across its retries; $null when admission is unavailable.
function New-LaunchAdmission([string]$Lane, [string]$Name, [double]$DeclaredPeakGb, [double]$ExpectedMinutes) {
    if ($launchAdmissionUnavailable) { return $null }
    try { return New-AdmissionTicket -Lane $Lane -Name $Name -DeclaredPeakGB $DeclaredPeakGb -ExpectedMinutes $ExpectedMinutes }
    catch { Set-LaunchAdmissionError "ticket" $_; return $null }
}

# $null if the launch may go on to its RAM gate, else the refusal text (pause, its queue's hold, or a
# higher-ranked launch waiting). Call it while holding the mutex.
function Test-LaunchAdmission($Ticket) {
    if ($null -eq $Ticket) { return $null }
    try { return Test-Admission $Ticket } catch { Set-LaunchAdmissionError "check" $_; return $null }
}

# After any refusal: writes or refreshes the ticket's waiting entry (the library writes none while paused or held).
function Set-LaunchAdmissionWaiting($Ticket) {
    if ($null -eq $Ticket) { return }
    try { Set-AdmissionWaiting $Ticket } catch { Set-LaunchAdmissionError "waiting entry" $_ }
}

# After the start, or when giving up or no longer waiting for RAM: deletes the ticket's waiting entry.
function Clear-LaunchAdmission($Ticket) {
    if ($null -eq $Ticket) { return }
    try { Clear-Admission $Ticket } catch { Set-LaunchAdmissionError "clear" $_ }
}
