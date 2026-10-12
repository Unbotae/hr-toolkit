#!/bin/bash
set -euo pipefail

# Only for the isolated Ubuntu acceptance VM, never a customer server.
test -d /opt/dmdbms
mount -o remount,rw /
install -d -m 700 /root/.ssh
install -m 600 /mnt/assets/lab-ssh.pub /root/.ssh/authorized_keys
install -d /etc/ssh/sshd_config.d
printf 'PermitRootLogin prohibit-password\nPubkeyAuthentication yes\n' > /etc/ssh/sshd_config.d/00-toolkit-lab.conf
cat > /etc/netplan/99-toolkit-lab.yaml <<'EOF'
network:
  version: 2
  ethernets:
    ens3:
      dhcp4: false
      addresses: [10.0.2.15/24]
      routes:
        - to: default
          via: 10.0.2.2
      nameservers:
        addresses: [10.0.2.3]
EOF
chmod 600 /etc/netplan/99-toolkit-lab.yaml
rm -f /etc/netplan/50-cloud-init.yaml
systemctl mask snapd.service snapd.socket snapd.seeded.service systemd-networkd-wait-online.service
sync
echo LAB_PREPARED
