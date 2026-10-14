#!/bin/sh
set -eu
# Run only in the writable auxiliary overlay, never the original or main VM.
key=${1:?base64 public key required}
mount -o remount,rw /
mkdir -p /root/.ssh /etc/systemd/network /etc/systemd/system/serial-getty@ttyS0.service.d /run/sshd
chmod 700 /root/.ssh
printf '%s' "$key" | base64 -d >> /root/.ssh/authorized_keys
printf '\n' >> /root/.ssh/authorized_keys
chmod 600 /root/.ssh/authorized_keys
printf 'hr-toolkit-auxiliary\n' > /etc/hostname
printf '[Match]\nName=enp0s2\n\n[Network]\nAddress=10.0.2.15/24\nGateway=10.0.2.2\nDNS=10.0.2.3\n' > /etc/systemd/network/05-toolkit-lab.network
printf '[Service]\nExecStart=\nExecStart=-/sbin/agetty --autologin root --noclear ttyS0 115200 vt100\n' > /etc/systemd/system/serial-getty@ttyS0.service.d/override.conf
systemctl --root=/ mask redis-server.service apt-daily.service apt-daily-upgrade.service snapd.service snapd.socket
ip link set enp0s2 up
ip addr replace 10.0.2.15/24 dev enp0s2
ip route replace default via 10.0.2.2
/usr/sbin/sshd
sync
echo AUXILIARY_SSH_READY
