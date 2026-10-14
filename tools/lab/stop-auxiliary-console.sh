#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/automatic-running.json
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/active-operation.json
for pid in $(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .* -jar /home/appuser/hr-toolkit-aux.jar .*--config=/home/appuser/hr-toolkit-aux/hr-toolkit.yml( |$)' || true); do
    kill -TERM "$pid"
    n=0
    while kill -0 "$pid" 2>/dev/null && [ "$n" -lt 15 ]; do sleep 1; n=$((n + 1)); done
    if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; fi
done
echo AUXILIARY_CONSOLE_STOPPED
