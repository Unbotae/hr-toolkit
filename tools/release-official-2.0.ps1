param(
    [Parameter(Mandatory = $true)][string]$Jar,
    [Parameter(Mandatory = $true)][string]$OutputDirectory
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$revision = (& git -C $root rev-parse --short=12 HEAD)
if ($LASTEXITCODE -ne 0 -or $revision -notmatch '^[a-f0-9]{12}$') { throw 'Missing source revision' }
if ((& git -C $root status --porcelain --untracked-files=normal)) { throw 'Commit the source before packaging' }
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
& (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $jarPath
Add-Type -AssemblyName System.IO.Compression.FileSystem
$output = (New-Item -ItemType Directory -Force -Path $OutputDirectory).FullName
$productVersion = ([xml](Get-Content -LiteralPath (Join-Path $root 'pom.xml') -Raw -Encoding utf8)).project.version
if ($productVersion -notmatch '^[0-9]+\.[0-9]+\.[0-9]+$') { throw 'Expected a standard release version in pom.xml' }
$name = "hr-toolkit-standard-$productVersion-$revision"
$destination = Join-Path $output "$name.zip"
if ((Test-Path -LiteralPath $destination) -or (Test-Path -LiteralPath "$destination.sha256")) { throw "Output exists: $destination" }
$scratch = Join-Path $output ('.stage-' + [guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $scratch
$roleMarker = 'META-INF/hr-toolkit-runtime-role'

function Write-RoleJar($Source, [string]$Role, [string]$Destination, $Embedded = @{}) {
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
        foreach ($part in $Embedded.GetEnumerator()) {
            $key = "META-INF/hr-toolkit/$($part.Key)"
            if ($Source.GetEntry($key)) { throw "Unexpected pre-existing embedded entry $key" }
            $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($target,$part.Value,$key)
        }
        $marker = $target.CreateEntry($roleMarker).Open()
        try {
            $bytes = [Text.Encoding]::ASCII.GetBytes($Role)
            $marker.Write($bytes, 0, $bytes.Length)
        } finally { $marker.Dispose() }
    } finally { $target.Dispose() }
}

$source = [IO.Compression.ZipFile]::OpenRead($jarPath)
try {
    if (!$source.GetEntry('web/index.html') -or $source.GetEntry($roleMarker)) { throw 'A clean combined build with frontend assets is required' }
    foreach ($required in @(
        'com/hrtoolkit/console/bootstrap/HrToolkitApplication.class',
        'com/hrtoolkit/console/bootstrap/ReleaseRole.class',
        'org/h2/mvstore/MVStore.class',
        'com/fasterxml/jackson/databind/ObjectMapper.class'
    )) {
        if (!$source.GetEntry($required)) { throw "缺少运行依赖 $required，请选择 target/hr-toolkit-console.jar" }
    }
    $nodeJar = Join-Path $scratch 'node.jar'
    $centerJar = Join-Path $scratch 'center.jar'
    $release = @("version=$productVersion", "git=$revision", 'javaTarget=8')
    $nodeVersion = Join-Path $scratch 'node-version.txt'
    [IO.File]::WriteAllLines($nodeVersion, [string[]]($release + 'role=node'), [Text.Encoding]::ASCII)
    Write-RoleJar $source 'node' $nodeJar @{ 'VERSION.txt' = $nodeVersion }
    $nodeHash = (Get-FileHash -LiteralPath $nodeJar -Algorithm SHA256).Hash.ToLowerInvariant()
    $version = Join-Path $scratch 'VERSION.txt'
    [IO.File]::WriteAllLines($version, [string[]]($release + 'role=center' + "node.sha256=$nodeHash"), [Text.Encoding]::ASCII)
    $embedded = [ordered]@{
        'VERSION.txt' = $version
        'install.md' = (Join-Path $root 'docs/standard-2.0-install.md')
        'THIRD-PARTY-NOTICES.md' = (Join-Path $root 'THIRD-PARTY-NOTICES.md')
        'center.conf' = (Join-Path $root 'center.conf')
        'node-template/hr-toolkit-console.jar' = $nodeJar
    }
    foreach ($role in @('center','node')) {
        $prefix = if ($role -eq 'node') { 'node-template/' } else { '' }
        foreach ($f in @("$role.sh", 'start.sh', 'stop.sh', 'process-identity.sh')) {
            $embedded["${prefix}deploy/$f"] = Join-Path $root "deploy/$f"
        }
    }
    Write-RoleJar $source 'center' $centerJar $embedded
    $check = [IO.Compression.ZipFile]::OpenRead($centerJar)
    try {
        foreach ($part in $embedded.GetEnumerator()) {
            $stream = $check.GetEntry("META-INF/hr-toolkit/$($part.Key)").Open()
            try {
                if ((Get-FileHash -InputStream $stream).Hash -ne (Get-FileHash -LiteralPath $part.Value).Hash) {
                    throw "Embedded file verification failed: $($part.Key)"
                }
            } finally { $stream.Dispose() }
        }
    } finally { $check.Dispose() }
    $entries = [ordered]@{
        'center.sh' = (Join-Path $root 'center.sh')
        'hr-toolkit-console.jar' = $centerJar
    }
    $pending = Join-Path $scratch 'release.zip'
    $zip = [IO.Compression.ZipFile]::Open($pending,[IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($entry in $entries.GetEnumerator()) {
            $null=[IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,$entry.Value,"$name/$($entry.Key)")
        }
    } finally { $zip.Dispose() }
    $verify=[IO.Compression.ZipFile]::OpenRead($pending)
    try {
        if ($verify.Entries.Count -ne 2) { throw "Expected only the center script and JAR" }
        foreach ($entry in $entries.GetEnumerator()) {
            $stream=$verify.GetEntry("$name/$($entry.Key)").Open()
            try { if ((Get-FileHash -InputStream $stream).Hash -ne (Get-FileHash -LiteralPath $entry.Value).Hash) { throw "Archive verification failed: $($entry.Key)" } }
            finally { $stream.Dispose() }
        }
    } finally { $verify.Dispose() }
    $digest=(Get-FileHash -LiteralPath $pending).Hash.ToLowerInvariant()
    $checksum=Join-Path $scratch 'release.sha256'
    [IO.File]::WriteAllText($checksum,"$digest  $name.zip`n",[Text.Encoding]::ASCII)
    [IO.File]::Move($checksum,"$destination.sha256")
    try { [IO.File]::Move($pending,$destination) }
    catch {
        [IO.File]::Delete("$destination.sha256")
        throw
    }
    Write-Output $destination
} finally {
    $source.Dispose()
    Get-ChildItem -LiteralPath $scratch -File | ForEach-Object { [IO.File]::Delete($_.FullName) }
    [IO.Directory]::Delete($scratch)
}
