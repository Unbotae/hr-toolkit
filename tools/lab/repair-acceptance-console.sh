#!/bin/sh
set -eu
# Isolated acceptance VM only. The console is not exposed outside the Windows host.
test -d /opt/hr3/toolkit-work
mkdir -p /etc/systemd/system/serial-getty@ttyS0.service.d /etc/systemd/network
printf '[Service]\nExecStart=\nExecStart=-/sbin/agetty --autologin root --noclear ttyS0 115200 vt100\n' > /etc/systemd/system/serial-getty@ttyS0.service.d/override.conf
printf '[Match]\nName=enp0s2\n\n[Network]\nAddress=10.0.2.15/24\nGateway=10.0.2.2\nDNS=10.0.2.3\n' > /etc/systemd/network/05-toolkit-lab.network
sync
echo ACCEPTANCE_CONSOLE_CONFIGURED
