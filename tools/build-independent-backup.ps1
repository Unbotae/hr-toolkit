param(
    [Parameter(Mandatory = $true)]
    [string]$JavaHome
)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path -LiteralPath (Split-Path -Parent $PSScriptRoot)).Path
$java = Join-Path $JavaHome 'bin/java.exe'
$maven = Join-Path $PSScriptRoot 'apache-maven-3.9.9/bin/mvn.cmd'
if (!(Test-Path -LiteralPath $java -PathType Leaf) -or !(Test-Path -LiteralPath $maven -PathType Leaf)) {
    throw 'Java 8 and the project Maven installation are required'
}
if ((& $java -version 2>&1 | Out-String) -notmatch 'version "1\.8\.') {
    throw 'Select Java 8 with -JavaHome'
}

foreach ($relative in @('target', 'target/backup')) {
    $outputPath = Join-Path $project $relative
    if (!(Test-Path -LiteralPath $outputPath)) { continue }
    $directory = Get-Item -LiteralPath $outputPath
    if (!$directory.PSIsContainer -or ($directory.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Expected a regular build directory: $outputPath"
    }
}

$previousJavaHome = $env:JAVA_HOME
try {
    $env:JAVA_HOME = (Resolve-Path -LiteralPath $JavaHome).Path
    & $maven -o -B -f (Join-Path $project 'backup-pom.xml') clean package
    if ($LASTEXITCODE -ne 0) { throw 'Independent backup package failed' }
    & (Join-Path $PSScriptRoot 'verify-independent-backup-jar.ps1') -Jar (Join-Path $project 'target/backup/hr-toolkit-backup.jar')
} finally {
    $env:JAVA_HOME = $previousJavaHome
}
