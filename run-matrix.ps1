# Runs the whole UCT/Minimax x 100/300-steps experiment matrix in ONE JVM.
#
#   powershell -ExecutionPolicy Bypass -File run-matrix.ps1 -Detach    # start in the background (survives closing the terminal)
#   powershell -ExecutionPolicy Bypass -File run-matrix.ps1            # run in this terminal
#   powershell -ExecutionPolicy Bypass -File run-matrix.ps1 -Status    # progress table
#   powershell -ExecutionPolicy Bypass -File run-matrix.ps1 -Report    # progress + win/draw/loss counts
#   powershell -ExecutionPolicy Bypass -File run-matrix.ps1 -Stop      # stop a running matrix (stays stopped across reboots until the next start)
#
# With -Name <instance> -Only "AGENT:Game.lud[,AGENT:Game.lud...]", the same commands run, or stop, a
# separate instance with only those searches (e.g. ones that need a bigger heap than the matrix), with
# its own files (prefixed with the instance name). The main matrix (instance "matrix") defers those
# searches (build\logs\matrix.deferred) and leaves other instances alone. experiment-hooks\resume.ps1
# knows every instance's settings (since 2026-11-10: "big-trees" for the UCT searches with big trees).
#
# Every finished game is checkpointed. -Stop is graceful (see $stopFile below): Minimax games in
# progress are saved at a move boundary and resume from there; UCT games in progress are replayed.
# A power loss or crash loses the games in progress. The JVM is restarted automatically if it exits
# with an error (e.g. out of memory). Logs: build\logs\.
#
# An unknown or misspelled argument is refused: without the next line PowerShell ignores it, and
# "--help" or "-Stauts" would start a matrix.
[CmdletBinding(PositionalBinding = $false)]
param(
    [int]$Workers = [Math]::Max(1, [int]([Environment]::ProcessorCount / 2)),
    # Main matrix: 768 MB since 2026-11-11 (small-tree searches only, one game at a time; peaks ~500 MB);
    # the big-tree UCT searches run as their own instance with a bigger heap (see experiment-hooks\resume.ps1).
    [string]$Heap = "768m",
    [ValidateSet("Normal", "AboveNormal", "High", "BelowNormal")]
    [string]$Priority = "Normal",   # shared machine: the user approved Normal (2026-10-24) and AboveNormal on pinned cores (2026-11-07); fixed time per move needs a full core
    # Logical CPUs the JVM may run on, as a bit mask (e.g. 0xFC0 = CPUs 6-11); 0 = any CPU.
    [long]$Affinity = 0,
    # Run only these searches ("AGENT:Game.lud", comma-separated) as a separate instance.
    [string]$Only = "",
    # Instance name (default: "matrix", or derived from -Only).
    [string]$Name = "",
    [switch]$Status,
    [switch]$Report,
    [switch]$Detach,
    [switch]$Stop
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

function ConvertTo-InstanceName([string]$text) { ($text.ToLower() -replace '\.lud', '' -replace '[^a-z0-9]+', '-').Trim('-') }
# The main matrix keeps its historical file names; another instance prefixes them with its name.
$instance = if ($Name) { $Name } elseif ($Only) { ConvertTo-InstanceName $Only } else { "matrix" }
$classesDir = if ($instance -ne "matrix") { "build\classes-$instance" } else { "build\classes" }
$gcLog = if ($instance -ne "matrix") { "build/logs/gc-$instance.log" } else { "build/logs/gc.log" }

$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$cp = "$classesDir;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar"
$logDir = Join-Path $PSScriptRoot "build\logs"
$launcherLog = Join-Path $logDir $(if ($instance -ne "matrix") { "$instance.launcher.log" } else { "launcher.log" })
$doneFile = Join-Path $logDir "$instance.done"
# Written by -Stop, removed by the next start: a stopped matrix stays stopped across reboots.
$pausedFile = Join-Path $logDir "$instance.paused"
# Searches not to start ("AGENT:Game.lud" per line), e.g. one that needs more memory than the JVM has.
$deferFile = "build/logs/matrix.deferred"
New-Item -ItemType Directory -Force $classesDir, $logDir | Out-Null

function Log([string]$message) {
    $line = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $message"
    Write-Host $line
    # Retried, and never fatal: with ErrorActionPreference Stop, a log file held for a moment (an
    # indexer or a reader; seen with cpu-load.csv on 2026-11-11) would otherwise crash the launcher and
    # leave its JVM unsupervised.
    for ($try = 0; $try -lt 10; $try++) {
        try { Add-Content -Path $launcherLog -Value $line -Encoding UTF8 -ErrorAction Stop; return }
        catch { Start-Sleep -Milliseconds 200 }
    }
    Write-Host "(could not write the line above to $launcherLog)"
}

# Starts a process through WMI, so it is not a child of this terminal/session, and with no window:
# with Windows Terminal as the default terminal, -WindowStyle Hidden alone still opens a visible tab
# (seen 2026-11-11); ShowWindow = 0 keeps it in a hidden classic console instead.
function Start-Detached([string]$commandLine) {
    $startup = New-CimInstance -ClassName Win32_ProcessStartup -ClientOnly -Property @{ ShowWindow = [uint16]0 }
    Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
        CommandLine = $commandLine; CurrentDirectory = $PSScriptRoot; ProcessStartupInformation = $startup }
}

