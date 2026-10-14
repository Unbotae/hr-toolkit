#!/bin/sh
set -eu
test "$(hostname)" = hr-toolkit-auxiliary
base=/home/appuser/aux-multisource-application
case "$1" in
    change) source=$base-changed-private.yml ;;
    restore) source=$base-saved-private.yml ;;
    *) exit 2 ;;
esac
test -f "$source"
test ! -L "$base-private.yml"
cp -p "$source" "$base-private.yml.acceptance-tmp"
mv "$base-private.yml.acceptance-tmp" "$base-private.yml"
echo ISOLATED_CONFIGURATION_FAULT_CHANGED
