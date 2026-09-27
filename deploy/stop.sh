#!/bin/sh
set -eu

BASE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
PID_FILE=${HR_TOOLKIT_PID_FILE:-$BASE_DIR/hr-toolkit.pid}

if [ ! -f "$PID_FILE" ]; then
  echo "未找到运行中的工作台"
  exit 0
fi
PID=$(cat "$PID_FILE" 2>/dev/null || true)
if [ -z "$PID" ] || ! kill -0 "$PID" 2>/dev/null; then
  rm -f "$PID_FILE"
  echo "工作台未运行"
  exit 0
fi

kill "$PID"
COUNT=0
while kill -0 "$PID" 2>/dev/null && [ "$COUNT" -lt 30 ]; do
  COUNT=$((COUNT + 1))
  sleep 1
done
if kill -0 "$PID" 2>/dev/null; then
  echo "工作台在 30 秒内未退出，未执行强制终止" >&2
  exit 1
fi
rm -f "$PID_FILE"
echo "工作台已停止"