# The instance a launcher or JVM belongs to: JVMs carry -Dmatrix.instance, launchers -Name; older
# ones (before 2026-11-10) only --only/-Only, or nothing for the main matrix.
function Get-InstanceOf([string]$commandLine) {
    if ($commandLine -match '-Dmatrix\.instance=(\S+)') { return $matches[1] }
    if ($commandLine -match '\s-Name\s+"?([^"\s]+)') { return $matches[1] }
    if ($commandLine -match '-(-o|O)nly\s+"([^"]+)"') { return ConvertTo-InstanceName $matches[2] }
    return "matrix"
}
function Test-ThisInstance([string]$commandLine) { return (Get-InstanceOf $commandLine) -eq $instance }

function Find-MatrixJvm {
    Get-CimInstance Win32_Process -Filter "Name like 'java%.exe'" |
        Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' -and
            (Test-ThisInstance $_.CommandLine) }
}

# A process whose command line Windows will not show cannot be ruled out as this matrix's JVM (the resume
# before sign-in runs in another session). Any java process like that, still there after $Seconds s (one just
# starting or exiting is unreadable for a moment), is returned, so callers refuse instead of assuming that
# nothing runs. Launchers need no such check: they hold the instance lock.
function Find-UnreadableJava([int]$Seconds = 5) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ($true) {
        $unreadable = @(Get-CimInstance Win32_Process -Filter "Name like 'java%.exe'" | Where-Object { -not $_.CommandLine })
        if ($unreadable.Count -eq 0 -or (Get-Date) -ge $deadline) { return $unreadable }
        Start-Sleep -Milliseconds 500
    }
}

# Graceful stop (pause contract of D:\Projetos\Session Management, 2026-11-14): -Stop creates this file;
# the JVM (--stop-file) stops every game at its next move boundary, saves the Minimax games in progress
# (they resume from that ply), drops the UCT ones (replayed: their reused search tree cannot be saved;
# user decision 2026-11-14), checkpoints, and exits with code 4. Removed when the launcher starts.
$stopFile = Join-Path $logDir "$instance.stop"
# How long -Stop waits for that before killing the JVM (a move takes at most ~50 s of wall time).
$gracefulStopSeconds = 110

function Find-Launchers {
    Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
        Where-Object { $_.CommandLine -match 'run-matrix\.ps1' -and $_.CommandLine -notmatch '\s-Stop' -and
            $_.ProcessId -ne $PID -and (Test-ThisInstance $_.CommandLine) }
}

# Exit codes (pause contract): 0 = stopped with everything saved, 2 = had to kill the JVM (games in
# progress lost), 1 = could not stop it.
# Kills this instance's launchers and the compiler they may be running. A launcher killed while compiling
# would leave its javac running as an orphan, still writing the classes directory while a later launcher
# compiles and starts a JVM from it. Only verified children: parent PID plus a creation time after the
# launcher's (pitfalls: never taskkill /T).
function Stop-Launchers {
    foreach ($l in @(Find-Launchers)) {
        $children = @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($l.ProcessId) AND Name='javac.exe'" |
            Where-Object { $_.CreationDate -ge $l.CreationDate })
        Stop-Process -Id $l.ProcessId -Force -ErrorAction SilentlyContinue
        Write-Host "Stopped launcher PID $($l.ProcessId)"
        foreach ($c in $children) {
            Stop-Process -Id $c.ProcessId -Force -ErrorAction SilentlyContinue
            Log "Stopped launcher $($l.ProcessId)'s compiler (javac PID $($c.ProcessId)); the next start recompiles everything."
        }
    }
}

function Request-Stop {
    Set-Content -Path $stopFile -Value "stop requested $(Get-Date -Format s)" -Encoding ASCII
}

# Stops this instance's running JVMs through the stop file; returns 0 (none running, or all stopped with
# their state saved) or 2 (one had to be killed).
function Stop-MatrixJvm {
    if (@(Find-MatrixJvm).Count -eq 0) { return 0 }
    # Rewritten here too: a launcher that was just starting deletes the stop file at its start.
    Request-Stop
    Log "Graceful stop requested ($stopFile); waiting up to $gracefulStopSeconds s for the JVM to save its state."
    $deadline = (Get-Date).AddSeconds($gracefulStopSeconds)
    while ((Get-Date) -lt $deadline -and @(Find-MatrixJvm).Count -gt 0) { Start-Sleep -Seconds 2 }
    $left = @(Find-MatrixJvm)
    if ($left.Count -eq 0) {
        Log "JVM stopped gracefully: Minimax games in progress saved, UCT games in progress dropped (replayed later)."
        return 0
    }
    # Launchers first, so none restarts the JVM.
    Stop-Launchers
    # (Not fatal if it exited meanwhile: the final check below reports anything still running.)
    $left | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    # (Not $workers: PowerShell names are case-insensitive, and $Workers is an [int] parameter.)
    $slotCount = "?"
    try {
        $mask = [Convert]::ToInt64(((Get-Content (Join-Path $logDir "$instance.affinity") -Raw).Trim() -replace '^0[xX]', ''), 16)
        $slotCount = 0; while ($mask -ne 0) { $slotCount += $mask -band 1; $mask = $mask -shr 1 }
    } catch {}
    Log "FORCED stop: the JVM did not stop within $gracefulStopSeconds s and was killed. Lost: the games in progress (up to $slotCount, one per game slot; see this instance's audit log for the last ones recorded)."
    return 2
}

