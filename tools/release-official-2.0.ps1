param(
    [Parameter(Mandatory = $true)]
    [string]$Jar,
    [Parameter(Mandatory = $true)]
    [string]$OutputDirectory
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$sourcePath = (Resolve-Path -LiteralPath $Jar).Path
$revision = (& git -C $root rev-parse --short=12 HEAD)
if ($LASTEXITCODE -ne 0 -or $revision -notmatch '^[a-f0-9]{12}$') {
    throw 'Cannot identify the packaging Git revision'
}
$changes = & git -C $root status --porcelain
if ($LASTEXITCODE -ne 0 -or $changes) { throw 'Build and package from a clean, committed worktree' }
& (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $sourcePath
Add-Type -AssemblyName System.IO.Compression.FileSystem

$productVersion = '2.0.0'
$roleMarker = 'META-INF/hr-toolkit-runtime-role'
$roleClass = 'com/hrtoolkit/console/bootstrap/ReleaseRole.class'
$sourceHash = (Get-FileHash -LiteralPath $sourcePath -Algorithm SHA256).Hash.ToLowerInvariant()
$output = (New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$names = [ordered]@{
    center = "hr-toolkit-$productVersion-center-$revision"
    node = "hr-toolkit-$productVersion-node-$revision"
}
foreach ($name in $names.Values) {
    foreach ($file in @("$name.zip", "$name.zip.sha256")) {
        if (Test-Path -LiteralPath (Join-Path $output $file)) { throw "Release output already exists: $file" }
    }
}
$scratch = Join-Path $output ('.package-' + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $scratch
$published = [System.Collections.Generic.List[string]]::new()
$pending = [System.Collections.Generic.List[string]]::new()

function Write-RoleJar($Source, [string]$Role, [string]$Destination) {
    $target = [IO.Compression.ZipFile]::Open($Destination, [IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($entry in $Source.Entries) {
            if ($Role -eq 'node' -and $entry.FullName.StartsWith('web/', [StringComparison]::Ordinal)) { continue }
            $copy = $target.CreateEntry($entry.FullName)
            $copy.LastWriteTime = $entry.LastWriteTime
            if ($entry.FullName.EndsWith('/')) { continue }
            $inputStream = $entry.Open()
            try {
                $outputStream = $copy.Open()
                try { $inputStream.CopyTo($outputStream) } finally { $outputStream.Dispose() }
            } finally { $inputStream.Dispose() }
        }
        $versionKey = 'META-INF/hr-toolkit/VERSION.txt'
        if ($Source.GetEntry($versionKey)) { throw "Unexpected pre-existing embedded entry $versionKey" }
        $versionStream = $target.CreateEntry($versionKey).Open()
        try {
            $info = [Text.Encoding]::ASCII.GetBytes("version=$productVersion`ngit=$revision`njavaTarget=8`nrole=$Role`n")
            $versionStream.Write($info, 0, $info.Length)
        } finally { $versionStream.Dispose() }
        $marker = $target.CreateEntry($roleMarker).Open()
        try {
            $bytes = [Text.Encoding]::ASCII.GetBytes($Role)
            $marker.Write($bytes, 0, $bytes.Length)
        } finally { $marker.Dispose() }
    } finally { $target.Dispose() }
}

try {
    $source = [IO.Compression.ZipFile]::OpenRead($sourcePath)
    try {
        if (!$source.GetEntry($roleClass) -or $source.GetEntry($roleMarker) -or !$source.GetEntry('web/index.html')) {
            throw 'Expected a fresh combined JAR with role support and the built frontend'
        }
        foreach ($role in $names.Keys) {
            $name = $names[$role]
            $stagedJar = Join-Path $scratch "$role.jar"
            Write-RoleJar -Source $source -Role $role -Destination $stagedJar
            & (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $stagedJar
            $roleHash = (Get-FileHash -LiteralPath $stagedJar -Algorithm SHA256).Hash.ToLowerInvariant()
            $version = Join-Path $scratch "$role-version.txt"
            @("version=$productVersion", "role=$role", "packagingCommit=$revision", 'javaTarget=8',
                "sourceJarSha256=$sourceHash", "jarSha256=$roleHash") | Set-Content -LiteralPath $version -Encoding utf8NoBOM
            $entries = [ordered]@{
                'hr-toolkit-console.jar' = $stagedJar
                'VERSION.txt' = $version
                '安装与升级.md' = (Join-Path $root 'docs/official-2.0-install.md')
                'THIRD-PARTY-NOTICES.md' = (Join-Path $root 'THIRD-PARTY-NOTICES.md')
            }
            foreach ($file in @("$role.sh", 'start.sh', 'stop.sh', 'process-identity.sh')) {
                $entries["deploy/$file"] = Join-Path $root "deploy/$file"
            }
            $zipPath = Join-Path $scratch "$name.zip"
            $zip = [IO.Compression.ZipFile]::Open($zipPath, [IO.Compression.ZipArchiveMode]::Create)
            try {
                foreach ($entry in $entries.GetEnumerator()) {
                    $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $entry.Value, "$name/$($entry.Key)")
                }
            } finally { $zip.Dispose() }
            $zip = [IO.Compression.ZipFile]::OpenRead($zipPath)
            try {
                $archivePaths = @($zip.Entries.FullName)
                $expected = @($entries.Keys | ForEach-Object { "$name/$_" })
                if (Compare-Object $expected $archivePaths -CaseSensitive) { throw "Unexpected content in $name archive" }
                $embedded = $zip.GetEntry("$name/hr-toolkit-console.jar").Open()
                try { $embeddedHash = (Get-FileHash -InputStream $embedded -Algorithm SHA256).Hash.ToLowerInvariant() }
                finally { $embedded.Dispose() }
                if ($embeddedHash -ne $roleHash) { throw "Archived JAR failed SHA-256 verification: $name" }
            } finally { $zip.Dispose() }
            $archiveHash = (Get-FileHash -LiteralPath $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
            $checksum = "$zipPath.sha256"
            [IO.File]::WriteAllText($checksum, "$archiveHash  $name.zip`n", [Text.Encoding]::ASCII)
            $pending.Add($zipPath)
            $pending.Add($checksum)
        }
    } finally { $source.Dispose() }
    if ((Get-FileHash -LiteralPath $sourcePath -Algorithm SHA256).Hash.ToLowerInvariant() -ne $sourceHash) {
        throw 'The source JAR changed during packaging'
    }
    foreach ($file in $pending) {
        $destination = Join-Path $output ([IO.Path]::GetFileName($file))
        [IO.File]::Move($file, $destination)
        $published.Add($destination)
    }
    $published
} catch {
    foreach ($file in $published) { [IO.File]::Delete($file) }
    throw
} finally {
    Get-ChildItem -LiteralPath $scratch -File | ForEach-Object { [IO.File]::Delete($_.FullName) }
    [IO.Directory]::Delete($scratch)
}
