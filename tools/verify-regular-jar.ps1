param(
    [Parameter(Mandatory = $true)]
    [string]$Jar,
    [string]$WebDist = (Join-Path (Split-Path -Parent $PSScriptRoot) 'frontend/dist-regular')
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$webRoot = (Resolve-Path -LiteralPath $WebDist).Path
$pom = [xml](Get-Content -Raw -LiteralPath (Join-Path $project 'regular-pom.xml'))
$compiler = @($pom.project.build.plugins.plugin | Where-Object { $_.artifactId -eq 'maven-compiler-plugin' })
if ($compiler.Count -ne 1) { throw 'Expected exactly one regular compiler configuration' }
$allowed = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
foreach ($source in $compiler[0].configuration.includes.include) {
    if ($source -notmatch '^com/hrtoolkit/console/[A-Za-z0-9_/]+\.java$') {
        throw "Regular sources must be individually listed: $source"
    }
    [void]$allowed.Add(($source -replace '\.java$', '.class'))
}
if ($allowed.Count -eq 0) { throw 'Regular source allowlist is empty' }

$inventoryFile = Join-Path $webRoot 'bundle-inventory.json'
$inventory = @(Get-Content -Raw -LiteralPath $inventoryFile | ConvertFrom-Json)
$modules = @($inventory | ForEach-Object { $_.modules } | Where-Object { $_ })
if ($modules.Count -eq 0 -or $modules -notcontains 'src/main-regular.tsx') {
    throw 'Regular web inventory lacks the actual browser entry point'
}
$forbiddenWebModules = $modules | Where-Object {
    $_ -match '(?i)(^|/)(?:Maintenance(?:Middleware|Backup|Package)Page\.tsx|MaintenanceExportForm\.tsx|maintenance(?:Backup|Attachment)\.ts|maintenance-backup\.css)$' -or
    $_ -match '(?i)(^|/)(?:@xterm|xterm)(/|$)' -or
    $_ -match '(?i)(^|/)(?:InitializationPage|DatabaseTerminalPage|ShellTerminalPage|TerminalPage|FileTransferPage|LinuxReferencePage|DatabaseUpgradePage|DatabaseBackupPage|PackageUpgradePage|MiddlewareControlPage|RootApp|App)\.tsx?$'
}
if ($forbiddenWebModules) { throw "Unexpected regular web modules: $($forbiddenWebModules -join ', ')" }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
$appClasses = 0
$webFiles = 0
try {
    $entries = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($entry in $archive.Entries) {
        $name = $entry.FullName
        if (!$entries.Add($name)) { throw "Duplicate JAR entry: $name" }
        if ($name -match '(?i)^(?:embedded/|drivers/|com/jcraft/jsch/|org/jetbrains/pty4j/|com/pty4j/|jtermios/|purejavacomm/|com/sun/jna/platform/|dm/jdbc/|com/mysql/)' -or
            $name -match '(?i)\.(?:jar|war|tar\.gz)$' -or
            $name -match '^com/hrtoolkit/console/(?:features/(?:database|files|terminal|packages|middleware)/|platform/http/|bootstrap/HrToolkitApplication)') {
            throw "Forbidden regular JAR entry: $name"
        }
        if ($name.StartsWith('com/hrtoolkit/') -and $name.EndsWith('.class')) {
            $sourceClass = $name -replace '\$[^/]*\.class$', '.class'
            if (!$allowed.Contains($sourceClass)) { throw "Unexpected application class: $name" }
            $classStream = $entry.Open()
            try {
                $header = [byte[]]::new(8)
                for ($i = 0; $i -lt $header.Length; $i++) {
                    $value = $classStream.ReadByte()
                    if ($value -lt 0) { throw "Truncated class header: $name" }
                    $header[$i] = [byte]$value
                }
                if ($header[6] -ne 0 -or $header[7] -ne 52) { throw "Application class does not target Java 8: $name" }
            } finally { $classStream.Dispose() }
            $appClasses++
        }
        if ($name.StartsWith('web/') -and !$name.EndsWith('/')) {
            $relative = $name.Substring(4)
            if ($relative -notmatch '^(?:index\.html|assets/[A-Za-z0-9_.-]+|licenses/noto-sans-sc-OFL\.txt|favicon\.(?:svg|png))$') {
                throw "Unexpected regular web payload: $relative"
            }
            $local = Join-Path $webRoot $relative
            if (!(Test-Path -LiteralPath $local -PathType Leaf)) { throw "Web asset absent from build output: $relative" }
            $stream = $entry.Open()
            try {
                $actual = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash
            } finally { $stream.Dispose() }
            if ($actual -ne (Get-FileHash -LiteralPath $local -Algorithm SHA256).Hash) {
                throw "Web asset does not match regular build output: $relative"
            }
            $webFiles++
        }
    }
    foreach ($sourceClass in $allowed) {
        if (!$entries.Contains($sourceClass)) { throw "Allowlisted class absent from JAR: $sourceClass" }
    }
    foreach ($file in Get-ChildItem -LiteralPath $webRoot -Recurse -File) {
        $relative = $file.FullName.Substring($webRoot.Length + 1).Replace('\', '/')
        if ($relative -eq 'bundle-inventory.json') { continue }
        if (!$entries.Contains("web/$relative")) { throw "Built web asset missing from JAR: $relative" }
    }
    $manifest = $archive.GetEntry('META-INF/MANIFEST.MF')
    $driver = $archive.GetEntry('META-INF/services/java.sql.Driver')
    if (!$manifest -or !$driver) { throw 'Required JAR manifest or embedded H2 provider is missing' }
    $manifestReader = [IO.StreamReader]::new($manifest.Open())
    try { $manifestText = $manifestReader.ReadToEnd() } finally { $manifestReader.Dispose() }
    if ($manifestText -notmatch '(?m)^Main-Class: com\.hrtoolkit\.console\.bootstrap\.RegularApplication\r?$') {
        throw 'Unexpected regular JAR entry point'
    }
    $driverReader = [IO.StreamReader]::new($driver.Open())
    try { $drivers = $driverReader.ReadToEnd().Trim() } finally { $driverReader.Dispose() }
    if ($drivers -ne 'org.h2.Driver') { throw 'Unexpected JDBC provider in regular JAR' }
} finally {
    $archive.Dispose()
}

& (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $jarPath
[pscustomobject]@{
    jar = $jarPath
    sha256 = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()
    allowlistedSources = $allowed.Count
    applicationClasses = $appClasses
    webFiles = $webFiles
    renderedWebModules = $modules.Count
} | ConvertTo-Json -Compress