if ($Stop) {
    # Written first, even with no JVM running: a launcher about to start one sees it and starts nothing, and
    # a JVM born during this stop exits at its first chance (pitfall 2026-11-15: a pause right after a
    # launch can miss a child still being born).
    Request-Stop
    $code = Stop-MatrixJvm
    # A launcher waiting between restarts or for the machine-wide pause has nothing to save.
    $deadline = (Get-Date).AddSeconds(15)
    while ((Get-Date) -lt $deadline -and @(Find-Launchers).Count -gt 0) { Start-Sleep -Seconds 1 }
    Stop-Launchers
    # A launcher killed while launching can leave a JVM born after the scans above. JVMs are found by
    # command line (instance name), not by parent, so an orphan is found too. Re-scan 3 x 400 ms, and
    # again after stopping any found.
    $quietScans = 0
    while ($quietScans -lt 3) {
        Start-Sleep -Milliseconds 400
        if (@(Find-MatrixJvm).Count -gt 0) {
            Log "A JVM appeared after the launchers were stopped; stopping it too."
            $code = [Math]::Max($code, (Stop-MatrixJvm))
            $quietScans = 0
        } else {
            $quietScans++
        }
    }
    Remove-Item $stopFile -ErrorAction SilentlyContinue
    Set-Content -Path $pausedFile -Value "stopped $(Get-Date -Format s)" -Encoding UTF8
    if (@(Find-MatrixJvm).Count -gt 0 -or @(Find-Launchers).Count -gt 0) {
        Log "Could not stop $instance."
        exit 1
    }
    $unreadable = @(Find-UnreadableJava)
    if ($unreadable.Count -gt 0) {
        Log "Cannot tell whether $instance stopped: the command line of java PID $(($unreadable | ForEach-Object ProcessId) -join ', ') is unreadable."
        exit 1
    }
    Log "Stopped by -Stop; not resumed at logon until the next start."
    exit $code
}

