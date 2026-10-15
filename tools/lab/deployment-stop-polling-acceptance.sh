#!/bin/sh
set -eu
ROOT=/opt/lab/deploy-script-fixture
SOURCE_DIR=${1:?deployment script directory required}
LABEL=${2:?red or green label required}
case "$SOURCE_DIR" in "$ROOT/"*) ;; *) exit 2 ;; esac
case "$LABEL" in red|green) ;; *) exit 2 ;; esac
[ "$(id -un)" = appuser ]
RUN=$(mktemp -d "$ROOT/stop-poll-$LABEL-XXXXXX")
echo "EVIDENCE=$RUN"
exec >"$RUN/result.log" 2>&1
mkdir "$RUN/deploy"
cp "$SOURCE_DIR/stop.sh" "$SOURCE_DIR/process-identity.sh" "$RUN/deploy/"
# Execute the actual polling fragment, not a rewritten approximation of it.
awk '/^COUNT=0$/ { copy = 1 } copy { print }' "$RUN/deploy/stop.sh" >"$RUN/polling-fragment.sh"
test -s "$RUN/polling-fragment.sh"
for protected in 1157 1518; do
  awk '{print $1, $2, $22}' "/proc/$protected/stat"
  sha256sum "/proc/$protected/cmdline"
done >"$RUN/protected.before"
(
  sleep 180 &
  CHILD=$!
  case "$CHILD" in ''|0*|*[!0-9]*) exit 2 ;; esac
  [ "$CHILD" -gt 1 ]
  TOKEN=$(awk '{print $22}' "/proc/$CHILD/stat")
  EXE=$(readlink "/proc/$CHILD/exe")
  case "$EXE" in /usr/bin/sleep|/bin/sleep) ;; *) exit 2 ;; esac
  printf '%s\n' "$CHILD" >"$RUN/child.pid"
  printf '%s\n' "$TOKEN" >"$RUN/child.token"
  : >"$RUN/ready"
  while [ ! -f "$RUN/reap-request" ]; do sleep 0.05; done
  [ "$(awk '{print $22}' "/proc/$CHILD/stat")" = "$TOKEN" ]
  [ "$(readlink "/proc/$CHILD/exe")" = "$EXE" ]
  kill -TERM "$CHILD"
  wait "$CHILD" 2>/dev/null || true
  : >"$RUN/reaped"
) &
WORKER=$!
trap ': >"$RUN/reap-request"; wait "$WORKER" 2>/dev/null || true' EXIT
while [ ! -f "$RUN/ready" ]; do sleep 0.05; done
PID=$(cat "$RUN/child.pid")
START_TIME=$(cat "$RUN/child.token")
PID_FILE="$RUN/subject.pid"
cp "$RUN/child.pid" "$PID_FILE"
. "$RUN/deploy/process-identity.sh"
# Called only after the fragment has observed /proc/$PID as present.
toolkit_start_time() {
  : >"$RUN/reap-request"
  while [ ! -f "$RUN/reaped" ]; do sleep 0.05; done
  command awk '{ sub(/^.*\) /, ""); if ($20 ~ /^[0-9]+$/) print $20; else exit 1 }' "/proc/$1/stat"
}
set +e
(set -eu; . "$RUN/polling-fragment.sh") >"$RUN/poll.log" 2>&1
RC=$?
set -e
wait "$WORKER"
[ ! -d "/proc/$PID" ]
echo "OWN_SLEEP=$PID REAPED_BEFORE_STAT_READ; POLL_EXIT=$RC"
cat "$RUN/poll.log"
for protected in 1157 1518; do
  awk '{print $1, $2, $22}' "/proc/$protected/stat"
  sha256sum "/proc/$protected/cmdline"
done >"$RUN/protected.after"
cmp "$RUN/protected.before" "$RUN/protected.after"
echo 'PROTECTED: DM 1157 and Tomcat 1518 unchanged'
[ "$RC" -eq 0 ] && [ ! -f "$PID_FILE" ] || {
  echo 'FAIL: normal process exit was not handled as stopped with pidfile cleanup'
  exit 1
}
echo 'PASS: normal exit between /proc check and stat read; pidfile removed'
