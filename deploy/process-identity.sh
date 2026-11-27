#!/bin/sh

toolkit_refuse() {
  echo "Refusing process operation: $*" >&2
  return 1
}

toolkit_valid_pid() {
  case "$1" in ''|0*|*[!0-9]*) return 1 ;; esac
  # Stay within signed pid_t; never let kill interpret an overflow as a group.
  [ "${#1}" -le 10 ] && [ "$1" -le 2147483647 ]
}

toolkit_read_pid() {
  # Validate the raw record before shell substitution can discard NUL/newlines.
  TOOLKIT_PID=$(LC_ALL=C awk '
    BEGIN { valid = 1 }
    NR != 1 || $0 !~ /^[1-9][0-9]*$/ { valid = 0; exit }
    { pid = $0 }
    END { if (valid && NR == 1) print pid; else exit 1 }
  ' "$PID_FILE") || { toolkit_refuse "invalid PID file: $PID_FILE"; return 1; }
  toolkit_valid_pid "$TOOLKIT_PID" || { toolkit_refuse "invalid positive PID in $PID_FILE"; return 1; }
}

toolkit_cmdline_matches() {
  HR_TOOLKIT_EXPECTED_JAR=$2 HR_TOOLKIT_EXPECTED_ROLE=${3:-standalone} HR_TOOLKIT_EXPECTED_WORK=${4:-} awk '
    BEGIN { RS = "\0"; role = "standalone" }
    NR == 1 { if ($0 !~ /(^|\/)java$/) exit; next }
    app {
      if (index($0, "--role=") == 1) role = substr($0, 8)
      if (index($0, "--work-dir=") == 1) work = substr($0, 12)
      next
    }
    jar { app = $0 == ENVIRON["HR_TOOLKIT_EXPECTED_JAR"]; if (!app) exit; next }
    $0 == "-jar" { jar = 1; next }
    $0 == "-cp" || $0 == "-classpath" || $0 == "--class-path" {
      if (getline <= 0) exit
      next
    }
    $0 !~ /^-/ || $0 ~ /^(--module(=|$)|-m$|--source(=|$))/ { exit }
    END { exit !(app && role == ENVIRON["HR_TOOLKIT_EXPECTED_ROLE"] &&
      (ENVIRON["HR_TOOLKIT_EXPECTED_WORK"] == "" || work == ENVIRON["HR_TOOLKIT_EXPECTED_WORK"])) }
  ' "$1"
}

toolkit_role_paths() {
  ROLE=${HR_TOOLKIT_ROLE:-standalone}
  JAR=${HR_TOOLKIT_JAR:-$BASE_DIR/hr-toolkit-console.jar}
  case "$ROLE" in
    standalone)
      WORK_DIR=${HR_TOOLKIT_WORK_DIR:-$BASE_DIR/work}
      LOG_DIR=${HR_TOOLKIT_LOG_DIR:-$BASE_DIR/logs}
      PID_FILE=${HR_TOOLKIT_PID_FILE:-$BASE_DIR/hr-toolkit.pid}
      ;;
    center|node)
      WORK_DIR=${HR_TOOLKIT_WORK_DIR:-$BASE_DIR/$ROLE-work}
      LOG_DIR=${HR_TOOLKIT_LOG_DIR:-$BASE_DIR/$ROLE-logs}
      PID_FILE=${HR_TOOLKIT_PID_FILE:-$BASE_DIR/$ROLE.pid}
      ;;
    *) toolkit_refuse "unsupported launcher role: $ROLE"; return 1 ;;
  esac
}

toolkit_launch_role() {
  BASE_DIR=$(CDPATH= cd -- "$1/.." && pwd)
  toolkit_role_paths
  JAR=$(readlink -f -- "$JAR") || { toolkit_refuse 'cannot resolve configured JAR path'; return 1; }
  case "$JAR" in
    *:*) toolkit_refuse 'Linux Java 8 无法加载路径含冒号的 JAR，请将工具箱放在不含冒号的目录'; return 1 ;;
  esac
  umask 077
  exec "${JAVA_BIN:-java}" -Dfile.encoding=UTF-8 -Xms8m -Xmx32m -jar "$JAR" \
    --local-launcher "$1" "$2" "$PID_FILE"
}

