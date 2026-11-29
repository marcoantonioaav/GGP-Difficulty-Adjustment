# Applies the re-judging (rejudge-per-sibling.py) to a project folder: backs up its checkpoints and audit log,
# takes the failed games out of the checkpoints (RejudgeRebuild), marks them in the audit log, and restores the
# backup if any step fails. Dry run unless -Write.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File pilots\sibling-load\apply-rejudge.ps1 -Project <folder> -Failed <failed.csv> [-Write]
#
# The matrix must be stopped (the script checks) and the machine coordinator must have agreed. Pinned to 0x3C at Idle.
# Compiles RejudgeRebuild against <Project>\src\main, so the saved games keep the live code's classes.
param(
    [Parameter(Mandatory = $true)][string]$Project,
    [Parameter(Mandatory = $true)][string]$Failed,
    [string]$Tools = "",
    [string]$LibRoot = "D:\Projetos\GGP-Difficulty-Adjustment",
    [switch]$Write
)
$ErrorActionPreference = "Stop"
if (-not $Tools) { $Tools = $PSScriptRoot }   # not available in a parameter default
$me = [Diagnostics.Process]::GetCurrentProcess()
$me.ProcessorAffinity = [IntPtr]0x3C   # children inherit the mask and the priority
$me.PriorityClass = "Idle"
$jdk = "C:\Program Files\Java\jdk-17.0.1\bin"
$lib = "$LibRoot\lib\Ludii-1.3.2.jar;$LibRoot\lib\commons-math3-3.6.1.jar"
$audit = Join-Path $Project "build\logs\games-difficulty-checkpoints-v7.csv"
$bigTrees = Join-Path $Project "build\logs\games-difficulty-checkpoints-v7-big-trees.csv"
$checkpoints = Join-Path $Project "difficulty-checkpoints-v7"
$backup = Join-Path $Project "archive\checkpoints\backups\v7-before-rejudge-20261129"
$Failed = (Resolve-Path $Failed).Path

if (@(Get-CimInstance Win32_Process -Filter "Name like 'java%.exe'" | Where-Object { $_.CommandLine -match 'main\.ExperimentMatrix' }).Count -gt 0 -and $Project -eq $LibRoot) {
    throw "a matrix JVM is running; stop it first"
}
if (Test-Path $backup) { throw "backup already exists: $backup (already applied?)" }

$classes = Join-Path $env:TEMP "rejudge-classes"
if (Test-Path $classes) { Remove-Item $classes -Recurse -Force }
New-Item -ItemType Directory -Force $classes | Out-Null
& "$jdk\javac.exe" '-J-Xmx256m' -encoding UTF-8 -nowarn -d $classes -cp $lib @((Get-ChildItem (Join-Path $Project "src\main\*.java")).FullName) (Join-Path $Tools "RejudgeRebuild.java")
if ($LASTEXITCODE -ne 0) { throw "compilation failed" }
Set-Location $Project   # the settings use relative paths
& "$jdk\java.exe" '-Xmx256m' -cp "$classes;$lib" main.RejudgeRebuild "$audit;$bigTrees" $Failed
if ($LASTEXITCODE -ne 0) { throw "check failed; nothing written" }
if (-not $Write) { Write-Host "dry run: nothing written"; exit 0 }

New-Item -ItemType Directory -Force $backup | Out-Null
robocopy $checkpoints (Join-Path $backup "difficulty-checkpoints-v7") /E /NJH /NJS /NFL /NDL | Out-Null
Copy-Item $audit, $bigTrees $backup
try {
    & "$jdk\java.exe" '-Xmx256m' -cp "$classes;$lib" main.RejudgeRebuild "$audit;$bigTrees" $Failed --write
    if ($LASTEXITCODE -ne 0) { throw "write failed" }
    python -I (Join-Path $Tools "mark-rejudged.py") $audit $Failed "$audit.new"
    if ($LASTEXITCODE -ne 0) { throw "marking the audit log failed" }
    Move-Item "$audit.new" $audit -Force
    Write-Host "applied; backup in $backup"
} catch {
    Write-Host "FAILED ($_): restoring the backup"
    Get-ChildItem (Join-Path $backup "difficulty-checkpoints-v7") -Recurse -Filter *.chk | ForEach-Object {
        Copy-Item $_.FullName ($_.FullName.Replace((Join-Path $backup "difficulty-checkpoints-v7"), $checkpoints)) -Force
    }
    Copy-Item (Join-Path $backup (Split-Path $audit -Leaf)) $audit -Force
    exit 1
}
