#!/bin/sh
# Disposable local acceptance VM only. The database process is never stopped.
set -eu
seconds=${1:?fault duration required}
case "$seconds" in 60|700) ;; *) exit 2 ;; esac
tool=/opt/dmdbms/bin/dexp
held=/opt/dmdbms/bin/dexp.hr-toolkit-acceptance-hold
test -x "$tool"
test ! -e "$held"
restore() {
    if [ -e "$held" ] && [ ! -e "$tool" ]; then mv "$held" "$tool"; fi
}
trap restore EXIT HUP INT TERM
mv "$tool" "$held"
echo DEXP_FAULT_ARMED
sleep "$seconds"
restore
echo DEXP_FAULT_RESTORED