if ($Detach) {
    $self = Join-Path $PSScriptRoot "run-matrix.ps1"
    $cmd = "powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$self`" -Workers $Workers -Heap $Heap -Priority $Priority -Affinity $Affinity"
    $cmd += " -Name $instance"
    if ($Only) { $cmd += " -Only `"$Only`"" }
    $r = Start-Detached $cmd
    if ($r.ReturnValue -ne 0) { throw "Could not start detached launcher (WMI code $($r.ReturnValue))" }
    Write-Host "Detached launcher started, PID $($r.ProcessId). Log: $launcherLog"
    exit 0
}

function Compile([string]$outDir, [string]$srcDir = "src\main") {
    New-Item -ItemType Directory -Force $outDir | Out-Null
    $global:LASTEXITCODE = $null   # never a stale code if javac does not run (pitfall 2026-11-15)
    & "$jdk\javac.exe" -encoding UTF-8 -nowarn -d $outDir -cp "lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" (Get-ChildItem "$srcDir\*.java").FullName
    if ($LASTEXITCODE -ne 0) { throw "Compilation failed" }
}

# While build\matrix-src exists, the matrix is built from it instead of src\
# (a frozen copy, so a restart after a power cut runs the same code while
# src\ is edited). The 2026-10-28 freeze was retired on 2026-11-08 (kept as
# build\matrix-src-frozen-20261028) when the CPU-time budget was introduced.
$matrixSrc = if (Test-Path "build\matrix-src\main") { "build\matrix-src\main" } else { "src\main" }

if ($Status -or $Report) {
    # Separate output folder: never replace classes under a running experiment JVM.
    Compile "build\status-classes"
    $mode = if ($Report) { "--report" } else { "--status" }
    $global:LASTEXITCODE = $null
    & "$jdk\java.exe" -cp "build\status-classes;lib\Ludii-1.3.2.jar;lib\commons-math3-3.6.1.jar" main.ExperimentMatrix $mode --defer-file $deferFile
    exit $(if ($null -eq $LASTEXITCODE) { 1 } else { $LASTEXITCODE })
}

# One launcher per instance, across sign-in sessions (the logon task and a start-up task can run this within
# seconds of each other): an OS file lock held until this process ends, released even if it is killed. Taken
# before anything is changed; a second launcher would empty the classes folder of the running JVM.
function Enter-InstanceLock {
    try { return [IO.File]::Open((Join-Path $logDir "$instance.instance.lock"), 'OpenOrCreate', 'ReadWrite', 'None') } catch { return $null }
}
$instanceLock = Enter-InstanceLock
if ($null -eq $instanceLock) {
    Log "Another launcher of instance $instance holds its lock; this one (PID $PID) exits."
    exit 5
}
$unreadable = @(Find-UnreadableJava)
if ($unreadable.Count -gt 0) {
    Log "Not starting: the command line of java PID $(($unreadable | ForEach-Object ProcessId) -join ', ') is unreadable, so it could be this instance's JVM."
    exit 6
}

# The old one-experiment entry points write the same checkpoints.
# (java.exe running those classes only: a javac compiling BinarySearchAutoDifficultyAdjustment.java is not one.)
$old = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" |
    Where-Object { $_.CommandLine -match '\smain\.(Minimax)?BinarySearchAutoDifficultyAdjustment\b' }
if ($old) {
    $old | ForEach-Object { Log "Running: PID $($_.ProcessId) $($_.CommandLine)" }
    throw "Stop the old experiment JVM(s) above first (they would write the same checkpoints)."
}
if (Find-MatrixJvm) { throw "This ExperimentMatrix instance ($instance) is already running." }
# Nor may a second launcher of this instance run: both would empty and rebuild the same classes folder
# (each instance has its own: build\classes for "matrix", build\classes-<instance> for the others).
# A -Detach, -Status or -Report call of this script is not a launcher.
# One that has just lost the lock above is given time to exit.
$deadline = (Get-Date).AddSeconds(20)
do {
    $otherLaunchers = @(Find-Launchers | Where-Object { $_.CommandLine -notmatch '\s-(Detach|Status|Report)\b' })
    if ($otherLaunchers.Count -eq 0 -or (Get-Date) -ge $deadline) { break }
    Start-Sleep -Milliseconds 500
} while ($true)
if ($otherLaunchers.Count -gt 0) {
    throw "Another launcher of instance $instance is running (PID $(($otherLaunchers | ForEach-Object ProcessId) -join ', '))."
}
# The CPU mask lives in build\logs\<instance>.affinity, so the machine's coordinator
# can change it while the matrix runs: it sets the JVM's affinity live and
# writes the new mask there; the JVM re-reads the file and keeps one game slot
# per CPU of the mask, and every restart uses the current mask. An explicit
# -Affinity replaces the file. With a mask, -Workers is ignored.
$affinityFile = Join-Path $logDir "$instance.affinity"
$allCpus = (1L -shl [Environment]::ProcessorCount) - 1

function Test-Affinity([long]$mask) {
    return $mask -gt 0 -and ($mask -band -bnot $allCpus) -eq 0
}

function Read-AffinityFile {
    # The coordinator rewrites this file live: one that vanished or is empty between the check and the
    # read means "no mask from the file" (the current one is kept), not an error that ends the launcher.
    $raw = $null
    try { $raw = Get-Content $affinityFile -Raw -ErrorAction Stop } catch { return 0L }
    if (-not $raw) { return 0L }
    $text = $raw.Trim()
    try { $mask = [Convert]::ToInt64(($text -replace '^0[xX]', ''), 16) } catch { $mask = 0L }
    if (Test-Affinity $mask) { return $mask }
    Log "Ignoring $affinityFile`: '$text' is not a mask of this machine's CPUs."
    return 0L
}

function Count-Cpus([long]$mask) {
    $count = 0
    while ($mask -ne 0) { $count += $mask -band 1; $mask = $mask -shr 1 }
    return $count
}

if ($Affinity -ne 0) {
    if (-not (Test-Affinity $Affinity)) {
        throw ("Affinity 0x{0:X} names CPUs this machine does not have (all CPUs: 0x{1:X})." -f $Affinity, $allCpus)
    }
    Set-Content -Path $affinityFile -Value ("0x{0:X}" -f $Affinity) -Encoding ASCII
}
# Pinned from birth: the launcher pins itself to the instance's mask, so its javac and its JVMs inherit
# the mask when they are created (a JVM pinned after Start-Process ran unpinned for its first moments,
# and javac, ~10 s of CPU, not at all: on an SMT sibling of a running game it would load that game's core).
# The mask can change live (the affinity file), so this runs again before each launch.
$launcherHomeMask = 0x3CL   # where the launcher waits while its JVM runs (see the launch loop)
function Set-LauncherAffinity {
    $mask = if ($Affinity -ne 0) { $Affinity } else { Read-AffinityFile }
    if ($mask -ne 0) { [Diagnostics.Process]::GetCurrentProcess().ProcessorAffinity = [IntPtr]$mask }
}
Set-LauncherAffinity
# A stop file left from an earlier stop is stale. Removed before compiling, so that a -Stop arriving from
# here on is seen by the check before each JVM launch.
Remove-Item $stopFile -ErrorAction SilentlyContinue
# A clean build: no class file left from a compile killed half-way, or from a source since deleted, can
# reach the JVM. Safe here: no JVM of this instance is running (checked above), and every JVM starts only
# after this launcher's own compile succeeded.
if (Test-Path $classesDir) { Remove-Item (Join-Path $classesDir "*") -Recurse -Force }
Compile $classesDir $matrixSrc
# Digest of the compiled source (file names and contents): a game suspended by a graceful stop is
# continued only by the same code; otherwise it is replayed from the start (pause-contract pitfall
# "changing code under a paused or running job mixes versions", 2026-11-14).
$sha = [Security.Cryptography.SHA256]::Create()
$fileHashes = (Get-ChildItem "$matrixSrc\*.java" | Sort-Object Name | ForEach-Object { "$($_.Name)=$((Get-FileHash $_.FullName -Algorithm SHA256).Hash)" }) -join ";"
$codeDigest = (-join ($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($fileHashes)) | ForEach-Object { $_.ToString("x2") })).Substring(0, 16)
Log "Compiled the matrix from $matrixSrc into $classesDir (code digest $codeDigest)"

