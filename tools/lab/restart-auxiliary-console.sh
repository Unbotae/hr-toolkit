#!/bin/sh
set -eu
home=/home/appuser/hr-toolkit-aux
unzip -p /home/appuser/hr-toolkit-aux-fixed.jar META-INF/MANIFEST.MF |
    grep -q '^Main-Class: com.hrtoolkit.console.bootstrap.HrToolkitApplication'
test ! -f "$home/work/database-backup/automatic-running.json"
test ! -f "$home/work/database-backup/active-operation.json"
for pid in $(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .* -jar /home/appuser/hr-toolkit-aux.jar .*--config=/home/appuser/hr-toolkit-aux/hr-toolkit.yml( |$)' || true); do
    kill -TERM "$pid"
    n=0
    while kill -0 "$pid" 2>/dev/null && [ "$n" -lt 15 ]; do sleep 1; n=$((n + 1)); done
    if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; fi
done
mv /home/appuser/hr-toolkit-aux-fixed.jar /home/appuser/hr-toolkit-aux.jar
sh /home/appuser/start-auxiliary-console.sh
sha256sum /home/appuser/hr-toolkit-aux.jar
