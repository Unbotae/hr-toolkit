#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/automatic-running.json
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/active-operation.json
timedatectl set-ntp false
date -u -s "$1"
