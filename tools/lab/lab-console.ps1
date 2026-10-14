param([Parameter(Mandatory=$true)][int]$Port,
      [string]$Command = '', [int]$WaitSeconds = 5)
$ErrorActionPreference = 'Stop'
if ($Port -notin @(2440,2441,2442,2443)) { throw 'Only isolated lab console ports are allowed.' }
$client = [Net.Sockets.TcpClient]::new('127.0.0.1', $Port)
try {
    $stream = $client.GetStream()
    $bytes = [Text.Encoding]::UTF8.GetBytes($Command + "`n")
    $stream.Write($bytes, 0, $bytes.Length)
    $buffer = [byte[]]::new(8192)
    $output = [Text.StringBuilder]::new()
    $deadline = [DateTime]::UtcNow.AddSeconds($WaitSeconds)
    while ([DateTime]::UtcNow -lt $deadline) {
        while ($stream.DataAvailable) {
            $count = $stream.Read($buffer, 0, $buffer.Length)
            if ($count -le 0) { break }
            [void]$output.Append([Text.Encoding]::UTF8.GetString($buffer, 0, $count))
        }
        Start-Sleep -Milliseconds 100
    }
    $text = $output.ToString()
    if ($Port -in @(2441,2443)) { $text = [regex]::Replace($text, '(?m)^.*\x1b\[K', '') }
    if ($text.Length -gt 12000) { $text = $text.Substring($text.Length - 12000) }
    $text
} finally { $client.Dispose() }
