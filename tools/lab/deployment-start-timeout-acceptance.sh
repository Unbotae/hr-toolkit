#!/bin/sh
set -eu
ROOT=/opt/lab/deploy-script-fixture
SOURCE_DIR=${1:?deployment script directory required}
LABEL=${2:?red or green label required}
case "$SOURCE_DIR" in "$ROOT/"*) ;; *) exit 2 ;; esac
case "$LABEL" in red|green) ;; *) exit 2 ;; esac
[ "$(id -un)" = appuser ]
RUN=$(mktemp -d "$ROOT/start-timeout-$LABEL-XXXXXX")
echo "EVIDENCE=$RUN"
exec >"$RUN/result.log" 2>&1
mkdir "$RUN/deploy"
cp "$SOURCE_DIR/start.sh" "$SOURCE_DIR/process-identity.sh" "$RUN/deploy/"
: >"$RUN/expected.jar"
# No launch: an existing foreign positive PID must always be refused.
sleep 180 &
CHILD=$!
case "$CHILD" in ''|0*|*[!0-9]*) exit 2 ;; esac
TOKEN=$(awk '{print $22}' "/proc/$CHILD/stat")
EXE=$(readlink "/proc/$CHILD/exe")
cleanup() {
  if [ -r "/proc/$CHILD/stat" ] &&
      [ "$(awk '{print $22}' "/proc/$CHILD/stat")" = "$TOKEN" ] &&
      [ "$(readlink "/proc/$CHILD/exe")" = "$EXE" ]; then
    kill -TERM "$CHILD"
  fi
  wait "$CHILD" 2>/dev/null || true
}
trap cleanup EXIT
printf '%s\n' "$CHILD" >"$RUN/subject.pid"
export HR_TOOLKIT_JAR="$RUN/expected.jar" HR_TOOLKIT_PID_FILE="$RUN/subject.pid"
export HR_TOOLKIT_WORK_DIR="$RUN/work" HR_TOOLKIT_LOG_DIR="$RUN/logs" JAVA_BIN=/bin/false
FAILED=0
for value in '' 0 -1 01 1x 3601 999999999999999999999; do
  if HR_TOOLKIT_START_TIMEOUT_SECONDS="$value" sh -x "$RUN/deploy/start.sh" >"$RUN/invalid-${value:-empty}.log" 2>&1; then
    echo "FAIL: invalid timeout accepted: $value"; FAILED=1
  elif ! grep -a 'HR_TOOLKIT_START_TIMEOUT_SECONDS' "$RUN/invalid-${value:-empty}.log" >/dev/null; then
    echo "FAIL: invalid timeout was not rejected explicitly: $value"; FAILED=1
  fi
  [ "$(cat "$RUN/subject.pid")" = "$CHILD" ]
  kill -0 "$CHILD"
done
for value in default 1 300 3600; do
  case "$value" in
    default) unset HR_TOOLKIT_START_TIMEOUT_SECONDS; EXPECT=120 ;;
    *) export HR_TOOLKIT_START_TIMEOUT_SECONDS=$value; EXPECT=$value ;;
  esac
  if sh -x "$RUN/deploy/start.sh" >"$RUN/valid-$value.log" 2>&1; then
    echo 'FAIL: foreign PID accepted'; FAILED=1
  fi
  if ! grep -a "+ START_TIMEOUT_SECONDS=$EXPECT$" "$RUN/valid-$value.log" >/dev/null; then
    echo "FAIL: timeout not configured as $EXPECT: $value"; FAILED=1
  fi
  [ "$(cat "$RUN/subject.pid")" = "$CHILD" ]
  kill -0 "$CHILD"
done
[ "$FAILED" -eq 0 ]
echo 'PASS: default 120; valid 1/300/3600; invalid empty/zero/negative/leading-zero/nondecimal/overflow rejected; no launch or foreign signal'
