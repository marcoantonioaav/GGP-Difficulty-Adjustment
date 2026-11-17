# GC pilot round 3 (2026-11-17): round 2's winner (MaxTenuringThreshold=1 + a collection at the move
# boundary above 50% old gen, fixed IHOP 80) against the matrix's current settings, on searches other than
# UCT Go, because tenuring is JVM-wide. Per search: record a line, then replay it under both settings.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File pilots\gc\run-round3.ps1 -Mask 0x100 [-Plies 40]
#
# Stops at the first search whose runner fails or is stopped (paused.flag, low memory) and exits with its
# code. Results: build\pilot-gc\gc-pilot-round3.csv (analyse per search with analyse-gc-pilot.py, using
# "<agent>-<game>-r3-current" as the reference label).
param(
    [Parameter(Mandatory = $true)][long]$Mask,
    [ValidateSet("Normal", "BelowNormal")][string]$Priority = "Normal",
    [int]$Plies = 40
)
$ErrorActionPreference = "Stop"
[Diagnostics.Process]::GetCurrentProcess().ProcessorAffinity = [IntPtr]$Mask   # the runners inherit it
$runner = Join-Path $PSScriptRoot "run-gc-pilot.ps1"
$searches = @(
    @{ Agent = "MINIMAX"; Game = "Go.lud" },
    @{ Agent = "MINIMAX"; Game = "Reversi.lud" },
    @{ Agent = "UCT"; Game = "Chess.lud" }
)
foreach ($s in $searches) {
    $global:LASTEXITCODE = $null
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $runner -Mask $Mask -Priority $Priority -Plies $Plies `
        -CsvName "gc-pilot-round3.csv" -Agent $s.Agent -Game $s.Game -Labels "line,r3-current,r3-candidate"
    $code = if ($null -eq $LASTEXITCODE) { 1 } else { $LASTEXITCODE }
    if ($code -ne 0) { exit $code }
}
exit 0