# Per-CPU load log for the quiet-sibling rule (main.CoreLoadMonitor): one sampler for all
# instances, pinned to core 3 (CPUs 6-7, kept free of games); games are replayed while it is down.
$loadLog = "build/logs/cpu-load.csv"
function Start-LoadSampler {
    # Only a process running the sampler file, not one whose command merely mentions it.
    $running = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
        Where-Object { $_.CommandLine -match '-File\s+"?[^"]*sample-cpu-load\.ps1' }
    if ($running) { return }
    $sampler = Join-Path $PSScriptRoot "sample-cpu-load.ps1"
    $r = Start-Detached "powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File `"$sampler`""
    if ($r.ReturnValue -ne 0) { Log "Could not start the CPU load sampler (WMI code $($r.ReturnValue))"; return }
    # Not fatal if this fails (e.g. the sampler already exited): the launcher checks the sampler every
    # minute and starts it again. One still running unpinned is stopped, never left on the game cores.
    try { (Get-Process -Id $r.ProcessId -ErrorAction Stop).ProcessorAffinity = [IntPtr][long]0xC0 }
    catch {
        Log "Could not pin the CPU load sampler PID $($r.ProcessId) ($($_.Exception.Message)); stopping it if it runs."
        Stop-Process -Id $r.ProcessId -Force -ErrorAction SilentlyContinue
        return
    }
    Log "CPU load sampler started: PID $($r.ProcessId), CPUs 0xC0, log $loadLog"
}
Start-LoadSampler

Remove-Item $doneFile, $pausedFile -ErrorAction SilentlyContinue
if (-not $Only) {
    # Lets resume-experiments.ps1 (logon task) restart the matrix after a reboot.
    Set-Content -Path (Join-Path $logDir "matrix.enabled") -Value "enabled $(Get-Date -Format s)" -Encoding UTF8
}

$jvmOptions = @(
    # Fixed, pre-touched heap: a heap that shrinks and regrows makes Windows zero newly committed
    # pages all the time (kernel time that lands on our cores' SMT siblings; ~4,000 faults/s on
    # 2026-11-08). The full heap stays resident instead.
    "-Xms$Heap", "-Xmx$Heap", "-XX:+AlwaysPreTouch",
    "-XX:+UseG1GC",
    "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1", "-XX:CICompilerCount=2",
    "-XX:+ExitOnOutOfMemoryError",
    "-Xlog:gc:file=${gcLog}:time,uptime:filecount=3,filesize=20m",
    "-Dfile.encoding=UTF-8", "-Dmatrix.instance=$instance", "-Dmatrix.codeDigest=$codeDigest",
    "-cp", $cp, "main.ExperimentMatrix"
)
# Main matrix only (user decision 2026-11-18, GC pilot rounds 1-3; see src\main\MoveBoundaryGc.java): promote
# after one young GC, collect at the move boundary above 50% old gen, fixed IHOP 80 as G1's fallback. Not
# for big-trees: its 1-1.5 GB live trees were not tested, and a full collection costs more there.
if ($instance -eq "matrix") {
    $gcIndex = [Array]::IndexOf($jvmOptions, "-XX:+UseG1GC")
    $jvmOptions = @($jvmOptions[0..$gcIndex]) +
        @("-XX:-G1UseAdaptiveIHOP", "-XX:InitiatingHeapOccupancyPercent=80", "-XX:MaxTenuringThreshold=1", "-Dmatrix.moveBoundaryGc=0.50") +
        @($jvmOptions[($gcIndex + 1)..($jvmOptions.Count - 1)])
}
# Game names contain spaces: quoted for the java command line.
$searchArgs = if ($Only) { @($Only -split ',' | ForEach-Object { "--only", "`"$($_.Trim())`"" }) } else { @("--defer-file", $deferFile) }

# The machine-wide pause of D:\Projetos\Session Management (pause-all.ps1 / resume-all.ps1): while
# its flag exists, no experiment JVM may start, so the launcher waits (resume-all.ps1 starts this
# launcher through experiment-hooks\resume.ps1 before it removes the flag).
$pauseAllFlag = "D:\Projetos\Session Management\paused.flag"
function Wait-WhilePausedAll {
    if (-not (Test-Path $pauseAllFlag)) { return }
    Log "Waiting: $pauseAllFlag exists (machine-wide pause)."
    while (Test-Path $pauseAllFlag) { Start-Sleep -Seconds 10 }
    Log "Machine-wide pause over; starting."
}

# Launch gate (pitfall 2026-11-15, "A RAM gate passes while a job you just started is still growing"):
# a JVM starts only with its peak (fixed, pre-touched heap + ~350 MB non-heap) plus 2.5 GB physical
# memory free, read inside a lock shared by every instance's launcher (build\logs\launch.lock). The lock
# is held until the new JVM has pre-touched its heap (or 60 s), so a second launcher (resume.ps1 starts
# instances back to back) sees the first JVM's real size. An OS file lock: released if the holder dies.
$launchLock = Join-Path $logDir "launch.lock"
# 2.5 GB must stay free while the JVM runs (policy.md, 2026-11-17: a floor, not a start threshold).
$launchHeadroomMb = 2500
$heapMb = if ($Heap -match '^(\d+)[mM]$') { [int]$matches[1] } elseif ($Heap -match '^(\d+)[gG]$') { 1024 * [int]$matches[1] } else { throw "Heap '$Heap' is not <n>m or <n>g" }
$jvmPeakMb = $heapMb + 350
function Get-FreeMb {
    try { return [int](Get-Counter '\Memory\Available MBytes' -ErrorAction Stop).CounterSamples[0].CookedValue } catch { return 0 }
}
# Pitfall 2026-11-17, "Spacing doesn't cover a job that has shrunk since its peak": a running JVM whose
# working set is below its peak (e.g. trimmed by Windows) makes free RAM look larger than it is. Returns
# the sum over every running matrix JVM (all instances) of max(0, its peak - its working set). Its peak is
# max(declared, own peak so far): declared as for this launcher's own (-Xmx + 350 MB non-heap), so a young
# JVM still growing reserves its full growth (pitfall 2026-11-21, "A reserve computed only from observed
# peaks is ~0 for a job that is still growing"); its own peak so far covers a JVM that outgrew its declaration.
# JVMs whose PID is a key of $ExcludePids (already reserved through the machine-wide registry) are skipped,
# so the local check covers only matrix JVMs started before the registry existed.
function Get-RunningShortfallMb([hashtable]$ExcludePids = @{}) {
    $total = 0
    foreach ($jvm in @(Get-CimInstance Win32_Process -Filter "Name like 'java%.exe'" |
            Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' -and $_.CommandLine -notmatch '--status|--report' -and
                -not $ExcludePids.ContainsKey([int]$_.ProcessId) })) {
        if ($jvm.CommandLine -notmatch '-Xmx(\d+)([mMgG])') { continue }
        $declaredMb = [int]$matches[1] * $(if ($matches[2] -match '[gG]') { 1024 } else { 1 }) + 350
        $ownPeakMb = [int]($jvm.PeakWorkingSetSize / 1KB)   # Win32_Process reports PeakWorkingSetSize in KB
        $peakMb = [Math]::Max($declaredMb, $ownPeakMb)
        $total += [Math]::Max(0, $peakMb - [int]($jvm.WorkingSetSize / 1MB))
    }
    return $total
}
function Enter-LaunchLock {
    while ($true) {
        try { return [IO.File]::Open($launchLock, 'OpenOrCreate', 'ReadWrite', 'None') } catch { Start-Sleep -Seconds 2 }
    }
}
# Machine-wide: the Global\ExperimentLaunch mutex, held with launch.lock from the free-RAM read until the new
# JVM has grown (Wait-ProcessGrown: ~90% of its heap pre-touched and no longer rising, at most 60 s).
. (Join-Path $PSScriptRoot "experiment-launch.ps1")

