param(
    [Parameter(Mandatory = $true)]
    [string]$Jar,
    [string]$WebDist = (Join-Path (Split-Path -Parent $PSScriptRoot) 'frontend/dist-maintenance')
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$webRoot = (Resolve-Path -LiteralPath $WebDist).Path.TrimEnd([IO.Path]::DirectorySeparatorChar)
$pom = [xml](Get-Content -Raw -LiteralPath (Join-Path $project 'regular-pom.xml'))
$compiler = @($pom.project.build.plugins.plugin | Where-Object { $_.artifactId -eq 'maven-compiler-plugin' })
$profile = @($pom.project.profiles.profile | Where-Object { $_.id -eq 'maintenance' })
if ($compiler.Count -ne 1 -or $profile.Count -ne 1) { throw 'Expected the shared compiler and maintenance profile' }
$maintenanceCompiler = @($profile[0].build.plugins.plugin | Where-Object { $_.artifactId -eq 'maven-compiler-plugin' })
if ($maintenanceCompiler.Count -ne 1 -or $maintenanceCompiler[0].configuration.includes.'combine.children' -ne 'append') {
    throw 'Maintenance compiler must append the shared source allowlist'
}
$allowed = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$sources = @($compiler[0].configuration.includes.include) + @($maintenanceCompiler[0].configuration.includes.include)
foreach ($source in $sources) {
    if ($source -notmatch '^com/hrtoolkit/console/[A-Za-z0-9_/]+\.java$') {
        throw "Maintenance sources must be individually listed: $source"
    }
    if (!$allowed.Add(($source -replace '\.java$', '.class'))) { throw "Duplicate source allowlist entry: $source" }
}
$excludes = @($maintenanceCompiler[0].configuration.excludes.exclude)
if ($excludes.Count -ne 1 -or $excludes[0] -ne 'com/hrtoolkit/console/bootstrap/RegularApplication.java') {
    throw 'Expected only the regular entry point to be excluded'
}
[void]$allowed.Remove('com/hrtoolkit/console/bootstrap/RegularApplication.class')
if (!$allowed.Contains('com/hrtoolkit/console/bootstrap/MaintenanceApplication.class')) {
    throw 'Maintenance source allowlist lacks its entry point'
}

$inventory = @(Get-Content -Raw -LiteralPath (Join-Path $webRoot 'bundle-inventory.json') | ConvertFrom-Json)
$modules = @($inventory | ForEach-Object { $_.modules } | Where-Object { $_ })
foreach ($required in @('src/main-maintenance.tsx', 'src/app/center/MaintenanceRelationsPage.tsx',
        'src/app/center/MaintenanceBackupPage.tsx', 'src/app/center/MaintenanceExportForm.tsx', 'src/api/maintenanceBackup.ts', 'src/api/maintenanceAttachment.ts',
        'src/app/center/MaintenanceMiddlewarePage.tsx', 'src/app/center/MaintenancePackagePage.tsx', 'src/app/center/MaintenanceBatchPackagePage.tsx', 'src/app/center/MaintenanceSqlPage.tsx')) {
    if ($modules -cnotcontains $required) { throw "Maintenance web inventory lacks $required" }
}
$forbiddenWebModules = $modules | Where-Object {
    $_ -match '(?i)(^|/)(?:@xterm|xterm)(/|$)' -or
    $_ -match '(?i)(^|/)(?:main(?:-regular)?\.tsx|(?:InitializationPage|DatabaseTerminalPage|ShellTerminalPage|TerminalPage|FileTransferPage|LinuxReferencePage|DatabaseUpgradePage|DatabaseBackupPage|PackageUpgradePage|MiddlewareControlPage|DatabaseRelationsPage|SqlDebugPage|RootApp|App)\.tsx?)$'
}
if ($forbiddenWebModules) { throw "Unexpected maintenance web modules: $($forbiddenWebModules -join ', ')" }
$inventoryFiles = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
foreach ($item in $inventory) {
    if ($item.file -notmatch '^(?:index\.html|assets/[A-Za-z0-9_.-]+\.(?:js|css|svg|woff2|ttf|png))$' -or
        !$inventoryFiles.Add([string]$item.file)) { throw "Unexpected web inventory entry: $($item.file)" }
    if (!(Test-Path -LiteralPath (Join-Path $webRoot $item.file) -PathType Leaf)) {
        throw "Inventoried web asset absent from build output: $($item.file)"
    }
    if ($item.file -match '\.js$' -and !$item.modules) {
        throw "JavaScript inventory lacks rendered modules: $($item.file)"
    }
}
if (!$inventoryFiles.Contains('index.html')) { throw 'Web inventory lacks index.html' }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
# Keep these pins in sync with MaintenanceRelationDrivers when reviewing a driver update.
$driverHashes = @{
    'drivers/dmjdbc.jar' = 'bfae3318a1136c79ce9026ce78ff96a9c8aa6d4259fe4eb299e010370200c378'
    'drivers/mysql-connector.jar' = 'e2a3b2fc726a1ac64e998585db86b30fa8bf3f706195b78bb77c5f99bf877bd9'
}
$driverEntries = @($driverHashes.Keys)
$dependencyPath = '^(?:ch/qos/logback|com/fasterxml/jackson|com/sun/jna|io/netty|org/(?:bouncycastle|h2|slf4j|yaml/snakeyaml))/'
$appClasses = 0
$webFiles = 0
try {
    $entries = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($entry in $archive.Entries) {
        $name = $entry.FullName
        if (!$entries.Add($name)) { throw "Duplicate JAR entry: $name" }
        if ($name -ceq 'drivers/') { continue }
        if ($driverEntries -ccontains $name) {
            $reference = Join-Path $project ('spikes/platform-smoke/lib/' + $name.Substring('drivers/'.Length))
            $stream = $entry.Open()
            try { $actual = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash } finally { $stream.Dispose() }
            if ($actual -ne $driverHashes[$name] -or $actual -ne (Get-FileHash -LiteralPath $reference -Algorithm SHA256).Hash) {
                throw "Maintenance driver differs from the pinned JDBC distribution: $name"
            }
            continue
        }
        if ($name -match '\\|(?:^|/)\.{1,2}(?:/|$)|^/' -or
            $name -match '(?i)^(?:embedded/|drivers/|com/jcraft/jsch/|org/jetbrains/pty4j/|com/pty4j/|jtermios/|purejavacomm/|com/sun/jna/platform/|dm/jdbc/|com/mysql/)' -or
            ($name -match '\.(?:jar|war|zip|tar|gz|tgz|rar|7z|sh|bash|cmd|bat|ps1|exe)$' -and $name -cne 'org/h2/util/data.zip') -or
            ($name -match '\.(?:dll|so|dylib|jnilib|a)$' -and $name -cnotmatch '^com/sun/jna/[^/]+/(?:lib)?jnidispatch\.(?:dll|so|jnilib|a)$') -or
            $name -match '^com/hrtoolkit/console/(?:features/(?:(?:files|terminal|packages|middleware)/|database/(?!debug/|relations/|$)|database/relations/(?:DatabaseRelationsService|RelationConnector)(?:[$.]|$))|platform/http/|platform/center/RegisteredTerminals|bootstrap/(?:HrToolkitApplication|RegularApplication))') {
            throw "Forbidden maintenance JAR entry: $name"
        }
        if ($name.EndsWith('/')) { continue }
        if ($name.StartsWith('com/hrtoolkit/')) {
            $sourceClass = $name -replace '\$[^/]*\.class$', '.class'
            if (!$name.EndsWith('.class') -or !$allowed.Contains($sourceClass)) {
                throw "Unexpected application payload: $name"
            }
            $classStream = $entry.Open()
            try {
                $header = [byte[]]::new(8)
                for ($i = 0; $i -lt $header.Length; $i++) {
                    $value = $classStream.ReadByte()
                    if ($value -lt 0) { throw "Truncated class header: $name" }
                    $header[$i] = [byte]$value
                }
                if (($header[0..3] -join ',') -ne '202,254,186,190' -or $header[6] -ne 0 -or $header[7] -ne 52) {
                    throw "Application payload is not a Java 8 class: $name"
                }
            } finally { $classStream.Dispose() }
            $appClasses++
        } elseif ($name.StartsWith('web/')) {
            $relative = $name.Substring(4)
            if ($relative -notmatch '^(?:index\.html|assets/[A-Za-z0-9_.-]+\.(?:js|css|svg|woff2|ttf|png)|licenses/noto-sans-sc-OFL\.txt|favicon\.(?:svg|png))$') {
                throw "Unexpected maintenance web payload: $relative"
            }
            if ($relative -match '^assets/' -and !$inventoryFiles.Contains($relative)) {
                throw "Web asset missing from browser inventory: $relative"
            }
            $local = Join-Path $webRoot $relative
            if (!(Test-Path -LiteralPath $local -PathType Leaf)) { throw "Web asset absent from build output: $relative" }
            $stream = $entry.Open()
            try { $actual = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash } finally { $stream.Dispose() }
            if ($actual -ne (Get-FileHash -LiteralPath $local -Algorithm SHA256).Hash) {
                throw "Web asset does not match maintenance build output: $relative"
            }
            $webFiles++
        } elseif ($name -cmatch '^META-INF/versions/[0-9]+/(.+)$') {
            $versioned = $Matches[1]
            if ($versioned -cnotmatch $dependencyPath -and $versioned -cnotmatch '^(?:module-info\.class|OSGI-INF/MANIFEST\.MF)$') {
                throw "Unexpected versioned payload: $name"
            }
        } elseif ($name -cnotmatch $dependencyPath -and $name -cne 'logback.xml' -and
            ($name -cnotmatch '^META-INF/' -or $name -match '\.class$')) {
            throw "Unexpected dependency or resource: $name"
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
    foreach ($required in @('web/index.html', 'logback.xml', 'org/h2/Driver.class', 'META-INF/MANIFEST.MF', 'META-INF/services/java.sql.Driver') + $driverEntries) {
        if (!$entries.Contains($required)) { throw "Required maintenance JAR entry is missing: $required" }
    }
    $manifestReader = [IO.StreamReader]::new($archive.GetEntry('META-INF/MANIFEST.MF').Open())
    try { $manifestText = $manifestReader.ReadToEnd() } finally { $manifestReader.Dispose() }
    $mainSection = ($manifestText -split '\r?\n\r?\n', 2)[0]
    $mainClasses = [regex]::Matches($mainSection, '(?im)^Main-Class: ([^\r\n]+)\r?$')
    if ($mainClasses.Count -ne 1 -or $mainClasses[0].Groups[1].Value -cne 'com.hrtoolkit.console.bootstrap.MaintenanceApplication' -or
        $mainSection -match '(?im)^Class-Path:|^Main-Class:[^\r\n]*\r?\n ') { throw 'Unexpected maintenance JAR entry point or external classpath' }
    $driverReader = [IO.StreamReader]::new($archive.GetEntry('META-INF/services/java.sql.Driver').Open())
    try { $drivers = $driverReader.ReadToEnd().Trim() } finally { $driverReader.Dispose() }
    if ($drivers -cne 'org.h2.Driver') { throw 'Unexpected JDBC provider in maintenance JAR' }
} finally { $archive.Dispose() }

& (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $jarPath
[pscustomobject]@{
    jar = $jarPath
    sha256 = (Get-FileHash -LiteralPath $jarPath -Algorithm SHA256).Hash.ToLowerInvariant()
    allowlistedSources = $allowed.Count
    applicationClasses = $appClasses
    webFiles = $webFiles
    renderedWebModules = $modules.Count
} | ConvertTo-Json -Compress
