$ErrorActionPreference = "Stop"
$root = Join-Path (Split-Path -Parent $PSScriptRoot) ".release-smoke\jar-gate"
$verifier = Join-Path $PSScriptRoot "verify-release-jar.ps1"

function New-Fixture([string]$Name, [hashtable]$Files) {
    $source = Join-Path $root ($Name + "-source")
    $archive = Join-Path $root ($Name + ".jar")
    [System.IO.Directory]::CreateDirectory($source) | Out-Null
    foreach ($entry in $Files.GetEnumerator()) {
        $path = Join-Path $source $entry.Key
        [System.IO.Directory]::CreateDirectory((Split-Path -Parent $path)) | Out-Null
        [System.IO.File]::WriteAllText($path, [string]$entry.Value, [System.Text.Encoding]::UTF8)
    }
    Compress-Archive -Path (Join-Path $source '*') -DestinationPath $archive
    return $archive
}

function Assert-Gate([string]$Jar, [bool]$ShouldPass) {
    $output = & pwsh -NoProfile -File $verifier -Jar $Jar 2>&1
    $passed = $LASTEXITCODE -eq 0
    if ($passed -ne $ShouldPass) {
        throw "Unexpected gate result for $Jar. output=$($output -join ' ')"
    }
}

if (Test-Path -LiteralPath $root) { [System.IO.Directory]::Delete($root, $true) }
[System.IO.Directory]::CreateDirectory($root) | Out-Null
try {
    Assert-Gate (New-Fixture "safe" @{ 'com/example/Main.class' = 'compiled-content' }) $true
    Assert-Gate (New-Fixture "config" @{ 'config/application-prod.yml' = 'password: exposed' }) $false
    Assert-Gate (New-Fixture "test-class" @{ 'com/hrtoolkit/console/ExampleTest.class' = 'test-content' }) $false
    Assert-Gate (New-Fixture "private-key" @{ 'assets/notes.dat' = '-----BEGIN PRIVATE KEY-----' }) $false
    Assert-Gate (New-Fixture "encrypted-private-key" @{ 'assets/notes.dat' = '-----BEGIN ENCRYPTED PRIVATE KEY-----' }) $false
    Assert-Gate (New-Fixture "project-class-private-key" @{ 'com/hrtoolkit/console/Embedded.class' = '-----BEGIN PRIVATE KEY-----' }) $false
    Assert-Gate (New-Fixture "credential-content" @{ 'assets/notes.dat' = 'token=exposed-token-value' }) $false
    Assert-Gate (New-Fixture "json-credential" @{ 'assets/notes.dat' = '{"password": "exposed-json-value"}' }) $false
    Assert-Gate (New-Fixture "quoted-yaml-credential" @{ 'assets/notes.dat' = "'client-secret': 'exposed-yaml-value'" }) $false
    Assert-Gate (New-Fixture "site-settings" @{ 'data/node.vault' = 'site data' }) $false
    Assert-Gate (New-Fixture "trial-account" @{ 'data/trial.dpapi' = 'protected account' }) $false
    Write-Output "PASS: release JAR gate fixtures"
} finally {
    if (Test-Path -LiteralPath $root) { [System.IO.Directory]::Delete($root, $true) }
}
