#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/automatic-running.json
if command -v mysqld >/dev/null 2>&1; then
    echo MYSQL_ALREADY_INSTALLED
    exit 0
fi
swap=/home/appuser/hr-toolkit-aux/mysql-acceptance.swap
if [ ! -f "$swap" ]; then
    fallocate -l 1G "$swap"
    chmod 600 "$swap"
    mkswap "$swap" >/dev/null
    swapon "$swap"
fi
install -D -m 644 /home/appuser/mysql-acceptance.cnf /etc/mysql/mysql.conf.d/hr-toolkit-acceptance.cnf
systemctl mask mysql.service
export DEBIAN_FRONTEND=noninteractive
apt-get -o Acquire::Retries=2 -o Acquire::http::Timeout=30 update
apt-get -o Acquire::Retries=2 -o Acquire::http::Timeout=30 --no-install-recommends -y install mysql-server-8.0
systemctl unmask mysql.service
systemctl start mysql.service
mysql --protocol=socket -uroot -N -e 'SELECT VERSION()'
echo AUXILIARY_NATIVE_MYSQL_READY
