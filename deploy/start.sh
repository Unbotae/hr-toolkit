#!/bin/sh
set -eu

BASE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAVA_BIN=${JAVA_BIN:-java}
HOST=${HR_TOOLKIT_HOST:-127.0.0.1}
PORT=${HR_TOOLKIT_PORT:-18080}
BASE_PATH=${HR_TOOLKIT_BASE_PATH:-/hr-toolkit}
JAR=${HR_TOOLKIT_JAR:-$BASE_DIR/hr-toolkit-console.jar}
CONFIG=${HR_TOOLKIT_CONFIG:-$BASE_DIR/hr-toolkit.yml}
WORK_DIR=${HR_TOOLKIT_WORK_DIR:-$BASE_DIR/work}
LOG_DIR=${HR_TOOLKIT_LOG_DIR:-$BASE_DIR/logs}
PID_FILE=${HR_TOOLKIT_PID_FILE:-$BASE_DIR/hr-toolkit.pid}
START_TIMEOUT_SECONDS=${HR_TOOLKIT_START_TIMEOUT_SECONDS-120}

. "$BASE_DIR/deploy/process-identity.sh"
toolkit_identity_init
if ! toolkit_valid_pid "$START_TIMEOUT_SECONDS" || [ "$START_TIMEOUT_SECONDS" -gt 3600 ]; then
  toolkit_refuse 'HR_TOOLKIT_START_TIMEOUT_SECONDS must be a positive integer from 1 to 3600'
  exit 1
fi
HAS_CURL=false
if command -v curl >/dev/null 2>&1; then HAS_CURL=true; fi
mkdir -p "$WORK_DIR" "$LOG_DIR"
if [ ! -r "$JAR" ]; then
  echo "JAR 不可读取: $JAR" >&2
  exit 1
fi
if [ -f "$PID_FILE" ]; then
  toolkit_read_pid
  toolkit_verify_process "$TOOLKIT_PID"
  OLD_START_TIME=$(toolkit_start_time "$TOOLKIT_PID")
  if [ "$HAS_CURL" = true ]; then
    curl -fsS --max-time "$START_TIMEOUT_SECONDS" "http://127.0.0.1:$PORT$BASE_PATH/api/health" >/dev/null 2>&1 || {
      toolkit_refuse "existing PID $TOOLKIT_PID failed health verification"; exit 1;
    }
  else
    sleep 2
  fi
  [ "$(toolkit_start_time "$TOOLKIT_PID")" = "$OLD_START_TIME" ] || {
    toolkit_refuse "PID $TOOLKIT_PID identity changed during startup verification"; exit 1;
  }
  toolkit_verify_process "$TOOLKIT_PID"
  toolkit_pid_file_unchanged "$TOOLKIT_PID"
  if [ "$HAS_CURL" = true ]; then
    echo "工作台已运行，PID=$TOOLKIT_PID"
  else
    echo "进程已运行，未安装curl，未验证HTTP（PID=$TOOLKIT_PID）"
  fi
  exit 0
fi

: > "$LOG_DIR/bootstrap.log"
nohup "$JAVA_BIN" -Dfile.encoding=UTF-8 -DHR_TOOLKIT_LOG_DIR="$LOG_DIR" \
  -Xms128m -Xmx512m -jar "$JAR" \
  --host="$HOST" --port="$PORT" --base-path="$BASE_PATH" \
  --config="$CONFIG" --work-dir="$WORK_DIR" \
  >> "$LOG_DIR/bootstrap.log" 2>&1 &
PID=$!
toolkit_valid_pid "$PID" || { toolkit_refuse 'launcher returned an invalid PID'; exit 1; }
echo "$PID" > "$PID_FILE"
START_TIME=$(toolkit_start_time "$PID")

# Kernel uptime keeps the elapsed timeout independent of wall-clock changes.
STARTED_AT=$(awk '{print int($1)}' /proc/uptime)
DEADLINE=$((STARTED_AT + START_TIMEOUT_SECONDS))
while [ "$(awk '{print int($1)}' /proc/uptime)" -lt "$DEADLINE" ]; do
  if [ ! -d "/proc/$PID" ]; then
    toolkit_pid_file_unchanged "$PID"
    rm -f "$PID_FILE"
    echo "工作台启动失败，请查看 $LOG_DIR/bootstrap.log" >&2
    exit 1
  fi
  [ -n "$START_TIME" ] && [ "$(toolkit_start_time "$PID")" = "$START_TIME" ] || {
    toolkit_refuse "PID $PID identity changed during startup"; exit 1;
  }
  if ! IDENTITY_ERROR=$(toolkit_verify_process "$PID" 2>&1); then
    sleep 1
    continue
  fi
  # Another listener's HTTP response cannot establish this instance's startup.
  if ! HR_TOOLKIT_EXPECTED_START_MESSAGE="HR Toolkit Console started at http://$HOST:$PORT$BASE_PATH/" \
      awk 'index($0, ENVIRON["HR_TOOLKIT_EXPECTED_START_MESSAGE"]) { found = 1 } END { exit !found }' \
      "$LOG_DIR/bootstrap.log"; then
    sleep 1
    continue
  fi
  if [ "$HAS_CURL" = false ]; then
    sleep 2
    [ "$(toolkit_start_time "$PID")" = "$START_TIME" ] || {
      toolkit_refuse "PID $PID identity changed during startup verification"; exit 1;
    }
    toolkit_verify_process "$PID"
    toolkit_pid_file_unchanged "$PID"
    [ "$(awk '{print int($1)}' /proc/uptime)" -lt "$DEADLINE" ] || break
    echo "进程已启动，未安装curl，未验证HTTP（PID=$PID）"
    exit 0
  fi
  REMAINING=$((DEADLINE - $(awk '{print int($1)}' /proc/uptime)))
  [ "$REMAINING" -gt 0 ] || break
  if curl -fsS --max-time "$REMAINING" "http://127.0.0.1:$PORT$BASE_PATH/api/health" >/dev/null 2>&1; then
    [ "$(toolkit_start_time "$PID")" = "$START_TIME" ] || {
      toolkit_refuse "PID $PID identity changed during health verification"; exit 1;
    }
    toolkit_verify_process "$PID"
    toolkit_pid_file_unchanged "$PID"
    [ "$(awk '{print int($1)}' /proc/uptime)" -lt "$DEADLINE" ] || break
    echo "工作台已启动: http://$HOST:$PORT$BASE_PATH/"
    exit 0
  fi
  sleep 1
done

echo "启动验证或健康检查超时（${START_TIMEOUT_SECONDS}秒），请查看 $LOG_DIR/bootstrap.log ${IDENTITY_ERROR:-}" >&2
exit 1
