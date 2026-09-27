param(
    [string]$OutputDirectory = (Join-Path (Split-Path -Parent $PSScriptRoot) "releases")
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
& (Join-Path $PSScriptRoot "build.ps1")
if ($LASTEXITCODE -ne 0) { throw "Build failed" }

$timestamp = Get-Date -Format "yyyyMMdd-HHmmss"
$releaseName = "hr-toolkit-console-v2-$timestamp"
$stage = Join-Path $OutputDirectory $releaseName
$zip = Join-Path $OutputDirectory ($releaseName + ".zip")
$jar = Join-Path $projectRoot "target\hr-toolkit-console.jar"

New-Item -ItemType Directory -Force -Path $OutputDirectory | Out-Null
$outputRoot = (Resolve-Path -LiteralPath $OutputDirectory).Path.TrimEnd([IO.Path]::DirectorySeparatorChar)
$stagePath = [IO.Path]::GetFullPath($stage)
$zipPath = [IO.Path]::GetFullPath($zip)
$childPrefix = $outputRoot + [IO.Path]::DirectorySeparatorChar
if (-not $stagePath.StartsWith($childPrefix, [StringComparison]::OrdinalIgnoreCase) -or
    -not $zipPath.StartsWith($childPrefix, [StringComparison]::OrdinalIgnoreCase)) {
    throw "Release paths must stay under the output directory: $outputRoot"
}

$jarLength = (Get-Item -LiteralPath $jar).Length
$requiredFreeBytes = ($jarLength * 3) + 32MB
$outputDrive = [IO.DriveInfo]::new([IO.Path]::GetPathRoot($outputRoot))
if ($outputDrive.AvailableFreeSpace -lt $requiredFreeBytes) {
    throw "Insufficient disk space for release: need at least $requiredFreeBytes bytes, available $($outputDrive.AvailableFreeSpace) bytes"
}

& (Join-Path $PSScriptRoot "verify-release-jar.ps1") -Jar $jar

try {
    New-Item -ItemType Directory -Force -Path $stage | Out-Null
    Copy-Item -LiteralPath $jar -Destination (Join-Path $stage "hr-toolkit-console.jar")
    Copy-Item -LiteralPath (Join-Path $projectRoot "deploy") -Destination (Join-Path $stage "deploy") -Recurse
    Copy-Item -LiteralPath (Join-Path $projectRoot "README.md") -Destination (Join-Path $stage "README.md")
    Copy-Item -LiteralPath (Join-Path $projectRoot "THIRD-PARTY-NOTICES.md") -Destination (Join-Path $stage "THIRD-PARTY-NOTICES.md")

    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $jar).Hash
    $stagedHash = (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $stage "hr-toolkit-console.jar")).Hash
    if ($stagedHash -ne $hash) {
        throw "Staged JAR hash does not match the built artifact"
    }
    @(
        "HR Toolkit Console V2"
        "buildTime=$((Get-Date).ToString('yyyy-MM-dd HH:mm:ss zzz'))"
        "javaTarget=8"
        "sha256=$hash"
    ) | Set-Content -LiteralPath (Join-Path $stage "VERSION.txt") -Encoding UTF8

    Compress-Archive -Path (Join-Path $stage "*") -DestinationPath $zip -CompressionLevel Optimal -ErrorAction Stop
    if (-not (Test-Path -LiteralPath $zip) -or (Get-Item -LiteralPath $zip).Length -eq 0) {
        throw "Release archive was not created: $zip"
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($zip)
    try {
        $required = @('hr-toolkit-console.jar', 'README.md', 'THIRD-PARTY-NOTICES.md', 'VERSION.txt')
        $entryNames = @($archive.Entries | ForEach-Object { $_.FullName.Replace('\', '/') })
        foreach ($requiredEntry in $required) {
            if ($entryNames -notcontains $requiredEntry) {
                throw "Release archive is missing $requiredEntry"
            }
        }
    } finally {
        $archive.Dispose()
    }
} catch {
    if (Test-Path -LiteralPath $zipPath) {
        Remove-Item -LiteralPath $zipPath -Force
    }
    if (Test-Path -LiteralPath $stagePath) {
        Remove-Item -LiteralPath $stagePath -Recurse -Force
    }
    throw "Release creation failed: $($_.Exception.Message)"
}
Write-Output "Release directory: $stage"
Write-Output "Release archive:   $zip"
Write-Output "SHA-256:           $hash"
