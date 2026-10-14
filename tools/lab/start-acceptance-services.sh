#!/bin/sh
set -eu
test -d /opt/hr3/toolkit-work
test -f /opt/dmdbms/data/DMDEMO/dm.ini
test -f /opt/lab/hr-toolkit-console-20261015.jar
chown appuser:appuser /opt/lab/hr-toolkit-console-20261015.jar
chown -R appuser:appuser /opt/hr3/webapp
if ! pgrep -x dmserver >/dev/null; then
    su -s /bin/sh dmdba -c 'cd /opt/dmdbms/bin; export LD_LIBRARY_PATH=/opt/dmdbms/bin; nohup ./dmserver /opt/dmdbms/data/DMDEMO/dm.ini -noconsole >/opt/dmdbms/data/DMDEMO/lab-start.log 2>&1 </dev/null &'
fi
if ! pgrep -f '^java .* -jar /opt/lab/hr-toolkit-console-20261015.jar ' >/dev/null; then
    su -s /bin/sh appuser -c 'cd /opt/hr3; export JAVA_HOME=/opt/java/temurin8; export PATH=$JAVA_HOME/bin:$PATH; nohup java -Dfile.encoding=UTF-8 -Xms64m -Xmx256m -jar /opt/lab/hr-toolkit-console-20261015.jar --host=0.0.0.0 --port=18185 --base-path=/hr-toolkit --config=/opt/hr3/toolkit-appuser.yml --work-dir=/opt/hr3/toolkit-work >/opt/hr3/console-20261015.log 2>&1 </dev/null &'
fi
echo SERVICES_LAUNCHED
