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

mkdir -p "$WORK_DIR" "$LOG_DIR"
if [ ! -r "$JAR" ]; then
  echo "JAR 不可读取: $JAR" >&2
  exit 1
fi
if [ -f "$PID_FILE" ]; then
  OLD_PID=$(cat "$PID_FILE" 2>/dev/null || true)
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    echo "工作台已运行，PID=$OLD_PID"
    exit 0
  fi
  rm -f "$PID_FILE"
fi

: > "$LOG_DIR/bootstrap.log"
nohup "$JAVA_BIN" -Dfile.encoding=UTF-8 -DHR_TOOLKIT_LOG_DIR="$LOG_DIR" \
  -Xms128m -Xmx512m -jar "$JAR" \
  --host="$HOST" --port="$PORT" --base-path="$BASE_PATH" \
  --config="$CONFIG" --work-dir="$WORK_DIR" \
  >> "$LOG_DIR/bootstrap.log" 2>&1 &
PID=$!
echo "$PID" > "$PID_FILE"

COUNT=0
while [ "$COUNT" -lt 30 ]; do
  if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE"
    echo "工作台启动失败，请查看 $LOG_DIR/bootstrap.log" >&2
    exit 1
  fi
  if command -v curl >/dev/null 2>&1; then
    if curl -fsS "http://127.0.0.1:$PORT$BASE_PATH/api/health" >/dev/null 2>&1; then
      echo "工作台已启动: http://$HOST:$PORT$BASE_PATH/"
      exit 0
    fi
  elif [ "$COUNT" -ge 2 ]; then
    echo "工作台进程已启动，PID=$PID"
    exit 0
  fi
  COUNT=$((COUNT + 1))
  sleep 1
done

echo "进程仍在运行，但健康检查超时，请查看 $LOG_DIR/bootstrap.log" >&2
exit 1
