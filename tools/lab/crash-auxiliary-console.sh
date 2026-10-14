#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
home=/home/appuser/hr-toolkit-aux
test ! -f "$home/work/database-backup/automatic-running.json"
test ! -f "$home/work/database-backup/active-operation.json"
test ! -f "$home/work/package-upgrade/active-job.json"
pid=$(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .* -jar /home/appuser/hr-toolkit-aux.jar .*--config=/home/appuser/hr-toolkit-aux/hr-toolkit.yml( |$)' || true)
case "$pid" in ''|*[!0-9]*) exit 2 ;; esac
kill -KILL "$pid"
echo ISOLATED_AUXILIARY_CONSOLE_CRASHED
