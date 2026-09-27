$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$build = Join-Path $root 'build'
$nettyAndSqlite = @(
    'lib\netty-buffer.jar',
    'lib\netty-codec-http.jar',
    'lib\netty-codec.jar',
    'lib\netty-common.jar',
    'lib\netty-handler.jar',
    'lib\netty-resolver.jar',
    'lib\netty-transport.jar',
    'lib\sqlite-jdbc.jar',
    'lib\slf4j-api.jar',
    'lib\slf4j-nop.jar'
) | ForEach-Object { Join-Path $root $_ }
$pty = @(
    'lib\pty4j-0.12.10-jdk8.jar',
    'lib\pty4j-purejavacomm.jar',
    'lib\jetbrains-annotations.jar',
    'lib\slf4j-api-1.7.36.jar',
    'lib\slf4j-nop-1.7.36.jar',
    'lib\jna-5.12.1.jar',
    'lib\jna-platform-5.12.1.jar'
) | ForEach-Object { Join-Path $root $_ }
$ssh = @(
    'lib\jsch-0.2.26.jar'
) | ForEach-Object { Join-Path $root $_ }
$database = @(
    'lib\snakeyaml.jar',
    'lib\dmjdbc.jar',
    'lib\mysql-connector.jar'
) | ForEach-Object { Join-Path $root $_ }
$redis = @(
    'lib\jedis.jar',
    'lib\commons-pool2.jar'
) | ForEach-Object { Join-Path $root $_ }
$excel = @(
    'lib\poi-5.5.1.jar',
    'lib\poi-ooxml-5.5.1.jar',
    'lib\poi-ooxml-lite-5.5.1.jar',
    'lib\xmlbeans-5.3.0.jar',
    'lib\commons-compress-1.28.0.jar',
    'lib\commons-io-2.21.0.jar',
    'lib\curvesapi-1.08.jar',
    'lib\log4j-api-2.24.3.jar',
    'lib\log4j-core-2.24.3.jar',
    'lib\commons-collections4-4.5.0.jar',
    'lib\commons-codec-1.20.0.jar',
    'lib\commons-math3-3.6.1.jar',
    'lib\SparseBitSet-1.3.jar'
) | ForEach-Object { Join-Path $root $_ }

New-Item -ItemType Directory -Force -Path $build | Out-Null

Write-Host 'Runtime:'
& java -version

$compileClasspath = (($nettyAndSqlite + $pty + $ssh + $database + $redis + $excel) -join ';')
$sources = @(
    (Join-Path $root 'src\main\java\com\hrtoolkit\spike\PlatformSmoke.java'),
    (Join-Path $root 'src\main\java\com\hrtoolkit\spike\WebSocketPtyBridge.java'),
    (Join-Path $root 'src\main\java\com\hrtoolkit\spike\StreamingTransferServer.java'),
    (Join-Path $root 'src\main\java\com\hrtoolkit\spike\ApplicationStartupState.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\PlatformSmokeTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\SQLiteCrashWriter.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\SQLiteResilienceTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\PseudoTerminalSmokeTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\LinuxPseudoTerminalBehaviorTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\WebSocketPtyBridgeTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\WebSocketPtyLifecycleTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\StreamingTransferTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\SshSftpSmokeTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\JdbcDriverIsolationTest.java'),
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\RedisConfigProbeTest.java')
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\ApplicationStartupStateTest.java')
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\DmSessionBehaviorTest.java')
    (Join-Path $root 'src\test\java\com\hrtoolkit\spike\StreamingExcelExportTest.java')
)

& javac -encoding UTF-8 -source 8 -target 8 -cp $compileClasspath -d $build @sources
if ($LASTEXITCODE -ne 0) {
    throw 'Compilation failed.'
}

& java -cp ((@($build) + $nettyAndSqlite) -join ';') com.hrtoolkit.spike.PlatformSmokeTest
if ($LASTEXITCODE -ne 0) {
    throw 'HTTP/WebSocket/SQLite smoke test failed.'
}

& java -cp ((@($build) + $nettyAndSqlite) -join ';') com.hrtoolkit.spike.SQLiteResilienceTest
if ($LASTEXITCODE -ne 0) {
    throw 'SQLite resilience test failed.'
}

& java -cp ((@($build) + $pty) -join ';') com.hrtoolkit.spike.PseudoTerminalSmokeTest
if ($LASTEXITCODE -ne 0) {
    throw 'PTY smoke test failed.'
}

& java -cp ((@($build) + $pty) -join ';') com.hrtoolkit.spike.LinuxPseudoTerminalBehaviorTest
if ($LASTEXITCODE -ne 0) {
    throw 'Linux PTY behavior test failed.'
}

& java -cp ((@($build) + $nettyAndSqlite + $pty) -join ';') com.hrtoolkit.spike.WebSocketPtyBridgeTest
if ($LASTEXITCODE -ne 0) {
    throw 'WebSocket to PTY bridge test failed.'
}

& java -cp ((@($build) + $nettyAndSqlite + $pty) -join ';') com.hrtoolkit.spike.WebSocketPtyLifecycleTest
if ($LASTEXITCODE -ne 0) {
    throw 'WebSocket to PTY lifecycle test failed.'
}

& java -Xmx64m -cp ((@($build) + $nettyAndSqlite) -join ';') com.hrtoolkit.spike.StreamingTransferTest
if ($LASTEXITCODE -ne 0) {
    throw 'Streaming upload/download test failed.'
}

& java -cp ((@($build) + $ssh) -join ';') com.hrtoolkit.spike.SshSftpSmokeTest
if ($LASTEXITCODE -ne 0) {
    throw 'SSH/SFTP smoke test failed.'
}

& java -cp ((@($build) + $database) -join ';') com.hrtoolkit.spike.JdbcDriverIsolationTest `
    (Join-Path $root 'lib\dmjdbc.jar') `
    (Join-Path $root 'lib\mysql-connector.jar')
if ($LASTEXITCODE -ne 0) {
    throw 'JDBC driver isolation test failed.'
}

& java -cp ((@($build) + $database + $redis) -join ';') com.hrtoolkit.spike.RedisConfigProbeTest
if ($LASTEXITCODE -ne 0) {
    throw 'Redis configuration probe test failed.'
}

& java -cp $build com.hrtoolkit.spike.ApplicationStartupStateTest
if ($LASTEXITCODE -ne 0) {
    throw 'Application startup state test failed.'
}

& java -cp ((@($build) + $database) -join ';') com.hrtoolkit.spike.DmSessionBehaviorTest
if ($LASTEXITCODE -ne 0) {
    throw 'DM session behavior test failed.'
}

& java -Xmx128m -cp ((@($build) + $excel) -join ';') com.hrtoolkit.spike.StreamingExcelExportTest
if ($LASTEXITCODE -ne 0) {
    throw 'Streaming Excel export test failed.'
}

$majorVersion = & javap -verbose (Join-Path $build 'com\hrtoolkit\spike\PlatformSmoke.class') |
    Select-String 'major version:'
if ($majorVersion -notmatch 'major version:\s+52') {
    throw "Expected Java 8 bytecode, got: $majorVersion"
}

Write-Host 'PASS platform-smoke (Java 8 bytecode)'
