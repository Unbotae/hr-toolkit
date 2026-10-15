#!/bin/sh
set -eu

ROOT=/opt/lab/deploy-script-fixture
EXPECTED=bc800c6d5cc80ccd5dc3bdb7a26bfd6cadd8123c74545183a166c25791382dc8
[ "$(id -un)" = appuser ] || { echo 'Run as appuser' >&2; exit 2; }
RUN=$(mktemp -d "$ROOT/real-jar-$(date +%Y%m%dT%H%M%S)-XXXXXX")
echo "EVIDENCE=$RUN"
exec >"$RUN/result.log" 2>&1
echo "EVIDENCE=$RUN"
date -Is
snapshot() {
  for protected in 1157 1518; do
    test -r "/proc/$protected/stat"
    awk '{print $1, $2, $22}' "/proc/$protected/stat"
    sha256sum "/proc/$protected/cmdline"
  done
}
snapshot >"$RUN/protected.before"
command -v curl
command -v python3
test -x /opt/java/temurin8/bin/java
[ -z "$(ss -ltnH 'sport = :18188')" ] || { echo 'FAIL: port 18188 already occupied'; exit 1; }
SOURCE=
for candidate in /opt/lab/hr-toolkit-console-20261015-fixed.jar /opt/lab/hr-toolkit-console-20261015.jar; do
  if [ -f "$candidate" ] && [ "$(sha256sum "$candidate" | awk '{print $1}')" = "$EXPECTED" ]; then
    SOURCE=$candidate
    break
  fi
done
[ -n "$SOURCE" ] || { echo 'FAIL: BC800C6D JAR not found'; exit 1; }
mkdir "$RUN/deploy" "$RUN/config" "$RUN/home" "$RUN/tmp"
cp "$SOURCE" "$RUN/hr-toolkit-console.jar"
for script in start.sh stop.sh process-identity.sh; do
  cp "$ROOT/new/deploy/$script" "$RUN/deploy/$script"
  cmp "$ROOT/new/deploy/$script" "$RUN/deploy/$script"
  sh -n "$RUN/deploy/$script"
