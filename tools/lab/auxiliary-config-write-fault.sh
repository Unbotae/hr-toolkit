#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
temporary=/home/appuser/hr-toolkit-aux/hr-toolkit.yml.tmp
case "$1" in
  prepare)
    test ! -e "$temporary"
    mkdir "$temporary"
    touch "$temporary/acceptance-write-fault"
    ;;
  cleanup)
    test -d "$temporary"
    test -f "$temporary/acceptance-write-fault"
    rm -f -- "$temporary/acceptance-write-fault"
    rmdir -- "$temporary"
    ;;
  *) exit 2 ;;
esac
