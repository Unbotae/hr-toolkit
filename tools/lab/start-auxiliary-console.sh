#!/bin/sh
set -eu
home=/home/appuser/hr-toolkit-aux
mkdir -p "$home/logs" "$home/work"
chown -R appuser:appuser "$home"
chown appuser:appuser /home/appuser/hr-toolkit-aux.jar
if pgrep -f '^/opt/java/jdk1.8.0_291/bin/java .* -jar /home/appuser/hr-toolkit-aux.jar .*--config=/home/appuser/hr-toolkit-aux/hr-toolkit.yml( |$)' >/dev/null; then
    echo AUXILIARY_CONSOLE_ALREADY_RUNNING
    exit 0
fi
su -s /bin/sh appuser -c "cd '$home' && nohup /opt/java/jdk1.8.0_291/bin/java -Xms32m -Xmx128m -jar /home/appuser/hr-toolkit-aux.jar --host=0.0.0.0 --port=18185 --base-path=/hr-toolkit --config=$home/hr-toolkit.yml --work-dir=$home/work > $home/console.log 2>&1 < /dev/null &"
echo AUXILIARY_CONSOLE_LAUNCHED
