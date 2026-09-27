$ErrorActionPreference = "Stop"

$projectRoot = Split-Path -Parent $PSScriptRoot
$maven = Join-Path $PSScriptRoot "apache-maven-3.9.9\bin\mvn.cmd"

if (-not (Test-Path -LiteralPath $maven)) {
    throw "Portable Maven not found: $maven"
}

Push-Location (Join-Path $projectRoot "frontend")
try {
    npm test -- --maxWorkers=1 --minWorkers=1
    if ($LASTEXITCODE -ne 0) { throw "Frontend tests failed" }
} finally {
    Pop-Location
}

& $maven -f (Join-Path $projectRoot "pom.xml") clean package
if ($LASTEXITCODE -ne 0) { throw "Maven build failed" }

Write-Output "Built: $(Join-Path $projectRoot 'target\hr-toolkit-console.jar')"
