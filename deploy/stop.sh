#!/bin/sh
set -eu

BASE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
PID_FILE=${HR_TOOLKIT_PID_FILE:-$BASE_DIR/hr-toolkit.pid}
JAR=${HR_TOOLKIT_JAR:-$BASE_DIR/hr-toolkit-console.jar}
. "$BASE_DIR/deploy/process-identity.sh"

if [ ! -f "$PID_FILE" ]; then
  echo "未找到运行中的工作台"
  exit 0
fi
toolkit_identity_init
toolkit_read_pid
PID=$TOOLKIT_PID
START_TIME=$(toolkit_start_time "$PID") || { toolkit_refuse "PID $PID stat unavailable"; exit 1; }
[ -n "$START_TIME" ] || { toolkit_refuse "PID $PID start time unavailable"; exit 1; }
toolkit_verify_process "$PID"
toolkit_pid_file_unchanged "$PID"
[ "$(toolkit_start_time "$PID")" = "$START_TIME" ] || {
  toolkit_refuse "PID $PID was reused"; exit 1;
}

kill -TERM "$PID"
COUNT=0
while [ -d "/proc/$PID" ]; do
  if ! CURRENT_START_TIME=$(toolkit_start_time "$PID" 2>/dev/null); then
    [ -d "/proc/$PID" ] || break
    toolkit_refuse "PID $PID start time unreadable while waiting"; exit 1
  fi
  [ -d "/proc/$PID" ] || break
  [ "$CURRENT_START_TIME" = "$START_TIME" ] || {
    toolkit_refuse "PID $PID was reused while waiting"; exit 1;
  }
  # A zombie has exited but may still await reaping by its parent.
  if ! STATE=$(awk '{ sub(/^.*\) /, ""); print $1 }' "/proc/$PID/stat" 2>/dev/null); then
    [ -d "/proc/$PID" ] || break
    toolkit_refuse "PID $PID state unreadable while waiting"; exit 1
  fi
  [ -d "/proc/$PID" ] || break
  [ "$STATE" != Z ] || break
  if [ "$COUNT" -ge 30 ]; then
    echo "工作台在 30 秒内未退出，未执行强制终止" >&2
    exit 1
  fi
  COUNT=$((COUNT + 1))
  sleep 1
done
toolkit_pid_file_unchanged "$PID"
rm -f "$PID_FILE"
echo "工作台已停止"
