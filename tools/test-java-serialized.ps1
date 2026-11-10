param(
    [string]$Tests = '*',
    [ValidateSet('test', 'package')][string]$Phase = 'test',
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'
if (-not $JavaHome -or -not (Test-Path (Join-Path $JavaHome 'bin/java.exe'))) {
    throw 'Set JAVA_HOME or pass -JavaHome to a Java 8 build toolchain.'
}
$root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$mutex = [Threading.Mutex]::new($false, 'Local\HrToolkitJavaBuild')
$owned = $false
try {
    try { $owned = $mutex.WaitOne([TimeSpan]::FromMinutes(15)) }
    catch [Threading.AbandonedMutexException] { $owned = $true }
    if (-not $owned) { throw 'Timed out waiting for the shared Java build directory.' }
    $env:JAVA_HOME = $JavaHome
    Push-Location $root
    try {
        $started = [DateTime]::UtcNow
        & (Join-Path $root 'tools/apache-maven-3.9.9/bin/mvn.cmd') -q -DskipFrontend=true "-Dtest=$Tests" $Phase
        $result = $LASTEXITCODE
        $runName = '{0}-{1}' -f (Get-Date -Format 'yyyyMMdd-HHmmss'), ([Guid]::NewGuid().ToString('N').Substring(0, 8))
        $snapshot = Join-Path $root ".codex-tmp/test-runs/$runName"
        New-Item -ItemType Directory -Path $snapshot -Force | Out-Null
        $summary = [ordered]@{ tests = 0; failures = 0; errors = 0; skipped = 0; suites = 0; exitCode = $result; selection = $Tests; phase = $Phase }
        Get-ChildItem (Join-Path $root 'target/surefire-reports') -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue |
            Where-Object { $_.LastWriteTimeUtc -ge $started } | ForEach-Object {
                Copy-Item -LiteralPath $_.FullName -Destination $snapshot
                [xml]$report = Get-Content -LiteralPath $_.FullName -Raw
                $summary.suites++
                foreach ($key in @('tests', 'failures', 'errors', 'skipped')) {
                    $summary[$key] += [int]$report.testsuite.$key
                }
            }
        $summary | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $snapshot 'summary.json') -Encoding utf8
        Write-Output "Java verification snapshot: $snapshot"
        if ($result -ne 0) { throw "Java tests failed with exit code $result" }
    } finally { Pop-Location }
} finally {
    if ($owned) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
