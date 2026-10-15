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
  HR_TOOLKIT_EXPECTED_JAR=$2 awk '
    BEGIN { RS = "\0"; result = 1 }
    NR == 1 { if ($0 !~ /(^|\/)java$/) exit; next }
    jar { if ($0 == ENVIRON["HR_TOOLKIT_EXPECTED_JAR"]) result = 0; exit }
    $0 == "-jar" { jar = 1; next }
    $0 == "-cp" || $0 == "-classpath" || $0 == "--class-path" {
      if (getline <= 0) exit
      next
    }
    $0 !~ /^-/ || $0 ~ /^(--module(=|$)|-m$|--source(=|$))/ { exit }
    END { exit result }
  ' "$1"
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
}

toolkit_verify_process() {
  toolkit_valid_pid "$1" || { toolkit_refuse 'invalid positive PID'; return 1; }
  [ -r "/proc/$1/cmdline" ] || { toolkit_refuse "PID $1 cmdline unavailable"; return 1; }
  toolkit_cmdline_matches "/proc/$1/cmdline" "$JAR" || {
    toolkit_refuse "PID $1 is not java -jar $JAR"; return 1;
  }
  TOOLKIT_EXE=$(readlink "/proc/$1/exe") || {
    toolkit_refuse "PID $1 executable unavailable"; return 1;
  }
  case "$TOOLKIT_EXE" in */java) ;; *) toolkit_refuse "PID $1 executable is not java"; return 1 ;; esac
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
