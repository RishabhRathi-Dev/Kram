param(
    [string]$MavenCommand = 'mvn',
    [string]$JavaCommand = 'java',
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $repoRoot
try {
    if (-not $SkipBuild) {
        & $MavenCommand '-q' '-pl' 'kram-server' '-am' 'compile'
        if ($LASTEXITCODE -ne 0) { throw 'Maven compilation failed.' }
    }
    $modules = @('kram-server', 'kram-api', 'kram-engine', 'kram-worker', 'kram-persistence')
    $classPath = ($modules | ForEach-Object {
        Join-Path $repoRoot "$_/target/classes"
    }) -join [System.IO.Path]::PathSeparator
    & $JavaCommand '-cp' $classPath 'io.kram.server.KramDemo'
    if ($LASTEXITCODE -ne 0) { throw 'Kram demo failed.' }
}
finally {
    Pop-Location
}
