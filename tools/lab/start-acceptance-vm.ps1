param([ValidateSet('Normal', 'Rescue')][string]$Mode = 'Normal')
$ErrorActionPreference = 'Stop'
$lab = 'E:\hr-toolkit-lab'
$disk = Join-Path $lab 'vm\hr-app-acceptance.qcow2'
$running = Get-CimInstance Win32_Process -Filter "Name='qemu-system-x86_64.exe'"
if ($running | Where-Object { $_.CommandLine -match [regex]::Escape($disk) }) {
    throw 'The acceptance disk is already attached to a running VM.'
}
$arguments = @('-name', 'hr-toolkit-acceptance', '-machine', 'q35', '-cpu', 'Nehalem',
    '-accel', 'tcg,thread=multi', '-m', '4096', '-smp', '4',
    '-drive', "file=$disk,if=virtio,format=qcow2,cache=writeback",
    '-netdev', 'user,id=net0,hostfwd=tcp:127.0.0.1:2240-:22,hostfwd=tcp:127.0.0.1:18194-:18185,hostfwd=tcp:127.0.0.1:18094-:8080,hostfwd=tcp:127.0.0.1:25236-:5236',
    '-device', 'virtio-net-pci,netdev=net0', '-display', 'none',
    '-serial', 'tcp:127.0.0.1:2440,server=on,wait=off',
    '-monitor', 'tcp:127.0.0.1:2441,server=on,wait=off')
if ($Mode -eq 'Rescue') {
    $arguments += @('-kernel', (Join-Path $lab 'vm\boot\boot\vmlinuz-5.15.0-198-generic'),
        '-initrd', (Join-Path $lab 'vm\boot\boot\initrd.img-5.15.0-198-generic'),
        '-append', '"root=/dev/vda1 rw console=ttyS0 init=/bin/bash"')
}
$process = Start-Process -FilePath (Join-Path $lab 'qemu\qemu-11.1.0\qemu-system-x86_64.exe') `
    -ArgumentList $arguments -WindowStyle Hidden -PassThru `
    -RedirectStandardError (Join-Path $lab 'acceptance-stderr.log')
"QEMU_PID=$($process.Id) MODE=$Mode"