done
sha256sum "$RUN/hr-toolkit-console.jar" "$RUN/deploy/"*.sh >"$RUN/artifact-sha256.txt"
[ "$(sha256sum "$RUN/hr-toolkit-console.jar" | awk '{print $1}')" = "$EXPECTED" ]
export JAVA_BIN=/opt/java/temurin8/bin/java
export HR_TOOLKIT_HOST=127.0.0.1 HR_TOOLKIT_PORT=18188 HR_TOOLKIT_BASE_PATH=/hr-toolkit
export HR_TOOLKIT_START_TIMEOUT_SECONDS=300
export HR_TOOLKIT_JAR="$RUN/hr-toolkit-console.jar"
export HR_TOOLKIT_CONFIG="$RUN/config/hr-toolkit.yml"
export HR_TOOLKIT_WORK_DIR="$RUN/work" HR_TOOLKIT_LOG_DIR="$RUN/logs"
export HR_TOOLKIT_PID_FILE="$RUN/hr-toolkit.pid"
export HOME="$RUN/home" TMPDIR="$RUN/tmp"
export JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$RUN/tmp -Duser.home=$RUN/home"
cd "$RUN"
[ ! -e "$HR_TOOLKIT_CONFIG" ] && [ ! -e "$HR_TOOLKIT_WORK_DIR" ] && [ ! -e "$HR_TOOLKIT_PID_FILE" ]
. "$RUN/deploy/process-identity.sh"
JAR=$HR_TOOLKIT_JAR
PID_FILE=$HR_TOOLKIT_PID_FILE
COLLISION="$RUN/collision"
cleanup_collision() {
  if [ -f "$COLLISION/hr-toolkit.pid" ]; then
    (
      PID_FILE="$COLLISION/hr-toolkit.pid"
      JAR="$COLLISION/hr-toolkit-console.jar"
      if toolkit_read_pid && toolkit_verify_process "$TOOLKIT_PID"; then
        HR_TOOLKIT_JAR="$JAR" HR_TOOLKIT_PID_FILE="$PID_FILE" \
          sh "$COLLISION/deploy/stop.sh"
      fi
    ) >"$RUN/collision-cleanup.log" 2>&1 || true
  fi
}
cleanup() {
  RESULT=$?
  trap - EXIT
  cleanup_collision
  # A failed test may leave its own unique JAR running. Never signal by scan.
  if [ -f "$PID_FILE" ] && toolkit_read_pid && toolkit_verify_process "$TOOLKIT_PID"; then
    sh "$RUN/deploy/stop.sh" >"$RUN/cleanup-stop.log" 2>&1 || true
  fi
  if snapshot >"$RUN/protected.after" && cmp "$RUN/protected.before" "$RUN/protected.after"; then
    echo 'PROTECTED: DM 1157, Tomcat 1518 identity unchanged'
  else
    echo 'FAIL: protected process snapshot changed or unavailable'
    RESULT=1
  fi
  echo "TEST_EXIT=$RESULT"
  exit "$RESULT"
}
trap cleanup EXIT
trap 'exit 2' HUP INT TERM
set +e
sh -x "$RUN/deploy/start.sh" >"$RUN/start-first.log" 2>&1
FIRST_RC=$?
set -e
echo "FIRST_START_EXIT=$FIRST_RC"
[ "$FIRST_RC" -eq 0 ] || { echo 'FAIL: first start; inspect start-first.log and logs/bootstrap.log'; exit 1; }
toolkit_read_pid
OWN_PID=$TOOLKIT_PID
toolkit_verify_process "$OWN_PID"
toolkit_start_time "$OWN_PID" >"$RUN/own-start-time.before"
cp "$PID_FILE" "$RUN/pid.before"
sha256sum "/proc/$OWN_PID/cmdline" >"$RUN/own-cmdline.before"
tr '\000' '\n' <"/proc/$OWN_PID/cmdline" >"$RUN/own-argv.txt"
ps -o pid,ppid,user,args -p "$OWN_PID" >"$RUN/own-process.txt"
matching_pids() {
  ps -eo pid=,args= | awk -v jar="$HR_TOOLKIT_JAR" '{
    for (i = 2; i < NF; i++) if ($i == "-jar" && $(i + 1) == jar) { print $1; break }
  }'
}
[ "$(matching_pids)" = "$OWN_PID" ]
ss -ltnp 'sport = :18188' >"$RUN/listener.before.txt"
[ "$(ss -ltnH 'sport = :18188' | wc -l)" -eq 1 ]
awk '
  NR == 2 && ($4 == "127.0.0.1:18188" || $4 == "[::ffff:127.0.0.1]:18188") { matched = 1; print }
  END { exit !(NR == 2 && matched) }
' "$RUN/listener.before.txt"
curl -fsS --max-time 5 http://127.0.0.1:18188/hr-toolkit/api/health >"$RUN/health.json"
curl -fsS --max-time 5 http://127.0.0.1:18188/hr-toolkit/api/bootstrap >"$RUN/bootstrap.json"
python3 -c 'import json,sys; h=json.load(open(sys.argv[1])); b=json.load(open(sys.argv[2])); assert h["status"]=="UP"; assert b["initializationState"]=="UNINITIALIZED"; assert b["authenticated"] is False' "$RUN/health.json" "$RUN/bootstrap.json"
echo "PASS: own real Java PID=$OWN_PID; loopback 18188; health UP; fresh UNINITIALIZED"
set +e
sh -x "$RUN/deploy/start.sh" >"$RUN/start-second.log" 2>&1
SECOND_RC=$?
set -e
echo "SECOND_START_EXIT=$SECOND_RC"
[ "$SECOND_RC" -eq 0 ]
cmp "$PID_FILE" "$RUN/pid.before"
toolkit_start_time "$OWN_PID" >"$RUN/own-start-time.after-second"
cmp "$RUN/own-start-time.before" "$RUN/own-start-time.after-second"
sha256sum "/proc/$OWN_PID/cmdline" >"$RUN/own-cmdline.after-second"
cmp "$RUN/own-cmdline.before" "$RUN/own-cmdline.after-second"
[ "$(matching_pids)" = "$OWN_PID" ]
echo 'PASS: second start retained identical PID/start time/cmdline; exactly one matching Java'
mkdir "$RUN/no-curl-bin"
for tool in dirname awk readlink mkdir nohup sleep rm; do
  ln -s "$(command -v "$tool")" "$RUN/no-curl-bin/$tool"
