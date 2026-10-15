#!/bin/sh
set -eu

ROOT=/opt/lab/deploy-script-fixture
MODE=${1:?use red or green}
case "$MODE" in red|green) ;; *) exit 2 ;; esac
[ "$(id -un)" = appuser ] || { echo 'Run as appuser' >&2; exit 2; }
cd "$ROOT"
RUN="$ROOT/$MODE-$(date +%Y%m%dT%H%M%S)-$$"
mkdir "$RUN"
exec >"$RUN/result.log" 2>&1
echo "RUN=$RUN"
snapshot() {
  for protected in 1518 1157; do
    test -r "/proc/$protected/stat"
    awk '{print $1, $2, $22}' "/proc/$protected/stat"
    sha256sum "/proc/$protected/cmdline"
  done
}
snapshot >"$RUN/protected.before"
sleep 180 &
CHILD=$!
case "$CHILD" in ''|0*|*[!0-9]*) exit 2 ;; esac
[ "$CHILD" -gt 1 ]
CHILD_START=$(awk '{print $22}' "/proc/$CHILD/stat")
CHILD_EXE=$(readlink "/proc/$CHILD/exe")
[ "$CHILD_EXE" = /usr/bin/sleep ] || [ "$CHILD_EXE" = /bin/sleep ]
echo "OWN_SLEEP=$CHILD START=$CHILD_START EXE=$CHILD_EXE"
cleanup() {
  # Only the direct child created above, with the same kernel start time.
  if [ -r "/proc/$CHILD/stat" ] &&
      [ "$(awk '{print $22}' "/proc/$CHILD/stat")" = "$CHILD_START" ] &&
      [ "$(readlink "/proc/$CHILD/exe")" = "$CHILD_EXE" ]; then
    kill -TERM "$CHILD"
  fi
  wait "$CHILD" 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 2' HUP INT TERM
PID_FILE="$RUN/subject.pid"
printf '%s\n' "$CHILD" >"$PID_FILE"
cp "$PID_FILE" "$RUN/subject.original"
if [ "$MODE" = red ]; then
  # The old script is ONLY ever given our disposable positive sleep PID.
  set +e
  HR_TOOLKIT_PID_FILE="$PID_FILE" sh "$ROOT/old/deploy/stop.sh" >"$RUN/stop.log" 2>&1
  RC=$?
  set -e
  if kill -0 "$CHILD" 2>/dev/null; then
    echo 'Unexpected: old stop did not reproduce the foreign-process kill'
    exit 2
  fi
  echo "RED: FAIL foreign-process protection: old stop terminated own sleep; rc=$RC"
else
  : >"$RUN/expected.jar"
  for script in stop start; do
    set +e
    HR_TOOLKIT_JAR="$RUN/expected.jar" HR_TOOLKIT_PID_FILE="$PID_FILE" \
      HR_TOOLKIT_WORK_DIR="$RUN/work" HR_TOOLKIT_LOG_DIR="$RUN/logs" \
      JAVA_BIN=/bin/false sh "$ROOT/new/deploy/$script.sh" >"$RUN/$script.log" 2>&1
    RC=$?
    set -e
    [ "$RC" -ne 0 ]
    kill -0 "$CHILD"
    cmp "$PID_FILE" "$RUN/subject.original"
    echo "GREEN: $script refused foreign PID, sleep alive, pidfile unchanged; rc=$RC"
  done
  # No invalid PID is ever passed to the old scripts.
  for invalid in '' 0 -1 01 1x '12 34' 2147483648 999999999999999999999; do
    printf '%s\n' "$invalid" >"$PID_FILE"
    cp "$PID_FILE" "$RUN/invalid.original"
    for script in stop start; do
      if HR_TOOLKIT_JAR="$RUN/expected.jar" HR_TOOLKIT_PID_FILE="$PID_FILE" \
          HR_TOOLKIT_WORK_DIR="$RUN/work" HR_TOOLKIT_LOG_DIR="$RUN/logs" \
          JAVA_BIN=/bin/false sh "$ROOT/new/deploy/$script.sh" >>"$RUN/invalid.log" 2>&1; then
        echo "FAIL: $script accepted invalid PID: $invalid"
        exit 1
      fi
      cmp "$PID_FILE" "$RUN/invalid.original"
      kill -0 "$CHILD"
    done
  done
  echo 'GREEN: both scripts refuse empty/zero/negative/noncanonical/nondecimal/overflow PIDs'
  . "$ROOT/new/deploy/process-identity.sh"
  JAR="$RUN/expected.jar"
  toolkit_identity_init
  for malformed in nul multiline trailing-blank; do
    case "$malformed" in
      nul) printf '%s\000\n' "$CHILD" >"$PID_FILE" ;;
      multiline) printf '%s\n12\n' "$CHILD" >"$PID_FILE" ;;
      trailing-blank) printf '%s\n\n' "$CHILD" >"$PID_FILE" ;;
    esac
    if toolkit_read_pid; then
      echo "FAIL: malformed raw PID file accepted: $malformed"
      exit 1
    fi
  done
  echo 'GREEN: raw PID parsing rejects NUL, multiple records and trailing blank records'
  printf '%s\n' "$CHILD" >"$PID_FILE"
  mkdir "$RUN/no-awk"
  ln -s /usr/bin/dirname "$RUN/no-awk/dirname"
  if PATH="$RUN/no-awk" HR_TOOLKIT_JAR="$JAR" HR_TOOLKIT_PID_FILE="$PID_FILE" \
      /bin/sh "$ROOT/new/deploy/stop.sh" >"$RUN/missing-parser.log" 2>&1; then
    echo 'FAIL: missing parser was accepted'
    exit 1
  fi
  grep 'required parser tool unavailable' "$RUN/missing-parser.log"
  cmp "$PID_FILE" "$RUN/subject.original"
  kill -0 "$CHILD"
  echo 'GREEN: missing parser refuses without removing pidfile or stopping sleep'
  EXPECTED="$RUN/a jar[1].jar"
  assert_cmdline() {
    WANT=$1
    shift
    printf '%s\000' "$@" >"$RUN/cmdline.fixture"
    if toolkit_cmdline_matches "$RUN/cmdline.fixture" "$EXPECTED"; then GOT=match; else GOT=reject; fi
    [ "$GOT" = "$WANT" ] || { echo "FAIL: argv parser expected $WANT, got $GOT: $*"; exit 1; }
  }
  assert_cmdline match /opt/java/bin/java -Dfile.encoding=UTF-8 -Xmx512m -jar "$EXPECTED" --port=12345
  assert_cmdline match java -cp /tmp/ignored -jar "$EXPECTED"
  assert_cmdline reject /bin/sleep -jar "$EXPECTED"
  assert_cmdline reject /opt/bin/notjava -jar "$EXPECTED"
  assert_cmdline reject java -jar "$EXPECTED.other"
  assert_cmdline reject java -jar other.jar -jar "$EXPECTED"
  assert_cmdline reject java Main -jar "$EXPECTED"
  assert_cmdline reject java --module=Main -jar "$EXPECTED"
  assert_cmdline reject java -Dnote="$EXPECTED"
  assert_cmdline reject java -jar
  echo 'GREEN: 10 argv parser cases (synthetic NUL fixtures, NOT real JAR lifecycle acceptance)'
fi
snapshot >"$RUN/protected.after"
cmp "$RUN/protected.before" "$RUN/protected.after"
echo 'PROTECTED: Tomcat 1518 and DM 1157 start times and cmdline SHA256 unchanged'
cat "$RUN/protected.after"
[ "$MODE" != red ] || exit 1
