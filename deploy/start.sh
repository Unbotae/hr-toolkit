#!/bin/sh
set -eu

BASE_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
JAVA_BIN=${JAVA_BIN:-java}
HOST=${HR_TOOLKIT_HOST:-127.0.0.1}
PORT=${HR_TOOLKIT_PORT:-18080}
BASE_PATH=${HR_TOOLKIT_BASE_PATH:-/hr-toolkit}
START_TIMEOUT_SECONDS=${HR_TOOLKIT_START_TIMEOUT_SECONDS-120}

. "$BASE_DIR/deploy/process-identity.sh"
toolkit_role_paths
if [ "$ROLE" != standalone ]; then
  umask 077
  PORT=$(printf '%s\n' "$PORT" | awk '
    NR == 1 && /^[0-9]+$/ && $0 + 0 > 0 && $0 + 0 <= 65535 { printf "%d", $0; found = 1 }
    END { exit (!found || NR != 1) }
  ') || { toolkit_refuse '端口必须是 1 至 65535 之间的整数'; exit 1; }
  BASE_PATH=$(printf '%s\n' "$BASE_PATH" | awk '{
    gsub(/^[[:space:]]+|[[:space:]]+$/, ""); sub(/\/+$/, ""); if ($0 != "" && substr($0, 1, 1) != "/") $0 = "/" $0;
    print
  }')
fi
if ! toolkit_valid_pid "$START_TIMEOUT_SECONDS" || [ "$START_TIMEOUT_SECONDS" -gt 3600 ]; then
  toolkit_refuse 'HR_TOOLKIT_START_TIMEOUT_SECONDS must be a positive integer from 1 to 3600'
  exit 1
fi
HAS_CURL=false
CENTER_SCHEME=http
if [ "$ROLE" = center ] && [ "${HR_TOOLKIT_BROWSER_HTTPS:-0}" = 1 ]; then CENTER_SCHEME=https; fi
case "$HOST" in
  \[*\]) HOST_ADDRESS=$HOST ;;
  *:*) HOST_ADDRESS="[$HOST]" ;;
  *) HOST_ADDRESS=$HOST ;;
esac
DISPLAY_HOST=${HR_TOOLKIT_PUBLIC_HOST:-$HOST_ADDRESS}
case "$DISPLAY_HOST" in
  0.0.0.0|'[::]') DISPLAY_HOST=$(hostname -I 2>/dev/null | awk '{print $1}'); DISPLAY_HOST=${DISPLAY_HOST:-localhost} ;;
esac
HTTPS_KEYSTORE=${HR_TOOLKIT_HTTPS_KEYSTORE:-}
HTTPS_PASSWORD_FILE=${HR_TOOLKIT_HTTPS_PASSWORD_FILE:-}
if [ "$ROLE" = center ] && [ -n "$HTTPS_KEYSTORE$HTTPS_PASSWORD_FILE" ]; then
  if [ -z "$HTTPS_KEYSTORE" ] || [ -z "$HTTPS_PASSWORD_FILE" ]; then
    toolkit_refuse '主控 HTTPS 需要同时填写证书库和密码文件路径'; exit 1
  fi
  CENTER_SCHEME=https
fi
if [ "$ROLE" != node ] && [ "$CENTER_SCHEME" = http ] && command -v curl >/dev/null 2>&1; then HAS_CURL=true; fi
HEALTH_ADDRESS=127.0.0.1
if [ "$ROLE" = center ]; then
  case "$HOST_ADDRESS" in
    0.0.0.0) ;;
    '[::]') HEALTH_ADDRESS='[::1]' ;;
    *) HEALTH_ADDRESS=$HOST_ADDRESS ;;
  esac
fi
show_center_setup_code() {
  if [ "$ROLE" = center ]; then
    awk '/^主控首次设置码 |^主控 HTTPS 证书 SHA-256 / { print }' "$LOG_DIR/bootstrap.log"
  fi
}
mkdir -p "$WORK_DIR" "$LOG_DIR"
toolkit_identity_init
case "$ROLE" in
  center) CONFIG=${HR_TOOLKIT_CONFIG:-$BASE_DIR/center.vault} ;;
  node) CONFIG=${HR_TOOLKIT_CONFIG:-$WORK_DIR/node.vault}; BASE_PATH='' ;;
  *) CONFIG=${HR_TOOLKIT_CONFIG:-$BASE_DIR/hr-toolkit.yml} ;;
esac
if [ ! -r "$JAR" ]; then
  echo "JAR 不可读取: $JAR" >&2
  exit 1
fi
if [ "$ROLE" != standalone ] && [ -f "$PID_FILE" ]; then
  toolkit_read_pid
  if [ ! -d "/proc/$TOOLKIT_PID" ]; then
    toolkit_pid_file_unchanged "$TOOLKIT_PID"
    rm -f "$PID_FILE" "$PID_FILE.launch"
  fi
