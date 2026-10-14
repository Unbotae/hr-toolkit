#!/bin/sh
set -eu
pid=$(pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .* -jar /home/appuser/hr-toolkit-aux.jar .*--config=/home/appuser/hr-toolkit-aux/hr-toolkit.yml( |$)' || true)
case "$pid" in ''|*[!0-9]*) exit 2 ;; esac
exec su -s /bin/sh appuser -c "/opt/java/jdk1.8.0_291/bin/jstack $pid"