done
if PATH="$RUN/no-curl-bin" /bin/sh -c 'command -v curl'; then echo 'FAIL: restricted PATH contains curl'; exit 1; fi
set +e
PATH="$RUN/no-curl-bin" /bin/sh -x "$RUN/deploy/start.sh" >"$RUN/start-no-curl-existing.log" 2>&1
NO_CURL_RC=$?
set -e
echo "NO_CURL_EXISTING_START_EXIT=$NO_CURL_RC"
[ "$NO_CURL_RC" -eq 0 ]
grep '^进程已运行，未安装curl，未验证HTTP' "$RUN/start-no-curl-existing.log"
cmp "$PID_FILE" "$RUN/pid.before"
toolkit_start_time "$OWN_PID" >"$RUN/own-start-time.after-no-curl"
cmp "$RUN/own-start-time.before" "$RUN/own-start-time.after-no-curl"
sha256sum "/proc/$OWN_PID/cmdline" >"$RUN/own-cmdline.after-no-curl"
cmp "$RUN/own-cmdline.before" "$RUN/own-cmdline.after-no-curl"
[ "$(matching_pids)" = "$OWN_PID" ]
echo 'PASS: no-curl idempotent start retained the same real Java; HTTP explicitly unverified'
mkdir "$COLLISION" "$COLLISION/deploy" "$COLLISION/config" "$COLLISION/home" "$COLLISION/tmp"
cp "$RUN/hr-toolkit-console.jar" "$COLLISION/hr-toolkit-console.jar"
for script in start.sh stop.sh process-identity.sh; do cp "$RUN/deploy/$script" "$COLLISION/deploy/$script"; done
set +e
HR_TOOLKIT_JAR="$COLLISION/hr-toolkit-console.jar" HR_TOOLKIT_CONFIG="$COLLISION/config/hr-toolkit.yml" \
  HR_TOOLKIT_WORK_DIR="$COLLISION/work" HR_TOOLKIT_LOG_DIR="$COLLISION/logs" \
  HR_TOOLKIT_PID_FILE="$COLLISION/hr-toolkit.pid" HOME="$COLLISION/home" TMPDIR="$COLLISION/tmp" \
  JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$COLLISION/tmp -Duser.home=$COLLISION/home" \
  sh -x "$COLLISION/deploy/start.sh" >"$RUN/collision-start.log" 2>&1
COLLISION_RC=$?
set -e
echo "COLLISION_START_EXIT=$COLLISION_RC"
cleanup_collision
[ "$COLLISION_RC" -ne 0 ]
grep -a 'BindException\|Address already in use' "$COLLISION/logs/bootstrap.log" >"$RUN/collision-bind-failure.txt"
if grep '^工作台已启动' "$RUN/collision-start.log"; then echo 'FAIL: colliding instance claimed startup success'; exit 1; fi
cmp "$PID_FILE" "$RUN/pid.before"
toolkit_start_time "$OWN_PID" >"$RUN/own-start-time.after-collision"
cmp "$RUN/own-start-time.before" "$RUN/own-start-time.after-collision"
sha256sum "/proc/$OWN_PID/cmdline" >"$RUN/own-cmdline.after-collision"
cmp "$RUN/own-cmdline.before" "$RUN/own-cmdline.after-collision"
[ "$(matching_pids)" = "$OWN_PID" ]
[ -z "$(ps -eo pid=,args= | awk -v jar="$COLLISION/hr-toolkit-console.jar" '{ for (i = 2; i < NF; i++) if ($i == "-jar" && $(i + 1) == jar) { print $1; break } }')" ]
curl -fsS --max-time 5 http://127.0.0.1:18188/hr-toolkit/api/health >"$RUN/health.after-collision.json"
echo 'PASS: unique second JAR on 18188 failed with bind conflict; first PID/starttoken/cmdline unchanged and healthy'
set +e
sh -x "$RUN/deploy/stop.sh" >"$RUN/stop.log" 2>&1
STOP_RC=$?
set -e
echo "STOP_EXIT=$STOP_RC"
[ "$STOP_RC" -eq 0 ] || { echo 'FAIL: stop; inspect stop.log'; exit 1; }
[ ! -e "$PID_FILE" ]
[ -z "$(matching_pids)" ]
[ -z "$(ss -ltnH 'sport = :18188')" ]
if [ -r "/proc/$OWN_PID/stat" ]; then
  awk '{print $1, $2, $3, $22}' "/proc/$OWN_PID/stat" >"$RUN/own-final-stat.txt"
  [ "$(awk '{print $3}' "/proc/$OWN_PID/stat")" = Z ]
fi
echo "PASS: stop terminated only own Java PID=$OWN_PID; pidfile removed; port 18188 released"
