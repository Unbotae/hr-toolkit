#!/bin/sh
set -eu
ROOT=/opt/lab/deploy-script-fixture
SOURCE_DIR=${1:?deployment script directory required}
LABEL=${2:?red or green required}
case "$SOURCE_DIR" in "$ROOT/"*) ;; *) exit 2 ;; esac
case "$LABEL" in red|green) ;; *) exit 2 ;; esac
[ "$(id -un)" = appuser ]
RUN=$(mktemp -d "$ROOT/no-curl-$LABEL-XXXXXX")
echo "EVIDENCE=$RUN"
exec >"$RUN/result.log" 2>&1
snapshot() {
  for protected in 1157 1518; do
    awk '{print $1, $2, $22}' "/proc/$protected/stat"
    sha256sum "/proc/$protected/cmdline"
  done
}
snapshot >"$RUN/protected.before"
[ -z "$(ss -ltnH 'sport = :18188')" ]
mkdir "$RUN/deploy" "$RUN/bin" "$RUN/config" "$RUN/home" "$RUN/tmp"
for script in start.sh stop.sh process-identity.sh; do cp "$SOURCE_DIR/$script" "$RUN/deploy/$script"; done
cp /opt/lab/hr-toolkit-console-20261015.jar "$RUN/hr-toolkit-console.jar"
[ "$(sha256sum "$RUN/hr-toolkit-console.jar" | awk '{print $1}')" = bc800c6d5cc80ccd5dc3bdb7a26bfd6cadd8123c74545183a166c25791382dc8 ]
for tool in dirname awk readlink mkdir nohup sleep rm; do ln -s "$(command -v "$tool")" "$RUN/bin/$tool"; done
if PATH="$RUN/bin" /bin/sh -c 'command -v curl'; then echo 'FAIL: restricted PATH contains curl'; exit 1; fi
export JAVA_BIN=/opt/java/temurin8/bin/java
export HR_TOOLKIT_HOST=127.0.0.1 HR_TOOLKIT_PORT=18188 HR_TOOLKIT_BASE_PATH=/hr-toolkit
export HR_TOOLKIT_START_TIMEOUT_SECONDS=300 HR_TOOLKIT_JAR="$RUN/hr-toolkit-console.jar"
export HR_TOOLKIT_CONFIG="$RUN/config/hr-toolkit.yml" HR_TOOLKIT_WORK_DIR="$RUN/work"
export HR_TOOLKIT_LOG_DIR="$RUN/logs" HR_TOOLKIT_PID_FILE="$RUN/hr-toolkit.pid"
export HOME="$RUN/home" TMPDIR="$RUN/tmp"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$RUN/tmp -Duser.home=$RUN/home"
cd "$RUN"
. "$RUN/deploy/process-identity.sh"
JAR=$HR_TOOLKIT_JAR
PID_FILE=$HR_TOOLKIT_PID_FILE
cleanup() {
  RESULT=$?
  trap - EXIT
  if [ -f "$PID_FILE" ] && toolkit_read_pid && toolkit_verify_process "$TOOLKIT_PID"; then
    sh "$RUN/deploy/stop.sh" >"$RUN/cleanup-stop.log" 2>&1 || RESULT=1
  fi
  snapshot >"$RUN/protected.after"
  cmp "$RUN/protected.before" "$RUN/protected.after" || RESULT=1
  echo "TEST_EXIT=$RESULT"
  exit "$RESULT"
}
trap cleanup EXIT
trap 'exit 2' HUP INT TERM
set +e
PATH="$RUN/bin" /bin/sh "$RUN/deploy/start.sh" >"$RUN/start-no-curl.log" 2>&1
RC=$?
set -e
echo "NO_CURL_FIRST_START_EXIT=$RC"
cat "$RUN/start-no-curl.log"
[ "$RC" -eq 0 ] || { echo 'FAIL: no-curl process-only startup was rejected'; exit 1; }
grep '^进程已启动，未安装curl，未验证HTTP' "$RUN/start-no-curl.log"
toolkit_read_pid
OWN_PID=$TOOLKIT_PID
toolkit_verify_process "$OWN_PID"
toolkit_start_time "$OWN_PID" >"$RUN/own-start-time.txt"
sha256sum "/proc/$OWN_PID/cmdline" >"$RUN/own-cmdline.sha256"
echo "PASS: genuine Java/JAR/PID/starttoken verified for PID=$OWN_PID; HTTP explicitly unverified"
sh "$RUN/deploy/stop.sh" >"$RUN/stop.log" 2>&1
[ ! -e "$PID_FILE" ]
[ ! -d "/proc/$OWN_PID" ]
[ -z "$(ss -ltnH 'sport = :18188')" ]
echo 'PASS: own Java stopped with normal PATH; pidfile removed; 18188 free'
