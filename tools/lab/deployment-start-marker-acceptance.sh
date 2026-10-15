#!/bin/sh
set -eu
ROOT=/opt/lab/deploy-script-fixture
SOURCE_DIR=${1:?deployment script directory required}
LABEL=${2:?red or green required}
case "$SOURCE_DIR" in "$ROOT/"*) ;; *) exit 2 ;; esac
case "$LABEL" in red|green) ;; *) exit 2 ;; esac
[ "$(id -un)" = appuser ]
RUN=$(mktemp -d "$ROOT/start-marker-$LABEL-XXXXXX")
echo "EVIDENCE=$RUN"
exec >"$RUN/result.log" 2>&1
mkdir "$RUN/logs"
awk '/^# Kernel uptime/ { copy = 1 } copy { print }' "$SOURCE_DIR/start.sh" >"$RUN/startup-fragment.sh"
test -s "$RUN/startup-fragment.sh"
. "$SOURCE_DIR/process-identity.sh"
sleep 60 &
PID=$!
OWN_PID=$PID
START_TIME=$(toolkit_start_time "$PID")
OWN_TOKEN=$START_TIME
OWN_EXE=$(readlink "/proc/$PID/exe")
cleanup() {
  if [ -r "/proc/$OWN_PID/stat" ] &&
      [ "$(toolkit_start_time "$OWN_PID")" = "$OWN_TOKEN" ] &&
      [ "$(readlink "/proc/$OWN_PID/exe")" = "$OWN_EXE" ]; then kill -TERM "$OWN_PID"; fi
  wait "$OWN_PID" 2>/dev/null || true
}
trap cleanup EXIT
PID_FILE="$RUN/subject.pid"
printf '%s\n' "$PID" >"$PID_FILE"
LOG_DIR="$RUN/logs"
: >"$LOG_DIR/bootstrap.log"
HOST=127.0.0.1 PORT=18188 BASE_PATH=/hr-toolkit
START_TIMEOUT_SECONDS=10
HAS_CURL=true
# Controlled identity boundary: only this fixture's disposable child is valid.
# This models an identity-approved candidate, NOT genuine Java validation.
toolkit_verify_process() {
  [ "$1" = "$OWN_PID" ] && [ "$(toolkit_start_time "$1")" = "$OWN_TOKEN" ] &&
    [ "$(readlink "/proc/$1/exe")" = "$OWN_EXE" ]
}
# Models a healthy response from a DIFFERENT listener; no network request.
curl() { echo 'BORROWED_HTTP_SUCCESS' >>"$RUN/http-model.log"; return 0; }
set +e
(set -eu; . "$RUN/startup-fragment.sh") >"$RUN/startup.log" 2>&1
RC=$?
set -e
echo "MODELED_START_EXIT=$RC; OWN_BOOTSTRAP_HAS_NO_START_MARKER"
cat "$RUN/startup.log"
if [ "$RC" -eq 0 ]; then
  echo 'FAIL: borrowed HTTP health plus candidate identity was accepted without its own startup marker'
  exit 1
fi
echo 'PASS: missing own startup marker prevents success despite modeled borrowed healthy HTTP'
