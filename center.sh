#!/bin/sh
set -eu
folder=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
umask 077
exec "${JAVA_BIN:-java}" -Dfile.encoding=UTF-8 -Xms8m -Xmx32m -jar "$folder/hr-toolkit-console.jar" --center-script "${1:-start}"
