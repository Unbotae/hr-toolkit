param(
    [Parameter(Mandatory = $true)]
    [string]$Jar
)

$ErrorActionPreference = "Stop"
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
Add-Type -AssemblyName System.IO.Compression.FileSystem

$forbiddenNames = New-Object System.Collections.Generic.List[string]
$forbiddenContent = New-Object System.Collections.Generic.List[string]
$forbiddenCredentials = New-Object System.Collections.Generic.List[string]
$archive = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
try {
    foreach ($entry in $archive.Entries) {
        $name = $entry.FullName.Replace('\', '/')
        if ($name.EndsWith('/')) { continue }
        $leaf = [System.IO.Path]::GetFileName($name)

        $forbiddenName =
            $name -match '(^|/)\.visual-run-' -or
            $leaf -match '^(?i:\.env(?:\..+)?|(?:application|hr-toolkit)(?:[-_.].+)?\.(?:ya?ml|properties|json)|(?:credentials?|secrets?)(?:[-_.].+)?\.(?:ya?ml|properties|json|txt|env))$' -or
            $leaf -match '(?i)\.(?:vault|dpapi|pem|p12|pfx|key|jks|keystore|pkcs8?)$' -or
            $name -match '^com/hrtoolkit/.+(?:Test|Tests|TestCase)\.class$' -or
            $name -like 'purejavacomm/testsuite/*' -or
            $name -like 'ch/qos/logback/core/testUtil/*'
        if ($forbiddenName) {
            $forbiddenNames.Add($name)
            continue
        }

        $isClass = $leaf.EndsWith('.class', [System.StringComparison]::OrdinalIgnoreCase)
        $scanPrivateKey = -not $isClass -or $name -like 'com/hrtoolkit/*.class'
        if ($scanPrivateKey) {
            $stream = $entry.Open()
            $memory = New-Object System.IO.MemoryStream
            try {
                $stream.CopyTo($memory)
                $text = [System.Text.Encoding]::UTF8.GetString($memory.ToArray())
                if ($text -match '-----BEGIN (?:(?:RSA|EC|OPENSSH|DSA|ENCRYPTED) )?PRIVATE KEY-----') {
                    $forbiddenContent.Add($name)
                }
                if (-not $isClass -and $text -match '(?im)^\uFEFF?\s*(?:\{\s*)?[''"]?(?:password|passwd|pwd|token|secret|api[-_.]?key|access[-_.]?key|client[-_.]?secret)[''"]?\s*[:=]\s*[''"]?(?!\s*(?:\$\{|<|REDACTED\b|MASKED\b|\*{3,}|null\b|none\b|false\b|true\b))[^\s#''",;}]{4,}') {
                    $forbiddenCredentials.Add($name)
                }
            } finally {
                $memory.Dispose()
                $stream.Dispose()
            }
        }
    }
} finally {
    $archive.Dispose()
}

if ($forbiddenNames.Count -gt 0) {
    throw "Release JAR contains forbidden configuration, key, or test entries: $($forbiddenNames -join ', ')"
}
if ($forbiddenContent.Count -gt 0) {
    throw "Release JAR contains private-key material: $($forbiddenContent -join ', ')"
}
if ($forbiddenCredentials.Count -gt 0) {
    throw "Release JAR contains credential-like assignments: $($forbiddenCredentials -join ', ')"
}

Write-Output "PASS: release JAR configuration, key, and test-content gate"
