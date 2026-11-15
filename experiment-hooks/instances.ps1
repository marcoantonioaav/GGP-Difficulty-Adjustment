# Shared by pause.ps1 and resume.ps1: which run-matrix.ps1 instances are running (launchers or JVMs).
# Must match run-matrix.ps1's Get-InstanceOf: JVMs carry -Dmatrix.instance=<name>, launchers -Name <name>;
# older ones only --only/-Only, or nothing for the main matrix ("matrix").
function Get-RunningInstances {
    $found = @()
    foreach ($p in Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='powershell.exe'") {
        $cmd = [string]$p.CommandLine
        $isJvm = $p.Name -eq 'java.exe' -and $cmd -match 'main\.ExperimentMatrix' -and $cmd -notmatch '--status|--report'
        $isLauncher = $p.Name -eq 'powershell.exe' -and $cmd -match '-File\s+"?[^"]*run-matrix\.ps1' -and
            $cmd -notmatch '\s-(Stop|Status|Report)\b'
        if (-not ($isJvm -or $isLauncher)) { continue }
        if ($cmd -match '-Dmatrix\.instance=(\S+)') { $found += $matches[1] }
        elseif ($cmd -match '\s-Name\s+"?([^"\s]+)') { $found += $matches[1] }
        elseif ($cmd -match '-(-o|O)nly\s+"([^"]+)"') { $found += (($matches[2].ToLower() -replace '\.lud', '' -replace '[^a-z0-9]+', '-').Trim('-')) }
        else { $found += "matrix" }
    }
    return @($found | Sort-Object -Unique)
}
