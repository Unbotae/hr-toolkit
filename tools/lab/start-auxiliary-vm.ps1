param([ValidateSet('Normal', 'Rescue')][string]$Mode = 'Normal')
$ErrorActionPreference = 'Stop'
$lab = 'E:\hr-toolkit-lab'
$disk = Join-Path $lab 'vm\hr-aux-acceptance.qcow2'
if (Get-CimInstance Win32_Process -Filter "Name='qemu-system-x86_64.exe'" |
    Where-Object { $_.CommandLine -match [regex]::Escape($disk) }) {
    throw 'The auxiliary acceptance disk is already in use.'
}
$arguments = @('-name', 'hr-toolkit-auxiliary', '-machine', 'q35', '-cpu', 'Nehalem',
    '-accel', 'tcg,thread=single', '-m', '768', '-smp', '1',
    '-drive', "file=$disk,if=virtio,format=qcow2,cache=writeback",
    '-netdev', 'user,id=net0,hostfwd=tcp:127.0.0.1:2241-:22,hostfwd=tcp:127.0.0.1:18195-:18185',
    '-device', 'virtio-net-pci,netdev=net0', '-display', 'none',
    '-serial', 'tcp:127.0.0.1:2442,server=on,wait=off',
    '-monitor', 'tcp:127.0.0.1:2443,server=on,wait=off')
if ($Mode -eq 'Rescue') {
    $arguments += @('-kernel', (Join-Path $lab 'vm\boot\boot\vmlinuz-5.15.0-198-generic'),
        '-initrd', (Join-Path $lab 'vm\boot\boot\initrd.img-5.15.0-198-generic'),
        '-append', '"root=/dev/vda1 rw console=ttyS0 init=/bin/bash"')
}
$process = Start-Process -FilePath (Join-Path $lab 'qemu\qemu-11.1.0\qemu-system-x86_64.exe') `
    -ArgumentList $arguments -WindowStyle Hidden -PassThru `
    -RedirectStandardError (Join-Path $lab 'auxiliary-stderr.log')
"AUXILIARY_QEMU_PID=$($process.Id) MODE=$Mode"
