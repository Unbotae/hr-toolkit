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

foreach ($relative in @('target', 'target/regular', 'frontend', 'frontend/dist-regular')) {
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
    Push-Location (Join-Path $project 'frontend')
    try {
        & node node_modules/typescript/bin/tsc -b
        if ($LASTEXITCODE -ne 0) { throw 'Regular frontend type check failed' }
        & node node_modules/vite/bin/vite.js build --mode regular --emptyOutDir
        if ($LASTEXITCODE -ne 0) { throw 'Regular frontend build failed' }
    } finally { Pop-Location }
    & $maven -o -B -f (Join-Path $project 'regular-pom.xml') clean package
    if ($LASTEXITCODE -ne 0) { throw 'Regular Java package failed' }
    & (Join-Path $PSScriptRoot 'verify-regular-jar.ps1') -Jar (Join-Path $project 'target/regular/hr-toolkit-regular.jar')
} finally {
    $env:JAVA_HOME = $previousJavaHome
}