fi
if [ -f "$PID_FILE" ]; then
  toolkit_read_pid
  toolkit_verify_process "$TOOLKIT_PID"
  OLD_START_TIME=$(toolkit_start_time "$TOOLKIT_PID")
  if [ "$ROLE" != standalone ] && ! toolkit_launch_log_for_pid "$TOOLKIT_PID" "$OLD_START_TIME"; then
    toolkit_refuse '既有进程未确认启动或启动配置不同，请先检查启动日志'; exit 1
  fi
  if [ -n "$HTTPS_KEYSTORE" ] && ! HR_TOOLKIT_EXPECTED_KEYSTORE="--https-keystore=$HTTPS_KEYSTORE" \
      HR_TOOLKIT_EXPECTED_PASSWORD_FILE="--https-password-file=$HTTPS_PASSWORD_FILE" awk '
        BEGIN { RS = "\0" }
        $0 == ENVIRON["HR_TOOLKIT_EXPECTED_KEYSTORE"] { keystore = 1 }
        $0 == ENVIRON["HR_TOOLKIT_EXPECTED_PASSWORD_FILE"] { passwordFile = 1 }
        END { exit !(keystore && passwordFile) }
      ' "/proc/$TOOLKIT_PID/cmdline"; then
    toolkit_refuse '主控正在使用其他 HTTPS 证书路径，请先停止再启动'; exit 1
  fi
  if [ "$HAS_CURL" = true ]; then
    curl -fsS --noproxy '*' --max-time "$START_TIMEOUT_SECONDS" "http://$HEALTH_ADDRESS:$PORT$BASE_PATH/api/health" >/dev/null 2>&1 || {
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
  elif [ "$CENTER_SCHEME" = https ]; then
    echo "主控 HTTPS 已运行，PID=$TOOLKIT_PID"
  else
    echo "进程已运行，未安装curl，未验证HTTP（PID=$TOOLKIT_PID）"
  fi
  show_center_setup_code
  exit 0
fi

if [ "$ROLE" != standalone ] && [ -L "$LOG_DIR/bootstrap.log" ]; then
  toolkit_refuse '启动日志不能是符号链接'; exit 1
fi
if [ "$ROLE" != standalone ]; then rm -f "$PID_FILE.launch"; fi
: > "$LOG_DIR/bootstrap.log"
if [ "$ROLE" != standalone ]; then chmod 600 "$LOG_DIR/bootstrap.log"; fi
set -- --role="$ROLE" --host="$HOST" --port="$PORT" --base-path="$BASE_PATH" --config="$CONFIG" --work-dir="$WORK_DIR"
if [ -n "$HTTPS_KEYSTORE" ]; then
  set -- "$@" --https-keystore="$HTTPS_KEYSTORE" --https-password-file="$HTTPS_PASSWORD_FILE"
fi
nohup "$JAVA_BIN" -Dfile.encoding=UTF-8 -DHR_TOOLKIT_LOG_DIR="$LOG_DIR" \
  -Xms128m -Xmx512m -jar "$JAR" "$@" </dev/null >> "$LOG_DIR/bootstrap.log" 2>&1 &
PID=$!
toolkit_valid_pid "$PID" || { toolkit_refuse 'launcher returned an invalid PID'; exit 1; }
if [ "$ROLE" = standalone ]; then
  echo "$PID" > "$PID_FILE"
else
  printf '%s\n' "$PID" > "$PID_FILE.$PID"
  mv -f -- "$PID_FILE.$PID" "$PID_FILE"
fi
START_TIME=$(toolkit_start_time "$PID")
if [ "$ROLE" != standalone ]; then toolkit_record_launch; fi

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
  if ! toolkit_start_message_found; then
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
    if [ "${ROLE:-standalone}" = node ]; then
      echo "节点已启动，监听 $HOST:$PORT（PID=$PID）"
      awk '/^首次登记码/ { print; exit }' "$LOG_DIR/bootstrap.log"
    elif [ "${ROLE:-standalone}" = center ]; then
      echo "主控已启动: $CENTER_SCHEME://$DISPLAY_HOST:$PORT$BASE_PATH/"
    else
      echo "进程已启动，未安装curl，未验证HTTP（PID=$PID）"
    fi
    show_center_setup_code
    exit 0
  fi
  REMAINING=$((DEADLINE - $(awk '{print int($1)}' /proc/uptime)))
  [ "$REMAINING" -gt 0 ] || break
  if curl -fsS --noproxy '*' --max-time "$REMAINING" "http://$HEALTH_ADDRESS:$PORT$BASE_PATH/api/health" >/dev/null 2>&1; then
    [ "$(toolkit_start_time "$PID")" = "$START_TIME" ] || {
      toolkit_refuse "PID $PID identity changed during health verification"; exit 1;
    }
    toolkit_verify_process "$PID"
    toolkit_pid_file_unchanged "$PID"
    [ "$(awk '{print int($1)}' /proc/uptime)" -lt "$DEADLINE" ] || break
    if [ "$ROLE" = center ]; then
      echo "主控已启动: $CENTER_SCHEME://$DISPLAY_HOST:$PORT$BASE_PATH/"
    else
      echo "工作台已启动: http://$HOST_ADDRESS:$PORT$BASE_PATH/"
    fi
    show_center_setup_code
    exit 0
  fi
  sleep 1
done

echo "启动验证或健康检查超时（${START_TIMEOUT_SECONDS}秒），请查看 $LOG_DIR/bootstrap.log ${IDENTITY_ERROR:-}" >&2
exit 1
