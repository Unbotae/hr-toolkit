param(
    [Parameter(Mandatory = $true)]
    [string]$Jar
)

$ErrorActionPreference = 'Stop'
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead($jarPath)
$mainClass = 'com.hrtoolkit.console.platform.backup.IndependentBackupMain'
$entries = [System.Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
$appClasses = 0
$linuxJna = @('com/sun/jna/linux-x86-64/libjnidispatch.so', 'com/sun/jna/linux-aarch64/libjnidispatch.so')
try {
    foreach ($entry in $archive.Entries) {
        $name = $entry.FullName
        if (!$entries.Add($name) -or $name -match '\\|(?:^|/)\.{1,2}(?:/|$)|^/') {
            throw "Invalid backup JAR entry: $name"
        }
        if ($name.EndsWith('/')) { continue }
        if ($name -cmatch '^com/hrtoolkit/console/platform/(?:backup/[A-Za-z0-9_$]+|(?:maintenance/LocalDatabaseLock|backupbridge/(?:BackupMailbox|BackupDownloadFrames|LocalBackupStream|DamengScheduleOptions|DamengExportScope))(?:\$[A-Za-z0-9_$]+)?)\.class$') {
            $appClasses++
        } elseif ($name -cmatch '^com/sun/jna/(?:[A-Za-z0-9_$]+/)*[A-Za-z0-9_$]+\.class$' -or
                  $linuxJna -ccontains $name -or $name -cin @('META-INF/AL2.0', 'META-INF/LGPL2.1')) {
            # The native reader supports these two Linux ABIs.
        } elseif ($name -cnotmatch '^(?:com/fasterxml/jackson/(?:annotation|core|databind)/(?:[A-Za-z0-9_$]+/)*(?:[A-Za-z0-9_$]+|package-info)\.class|META-INF/(?:MANIFEST\.MF|(?:LICENSE|NOTICE)(?:\.txt)?|FastDoubleParser-(?:LICENSE|NOTICE)|thirdparty-LICENSE|maven/(?:com\.fasterxml\.jackson\.core/jackson-(?:annotations|core|databind)|com\.hrtoolkit/hr-toolkit-backup)/pom\.(?:xml|properties)|services/com\.fasterxml\.jackson\.core\.(?:JsonFactory|ObjectCodec)))$') {
            throw "Unexpected backup JAR entry: $name"
        }
        if ($name.EndsWith('.class')) {
            $reader = [IO.BinaryReader]::new($entry.Open())
            try {
                $header = $reader.ReadBytes(8)
                if ($header.Length -ne 8 -or ($header[6] * 256 + $header[7]) -gt 52) {
                    throw "Class is not compatible with Java 8: $name"
                }
            } finally { $reader.Dispose() }
        }
    }
    foreach ($native in $linuxJna) {
        if (!$entries.Contains($native)) { throw "Missing backup native runtime: $native" }
    }

    $manifest = $archive.GetEntry('META-INF/MANIFEST.MF')
    if (!$manifest -or !$entries.Contains(($mainClass.Replace('.', '/') + '.class'))) {
        throw 'Independent backup entry point is absent'
    }
    $reader = [IO.StreamReader]::new($manifest.Open())
    try { $manifestText = $reader.ReadToEnd() } finally { $reader.Dispose() }
    $mainSection = (($manifestText -replace '\r?\n ', '') -split '\r?\n\r?\n', 2)[0]
    $mainClasses = [regex]::Matches($mainSection, '(?im)^Main-Class: ([^\r\n]+)\r?$')
    if ($mainClasses.Count -ne 1 -or $mainClasses[0].Groups[1].Value -cne $mainClass -or
        $mainSection -match '(?im)^Class-Path:') {
        throw 'Unexpected independent backup JAR entry point or external classpath'
    }
} finally { $archive.Dispose() }

& (Join-Path $PSScriptRoot 'verify-release-jar.ps1') -Jar $jarPath
Write-Output "PASS: independent Java 8 backup JAR ($appClasses application classes)"
