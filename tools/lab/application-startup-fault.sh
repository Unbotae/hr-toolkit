#!/bin/sh
set -eu
application=/opt/hr3/config/application.yml
saved=/opt/lab/application-before-startup-fault.yml
invalid=/opt/lab/application-startup-fault-private.yml
expected=e5535bbef76d62bf7806fc7def19ed8fa4c373799e84b3a9d440702facb0f24a
test ! -L "$application"
case "$1" in
  arm)
    test "$(sha256sum "$application" | cut -d ' ' -f 1)" = "$expected"
    test -f "$invalid"
    cp -p "$application" "$saved"
    cp "$invalid" "$application.acceptance-tmp"
    chmod --reference="$application" "$application.acceptance-tmp"
    chown --reference="$application" "$application.acceptance-tmp"
    mv "$application.acceptance-tmp" "$application"
    echo ISOLATED_APPLICATION_FAULT_ARMED
    ;;
  restore)
    test "$(sha256sum "$saved" | cut -d ' ' -f 1)" = "$expected"
    cp -p "$saved" "$application.acceptance-restore"
    mv "$application.acceptance-restore" "$application"
    test "$(sha256sum "$application" | cut -d ' ' -f 1)" = "$expected"
    echo ISOLATED_APPLICATION_CONFIGURATION_RESTORED
    ;;
  *) exit 2 ;;
esac
