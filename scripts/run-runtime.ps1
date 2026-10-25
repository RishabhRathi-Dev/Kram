param(
    [ValidateSet('server', 'worker')][string]$Role = 'server',
    [string]$MavenCommand = 'mvn',
    [string]$JavaCommand = 'java',
    [switch]$SkipBuild
)
$ErrorActionPreference = 'Stop'
$runtimeRepo = Split-Path -Parent $PSScriptRoot
Push-Location -LiteralPath $runtimeRepo
try {
    if (-not $SkipBuild) {
        & $MavenCommand '-q' '-pl' 'kram-server' '-am' '-DskipTests' 'package'
        if ($LASTEXITCODE -ne 0) { throw 'Runtime build failed.' }
    }
    $runtimeClasspath = @((Join-Path $runtimeRepo 'kram-server/target/classes'), (Join-Path $runtimeRepo 'kram-server/target/lib/*')) -join [System.IO.Path]::PathSeparator
    $runtimeMain = if ($Role -eq 'server') { 'io.kram.server.KramServerMain' } else { 'io.kram.server.KramWorkerMain' }
    & $JavaCommand '-cp' $runtimeClasspath $runtimeMain
    if ($LASTEXITCODE -ne 0) { throw "Kram $Role exited with an error." }
}
finally { Pop-Location }
