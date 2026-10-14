param(
    [Parameter(Mandatory=$true)][string]$Original,
    [Parameter(Mandatory=$true)][string]$Injected,
    [Parameter(Mandatory=$true)][string]$Configuration
)
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
function EntryHash($entry) {
    $stream=$entry.Open()
    $sha=[Security.Cryptography.SHA256]::Create()
    try { return [Convert]::ToHexString($sha.ComputeHash($stream)) }
    finally { $stream.Dispose(); $sha.Dispose() }
}
$source=[IO.Compression.ZipFile]::OpenRead($Original)
$output=[IO.Compression.ZipFile]::OpenRead($Injected)
try {
    $expectedHash=(Get-FileHash -LiteralPath $Configuration -Algorithm SHA256).Hash
    $differences=@()
    $checked=0
    foreach ($entry in $source.Entries) {
        $other=$output.GetEntry($entry.FullName)
        if ($null -eq $other) { throw "Missing entry: $($entry.FullName)" }
        $actual=EntryHash $other
        if ($entry.FullName -eq 'WEB-INF/classes/application.yml') {
            if ($actual -ne $expectedHash) { throw 'Injected configuration hash differs' }
        } elseif ($actual -ne (EntryHash $entry)) { $differences += $entry.FullName }
        $checked++
    }
    if ($differences.Count -gt 0) { throw "Unexpected content changes: $($differences -join ', ')" }
    if ($output.Entries.Count -ne $source.Entries.Count) { throw 'Unexpected archive entry count' }
    [pscustomobject]@{passed=$true; checkedEntries=$checked; unexpectedDifferences=$differences.Count; configurationSha256=$expectedHash} | ConvertTo-Json
} finally { $source.Dispose(); $output.Dispose() }
