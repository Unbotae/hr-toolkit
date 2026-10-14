$ErrorActionPreference = 'Stop'
if (Get-NetTCPConnection -LocalPort 26380 -State Listen -ErrorAction SilentlyContinue) {
    'LAB_REDIS_RELAY_ALREADY_LISTENING'
    return
}
$arguments = @('-i', 'E:\hr-toolkit-lab\acceptance-ssh-20261015', '-p', '2240',
    '-o', 'BatchMode=yes', '-o', 'ExitOnForwardFailure=yes', '-N', '-L', '127.0.0.1:26380:127.0.0.1:6379', 'root@127.0.0.1')
$process = Start-Process -FilePath (Get-Command ssh.exe).Source -ArgumentList $arguments -WindowStyle Hidden -PassThru `
    -RedirectStandardError 'E:\hr-toolkit-lab\redis-lab-relay.log'
"LAB_REDIS_RELAY_PID=$($process.Id)"
