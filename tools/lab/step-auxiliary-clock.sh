#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/automatic-running.json
test ! -f /home/appuser/hr-toolkit-aux/work/database-backup/active-operation.json
case "$1" in advance) signal=STOP ;; restore) signal=CONT ;; *) exit 2 ;; esac
for pid in $(pgrep -x systemd-timesyn || true); do
    executable=$(readlink "/proc/$pid/exe")
    case "$executable" in /lib/systemd/systemd-timesyncd|/usr/lib/systemd/systemd-timesyncd) ;; *) exit 2 ;; esac
    kill -"$signal" "$pid"
done
if ! date -u -s "$2"; then
    for pid in $(pgrep -x systemd-timesyn || true); do kill -CONT "$pid"; done
    exit 1
fi
echo ISOLATED_AUXILIARY_CLOCK_STEPPED