# Runtime memory guard (pitfall 2026-11-18, "A default peak for undeclared jobs lets a big job through": a
# launch gate cannot stop a job that outgrows its declaration, so every launcher also guards at run time).
# While the JVM runs: if free RAM stays under $guardFreeMb for $guardSeconds, stop it gracefully, as -Stop
# does (Minimax games in progress saved, UCT ones dropped); kill it if it has not stopped after
# $gracefulStopSeconds. Either way the launcher then writes <instance>.paused and exits: nothing restarts
# until someone starts it again. Also restarts the load sampler if it died (without it every game counts
# as unknown load and is replayed). Returns $true if the guard stopped the JVM.
# Disk guard, the same way (pitfall 2026-11-19, the full-D: entry: a disk check in the launcher and at run
# time): checkpoints and logs go to this project's drive, and a save that fails on a full disk loses the
# game, so the JVM is stopped while a save still fits (one needs a few KB; the matrix writes ~50 MB a day).
$guardFreeMb = 1500
$guardSeconds = 15
$projectDrive = Split-Path -Qualifier $PSScriptRoot
$diskStartMb = 2048   # launch gate
$diskGuardMb = 1024   # runtime guard
function Get-FreeDiskMb {
    # -1 = could not be read: no evidence either way
    try { return [long]([IO.DriveInfo]::new($projectDrive).AvailableFreeSpace / 1MB) } catch { return -1 }
}
function Wait-JvmWithGuards($process) {
    $lowSince = $null
    $killAt = $null
    $samplerCheckedAt = Get-Date
    while (-not $process.WaitForExit(5000)) {
        if (((Get-Date) - $samplerCheckedAt).TotalSeconds -ge 60) { Start-LoadSampler; $samplerCheckedAt = Get-Date }
        if ($killAt) {
            if ((Get-Date) -ge $killAt) {
                Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
                $null = $process.WaitForExit(10000)
            }
            continue
        }
        $reason = $null
        $disk = Get-FreeDiskMb
        if ($disk -ge 0 -and $disk -lt $diskGuardMb) {
            $reason = "Disk guard: only $disk MB free on $projectDrive (under $diskGuardMb MB)"
        }
        $free = Get-FreeMb   # 0 = the counter could not be read: no evidence either way
        if ($free -gt 0 -and $free -lt $guardFreeMb) {
            if ($null -eq $lowSince) { $lowSince = Get-Date }
            elseif (((Get-Date) - $lowSince).TotalSeconds -ge $guardSeconds) {
                $reason = "Memory guard: free RAM under $guardFreeMb MB for $guardSeconds s ($free MB now)"
            }
        } elseif ($free -gt 0) {
            $lowSince = $null
        }
        if ($reason) {
            Log "${reason}; stopping the JVM gracefully (up to $gracefulStopSeconds s)."
            Request-Stop
            $killAt = (Get-Date).AddSeconds($gracefulStopSeconds)
        }
    }
    return ($null -ne $killAt)
}

