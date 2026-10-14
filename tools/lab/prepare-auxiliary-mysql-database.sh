#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
fixture=/home/appuser/mysql-bootstrap-private.sql
test -f "$fixture"
trap 'rm -f -- "$fixture"' EXIT HUP INT TERM
mysql --protocol=socket -uroot < "$fixture"
chown appuser:appuser /home/appuser/aux-mysql-application-private.yml
chmod 600 /home/appuser/aux-mysql-application-private.yml
echo MYSQL_ISOLATED_DATABASE_READY
