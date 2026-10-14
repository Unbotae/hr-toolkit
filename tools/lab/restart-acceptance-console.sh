#!/bin/sh
set -eu
root=/opt/hr3/toolkit-work
jar=/opt/lab/hr-toolkit-console-20261015.jar
test -f /opt/lab/hr-toolkit-console-20261015-fixed.jar
unzip -p /opt/lab/hr-toolkit-console-20261015-fixed.jar META-INF/MANIFEST.MF |
    grep -q '^Main-Class: com.hrtoolkit.console.bootstrap.HrToolkitApplication'
test ! -f "$root/package-upgrade/active-job.json"
test ! -f "$root/database-backup/active-operation.json"
test ! -f "$root/database-backup/automatic-running.json"
for pid in $(pgrep -f 'java.*-jar /opt/lab/hr-toolkit-console-20261015.jar' || true); do
    for child in $(pgrep -P "$pid" -f '^/bin/sh -i$' || true); do
        kill -KILL "$child"
    done
    kill -TERM "$pid"
    n=0
    while kill -0 "$pid" 2>/dev/null && [ "$n" -lt 15 ]; do
        sleep 1
        n=$((n + 1))
    done
    if kill -0 "$pid" 2>/dev/null; then kill -KILL "$pid"; fi
done
cp "$jar" "$jar.before-fixed"
mv /opt/lab/hr-toolkit-console-20261015-fixed.jar "$jar"
chown appuser:appuser "$jar"
sh /opt/lab/start-acceptance-services.sh
sha256sum "$jar"