toolkit_identity_init() {
  for TOOLKIT_TOOL in awk readlink; do
    command -v "$TOOLKIT_TOOL" >/dev/null 2>&1 || {
      toolkit_refuse "required parser tool unavailable: $TOOLKIT_TOOL"; return 1;
    }
  done
  [ -r /proc/self/cmdline ] && [ -r /proc/self/stat ] || {
    toolkit_refuse 'Linux /proc is unavailable or unreadable'; return 1;
  }
  printf 'java\000-jar\000/probe.jar\000' | toolkit_cmdline_matches - /probe.jar || {
    toolkit_refuse 'awk cannot parse NUL-separated cmdline'; return 1;
  }
  JAR=$(readlink -f -- "$JAR") || { toolkit_refuse 'cannot resolve configured JAR path'; return 1; }
  case "$JAR" in /*) ;; *) toolkit_refuse 'configured JAR path is not absolute'; return 1 ;; esac
  EXPECTED_WORK_DIR=''
  if [ "${ROLE:-standalone}" != standalone ]; then
    EXPECTED_WORK_DIR=$(readlink -f -- "$WORK_DIR") || {
      toolkit_refuse 'cannot resolve configured work directory'; return 1;
    }
    WORK_DIR=$EXPECTED_WORK_DIR
  fi
}

toolkit_verify_process() {
  toolkit_valid_pid "$1" || { toolkit_refuse 'invalid positive PID'; return 1; }
  [ -r "/proc/$1/cmdline" ] || { toolkit_refuse "PID $1 cmdline unavailable"; return 1; }
  toolkit_cmdline_matches "/proc/$1/cmdline" "$JAR" "${ROLE:-standalone}" "${EXPECTED_WORK_DIR:-}" || {
    toolkit_refuse "PID $1 does not match JAR, launcher role or work directory"; return 1;
  }
  TOOLKIT_EXE=$(readlink "/proc/$1/exe") || {
    toolkit_refuse "PID $1 executable unavailable"; return 1;
  }
  case "$TOOLKIT_EXE" in */java) ;; *) toolkit_refuse "PID $1 executable is not java"; return 1 ;; esac
}

toolkit_start_message_found() {
  case "${ROLE:-standalone}" in
    node)
      HR_TOOLKIT_START_PREFIX='HR 实施工具箱节点已启动 ' HR_TOOLKIT_START_PORT=":$PORT" awk '
        BEGIN { prefix = ENVIRON["HR_TOOLKIT_START_PREFIX"]; port = ENVIRON["HR_TOOLKIT_START_PORT"] }
        index($0, prefix) == 1 && substr($0, length($0) - length(port) + 1) == port { found = 1 }
        END { exit !found }
      ' "$LOG_DIR/bootstrap.log"
      return
      ;;
    center)
      HR_TOOLKIT_EXPECTED_START_MESSAGE="HR 实施工具箱主控已启动 $HOST:$PORT$BASE_PATH ($CENTER_SCHEME)" awk '
        $0 == ENVIRON["HR_TOOLKIT_EXPECTED_START_MESSAGE"] { found = 1 }
        END { exit !found }
      ' "$LOG_DIR/bootstrap.log"
      return
      ;;
    *) message="HR Toolkit Console started at http://$HOST:$PORT$BASE_PATH/" ;;
  esac
  HR_TOOLKIT_EXPECTED_START_MESSAGE=$message awk '
    index($0, ENVIRON["HR_TOOLKIT_EXPECTED_START_MESSAGE"]) { found = 1 }
    END { exit !found }
  ' "$LOG_DIR/bootstrap.log"
}

toolkit_launch_log_for_pid() {
  [ -f "$PID_FILE.launch" ] &&
    IFS= read -r LAUNCH_RECORD < "$PID_FILE.launch" &&
    [ "$LAUNCH_RECORD" = "$1 $2" ] &&
    toolkit_start_message_found
}

toolkit_record_launch() {
  printf '%s %s\n' "$PID" "$START_TIME" > "$PID_FILE.launch.$PID"
  mv -f -- "$PID_FILE.launch.$PID" "$PID_FILE.launch"
}

toolkit_start_time() {
  # Remove pid and parenthesized comm before indexing kernel stat fields.
  awk '{ sub(/^.*\) /, ""); if ($20 ~ /^[0-9]+$/) print $20; else exit 1 }' "/proc/$1/stat"
}

toolkit_pid_file_unchanged() {
  [ "$(toolkit_read_pid && printf '%s' "$TOOLKIT_PID")" = "$1" ] || {
    toolkit_refuse "PID file changed: $PID_FILE"; return 1;
  }
}
