#!/bin/sh
set -eu

test -d /opt/hr3/toolkit-work
test -r /proc/1157/stat
test -r /proc/1518/stat
test "$(cat /proc/1157/comm)" = dmserver
test "$(cat /proc/1518/comm)" = java
test ! -f /opt/hr3/toolkit-work/package-upgrade/active-job.json
test ! -f /opt/hr3/toolkit-work/database-backup/active-operation.json
test ! -f /opt/hr3/toolkit-work/database-backup/automatic-running.json

check_hash() {
    test "$(sha256sum "$2" | awk '{print $1}')" = "$1"
    printf 'PASS SHA256 %s %s\n' "$1" "$2"
}
check_hash c6187352b1a5917708d046d35053de96d7036289612b953ad1f400421672a2a6 /opt/lab/hr-toolkit-console-20261015.jar
check_hash e5535bbef76d62bf7806fc7def19ed8fa4c373799e84b3a9d440702facb0f24a /opt/hr3/config/application.yml
check_hash 5b6cfd7996dae45ebcb158ac4f1b4111334963c859d372b936d622c4d18004f1 /opt/apache-tomcat-9.0.31/webapps/longshine.war
check_hash 47457681fb0deb8756550013be891dade606191c1fcae5847e997bbd6e688a62 /opt/hr3/interface/longshine-api-1.0.4.jar
check_hash 8f658f04bdb4fb82c5186b5127b9a5bed854e3f030a0d4df7e94018ff98efc9c /opt/hr3/interface/application.yml
check_hash 744627c17a197453a82d0e72556a438fb883a1eaa3ebd985f3322ef0d85b0261 /opt/hr3/webapp/Index.html
ps -p 1157,1518 -o pid,user,lstart,comm

directory=$(mktemp -d /opt/lab/final-readback-20261015-XXXXXX)
curl -fsS --max-time 30 -X POST -H 'Content-Type: application/json' --data '{}' \
    http://127.0.0.1:8080/longshine/api/Com/GetCustTag -o "$directory/hr-startup-response.json"
test -s "$directory/hr-startup-response.json"
printf 'PASS HR_STARTUP_PROBE_HTTP200 response retained privately at %s\n' "$directory/hr-startup-response.json"
sha256sum "$directory/hr-startup-response.json"
curl -fsS --max-time 10 http://127.0.0.1:18185/hr-toolkit/api/health
printf '\nPASS NO_ACTIVE_UPGRADE_OR_BACKUP_AND_ORIGINAL_APPLICATION_ARTIFACTS\n'