# Launch admission (experiment-launch.ps1): one ticket per JVM launch, kept across this launcher's retries
# (same PID, so its waiting entry and its "since" persist) and cleared once the JVM starts. The JVM runs for
# days, so any expected time over the backfill limit (10 min) states it; it never backfills.
$admissionLane = "matrix"
$admissionExpectedMinutes = 10080
$admission = $null
$waitingForAdmission = $false
function Write-AdmissionErrorLog {
    if ($launchAdmissionError) { Log "$launchAdmissionError; launching without it (the RAM gate still applies)."; $script:launchAdmissionError = $null }
}

$restarts = 0
$waitingForMemory = $false
$waitingForDisk = $false
while ($true) {
    # A paused launch must not block other lanes: drop the waiting entry while the machine-wide pause lasts.
    if ($admission -and (Test-Path $pauseAllFlag)) { Clear-LaunchAdmission $admission }
    Wait-WhilePausedAll
    $fileMask = Read-AffinityFile
    if ($fileMask -ne 0) {
        $Affinity = $fileMask
        $Workers = Count-Cpus $Affinity
    }
    Set-LauncherAffinity
    Start-LoadSampler
    $jvmArgs = $jvmOptions + @("--workers", "$Workers", "--cpu-load-file", $loadLog,
        "--stop-file", ($stopFile -replace '\\', '/')) + $searchArgs
    if ($Affinity -ne 0) { $jvmArgs += @("--cpu-mask-file", ($affinityFile -replace '\\', '/')) }
    # Checked right before launching (pitfall: waiters that launch work check the cancel file first). This
    # launcher deleted the stop file when it started, so one here means a -Stop is in progress.
    if (Test-Path $stopFile) {
        Log "Stop requested before the JVM was launched; not starting it."
        Clear-LaunchAdmission $admission
        Set-Content -Path $pausedFile -Value "stopped $(Get-Date -Format s)" -Encoding UTF8
        break
    }
    $lock = Enter-LaunchLock
    $launchMutex = $null
    try {
        # The machine-wide pause may have begun since the check at the top of this loop: back to waiting.
        if (Test-Path $pauseAllFlag) { continue }
        $launchMutex = Enter-ExperimentLaunch { (Test-Path $pauseAllFlag) -or (Test-Path $stopFile) }
        if ($null -eq $launchMutex) { continue }   # pause or stop while waiting: handled at the top of the loop
        $disk = Get-FreeDiskMb
        if ($disk -ge 0 -and $disk -lt $diskStartMb) {
            if (-not $waitingForDisk) {
                Log "Waiting for disk space: $disk MB free on $projectDrive, need $diskStartMb."
                $waitingForDisk = $true
            }
            # Waiting for disk, not for RAM: no waiting entry, so other lanes are not held back for it.
            Clear-LaunchAdmission $admission
            Exit-ExperimentLaunch $launchMutex; $launchMutex = $null
            $lock.Dispose(); $lock = $null
            Start-Sleep -Seconds 30
            continue
        }
        if ($waitingForDisk) { Log "Disk space available ($disk MB free)."; $waitingForDisk = $false }
        # Launch admission, before the RAM gate (launch-admission.md): pause, hold, then rank.
        if ($null -eq $admission) {
            $admission = New-LaunchAdmission -Lane $admissionLane -Name "ggp-difficulty-matrix-$instance" `
                -DeclaredPeakGb ($jvmPeakMb / 1024.0) -ExpectedMinutes $admissionExpectedMinutes
        }
        $refusal = Test-LaunchAdmission $admission
        Write-AdmissionErrorLog
        if ($refusal) {
            if (-not $waitingForAdmission) { Log "Waiting for launch admission: $refusal"; $waitingForAdmission = $true }
            Set-LaunchAdmissionWaiting $admission
            Write-AdmissionErrorLog
            Exit-ExperimentLaunch $launchMutex; $launchMutex = $null
            $lock.Dispose(); $lock = $null
            Start-Sleep -Seconds 30
            continue
        }
        if ($waitingForAdmission) { Log "Launch admitted."; $waitingForAdmission = $false }
        $free = Get-FreeMb
        # Reserve for jobs still below their peaks: every project's registered jobs (running-jobs.md), plus
        # any matrix JVM not in the registry (the local check, kept as the spec asks).
        $registry = Get-RegisteredJobsReserve
        $shortfall = Get-RunningShortfallMb $registry.Pids
        $needMb = $jvmPeakMb + $launchHeadroomMb + $registry.ReserveMb + $shortfall
        if ($free -lt $needMb) {
            if (-not $waitingForMemory) {
                Log ("Waiting for memory: $free MB free, need {0:F0} (JVM peak ~$jvmPeakMb + $launchHeadroomMb headroom + {1:F0} MB reserve for $($registry.Live) registered jobs + $shortfall MB unregistered matrix JVMs; $($registry.Skipped) unreadable registry entries skipped)." -f $needMb, $registry.ReserveMb)
                $waitingForMemory = $true
            }
            Set-LaunchAdmissionWaiting $admission
            Write-AdmissionErrorLog
            Exit-ExperimentLaunch $launchMutex; $launchMutex = $null
            $lock.Dispose(); $lock = $null
            Start-Sleep -Seconds 30
            continue
        }
        if ($waitingForMemory) { Log "Memory available ($free MB free); starting."; $waitingForMemory = $false }
        if (Test-Path $stopFile) { continue }   # handled at the top of the loop
        $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
        $out = "build\logs\$instance-$stamp.out.log"
        $err = "build\logs\$instance-$stamp.err.log"
        $p = Start-Process -FilePath "$jdk\java.exe" -ArgumentList $jvmArgs -NoNewWindow -PassThru `
            -RedirectStandardOutput $out -RedirectStandardError $err
        # Windows PowerShell 5.1 loses a Start-Process -PassThru exit code unless the handle is read while
        # the process runs (seen 2026-11-14: a graceful stop's code 4 read as empty and taken for a crash).
        $null = $p.Handle
        # Started: this launch no longer waits. The next launch (a restart) gets a new ticket.
        Clear-LaunchAdmission $admission
        $admission = $null
        # Registered while the mutex is held, so the next gate on the machine already reserves this JVM's growth.
        $registeredTicks = $null
        try {
            Register-RunningJob $p ($jvmPeakMb / 1024.0) "GGP difficulty matrix, instance $instance"
            $registeredTicks = [long]$p.StartTime.ToFileTimeUtc()
        } catch {
            if (-not $p.HasExited) { Log "Could not register JVM PID $($p.Id) in the running-jobs registry: $($_.Exception.Message)" }
        }
        # A JVM that exits at once (bad argument, no memory) makes these throw; under ErrorActionPreference
        # Stop that ended the launcher and lost the JVM's exit code (pitfall 2026-11-15). An exited JVM goes
        # on to the normal exit-code handling below; one that runs but cannot be configured is stopped
        # (it must not run unpinned or at the wrong priority) and handled as a failed start.
        try {
            $p.PriorityClass = $Priority
            if ($Affinity -ne 0) { $p.ProcessorAffinity = [IntPtr]$Affinity }
        } catch {
            if ($p.HasExited) {
                Log "JVM PID $($p.Id) exited before it could be configured (exit code $($p.ExitCode))."
            } else {
                Log "Could not set JVM PID $($p.Id)'s priority/affinity ($($_.Exception.Message)); stopping it."
                Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue
                $null = $p.WaitForExit(10000)
            }
        }
        Wait-ProcessGrown $p ([long](0.9 * $heapMb * 1MB))
        # Off the game's CPU once its JVM runs: the launcher's per-minute checks (process queries, log
        # writes) must not run beside the timed game. CCX0 (0x3C), not core 0 (0x3) and not core 3
        # (0xC0, the sampler's); its next launch pins it to the instance's mask again first.
        if ($Affinity -ne 0) { [Diagnostics.Process]::GetCurrentProcess().ProcessorAffinity = [IntPtr]$launcherHomeMask }
    } finally {
        Exit-ExperimentLaunch $launchMutex
        if ($lock) { $lock.Dispose() }
    }
    $cpus = if ($Affinity -ne 0) { "0x{0:X}" -f $Affinity } else { "any" }
    Log "JVM PID $($p.Id) started: $Workers workers, heap $Heap, priority $Priority, CPUs $cpus, stdout $out"
    $guardStopped = Wait-JvmWithGuards $p
    if ($null -ne $registeredTicks) { Unregister-RunningJob $p.Id $registeredTicks }
    if ($guardStopped -and $p.ExitCode -ne 4) {
        Log "FORCED stop by a guard: the JVM did not stop within $gracefulStopSeconds s and was killed (exit code $($p.ExitCode)). Lost: its games in progress."
        Set-Content -Path $pausedFile -Value "stopped by a guard $(Get-Date -Format s)" -Encoding UTF8
        break
    }
    if ($p.ExitCode -eq 0) {
        Log "All searches finished."
        Set-Content -Path $doneFile -Value "finished $(Get-Date -Format s)" -Encoding UTF8
        break
    }
    if ($p.ExitCode -eq 4) {
        # Graceful stop (-Stop, which also writes the .paused file and reports to the caller).
        Log "JVM stopped on request with its state saved (exit code 4)."
        Set-Content -Path $pausedFile -Value "stopped $(Get-Date -Format s)" -Encoding UTF8
        break
    }
    if ($p.ExitCode -eq 3) {
        # Not done: the deferred searches still have to run. Treated like -Stop (no logon resume).
        Log "All searches finished except the deferred ones ($deferFile); stopping. Remove them from that file and start again to run them."
        Set-Content -Path $pausedFile -Value "only deferred searches left $(Get-Date -Format s)" -Encoding UTF8
        break
    }
    $restarts++
    Log "JVM exited with code $($p.ExitCode) (restart #$restarts); restarting in 60 s. See $err"
    if ($restarts -ge 20) {
        Log "Too many restarts, giving up."
        Set-Content -Path $doneFile -Value "gave up after $restarts restarts $(Get-Date -Format s)" -Encoding UTF8
        exit 1
    }
    Start-Sleep -Seconds 60
}
