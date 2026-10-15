#!/bin/sh
set -eu

test "$(hostname)" = hr-toolkit-auxiliary
home=/home/appuser/hr-toolkit-fresh-20261015
test -f "$home/hr-toolkit.yml"
test -f /home/appuser/hr-toolkit-aux.jar
mountpoint -q "$home/work"
test ! -f "$home/work/database-backup/active-operation.json"
test ! -f "$home/work/database-backup/automatic-running.json"
for pid in $(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .*--port=18186 .*hr-toolkit-fresh-20261015/' || true); do
    kill -TERM "$pid"
    n=0
    while kill -0 "$pid" 2>/dev/null && [ "$n" -lt 20 ]; do sleep 1; n=$((n + 1)); done
    if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; fi
done
cp /home/appuser/hr-toolkit-aux.jar "$home/hr-toolkit-console.jar"
su -s /bin/sh appuser -c "cd '$home' && nohup /opt/java/jdk1.8.0_291/bin/java -Xms24m -Xmx96m -jar $home/hr-toolkit-console.jar --host=127.0.0.1 --port=18186 --base-path=/hr-toolkit --config=$home/hr-toolkit.yml --work-dir=$home/work > $home/console.log 2>&1 < /dev/null &"
echo FRESH_CONSOLE_RESTARTED_WITH_ITS_CONFIG_KEY_AND_BACKUPS_PRESERVED
